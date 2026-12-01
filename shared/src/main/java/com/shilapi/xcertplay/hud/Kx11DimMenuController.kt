package com.shilapi.xcertplay.hud

import android.content.Context
import android.util.Log
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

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
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "diplay-kx11-dim-menu").apply { isDaemon = true }
    }
    private var initAttempted = false
    private var rootInstance: Any? = null
    private var watcherRegistered = false
    private var connected = false
    private var menuInstance: Any? = null
    private var switchNaviModeMethod: Method? = null
    private var naviActive = false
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

    fun onNaviActiveChanged(context: Context, active: Boolean) = updateLayout(context) { naviActive = active }

    /** Tokens carry no Activity or Window references and may be released out of order. */
    internal class ThemedWindowOwner {
        private var current: Any? = null
        val active get() = current != null
        fun shown(token: Any) { current = token }
        fun dismissed(token: Any) { if (current === token) current = null }
    }

    fun themedWindowShown(context: Context, token: Any) = updateLayout(context) { themedWindow.shown(token) }

    fun themedWindowDismissed(context: Context, token: Any) = updateLayout(context) { themedWindow.dismissed(token) }

    fun settingChanged(context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) = updateLayout(context) {}

    private fun updateLayout(context: Context, change: () -> Unit) {
        if (!Kx11DimSettings.isSupported()) return
        val app = context.applicationContext
        worker.execute {
            val full = synchronized(lock) {
                change()
                val wanted = themedWindow.active || naviActive && navigationLayoutEnabled(app)
                if (wanted == layoutRequested) return@execute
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
        synchronized(lock) { pendingMode = mode }
        val ok = resolveMenuIfReadyAndInvoke(mode)
        if (ok) {
            synchronized(lock) {
                if (pendingMode == mode) pendingMode = null
            }
            return
        }
        // Single delayed fallback in case the OEM Binder finishes connecting without invoking
        // IConnectWatcher; never loops.
        val future = worker.schedule({
            val stillWanted = synchronized(lock) {
                pendingRetry = null
                pendingMode == mode && layoutRequested == (mode == MODE_FULL_NAVI)
            }
            if (!stillWanted) return@schedule
            val retryOk = resolveMenuIfReadyAndInvoke(mode)
            synchronized(lock) {
                if (retryOk && pendingMode == mode) {
                    pendingMode = null
                } else if (!retryOk && !connected) {
                    // Keep pendingMode armed for onConnected() callback if binder connects later.
                    Log.i(TAG, "Deferred switchNaviMode($mode) awaiting IConnectWatcher.onConnected")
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
                    MODE_FULL_NAVI -> if (layoutRequested) pending else null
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

    private fun invokeSwitch(mode: Int): Boolean {
        val (instance, method) = synchronized(lock) { menuInstance to switchNaviModeMethod }
        if (instance == null || method == null) return false
        return runCatching {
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
     * Plan 2 diagnostic probe: initializes AdaptAPI, waits briefly for `IConnectWatcher.onConnected()`,
     * enumerates all mode constants, and invokes `switchNaviMode(mode)` across discovered candidate
     * modes (falling back to 1, 2, 3), returning a full report that bypasses `persist.log.tag=ERROR`.
     */
    fun probeAllModes(context: Context, onReport: (String) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val report = StringBuilder()
            report.appendLine("[Plan 2] AdaptAPI DimMenuInteraction Full State Machine Probe")
            ensureInitialized(app)
            val deadline = System.currentTimeMillis() + 1_200L
            while (!synchronized(lock) { connected } && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(100L) }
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

            val candidateModes = linkedSetOf<Int>()
            constants.filterKeys { it.contains("NAVI", ignoreCase = true) || it.contains("MODE", ignoreCase = true) }
                .values.forEach { if (it in 0..10) candidateModes.add(it) }
            listOf(1, 2, 3).forEach { candidateModes.add(it) }

            if (menu != null && method != null) {
                for (mode in candidateModes) {
                    val outcome = runCatching {
                        val res = method.invoke(menu, mode)
                        "returned=$res"
                    }.getOrElse { err ->
                        val rootErr = err.cause ?: err
                        "ERR=${rootErr.javaClass.simpleName}:${rootErr.message}"
                    }
                    report.appendLine("  switchNaviMode($mode) -> $outcome")
                }
            } else {
                report.appendLine("SKIP switchNaviMode: menu handle unavailable")
            }

            val text = report.toString().trim()
            runCatching {
                java.io.File(app.filesDir, "kx11_cluster_probe.log").appendText("$text\n")
            }
            runCatching { onReport(text) }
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
            layoutRequested = false
            pendingMode = null
        }
    }
}
