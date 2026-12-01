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
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * Full-screen 1920x720 QNX-harmonized cluster view for 2025 Geely Xingyue L (KX11_A2) Display 4.
 *
 * Supports two modes per the engineering specification (Document Section 4.2 & 4.3):
 * - **Mode A (Full-Screen Map Scrim Overlay)**: Transparent over the full-bleed 1920x720 CarPlay
 *   map TextureView, painting top (`y: 0..150`) and bottom (`y: 575..720`) edge scrims so QNX
 *   white digital speed and bottom RPM bar remain crisp over daytime maps, plus a subtle radial
 *   backing behind the QNX top-right TBT card when navigating.
 * - **Mode B (Native Dual-Wing Fusion)**: Full `#05070B -> #0B111C` canvas matching QNX black
 *   levels; center ADAS stage (`x: 680..1240`) left completely clean with a subtle bottom ambient
 *   rim glow; left wing (`x: 48..640`) shows CarPlay album art + track info + 10Hz-integrated
 *   trip stats (tabular numerals `tnum`); right-upper (`x: 1280..1872, y: 135..370`) smoothly
 *   fades out in 250 ms when navigating (and fades back in 2 s after navigation ends) so QNX TBT
 *   never collides; right-lower (`y: 385..595`) shows real gear, fuel level, and connection status.
 * - **1-Minute Pixel Calibration Grid**: Optional 100px grid + 4 colored 25%-alpha QNX exclusion
 *   boxes so one dashboard photo calibrates safe areas to ±5px.
 */
internal class Kx11DualWingClusterView(
    context: Context,
    private val onReverseGearChanged: (Boolean) -> Unit = {},
) : View(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var telemetryClient: Kx11VehicleTelemetryClient? = null
    private var stopThemeObserve: (() -> Unit)? = null
    private var stopMusicObserve: (() -> Unit)? = null
    private var lastReverseState = false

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

    // Reusable paints
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0BAC9")
        typeface = Typeface.SANS_SERIF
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

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val tempRect = RectF()

    init {
        setWillNotDraw(false)
        syncSettings()
    }

    fun setFullMapMode(enabled: Boolean) {
        if (fullMapMode == enabled) return
        fullMapMode = enabled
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
        postInvalidate()
    }

    private fun animateRightTopAlpha(target: Float) {
        rightTopAnimator?.cancel()
        if (rightTopAlpha == target) return
        val anim = ValueAnimator.ofFloat(rightTopAlpha, target).apply {
            duration = RIGHT_TOP_FADE_MS
            addUpdateListener {
                rightTopAlpha = it.animatedValue as Float
                invalidate()
            }
        }
        rightTopAnimator = anim
        anim.start()
    }

    private fun syncSettings() {
        calibrationGridEnabled = Kx11ClusterThemeSettings.calibrationGridEnabled(context)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        stopThemeObserve = Kx11ClusterThemeSettings.observe {
            mainHandler.post { syncSettings() }
        }
        stopMusicObserve = ClusterMusicState.observe { snap ->
            mainHandler.post {
                mediaTitle = snap.info.title.orEmpty()
                mediaArtist = snap.info.artist.orEmpty()
                mediaAlbumArt = snap.artwork?.takeIf { !it.isRecycled }
                invalidate()
            }
        }
        val client = Kx11VehicleTelemetryClient(context) {
            val next = telemetryClient?.snapshot()
            snapshot = next
            val reverse = next?.isReverseGear == true
            if (reverse != lastReverseState) {
                lastReverseState = reverse
                mainHandler.post { onReverseGearChanged(reverse) }
            }
            postInvalidate()
        }
        telemetryClient = client
        client.start()
    }

    override fun onDetachedFromWindow() {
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
        val snap = snapshot
        val night = snap?.nightMode == true

        // Seamless vertical dark background matching QNX black level (#05070B -> #0B111C)
        fillPaint.shader = darkBgShader
        canvas.drawRect(0f, 0f, Kx11ClusterSafeArea.WIDTH, Kx11ClusterSafeArea.HEIGHT, fillPaint)
        fillPaint.shader = null

        // Subtle ambient rim glow at bottom of Center ADAS Stage (x: 680..1240, zero borders)
        val stage = Kx11ClusterSafeArea.CENTER_ADAS_STAGE
        fillPaint.shader = if (night) adasNightGlowShader else adasDayGlowShader
        canvas.drawOval(stage.left + 20f, stage.bottom - 110f, stage.right - 20f, stage.bottom + 30f, fillPaint)
        fillPaint.shader = null

        drawLeftWing(canvas, snap)
        if (rightTopAlpha > 0.01f) {
            drawRightWingTop(canvas, snap, rightTopAlpha)
        }
        drawRightWingBottom(canvas, snap)
    }

    private fun drawLeftWing(canvas: Canvas, snap: Kx11TelemetrySnapshot?) {
        val wing = Kx11ClusterSafeArea.LEFT_WING_GOLD
        // Upper card: CarPlay Media (height 265px)
        val mediaRect = RectF(wing.left, wing.top, wing.right, wing.top + 265f)
        drawGlassCard(canvas, mediaRect)

        val artSize = 156f
        val artRect = RectF(mediaRect.left + 26f, mediaRect.top + 32f, mediaRect.left + 26f + artSize, mediaRect.top + 32f + artSize)
        val art = mediaAlbumArt
        if (art != null && !art.isRecycled) {
            canvas.drawBitmap(art, null, artRect, fillPaint)
        } else {
            fillPaint.color = Color.parseColor("#182235")
            canvas.drawRoundRect(artRect, 20f, 20f, fillPaint)
            subPaint.textSize = 24f
            subPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("CarPlay", artRect.centerX(), artRect.centerY() + 8f, subPaint)
            subPaint.textAlign = Paint.Align.LEFT
        }

        val textLeft = artRect.right + 24f
        val maxTextW = mediaRect.right - textLeft - 24f
        titlePaint.textSize = 32f
        val displayTitle = mediaTitle.ifBlank { "CarPlay 媒体待机" }
        val ellipsizedTitle = TextUtils.ellipsize(displayTitle, titlePaint, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(ellipsizedTitle, textLeft, mediaRect.top + 88f, titlePaint)

        subPaint.textSize = 24f
        val displayArtist = mediaArtist.ifBlank { "无线连接就绪" }
        val ellipsizedArtist = TextUtils.ellipsize(displayArtist, subPaint, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(ellipsizedArtist, textLeft, mediaRect.top + 132f, subPaint)

        // Sleek progress bar
        val barTop = mediaRect.bottom - 38f
        val barRect = RectF(mediaRect.left + 26f, barTop, mediaRect.right - 26f, barTop + 8f)
        fillPaint.color = Color.parseColor("#243248")
        canvas.drawRoundRect(barRect, 4f, 4f, fillPaint)
        if (mediaProgress > 0f) {
            val activeRect = RectF(barRect.left, barRect.top, barRect.left + barRect.width() * mediaProgress, barRect.bottom)
            fillPaint.color = Color.parseColor("#67B7FF")
            canvas.drawRoundRect(activeRect, 4f, 4f, fillPaint)
        }

        // Lower card: 10Hz Speed-Integrated Trip Stats Bar (tabular numerals)
        val tripRect = RectF(wing.left, mediaRect.bottom + 18f, wing.right, wing.bottom)
        drawGlassCard(canvas, tripRect)

        val colW = tripRect.width() / 3f
        val distStr = String.format(Locale.US, "%.1f km", snap?.tripDistanceKm ?: 0f)
        val durSec = snap?.tripDurationSec ?: 0L
        val durStr = String.format(Locale.US, "%02d:%02d", durSec / 60L, durSec % 60L)
        val avgStr = String.format(Locale.US, "%.0f km/h", snap?.tripAvgSpeedKmh ?: 0f)

        drawMetricColumn(canvas, tripRect.left, tripRect.top, colW, tripRect.height(), "本程里程", distStr)
        drawMetricColumn(canvas, tripRect.left + colW, tripRect.top, colW, tripRect.height(), "行驶时长", durStr)
        drawMetricColumn(canvas, tripRect.left + colW * 2f, tripRect.top, colW, tripRect.height(), "平均车速", avgStr)
    }

    private fun drawRightWingTop(canvas: Canvas, snap: Kx11TelemetrySnapshot?, alpha: Float) {
        val rect = Kx11ClusterSafeArea.RIGHT_WING_TOP_TBT
        val alphaInt = (alpha.coerceIn(0f, 1f) * 255).toInt()
        canvas.saveLayerAlpha(rect, alphaInt)
        drawGlassCard(canvas, rect)

        tabularPaint.textSize = 56f
        tabularPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(timeFormat.format(Date()), rect.left + 32f, rect.top + 96f, tabularPaint)

        subPaint.textSize = 24f
        subPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("日常巡航 · 导航开启时自动让位给原厂转向卡", rect.left + 32f, rect.top + 150f, subPaint)

        val liveRpm = snap?.rpm
        val statusText = if (liveRpm != null && snap.rpmFromLiveSensor) {
            String.format(Locale.US, "实测转速 %.0f RPM", liveRpm)
        } else {
            "转速与车速由原厂顶底栏实时呈现"
        }
        subPaint.textSize = 22f
        canvas.drawText(statusText, rect.left + 32f, rect.top + 194f, subPaint)
        canvas.restore()
    }

    private fun drawRightWingBottom(canvas: Canvas, snap: Kx11TelemetrySnapshot?) {
        val rect = Kx11ClusterSafeArea.RIGHT_WING_BOTTOM_STABLE
        drawGlassCard(canvas, rect)

        // Real gear badge (ON_CHANGE VHAL)
        val gear = snap?.gearLabel ?: "--"
        tabularPaint.textSize = 54f
        tabularPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("档位 $gear", rect.left + 32f, rect.top + 86f, tabularPaint)

        // Fuel bar if available
        val fuelPct = (snap?.fuelPct ?: 0f).coerceIn(0f, 1f)
        subPaint.textSize = 24f
        val fuelText = if (fuelPct > 0f) String.format(Locale.US, "油量参考 %.0f%%", fuelPct * 100f) else "车况通道已就绪"
        canvas.drawText(fuelText, rect.left + 32f, rect.top + 140f, subPaint)

        val barRect = RectF(rect.left + 32f, rect.top + 162f, rect.right - 32f, rect.top + 174f)
        fillPaint.color = Color.parseColor("#243248")
        canvas.drawRoundRect(barRect, 6f, 6f, fillPaint)
        if (fuelPct > 0f) {
            tempRect.set(barRect.left, barRect.top, barRect.left + barRect.width() * fuelPct, barRect.bottom)
            fillPaint.color = Color.parseColor("#4CE0B3")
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
        fillPaint.color = Color.parseColor("#CC111927")
        canvas.drawRoundRect(rect, 24f, 24f, fillPaint)
        strokePaint.color = Color.parseColor("#3367B7FF")
        strokePaint.strokeWidth = 2f
        canvas.drawRoundRect(rect, 24f, 24f, strokePaint)
    }

    /** 1-minute pixel calibration grid (Document Section 4.3). */
    private fun drawCalibrationGrid(canvas: Canvas) {
        // 100px fine gray grid
        strokePaint.color = Color.parseColor("#66CCCCCC")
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

        // 4 semi-transparent (25% alpha) colored exclusion boxes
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
    }
}
