package com.shilapi.xcertplay.cluster

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import com.shilapi.xcertplay.ClusterMapPresentation
import com.shilapi.xcertplay.Kx11ClusterDisplay
import com.shilapi.xcertplay.hud.Kx11DimMenuController
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val OFFICIAL_DIM_INTERACTION = "com.ecarx.xui.adaptapi.diminteraction.DimInteraction"
private const val DIM_DISPLAY_MODE_KEY = "EXT_KEY_DIM_DISPLAY_MODE"
private const val ACTION_DIM_DISPLAY_FULL = 0x23
private const val ACTION_DIM_DISPLAY_OFF = 0x21
private const val MENU_TAB_NAVIGATION = 2
private const val MENU_TAB_MENU_CLOSE = 5

internal fun createOfficialDimInteraction(app: Context, classLoader: ClassLoader = app.classLoader): Any =
    checkNotNull(Class.forName(OFFICIAL_DIM_INTERACTION, true, classLoader)
        .getMethod("create", Context::class.java).invoke(null, app)) { "DimInteraction.create returned null" }

internal fun runOfficialClusterSwitch(
    dim: Any,
    restore: Boolean,
    canWrite: () -> Boolean = { true },
): String = buildString {
    fun report(step: String, action: () -> String) {
        try {
            appendLine("$step -> ${action()}")
        } catch (error: Exception) {
            val cause = (error as? InvocationTargetException)?.targetException ?: error
            appendLine("$step -> ERROR: ${cause.javaClass.simpleName}")
        } catch (error: LinkageError) {
            appendLine("$step -> ERROR: ${error.javaClass.simpleName}")
        }
    }
    if (!restore) {
        report("getShowPresentationOption()") {
            (dim.javaClass.getMethod("getShowPresentationOption").invoke(dim) as Int).toString()
        }
    }
    val mode = if (restore) ACTION_DIM_DISPLAY_OFF else ACTION_DIM_DISPLAY_FULL
    report("updateExtensionInfo($DIM_DISPLAY_MODE_KEY=0x${mode.toString(16)})") {
        if (!canWrite()) return@report "SKIP: lab session inactive"
        val getter = dim.javaClass.getMethod("getNaviInteraction")
        val navi = getter.invoke(dim) ?: return@report "UNAVAILABLE"
        val update = getter.returnType.getMethod("updateExtensionInfo", Bundle::class.java)
        val info = Bundle().apply { putInt(DIM_DISPLAY_MODE_KEY, mode) }
        if (!canWrite()) return@report "SKIP: lab session inactive"
        val result = update.invoke(navi, info)
        if (result == null) "OK" else "returned $result"
    }
    val tab = if (restore) MENU_TAB_MENU_CLOSE else MENU_TAB_NAVIGATION
    report("requestDimSwitchTabWindow($tab)") {
        if (!canWrite()) return@report "SKIP: lab session inactive"
        val getter = dim.javaClass.getMethod("getDimMenuInteraction")
        val menu = getter.invoke(dim) ?: return@report "UNAVAILABLE"
        val switchTab = getter.returnType.getMethod("requestDimSwitchTabWindow", Int::class.javaPrimitiveType)
        if (!canWrite()) return@report "SKIP: lab session inactive"
        val result = switchTab.invoke(menu, tab)
        if (result == null) "OK" else "returned $result"
    }
}.trimEnd()

/**
 * AAOS 11 Instrument Cluster focus & launch controller for 2025 Geely Xingyue L (KX11_A2).
 *
 * Lock & threading invariants (zero MainLooper <-> ioWorker deadlock):
 * - [tokenLock] is a pure in-memory lock protecting only session token state (never performs
 *   Binder IPC, disk I/O, or calls into [Kx11DimMenuController]).
 * - [binderLock] is ONLY acquired on the background [ioWorker] thread; the UI main thread NEVER
 *   acquires [binderLock] or invokes synchronous `Car.createCar` / `abandonAppFocus` /
 *   `Kx11DimMenuController.cancelProbeAndRestore`.
 * - `Car.createCar` prefers the Android 11 bounded-timeout overload (`2_000 ms`) so an unavailable
 *   `car_service` can never block [ioWorker] forever.
 * - Passive focus monitor handles both OEM acquisition (`active = true` -> hide window + yield DIM)
 *   and OEM release (`active = false` -> restore persistent themed cluster visibility if gear is safe).
 */
internal object Kx11ClusterFocusController {
    private const val TAG = "DiPlay-KX11ClusterFocus"
    private const val CAR_CLASS = "android.car.Car"
    private const val APP_FOCUS_SERVICE = "app_focus"
    private const val CAR_CREATE_TIMEOUT_MS = 2_000L
    private const val SWITCH_SERVICE_PROBE_TIMEOUT_MS = 250L
    private const val DIM_MENU_SERVICE_ACTION = "android.intent.action.GEELY_DIM_MENU_SERVICE"
    private const val MAX_LOG_BYTES = 256 * 1024L
    private const val MAX_SDK_CONSTANTS = 80
    private val dimConstantKeywords = listOf(
        "DIM", "NAVI", "MAP", "CLUSTER", "DISPLAY", "SCREEN", "PROJ", "MODE", "FLY", "HUD", "SWITCH",
    )
    const val APP_FOCUS_TYPE_NAVIGATION = 1
    const val APP_FOCUS_REQUEST_SUCCEEDED = 1

    /** Pure in-memory lock for session token transitions — never holds Binder or disk I/O. */
    private val tokenLock = Any()
    /** Background-only lock for Car / CarAppFocusManager Binder objects (never acquired on main thread). */
    private val binderLock = Any()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "diplay-kx11-cluster-focus").apply { isDaemon = true }
    }
    private val sessionSeq = AtomicLong(0L)
    private val passiveMonitorGen = AtomicLong(0L)
    @Volatile private var activeLabSessionToken = 0L
    // Accessed only on ioWorker. Keep the same SDK instance for the paired restore.
    private var officialSwitchApiProbed = false
    private var officialSwitchSessionToken = 0L
    private var officialDim: Any? = null

    private var carInstance: Any? = null
    private var focusManager: Any? = null
    private var ownershipCallbackProxy: Any? = null
    private var passiveCarInstance: Any? = null
    private var passiveFocusManager: Any? = null
    private var passiveFocusListenerProxy: Any? = null

    @Volatile private var ownsNavigationFocus = false
    @Volatile private var ownershipLostListener: (() -> Unit)? = null
    @Volatile private var focusRestoredListener: (() -> Unit)? = null
    private val extraOwnershipLostListeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var activeGrantedCallback: (() -> Unit)? = null
    @Volatile private var activeLostCallback: (() -> Unit)? = null
    @Volatile private var activeCallbackSessionToken = 0L

    fun beginLabSession(): Long = synchronized(tokenLock) {
        val token = sessionSeq.incrementAndGet()
        activeLabSessionToken = token
        token
    }

    /** Lock-free volatile read so UI visibility checks never contend with background Binder work. */
    fun isLabSessionActive(token: Long): Boolean = token != 0L && activeLabSessionToken == token

    /**
     * Ends a lab dialog session without blocking the UI thread:
     * 1. Atomically revokes the token under [tokenLock].
     * 2. Immediately dismisses any [DiPlayClusterActivity] owned by [token].
     * 3. Dispatches focus release, DIM probe cancel/restore, and idle safetyYield reset to [ioWorker].
     */
    fun endLabSession(context: Context, token: Long): String {
        val shouldClean = synchronized(tokenLock) {
            if (token == 0L || activeLabSessionToken != token) {
                false
            } else {
                activeLabSessionToken = 0L
                true
            }
        }
        if (!shouldClean) {
            return "[Reset] SKIP: 过期会话令牌 ($token) 已忽略，不影响当前会话"
        }
        return dispatchRestoreWindowFirstAsync(context.applicationContext, expectedToken = token, onComplete = null)
    }

    fun setOnOwnershipLostListener(listener: (() -> Unit)?) {
        ownershipLostListener = listener
    }

    fun setOnFocusRestoredListener(listener: (() -> Unit)?) {
        focusRestoredListener = listener
    }

    fun addOnOwnershipLostListener(listener: () -> Unit): () -> Unit {
        extraOwnershipLostListeners.add(listener)
        return { extraOwnershipLostListeners.remove(listener) }
    }

    fun hasNavigationFocus(): Boolean = ownsNavigationFocus

    /**
     * Creates an `android.car.Car` client using the Android 11 bounded-timeout overload when
     * available so an unavailable `car_service` cannot hang `ioWorker` forever.
     */
    private fun createCarBounded(app: Context): Any? {
        val carCls = runCatching { Class.forName(CAR_CLASS) }.getOrNull() ?: return null
        // Prefer Android 11 Car.createCar(Context, Handler?, long, CarServiceLifecycleListener)
        runCatching {
            val listenerCls = Class.forName("android.car.Car\$CarServiceLifecycleListener")
            val method = carCls.getMethod(
                "createCar",
                Context::class.java,
                Handler::class.java,
                Long::class.javaPrimitiveType,
                listenerCls,
            )
            val noopListener = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls)) { p, m, args ->
                when (m.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.getOrNull(0)
                    "toString" -> "Kx11CarLifecycle@${Integer.toHexString(System.identityHashCode(p))}"
                    else -> null
                }
            }
            return method.invoke(null, app, null, CAR_CREATE_TIMEOUT_MS, noopListener)
        }
        return runCatching {
            carCls.getMethod("createCar", Context::class.java).invoke(null, app)
        }.getOrNull()
    }

    /**
     * Passive read-only OEM navigation focus monitor bound to normal cluster projection lifecycle.
     * Listens for both OEM acquisition (`active == true` -> hide window + yield DIM) and OEM
     * release (`active == false` -> notify host so persistent themed cluster can resume safely).
     */
    fun startPassiveNavigationFocusMonitor(context: Context) {
        val app = context.applicationContext
        val myMonitorGen = passiveMonitorGen.incrementAndGet()
        ioWorker.execute {
            synchronized(binderLock) {
                if (passiveMonitorGen.get() != myMonitorGen || passiveFocusListenerProxy != null) return@execute
                runCatching {
                    val car = createCarBounded(app) ?: return@runCatching
                    val mgr = car.javaClass
                        .getMethod("getCarManager", String::class.java)
                        .invoke(car, APP_FOCUS_SERVICE)
                    if (mgr == null) {
                        runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
                        return@runCatching
                    }
                    val listenerCls = Class.forName("android.car.CarAppFocusManager\$OnAppFocusChangedListener")
                    val proxy = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls)) { p, m, args ->
                        when (m.name) {
                            "hashCode" -> System.identityHashCode(p)
                            "equals" -> p === args?.getOrNull(0)
                            "toString" -> "Kx11PassiveFocusListener@${Integer.toHexString(System.identityHashCode(p))}"
                            "onAppFocusChanged" -> {
                                val appType = args?.getOrNull(0) as? Int
                                val active = args?.getOrNull(1) as? Boolean
                                if (appType == APP_FOCUS_TYPE_NAVIGATION && passiveMonitorGen.get() == myMonitorGen) {
                                    if (active == true && !ownsNavigationFocus) {
                                        Log.i(TAG, "Passive monitor: OEM acquired NAVIGATION focus")
                                        dispatchFocusYieldWindowFirst(app, tokenToCheck = 0L, requiredMonitorGen = myMonitorGen)
                                    } else if (active == false) {
                                        Log.i(TAG, "Passive monitor: OEM released NAVIGATION focus")
                                        dispatchFocusRestored(myMonitorGen)
                                    }
                                }
                                null
                            }
                            else -> null
                        }
                    }
                    mgr.javaClass.getMethod("addFocusListener", listenerCls, Int::class.javaPrimitiveType)
                        .invoke(mgr, proxy, APP_FOCUS_TYPE_NAVIGATION)
                    passiveCarInstance = car
                    passiveFocusManager = mgr
                    passiveFocusListenerProxy = proxy
                }.onFailure { err ->
                    Log.w(TAG, "startPassiveNavigationFocusMonitor unavailable: ${err.cause?.message ?: err.message}")
                }
            }
        }
    }

    fun stopPassiveNavigationFocusMonitor() {
        // Invalidate any already-queued main-thread callbacks synchronously before unregistering.
        passiveMonitorGen.incrementAndGet()
        ioWorker.execute {
            synchronized(binderLock) {
                val mgr = passiveFocusManager
                val proxy = passiveFocusListenerProxy
                val car = passiveCarInstance
                passiveFocusManager = null
                passiveFocusListenerProxy = null
                passiveCarInstance = null
                if (mgr != null && proxy != null) {
                    runCatching {
                        val listenerCls = Class.forName("android.car.CarAppFocusManager\$OnAppFocusChangedListener")
                        mgr.javaClass.getMethod("removeFocusListener", listenerCls).invoke(mgr, proxy)
                    }
                }
                if (car != null) {
                    runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
                }
            }
        }
    }

    private fun dispatchFocusYieldWindowFirst(app: Context, tokenToCheck: Long, requiredMonitorGen: Long = 0L) {
        val sequence = {
            if (requiredMonitorGen != 0L && passiveMonitorGen.get() != requiredMonitorGen) {
                // Stale queued callback from an already-dismissed projection session; ignore.
            } else {
                // 1. Execute window hide synchronously on main thread FIRST.
                runCatching { ownershipLostListener?.invoke() }
                extraOwnershipLostListeners.forEach { listener -> runCatching { listener() } }
                if (tokenToCheck == 0L || isLabSessionActive(tokenToCheck)) {
                    runCatching { activeLostCallback?.invoke() }
                }
                // 2. Latch DIM safety yield synchronously, then cancel/restore probe on worker.
                Kx11DimMenuController.setSafetyYielded(app, true)
                ioWorker.execute { Kx11DimMenuController.cancelProbeAndRestore(app) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sequence()
        } else {
            mainHandler.post(sequence)
        }
    }

    private fun dispatchFocusRestored(requiredMonitorGen: Long) {
        val action = {
            if (passiveMonitorGen.get() == requiredMonitorGen) {
                runCatching { focusRestoredListener?.invoke() }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Plan 1 (async): Requests `APP_FOCUS_TYPE_NAVIGATION` off the UI thread so Binder/file I/O
     * never stalls the main looper, strictly serialized with [sessionToken].
     */
    fun requestNavigationFocusAsync(
        context: Context,
        sessionToken: Long = 0L,
        onGranted: () -> Unit = {},
        onLost: () -> Unit = {},
        onResult: (String) -> Unit,
    ) {
        val app = context.applicationContext
        ioWorker.execute {
            if (sessionToken != 0L && !isLabSessionActive(sessionToken)) {
                runCatching { onResult("[Plan 1] SKIP: 实验室会话已关闭，取消申请导航焦点") }
                return@execute
            }
            val report = requestNavigationFocus(app, sessionToken, onGranted, onLost)
            runCatching { onResult(report) }
        }
    }

    /**
     * Plan 1: Requests `APP_FOCUS_TYPE_NAVIGATION` from `CarAppFocusManager`.
     * Runs strictly under background [binderLock] and checks [isLabSessionActive] before/after
     * `createCar` so an expired lab session never acquires focus.
     */
    fun requestNavigationFocus(
        context: Context,
        sessionToken: Long = 0L,
        onGranted: () -> Unit = {},
        onLost: () -> Unit = {},
    ): String {
        val app = context.applicationContext
        val log = StringBuilder()
        log.appendLine("[Plan 1] CarAppFocusManager.requestAppFocus(NAVIGATION)")
        synchronized(binderLock) {
            if (sessionToken != 0L && !isLabSessionActive(sessionToken)) {
                log.appendLine("SKIP: session token expired before requestAppFocus")
                return log.toString().trim()
            }
            activeCallbackSessionToken = sessionToken
            activeGrantedCallback = onGranted
            activeLostCallback = onLost
            try {
                val car = carInstance ?: createCarBounded(app)?.also { carInstance = it }
                if (car == null) {
                    val msg = "android.car.Car.createCar() returned null"
                    log.appendLine("FAIL: $msg")
                    appendProbeLog(app, log.toString())
                    return log.toString().trim()
                }
                if (sessionToken != 0L && !isLabSessionActive(sessionToken)) {
                    log.appendLine("SKIP: session token expired during Car.createCar()")
                    return log.toString().trim()
                }
                val mgr = focusManager ?: car.javaClass
                    .getMethod("getCarManager", String::class.java)
                    .invoke(car, APP_FOCUS_SERVICE)
                    ?.also { focusManager = it }
                if (mgr == null) {
                    val msg = "getCarManager(\"app_focus\") returned null"
                    log.appendLine("FAIL: $msg")
                    appendProbeLog(app, log.toString())
                    return log.toString().trim()
                }
                val callbackCls = Class.forName("android.car.CarAppFocusManager\$OnAppFocusOwnershipCallback")
                val proxy = ownershipCallbackProxy ?: createOwnershipCallbackProxy(
                    callbackInterface = callbackCls,
                    onGranted = { appType ->
                        if (appType == APP_FOCUS_TYPE_NAVIGATION) {
                            ownsNavigationFocus = true
                            Log.i(TAG, "onAppFocusOwnershipGranted(NAVIGATION)")
                            appendProbeLog(app, "[Plan 1] callback onAppFocusOwnershipGranted(type=$appType)")
                            val tok = activeCallbackSessionToken
                            if (tok == 0L || isLabSessionActive(tok)) {
                                runCatching { activeGrantedCallback?.invoke() }
                            }
                        }
                    },
                    onLost = { appType ->
                        if (appType == APP_FOCUS_TYPE_NAVIGATION) {
                            ownsNavigationFocus = false
                            Log.i(TAG, "onAppFocusOwnershipLost(NAVIGATION)")
                            appendProbeLog(app, "[Plan 1] callback onAppFocusOwnershipLost(type=$appType)")
                            dispatchFocusYieldWindowFirst(app, tokenToCheck = activeCallbackSessionToken)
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

    /** Background Binder cleanup for `APP_FOCUS_TYPE_NAVIGATION` (always runs on [ioWorker]). */
    private fun abandonNavigationFocusOnWorker(context: Context? = null, sessionToken: Long = 0L): Boolean {
        var abandoned = false
        synchronized(binderLock) {
            if (sessionToken != 0L && activeCallbackSessionToken != 0L && activeCallbackSessionToken != sessionToken) {
                return false
            }
            val hadFocus = ownsNavigationFocus || focusManager != null
            ownsNavigationFocus = false
            activeCallbackSessionToken = 0L
            activeGrantedCallback = null
            activeLostCallback = null
            val mgr = focusManager
            val proxy = ownershipCallbackProxy
            if (mgr != null && proxy != null) {
                runCatching {
                    val callbackCls = Class.forName("android.car.CarAppFocusManager\$OnAppFocusOwnershipCallback")
                    mgr.javaClass.getMethod("abandonAppFocus", callbackCls, Int::class.javaPrimitiveType)
                        .invoke(mgr, proxy, APP_FOCUS_TYPE_NAVIGATION)
                    abandoned = true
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
            if (!hadFocus) abandoned = false
        }
        context?.let { appendProbeLog(it.applicationContext, "[Plan 1] abandoned NAVIGATION focus (released=$abandoned)") }
        return abandoned
    }

    /**
     * Non-blocking one-tap / teardown safety cleanup (safe to call on UI main thread):
     * 1. Rejects stale non-zero [sessionToken] under pure-memory [tokenLock].
     * 2. Immediately dismisses any Display 4 [DiPlayClusterActivity] window.
     * 3. Offloads Binder focus release, DIM probe cancel/restore, and idle safety-yield reset
     *    to [ioWorker] so the UI thread never blocks on `dimWriteLock` or OEM Binder IPC.
     */
    fun restoreClusterDefaults(
        context: Context,
        sessionToken: Long = 0L,
        onComplete: ((String) -> Unit)? = null,
        forceOfficialRestore: Boolean = false,
    ): String {
        val allowed = synchronized(tokenLock) {
            sessionToken == 0L || activeLabSessionToken == sessionToken
        }
        if (!allowed) {
            val skip = "[Reset] SKIP: 过期会话令牌 ($sessionToken) 已拒绝执行全局恢复"
            onComplete?.let { runCatching { it(skip) } }
            return skip
        }
        return dispatchRestoreWindowFirstAsync(context.applicationContext, expectedToken = sessionToken,
            onComplete = onComplete, forceOfficialRestore = forceOfficialRestore)
    }

    fun probeOfficialClusterSwitchApis(context: Context, sessionToken: Long, onResult: (String) -> Unit) =
        probeOfficialClusterSwitchApis(context, sessionToken, { createOfficialDimInteraction(it) }, onResult)

    internal fun probeOfficialClusterSwitchApis(
        context: Context,
        sessionToken: Long,
        createDim: (Context) -> Any,
        onResult: (String) -> Unit,
    ) {
        val app = context.applicationContext
        ioWorker.execute {
            val result = when {
                !Kx11ClusterDisplay.supported() -> "SKIP: current model is not KX11_A2"
                !isLabSessionActive(sessionToken) -> "SKIP: lab session inactive"
                else -> officialSwitchReport {
                    val dim = officialDim ?: createDim(app)
                    officialDim = dim
                    officialSwitchApiProbed = true
                    officialSwitchSessionToken = sessionToken
                    runOfficialClusterSwitch(dim, restore = false) { isLabSessionActive(sessionToken) }
                }
            }
            val report = "[Test 3D]\n$result"
            appendProbeLog(app, report)
            mainHandler.post { if (isLabSessionActive(sessionToken)) onResult(report) }
        }
    }

    private fun officialSwitchReport(action: () -> String): String = runCatching(action).getOrElse {
        val cause = (it as? InvocationTargetException)?.targetException ?: it
        "ERROR: ${cause.javaClass.simpleName}"
    }

    private fun dispatchRestoreWindowFirstAsync(
        app: Context,
        expectedToken: Long,
        onComplete: ((String) -> Unit)?,
        forceOfficialRestore: Boolean = false,
    ): String {
        // Step 1 (immediate, zero-blocking): dismiss Display 4 ClusterActivity window first.
        val dismissedActivity = if (expectedToken == 0L) {
            DiPlayClusterActivity.dismissActive()
        } else {
            DiPlayClusterActivity.dismissForSession(expectedToken)
        }
        // Step 2 (background worker): release focus, cancel/restore DIM probe, clear idle safetyYielded.
        ioWorker.execute {
            val focusReleased = abandonNavigationFocusOnWorker(app, expectedToken)
            val dimRestore = Kx11DimMenuController.cancelProbeAndRestore(app)
            Kx11DimMenuController.clearSafetyYieldIfIdleQueued()
            val probedBySession = officialSwitchApiProbed &&
                (expectedToken == 0L || officialSwitchSessionToken == expectedToken)
            val forcedBySession = forceOfficialRestore && (expectedToken == 0L || isLabSessionActive(expectedToken))
            val restoreOfficial = Kx11ClusterDisplay.supported() && (probedBySession || forcedBySession)
            val officialReport = if (restoreOfficial) {
                val result = officialSwitchReport {
                    runOfficialClusterSwitch(officialDim ?: createOfficialDimInteraction(app), restore = true)
                }
                officialSwitchApiProbed = false
                officialSwitchSessionToken = 0L
                officialDim = null
                "\n[Reset Test 3D]\n$result"
            } else ""
            val msg = "[Reset] dismissedActivity=$dismissedActivity focusReleased=$focusReleased " +
                "dimProbeCancelled=${dimRestore.cancelledProbe} dimRestored=${dimRestore.restoreSucceeded}$officialReport"
            appendProbeLog(app, msg)
            onComplete?.let { runCatching { it(msg) } }
        }
        return "[Reset] 已撤除测试窗口 (dismissedActivity=$dismissedActivity)，正在后台释放焦点并恢复原车 DIM…"
    }

    /**
     * Plan 3: Launches [DiPlayClusterActivity] ONLY onto a physical display verified by
     * [ClusterMapPresentation.findDisplay] (refuses blind logical ID 4 fallback).
     */
    fun launchClusterActivityOnDisplay4(context: Context, labSessionToken: Long): String {
        val app = context.applicationContext
        val log = StringBuilder()
        if (!Kx11ClusterDisplay.supported()) {
            log.appendLine("[Plan 3] SKIP: current model is not KX11_A2")
            return log.toString().trim()
        }
        if (!isLabSessionActive(labSessionToken)) {
            log.appendLine("[Plan 3] SKIP: lab session token inactive")
            return log.toString().trim()
        }
        val display = ClusterMapPresentation.findDisplay(app)
        if (display == null) {
            log.appendLine("[Plan 3] FAIL: verified KX11 Display 4 (local:131 / 320dpi) not found; refusing blind displayId fallback")
            val report = log.toString().trim()
            appendProbeLog(app, report)
            return report
        }
        val targetDisplayId = display.displayId
        log.appendLine("[Plan 3] Launch DiPlayClusterActivity on verified displayId=$targetDisplayId name=\"${display.name}\"")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            log.appendLine("SKIP: requires API 26+")
            return log.toString().trim()
        }
        try {
            val intent = Intent(app, DiPlayClusterActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(DiPlayClusterActivity.EXTRA_LAB_SESSION_TOKEN, labSessionToken)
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
        val report = if (dm != null) describeDisplays(dm) else "[Displays] DisplayManager unavailable"
        appendProbeLog(app, report)
        val services = probeClusterSwitchServices(app)
        val adaptApi = probeAdaptApiDimInterfaces(app)
        appendProbeLog(app, adaptApi)
        return "$report\n\n$services\n\n$adaptApi"
    }

    fun probeAdaptApiDimInterfaces(context: Context, classLoader: ClassLoader = context.classLoader): String {
        val dimPackage = "com.ecarx.xui.adaptapi.diminteraction"
        val carPackage = "com.ecarx.xui.adaptapi.car"
        val dimTypes = listOf(
            "DimInteraction", "IDimInteraction", "INaviInteraction", "IDimMenuInteraction",
            "DimMenuInteraction", "IMediaInteraction", "IVrInteraction",
        )
        val dimConstantTypes = setOf("IDimMenuInteraction", "INaviInteraction")
        val carConstantTypes = listOf("vehicle.IVehicle", "vehicle.IDim", "base.ICarFunction")
        return buildString {
            appendLine("[AdaptAPI DIM interfaces]")
            for (name in dimTypes) {
                appendLine(describeSdkClass("$dimPackage.$name", classLoader, true, name in dimConstantTypes))
            }
            for (name in carConstantTypes) {
                appendLine(describeSdkClass("$carPackage.$name", classLoader, false, true))
            }
        }.trimEnd()
    }

    internal fun describeSdkClass(
        className: String,
        loader: ClassLoader,
        includeAllMethods: Boolean,
        filterConstants: Boolean,
    ): String = try {
        val type = Class.forName(className, false, loader)
        buildString {
            appendLine("  $className")
            if (includeAllMethods) {
                val signatures = type.methods.filter { it.declaringClass != Any::class.java }.map { method ->
                    val params = method.parameterTypes.joinToString(", ") { it.simpleName }
                    "${method.name}($params): ${method.returnType.simpleName}"
                }.sorted()
                for (signature in signatures) appendLine("    $signature")
            }
            if (filterConstants) {
                val fields = type.fields.filter { field ->
                    val modifiers = field.modifiers
                    Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers) && Modifier.isFinal(modifiers) &&
                        dimConstantKeywords.any { field.name.contains(it, ignoreCase = true) }
                }.sortedBy { it.name }
                appendLine("    constants: ${fields.size} total, ${fields.size.coerceAtMost(MAX_SDK_CONSTANTS)} shown")
                for (field in fields.take(MAX_SDK_CONSTANTS)) {
                    val value = try {
                        if (field.type.isPrimitive || field.type == String::class.java) {
                            when (val constant = field.get(null)) {
                                is Byte -> "0x${constant.toUByte().toString(16)}"
                                is Short -> "0x${constant.toUShort().toString(16)}"
                                is Int -> "0x${constant.toUInt().toString(16)}"
                                is Long -> "0x${constant.toULong().toString(16)}"
                                else -> constant.toString()
                            }
                        } else {
                            "<${field.type.simpleName}>"
                        }
                    } catch (_: IllegalAccessException) {
                        "<unavailable>"
                    } catch (_: LinkageError) {
                        "<unavailable>"
                    }
                    appendLine("    ${field.name}=$value")
                }
            }
        }.trimEnd()
    } catch (_: ClassNotFoundException) {
        "  $className: absent"
    } catch (_: LinkageError) {
        "  $className: absent"
    } catch (_: SecurityException) {
        "  $className: inaccessible"
    }

    private fun describeDisplays(dm: DisplayManager): String {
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
                d.displayId == 1 && size.x == 800 && size.y == 480 -> " <-- AR-HUD candidate (800x480)"
                d.displayId == 4 && size.x == 1920 && size.y == 720 -> " <-- primary cluster channel"
                d.displayId == 3 && size.x == 1920 && size.y == 720 -> " <-- secondary cluster channel"
                else -> ""
            }
            log.appendLine(
                "  id=${d.displayId} name=\"${d.name}\" ${size.x}x${size.y} " +
                    "state=${d.state} valid=${d.isValid} presCat=$isPres presFlag=$hasPresFlag$hint",
            )
        }
        return log.toString().trim()
    }

    @Suppress("DEPRECATION")
    fun probeClusterSwitchServices(context: Context): String {
        val app = context.applicationContext
        val pm = app.packageManager
        val targets = listOf(
            "com.autolink.multiwindow.service/.MultiWindowService",
            "com.geely.dimservice/.service.DimService",
            "com.geely.naviService/.NaviService",
            "com.autolink.diminteraction/.DIMNaviInteractioncService",
        )
        val report = buildString {
            appendLine("[Cluster switch services] bindService flags=0")
            for (target in targets) {
                val component = requireNotNull(ComponentName.unflattenFromString(target))
                val intent = Intent().setComponent(component)
                val visible = runCatching { pm.getPackageInfo(component.packageName, 0) }.isSuccess
                val service = runCatching { pm.resolveService(intent, 0)?.serviceInfo }.getOrNull()
                append(
                    "  $target packageVisible=$visible resolved=${service != null} " +
                        "exported=${service?.exported ?: "unknown"} " +
                        "permission=${if (service == null) "unknown" else service.permission ?: "none"} " +
                        "bind=${probeSwitchServiceBinding(app, intent)}",
                )
                if (component.packageName == "com.geely.dimservice") {
                    val menuIntent = Intent(DIM_MENU_SERVICE_ACTION).setPackage(component.packageName)
                    val menu = runCatching { pm.resolveService(menuIntent, 0)?.serviceInfo }.getOrNull()
                    val resolved = menu?.let { ComponentName(it.packageName, it.name).flattenToShortString() }
                    append(" action=$DIM_MENU_SERVICE_ACTION actionResolved=${resolved ?: "none"}")
                }
                appendLine()
            }
        }.trimEnd()
        appendProbeLog(app, report)
        return report
    }

    private fun probeSwitchServiceBinding(app: Context, intent: Intent): String {
        val connection = object : ServiceConnection {
            private val closed = AtomicBoolean()
            private val timeout = Runnable { unbind() }

            override fun onServiceConnected(name: ComponentName, binder: IBinder) = unbind()
            override fun onServiceDisconnected(name: ComponentName) = unbind()
            override fun onNullBinding(name: ComponentName) = unbind()
            override fun onBindingDied(name: ComponentName) = unbind()

            fun unbind() {
                if (!closed.compareAndSet(false, true)) return
                mainHandler.removeCallbacks(timeout)
                runCatching { app.unbindService(this) }
            }

            fun scheduleTimeout() {
                if (!closed.get()) mainHandler.postDelayed(timeout, SWITCH_SERVICE_PROBE_TIMEOUT_MS)
            }
        }
        // A zero-flags bind checks access without starting a stopped service.
        val result = runCatching { app.bindService(intent, connection, 0) }
        if (result.getOrNull() == true) connection.scheduleTimeout() else connection.unbind()
        return result.fold(Boolean::toString) { it.javaClass.simpleName }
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
        val app = context.applicationContext
        ioWorker.execute {
            runCatching {
                val file = File(app.filesDir, "kx11_cluster_probe.log")
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    file.writeText("[log rotated after exceeding ${MAX_LOG_BYTES} bytes]\n")
                }
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                file.appendText("[$ts] $message\n")
            }
        }
    }
}
