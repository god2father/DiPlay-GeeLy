package com.shilapi.xcertplay.cluster

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.shilapi.xcertplay.Kx11DualWingClusterView

/**
 * AAOS 11 standard Instrument Cluster Activity (`android.car.cluster.NAVIGATION`).
 *
 * Registered in `AndroidManifest.xml` so `android.car.cluster/.ClusterRenderingService` (Plan 1)
 * or direct `ActivityOptions.setLaunchDisplayId(4)` (Plan 3) can render DiPlay's 1920x720
 * QNX-harmonized dual-wing cluster canvas directly onto Display 4.
 *
 * Parses `android.car.cluster.ClusterActivityState` from incoming Intents via safe reflection to
 * adapt to OEM `visible` and `unobscuredBounds` updates, and auto-hides on reverse gear.
 */
class DiPlayClusterActivity : Activity() {
    private var clusterView: Kx11DualWingClusterView? = null
    private var clusterVisible = true
    private var inReverseGear = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            )
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#05070B"))
        }
        val view = Kx11DualWingClusterView(this) { reverse ->
            inReverseGear = reverse
            updateViewVisibility()
        }
        clusterView = view
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        handleClusterState(intent)
        val currentDisplayId = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            display?.displayId ?: -1
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.displayId ?: -1
        }
        Kx11ClusterFocusController.appendProbeLog(
            this,
            "[ClusterActivity] onCreate displayId=$currentDisplayId",
        )
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleClusterState(intent)
    }

    private fun handleClusterState(intent: Intent?) {
        val raw = intent?.getStringExtra(EXTRA_CLUSTER_ACTIVITY_STATE) ?: return
        val parsed = parseClusterActivityState(raw)
        Log.i(TAG, "ClusterActivityState visible=${parsed.visible} bounds=${parsed.unobscuredBounds}")
        Kx11ClusterFocusController.appendProbeLog(
            this,
            "[ClusterActivity] state visible=${parsed.visible} bounds=${parsed.unobscuredBounds}",
        )
        clusterVisible = parsed.visible
        updateViewVisibility()
    }

    private fun updateViewVisibility() {
        clusterView?.visibility = if (clusterVisible && !inReverseGear) View.VISIBLE else View.INVISIBLE
    }

    internal data class ParsedClusterState(
        val visible: Boolean,
        val unobscuredBounds: Rect?,
    )

    internal companion object {
        private const val TAG = "DiPlay-KX11ClusterAct"
        const val EXTRA_CLUSTER_ACTIVITY_STATE = "android.car.cluster.ClusterActivityState"

        fun parseClusterActivityState(json: String): ParsedClusterState {
            // Try official android.car.cluster.ClusterActivityState.fromBundle / JSON reflection first.
            runCatching {
                val cls = Class.forName("android.car.cluster.ClusterActivityState")
                val state = cls.getMethod("fromBundle", Bundle::class.java)
                    .invoke(null, Bundle().apply { putString(EXTRA_CLUSTER_ACTIVITY_STATE, json) })
                if (state != null) {
                    val visible = cls.getMethod("isVisible").invoke(state) as? Boolean ?: true
                    val bounds = cls.getMethod("getUnobscuredBounds").invoke(state) as? Rect
                    return ParsedClusterState(visible, bounds)
                }
            }
            // Lightweight JSON fallback for unit tests and non-AAOS runtimes.
            val visible = !Regex(""""visible"\s*:\s*false""").containsMatchIn(json)
            val boundsMatch = Regex(
                """"unobscuredBounds"\s*:\s*\[\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*]""",
            ).find(json)
            val rect = boundsMatch?.let { m ->
                Rect(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toInt(),
                )
            }
            return ParsedClusterState(visible, rect)
        }
    }
}
