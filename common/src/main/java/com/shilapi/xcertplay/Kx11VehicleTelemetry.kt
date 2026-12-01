package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import java.lang.reflect.Proxy
import kotlin.math.abs

/** Explicit 3-state gear safety classification: only [SAFE_NON_REVERSE] permits cluster overlay display. */
internal enum class Kx11GearSafety {
    SAFE_NON_REVERSE,
    REVERSE,
    UNKNOWN,
}

/**
 * Orthogonal visibility gate for KX11 Display 4 windows so reverse gear, unknown gear, focus loss,
 * and host/AAOS visibility can never overwrite one another.
 */
internal class Kx11ClusterVisibilityGate(
    gearSafety: Kx11GearSafety = Kx11GearSafety.UNKNOWN,
    focusOwned: Boolean = true,
    hostVisible: Boolean = true,
) {
    var gearSafety: Kx11GearSafety = gearSafety
        private set
    var focusOwned: Boolean = focusOwned
        private set
    var hostVisible: Boolean = hostVisible
        private set

    val isVisible: Boolean
        get() = gearSafety == Kx11GearSafety.SAFE_NON_REVERSE && focusOwned && hostVisible

    fun updateGearSafety(next: Kx11GearSafety): Boolean {
        gearSafety = next
        return isVisible
    }

    fun updateFocusOwned(owned: Boolean): Boolean {
        focusOwned = owned
        return isVisible
    }

    fun updateHostVisible(visible: Boolean): Boolean {
        hostVisible = visible
        return isVisible
    }
}

/**
 * Immutable telemetry frame consumed by KX11 cluster views and safety monitors.
 *
 * Honest automotive design (KX11_A2 spec):
 * - Never fabricates RPM from vehicle speed; [rpm] is `null` unless a fresh timestamped live sensor reports it.
 * - Tracks `GEAR_SELECTION` and `CURRENT_GEAR` independently: any trusted Reverse wins immediately,
 *   conflicting non-reverse readings fail closed to [Kx11GearSafety.UNKNOWN].
 * - Speed validity ([speedValid]) is decoupled from gear publication in both `CarPropertyManager`
 *   and ADB fallback paths so a missing/stale speed read never discards an active Reverse gear.
 */
internal data class Kx11TelemetrySnapshot(
    val speedKmh: Float = 0f,
    val speedValid: Boolean = true,
    val rpm: Float? = null,
    val rpmFromLiveSensor: Boolean = false,
    val gearCode: Int = 0,
    val gearLabel: String = "--",
    val gearSafety: Kx11GearSafety = Kx11GearSafety.UNKNOWN,
    val fuelPct: Float = 0f,
    val nightMode: Boolean = false,
    val tripDistanceKm: Float = 0f,
    val tripDurationSec: Long = 0L,
    val tripAvgSpeedKmh: Float = 0f,
    val updatedAtMs: Long = -1L,
    val stationaryParked: Boolean = false,
) {
    val isReverseGear: Boolean get() = gearSafety == Kx11GearSafety.REVERSE

    fun isSpeedFreshAt(nowElapsedMs: Long): Boolean {
        if (!speedValid || updatedAtMs < 0L) return false
        if (stationaryParked && gearLabel == "P" && speedKmh < Kx11TelemetryMath.STATIONARY_SPEED_KMH) {
            return true
        }
        val ageMs = nowElapsedMs - updatedAtMs
        return ageMs in 0 until Kx11VehicleTelemetryClient.MAX_SPEED_AGE_MS
    }
}

internal data class Kx11TimedSample<T>(
    val value: T,
    val timestampNanos: Long,
)

/**
 * Versioned per-property gear tracker preventing slower synchronous polls from overwriting newer
 * `ON_CHANGE` callbacks (such as a Reverse event or error invalidation).
 */
internal class Kx11VersionedGearSlot {
    private val lock = Any()
    private var version: Long = 0L
    private var sample: Kx11TimedSample<Int>? = null

    fun currentVersion(): Long = synchronized(lock) { version }

    fun currentSample(): Kx11TimedSample<Int>? = synchronized(lock) { sample }

    /** Callback/error path: unconditionally advances version and updates (or clears) the slot. */
    fun onEvent(next: Kx11TimedSample<Int>?) {
        synchronized(lock) {
            version++
            sample = next
        }
    }

    /** Synchronous poll path: commits only if no callback/error changed [version] since [startedAtVersion]. */
    fun commitPollIfUnchanged(startedAtVersion: Long, polled: Kx11TimedSample<Int>?): Boolean = synchronized(lock) {
        if (version != startedAtVersion) return@synchronized false
        sample = polled
        true
    }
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
    const val STATIONARY_SPEED_KMH = 0.5f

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

    fun classifyGearSafety(gearCode: Int): Kx11GearSafety = when {
        gearCode == GEAR_REVERSE -> Kx11GearSafety.REVERSE
        mapVehicleGearCode(gearCode) != "--" -> Kx11GearSafety.SAFE_NON_REVERSE
        else -> Kx11GearSafety.UNKNOWN
    }

    /**
     * Conservative dual-source gear arbitration (`GEAR_SELECTION` + `CURRENT_GEAR`):
     * - If EITHER source reports [GEAR_REVERSE], returns `(GEAR_REVERSE, REVERSE)` immediately.
     * - If both sources are valid and disagree on gear group (e.g. stale Park vs Drive), fails
     *   closed to `(GEAR_UNKNOWN, UNKNOWN)` so overlays stay hidden until sources agree.
     * - Note: `GEAR_SELECTION=DRIVE` with `CURRENT_GEAR=M1..M8` (actual forward gear ratio) is
     *   normal on automatic transmissions and resolves cleanly to `DRIVE` (`SAFE_NON_REVERSE`).
     */
    fun resolveDualSourceGear(selectionCode: Int?, currentCode: Int?): Pair<Int, Kx11GearSafety> {
        val validSel = selectionCode?.takeIf { mapVehicleGearCode(it) != "--" }
        val validCur = currentCode?.takeIf { mapVehicleGearCode(it) != "--" }
        if (validSel == GEAR_REVERSE || validCur == GEAR_REVERSE) {
            return GEAR_REVERSE to Kx11GearSafety.REVERSE
        }
        if (validSel != null && validCur != null) {
            val forwardRatioMatch = validSel == GEAR_DRIVE && (validCur in 0x0010..0x0800)
            if (validSel != validCur && !forwardRatioMatch) {
                return GEAR_UNKNOWN to Kx11GearSafety.UNKNOWN
            }
            return validSel to Kx11GearSafety.SAFE_NON_REVERSE
        }
        val single = validSel ?: validCur ?: return GEAR_UNKNOWN to Kx11GearSafety.UNKNOWN
        return single to classifyGearSafety(single)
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
     * Checks freshness of a CONTINUOUS property (such as `PERF_VEHICLE_SPEED` or `ENGINE_RPM`)
     * strictly in the monotonic nanosecond domain (`0 <= nowNanos - nanos < MAX_SPEED_AGE_NS`) so
     * sub-millisecond future timestamps (`-999_999..-1 ns`) are never truncated to `0 ms`.
     */
    fun freshContinuousTimestampMs(nanos: Long?, nowNanos: Long): Long? {
        if (nanos == null || nanos <= 0L) return null
        val ageNanos = nowNanos - nanos
        return if (ageNanos in 0L until Kx11VehicleTelemetryClient.MAX_SPEED_AGE_NS) nanos / 1_000_000L else null
    }

    /** Backward-compatible overload taking monotonic `nowMs` (converted to nanos). */
    fun freshSpeedTime(nanos: Long?, nowMs: Long): Long? =
        freshContinuousTimestampMs(nanos, nowMs * 1_000_000L)

    /**
     * Evaluates speed freshness while preserving original sample timestamps:
     * - Normal fresh sample (`0 <= ageNanos < MAX_SPEED_AGE_NS`): returns `(origTsMs, stationaryParked = false)`.
     * - Trusted parked stationary zero (`gearLabel == "P"` and `speedKmh < 0.5 km/h` and valid
     *   past monotonic timestamp): returns `(origTsMs, stationaryParked = true)` without forging
     *   `nowNanos` as the sample timestamp.
     * - Any moving, future, or non-Park stale sample: returns `null`.
     */
    fun evaluateSpeedFreshness(
        speedKmh: Float,
        gearLabel: String,
        nanos: Long?,
        nowNanos: Long,
    ): Pair<Long, Boolean>? {
        val fresh = freshContinuousTimestampMs(nanos, nowNanos)
        if (fresh != null) return fresh to false
        if (gearLabel == "P" && speedKmh < STATIONARY_SPEED_KMH && nanos != null && nanos > 0L && nowNanos >= nanos) {
            return (nanos / 1_000_000L) to true
        }
        return null
    }

    /** Backward-compatible overload accepting monotonic `nowMs`. */
    fun parseBatchedAdbOutput(raw: String, nowMs: Long): Kx11TelemetrySnapshot? =
        parseBatchedAdbOutputNanos(raw, nowMs * 1_000_000L)

    /**
     * Parses the batched `cmd car_service get-property-value` response strictly in the nanosecond
     * domain (`SystemClock.elapsedRealtimeNanos()`).
     */
    fun parseBatchedAdbOutputNanos(
        raw: String,
        nowNanos: Long,
    ): Kx11TelemetrySnapshot? {
        var speed: Float? = null
        var speedTsNanos: Long? = null
        var liveRpm: Float? = null
        var liveRpmTsNanos: Long? = null
        var selectionGearCode: Int? = null
        var currentGearCode: Int? = null
        var fuelPct = 0f
        var nightMode = false

        raw.lineSequence().forEach { line ->
            if (!availableStatus.containsMatchIn(line)) return@forEach
            when {
                line.contains("0x11600207", ignoreCase = true) -> {
                    speedTsNanos = timestampField.find(line)?.groupValues?.get(1)?.toLongOrNull()
                    speed = parseCarPropertyFloat(line)?.let(::speedMetersPerSecToKmh)
                }
                line.contains("0x11600305", ignoreCase = true) -> {
                    liveRpmTsNanos = timestampField.find(line)?.groupValues?.get(1)?.toLongOrNull()
                    liveRpm = parseCarPropertyFloat(line)
                }
                line.contains("0x11400400", ignoreCase = true) ->
                    parseCarPropertyInt(line)?.let { selectionGearCode = it }
                line.contains("0x11400401", ignoreCase = true) ->
                    parseCarPropertyInt(line)?.let { currentGearCode = it }
                line.contains("0x11600307", ignoreCase = true) ->
                    parseCarPropertyFloat(line)?.let { fuelPct = fuelMillilitersToFraction(it) }
                line.contains("0x11200407", ignoreCase = true) ->
                    parseCarPropertyInt(line)?.let { nightMode = it != 0 }
            }
        }

        val (resolvedGearCode, gearSafety) = resolveDualSourceGear(selectionGearCode, currentGearCode)
        val gearLabel = mapVehicleGearCode(resolvedGearCode)

        val speedEval = speed?.let { kmh ->
            evaluateSpeedFreshness(kmh, gearLabel, speedTsNanos, nowNanos)?.let { (tsMs, parked) ->
                Triple(kmh, tsMs, parked)
            }
        }

        // Neither valid gear nor fresh speed -> invalid/failed batch read.
        if (gearSafety == Kx11GearSafety.UNKNOWN && speedEval == null) return null

        val resolvedSpeedKmh = speedEval?.first ?: 0f
        val speedValid = speedEval != null
        val speedTimeMs = speedEval?.second ?: -1L
        val stationaryParked = speedEval?.third ?: false

        // Require a valid fresh timestamp for live RPM on both CarPropertyManager and ADB paths.
        val freshRpm = if (freshContinuousTimestampMs(liveRpmTsNanos, nowNanos) != null) {
            liveRpmOrNull(liveRpm, resolvedSpeedKmh)
        } else {
            null
        }
        return Kx11TelemetrySnapshot(
            speedKmh = resolvedSpeedKmh,
            speedValid = speedValid,
            rpm = freshRpm,
            rpmFromLiveSensor = freshRpm != null,
            gearCode = resolvedGearCode,
            gearLabel = gearLabel,
            gearSafety = gearSafety,
            fuelPct = fuelPct,
            nightMode = nightMode,
            updatedAtMs = speedTimeMs,
            stationaryParked = stationaryParked,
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
 * - Tracks `GEAR_SELECTION` and `CURRENT_GEAR` independently with per-property subscription flags,
 *   handling `status != 0` and `onErrorEvent` by clearing stale cached samples immediately.
 * - Decouples gear safety from speed expiry so Reverse is never cleared if speed goes stale.
 * - Reads `NIGHT_MODE` as AOSP `Boolean` (with safe `Int` fallback) and throttles slow properties
 *   (fuel/night) to 10s intervals.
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
        old.wake()
        old.interrupt()
        old.adb?.cancelPendingOperations()
    }

    private inner class Poller : Thread("diplay-kx11-telemetry") {
        @Volatile var latest: Kx11TelemetrySnapshot? = null
        @Volatile var adb: LocalAdb? = null
        private val wakeLock = Object()
        private var wakePending = false
        private var car: PropertyReader? = null
        private var retryCarAt = 0L
        private var retryAdbAt = 0L

        fun wake() {
            synchronized(wakeLock) {
                wakePending = true
                wakeLock.notifyAll()
            }
        }

        override fun run() {
            var notified: Kx11TelemetrySnapshot? = null
            try {
                while (worker === this && !isInterrupted) {
                    val now = SystemClock.elapsedRealtime()
                    val raw = readCar(now) ?: readAdb(now)
                    if (worker !== this) return
                    val enriched = raw?.let { sample ->
                        if (sample.speedValid) {
                            val (distKm, durSec, avgKmh) = trip.onSpeedSample(sample.speedKmh, now)
                            sample.copy(
                                tripDistanceKm = distKm,
                                tripDurationSec = durSec,
                                tripAvgSpeedKmh = avgKmh,
                            )
                        } else {
                            sample
                        }
                    }
                    latest = enriched
                    if (visiblyChanged(notified, enriched)) {
                        notified = enriched
                        onUpdated()
                    }
                    val sleepMs = when {
                        enriched == null -> 1_000L
                        enriched.gearLabel == "P" && enriched.speedKmh < 1f -> 1_000L
                        else -> 400L
                    }
                    synchronized(wakeLock) {
                        if (!wakePending && worker === this && !isInterrupted) {
                            wakeLock.wait(sleepMs)
                        }
                        wakePending = false
                    }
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
            val reader = car ?: PropertyReader.open(app, onUrgentGearChange = ::wake)?.also { car = it }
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
                    Kx11TelemetryMath.parseBatchedAdbOutputNanos(it, SystemClock.elapsedRealtimeNanos())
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
     * `CarPropertyManager` reader with per-property subscription health flags, `status != 0`
     * invalidation, conservative dual-source gear arbitration, and throttled slow-property reads.
     */
    private class PropertyReader(
        private val car: Any,
        private val manager: Any,
        private val get: java.lang.reflect.Method,
        private val getInt: java.lang.reflect.Method?,
        private val getBoolean: java.lang.reflect.Method?,
        private val status: java.lang.reflect.Method,
        private val value: java.lang.reflect.Method,
        private val timestamp: java.lang.reflect.Method,
        private val callbackProxy: Any?,
        private val unregisterMethod: java.lang.reflect.Method?,
        private val onUrgentGearChange: () -> Unit,
    ) {
        private val selectionGearSlot = Kx11VersionedGearSlot()
        private val currentGearSlot = Kx11VersionedGearSlot()
        @Volatile var speedSample: Kx11TimedSample<Float>? = null
        @Volatile var rpmSample: Kx11TimedSample<Float>? = null
        @Volatile var selectionSubscribed: Boolean = false
        @Volatile var currentSubscribed: Boolean = false

        private var cachedFuelPct: Float = 0f
        private var cachedNightMode: Boolean = false
        private var lastSlowPollNanos: Long = 0L
        private var consecutiveRpmSyncMisses: Int = 0
        private var lastRpmSyncFallbackNanos: Long = 0L

        private fun property(type: Class<*>, id: Int): Any? = runCatching {
            val result = get.invoke(manager, type, id, 0) ?: return null
            result.takeIf { status.invoke(it) == 0 }
        }.getOrNull()

        private fun pollSingleGear(propId: Int): Kx11TimedSample<Int>? {
            val prop = property(Int::class.javaObjectType, propId)
            if (prop != null) {
                val code = value.invoke(prop) as? Int ?: return null
                val ts = (timestamp.invoke(prop) as? Long)?.takeIf { it > 0L } ?: return null
                return code.takeIf { Kx11TelemetryMath.mapVehicleGearCode(it) != "--" }
                    ?.let { Kx11TimedSample(it, ts) }
            }
            val code = runCatching { getInt?.invoke(manager, propId, 0) as? Int }.getOrNull()
            return code?.takeIf { Kx11TelemetryMath.mapVehicleGearCode(it) != "--" }
                ?.let { Kx11TimedSample(it, SystemClock.elapsedRealtimeNanos()) }
        }

        fun pollGearSynchronously(
            pollSelection: Boolean = true,
            pollCurrent: Boolean = true,
        ) {
            if (pollSelection) {
                val startVer = selectionGearSlot.currentVersion()
                val polled = pollSingleGear(Kx11TelemetryMath.PROP_GEAR_SELECTION)
                selectionGearSlot.commitPollIfUnchanged(startVer, polled)
            }
            if (pollCurrent) {
                val startVer = currentGearSlot.currentVersion()
                val polled = pollSingleGear(Kx11TelemetryMath.PROP_CURRENT_GEAR)
                currentGearSlot.commitPollIfUnchanged(startVer, polled)
            }
        }

        fun onPropertyEvent(propId: Int, propStatus: Int, propValue: Any?, propTimestampNanos: Long?) {
            if (propStatus != 0) {
                onPropertyError(propId)
                return
            }
            // Discard callbacks lacking a valid positive monotonic timestamp rather than forging freshness.
            val validTs = propTimestampNanos?.takeIf { it > 0L } ?: return
            when (propId) {
                Kx11TelemetryMath.PROP_GEAR_SELECTION -> {
                    val code = propValue as? Int
                    selectionGearSlot.onEvent(
                        code?.takeIf { Kx11TelemetryMath.mapVehicleGearCode(it) != "--" }
                            ?.let { Kx11TimedSample(it, validTs) },
                    )
                    onUrgentGearChange()
                }
                Kx11TelemetryMath.PROP_CURRENT_GEAR -> {
                    val code = propValue as? Int
                    currentGearSlot.onEvent(
                        code?.takeIf { Kx11TelemetryMath.mapVehicleGearCode(it) != "--" }
                            ?.let { Kx11TimedSample(it, validTs) },
                    )
                    onUrgentGearChange()
                }
                Kx11TelemetryMath.PROP_VEHICLE_SPEED -> {
                    val v = propValue as? Float
                    speedSample = v?.takeIf { it.isFinite() }
                        ?.let { Kx11TimedSample(Kx11TelemetryMath.speedMetersPerSecToKmh(it), validTs) }
                }
                Kx11TelemetryMath.PROP_ENGINE_RPM -> {
                    val v = propValue as? Float
                    rpmSample = v?.takeIf { it.isFinite() }?.let { Kx11TimedSample(it, validTs) }
                    consecutiveRpmSyncMisses = 0
                }
            }
        }

        fun onPropertyError(propId: Int) {
            when (propId) {
                Kx11TelemetryMath.PROP_GEAR_SELECTION -> {
                    selectionGearSlot.onEvent(null)
                    selectionSubscribed = false
                    onUrgentGearChange()
                }
                Kx11TelemetryMath.PROP_CURRENT_GEAR -> {
                    currentGearSlot.onEvent(null)
                    currentSubscribed = false
                    onUrgentGearChange()
                }
                Kx11TelemetryMath.PROP_VEHICLE_SPEED -> speedSample = null
                Kx11TelemetryMath.PROP_ENGINE_RPM -> rpmSample = null
            }
        }

        private fun readNightMode(): Boolean? {
            // AOSP NIGHT_MODE (0x11200407) is VehiclePropertyType.BOOLEAN; fall back to Int if OEM diverges.
            val boolVal = runCatching {
                getBoolean?.invoke(manager, Kx11TelemetryMath.PROP_NIGHT_MODE, 0) as? Boolean
            }.getOrNull()
                ?: (property(Boolean::class.javaObjectType, Kx11TelemetryMath.PROP_NIGHT_MODE)
                    ?.let { value.invoke(it) } as? Boolean)
            if (boolVal != null) return boolVal
            val intVal = property(Int::class.javaObjectType, Kx11TelemetryMath.PROP_NIGHT_MODE)
                ?.let { value.invoke(it) } as? Int
            return intVal?.let { it != 0 }
        }

        fun read(): Kx11TelemetrySnapshot? = runCatching {
            val nowNanos = SystemClock.elapsedRealtimeNanos()

            // 1. Poll any gear source whose ON_CHANGE subscription is not reliably active so a
            //    stale initial read on an unsubscribed source can never mask Reverse on the other.
            val needPollSel = !selectionSubscribed || selectionGearSlot.currentSample() == null
            val needPollCur = !currentSubscribed || currentGearSlot.currentSample() == null
            if (needPollSel || needPollCur) {
                pollGearSynchronously(pollSelection = needPollSel, pollCurrent = needPollCur)
            }
            val (resolvedGearCode, gearSafety) = Kx11TelemetryMath.resolveDualSourceGear(
                selectionGearSlot.currentSample()?.value,
                currentGearSlot.currentSample()?.value,
            )
            val gearLabel = Kx11TelemetryMath.mapVehicleGearCode(resolvedGearCode)

            // 2. Continuous speed: strictly check freshness against monotonic nanos; only trusted
            //    Park zero speed is exempted while keeping its real timestamp intact.
            var resolvedSpeedKmh = 0f
            var resolvedSpeedTimeMs = -1L
            var stationaryParked = false
            var speedValid = false

            val cbSpeed = speedSample
            val cbEval = cbSpeed?.let {
                Kx11TelemetryMath.evaluateSpeedFreshness(it.value, gearLabel, it.timestampNanos, nowNanos)
            }
            if (cbSpeed != null && cbEval != null) {
                resolvedSpeedKmh = cbSpeed.value
                resolvedSpeedTimeMs = cbEval.first
                stationaryParked = cbEval.second
                speedValid = true
            } else {
                val syncProp = property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_VEHICLE_SPEED)
                val syncVal = syncProp?.let { value.invoke(it) } as? Float
                val syncTs = syncProp?.let { timestamp.invoke(it) } as? Long
                if (syncVal != null && syncVal.isFinite()) {
                    val kmh = Kx11TelemetryMath.speedMetersPerSecToKmh(syncVal)
                    val syncEval = Kx11TelemetryMath.evaluateSpeedFreshness(kmh, gearLabel, syncTs, nowNanos)
                    if (syncEval != null) {
                        resolvedSpeedKmh = kmh
                        resolvedSpeedTimeMs = syncEval.first
                        stationaryParked = syncEval.second
                        speedValid = true
                    }
                }
            }

            if (gearSafety == Kx11GearSafety.UNKNOWN && !speedValid) return null

            // 3. Honest live RPM with independent 2.5s freshness expiry and backoff if VHAL omits RPM.
            val cbRpm = rpmSample
            val freshCbRpm = cbRpm?.takeIf {
                Kx11TelemetryMath.freshContinuousTimestampMs(it.timestampNanos, nowNanos) != null
            }?.value
            val observedRpm = if (freshCbRpm != null) {
                consecutiveRpmSyncMisses = 0
                freshCbRpm
            } else {
                val shouldSyncPollRpm = consecutiveRpmSyncMisses < RPM_SYNC_BACKOFF_THRESHOLD ||
                    nowNanos - lastRpmSyncFallbackNanos >= SLOW_PROP_POLL_NS
                if (shouldSyncPollRpm) {
                    lastRpmSyncFallbackNanos = nowNanos
                    val prop = property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_ENGINE_RPM)
                    val ts = prop?.let { timestamp.invoke(it) } as? Long
                    val syncVal = if (Kx11TelemetryMath.freshContinuousTimestampMs(ts, nowNanos) != null) {
                        prop?.let { value.invoke(it) } as? Float
                    } else {
                        null
                    }
                    if (syncVal != null) {
                        consecutiveRpmSyncMisses = 0
                    } else if (consecutiveRpmSyncMisses < RPM_SYNC_BACKOFF_THRESHOLD) {
                        consecutiveRpmSyncMisses++
                    }
                    syncVal
                } else {
                    null
                }
            }
            val validRpm = Kx11TelemetryMath.liveRpmOrNull(observedRpm, resolvedSpeedKmh)

            // 4. Slow properties (fuel level & night mode): refresh every 10s to cut Binder load.
            if (lastSlowPollNanos == 0L || nowNanos - lastSlowPollNanos >= SLOW_PROP_POLL_NS) {
                lastSlowPollNanos = nowNanos
                (property(Float::class.javaObjectType, Kx11TelemetryMath.PROP_FUEL_LEVEL)
                    ?.let { value.invoke(it) } as? Float)
                    ?.let(Kx11TelemetryMath::fuelMillilitersToFraction)
                    ?.let { cachedFuelPct = it }
                readNightMode()?.let { cachedNightMode = it }
            }

            Kx11TelemetrySnapshot(
                speedKmh = resolvedSpeedKmh,
                speedValid = speedValid,
                rpm = validRpm,
                rpmFromLiveSensor = validRpm != null,
                gearCode = resolvedGearCode,
                gearLabel = gearLabel,
                gearSafety = gearSafety,
                fuelPct = cachedFuelPct,
                nightMode = cachedNightMode,
                updatedAtMs = resolvedSpeedTimeMs,
                stationaryParked = stationaryParked,
            )
        }.getOrNull()

        fun close() {
            val proxy = callbackProxy
            val unregister = unregisterMethod
            if (proxy != null && unregister != null) {
                runCatching { unregister.invoke(manager, proxy) }
            }
            disconnect(car)
        }

        companion object {
            private const val SENSOR_RATE_ONCHANGE = 0f
            private const val SENSOR_RATE_UI = 5f
            private const val SLOW_PROP_POLL_NS = 10_000_000_000L
            private const val RPM_SYNC_BACKOFF_THRESHOLD = 3

            private fun disconnect(car: Any) {
                runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
            }

            fun open(context: Context, onUrgentGearChange: () -> Unit = {}): PropertyReader? {
                val car = runCatching {
                    Class.forName("android.car.Car").getMethod("createCar", Context::class.java).invoke(null, context)
                }.getOrNull() ?: return null
                return try {
                    val manager = requireNotNull(car.javaClass.getMethod("getCarManager", String::class.java).invoke(car, "property"))
                    val get = manager.javaClass.getMethod("getProperty", Class::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    val getInt = runCatching {
                        manager.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    }.getOrNull()
                    val getBoolean = runCatching {
                        manager.javaClass.getMethod("getBooleanProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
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
                                    if (event != null && propIdMethod != null) {
                                        val pid = propIdMethod.invoke(event) as? Int ?: return@newProxyInstance null
                                        val st = statusMethod.invoke(event) as? Int ?: -1
                                        val pval = if (st == 0) valueMethod.invoke(event) else null
                                        val pts = timestampMethod.invoke(event) as? Long
                                        readerRef?.onPropertyEvent(pid, st, pval, pts)
                                    }
                                    null
                                }
                                "onErrorEvent" -> {
                                    val pid = args?.getOrNull(0) as? Int
                                    if (pid != null) readerRef?.onPropertyError(pid)
                                    null
                                }
                                else -> null
                            }
                        }
                        registerMethod = register
                    }
                    val activeProxy = proxy
                    val activeRegister = registerMethod
                    PropertyReader(car, manager, get, getInt, getBoolean, statusMethod, valueMethod, timestampMethod, activeProxy, unregisterMethod, onUrgentGearChange)
                        .also { reader ->
                            readerRef = reader
                            if (activeProxy != null && activeRegister != null) {
                                reader.selectionSubscribed = runCatching {
                                    activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_GEAR_SELECTION, SENSOR_RATE_ONCHANGE) as? Boolean
                                }.getOrNull() == true
                                reader.currentSubscribed = runCatching {
                                    activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_CURRENT_GEAR, SENSOR_RATE_ONCHANGE) as? Boolean
                                }.getOrNull() == true
                                runCatching { activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_VEHICLE_SPEED, SENSOR_RATE_UI) }
                                runCatching { activeRegister.invoke(manager, activeProxy, Kx11TelemetryMath.PROP_ENGINE_RPM, SENSOR_RATE_UI) }
                            }
                            reader.pollGearSynchronously()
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
        const val MAX_SPEED_AGE_NS = MAX_SPEED_AGE_MS * 1_000_000L
        const val MAX_AGE_MS = MAX_SPEED_AGE_MS
        private const val RETRY_MS = 5_000L
        private const val BATCH_READ_CMD = "cmd car_service get-property-value 0x11600207; " +
            "cmd car_service get-property-value 0x11600305; cmd car_service get-property-value 0x11400400; " +
            "cmd car_service get-property-value 0x11400401"

        internal fun visiblyChanged(previous: Kx11TelemetrySnapshot?, next: Kx11TelemetrySnapshot?): Boolean {
            if (previous == null || next == null) return previous != next
            return previous.speedValid != next.speedValid ||
                abs(previous.speedKmh - next.speedKmh) >= 0.25f ||
                previous.rpm != next.rpm ||
                previous.gearLabel != next.gearLabel ||
                previous.gearSafety != next.gearSafety ||
                abs(previous.fuelPct - next.fuelPct) >= 0.005f ||
                previous.nightMode != next.nightMode ||
                previous.tripDurationSec != next.tripDurationSec ||
                previous.rpmFromLiveSensor != next.rpmFromLiveSensor
        }
    }
}
