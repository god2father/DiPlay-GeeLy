package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import com.shilapi.xcertplay.host.R
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Draws a cached dial face, a separately refreshed album panel, and damped live needles. */
internal class Kx11ThemedClusterView(
    context: Context,
    private val onGearSafetyChanged: (Kx11GearSafety) -> Unit = {},
) : View(context) {
    private val telemetry: Kx11VehicleTelemetryClient = Kx11VehicleTelemetryClient(context) {
        post(refreshTelemetry)
    }
    private var stopThemeObserve: (() -> Unit)? = null
    private var stopMusicObserve: (() -> Unit)? = null
    private var lastGearSafety: Kx11GearSafety = Kx11GearSafety.UNKNOWN

    private var theme: Kx11ClusterTheme = Kx11ClusterThemeSettings.selectedTheme(context)
    private var music = ClusterMusicState.Snapshot()
    private var mapActive = false
    private var attached = false
    private var frameScheduled = false

    // Static offscreen layer cache
    private var staticCache: Bitmap? = null
    private var staticCacheDirty = true

    // Smoothed physics needles
    private var smoothSpeed = 0f
    private var smoothRpm = 800f
    private var smoothPowerReserve = 100f
    private var smoothSaabTachAlpha = 0.08f

    // Reusable drawing objects (zero per-frame allocations on hot paths)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val needlePath = Path()
    private val clipPath = Path()
    private val rectF = RectF()
    private val srcRect = Rect()
    private val dstRectF = RectF()

    private val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val speedText = Array(261) { it.toString() }
    private val tachLabels = Array(9) { it.toString() }
    private var musicDirty = true
    private var reserveText = ""
    private var lastReserve = -1
    private var lastGear = ""
    private val refreshTelemetry: Runnable = Runnable {
        val safety = telemetry.snapshot()?.gearSafety ?: Kx11GearSafety.UNKNOWN
        if (safety != lastGearSafety) {
            lastGearSafety = safety
            onGearSafetyChanged(safety)
        }
        if (attached && isShown) {
            wakeAnimation()
            armExpiry()
        }
    }
    private val expireTelemetry: Runnable = Runnable {
        invalidate()
    }

    private fun armExpiry() {
        removeCallbacks(expireTelemetry)
        val snap = telemetry.snapshot() ?: return
        if (!snap.speedValid || snap.stationaryParked) return
        val remaining = snap.updatedAtMs + Kx11VehicleTelemetryClient.MAX_AGE_MS - SystemClock.elapsedRealtime()
        if (remaining > 0L) {
            postDelayed(expireTelemetry, remaining)
        } else {
            invalidate()
        }
    }

    private val frameTick = Runnable {
        frameScheduled = false
        if (!attached || !isShown) return@Runnable
        val stillMoving = stepPhysics()
        invalidate()
        if (stillMoving) scheduleNextFrame()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    fun setMapActive(active: Boolean) {
        if (mapActive == active) return
        mapActive = active
        markStaticDirtyAndRedraw()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            releaseStaticCache()
            staticCacheDirty = true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        theme = Kx11ClusterThemeSettings.selectedTheme(context)
        staticCacheDirty = true
        stopThemeObserve = Kx11ClusterThemeSettings.observe {
            post {
                val next = Kx11ClusterThemeSettings.selectedTheme(context)
                if (theme != next) {
                    theme = next
                    markStaticDirtyAndRedraw()
                }
            }
        }
        stopMusicObserve = ClusterMusicState.observe { snap ->
            post {
                if (!attached) return@post
                val changed = music.info.title != snap.info.title || music.info.artist != snap.info.artist || music.artwork !== snap.artwork
                music = snap
                if (changed && !mapActive) {
                    musicDirty = true
                    invalidate()
                }
            }
        }
        if (isShown) telemetry.start()
        wakeAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!attached) return
        if (isVisible) {
            telemetry.start()
            wakeAnimation()
        } else {
            stopTelemetry()
        }
    }

    private fun stopTelemetry() {
        telemetry.stop()
        removeCallbacks(expireTelemetry)
        removeCallbacks(refreshTelemetry)
        removeCallbacks(frameTick)
        frameScheduled = false
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopTelemetry()
        stopThemeObserve?.invoke()
        stopThemeObserve = null
        stopMusicObserve?.invoke()
        stopMusicObserve = null
        releaseStaticCache()
        super.onDetachedFromWindow()
    }

    private fun markStaticDirtyAndRedraw() {
        staticCacheDirty = true
        invalidate()
        wakeAnimation()
    }

    private fun wakeAnimation() {
        if (!attached || !isShown) return
        invalidate()
        scheduleNextFrame()
    }

    private fun scheduleNextFrame() {
        if (!attached || frameScheduled) return
        frameScheduled = true
        postDelayed(frameTick, FRAME_INTERVAL_MS)
    }

    private fun releaseStaticCache() {
        staticCache?.let { if (!it.isRecycled) it.recycle() }
        staticCache = null
    }

    /** Advances needle damping and returns true if another animation frame is needed. */
    private fun stepPhysics(): Boolean {
        val snap = telemetry.snapshot() ?: return false
        val targetRpm = snap.rpm ?: 0f
        smoothSpeed += (snap.speedKmh - smoothSpeed) * NEEDLE_DAMPING
        smoothRpm += (targetRpm - smoothRpm) * NEEDLE_DAMPING
        val targetReserve = (100f - (snap.speedKmh / 240f).coerceIn(0f, 1f) * 60f).coerceIn(0f, 100f)
        smoothPowerReserve += (targetReserve - smoothPowerReserve) * 0.24f
        val saabTargetAlpha = if (smoothRpm >= SAAB_WAKE_RPM) 1f else 0.08f
        smoothSaabTachAlpha += (saabTargetAlpha - smoothSaabTachAlpha) * 0.22f

        val speedMoving = abs(snap.speedKmh - smoothSpeed) > 0.15f
        val rpmMoving = abs(targetRpm - smoothRpm) > 12f
        val reserveMoving = theme == Kx11ClusterTheme.ROLLS_ROYCE && abs(targetReserve - smoothPowerReserve) > 0.2f
        val saabMoving = theme == Kx11ClusterTheme.SAAB_NIGHT_PANEL && abs(saabTargetAlpha - smoothSaabTachAlpha) > 0.015f

        if (!speedMoving) smoothSpeed = snap.speedKmh
        if (!rpmMoving) smoothRpm = targetRpm
        if (!reserveMoving) smoothPowerReserve = targetReserve
        if (!saabMoving) smoothSaabTachAlpha = saabTargetAlpha

        return speedMoving || rpmMoving || reserveMoving || saabMoving
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val cache = ensureStaticCache(width, height)
        if (cache != null) {
            dstRectF.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawBitmap(cache, null, dstRectF, null)
        } else {
            // Safe fallback if low memory prevented offscreen bitmap allocation
            canvas.save()
            canvas.scale(width / BASE_W, height / BASE_H)
            drawStaticLayer(canvas)
            if (!mapActive) drawMusicCenterStage(canvas, accentColor())
            canvas.restore()
        }

        // Dynamic layer: only needles and live numeric readouts (ultra-fast per-frame pass)
        val snap = telemetry.snapshot()?.takeIf { it.isSpeedFreshAt(SystemClock.elapsedRealtime()) }
        canvas.save()
        canvas.scale(width / BASE_W, height / BASE_H)
        if (snap == null) {
            textPaint.color = Color.WHITE
            textPaint.typeface = Typeface.MONOSPACE
            textPaint.textSize = 44f
            canvas.drawText("—", LEFT_CX, DIAL_CY, textPaint)
            canvas.drawText("—", RIGHT_CX, DIAL_CY, textPaint)
        } else {
            if (!snap.rpmFromLiveSensor) {
                textPaint.typeface = Typeface.MONOSPACE
                textPaint.textSize = 20f
                textPaint.color = Color.LTGRAY
                canvas.drawText("RPM --", RIGHT_CX, DIAL_CY + 148f, textPaint)
            }
            when (theme) {
                Kx11ClusterTheme.DUAL_WING_FUSION,
                Kx11ClusterTheme.SINGER_HERITAGE -> drawSingerDynamic(canvas, snap)
                Kx11ClusterTheme.PORSCHE_911 -> drawPorscheDynamic(canvas, snap)
                Kx11ClusterTheme.ROLLS_ROYCE -> drawRollsDynamic(canvas, snap)
                Kx11ClusterTheme.SAAB_NIGHT_PANEL -> drawSaabDynamic(canvas, snap)
            }
        }
        canvas.restore()
    }

    private fun ensureStaticCache(w: Int, h: Int): Bitmap? {
        val existing = staticCache
        if (!staticCacheDirty && (mapActive || !musicDirty) && existing != null && !existing.isRecycled &&
            existing.width == w && existing.height == h
        ) {
            return existing
        }
        if (existing != null && (existing.isRecycled || existing.width != w || existing.height != h)) {
            releaseStaticCache()
        }
        val bmp = staticCache ?: runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null
        staticCache = bmp
        val offscreen = Canvas(bmp)
        offscreen.scale(w / BASE_W, h / BASE_H)
        if (staticCacheDirty || existing !== bmp) {
            bmp.eraseColor(Color.TRANSPARENT)
            drawStaticLayer(offscreen)
        }
        if (!mapActive) drawMusicCenterStage(offscreen, accentColor())
        musicDirty = false
        staticCacheDirty = false
        return bmp
    }

    private fun drawStaticLayer(canvas: Canvas) {
        when (theme) {
            Kx11ClusterTheme.DUAL_WING_FUSION,
            Kx11ClusterTheme.SINGER_HERITAGE -> drawSingerStatic(canvas)
            Kx11ClusterTheme.PORSCHE_911 -> drawPorscheStatic(canvas)
            Kx11ClusterTheme.ROLLS_ROYCE -> drawRollsStatic(canvas)
            Kx11ClusterTheme.SAAB_NIGHT_PANEL -> drawSaabStatic(canvas)
        }
    }

    // -------------------------------------------------------------------------
    // Backdrop & Center Stage (Static Layer)
    // -------------------------------------------------------------------------

    private fun drawBackdropWithCenterCutout(canvas: Canvas, bgColor: Int, accentColor: Int) {
        if (!mapActive) {
            paint.shader = null
            paint.color = bgColor
            canvas.drawRect(0f, 0f, BASE_W, BASE_H, paint)
            return
        }

        paint.shader = null
        paint.color = bgColor
        canvas.drawRect(0f, 0f, STAGE_LEFT, BASE_H, paint)
        canvas.drawRect(STAGE_RIGHT, 0f, BASE_W, BASE_H, paint)
        canvas.drawRect(STAGE_LEFT, 0f, STAGE_RIGHT, STAGE_TOP, paint)
        canvas.drawRect(STAGE_LEFT, STAGE_BOTTOM, STAGE_RIGHT, BASE_H, paint)

        val clearBg = bgColor and 0x00FFFFFF
        paint.shader = LinearGradient(
            STAGE_LEFT, 0f, STAGE_LEFT + FEATHER_W, 0f,
            bgColor, clearBg, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(STAGE_LEFT, STAGE_TOP, STAGE_LEFT + FEATHER_W, STAGE_BOTTOM, paint)

        paint.shader = LinearGradient(
            STAGE_RIGHT - FEATHER_W, 0f, STAGE_RIGHT, 0f,
            clearBg, bgColor, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(STAGE_RIGHT - FEATHER_W, STAGE_TOP, STAGE_RIGHT, STAGE_BOTTOM, paint)
        paint.shader = null

        strokePaint.color = (accentColor and 0x00FFFFFF) or 0x55000000
        strokePaint.strokeWidth = 2f
        canvas.drawLine(STAGE_LEFT + 16f, STAGE_TOP, STAGE_RIGHT - 16f, STAGE_TOP, strokePaint)
        canvas.drawLine(STAGE_LEFT + 16f, STAGE_BOTTOM, STAGE_RIGHT - 16f, STAGE_BOTTOM, strokePaint)
    }

    private fun accentColor(): Int = when (theme) {
        Kx11ClusterTheme.DUAL_WING_FUSION -> Color.rgb(103, 183, 255)
        Kx11ClusterTheme.SINGER_HERITAGE -> Color.rgb(74, 222, 128)
        Kx11ClusterTheme.PORSCHE_911 -> Color.rgb(250, 204, 21)
        Kx11ClusterTheme.ROLLS_ROYCE -> Color.rgb(214, 185, 130)
        Kx11ClusterTheme.SAAB_NIGHT_PANEL -> Color.rgb(16, 185, 129)
    }

    private fun drawMusicCenterStage(canvas: Canvas, accentColor: Int) {
        val cx = BASE_W / 2f
        val cy = BASE_H / 2f
        paint.shader = null
        paint.color = Color.BLACK
        canvas.drawRect(STAGE_LEFT, STAGE_TOP, STAGE_RIGHT, STAGE_BOTTOM, paint)
        val glow = (accentColor and 0x00FFFFFF) or 0x33000000
        paint.shader = RadialGradient(
            cx, cy - 30f, 340f,
            intArrayOf(glow, Color.rgb(10, 12, 18), Color.rgb(5, 6, 9)),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP,
        )
        rectF.set(STAGE_LEFT, STAGE_TOP, STAGE_RIGHT, STAGE_BOTTOM)
        canvas.drawRoundRect(rectF, 24f, 24f, paint)
        paint.shader = null

        val info = music.info
        val title = info.title?.takeIf { it.isNotBlank() }
        val artist = info.artist?.takeIf { it.isNotBlank() }
        val artwork: Bitmap? = music.artwork?.takeIf { !it.isRecycled }

        val artSize = 236f
        val artLeft = cx - artSize / 2f
        val artTop = STAGE_TOP + 68f

        if (artwork != null) {
            canvas.save()
            clipPath.reset()
            dstRectF.set(artLeft, artTop, artLeft + artSize, artTop + artSize)
            clipPath.addRoundRect(dstRectF, 22f, 22f, Path.Direction.CW)
            canvas.clipPath(clipPath)
            srcRect.set(0, 0, artwork.width, artwork.height)
            canvas.drawBitmap(artwork, srcRect, dstRectF, bitmapPaint)
            canvas.restore()

            strokePaint.color = Color.argb(68, 255, 255, 255)
            strokePaint.strokeWidth = 2f
            canvas.drawRoundRect(dstRectF, 22f, 22f, strokePaint)
        } else {
            val discCy = artTop + artSize / 2f
            paint.color = Color.rgb(18, 21, 28)
            canvas.drawCircle(cx, discCy, artSize * 0.44f, paint)
            strokePaint.color = (accentColor and 0x00FFFFFF) or 0x77000000
            strokePaint.strokeWidth = 2.5f
            canvas.drawCircle(cx, discCy, artSize * 0.44f, strokePaint)
            canvas.drawCircle(cx, discCy, artSize * 0.16f, strokePaint)
            textPaint.color = accentColor
            textPaint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textPaint.textSize = 28f
            canvas.drawText("♪", cx, discCy + 10f, textPaint)
        }

        val titleY = artTop + artSize + 56f
        textPaint.typeface = mediumTypeface
        textPaint.color = Color.rgb(245, 247, 250)
        textPaint.textSize = 28f
        canvas.drawText(ellipsize(title ?: context.getString(R.string.carplay_connected), 18), cx, titleY, textPaint)

        textPaint.typeface = Typeface.DEFAULT
        textPaint.color = Color.rgb(156, 163, 175)
        textPaint.textSize = 20f
        canvas.drawText(ellipsize(artist.orEmpty(), 24), cx, titleY + 36f, textPaint)

        paint.color = (accentColor and 0x00FFFFFF) or 0xAA000000.toInt()
        rectF.set(cx - 52f, titleY + 58f, cx + 52f, titleY + 62f)
        canvas.drawRoundRect(rectF, 2f, 2f, paint)
    }

    // -------------------------------------------------------------------------
    // Theme 1: Singer Porsche 911 Heritage (Static + Dynamic)
    // -------------------------------------------------------------------------

    private fun drawSingerStatic(canvas: Canvas) {
        val green = Color.rgb(74, 222, 128)
        val softGreen = Color.rgb(134, 239, 172)
        drawBackdropWithCenterCutout(canvas, Color.rgb(5, 7, 6), green)
        drawSingerDialStatic(canvas, LEFT_CX, DIAL_CY, DIAL_R, isRpm = false, green, softGreen)
        drawSingerDialStatic(canvas, RIGHT_CX, DIAL_CY, DIAL_R, isRpm = true, green, softGreen)
    }

    private fun drawSingerDialStatic(canvas: Canvas, cx: Float, cy: Float, r: Float, isRpm: Boolean, green: Int, softGreen: Int) {
        drawMetallicBezel(canvas, cx, cy, r, 13f, Color.rgb(231, 229, 228), Color.rgb(68, 64, 60))
        drawDialFace(canvas, cx, cy, r, Color.rgb(22, 25, 23), Color.rgb(6, 8, 7))
        strokePaint.color = Color.argb(58, 74, 222, 128)
        strokePaint.strokeWidth = 1.6f
        canvas.drawCircle(cx, cy, r - 10f, strokePaint)

        val startDeg = 134f
        val sweepDeg = 272f
        val maxVal = if (isRpm) 8f else 260f
        val steps = if (isRpm) 40 else 52
        for (i in 0..steps) {
            val frac = i / steps.toFloat()
            val value = frac * maxVal
            val rad = Math.toRadians((startDeg + frac * sweepDeg).toDouble())
            val major = if (isRpm) (i % 5 == 0) else (i % 4 == 0)
            val red = isRpm && value >= 6.8f
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            strokePaint.color = when {
                red -> Color.rgb(239, 68, 68)
                major -> green
                else -> Color.argb(110, 134, 239, 172)
            }
            strokePaint.strokeWidth = if (major) 3.2f else 1.5f
            canvas.drawLine(
                cx + cosA * (r - 14f), cy + sinA * (r - 14f),
                cx + cosA * (r - if (major) 36f else 23f), cy + sinA * (r - if (major) 36f else 23f),
                strokePaint,
            )
            if (major) {
                textPaint.color = if (red) Color.rgb(248, 113, 113) else softGreen
                textPaint.typeface = mediumTypeface
                textPaint.textSize = if (isRpm) 32f else 24f
                canvas.drawText(value.roundToInt().toString(), cx + cosA * (r - 62f), cy + sinA * (r - 62f) + 10f, textPaint)
            }
        }
        textPaint.color = Color.argb(190, 134, 239, 172)
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = 14f
        canvas.drawText(if (isRpm) "RPM × 1000 · HERITAGE" else "KM/H · HERITAGE 1964", cx, cy - 76f, textPaint)

        paint.shader = null
        paint.color = Color.rgb(4, 6, 5)
        rectF.set(cx - 58f, cy + 72f, cx + 58f, cy + 120f)
        canvas.drawRoundRect(rectF, 8f, 8f, paint)
        strokePaint.color = Color.argb(110, 214, 211, 209)
        strokePaint.strokeWidth = 1.6f
        canvas.drawRoundRect(rectF, 8f, 8f, strokePaint)
    }

    private fun drawSingerDynamic(canvas: Canvas, snap: Kx11TelemetrySnapshot) {
        val orangeTip = Color.rgb(249, 115, 22)
        textPaint.color = Color.rgb(220, 252, 231)
        textPaint.typeface = Typeface.MONOSPACE
        textPaint.textSize = 32f
        canvas.drawText(speedText[snap.speedKmh.roundToInt().coerceIn(0, 260)], LEFT_CX, DIAL_CY + 107f, textPaint)
        canvas.drawText(snap.gearLabel, RIGHT_CX, DIAL_CY + 107f, textPaint)

        val spdDeg = 134f + (smoothSpeed.coerceIn(0f, 260f) / 260f) * 272f
        val rpmDeg = 134f + ((smoothRpm / 1000f).coerceIn(0f, 8f) / 8f) * 272f
        drawFacetedNeedle(canvas, LEFT_CX, DIAL_CY, DIAL_R - 24f, 34f, spdDeg, Color.rgb(248, 250, 252), Color.rgb(203, 213, 225), orangeTip, 20f)
        drawFacetedNeedle(canvas, RIGHT_CX, DIAL_CY, DIAL_R - 24f, 34f, rpmDeg, Color.rgb(248, 250, 252), Color.rgb(203, 213, 225), orangeTip, 20f)
    }

    // -------------------------------------------------------------------------
    // Theme 2: Porsche 911 Classic Pods (Static + Dynamic)
    // -------------------------------------------------------------------------

    private fun drawPorscheStatic(canvas: Canvas) {
        val racingYellow = Color.rgb(250, 204, 21)
        drawBackdropWithCenterCutout(canvas, Color.rgb(7, 9, 13), racingYellow)
        drawPorschePodStatic(canvas, LEFT_CX, DIAL_CY, DIAL_R, isRpm = false, racingYellow)
        drawPorschePodStatic(canvas, RIGHT_CX, DIAL_CY, DIAL_R, isRpm = true, racingYellow)
    }

    private fun drawPorschePodStatic(canvas: Canvas, cx: Float, cy: Float, r: Float, isRpm: Boolean, yellow: Int) {
        drawMetallicBezel(canvas, cx, cy, r, 15f, Color.rgb(226, 232, 240), Color.rgb(30, 41, 59))
        drawDialFace(canvas, cx, cy, r, Color.rgb(24, 28, 36), Color.rgb(8, 10, 14))

        val startDeg = 135f
        val sweepDeg = 270f
        val maxVal = if (isRpm) 8f else 260f
        val steps = if (isRpm) 40 else 52
        if (isRpm) {
            strokePaint.color = Color.rgb(220, 38, 38)
            strokePaint.strokeWidth = 10f
            rectF.set(cx - r + 20f, cy - r + 20f, cx + r - 20f, cy + r - 20f)
            canvas.drawArc(rectF, startDeg + (6.8f / 8f) * sweepDeg, (1.2f / 8f) * sweepDeg, false, strokePaint)
        }
        for (i in 0..steps) {
            val frac = i / steps.toFloat()
            val value = frac * maxVal
            val rad = Math.toRadians((startDeg + frac * sweepDeg).toDouble())
            val major = if (isRpm) (i % 5 == 0) else (i % 4 == 0)
            val red = isRpm && value >= 6.8f
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            strokePaint.color = if (red) Color.rgb(239, 68, 68) else if (major) Color.WHITE else Color.argb(120, 203, 213, 225)
            strokePaint.strokeWidth = if (major) 3.4f else 1.5f
            canvas.drawLine(
                cx + cosA * (r - 14f), cy + sinA * (r - 14f),
                cx + cosA * (r - if (major) 38f else 24f), cy + sinA * (r - if (major) 38f else 24f),
                strokePaint,
            )
            if (major) {
                textPaint.color = if (red) Color.rgb(248, 113, 113) else Color.rgb(241, 245, 249)
                textPaint.typeface = Typeface.DEFAULT_BOLD
                textPaint.textSize = if (isRpm) 34f else 24f
                canvas.drawText(value.roundToInt().toString(), cx + cosA * (r - 64f), cy + sinA * (r - 64f) + 10f, textPaint)
            }
        }
        textPaint.color = yellow
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = 15f
        canvas.drawText(if (isRpm) "1/min × 1000" else "KM/H", cx, cy - 76f, textPaint)
    }

    private fun drawPorscheDynamic(canvas: Canvas, snap: Kx11TelemetrySnapshot) {
        val yellow = Color.rgb(250, 204, 21)
        val deepYellow = Color.rgb(202, 138, 4)
        textPaint.color = Color.WHITE
        textPaint.typeface = Typeface.MONOSPACE
        textPaint.textSize = 44f
        canvas.drawText(speedText[snap.speedKmh.roundToInt().coerceIn(0, 260)], LEFT_CX, DIAL_CY + 114f, textPaint)
        canvas.drawText(snap.gearLabel, RIGHT_CX, DIAL_CY + 114f, textPaint)

        val spdDeg = 135f + (smoothSpeed.coerceIn(0f, 260f) / 260f) * 270f
        val rpmDeg = 135f + ((smoothRpm / 1000f).coerceIn(0f, 8f) / 8f) * 270f
        drawFacetedNeedle(canvas, LEFT_CX, DIAL_CY, DIAL_R - 22f, 36f, spdDeg, yellow, deepYellow, null, 22f)
        drawFacetedNeedle(canvas, RIGHT_CX, DIAL_CY, DIAL_R - 22f, 36f, rpmDeg, yellow, deepYellow, null, 22f)
    }

    // -------------------------------------------------------------------------
    // Theme 3: Rolls-Royce Power Reserve (Static + Dynamic)
    // -------------------------------------------------------------------------

    private fun drawRollsStatic(canvas: Canvas) {
        val champagne = Color.rgb(214, 185, 130)
        drawBackdropWithCenterCutout(canvas, Color.rgb(8, 9, 12), champagne)
        drawRollsDialStatic(canvas, LEFT_CX, DIAL_CY, DIAL_R, isPowerReserve = false, champagne)
        drawRollsDialStatic(canvas, RIGHT_CX, DIAL_CY, DIAL_R, isPowerReserve = true, champagne)
    }

    private fun drawRollsDialStatic(canvas: Canvas, cx: Float, cy: Float, r: Float, isPowerReserve: Boolean, champagne: Int) {
        drawMetallicBezel(canvas, cx, cy, r, 14f, Color.rgb(245, 236, 215), Color.rgb(108, 86, 52))
        drawDialFace(canvas, cx, cy, r, Color.rgb(24, 24, 28), Color.rgb(8, 9, 12))
        strokePaint.color = Color.argb(90, 214, 185, 130)
        strokePaint.strokeWidth = 1.5f
        canvas.drawCircle(cx, cy, r - 16f, strokePaint)
        canvas.drawCircle(cx, cy, r - 84f, strokePaint)

        val startDeg = 135f
        val sweepDeg = 270f
        val steps = if (isPowerReserve) 40 else 52
        for (i in 0..steps) {
            val frac = i / steps.toFloat()
            val label = if (isPowerReserve) (100 - frac * 100f).roundToInt() else (frac * 260f).roundToInt()
            val rad = Math.toRadians((startDeg + frac * sweepDeg).toDouble())
            val major = i % 4 == 0
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            strokePaint.color = if (major) champagne else Color.argb(110, 214, 185, 130)
            strokePaint.strokeWidth = if (major) 2.6f else 1.2f
            canvas.drawLine(
                cx + cosA * (r - 16f), cy + sinA * (r - 16f),
                cx + cosA * (r - if (major) 36f else 25f), cy + sinA * (r - if (major) 36f else 25f),
                strokePaint,
            )
            if (major) {
                textPaint.color = Color.rgb(243, 240, 232)
                textPaint.typeface = Typeface.SERIF
                textPaint.textSize = if (isPowerReserve) 22f else 23f
                canvas.drawText(label.toString(), cx + cosA * (r - 60f), cy + sinA * (r - 60f) + 8f, textPaint)
            }
        }
        textPaint.color = champagne
        textPaint.typeface = Typeface.SERIF
        textPaint.textSize = if (isPowerReserve) 14f else 15f
        canvas.drawText(if (isPowerReserve) "POWER RESERVE %" else "KM / H", cx, cy - 58f, textPaint)
    }

    private fun drawRollsDynamic(canvas: Canvas, snap: Kx11TelemetrySnapshot) {
        val champagne = Color.rgb(214, 185, 130)
        val ivory = Color.rgb(248, 244, 234)
        textPaint.color = Color.rgb(245, 242, 235)
        textPaint.typeface = Typeface.SERIF
        textPaint.textSize = 40f
        canvas.drawText(speedText[snap.speedKmh.roundToInt().coerceIn(0, 260)], LEFT_CX, DIAL_CY + 108f, textPaint)
        textPaint.textSize = 36f
        val percent = smoothPowerReserve.roundToInt()
        if (lastReserve != percent || lastGear != snap.gearLabel) {
            lastReserve = percent
            lastGear = snap.gearLabel
            reserveText = "$percent%  ·  $lastGear"
        }
        canvas.drawText(reserveText, RIGHT_CX, DIAL_CY + 108f, textPaint)

        val spdDeg = 135f + (smoothSpeed.coerceIn(0f, 260f) / 260f) * 270f
        val reserveDeg = 135f + (((100f - smoothPowerReserve) / 100f).coerceIn(0f, 1f)) * 270f
        drawFacetedNeedle(canvas, LEFT_CX, DIAL_CY, DIAL_R - 28f, 34f, spdDeg, ivory, champagne, null, 20f)
        drawFacetedNeedle(canvas, RIGHT_CX, DIAL_CY, DIAL_R - 28f, 34f, reserveDeg, ivory, champagne, null, 20f)
    }

    // -------------------------------------------------------------------------
    // Theme 4: Saab 9-5 Night Panel (Static + Zero-saveLayer Dynamic)
    // -------------------------------------------------------------------------

    private fun saabSpdDeg(spd: Float): Float {
        val s = spd.coerceIn(0f, 260f)
        val frac = if (s <= 140f) (s / 140f) * 0.62f else 0.62f + ((s - 140f) / 120f) * 0.38f
        return 132f + frac * 276f
    }

    private fun drawSaabStatic(canvas: Canvas) {
        val emerald = Color.rgb(16, 185, 129)
        drawBackdropWithCenterCutout(canvas, Color.rgb(2, 3, 3), emerald)

        strokePaint.color = Color.argb(60, 16, 185, 129)
        strokePaint.strokeWidth = 2f
        canvas.drawCircle(LEFT_CX, DIAL_CY, DIAL_R + 4f, strokePaint)

        val marks = intArrayOf(0, 20, 40, 60, 80, 100, 120, 140, 170, 200, 230, 260)
        for (m in marks) {
            val alpha = if (m > 140) 80 else 255
            val rad = Math.toRadians(saabSpdDeg(m.toFloat()).toDouble())
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            strokePaint.color = Color.argb(alpha, 52, 211, 153)
            strokePaint.strokeWidth = 3f
            canvas.drawLine(
                LEFT_CX + cosA * (DIAL_R - 12f), DIAL_CY + sinA * (DIAL_R - 12f),
                LEFT_CX + cosA * (DIAL_R - 32f), DIAL_CY + sinA * (DIAL_R - 32f),
                strokePaint,
            )
            textPaint.color = Color.argb(alpha, 110, 231, 183)
            textPaint.typeface = mediumTypeface
            textPaint.textSize = 24f
            canvas.drawText(m.toString(), LEFT_CX + cosA * (DIAL_R - 58f), DIAL_CY + sinA * (DIAL_R - 58f) + 8f, textPaint)
        }
        textPaint.color = emerald
        textPaint.typeface = Typeface.MONOSPACE
        textPaint.textSize = 14f
        canvas.drawText("KM/H · NIGHT PANEL", LEFT_CX, DIAL_CY - 74f, textPaint)
    }

    private fun drawSaabDynamic(canvas: Canvas, snap: Kx11TelemetrySnapshot) {
        val brightEmerald = Color.rgb(110, 231, 183)
        val amberNeedle = Color.rgb(249, 115, 22)
        val deepAmber = Color.rgb(194, 65, 12)

        textPaint.color = brightEmerald
        textPaint.typeface = Typeface.MONOSPACE
        textPaint.textSize = 52f
        canvas.drawText(speedText[snap.speedKmh.roundToInt().coerceIn(0, 260)], LEFT_CX, DIAL_CY + 114f, textPaint)
        drawFacetedNeedle(canvas, LEFT_CX, DIAL_CY, DIAL_R - 24f, 30f, saabSpdDeg(smoothSpeed), amberNeedle, deepAmber, null, 18f)

        // Right tachometer: direct alpha-modulated paint (zero offscreen saveLayerAlpha overhead)
        val a = (smoothSaabTachAlpha * 255f).roundToInt().coerceIn(0, 255)
        if (a < 45) {
            strokePaint.color = Color.argb(26, 16, 185, 129)
            strokePaint.strokeWidth = 2f
            canvas.drawCircle(RIGHT_CX, DIAL_CY, DIAL_R + 4f, strokePaint)
            textPaint.color = Color.argb(72, 52, 211, 153)
            textPaint.typeface = Typeface.MONOSPACE
            textPaint.textSize = 15f
            canvas.drawText("NIGHT PANEL · STANDBY", RIGHT_CX, DIAL_CY + 4f, textPaint)
            return
        }

        strokePaint.color = Color.argb((a * 0.6f).roundToInt(), 249, 115, 22)
        strokePaint.strokeWidth = 2f
        canvas.drawCircle(RIGHT_CX, DIAL_CY, DIAL_R + 4f, strokePaint)
        for (i in 0..8) {
            val frac = i / 8f
            val rad = Math.toRadians((132f + frac * 276f).toDouble())
            val red = i >= 7
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            strokePaint.color = if (red) Color.argb(a, 239, 68, 68) else Color.argb(a, 52, 211, 153)
            strokePaint.strokeWidth = 3f
            canvas.drawLine(
                RIGHT_CX + cosA * (DIAL_R - 12f), DIAL_CY + sinA * (DIAL_R - 12f),
                RIGHT_CX + cosA * (DIAL_R - 32f), DIAL_CY + sinA * (DIAL_R - 32f),
                strokePaint,
            )
            textPaint.color = if (red) Color.argb(a, 248, 113, 113) else Color.argb(a, 110, 231, 183)
            textPaint.typeface = mediumTypeface
            textPaint.textSize = 28f
            canvas.drawText(tachLabels[i], RIGHT_CX + cosA * (DIAL_R - 56f), DIAL_CY + sinA * (DIAL_R - 56f) + 9f, textPaint)
        }
        textPaint.color = Color.argb(a, 251, 146, 60)
        textPaint.typeface = Typeface.MONOSPACE
        textPaint.textSize = 14f
        canvas.drawText("AUTO WAKE > 4500 RPM", RIGHT_CX, DIAL_CY - 74f, textPaint)
        textPaint.color = Color.argb(a, 110, 231, 183)
        textPaint.textSize = 46f
        canvas.drawText(snap.gearLabel, RIGHT_CX, DIAL_CY + 114f, textPaint)

        val rpmDeg = 132f + (smoothRpm.coerceIn(0f, 8000f) / 8000f) * 276f
        drawFacetedNeedle(canvas, RIGHT_CX, DIAL_CY, DIAL_R - 24f, 30f, rpmDeg, Color.argb(a, 249, 115, 22), Color.argb(a, 194, 65, 12), null, 18f)
    }

    // -------------------------------------------------------------------------
    // Shared High-Precision Primitives
    // -------------------------------------------------------------------------

    private fun drawMetallicBezel(canvas: Canvas, cx: Float, cy: Float, r: Float, thick: Float, light: Int, dark: Int) {
        paint.shader = null
        paint.color = Color.argb(200, 0, 0, 0)
        canvas.drawCircle(cx, cy, r + thick + 6f, paint)

        paint.shader = LinearGradient(
            cx - r, cy - r, cx + r, cy + r,
            intArrayOf(light, dark, light, dark, light),
            floatArrayOf(0f, 0.24f, 0.52f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, r + thick, paint)
        paint.shader = null

        paint.color = Color.rgb(7, 8, 12)
        canvas.drawCircle(cx, cy, r + 2f, paint)
    }

    private fun drawDialFace(canvas: Canvas, cx: Float, cy: Float, r: Float, inner: Int, outer: Int) {
        paint.shader = RadialGradient(
            cx, cy - r * 0.25f, r,
            inner, outer,
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = null
    }

    private fun drawFacetedNeedle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        len: Float,
        tail: Float,
        angleDeg: Float,
        upperColor: Int,
        lowerColor: Int,
        tipColor: Int?,
        hubRadius: Float,
    ) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(angleDeg)

        canvas.save()
        canvas.translate(5f, 8f)
        needlePath.reset()
        needlePath.moveTo(-tail, -5f)
        needlePath.lineTo(len, 0f)
        needlePath.lineTo(-tail, 5f)
        needlePath.close()
        paint.shader = null
        paint.color = Color.argb(140, 0, 0, 0)
        canvas.drawPath(needlePath, paint)
        canvas.restore()

        needlePath.reset()
        needlePath.moveTo(-tail, 0f)
        needlePath.lineTo(len * 0.14f, -5.8f)
        needlePath.lineTo(len, 0f)
        needlePath.close()
        paint.color = upperColor
        canvas.drawPath(needlePath, paint)

        needlePath.reset()
        needlePath.moveTo(-tail, 0f)
        needlePath.lineTo(len * 0.14f, 5.8f)
        needlePath.lineTo(len, 0f)
        needlePath.close()
        paint.color = lowerColor
        canvas.drawPath(needlePath, paint)

        if (tipColor != null) {
            needlePath.reset()
            needlePath.moveTo(len * 0.72f, -2.4f)
            needlePath.lineTo(len, 0f)
            needlePath.lineTo(len * 0.72f, 2.4f)
            needlePath.close()
            paint.color = tipColor
            canvas.drawPath(needlePath, paint)
        }
        canvas.restore()

        paint.shader = null
        paint.color = Color.rgb(32, 36, 44)
        canvas.drawCircle(cx, cy, hubRadius, paint)
        paint.color = Color.rgb(180, 186, 196)
        canvas.drawCircle(cx - hubRadius * 0.18f, cy - hubRadius * 0.18f, hubRadius * 0.42f, paint)
        strokePaint.color = Color.argb(90, 255, 255, 255)
        strokePaint.strokeWidth = 1.4f
        canvas.drawCircle(cx, cy, hubRadius, strokePaint)
    }

    private fun ellipsize(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"

    internal companion object {
        const val BASE_W = 1920f
        const val BASE_H = 720f
        const val LEFT_CX = 332f
        const val RIGHT_CX = BASE_W - 332f
        const val DIAL_CY = 374f
        const val DIAL_R = 236f
        const val STAGE_LEFT = 652f
        const val STAGE_RIGHT = 1268f
        const val STAGE_TOP = 84f
        const val STAGE_BOTTOM = 636f
        const val FEATHER_W = 48f
        const val SAAB_WAKE_RPM = 4500f
        const val FRAME_INTERVAL_MS = 33L
        const val NEEDLE_DAMPING = 0.28f
    }
}
