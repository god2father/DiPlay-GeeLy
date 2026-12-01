package com.shilapi.xcertplay.hud

import android.content.Context
import android.util.Log
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Reflection-only controller for KX11_A2's built-in `ecarx.adaptapi.jar`
 * `DimInteraction` / `DimMenuInteraction` cluster layout APIs.
 *
 * Design guards:
 * 1. Holds a single process-wide `DimInteraction` / `DimMenuInteraction` instance created with
 *    `applicationContext` (never calling the abstract/stub constructor directly) to prevent
 *    ServiceConnection leaks and no-op stub bindings.
 * 2. Registers an `IConnectable.IConnectWatcher` dynamic proxy (with explicit `Object`
 *    `hashCode`/`equals`/`toString` handling to avoid NPE inside OEM watcher sets) so
 *    `getDimMenuInteraction()` and any pending `switchNaviMode()` call execute as soon as the
 *    OEM Binder actually connects.
 * 3. Edge-triggered only: switches layout once when CarPlay navigation starts and NEVER loops
 *    or re-asserts, so pressing the left stalk button to view fuel consumption / TPMS stays
 *    untouched. Always restores `MODE_DEFAULT (1)` when navigation ends, CarPlay disconnects,
 *    or the user turns off the setting.
 */
object Kx11DimMenuController {
    private const val TAG = "DiPlay-KX11DimMenu"
    private const val DIM_INTERACTION_CLASS = "com.ecarx.xui.adaptapi.diminteraction.DimInteraction"
    private const val MENU_CLASS = "com.ecarx.xui.adaptapi.diminteraction.DimMenuInteraction"
    private const val MENU_INTERFACE = "com.ecarx.xui.adaptapi.diminteraction.IDimMenuInteraction"
    private const val CONNECTABLE_INTERFACE = "com.ecarx.xui.adaptapi.binder.IConnectable"
    private val WATCHER_INTERFACE_CANDIDATES = listOf(
        "com.ecarx.xui.adaptapi.binder.IConnectable\$IConnectWatcher",
        "com.ecarx.xui.adaptapi.binder.IConnectWatcher",
    )
    private const val FIRST_BIND_RETRY_DELAY_MS = 600L

    const val MODE_DEFAULT = 1
    const val MODE_SIMPLIFY = 2
    const val MODE_FULL_NAVI = 3

    private val lock = Any()
    /** Single write serialization lock shared by normal switches, probes, and cancel/restore. */
    private val dimWriteLock = Any()
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "diplay-kx11-dim-menu").apply { isDaemon = true }
    }
    private val probeWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "diplay-kx11-dim-probe").apply { isDaemon = true }
    }
    private val probeGeneration = AtomicLong(0L)
    private val probeRunning = AtomicBoolean(false)
    private val activeProbeThread = AtomicReference<Thread?>(null)
    // All probe restore metadata below is read/written exclusively under [dimWriteLock].
    private var activeProbeGen: Long = -1L
    private var activeProbeRestoreMode = MODE_DEFAULT
    private var activeProbeTouchedMode = false
    private var lastRestoredGeneration = -1L
    private var lastRestoreSucceeded = true
    private var initAttempted = false
    private var rootInstance: Any? = null
    private var watcherRegistered = false
    private var connected = false
    private var menuInstance: Any? = null
    private var switchNaviModeMethod: Method? = null
    private var naviActive = false
    private var safetyYielded = false
    private val themedWindow = ThemedWindowOwner()
    private var layoutRequested = false
    private var pendingMode: Int? = null
    private var pendingRetry: ScheduledFuture<*>? = null

    private fun navigationLayoutEnabled(app: Context): Boolean =
        Kx11DimSettings.clusterFullNaviLayoutEnabled(app) ||
            app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
                .getBoolean("cluster_map_enabled", false)

    fun warmup(context: Context) {
        val app = context.applicationContext
        if (Kx11DimSettings.isSupported() && navigationLayoutEnabled(app)) worker.execute { ensureInitialized(app) }
    }

    fun onNaviActiveChanged(context: Context, active: Boolean) {
        if (!active) cancelActiveProbeOnly()
        updateLayout(context) { naviActive = active }
    }

    /** Tokens carry no Activity or Window references and may be released out of order. */
    internal class ThemedWindowOwner {
        private var current: Any? = null
        val active get() = current != null
        fun shown(token: Any) { current = token }
        fun dismissed(token: Any) { if (current === token) current = null }
    }

    fun themedWindowShown(context: Context, token: Any) = updateLayout(context) { themedWindow.shown(token) }

    fun themedWindowDismissed(context: Context, token: Any) {
        cancelActiveProbeOnly()
        updateLayout(context) { themedWindow.dismissed(token) }
    }

    /**
     * Highest-priority safety override (Reverse gear, Unknown gear, or OEM focus loss).
     * Latches [safetyYielded] SYNCHRONOUSLY at call entry (before returning to caller) so no
     * already-queued navigation/reconnect/retry task can elevate to full-navi after yield begins.
     */
    fun setSafetyYielded(context: Context, yielded: Boolean) {
        if (yielded) {
            // Latch safety flag FIRST before cancelling probes or queuing default restore.
            synchronized(lock) {
                safetyYielded = true
                pendingRetry?.cancel(false)
                pendingRetry = null
                layoutRequested = false
                if (pendingMode == MODE_FULL_NAVI) pendingMode = MODE_DEFAULT
            }
            cancelActiveProbeOnly()
            if (Kx11DimSettings.isSupported()) {
                val app = context.applicationContext
                worker.execute { dispatchSwitch(app, MODE_DEFAULT) }
            }
            return
        }
        updateLayout(context) { safetyYielded = false }
    }

    /**
     * Clears a stale [safetyYielded] latch ONLY when no themed cluster window or active navigation
     * layout holds the cluster (e.g., after session teardown or lab reset). Never elevates the
     * cluster to full-navi on its own.
     */
    fun clearSafetyYieldIfIdle() {
        synchronized(lock) {
            if (!themedWindow.active && !naviActive) {
                safetyYielded = false
            }
        }
    }

    /**
     * Clears a stale [safetyYielded] latch now if already idle, and also queues a follow-up check
     * onto [worker] so it runs strictly AFTER any pending `themedWindowDismissed` /
     * `onNaviActiveChanged(false)` updates (eliminating cross-executor races during teardown).
     */
    fun clearSafetyYieldIfIdleQueued() {
        clearSafetyYieldIfIdle()
        worker.execute { clearSafetyYieldIfIdle() }
    }

    fun settingChanged(context: Context, enabled: Boolean) {
        if (!enabled) cancelActiveProbeOnly()
        updateLayout(context) {}
    }

    private fun cancelActiveProbeOnly(): Boolean {
        val wasRunning = probeRunning.get()
        probeGeneration.incrementAndGet()
        activeProbeThread.get()?.interrupt()
        return wasRunning
    }

    data class ProbeCancelResult(
        val cancelledProbe: Boolean,
        val restoreSucceeded: Boolean,
    )

    /**
     * Immediately cancels any running diagnostic probe (interrupting sleeps) and restores the OEM
     * default cluster layout under the unified [dimWriteLock]. Uses the exact restore mode
     * published for the active probe generation and records the restore outcome so `finally`
     * deduplicates and never overwrites with a second conflicting mode.
     */
    fun cancelProbeAndRestore(context: Context): ProbeCancelResult {
        // Interrupt sleeping probe thread immediately, then serialize generation advance,
        // deduplication check, and OEM restore strictly inside [dimWriteLock].
        activeProbeThread.get()?.interrupt()
        return synchronized(dimWriteLock) {
            val cancelled = probeRunning.get()
            probeGeneration.incrementAndGet()
            activeProbeThread.get()?.interrupt()
            val genToRecord = activeProbeGen
            val restoreMode = activeProbeRestoreMode
            val touched = activeProbeTouchedMode
            if (genToRecord >= 0L && lastRestoredGeneration == genToRecord) {
                return@synchronized ProbeCancelResult(cancelledProbe = cancelled, restoreSucceeded = lastRestoreSucceeded)
            }
            synchronized(lock) {
                pendingRetry?.cancel(false)
                pendingRetry = null
                layoutRequested = false
                pendingMode = restoreMode
            }
            val (menu, method) = synchronized(lock) { menuInstance to switchNaviModeMethod }
            val ok = if (menu != null && method != null) {
                runCatching {
                    val res = method.invoke(menu, restoreMode)
                    res != false
                }.getOrDefault(false)
            } else {
                !touched
            }
            if (ok) {
                synchronized(lock) {
                    if (pendingMode == restoreMode) pendingMode = null
                }
            }
            if (genToRecord >= 0L) {
                lastRestoredGeneration = genToRecord
                lastRestoreSucceeded = ok
            }
            ProbeCancelResult(cancelledProbe = cancelled, restoreSucceeded = ok)
        }
    }

    private fun updateLayout(context: Context, change: () -> Unit) {
        if (!Kx11DimSettings.isSupported()) return
        val app = context.applicationContext
        worker.execute {
            val full = synchronized(lock) {
                change()
                val wanted = !safetyYielded && (themedWindow.active || (naviActive && navigationLayoutEnabled(app)))
                if (wanted == layoutRequested && !(safetyYielded && pendingMode == MODE_FULL_NAVI)) return@execute
                pendingRetry?.cancel(false)
                pendingRetry = null
                layoutRequested = wanted
                wanted
            }
            dispatchSwitch(app, if (full) MODE_FULL_NAVI else MODE_DEFAULT)
        }
    }

    private fun dispatchSwitch(app: Context, mode: Int) {
        ensureInitialized(app)
        val effectiveMode = synchronized(lock) {
            val target = if (mode == MODE_FULL_NAVI && (safetyYielded || !layoutRequested)) MODE_DEFAULT else mode
            pendingMode = target
            target
        }
        val ok = resolveMenuIfReadyAndInvoke(effectiveMode)
        if (ok) {
            synchronized(lock) {
                if (pendingMode == effectiveMode) pendingMode = null
            }
            return
        }
        // Single delayed fallback in case the OEM Binder finishes connecting without invoking
        // IConnectWatcher; never loops.
        val future = worker.schedule({
            val stillWanted = synchronized(lock) {
                pendingRetry = null
                pendingMode == effectiveMode &&
                    (effectiveMode != MODE_FULL_NAVI || (!safetyYielded && layoutRequested))
            }
            if (!stillWanted) return@schedule
            val retryOk = resolveMenuIfReadyAndInvoke(effectiveMode)
            synchronized(lock) {
                if (retryOk && pendingMode == effectiveMode) {
                    pendingMode = null
                } else if (!retryOk && !connected) {
                    // Keep pendingMode armed for onConnected() callback if binder connects later.
                    Log.i(TAG, "Deferred switchNaviMode($effectiveMode) awaiting IConnectWatcher.onConnected")
                }
            }
        }, FIRST_BIND_RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
        synchronized(lock) { pendingRetry = future }
    }

    private fun ensureInitialized(app: Context) {
        synchronized(lock) {
            if (initAttempted && rootInstance != null) return
            if (initAttempted && rootInstance == null) return
            initAttempted = true
        }
        val created = createRootInstance(app)
        if (created == null) {
            Log.w(TAG, "AdaptAPI DimInteraction/DimMenuInteraction unavailable on this firmware")
            return
        }
        synchronized(lock) {
            rootInstance = created
        }
        val watcherRegisteredNow = registerConnectWatcherAndConnect(created)
        Log.i(TAG, "Initialized root=${created.javaClass.name} watcherRegistered=$watcherRegisteredNow")
        // Eagerly resolve menu handle in case the OEM SDK is synchronously ready.
        resolveMenuFromRoot(created)
    }

    private fun createRootInstance(app: Context): Any? {
        // Strategy 1 (Primary): DimInteraction.create(Context) factory.
        runCatching {
            val dimCls = Class.forName(DIM_INTERACTION_CLASS)
            val dim = dimCls.getMethod("create", Context::class.java).invoke(null, app)
            if (dim != null) {
                Log.i(TAG, "Strategy 1 DimInteraction.create() -> ${dim.javaClass.name}")
                return dim
            }
        }.onFailure {
            Log.w(TAG, "Strategy 1 DimInteraction.create() failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        // Strategy 2 (Fallback): DimMenuInteraction.create(Context) factory.
        runCatching {
            val menuCls = Class.forName(MENU_CLASS)
            val menu = menuCls.getMethod("create", Context::class.java).invoke(null, app)
            if (menu != null) {
                Log.i(TAG, "Strategy 2 DimMenuInteraction.create() -> ${menu.javaClass.name}")
                return menu
            }
        }.onFailure {
            Log.w(TAG, "Strategy 2 DimMenuInteraction.create() failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        return null
    }

    private fun registerConnectWatcherAndConnect(target: Any): Boolean {
        synchronized(lock) {
            if (watcherRegistered) return true
        }
        val connectableCls = runCatching { Class.forName(CONNECTABLE_INTERFACE) }.getOrNull()
        val isConnectable = connectableCls != null && connectableCls.isInstance(target)
        var registered = false
        if (isConnectable) {
            val watcherInterface = resolveWatcherInterface(target.javaClass.classLoader)
            if (watcherInterface != null) {
                runCatching {
                    val proxy = createConnectWatcherProxy(
                        watcherInterface = watcherInterface,
                        onConnected = { onBinderConnected() },
                        onDisconnected = { onBinderDisconnected() },
                    )
                    connectableCls!!.getMethod("registerConnectWatcher", watcherInterface).invoke(target, proxy)
                    synchronized(lock) { watcherRegistered = true }
                    registered = true
                }.onFailure {
                    Log.w(TAG, "registerConnectWatcher failed: ${it.javaClass.simpleName}: ${it.message}")
                }
            }
            runCatching {
                connectableCls!!.getMethod("connect").invoke(target)
                Log.i(TAG, "Invoked IConnectable.connect() on ${target.javaClass.name}")
            }.onFailure {
                Log.w(TAG, "IConnectable.connect() failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
        return registered
    }

    private fun onBinderConnected() {
        Log.i(TAG, "IConnectWatcher.onConnected()")
        worker.execute {
            val root: Any?
            val modeToReplay: Int?
            synchronized(lock) {
                connected = true
                root = rootInstance
                modeToReplay = when (val pending = pendingMode) {
                    MODE_FULL_NAVI -> if (!safetyYielded && layoutRequested) pending else MODE_DEFAULT
                    else -> pending
                }
            }
            if (root != null) {
                resolveMenuFromRoot(root)
            }
            if (modeToReplay != null) {
                val ok = invokeSwitch(modeToReplay)
                if (ok) {
                    synchronized(lock) {
                        if (pendingMode == modeToReplay) pendingMode = null
                    }
                }
            }
        }
    }

    private fun onBinderDisconnected() {
        Log.w(TAG, "IConnectWatcher.onDisConnected()")
        synchronized(lock) {
            connected = false
            menuInstance = null
            switchNaviModeMethod = null
        }
    }

    private fun resolveMenuIfReadyAndInvoke(mode: Int): Boolean {
        val root = synchronized(lock) { rootInstance } ?: return false
        val hasMenu = synchronized(lock) { menuInstance != null && switchNaviModeMethod != null }
        if (!hasMenu) {
            resolveMenuFromRoot(root)
        }
        return invokeSwitch(mode)
    }

    private fun resolveMenuFromRoot(root: Any): Boolean {
        val direct = findSwitchMethod(root)
        if (direct != null) {
            synchronized(lock) {
                menuInstance = root
                switchNaviModeMethod = direct
            }
            Log.i(TAG, "Resolved menu directly on ${root.javaClass.name}")
            return true
        }
        val getter = listOf("getDimMenuInteraction", "getMenuInteraction").firstNotNullOfOrNull { name ->
            runCatching { root.javaClass.getMethod(name) }.getOrNull()
        } ?: return false
        val menu = runCatching { getter.invoke(root) }.onFailure {
            Log.w(TAG, "${getter.name}() failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull() ?: return false
        val method = findSwitchMethod(menu) ?: return false
        synchronized(lock) {
            menuInstance = menu
            switchNaviModeMethod = method
        }
        Log.i(TAG, "Resolved menu via ${getter.name}() -> ${menu.javaClass.name}")
        return true
    }

    private fun resolveWatcherInterface(fallbackLoader: ClassLoader?): Class<*>? {
        for (name in WATCHER_INTERFACE_CANDIDATES) {
            runCatching { Class.forName(name) }.getOrNull()?.let { return it }
            if (fallbackLoader != null) {
                runCatching { Class.forName(name, false, fallbackLoader) }.getOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun findSwitchMethod(instance: Any): Method? {
        val ifaceMethod = runCatching {
            val iface = Class.forName(MENU_INTERFACE)
            if (iface.isInstance(instance)) iface.getMethod("switchNaviMode", Int::class.javaPrimitiveType) else null
        }.getOrNull()
        val method = ifaceMethod ?: runCatching {
            instance.javaClass.getMethod("switchNaviMode", Int::class.javaPrimitiveType)
        }.getOrNull()
        method?.isAccessible = true
        return method
    }

    private fun invokeSwitch(mode: Int): Boolean = synchronized(dimWriteLock) {
        val blocked = synchronized(lock) {
            mode == MODE_FULL_NAVI && (safetyYielded || !layoutRequested)
        }
        if (blocked) return@synchronized false
        val (instance, method) = synchronized(lock) { menuInstance to switchNaviModeMethod }
        if (instance == null || method == null) return@synchronized false
        runCatching {
            val result = method.invoke(instance, mode)
            Log.i(TAG, "switchNaviMode($mode) -> $result")
            result != false
        }.onFailure {
            Log.w(TAG, "switchNaviMode($mode) failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * Creates a dynamic proxy implementing the OEM `IConnectWatcher` interface.
     * Explicitly handles [Object.hashCode], [Object.equals], and [Object.toString] so OEM SDK
     * collections (`HashSet`/`HashMap`) never NPE when unboxing proxy return values.
     */
    internal fun createConnectWatcherProxy(
        watcherInterface: Class<*>,
        onConnected: () -> Unit,
        onDisconnected: () -> Unit,
    ): Any = Proxy.newProxyInstance(
        watcherInterface.classLoader,
        arrayOf(watcherInterface),
    ) { proxy, method, args ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            "toString" -> "Kx11ConnectWatcher@${Integer.toHexString(System.identityHashCode(proxy))}"
            "onConnected" -> {
                onConnected()
                null
            }
            "onDisConnected", "onDisconnected" -> {
                onDisconnected()
                null
            }
            else -> defaultReturnValue(method.returnType)
        }
    }

    private fun defaultReturnValue(returnType: Class<*>): Any? = when (returnType) {
        Boolean::class.javaPrimitiveType -> false
        Byte::class.javaPrimitiveType -> 0.toByte()
        Short::class.javaPrimitiveType -> 0.toShort()
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Char::class.javaPrimitiveType -> '\u0000'
        else -> null
    }

    /**
     * Plan 2 (AdaptAPI reflection): Enumerates all `public static final int` mode constants from
     * `IDimMenuInteraction`, `DimMenuInteraction`, and `INaviInteraction` loaded in the app's
     * ClassLoader (zero OEM APK modification).
     */
    fun enumerateModeConstants(): Map<String, Int> {
        val result = linkedMapOf<String, Int>()
        val classNames = listOf(
            MENU_INTERFACE,
            MENU_CLASS,
            "com.ecarx.xui.adaptapi.diminteraction.INaviInteraction",
            "com.ecarx.xui.adaptapi.diminteraction.IDimMenuInteraction\$NaviMode",
        )
        for (name in classNames) {
            val cls = runCatching { Class.forName(name) }.getOrNull() ?: continue
            extractStaticIntConstants(cls, result)
        }
        return result
    }

    internal fun extractStaticIntConstants(cls: Class<*>, out: MutableMap<String, Int>) {
        val shortName = cls.simpleName
        for (field in cls.fields) {
            val mods = field.modifiers
            if (!java.lang.reflect.Modifier.isStatic(mods) || !java.lang.reflect.Modifier.isFinal(mods)) continue
            if (field.type != Int::class.javaPrimitiveType) continue
            runCatching {
                val value = field.getInt(null)
                out["$shortName.${field.name}"] = value
            }
        }
    }

    /**
     * Resolves a safe default/off mode value to restore the OEM cluster after diagnostic probing.
     */
    internal fun resolveRestoreMode(constants: Map<String, Int>): Int {
        val preferredTokens = listOf("OFF", "CLOSE", "EXIT", "NORMAL", "DEFAULT", "NONE")
        for (token in preferredTokens) {
            val matched = constants.entries.firstOrNull { (k, v) ->
                k.contains(token, ignoreCase = true) && v in 0..10
            }
            if (matched != null) return matched.value
        }
        return MODE_DEFAULT
    }

    internal data class ProbeStepOutcome(
        val succeeded: Boolean,
        val detail: String,
    )

    internal data class ProbeRunSummary(
        val lines: List<String>,
        val cancelled: Boolean,
        val restoreSucceeded: Boolean,
    )

    /**
     * Invokes `switchNaviMode` sequentially across [candidateModes] with interruptible pauses so
     * visual changes on the cluster can be observed. Checks [isCancelled] before/after every step
     * and unconditionally restores [restoreMode] in `finally`, explicitly reporting restore failure.
     */
    internal fun probeModesSequentially(
        candidateModes: Collection<Int>,
        restoreMode: Int,
        stepDelayMs: Long,
        invokeMode: (Int) -> ProbeStepOutcome,
        isCancelled: () -> Boolean = { false },
        sleepFn: (Long) -> Boolean = { ms ->
            if (ms <= 0L) true else try {
                Thread.sleep(ms)
                true
            } catch (_: InterruptedException) {
                false
            }
        },
        onStep: (String) -> Unit = {},
    ): ProbeRunSummary {
        val lines = mutableListOf<String>()
        var cancelled = false
        var restoreSucceeded = false
        try {
            for (mode in candidateModes) {
                if (isCancelled()) {
                    cancelled = true
                    lines.add("  CANCELLED before switchNaviMode($mode)")
                    break
                }
                val outcome = invokeMode(mode)
                val line = "  switchNaviMode($mode) -> ${outcome.detail}"
                lines.add(line)
                runCatching { onStep("[Plan 2]$line") }
                if (isCancelled()) {
                    cancelled = true
                    lines.add("  CANCELLED after switchNaviMode($mode)")
                    break
                }
                if (stepDelayMs > 0L) {
                    if (!sleepFn(stepDelayMs) || isCancelled()) {
                        cancelled = true
                        lines.add("  CANCELLED during dwell after switchNaviMode($mode)")
                        break
                    }
                }
            }
        } finally {
            val restoreOutcome = invokeMode(restoreMode)
            restoreSucceeded = restoreOutcome.succeeded
            val statusTag = if (restoreSucceeded) "OK" else "RESTORE_FAILED"
            val restoreLine = "  restore switchNaviMode($restoreMode) [$statusTag] -> ${restoreOutcome.detail}"
            lines.add(restoreLine)
            runCatching { onStep("[Plan 2]$restoreLine") }
        }
        return ProbeRunSummary(lines = lines, cancelled = cancelled, restoreSucceeded = restoreSucceeded)
    }

    /**
     * Plan 2 diagnostic probe: runs on dedicated [probeWorker] (never blocking `worker` /
     * `onConnected` callbacks), enforces mutual exclusion, supports instant cancellation via
     * [cancelProbeAndRestore], and always restores the OEM default mode in `finally`.
     */
    fun probeAllModes(
        context: Context,
        stepDelayMs: Long = 1_500L,
        onStep: (String) -> Unit = {},
        onReport: (String) -> Unit,
    ) {
        val app = context.applicationContext
        if (!probeRunning.compareAndSet(false, true)) {
            runCatching { onReport("[Plan 2] SKIP: 已有模式探测正在运行，请等待完成或点击一键恢复取消。") }
            return
        }
        // Clear any stale safetyYielded left over from a prior Plan 1 focus-loss test when no
        // active CarPlay cluster projection window is currently mounted.
        clearSafetyYieldIfIdle()
        val myGen = probeGeneration.incrementAndGet()
        probeWorker.execute {
            activeProbeThread.set(Thread.currentThread())
            try {
                val report = StringBuilder()
                report.appendLine("[Plan 2] AdaptAPI DimMenuInteraction Full State Machine Probe")
                worker.execute { ensureInitialized(app) }
                val deadline = System.currentTimeMillis() + 1_200L
                while (!synchronized(lock) { connected } &&
                    probeGeneration.get() == myGen &&
                    System.currentTimeMillis() < deadline
                ) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                val (root, isConnected, hasWatcher) = synchronized(lock) {
                    Triple(rootInstance, connected, watcherRegistered)
                }
                report.appendLine("root=${root?.javaClass?.name ?: "null"} watcherRegistered=$hasWatcher connected=$isConnected")
                if (root != null) resolveMenuFromRoot(root)
                val (menu, method) = synchronized(lock) { menuInstance to switchNaviModeMethod }
                report.appendLine("menu=${menu?.javaClass?.name ?: "null"} switchNaviMode=${method?.toString() ?: "null"}")

                val constants = enumerateModeConstants()
                if (constants.isEmpty()) {
                    report.appendLine("constants: (none found in ClassLoader)")
                } else {
                    report.appendLine("constants (${constants.size}):")
                    constants.entries.take(30).forEach { (k, v) -> report.appendLine("  $k = $v") }
                }

                val restoreMode = resolveRestoreMode(constants)
                val cancelledBeforePublish = synchronized(dimWriteLock) {
                    if (probeGeneration.get() != myGen || synchronized(lock) { safetyYielded }) {
                        true
                    } else {
                        activeProbeGen = myGen
                        activeProbeRestoreMode = restoreMode
                        activeProbeTouchedMode = false
                        false
                    }
                }
                val candidateModes = linkedSetOf<Int>()
                constants.filterKeys { it.contains("NAVI", ignoreCase = true) || it.contains("MODE", ignoreCase = true) }
                    .values.forEach { if (it in 0..10) candidateModes.add(it) }
                listOf(1, 2, 3).forEach { candidateModes.add(it) }
                candidateModes.remove(restoreMode)

                if (cancelledBeforePublish) {
                    report.appendLine("CANCELLED before probe started")
                } else if (menu != null && method != null) {
                    val summary = probeModesSequentially(
                        candidateModes = candidateModes,
                        restoreMode = restoreMode,
                        stepDelayMs = stepDelayMs,
                        isCancelled = {
                            probeGeneration.get() != myGen ||
                                Thread.currentThread().isInterrupted ||
                                synchronized(lock) { safetyYielded }
                        },
                        invokeMode = { mode ->
                            synchronized(dimWriteLock) {
                                if (mode == restoreMode) {
                                    // Deduplicate if cancelProbeAndRestore already restored this generation.
                                    if (lastRestoredGeneration == myGen) {
                                        return@synchronized ProbeStepOutcome(
                                            lastRestoreSucceeded,
                                            "already_restored_by_cancel(ok=$lastRestoreSucceeded)",
                                        )
                                    }
                                    val outcome = runCatching {
                                        val res = method.invoke(menu, restoreMode)
                                        val ok = res != false
                                        ProbeStepOutcome(ok, "returned=$res")
                                    }.getOrElse { err ->
                                        val rootErr = err.cause ?: err
                                        ProbeStepOutcome(false, "ERR=${rootErr.javaClass.simpleName}:${rootErr.message}")
                                    }
                                    lastRestoredGeneration = myGen
                                    lastRestoreSucceeded = outcome.succeeded
                                    return@synchronized outcome
                                }
                                // Enforce cancellation atomically at the write boundary for candidate steps.
                                val cancelledAtBoundary =
                                    probeGeneration.get() != myGen ||
                                        Thread.currentThread().isInterrupted ||
                                        synchronized(lock) { safetyYielded }
                                if (cancelledAtBoundary) {
                                    ProbeStepOutcome(false, "SKIPPED_CANCELLED_AT_WRITE_BOUNDARY")
                                } else {
                                    activeProbeTouchedMode = true
                                    runCatching {
                                        val res = method.invoke(menu, mode)
                                        val ok = res != false
                                        ProbeStepOutcome(ok, "returned=$res")
                                    }.getOrElse { err ->
                                        val rootErr = err.cause ?: err
                                        ProbeStepOutcome(false, "ERR=${rootErr.javaClass.simpleName}:${rootErr.message}")
                                    }
                                }
                            }
                        },
                        onStep = onStep,
                    )
                    summary.lines.forEach { report.appendLine(it) }
                    if (!summary.restoreSucceeded) {
                        report.appendLine("WARNING: 自动归位返回失败，请使用左侧拨杆或重启仪表视图核验。")
                    }
                } else {
                    report.appendLine("SKIP switchNaviMode: menu handle unavailable")
                }

                val text = report.toString().trim()
                runCatching {
                    java.io.File(app.filesDir, "kx11_cluster_probe.log").appendText("$text\n")
                }
                runCatching { onReport(text) }
            } finally {
                Thread.interrupted() // clear interrupt flag on reusable worker thread
                activeProbeThread.set(null)
                probeRunning.set(false)
            }
        }
    }

    /** Test-only reset helper. */
    internal fun resetForTest() {
        synchronized(lock) {
            pendingRetry?.cancel(false)
            pendingRetry = null
            initAttempted = false
            rootInstance = null
            watcherRegistered = false
            connected = false
            menuInstance = null
            switchNaviModeMethod = null
            naviActive = false
            safetyYielded = false
            layoutRequested = false
            pendingMode = null
        }
        synchronized(dimWriteLock) {
            activeProbeGen = -1L
            activeProbeRestoreMode = MODE_DEFAULT
            activeProbeTouchedMode = false
            lastRestoredGeneration = -1L
            lastRestoreSucceeded = true
        }
    }
}
