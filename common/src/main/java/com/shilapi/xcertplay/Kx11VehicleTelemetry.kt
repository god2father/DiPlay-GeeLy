package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Immutable telemetry frame consumed by `Kx11ThemedClusterView` during drawing.
 */
internal data class Kx11TelemetrySnapshot(
    val speedKmh: Float = 0f,
    val rpm: Float = 0f,
    val rpmFromLiveSensor: Boolean = false,
    val gearLabel: String = "—",
    val fuelPct: Float = 0f,
    val nightMode: Boolean = false,
    val powerReservePct: Float = 100f,
    val updatedAtMs: Long = -1L,
)

/**
 * Pure parsers and physics helpers for KX11_A2 read-only vehicle telemetry.
 */
internal object Kx11TelemetryMath {
    const val PROP_VEHICLE_SPEED = 0x11600207
    const val PROP_ENGINE_RPM = 0x11600305
    const val PROP_FUEL_LEVEL = 0x11600307
    const val PROP_GEAR_SELECTION = 0x11400400
    const val PROP_CURRENT_GEAR = 0x11400401
    const val PROP_NIGHT_MODE = 0x11200407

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

    /** Maps Android Automotive `VehicleGear` bitmasks (`0x11400400` / `0x11400401`). */
    fun mapVehicleGearCode(code: Int): String = when (code) {
        0x0001 -> "N"
        0x0002 -> "R"
        0x0004 -> "P"
        0x0008 -> "D"
        0x0010 -> "1"
        0x0020 -> "2"
        0x0040 -> "3"
        0x0080 -> "4"
        0x0100 -> "5"
        0x0200 -> "6"
        0x0400 -> "7"
        0x0800 -> "8"
        else -> "—"
    }

    /** Converts Android VHAL `PERF_VEHICLE_SPEED` (m/s) to km/h, clamped to a safe display range. */
    fun speedMetersPerSecToKmh(metersPerSec: Float): Float =
        (abs(metersPerSec) * 3.6f).coerceIn(0f, 260f)

    /** Converts VHAL `FUEL_LEVEL` (milliliters) to 0..1 fraction. */
    fun fuelMillilitersToFraction(ml: Float): Float =
        if (ml <= 0f) 0f else (ml / FUEL_TANK_REFERENCE_ML).coerceIn(0f, 1f)

    /**
     * Smooth fallback RPM estimate when live `ENGINE_RPM` over local ADB is temporarily unavailable.
     * Models a typical 2.0T 7DCT/8AT shift curve so the tachometer needle always stays responsive.
     */
    fun estimateRpm(speedKmh: Float, gearLabel: String): Float {
        val v = speedKmh.coerceIn(0f, 260f)
        if (gearLabel == "P" || gearLabel == "N") return 820f
        if (v < 1.5f) return 850f
        val explicitGear = gearLabel.toIntOrNull()
        val ratio = when (explicitGear) {
            1 -> 115f
            2 -> 68f
            3 -> 46f
            4 -> 34f
            5 -> 26f
            6 -> 21f
            7 -> 18f
            8 -> 16f
            else -> {
                // Automatic shift-band sawtooth approximation for D / R
                val bands = floatArrayOf(24f, 48f, 76f, 108f, 145f, 185f, 260f)
                var lo = 0f
                var hi = bands[0]
                for (b in bands) {
                    if (v <= b) {
                        hi = b
                        break
                    }
                    lo = b
                }
                val progress = ((v - lo) / max(1f, hi - lo)).coerceIn(0f, 1f)
                return (1450f + progress * 2450f + v * 6.5f).coerceIn(900f, 6500f)
            }
        }
        return (950f + v * ratio).coerceIn(900f, 6800f)
    }

    /**
     * Rolls-Royce Power Reserve: 100% at idle, smoothly dipping toward 0% under heavy RPM/load.
     */
    fun computePowerReservePct(rpm: Float, speedKmh: Float): Float {
        val rpmLoad = ((rpm - 800f) / 6000f).coerceIn(0f, 1f)
        val aeroLoad = (speedKmh / 240f).coerceIn(0f, 1f) * 0.28f
        val used = min(1f, rpmLoad * 0.85f + aeroLoad)
        return ((1f - used) * 100f).coerceIn(0f, 100f)
    }

    fun liveRpmOrNull(value: Float?, speedKmh: Float): Float? =
        value?.takeIf { it in 0f..8500f && (it > 50f || speedKmh < 3f) }

    fun freshSpeedTime(nanos: Long?, nowMs: Long): Long? =
        nanos?.takeIf { it > 0 }?.div(1_000_000L)?.takeIf { nowMs - it in 0 until Kx11VehicleTelemetryClient.MAX_AGE_MS }

    /** Parses the batched `cmd car_service get-property-value` response safely. */
    fun parseBatchedAdbOutput(
        raw: String,
        nowMs: Long,
    ): Kx11TelemetrySnapshot? {
        var speed: Float? = null
        var speedTime: Long? = null
        var liveRpm: Float? = null
        var gear: String? = null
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
                    parseCarPropertyInt(line)?.let { gear = mapVehicleGearCode(it) }
                line.contains("0x11600307", ignoreCase = true) ->
                    parseCarPropertyFloat(line)?.let { fuelPct = fuelMillilitersToFraction(it) }
                line.contains("0x11200407", ignoreCase = true) ->
                    parseCarPropertyInt(line)?.let { nightMode = it != 0 }
            }
        }

        val speedKmh = speed ?: return null
        val gearLabel = gear?.takeUnless { it == "—" } ?: return null
        val observed = liveRpmOrNull(liveRpm, speedKmh)
        val rpmLive = observed != null
        val resolvedRpm = observed ?: estimateRpm(speedKmh, gearLabel)
        return Kx11TelemetrySnapshot(
            speedKmh = speedKmh,
            rpm = resolvedRpm,
            rpmFromLiveSensor = rpmLive,
            gearLabel = gearLabel,
            fuelPct = fuelPct,
            nightMode = nightMode,
            powerReservePct = computePowerReservePct(resolvedRpm, speedKmh),
            updatedAtMs = speedTime ?: return null,
        )
    }
}

/** The worker owns its connections. The UI only signals cancellation; it never waits for I/O. */
internal class Kx11VehicleTelemetryClient(context: Context, private val onUpdated: () -> Unit) {
    private val app = context.applicationContext
    @Volatile private var worker: Poller? = null

    fun snapshot(): Kx11TelemetrySnapshot? = worker?.latest?.takeIf {
        SystemClock.elapsedRealtime() - it.updatedAtMs < MAX_AGE_MS
    }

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
            var newestTime = -1L
            try {
                while (worker === this && !isInterrupted) {
                    val now = SystemClock.elapsedRealtime()
                    val next = (readCar(now) ?: readAdb(now))?.takeIf { it.updatedAtMs >= newestTime }
                    if (next != null) newestTime = next.updatedAtMs
                    if (worker !== this) return
                    val wasStale = latest?.let { now - it.updatedAtMs >= MAX_AGE_MS } == true
                    latest = next
                    if (wasStale || visiblyChanged(notified, next)) {
                        notified = next
                        onUpdated()
                    }
                    sleep(if (next == null || next.gearLabel == "P" && next.speedKmh < 1f) 1_000L else 400L)
                }
            } catch (_: InterruptedException) {
                // Normal view or session teardown.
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
                client.shell(BATCH_READ_CMD, 1_500)?.let { Kx11TelemetryMath.parseBatchedAdbOutput(it, SystemClock.elapsedRealtime()) }
            }.getOrNull()
            if (sample == null) {
                adb?.close()
                adb = null
                retryAdbAt = now + RETRY_MS
            }
            return sample
        }
    }

    /** Unprivileged CarPropertyManager first; older firmware may only expose these over local ADB. */
    private class PropertyReader(
        private val car: Any,
        private val manager: Any,
        private val get: java.lang.reflect.Method,
        private val status: java.lang.reflect.Method,
        private val value: java.lang.reflect.Method,
        private val timestamp: java.lang.reflect.Method,
    ) {
        private fun property(type: Class<*>, id: Int): Any? = runCatching {
            val result = get.invoke(manager, type, id, 0) ?: return null
            result.takeIf { status.invoke(it) == 0 }
        }.getOrNull()

        fun read(): Kx11TelemetrySnapshot? = runCatching {
            val speedSample = property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_VEHICLE_SPEED) ?: return null
            val speedTime = Kx11TelemetryMath.freshSpeedTime(timestamp.invoke(speedSample) as? Long, SystemClock.elapsedRealtime()) ?: return null
            val speed = value.invoke(speedSample) as? Float ?: return null
            if (!speed.isFinite()) return null
            val gear = property(Int::class.javaObjectType, Kx11TelemetryMath.PROP_GEAR_SELECTION)?.let { value.invoke(it) } as? Int ?: return null
            val label = Kx11TelemetryMath.mapVehicleGearCode(gear)
            if (label == "—") return null
            val kmh = Kx11TelemetryMath.speedMetersPerSecToKmh(speed)
            val observed = property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_ENGINE_RPM)?.let { value.invoke(it) } as? Float
            val live = Kx11TelemetryMath.liveRpmOrNull(observed, kmh)
            val rpm = live ?: Kx11TelemetryMath.estimateRpm(kmh, label)
            Kx11TelemetrySnapshot(speedKmh = kmh, gearLabel = label, rpm = rpm, rpmFromLiveSensor = live != null,
                powerReservePct = Kx11TelemetryMath.computePowerReservePct(rpm, kmh), updatedAtMs = speedTime)
        }.getOrNull()

        fun close() { disconnect(car) }

        companion object {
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
                    PropertyReader(car, manager, get, get.returnType.getMethod("getStatus"), get.returnType.getMethod("getValue"),
                        get.returnType.getMethod("getTimestamp"))
                } catch (_: Exception) {
                    disconnect(car)
                    null
                }
            }
        }
    }

    companion object {
        const val MAX_AGE_MS = 2_500L
        private const val RETRY_MS = 5_000L
        // Only request values that the themed view actually displays.
        private const val BATCH_READ_CMD = "cmd car_service get-property-value 0x11600207; " +
            "cmd car_service get-property-value 0x11600305; cmd car_service get-property-value 0x11400400"

        internal fun visiblyChanged(previous: Kx11TelemetrySnapshot?, next: Kx11TelemetrySnapshot?): Boolean {
            if (previous == null || next == null) return previous != next
            return abs(previous.speedKmh - next.speedKmh) >= 0.25f || abs(previous.rpm - next.rpm) >= 15f ||
                previous.gearLabel != next.gearLabel || previous.rpmFromLiveSensor != next.rpmFromLiveSensor
        }
    }
}
