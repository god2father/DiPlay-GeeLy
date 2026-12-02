package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Spanned
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.View
import android.widget.TextView
import com.shilapi.xcertplay.glance.CarPlayGlance
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.Kx11DimNaviBridge
import com.shilapi.xcertplay.hud.Kx11DimSettings
import com.shilapi.xcertplay.hud.Kx11HudMapGravity
import com.shilapi.xcertplay.hud.Kx11HudMode
import kotlin.math.roundToInt

internal data class HudMapLayout(val width: Int, val height: Int, val gravity: Int)

internal fun computeHudMapLayout(
    screenW: Int,
    screenH: Int,
    scalePercent: Int,
    gravity: Kx11HudMapGravity,
): HudMapLayout {
    val scale = scalePercent.coerceIn(1, 100) / 100.0
    val alignment = when (gravity) {
        Kx11HudMapGravity.CENTER -> Gravity.CENTER
        Kx11HudMapGravity.LEFT -> Gravity.LEFT or Gravity.CENTER_VERTICAL
        Kx11HudMapGravity.RIGHT -> Gravity.RIGHT or Gravity.CENTER_VERTICAL
        Kx11HudMapGravity.BOTTOM -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    }
    return HudMapLayout(
        (screenW * scale).roundToInt().coerceAtLeast(1),
        (screenH * scale).roundToInt().coerceAtLeast(1),
        alignment,
    )
}

internal object Kx11HudMapOverlay {
    fun active(context: Context): Boolean =
        Kx11ClusterDisplay.supported() && Kx11DimSettings.hudMode(context) == Kx11HudMode.MAP_OVERLAY

    fun targetScreen(context: Context): GeelyHudDisplay? =
        GeelyHudProjection.availableDisplays(context).firstOrNull { it.id == Kx11DimSettings.hudMapDisplayId(context) }

    fun applyMode(context: Context, mode: Kx11HudMode) {
        if (!Kx11ClusterDisplay.supported()) return
        val mapEnabled = mode == Kx11HudMode.MAP_OVERLAY
        val oemEnabled = mode == Kx11HudMode.OEM_DIM
        VehicleMapSettings.setEnabled(context, false)
        VehicleMapProjection.close(null)
        Kx11DimSettings.setHudMode(context, mode)
        if (!oemEnabled) Kx11DimNaviBridge.cancelTrafficLightProbe()
        Kx11DimNaviBridge.settingChanged(context, oemEnabled)
        if (mapEnabled) {
            targetScreen(context)?.let { VehicleMapSettings.select(context, it) }
            VehicleMapSettings.setEnabled(context, true)
        }
    }
}

internal class Kx11HudTelemetryBarView(context: Context) : TextView(context) {
    private val telemetry = Kx11VehicleTelemetryClient(context) {}
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private val refresh = object : Runnable {
        override fun run() {
            if (!running) return
            val vehicle = telemetry.snapshot()
            val speed = vehicle?.takeIf { it.isSpeedFreshAt(SystemClock.elapsedRealtime()) }
                ?.speedKmh?.roundToInt()?.toString() ?: "—"
            val gear = when (val label = vehicle?.gearLabel) {
                "P", "R", "N", "D" -> label
                else -> "—"
            }
            val route = CarPlayGlance.snapshot()
            val status = context.getString(R.string.kx11_hud_telemetry_status, speed, gear)
            val turn = route.maneuverType
            text = if (turn != null && route.connected) {
                SpannableStringBuilder(status).apply {
                    append("    ")
                    context.getDrawable(NavigationWidgetUpdater.arrow(turn, route.drivingSide))?.mutate()?.let { arrow ->
                        arrow.setTint(Color.WHITE)
                        val size = textSize.roundToInt()
                        arrow.setBounds(0, 0, size, size)
                        append(" ", ImageSpan(arrow, ImageSpan.ALIGN_BASELINE), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        append(" ")
                    }
                    append(context.getString(R.string.kx11_hud_telemetry_turn, route.distanceMeters, route.road).trimEnd())
                }
            } else status
            main.postDelayed(this, 500L)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        textSize = 26f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isFocusable = false
        isClickable = false
        visibility = GONE
        val padding = (8 * resources.displayMetrics.density).roundToInt()
        setPadding(padding, padding, padding, padding)
    }

    fun setOutputVisible(visible: Boolean) {
        val show = visible && isAttachedToWindow && isShownInWindow()
        if (show == running) return
        running = show
        if (show) {
            visibility = VISIBLE
            telemetry.start()
            refresh.run()
        } else {
            main.removeCallbacks(refresh)
            telemetry.stop()
            visibility = GONE
            text = ""
        }
    }

    private fun isShownInWindow() = windowVisibility == VISIBLE && (parent as? View)?.isShown == true

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) setOutputVisible(false)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) setOutputVisible(false)
    }

    override fun onDetachedFromWindow() {
        setOutputVisible(false)
        super.onDetachedFromWindow()
    }
}
