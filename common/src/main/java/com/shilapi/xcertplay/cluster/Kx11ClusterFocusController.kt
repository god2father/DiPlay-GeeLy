package com.shilapi.xcertplay.cluster

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Log
import android.view.Display
import com.shilapi.xcertplay.ClusterMapPresentation
import com.shilapi.xcertplay.Kx11ClusterDisplay
import java.io.File
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AAOS 11 Instrument Cluster focus & launch controller for 2025 Geely Xingyue L (KX11_A2).
 *
 * Implements:
 * - Plan 1 (AOSP Standard): Requests `CarAppFocusManager.APP_FOCUS_TYPE_NAVIGATION` so
 *   `android.car.cluster/.ClusterRenderingService` can bind/switch to [DiPlayClusterActivity].
 * - Plan 3 (Direct Multi-Display Activity): Launches [DiPlayClusterActivity] onto Display 4
 *   via `ActivityOptions.setLaunchDisplayId(displayId)`.
 * - Read-only Multi-Display Probe: Lists all Android displays (including Display 1 800x480 HUD
 *   and Display 3/4 1920x720 cluster channels) and checks `DISPLAY_CATEGORY_PRESENTATION`.
 * - Safety Auto-Yield: Invokes [onOwnershipLost] immediately whenever OEM navigation takes back
 *   navigation focus so Display 4 is cleanly released.
 *
 * Uses pure reflection against `/system/framework/android.car.jar` (declared `<uses-library
 * android:name="android.car" android:required="false" />`) so standard Android builds compile
 * cleanly without OEM stubs.
 */
internal object Kx11ClusterFocusController {
    private const val TAG = "DiPlay-KX11ClusterFocus"
    private const val CAR_CLASS = "android.car.Car"
    private const val APP_FOCUS_SERVICE = "app_focus"
    const val APP_FOCUS_TYPE_NAVIGATION = 1
    const val APP_FOCUS_REQUEST_SUCCEEDED = 1

    private val lock = Any()
    private var carInstance: Any? = null
    private var focusManager: Any? = null
    private var ownershipCallbackProxy: Any? = null
    @Volatile private var ownsNavigationFocus = false
    @Volatile private var ownershipLostListener: (() -> Unit)? = null
    @Volatile private var activeGrantedCallback: (() -> Unit)? = null
    @Volatile private var activeLostCallback: (() -> Unit)? = null

    fun setOnOwnershipLostListener(listener: (() -> Unit)?) {
        ownershipLostListener = listener
    }

    fun hasNavigationFocus(): Boolean = ownsNavigationFocus

    /**
     * Plan 1: Requests `APP_FOCUS_TYPE_NAVIGATION` from `CarAppFocusManager`.
     * Returns a human-readable diagnostic summary and persists it to app files storage.
     */
    fun requestNavigationFocus(
        context: Context,
        onGranted: () -> Unit = {},
        onLost: () -> Unit = {},
    ): String {
        val app = context.applicationContext
        val log = StringBuilder()
        log.appendLine("[Plan 1] CarAppFocusManager.requestAppFocus(NAVIGATION)")
        synchronized(lock) {
            activeGrantedCallback = onGranted
            activeLostCallback = onLost
            try {
                val car = carInstance ?: Class.forName(CAR_CLASS)
                    .getMethod("createCar", Context::class.java)
                    .invoke(null, app)
                    ?.also { carInstance = it }
                if (car == null) {
                    val msg = "android.car.Car.createCar() returned null"
                    log.appendLine("FAIL: $msg")
                    appendProbeLog(app, log.toString())
                    return log.toString()
                }
                val mgr = focusManager ?: car.javaClass
                    .getMethod("getCarManager", String::class.java)
                    .invoke(car, APP_FOCUS_SERVICE)
                    ?.also { focusManager = it }
                if (mgr == null) {
                    val msg = "getCarManager(\"app_focus\") returned null"
                    log.appendLine("FAIL: $msg")
                    appendProbeLog(app, log.toString())
                    return log.toString()
                }
                val callbackCls = Class.forName("android.car.CarAppFocusManager\$OnAppFocusOwnershipCallback")
                val proxy = ownershipCallbackProxy ?: createOwnershipCallbackProxy(
                    callbackInterface = callbackCls,
                    onGranted = { appType ->
                        if (appType == APP_FOCUS_TYPE_NAVIGATION) {
                            ownsNavigationFocus = true
                            Log.i(TAG, "onAppFocusOwnershipGranted(NAVIGATION)")
                            appendProbeLog(app, "[Plan 1] callback onAppFocusOwnershipGranted(type=$appType)")
                            runCatching { activeGrantedCallback?.invoke() }
                        }
                    },
                    onLost = { appType ->
                        if (appType == APP_FOCUS_TYPE_NAVIGATION) {
                            ownsNavigationFocus = false
                            Log.i(TAG, "onAppFocusOwnershipLost(NAVIGATION)")
                            appendProbeLog(app, "[Plan 1] callback onAppFocusOwnershipLost(type=$appType)")
                            runCatching { activeLostCallback?.invoke() }
                            runCatching { ownershipLostListener?.invoke() }
                        }
                    },
                ).also { ownershipCallbackProxy = it }

                val requestMethod = mgr.javaClass.getMethod(
                    "requestAppFocus",
                    Int::class.javaPrimitiveType,
                    callbackCls,
                )
                val result = requestMethod.invoke(mgr, APP_FOCUS_TYPE_NAVIGATION, proxy) as? Int
                ownsNavigationFocus = result == APP_FOCUS_REQUEST_SUCCEEDED
                log.appendLine("requestAppFocus(NAVIGATION) -> result=$result (1=SUCCEEDED)")
            } catch (error: Throwable) {
                val root = error.cause ?: error
                log.appendLine("ERROR: ${root.javaClass.simpleName}: ${root.message}")
                Log.w(TAG, "requestNavigationFocus failed", root)
            }
        }
        val report = log.toString().trim()
        appendProbeLog(app, report)
        return report
    }

    /** Releases `APP_FOCUS_TYPE_NAVIGATION` cleanly on disconnect or switch-off. */
    fun abandonNavigationFocus(context: Context? = null) {
        synchronized(lock) {
            ownsNavigationFocus = false
            activeGrantedCallback = null
            activeLostCallback = null
            val mgr = focusManager
            val proxy = ownershipCallbackProxy
            if (mgr != null && proxy != null) {
                runCatching {
                    val callbackCls = Class.forName("android.car.CarAppFocusManager\$OnAppFocusOwnershipCallback")
                    mgr.javaClass.getMethod("abandonAppFocus", callbackCls, Int::class.javaPrimitiveType)
                        .invoke(mgr, proxy, APP_FOCUS_TYPE_NAVIGATION)
                }.onFailure {
                    Log.w(TAG, "abandonAppFocus failed: ${it.message}")
                }
            }
            runCatching {
                carInstance?.javaClass?.getMethod("disconnect")?.invoke(carInstance)
            }
            carInstance = null
            focusManager = null
            ownershipCallbackProxy = null
        }
        context?.let { appendProbeLog(it.applicationContext, "[Plan 1] abandoned NAVIGATION focus") }
    }

    /**
     * Plan 3: Launches [DiPlayClusterActivity] directly onto Display 4 using
     * `ActivityOptions.setLaunchDisplayId()`.
     */
    fun launchClusterActivityOnDisplay4(context: Context): String {
        val app = context.applicationContext
        val display = ClusterMapPresentation.findDisplay(app)
        val targetDisplayId = display?.displayId ?: Kx11ClusterDisplay.FALLBACK_DISPLAY_ID
        val log = StringBuilder()
        log.appendLine("[Plan 3] Launch DiPlayClusterActivity on displayId=$targetDisplayId (found=${display != null})")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            log.appendLine("SKIP: requires API 26+")
            return log.toString().trim()
        }
        try {
            val intent = Intent(app, DiPlayClusterActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(targetDisplayId)
            app.startActivity(intent, options.toBundle())
            log.appendLine("OK: startActivity(DiPlayClusterActivity, displayId=$targetDisplayId) dispatched")
        } catch (error: Throwable) {
            log.appendLine("ERROR: ${error.javaClass.simpleName}: ${error.message}")
            Log.w(TAG, "launchClusterActivityOnDisplay4 failed", error)
        }
        val report = log.toString().trim()
        appendProbeLog(app, report)
        return report
    }

    /**
     * Read-only multi-display probe: inspects every Android Display visible to third-party apps
     * (including KX11_A2 Display 1 800x480 HUD candidate and Display 3/4 1920x720 cluster displays).
     */
    fun probeAllDisplays(context: Context): String {
        val app = context.applicationContext
        val dm = app.getSystemService(DisplayManager::class.java)
            ?: return "[Displays] DisplayManager unavailable"
        val all = dm.displays.orEmpty()
        val presIds = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .orEmpty()
            .map { it.displayId }
            .toSet()
        val log = StringBuilder()
        log.appendLine("[Displays] total=${all.size} presentationCategoryIds=$presIds")
        for (d in all) {
            val size = Point()
            @Suppress("DEPRECATION")
            d.getRealSize(size)
            val isPres = d.displayId in presIds
            val hasPresFlag = (d.flags and Display.FLAG_PRESENTATION) != 0
            val hint = when {
                d.displayId == 1 && size.x == 800 && size.y == 480 -> " <-- AR-HUD 候选屏(800x480)"
                d.displayId == 4 && size.x == 1920 && size.y == 720 -> " <-- 主仪表投屏通道"
                d.displayId == 3 && size.x == 1920 && size.y == 720 -> " <-- 副仪表通道"
                else -> ""
            }
            log.appendLine(
                "  id=${d.displayId} name=\"${d.name}\" ${size.x}x${size.y} " +
                    "state=${d.state} valid=${d.isValid} presCat=$isPres presFlag=$hasPresFlag$hint",
            )
        }
        val report = log.toString().trim()
        appendProbeLog(app, report)
        return report
    }

    internal fun createOwnershipCallbackProxy(
        callbackInterface: Class<*>,
        onGranted: (Int) -> Unit,
        onLost: (Int) -> Unit,
    ): Any = Proxy.newProxyInstance(
        callbackInterface.classLoader,
        arrayOf(callbackInterface),
    ) { proxy, method, args ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            "toString" -> "Kx11FocusCallback@${Integer.toHexString(System.identityHashCode(proxy))}"
            "onAppFocusOwnershipGranted" -> {
                (args?.getOrNull(0) as? Int)?.let(onGranted)
                null
            }
            "onAppFocusOwnershipLost" -> {
                (args?.getOrNull(0) as? Int)?.let(onLost)
                null
            }
            else -> null
        }
    }

    internal fun appendProbeLog(context: Context, message: String) {
        runCatching {
            val file = File(context.filesDir, "kx11_cluster_probe.log")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            file.appendText("[$ts] $message\n")
        }
    }
}
