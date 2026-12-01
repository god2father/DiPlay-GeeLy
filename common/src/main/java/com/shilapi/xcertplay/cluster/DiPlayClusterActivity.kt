package com.shilapi.xcertplay.cluster

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.shilapi.xcertplay.ClusterMapPresentation
import com.shilapi.xcertplay.Kx11ClusterDisplay
import com.shilapi.xcertplay.Kx11ClusterVisibilityGate
import com.shilapi.xcertplay.Kx11DualWingClusterView
import com.shilapi.xcertplay.Kx11GearSafety
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * AAOS 11 Instrument Cluster Activity (`android.car.cluster.NAVIGATION`) for KX11_A2.
 *
 * Security & safety contract:
 * - Protected by `android.car.permission.CAR_INSTRUMENT_CLUSTER_CONTROL` in the manifest.
 * - Verifies target vehicle model (`KX11_A2`) and verified cluster display before rendering;
 *   otherwise finishes cleanly.
 * - Starts hidden (`alpha = 0`) and recomputes authorization on every Intent (`onCreate` and
 *   `onNewIntent`): reads real AOSP `ClusterActivityState` Bundle keys
 *   (`android.car:activityState.visible` / `android.car:activityState.unobscured`) with explicit
 *   fail-closed semantics (`visible` defaults to `false` when absent).
 * - Intersects supplied `unobscuredBounds` with actual laid-out container bounds (recomputed on
 *   layout size changes); explicit `null`, empty, inverted, or disjoint bounds fail closed.
 */
class DiPlayClusterActivity : Activity() {
    private var rootLayout: FrameLayout? = null
    private var clusterView: Kx11DualWingClusterView? = null
    private val visibilityGate = Kx11ClusterVisibilityGate(
        gearSafety = Kx11GearSafety.UNKNOWN,
        focusOwned = true,
        hostVisible = false,
    )
    private var boundsPermitted = true
    private var lastRawBounds: Rect? = null
    private var lastHasBoundsExtra = false
    private var activeLabToken = 0L
    private var stopFocusLostObserve: (() -> Unit)? = null
    internal var appliedUnobscuredBounds: Rect? = null
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val currentDisplayId = currentDisplayId()
        if (!bypassDeviceCheckForTest) {
            if (!Kx11ClusterDisplay.supported()) {
                Log.w(TAG, "Refusing DiPlayClusterActivity on non-KX11 model")
                finish()
                return
            }
            val verifiedDisplay = ClusterMapPresentation.findDisplay(this)
            if (verifiedDisplay == null || currentDisplayId != verifiedDisplay.displayId) {
                Kx11ClusterFocusController.appendProbeLog(
                    this,
                    "[ClusterActivity] refused unverified displayId=$currentDisplayId expected=${verifiedDisplay?.displayId}",
                )
                finish()
                return
            }
        }

        activeInstance = WeakReference(this)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            )
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            attributes = attributes.apply { alpha = 0f }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if ((w != oldW || h != oldH) && (lastHasBoundsExtra || lastRawBounds != null)) {
                applyUnobscuredBounds(lastRawBounds, lastHasBoundsExtra)
                updateViewVisibility()
            }
        }
        rootLayout = root
        val view = Kx11DualWingClusterView(this) { safety ->
            visibilityGate.updateGearSafety(safety)
            updateViewVisibility()
        }
        view.visibility = View.INVISIBLE
        clusterView = view
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        stopFocusLostObserve = Kx11ClusterFocusController.addOnOwnershipLostListener {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    visibilityGate.updateFocusOwned(false)
                    updateViewVisibility()
                }
            }
        }

        applyIntentAuthorization(intent)
        Kx11ClusterFocusController.appendProbeLog(
            this,
            "[ClusterActivity] onCreate displayId=$currentDisplayId visible=${isEffectivelyVisible()}",
        )
    }

    override fun onDestroy() {
        stopFocusLostObserve?.invoke()
        stopFocusLostObserve = null
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntentAuthorization(intent)
    }

    private fun currentDisplayId(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display?.displayId ?: -1
    } else {
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.displayId ?: -1
    }

    private fun windowContainerBounds(): Rect? {
        val root = rootLayout
        if (root != null && root.width > 0 && root.height > 0) {
            return Rect(0, 0, root.width, root.height)
        }
        val size = Point()
        val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay
        }
        if (disp != null) {
            @Suppress("DEPRECATION")
            disp.getRealSize(size)
            if (size.x > 0 && size.y > 0) return Rect(0, 0, size.x, size.y)
        }
        return null
    }

    /**
     * Recomputes authorization from scratch on every Intent (both `onCreate` and `onNewIntent`)
     * so stale visibility from a previous Intent or expired lab token never carries over.
     */
    private fun applyIntentAuthorization(intent: Intent?) {
        val token = intent?.getLongExtra(EXTRA_LAB_SESSION_TOKEN, 0L) ?: 0L
        val hasValidLabToken = token != 0L && Kx11ClusterFocusController.isLabSessionActive(token)
        activeLabToken = if (hasValidLabToken) token else 0L

        val parsed = extractClusterActivityState(intent)
        if (parsed != null) {
            Log.i(TAG, "ClusterActivityState visible=${parsed.visible} bounds=${parsed.unobscuredBounds}")
            Kx11ClusterFocusController.appendProbeLog(
                this,
                "[ClusterActivity] state visible=${parsed.visible} bounds=${parsed.unobscuredBounds}",
            )
            if (parsed.visible) visibilityGate.updateFocusOwned(true)
            visibilityGate.updateHostVisible(parsed.visible)
            applyUnobscuredBounds(parsed.unobscuredBounds, hasBoundsExtra = parsed.hasBoundsField)
        } else if (hasValidLabToken) {
            visibilityGate.updateFocusOwned(true)
            visibilityGate.updateHostVisible(true)
            applyUnobscuredBounds(null, hasBoundsExtra = false)
        } else {
            visibilityGate.updateHostVisible(false)
            applyUnobscuredBounds(null, hasBoundsExtra = false)
        }
        updateViewVisibility()
    }

    private fun applyUnobscuredBounds(bounds: Rect?, hasBoundsExtra: Boolean) {
        lastRawBounds = bounds?.let { Rect(it) }
        lastHasBoundsExtra = hasBoundsExtra
        val view = clusterView ?: return
        if (!hasBoundsExtra && bounds == null) {
            appliedUnobscuredBounds = null
            boundsPermitted = true
            view.layoutParams = FrameLayout.LayoutParams(-1, -1)
            return
        }
        if (bounds == null || bounds.left >= bounds.right || bounds.top >= bounds.bottom) {
            // Explicit null, empty, or inverted bounds -> fail closed (never expand to full screen).
            appliedUnobscuredBounds = null
            boundsPermitted = false
            return
        }
        val container = windowContainerBounds()
        if (container == null) {
            // Defer visibility until container layout establishes real bounds.
            appliedUnobscuredBounds = null
            boundsPermitted = false
            return
        }
        val clipped = Rect(bounds)
        if (!clipped.intersect(container) || clipped.width() <= 0 || clipped.height() <= 0) {
            appliedUnobscuredBounds = null
            boundsPermitted = false
            return
        }
        appliedUnobscuredBounds = Rect(clipped)
        boundsPermitted = true
        val params = FrameLayout.LayoutParams(clipped.width(), clipped.height(), Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = clipped.left
            topMargin = clipped.top
        }
        view.layoutParams = params
    }

    internal fun setGearSafetyForTest(safety: Kx11GearSafety) {
        visibilityGate.updateGearSafety(safety)
        updateViewVisibility()
    }

    internal fun setFocusOwnedForTest(owned: Boolean) {
        visibilityGate.updateFocusOwned(owned)
        updateViewVisibility()
    }

    internal fun setHostVisibleForTest(visible: Boolean) {
        visibilityGate.updateHostVisible(visible)
        updateViewVisibility()
    }

    internal fun clusterViewForTest(): View? = clusterView

    internal fun ownedLabToken(): Long = activeLabToken

    internal fun revokeLabTokenAuthorization() {
        activeLabToken = 0L
        visibilityGate.updateHostVisible(false)
        updateViewVisibility()
    }

    private fun isEffectivelyVisible(): Boolean {
        if (activeLabToken != 0L && !Kx11ClusterFocusController.isLabSessionActive(activeLabToken)) {
            return false
        }
        return visibilityGate.isVisible && boundsPermitted
    }

    private fun updateViewVisibility() {
        val visible = isEffectivelyVisible()
        clusterView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        window?.let { win ->
            val targetAlpha = if (visible) 1f else 0f
            if (win.attributes.alpha != targetAlpha) {
                win.attributes = win.attributes.apply { alpha = targetAlpha }
            }
        }
    }

    internal data class ParsedClusterState(
        val visible: Boolean,
        val unobscuredBounds: Rect?,
        val hasBoundsField: Boolean = unobscuredBounds != null,
    )

    internal companion object {
        private const val TAG = "DiPlay-KX11ClusterAct"
        const val EXTRA_CLUSTER_ACTIVITY_STATE = "android.car.cluster.ClusterActivityState"
        // Real AOSP android.car.cluster.ClusterActivityState Bundle inner keys.
        const val AOSP_KEY_VISIBLE = "android.car:activityState.visible"
        const val AOSP_KEY_UNOBSCURED_BOUNDS = "android.car:activityState.unobscured"
        const val EXTRA_LAB_SESSION_TOKEN = "com.shilapi.xcertplay.EXTRA_KX11_LAB_SESSION_TOKEN"
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var activeInstance: WeakReference<DiPlayClusterActivity>? = null
        @Volatile internal var bypassDeviceCheckForTest: Boolean = false

        /** Revokes visibility and cleanly finishes any active Display 4 cluster activity. */
        fun dismissActive(): Boolean = dismissIfMatches(sessionToken = 0L)

        /** Dismisses only if the active activity belongs to [sessionToken]. */
        fun dismissForSession(sessionToken: Long): Boolean = dismissIfMatches(sessionToken = sessionToken)

        private fun dismissIfMatches(sessionToken: Long): Boolean {
            val instance = activeInstance?.get() ?: return false
            if (instance.isFinishing || instance.isDestroyed) {
                activeInstance = null
                return false
            }
            if (sessionToken != 0L && instance.ownedLabToken() != sessionToken) {
                return false
            }
            val action = {
                if (!instance.isFinishing && !instance.isDestroyed &&
                    (sessionToken == 0L || instance.ownedLabToken() == sessionToken)
                ) {
                    instance.revokeLabTokenAuthorization()
                    instance.finish()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action()
            } else {
                mainHandler.post(action)
            }
            return true
        }

        /**
         * Extracts [ParsedClusterState] from an incoming AAOS cluster Intent using real AOSP
         * `ClusterActivityState` Bundle keys and structured JSON parsing (fail-closed if absent).
         */
        fun extractClusterActivityState(intent: Intent?): ParsedClusterState? {
            if (intent == null) return null
            val bundle = intent.getBundleExtra(EXTRA_CLUSTER_ACTIVITY_STATE)
            if (bundle != null) {
                return parseClusterActivityStateBundle(bundle)
            }
            val raw = intent.getStringExtra(EXTRA_CLUSTER_ACTIVITY_STATE) ?: return null
            return parseClusterActivityState(raw)
        }

        fun parseClusterActivityStateBundle(bundle: Bundle): ParsedClusterState {
            // 1. Real AOSP ClusterActivityState Bundle keys (fail-closed if visible key absent).
            if (bundle.containsKey(AOSP_KEY_VISIBLE) || bundle.containsKey(AOSP_KEY_UNOBSCURED_BOUNDS)) {
                val visible = bundle.containsKey(AOSP_KEY_VISIBLE) && bundle.getBoolean(AOSP_KEY_VISIBLE, false)
                val hasBounds = bundle.containsKey(AOSP_KEY_UNOBSCURED_BOUNDS)
                @Suppress("DEPRECATION")
                val rect = (bundle.getParcelable(AOSP_KEY_UNOBSCURED_BOUNDS) as? Rect)
                    ?: bundle.getIntArray(AOSP_KEY_UNOBSCURED_BOUNDS)?.takeIf { it.size == 4 }?.let {
                        Rect(it[0], it[1], it[2], it[3])
                    }
                return ParsedClusterState(visible = visible, unobscuredBounds = rect, hasBoundsField = hasBounds)
            }
            // 2. Embedded JSON payload inside Bundle.
            val embeddedJson = bundle.getString(EXTRA_CLUSTER_ACTIVITY_STATE)
            if (!embeddedJson.isNullOrBlank()) {
                return parseClusterActivityState(embeddedJson)
            }
            // 3. Direct short keys (`visible`, `unobscuredBounds`), fail-closed if absent.
            val visible = bundle.containsKey("visible") && bundle.getBoolean("visible", false)
            val hasBounds = bundle.containsKey("unobscuredBounds")
            @Suppress("DEPRECATION")
            val rect = (bundle.getParcelable("unobscuredBounds") as? Rect)
                ?: bundle.getIntArray("unobscuredBounds")?.takeIf { it.size == 4 }?.let {
                    Rect(it[0], it[1], it[2], it[3])
                }
            return ParsedClusterState(visible = visible, unobscuredBounds = rect, hasBoundsField = hasBounds)
        }

        fun parseClusterActivityState(json: String): ParsedClusterState {
            return runCatching {
                val obj = JSONObject(json)
                val visible = obj.opt("visible") == true
                // Explicit `"unobscuredBounds": null` sets hasBoundsField=true with rect=null -> fail closed!
                val hasBounds = obj.has("unobscuredBounds")
                val rect = if (hasBounds && !obj.isNull("unobscuredBounds")) {
                    val arr = obj.optJSONArray("unobscuredBounds")
                    if (arr != null && arr.length() == 4) {
                        Rect(arr.getInt(0), arr.getInt(1), arr.getInt(2), arr.getInt(3))
                    } else {
                        null
                    }
                } else {
                    null
                }
                ParsedClusterState(visible = visible, unobscuredBounds = rect, hasBoundsField = hasBounds)
            }.getOrElse {
                ParsedClusterState(visible = false, unobscuredBounds = null, hasBoundsField = false)
            }
        }
    }
}
