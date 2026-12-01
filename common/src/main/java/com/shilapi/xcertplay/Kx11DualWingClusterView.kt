package com.shilapi.xcertplay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen 1920x720 QNX-harmonized cluster view for 2025 Geely Xingyue L (KX11_A2) Display 4.
 *
 * Snapdragon 8155 rendering optimizations:
 * - Zero `saveLayerAlpha` offscreen allocation at steady state (`rightTopAlpha >= 0.99f`);
 *   offscreen alpha layer is only used during the 250 ms TBT fade transition.
 * - Pre-computed layout `RectF`s, cached gradient `Shader`s, and cached formatted/ellipsized
 *   strings eliminate per-frame allocations inside `onDraw()`.
 * - Suppresses redundant `invalidate()` calls from media/telemetry updates while in full-map mode.
 * - Reports explicit 3-state [Kx11GearSafety] (`SAFE_NON_REVERSE / REVERSE / UNKNOWN`) so reverse
 *   or unknown gear never loses yield priority.
 */
internal class Kx11DualWingClusterView(
    context: Context,
    private val onGearSafetyChanged: (Kx11GearSafety) -> Unit = {},
) : View(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var telemetryClient: Kx11VehicleTelemetryClient? = null
    private var stopThemeObserve: (() -> Unit)? = null
    private var stopMusicObserve: (() -> Unit)? = null
    private var lastGearSafety: Kx11GearSafety = Kx11GearSafety.UNKNOWN

    @Volatile private var snapshot: Kx11TelemetrySnapshot? = null
    @Volatile private var mediaTitle: String = ""
    @Volatile private var mediaArtist: String = ""
    @Volatile private var mediaAlbumArt: Bitmap? = null
    @Volatile private var mediaProgress: Float = 0f

    internal var fullMapMode: Boolean = false
        private set
    internal var naviActive: Boolean = false
        private set
    internal var calibrationGridEnabled: Boolean = false
        private set
    internal var rightTopAlpha: Float = 1f
        private set

    private var rightTopAnimator: ValueAnimator? = null
    private val restoreRightTopTask = Runnable { animateRightTopAlpha(1f) }
    private val clockTickTask = Runnable {
        refreshClockText(force = true)
        if (!fullMapMode) invalidate()
        scheduleNextClockTick()
    }

    // Reusable paints
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 32f
    }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0BAC9")
        typeface = Typeface.SANS_SERIF
        textSize = 24f
    }
    private val tabularPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        fontFeatureSettings = "tnum"
    }
    private val gridLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D9FFFFFF")
        typeface = Typeface.MONOSPACE
        textSize = 18f
    }

    // Precomputed static layout rectangles (zero per-frame RectF allocations)
    private val mediaRect = RectF(
        Kx11ClusterSafeArea.LEFT_WING_GOLD.left,
        Kx11ClusterSafeArea.LEFT_WING_GOLD.top,
        Kx11ClusterSafeArea.LEFT_WING_GOLD.right,
        Kx11ClusterSafeArea.LEFT_WING_GOLD.top + 265f,
    )
    private val artRect = RectF(
        mediaRect.left + 26f,
        mediaRect.top + 32f,
        mediaRect.left + 26f + 156f,
        mediaRect.top + 32f + 156f,
    )
    private val mediaBarRect = RectF(
        mediaRect.left + 26f,
        mediaRect.bottom - 38f,
        mediaRect.right - 26f,
        mediaRect.bottom - 30f,
    )
    private val tripRect = RectF(
        Kx11ClusterSafeArea.LEFT_WING_GOLD.left,
        mediaRect.bottom + 18f,
        Kx11ClusterSafeArea.LEFT_WING_GOLD.right,
        Kx11ClusterSafeArea.LEFT_WING_GOLD.bottom,
    )
    private val fuelBarRect = RectF(
        Kx11ClusterSafeArea.RIGHT_WING_BOTTOM_STABLE.left + 32f,
        Kx11ClusterSafeArea.RIGHT_WING_BOTTOM_STABLE.top + 162f,
        Kx11ClusterSafeArea.RIGHT_WING_BOTTOM_STABLE.right - 32f,
        Kx11ClusterSafeArea.RIGHT_WING_BOTTOM_STABLE.top + 174f,
    )
    private val tempRect = RectF()

    // Cached formatted text to avoid per-frame String.format / Date / TextUtils.ellipsize allocations
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val reusableDate = Date()
    private var lastClockMinute: Long = -1L
    private var cachedClockText: String = "--:--"
    private var cachedRawTitle: String = ""
    private var cachedEllipsizedTitle: String = "CarPlay 媒体待机"
    private var cachedRawArtist: String = ""
    private var cachedEllipsizedArtist: String = "无线连接就绪"
    private var cachedDistTenth: Int = -1
    private var cachedDistText: String = "0.0 km"
    private var cachedDurSec: Long = -1L
    private var cachedDurText: String = "00:00"
    private var cachedAvgInt: Int = -1
    private var cachedAvgText: String = "0 km/h"
    private var cachedRpmInt: Int = Int.MIN_VALUE
    private var cachedRpmText: String = "转速与车速由原厂顶底栏实时呈现"
    private var cachedGearLabel: String = "--"
    private var cachedGearText: String = "档位 --"
    private var cachedFuelPctInt: Int = -1
    private var cachedFuelText: String = "车况通道已就绪"

    init {
        setWillNotDraw(false)
        refreshClockText(force = true)
        syncSettings()
    }

    fun setFullMapMode(enabled: Boolean) {
        if (fullMapMode == enabled) return
        fullMapMode = enabled
        if (enabled) {
            mainHandler.removeCallbacks(clockTickTask)
        } else if (isAttachedToWindow) {
            refreshClockText(force = true)
            scheduleNextClockTick()
        }
        invalidate()
    }

    fun setCalibrationGridEnabled(enabled: Boolean) {
        if (calibrationGridEnabled == enabled) return
        calibrationGridEnabled = enabled
        invalidate()
    }

    fun setNavigationActive(active: Boolean) {
        if (naviActive == active) return
        naviActive = active
        mainHandler.removeCallbacks(restoreRightTopTask)
        if (active) {
            animateRightTopAlpha(0f)
        } else {
            mainHandler.postDelayed(restoreRightTopTask, RIGHT_TOP_RESTORE_DELAY_MS)
        }
        invalidate()
    }

    fun updateMedia(title: String?, artist: String?, progress: Float = 0f, artwork: Bitmap? = null) {
        mediaTitle = title.orEmpty()
        mediaArtist = artist.orEmpty()
        mediaProgress = progress.coerceIn(0f, 1f)
        if (artwork != null) mediaAlbumArt = artwork
        if (!fullMapMode) postInvalidate()
    }

    private fun animateRightTopAlpha(target: Float) {
        rightTopAnimator?.cancel()
        if (rightTopAlpha == target) return
        val anim = ValueAnimator.ofFloat(rightTopAlpha, target).apply {
            duration = RIGHT_TOP_FADE_MS
            addUpdateListener {
                rightTopAlpha = it.animatedValue as Float
                if (!fullMapMode) invalidate()
            }
        }
        rightTopAnimator = anim
        anim.start()
    }

    private fun syncSettings() {
        calibrationGridEnabled = Kx11ClusterThemeSettings.calibrationGridEnabled(context)
        invalidate()
    }

    private fun scheduleNextClockTick() {
        mainHandler.removeCallbacks(clockTickTask)
        if (!isAttachedToWindow || fullMapMode) return
        val nowMs = System.currentTimeMillis()
        val delayMs = (60_000L - (nowMs % 60_000L)).coerceIn(1_000L, 60_000L)
        mainHandler.postDelayed(clockTickTask, delayMs)
    }

    private fun refreshClockText(force: Boolean) {
        val nowMs = System.currentTimeMillis()
        val minute = nowMs / 60_000L
        if (!force && minute == lastClockMinute) return
        lastClockMinute = minute
        reusableDate.time = nowMs
        cachedClockText = timeFormat.format(reusableDate)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshClockText(force = true)
        scheduleNextClockTick()
        stopThemeObserve = Kx11ClusterThemeSettings.observe {
            mainHandler.post { syncSettings() }
        }
        stopMusicObserve = ClusterMusicState.observe { snap ->
            mainHandler.post {
                mediaTitle = snap.info.title.orEmpty()
                mediaArtist = snap.info.artist.orEmpty()
                mediaAlbumArt = snap.artwork?.takeIf { !it.isRecycled }
                if (!fullMapMode) invalidate()
            }
        }
        val client = Kx11VehicleTelemetryClient(context) {
            val next = telemetryClient?.snapshot()
            snapshot = next
            val safety = next?.gearSafety ?: Kx11GearSafety.UNKNOWN
            if (safety != lastGearSafety) {
                lastGearSafety = safety
                mainHandler.post { onGearSafetyChanged(safety) }
            }
            if (!fullMapMode) postInvalidate()
        }
        telemetryClient = client
        client.start()
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(clockTickTask)
        mainHandler.removeCallbacks(restoreRightTopTask)
        rightTopAnimator?.cancel()
        rightTopAnimator = null
        stopThemeObserve?.invoke()
        stopThemeObserve = null
        stopMusicObserve?.invoke()
        stopMusicObserve = null
        telemetryClient?.stop()
        telemetryClient = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val sx = width / Kx11ClusterSafeArea.WIDTH
        val sy = height / Kx11ClusterSafeArea.HEIGHT
        canvas.save()
        canvas.scale(sx, sy)

        if (fullMapMode) {
            drawFullMapOverlay(canvas)
        } else {
            drawDualWingFusion(canvas)
        }

        if (calibrationGridEnabled) {
            drawCalibrationGrid(canvas)
        }
        canvas.restore()
    }

    private val topMapScrimShader: Shader by lazy {
        LinearGradient(
            0f, 0f, 0f, Kx11ClusterSafeArea.MAP_TOP_SCRIM_BOTTOM,
            Color.parseColor("#E6000000"), Color.TRANSPARENT, Shader.TileMode.CLAMP,
        )
    }
    private val bottomMapScrimShader: Shader by lazy {
        LinearGradient(
            0f, Kx11ClusterSafeArea.MAP_BOTTOM_SCRIM_TOP, 0f, Kx11ClusterSafeArea.HEIGHT,
            Color.TRANSPARENT, Color.parseColor("#E6000000"), Shader.TileMode.CLAMP,
        )
    }
    private val tbtBackingShader: Shader by lazy {
        val r = Kx11ClusterSafeArea.MAP_TBT_BACKING
        RadialGradient(
            r.centerX(), r.centerY(), maxOf(r.width(), r.height()) * 0.65f,
            Color.parseColor("#6605070B"), Color.TRANSPARENT, Shader.TileMode.CLAMP,
        )
    }
    private val darkBgShader: Shader by lazy {
        LinearGradient(
            0f, 0f, 0f, Kx11ClusterSafeArea.HEIGHT,
            Color.parseColor("#05070B"), Color.parseColor("#0B111C"), Shader.TileMode.CLAMP,
        )
    }
    private val adasDayGlowShader: Shader by lazy {
        val stage = Kx11ClusterSafeArea.CENTER_ADAS_STAGE
        RadialGradient(
            stage.centerX(), stage.bottom - 10f, 250f,
            0x447CC8FF, Color.TRANSPARENT, Shader.TileMode.CLAMP,
        )
    }
    private val adasNightGlowShader: Shader by lazy {
        val stage = Kx11ClusterSafeArea.CENTER_ADAS_STAGE
        RadialGradient(
            stage.centerX(), stage.bottom - 10f, 250f,
            0x267CC8FF, Color.TRANSPARENT, Shader.TileMode.CLAMP,
        )
    }

    /** Mode A: Full-screen CarPlay map edge scrims + subtle TBT backing. */
    private fun drawFullMapOverlay(canvas: Canvas) {
        fillPaint.shader = topMapScrimShader
        canvas.drawRect(0f, 0f, Kx11ClusterSafeArea.WIDTH, Kx11ClusterSafeArea.MAP_TOP_SCRIM_BOTTOM, fillPaint)

        fillPaint.shader = bottomMapScrimShader
        canvas.drawRect(
            0f,
            Kx11ClusterSafeArea.MAP_BOTTOM_SCRIM_TOP,
            Kx11ClusterSafeArea.WIDTH,
            Kx11ClusterSafeArea.HEIGHT,
            fillPaint,
        )

        if (naviActive) {
            fillPaint.shader = tbtBackingShader
            canvas.drawRect(Kx11ClusterSafeArea.MAP_TBT_BACKING, fillPaint)
        }
        fillPaint.shader = null
    }

    /** Mode B: Seamless dark QNX-harmonized dual-wing layout. */
    private fun drawDualWingFusion(canvas: Canvas) {
        val rawSnap = snapshot
        val freshSnap = rawSnap?.takeIf { it.isSpeedFreshAt(SystemClock.elapsedRealtime()) }
        val night = rawSnap?.nightMode == true

        // Seamless vertical dark background matching QNX black level (#05070B -> #0B111C)
        fillPaint.shader = darkBgShader
        canvas.drawRect(0f, 0f, Kx11ClusterSafeArea.WIDTH, Kx11ClusterSafeArea.HEIGHT, fillPaint)
        fillPaint.shader = null

        // Subtle ambient rim glow at bottom of Center ADAS Stage (x: 680..1240, zero borders)
        val stage = Kx11ClusterSafeArea.CENTER_ADAS_STAGE
        fillPaint.shader = if (night) adasNightGlowShader else adasDayGlowShader
        canvas.drawOval(stage.left + 20f, stage.bottom - 110f, stage.right - 20f, stage.bottom + 30f, fillPaint)
        fillPaint.shader = null

        drawLeftWing(canvas, freshSnap)
        if (rightTopAlpha > 0.01f) {
            drawRightWingTop(canvas, freshSnap, rightTopAlpha)
        }
        drawRightWingBottom(canvas, rawSnap)
    }

    private fun drawLeftWing(canvas: Canvas, snap: Kx11TelemetrySnapshot?) {
        // Upper card: CarPlay Media (height 265px)
        drawGlassCard(canvas, mediaRect)

        val art = mediaAlbumArt
        if (art != null && !art.isRecycled) {
            canvas.drawBitmap(art, null, artRect, fillPaint)
        } else {
            fillPaint.color = COLOR_ART_PLACEHOLDER
            canvas.drawRoundRect(artRect, 20f, 20f, fillPaint)
            subPaint.textSize = 24f
            subPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("CarPlay", artRect.centerX(), artRect.centerY() + 8f, subPaint)
            subPaint.textAlign = Paint.Align.LEFT
        }

        val textLeft = artRect.right + 24f
        val maxTextW = mediaRect.right - textLeft - 24f
        titlePaint.textSize = 32f
        val rawTitle = mediaTitle
        if (rawTitle != cachedRawTitle) {
            cachedRawTitle = rawTitle
            val displayTitle = rawTitle.ifBlank { "CarPlay 媒体待机" }
            cachedEllipsizedTitle = TextUtils.ellipsize(displayTitle, titlePaint, maxTextW, TextUtils.TruncateAt.END).toString()
        }
        canvas.drawText(cachedEllipsizedTitle, textLeft, mediaRect.top + 88f, titlePaint)

        subPaint.textSize = 24f
        val rawArtist = mediaArtist
        if (rawArtist != cachedRawArtist) {
            cachedRawArtist = rawArtist
            val displayArtist = rawArtist.ifBlank { "无线连接就绪" }
            cachedEllipsizedArtist = TextUtils.ellipsize(displayArtist, subPaint, maxTextW, TextUtils.TruncateAt.END).toString()
        }
        canvas.drawText(cachedEllipsizedArtist, textLeft, mediaRect.top + 132f, subPaint)

        // Sleek progress bar
        fillPaint.color = COLOR_BAR_TRACK
        canvas.drawRoundRect(mediaBarRect, 4f, 4f, fillPaint)
        if (mediaProgress > 0f) {
            tempRect.set(
                mediaBarRect.left,
                mediaBarRect.top,
                mediaBarRect.left + mediaBarRect.width() * mediaProgress,
                mediaBarRect.bottom,
            )
            fillPaint.color = COLOR_MEDIA_PROGRESS
            canvas.drawRoundRect(tempRect, 4f, 4f, fillPaint)
        }

        // Lower card: Speed-Integrated Trip Stats Bar (tabular numerals)
        drawGlassCard(canvas, tripRect)

        val colW = tripRect.width() / 3f
        val distTenth = ((snap?.tripDistanceKm ?: 0f) * 10f).roundToInt()
        if (distTenth != cachedDistTenth) {
            cachedDistTenth = distTenth
            cachedDistText = String.format(Locale.US, "%.1f km", distTenth / 10f)
        }
        val durSec = snap?.tripDurationSec ?: 0L
        if (durSec != cachedDurSec) {
            cachedDurSec = durSec
            cachedDurText = String.format(Locale.US, "%02d:%02d", durSec / 60L, durSec % 60L)
        }
        val avgInt = (snap?.tripAvgSpeedKmh ?: 0f).roundToInt()
        if (avgInt != cachedAvgInt) {
            cachedAvgInt = avgInt
            cachedAvgText = "$avgInt km/h"
        }

        drawMetricColumn(canvas, tripRect.left, tripRect.top, colW, tripRect.height(), "本程里程", cachedDistText)
        drawMetricColumn(canvas, tripRect.left + colW, tripRect.top, colW, tripRect.height(), "行驶时长", cachedDurText)
        drawMetricColumn(canvas, tripRect.left + colW * 2f, tripRect.top, colW, tripRect.height(), "平均车速", cachedAvgText)
    }

    private fun drawRightWingTop(canvas: Canvas, snap: Kx11TelemetrySnapshot?, alpha: Float) {
        val rect = Kx11ClusterSafeArea.RIGHT_WING_TOP_TBT
        // Avoid steady-state offscreen layer allocation (~0.53 MiB RGBA): only use saveLayerAlpha
        // during the 250 ms fade transition (alpha in 0.01..0.99).
        val useOffscreenLayer = alpha < 0.99f
        val savedLayer = if (useOffscreenLayer) {
            val alphaInt = (alpha.coerceIn(0f, 1f) * 255).toInt()
            canvas.saveLayerAlpha(rect, alphaInt)
        } else {
            -1
        }
        drawGlassCard(canvas, rect)

        refreshClockText(force = false)
        tabularPaint.textSize = 56f
        tabularPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedClockText, rect.left + 32f, rect.top + 96f, tabularPaint)

        subPaint.textSize = 24f
        subPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("日常巡航 · 导航开启时自动让位给原厂转向卡", rect.left + 32f, rect.top + 150f, subPaint)

        val liveRpm = snap?.rpm
        val rpmKey = if (liveRpm != null && snap.rpmFromLiveSensor) liveRpm.roundToInt() else -1
        if (rpmKey != cachedRpmInt) {
            cachedRpmInt = rpmKey
            cachedRpmText = if (rpmKey >= 0) "实测转速 $rpmKey RPM" else "转速与车速由原厂顶底栏实时呈现"
        }
        subPaint.textSize = 22f
        canvas.drawText(cachedRpmText, rect.left + 32f, rect.top + 194f, subPaint)
        if (useOffscreenLayer) {
            canvas.restoreToCount(savedLayer)
        }
    }

    private fun drawRightWingBottom(canvas: Canvas, snap: Kx11TelemetrySnapshot?) {
        val rect = Kx11ClusterSafeArea.RIGHT_WING_BOTTOM_STABLE
        drawGlassCard(canvas, rect)

        val gear = snap?.gearLabel ?: "--"
        if (gear != cachedGearLabel) {
            cachedGearLabel = gear
            cachedGearText = "档位 $gear"
        }
        tabularPaint.textSize = 54f
        tabularPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedGearText, rect.left + 32f, rect.top + 86f, tabularPaint)

        val fuelPct = (snap?.fuelPct ?: 0f).coerceIn(0f, 1f)
        val fuelInt = (fuelPct * 100f).roundToInt()
        if (fuelInt != cachedFuelPctInt) {
            cachedFuelPctInt = fuelInt
            cachedFuelText = if (fuelInt > 0) "油量参考 $fuelInt%" else "车况通道已就绪"
        }
        subPaint.textSize = 24f
        canvas.drawText(cachedFuelText, rect.left + 32f, rect.top + 140f, subPaint)

        fillPaint.color = COLOR_BAR_TRACK
        canvas.drawRoundRect(fuelBarRect, 6f, 6f, fillPaint)
        if (fuelPct > 0f) {
            tempRect.set(
                fuelBarRect.left,
                fuelBarRect.top,
                fuelBarRect.left + fuelBarRect.width() * fuelPct,
                fuelBarRect.bottom,
            )
            fillPaint.color = COLOR_FUEL_FILL
            canvas.drawRoundRect(tempRect, 6f, 6f, fillPaint)
        }
    }

    private fun drawMetricColumn(
        canvas: Canvas,
        left: Float,
        top: Float,
        w: Float,
        h: Float,
        label: String,
        value: String,
    ) {
        val cx = left + w / 2f
        subPaint.textSize = 22f
        subPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, cx, top + h * 0.38f, subPaint)

        tabularPaint.textSize = 32f
        tabularPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(value, cx, top + h * 0.74f, tabularPaint)

        subPaint.textAlign = Paint.Align.LEFT
        tabularPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawGlassCard(canvas: Canvas, rect: RectF) {
        fillPaint.shader = null
        fillPaint.color = COLOR_GLASS_FILL
        canvas.drawRoundRect(rect, 24f, 24f, fillPaint)
        strokePaint.color = COLOR_GLASS_STROKE
        strokePaint.strokeWidth = 2f
        canvas.drawRoundRect(rect, 24f, 24f, strokePaint)
    }

    /** 1-minute pixel calibration grid (Document Section 4.3). */
    private fun drawCalibrationGrid(canvas: Canvas) {
        strokePaint.color = COLOR_GRID_LINE
        strokePaint.strokeWidth = 1.5f
        var x = 100f
        while (x < Kx11ClusterSafeArea.WIDTH) {
            canvas.drawLine(x, 0f, x, Kx11ClusterSafeArea.HEIGHT, strokePaint)
            canvas.drawText("x=${x.toInt()}", x + 4f, 26f, gridLabelPaint)
            x += 100f
        }
        var y = 100f
        while (y < Kx11ClusterSafeArea.HEIGHT) {
            canvas.drawLine(0f, y, Kx11ClusterSafeArea.WIDTH, y, strokePaint)
            canvas.drawText("y=${y.toInt()}", 8f, y - 6f, gridLabelPaint)
            y += 100f
        }

        drawExclusionBox(canvas, Kx11ClusterSafeArea.TOP_BANNER, 0x40FF3B30, "TOP BAN 0..135")
        drawExclusionBox(canvas, Kx11ClusterSafeArea.BOTTOM_BANNER, 0x40007AFF, "BOTTOM BAN 615..720")
        drawExclusionBox(canvas, Kx11ClusterSafeArea.CENTER_ADAS_STAGE, 0x4034C759, "ADAS 680..1240")
        drawExclusionBox(canvas, Kx11ClusterSafeArea.RIGHT_WING_TOP_TBT, 0x40FFCC00, "TBT 1280..1872, 135..370")
    }

    private fun drawExclusionBox(canvas: Canvas, rect: RectF, colorArgb: Int, label: String) {
        fillPaint.shader = null
        fillPaint.color = colorArgb
        canvas.drawRect(rect, fillPaint)
        strokePaint.color = colorArgb or (0xFF shl 24)
        strokePaint.strokeWidth = 2f
        canvas.drawRect(rect, strokePaint)
        canvas.drawText(label, rect.left + 12f, min(rect.bottom - 10f, rect.top + 32f), gridLabelPaint)
    }

    companion object {
        const val RIGHT_TOP_FADE_MS = 250L
        const val RIGHT_TOP_RESTORE_DELAY_MS = 2_000L
        private const val COLOR_ART_PLACEHOLDER = 0xFF182235.toInt()
        private const val COLOR_BAR_TRACK = 0xFF243248.toInt()
        private const val COLOR_MEDIA_PROGRESS = 0xFF67B7FF.toInt()
        private const val COLOR_FUEL_FILL = 0xFF4CE0B3.toInt()
        private const val COLOR_GLASS_FILL = 0xCC111927.toInt()
        private const val COLOR_GLASS_STROKE = 0x3367B7FF
        private const val COLOR_GRID_LINE = 0x66CCCCCC
    }
}
