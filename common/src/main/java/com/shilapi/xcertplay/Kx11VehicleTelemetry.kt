package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import java.lang.reflect.Proxy
import kotlin.math.abs

/**
 * Immutable telemetry frame consumed by KX11 cluster views and safety monitors.
 *
 * Honest automotive design (KX11_A2 spec):
 * - Never fabricates RPM from vehicle speed; [rpm] is `null` unless a real live sensor reports it.
 * - Tracks real ON_CHANGE gear selection without applying continuous freshness timeouts to gear.
 * - Integrates 10 Hz real vehicle speed into trip distance, duration, and average speed.
 */
internal data class Kx11TelemetrySnapshot(
    val speedKmh: Float = 0f,
    val rpm: Float? = null,
    val rpmFromLiveSensor: Boolean = false,
    val gearCode: Int = 0,
    val gearLabel: String = "--",
    val fuelPct: Float = 0f,
    val nightMode: Boolean = false,
    val tripDistanceKm: Float = 0f,
    val tripDurationSec: Long = 0L,
    val tripAvgSpeedKmh: Float = 0f,
    val updatedAtMs: Long = -1L,
) {
    val isReverseGear: Boolean get() = gearCode == Kx11TelemetryMath.GEAR_REVERSE || gearLabel == "R"
}

/**
 * Pure parsers and trip-integration math for KX11_A2 read-only vehicle telemetry.
 */
internal object Kx11TelemetryMath {
    const val PROP_VEHICLE_SPEED = 0x11600207
    const val PROP_ENGINE_RPM = 0x11600305
    const val PROP_FUEL_LEVEL = 0x11600307
    const val PROP_GEAR_SELECTION = 0x11400400
    const val PROP_CURRENT_GEAR = 0x11400401
    const val PROP_NIGHT_MODE = 0x11200407

    const val GEAR_UNKNOWN = 0x0000
    const val GEAR_NEUTRAL = 0x0001
    const val GEAR_REVERSE = 0x0002
    const val GEAR_PARK = 0x0004
    const val GEAR_DRIVE = 0x0008

    private const val FUEL_TANK_REFERENCE_ML = 55_000f
    private val timestampField = Regex("""\btimestamp:\s*([0-9]+)\b""")
    private val availableStatus = Regex("""\bstatus:\s*0\s*(?:,|$)""", RegexOption.IGNORE_CASE)
    private val FLOAT_VALUES_REGEX = Regex("""floatValues:\s*\[([^\]]+)\]""")
    private val INT32_VALUES_REGEX = Regex("""int32Values:\s*\[([^\]]+)\]""")

    fun parseCarPropertyFloat(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        val match = FLOAT_VALUES_REGEX.find(raw) ?: return null
        val first = match.groupValues[1].split(',').firstOrNull()?.trim() ?: return null
        return first.toFloatOrNull()?.takeIf { it.isFinite() }
    }

    fun parseCarPropertyInt(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val match = INT32_VALUES_REGEX.find(raw) ?: return null
        val first = match.groupValues[1].split(',').firstOrNull()?.trim() ?: return null
        return first.toIntOrNull()
    }

    /**
     * Maps Android Automotive `VehicleGear` bitmasks (`0x11400400` / `0x11400401`) per AOSP spec:
     * 0 -> "--", 1 -> "N", 2 -> "R", 4 -> "P", 8 -> "D", 0x0010..0x0800 -> "M1".."M8".
     */
    fun mapVehicleGearCode(code: Int): String = when (code) {
        GEAR_NEUTRAL -> "N"
        GEAR_REVERSE -> "R"
        GEAR_PARK -> "P"
        GEAR_DRIVE -> "D"
        0x0010 -> "M1"
        0x0020 -> "M2"
        0x0040 -> "M3"
        0x0080 -> "M4"
        0x0100 -> "M5"
        0x0200 -> "M6"
        0x0400 -> "M7"
        0x0800 -> "M8"
        else -> "--"
    }

    /** Converts Android VHAL `PERF_VEHICLE_SPEED` (m/s) to km/h, clamped to a safe display range. */
    fun speedMetersPerSecToKmh(metersPerSec: Float): Float =
        (abs(metersPerSec) * 3.6f).coerceIn(0f, 260f)

    /** Converts VHAL `FUEL_LEVEL` (milliliters) to 0..1 fraction. */
    fun fuelMillilitersToFraction(ml: Float): Float =
        if (ml <= 0f) 0f else (ml / FUEL_TANK_REFERENCE_ML).coerceIn(0f, 1f)

    /** Returns live RPM only when valid (0..8500 and non-zero while moving). Never fabricates RPM. */
    fun liveRpmOrNull(value: Float?, speedKmh: Float): Float? =
        value?.takeIf { it.isFinite() && it in 0f..8500f && (it > 50f || speedKmh < 3f) }

    /**
     * Checks freshness of a CONTINUOUS property (such as `PERF_VEHICLE_SPEED`) using monotonic
     * nanoseconds (`SystemClock.elapsedRealtimeNanos()`). NEVER apply this to `ON_CHANGE` gear!
     */
    fun freshContinuousTimestampMs(nanos: Long?, nowNanos: Long): Long? {
        if (nanos == null || nanos <= 0L) return null
        val ageMs = (nowNanos - nanos) / 1_000_000L
        return if (ageMs in 0 until Kx11VehicleTelemetryClient.MAX_SPEED_AGE_MS) nanos / 1_000_000L else null
    }

    /** Backward-compatible overload taking monotonic `nowMs` (converted to nanos). */
    fun freshSpeedTime(nanos: Long?, nowMs: Long): Long? =
        freshContinuousTimestampMs(nanos, nowMs * 1_000_000L)

    /** Parses the batched `cmd car_service get-property-value` response safely. */
    fun parseBatchedAdbOutput(
        raw: String,
        nowMs: Long,
    ): Kx11TelemetrySnapshot? {
        var speed: Float? = null
        var speedTime: Long? = null
        var liveRpm: Float? = null
        var gearCode: Int? = null
        var fuelPct = 0f
        var nightMode = false

        raw.lineSequence().forEach { line ->
            if (!availableStatus.containsMatchIn(line)) return@forEach
            when {
                line.contains("0x11600207", ignoreCase = true) -> {
                    speedTime = freshSpeedTime(timestampField.find(line)?.groupValues?.get(1)?.toLongOrNull(), nowMs)
                    speed = parseCarPropertyFloat(line)?.let(::speedMetersPerSecToKmh)
                }
                line.contains("0x11600305", ignoreCase = true) ->
                    liveRpm = parseCarPropertyFloat(line)
                line.contains("0x11400400", ignoreCase = true) ->
                    parseCarPropertyInt(line)?.let { gearCode = it }
                line.contains("0x11400401", ignoreCase = true) ->
                    if (gearCode == null || gearCode == GEAR_UNKNOWN) {
                        parseCarPropertyInt(line)?.let { gearCode = it }
                    }
                line.contains("0x11600307", ignoreCase = true) ->
                    parseCarPropertyFloat(line)?.let { fuelPct = fuelMillilitersToFraction(it) }
                line.contains("0x11200407", ignoreCase = true) ->
                    parseCarPropertyInt(line)?.let { nightMode = it != 0 }
            }
        }

        val speedKmh = speed ?: return null
        val resolvedGearCode = gearCode ?: return null
        val gearLabel = mapVehicleGearCode(resolvedGearCode)
        if (gearLabel == "--") return null
        val observedRpm = liveRpmOrNull(liveRpm, speedKmh)
        return Kx11TelemetrySnapshot(
            speedKmh = speedKmh,
            rpm = observedRpm,
            rpmFromLiveSensor = observedRpm != null,
            gearCode = resolvedGearCode,
            gearLabel = gearLabel,
            fuelPct = fuelPct,
            nightMode = nightMode,
            updatedAtMs = speedTime ?: return null,
        )
    }
}

/** Accumulates trip distance, duration, and average speed from real vehicle speed samples. */
internal class Kx11TripIntegrator {
    private var startElapsedMs: Long = -1L
    private var lastSampleMs: Long = -1L
    private var distanceKm: Double = 0.0

    @Synchronized
    fun onSpeedSample(speedKmh: Float, elapsedMs: Long): Triple<Float, Long, Float> {
        if (startElapsedMs < 0L) {
            startElapsedMs = elapsedMs
            lastSampleMs = elapsedMs
        } else {
            val dtMs = (elapsedMs - lastSampleMs).coerceIn(0L, 5_000L)
            if (dtMs > 0L && speedKmh > 0.2f) {
                distanceKm += speedKmh.toDouble() * (dtMs / 3_600_000.0)
            }
            lastSampleMs = elapsedMs
        }
        val durationSec = ((elapsedMs - startElapsedMs) / 1_000L).coerceAtLeast(0L)
        val avgSpeed = if (durationSec > 0L) (distanceKm * 3600.0 / durationSec).toFloat() else 0f
        return Triple(distanceKm.toFloat(), durationSec, avgSpeed)
    }

    @Synchronized
    fun reset() {
        startElapsedMs = -1L
        lastSampleMs = -1L
        distanceKm = 0.0
    }
}

/**
 * Vehicle telemetry client for KX11_A2:
 * - Uses `CarPropertyManager` with `ON_CHANGE` callback for `GEAR_SELECTION` (zero timeout drop,
 *   plus immediate initial `getIntProperty` pull) and `10 Hz` continuous subscription for speed.
 * - Falls back to local ADB only if `CarPropertyManager` is unavailable.
 */
internal class Kx11VehicleTelemetryClient(context: Context, private val onUpdated: () -> Unit) {
    private val app = context.applicationContext
    private val trip = Kx11TripIntegrator()
    @Volatile private var worker: Poller? = null

    fun snapshot(): Kx11TelemetrySnapshot? = worker?.latest

    fun start() {
        if (worker != null) return
        val next = Poller()
        worker = next
        next.start()
    }

    fun stop() {
        val old = worker ?: return
        worker = null
        old.interrupt()
        old.adb?.cancelPendingOperations()
    }

    private inner class Poller : Thread("diplay-kx11-telemetry") {
        @Volatile var latest: Kx11TelemetrySnapshot? = null
        @Volatile var adb: LocalAdb? = null
        private var car: PropertyReader? = null
        private var retryCarAt = 0L
        private var retryAdbAt = 0L

        override fun run() {
            var notified: Kx11TelemetrySnapshot? = null
            try {
                while (worker === this && !isInterrupted) {
                    val now = SystemClock.elapsedRealtime()
                    val raw = readCar(now) ?: readAdb(now)
                    if (worker !== this) return
                    val enriched = raw?.let { sample ->
                        val (distKm, durSec, avgKmh) = trip.onSpeedSample(sample.speedKmh, now)
                        sample.copy(
                            tripDistanceKm = distKm,
                            tripDurationSec = durSec,
                            tripAvgSpeedKmh = avgKmh,
                        )
                    }
                    latest = enriched
                    if (visiblyChanged(notified, enriched)) {
                        notified = enriched
                        onUpdated()
                    }
                    sleep(if (enriched == null || (enriched.gearLabel == "P" && enriched.speedKmh < 1f)) 1_000L else 400L)
                }
            } catch (_: InterruptedException) {
                // Normal teardown.
            } finally {
                adb?.close()
                car?.close()
            }
        }

        private fun readCar(now: Long): Kx11TelemetrySnapshot? {
            if (now < retryCarAt) return null
            val reader = car ?: PropertyReader.open(app)?.also { car = it }
            val sample = reader?.read()
            if (sample == null) {
                reader?.close()
                car = null
                retryCarAt = now + RETRY_MS
            }
            return sample
        }

        private fun readAdb(now: Long): Kx11TelemetrySnapshot? {
            if (now < retryAdbAt || worker !== this) return null
            val sample = runCatching {
                val client = adb ?: LocalAdb(AdbKeys.load(app)).also { adb = it }
                if (worker !== this || client.connect(mayAsk = false) != LocalAdb.Access.READY) return@runCatching null
                client.shell(BATCH_READ_CMD, 1_500)?.let {
                    Kx11TelemetryMath.parseBatchedAdbOutput(it, SystemClock.elapsedRealtime())
                }
            }.getOrNull()
            if (sample == null) {
                adb?.close()
                adb = null
                retryAdbAt = now + RETRY_MS
            }
            return sample
        }
    }

    /**
     * `CarPropertyManager` reader with real `ON_CHANGE` callback registration for `GEAR_SELECTION`
     * (never discarding gear after 2.5s!) and monotonic-nanosecond freshness for continuous speed.
     */
    private class PropertyReader(
        private val car: Any,
        private val manager: Any,
        private val get: java.lang.reflect.Method,
        private val getInt: java.lang.reflect.Method?,
        private val status: java.lang.reflect.Method,
        private val value: java.lang.reflect.Method,
        private val timestamp: java.lang.reflect.Method,
        private val callbackProxy: Any?,
        private val unregisterMethod: java.lang.reflect.Method?,
    ) {
        @Volatile var liveGearCode: Int = Kx11TelemetryMath.GEAR_UNKNOWN
        @Volatile var liveSpeedKmh: Float? = null
        @Volatile var liveSpeedTimestampNanos: Long = 0L
        @Volatile var liveRpm: Float? = null

        private fun property(type: Class<*>, id: Int): Any? = runCatching {
            val result = get.invoke(manager, type, id, 0) ?: return null
            result.takeIf { status.invoke(it) == 0 }
        }.getOrNull()

        fun primeInitialGear() {
            val initial = runCatching {
                getInt?.invoke(manager, Kx11TelemetryMath.PROP_GEAR_SELECTION, 0) as? Int
            }.getOrNull()
                ?: (property(Int::class.javaObjectType, Kx11TelemetryMath.PROP_GEAR_SELECTION)
                    ?.let { value.invoke(it) } as? Int)
                ?: (property(Int::class.javaObjectType, Kx11TelemetryMath.PROP_CURRENT_GEAR)
                    ?.let { value.invoke(it) } as? Int)
            if (initial != null && initial != Kx11TelemetryMath.GEAR_UNKNOWN) {
                liveGearCode = initial
            }
        }

        fun onPropertyEvent(propId: Int, propValue: Any?, propTimestampNanos: Long) {
            when (propId) {
                Kx11TelemetryMath.PROP_GEAR_SELECTION, Kx11TelemetryMath.PROP_CURRENT_GEAR -> {
                    val code = propValue as? Int ?: return
                    if (code != Kx11TelemetryMath.GEAR_UNKNOWN) liveGearCode = code
                }
                Kx11TelemetryMath.PROP_VEHICLE_SPEED -> {
                    val v = propValue as? Float ?: return
                    if (v.isFinite()) {
                        liveSpeedKmh = Kx11TelemetryMath.speedMetersPerSecToKmh(v)
                        liveSpeedTimestampNanos = propTimestampNanos
                    }
                }
                Kx11TelemetryMath.PROP_ENGINE_RPM -> {
                    val v = propValue as? Float ?: return
                    if (v.isFinite()) liveRpm = v
                }
            }
        }

        fun read(): Kx11TelemetrySnapshot? = runCatching {
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            // 1. Continuous speed: prefer fresh callback value, else synchronous getProperty.
            val speedKmh: Float
            val speedTimeMs: Long
            val cbSpeed = liveSpeedKmh
            val cbTimeMs = Kx11TelemetryMath.freshContinuousTimestampMs(liveSpeedTimestampNanos, nowNanos)
            if (cbSpeed != null && cbTimeMs != null) {
                speedKmh = cbSpeed
                speedTimeMs = cbTimeMs
            } else {
                val speedSample = property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_VEHICLE_SPEED) ?: return null
                val tsNanos = timestamp.invoke(speedSample) as? Long
                speedTimeMs = Kx11TelemetryMath.freshContinuousTimestampMs(tsNanos, nowNanos) ?: return null
                val speed = value.invoke(speedSample) as? Float ?: return null
                if (!speed.isFinite()) return null
                speedKmh = Kx11TelemetryMath.speedMetersPerSecToKmh(speed)
            }

            // 2. ON_CHANGE gear: NEVER subject to 2.5s timeout!
            var gearCode = liveGearCode
            if (gearCode == Kx11TelemetryMath.GEAR_UNKNOWN) {
                primeInitialGear()
                gearCode = liveGearCode
            }
            val label = Kx11TelemetryMath.mapVehicleGearCode(gearCode)
            if (label == "--") return null

            // 3. Honest live RPM only (no fake estimation).
            val observedRpm = liveRpm ?: (property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_ENGINE_RPM)
                ?.let { value.invoke(it) } as? Float)
            val validRpm = Kx11TelemetryMath.liveRpmOrNull(observedRpm, speedKmh)
            val fuelPct = (property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_FUEL_LEVEL)
                ?.let { value.invoke(it) } as? Float)
                ?.let(Kx11TelemetryMath::fuelMillilitersToFraction) ?: 0f
            val nightMode = (property(Int::class.javaObjectType, Kx11TelemetryMath.PROP_NIGHT_MODE)
                ?.let { value.invoke(it) } as? Int)?.let { it != 0 } ?: false

            Kx11TelemetrySnapshot(
                speedKmh = speedKmh,
                rpm = validRpm,
                rpmFromLiveSensor = validRpm != null,
                gearCode = gearCode,
                gearLabel = label,
                fuelPct = fuelPct,
                nightMode = nightMode,
                updatedAtMs = speedTimeMs,
            )
        }.getOrNull()

        fun close() {
            if (callbackProxy != null && unregisterMethod != null) {
                runCatching { unregisterMethod.invoke(manager, callbackProxy) }
            }
            disconnect(car)
        }

        companion object {
            private const val SENSOR_RATE_ONCHANGE = 0f
            private const val SENSOR_RATE_UI = 5f

            private fun disconnect(car: Any) {
                runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
            }

            fun open(context: Context): PropertyReader? {
                val car = runCatching {
                    Class.forName("android.car.Car").getMethod("createCar", Context::class.java).invoke(null, context)
                }.getOrNull() ?: return null
                return try {
                    val manager = requireNotNull(car.javaClass.getMethod("getCarManager", String::class.java).invoke(car, "property"))
                    val get = manager.javaClass.getMethod("getProperty", Class::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    val getInt = runCatching {
                        manager.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    }.getOrNull()
                    val propCls = get.returnType
                    val statusMethod = propCls.getMethod("getStatus")
                    val valueMethod = propCls.getMethod("getValue")
                    val timestampMethod = propCls.getMethod("getTimestamp")
                    val propIdMethod = runCatching { propCls.getMethod("getPropertyId") }.getOrNull()

                    var readerRef: PropertyReader? = null
                    var proxy: Any? = null
                    var registerMethod: java.lang.reflect.Method? = null
                    var unregisterMethod: java.lang.reflect.Method? = null
                    runCatching {
                        val cbCls = Class.forName("android.car.hardware.property.CarPropertyManager\$CarPropertyEventCallback")
                        val register = manager.javaClass.getMethod(
                            "registerCallback",
                            cbCls,
                            Int::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                        )
                        unregisterMethod = manager.javaClass.getMethod("unregisterCallback", cbCls)
                        proxy = Proxy.newProxyInstance(cbCls.classLoader, arrayOf(cbCls)) { p, m, args ->
                            when (m.name) {
                                "hashCode" -> System.identityHashCode(p)
                                "equals" -> p === args?.getOrNull(0)
                                "toString" -> "Kx11PropCb@${Integer.toHexString(System.identityHashCode(p))}"
                                "onChangeEvent" -> {
                                    val event = args?.getOrNull(0)
                                    if (event != null && propIdMethod != null && statusMethod.invoke(event) == 0) {
                                        val pid = propIdMethod.invoke(event) as? Int ?: return@newProxyInstance null
                                        val pval = valueMethod.invoke(event)
                                        val pts = timestampMethod.invoke(event) as? Long ?: SystemClock.elapsedRealtimeNanos()
                                        readerRef?.onPropertyEvent(pid, pval, pts)
                                    }
                                    null
                                }
                                else -> null
                            }
                        }
                        registerMethod = register
                    }
                    val activeProxy = proxy
                    val activeRegister = registerMethod
                    PropertyReader(car, manager, get, getInt, statusMethod, valueMethod, timestampMethod, activeProxy, unregisterMethod)
                        .also { reader ->
                            readerRef = reader
                            if (activeProxy != null && activeRegister != null) {
                                runCatching { activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_GEAR_SELECTION, SENSOR_RATE_ONCHANGE) }
                                runCatching { activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_CURRENT_GEAR, SENSOR_RATE_ONCHANGE) }
                                runCatching { activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_VEHICLE_SPEED, SENSOR_RATE_UI) }
                                runCatching { activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_ENGINE_RPM, SENSOR_RATE_UI) }
                            }
                            reader.primeInitialGear()
                        }
                } catch (_: Exception) {
                    disconnect(car)
                    null
                }
            }
        }
    }

    companion object {
        const val MAX_SPEED_AGE_MS = 2_500L
        const val MAX_AGE_MS = MAX_SPEED_AGE_MS
        private const val RETRY_MS = 5_000L
        private const val BATCH_READ_CMD = "cmd car_service get-property-value 0x11600207; " +
            "cmd car_service get-property-value 0x11600305; cmd car_service get-property-value 0x11400400"

        internal fun visiblyChanged(previous: Kx11TelemetrySnapshot?, next: Kx11TelemetrySnapshot?): Boolean {
            if (previous == null || next == null) return previous != next
            return abs(previous.speedKmh - next.speedKmh) >= 0.25f ||
                previous.rpm != next.rpm ||
                previous.gearLabel != next.gearLabel ||
                previous.tripDurationSec != next.tripDurationSec ||
                previous.rpmFromLiveSensor != next.rpmFromLiveSensor
        }
    }
}
