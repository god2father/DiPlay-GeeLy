package com.shilapi.xcertplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.Kx11DimSettings
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.network.CarHotspotTethering
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure, permission-free detector that distinguishes genuine Suspend-to-RAM (STR) vehicle wakes
 * from normal in-drive screen-off / screensaver toggles.
 *
 * During kernel suspend (`mem` / STR), [SystemClock.elapsedRealtime] continues advancing while
 * [SystemClock.uptimeMillis] stays frozen. Therefore `(elapsedDelta - uptimeDelta)` measures the
 * exact deep-sleep duration since the last baseline without needing privileged `CAR_POWER` APIs.
 */
internal class Kx11StrWakeDetector(
    private val minDeepSleepMs: Long = DEFAULT_MIN_DEEP_SLEEP_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    enum class Decision {
        NO_BASELINE,
        SHALLOW_WAKE,
        COOLDOWN,
        STR_WAKE,
    }

    data class WakeEvaluation(val decision: Decision, val elapsedDeltaMs: Long, val deepSleepMs: Long)

    private var lastElapsedMs: Long? = null
    private var lastUptimeMs: Long? = null
    private var lastTriggerElapsedMs: Long? = null
    private var screenOff = false

    @Synchronized
    fun recordBaseline(elapsedMs: Long, uptimeMs: Long) {
        if (screenOff) return
        lastElapsedMs = elapsedMs
        lastUptimeMs = uptimeMs
    }

    @Synchronized
    fun onScreenOff(elapsedMs: Long, uptimeMs: Long) {
        if (screenOff) return
        recordBaseline(elapsedMs, uptimeMs)
        screenOff = true
    }

    fun onScreenWake(elapsedMs: Long, uptimeMs: Long): Decision = evaluateWake(elapsedMs, uptimeMs).decision

    @Synchronized
    fun evaluateWake(elapsedMs: Long, uptimeMs: Long): WakeEvaluation {
        val prevElapsed = lastElapsedMs
        val prevUptime = lastUptimeMs
        if (prevElapsed == null || prevUptime == null) {
            recordBaseline(elapsedMs, uptimeMs)
            return WakeEvaluation(Decision.NO_BASELINE, 0L, 0L)
        }
        if (!screenOff) return WakeEvaluation(Decision.SHALLOW_WAKE, 0L, 0L)

        screenOff = false
        recordBaseline(elapsedMs, uptimeMs)
        val elapsedDelta = (elapsedMs - prevElapsed).coerceAtLeast(0L)
        val uptimeDelta = (uptimeMs - prevUptime).coerceAtLeast(0L)
        val deepSleepMs = (elapsedDelta - uptimeDelta).coerceAtLeast(0L)
        if (deepSleepMs < minDeepSleepMs) return WakeEvaluation(Decision.SHALLOW_WAKE, elapsedDelta, deepSleepMs)

        val prevTrigger = lastTriggerElapsedMs
        if (prevTrigger != null && elapsedMs >= prevTrigger && elapsedMs - prevTrigger < cooldownMs) {
            return WakeEvaluation(Decision.COOLDOWN, elapsedDelta, deepSleepMs)
        }
        lastTriggerElapsedMs = elapsedMs
        return WakeEvaluation(Decision.STR_WAKE, elapsedDelta, deepSleepMs)
    }

    companion object {
        const val DEFAULT_MIN_DEEP_SLEEP_MS = 5_000L
        const val DEFAULT_COOLDOWN_MS = 30_000L
    }
}

/**
 * Lightweight foreground wake guard for KX11_A2.
 *
 * KX11_A2 resumes daily from STR sleep without broadcasting `ACTION_BOOT_COMPLETED`, while keeping
 * running processes alive across suspend. When "Open after the car starts" is enabled, this service
 * stays resident with a low-priority silent notification, detects real STR wake-ups via deep-sleep
 * clock drift, silently brings up the car hotspot (`uap0`), and launches [DiPlayActivity].
 */
class Kx11WakeGuardService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val detector = Kx11StrWakeDetector()
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "diplay-kx11-wake-guard").apply { isDaemon = true }
    }
    private var screenReceiverRegistered = false
    private var displayListenerRegistered = false
    private var lastDefaultDisplayState = Display.STATE_UNKNOWN
    @Volatile private var destroyed = false
    private var pendingBtWakes = 0

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (destroyed) return
            val state = defaultDisplayState()
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (state == Display.STATE_OFF || state == Display.STATE_UNKNOWN) {
                        lastDefaultDisplayState = Display.STATE_OFF
                        detector.onScreenOff(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (state != Display.STATE_OFF) handlePotentialWake("ACTION_SCREEN_ON")
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (destroyed || displayId != Display.DEFAULT_DISPLAY) return
            val state = defaultDisplayState()
            if (state == Display.STATE_UNKNOWN) return
            val prev = lastDefaultDisplayState
            if (state == Display.STATE_OFF) {
                lastDefaultDisplayState = state
                detector.onScreenOff(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
            } else if (state == Display.STATE_ON) {
                lastDefaultDisplayState = state
                if (prev == Display.STATE_OFF) handlePotentialWake("DisplayListener")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun defaultDisplayState(): Int =
        getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: Display.STATE_UNKNOWN

    override fun onCreate() {
        super.onCreate()
        lastDefaultDisplayState = defaultDisplayState()
        val elapsed = SystemClock.elapsedRealtime()
        val uptime = SystemClock.uptimeMillis()
        if (lastDefaultDisplayState == Display.STATE_OFF) detector.onScreenOff(elapsed, uptime)
        else detector.recordBaseline(elapsed, uptime)
        val displayManager = getSystemService(DisplayManager::class.java)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }.onFailure {
            Log.w(TAG, "registerReceiver failed: ${it.javaClass.simpleName}")
        }
        if (displayManager != null) {
            runCatching {
                displayManager.registerDisplayListener(displayListener, mainHandler)
                displayListenerRegistered = true
            }.onFailure {
                Log.w(TAG, "registerDisplayListener failed: ${it.javaClass.simpleName}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 8+ requires startForeground() after startForegroundService() even if stopping right away.
        startForegroundNotification()
        if (intent?.action == ACTION_BT_WAKE) {
            handleBtWake(intent.getStringExtra(EXTRA_WAKE_SOURCE) ?: "bluetooth")
            return if (shouldRun(this)) START_STICKY else START_NOT_STICKY
        }
        if (!shouldRun(this)) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_BOOT_WAKE) {
            handleBootWake(intent.getStringExtra(EXTRA_WAKE_SOURCE) ?: "boot")
        }
        return START_STICKY
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        if (displayListenerRegistered) {
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.kx11_wake_guard_channel),
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    setShowBadge(false)
                },
            )
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            buildLaunchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = builder
            .setSmallIcon(R.drawable.ic_diplay_notification)
            .setContentTitle("DiPlay")
            .setContentText(getString(R.string.kx11_wake_guard_running))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun handleBootWake(source: String) {
        if (!bootWakeHandled.compareAndSet(false, true)) {
            Log.d(TAG, "Boot wake already handled in this process (source=$source)")
            return
        }
        val app = applicationContext
        StartupDiagnosticSnapshot.received(app, true)
        if (CarPlayBackgroundSession.active) {
            bringCarPlayToFront(app, "boot-$source")
            return
        }
        val delayMs = bootLaunchDelayMs(SystemClock.uptimeMillis())
        Log.i(TAG, "Boot wake ($source): preparing hotspot and resuming CarPlay in ${delayMs}ms")
        scheduleHotspotEnable(app, "boot-$source", retryOnFailure = true)
        mainHandler.postDelayed({
            resumeOrLaunchAfterWake(app, "boot-$source", "KX11 boot wake", canContinue = { shouldRun(app) })
        }, delayMs)
    }

    private fun handleBtWake(source: String) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastBtWakeElapsedMs.get()
        if (prev != NO_BT_WAKE && now >= prev && now - prev < BT_WAKE_COOLDOWN_MS) {
            Log.d(TAG, "BT wake ($source) suppressed by cooldown")
            stopIfTransient()
            return
        }
        lastBtWakeElapsedMs.set(now)
        pendingBtWakes++
        // A transient service must stay alive through both hotspot preparation and async session teardown.
        var remaining = 2
        val complete = {
            if (--remaining == 0) {
                pendingBtWakes--
                stopIfTransient()
            }
        }
        val app = applicationContext
        Log.i(TAG, "BT wake ($source): ensuring hotspot and reconnecting CarPlay")
        scheduleHotspotEnable(app, "bt-$source", retryOnFailure = true, onComplete = {
            if (!destroyed) mainHandler.post { if (!destroyed) complete() }
        })
        mainHandler.post {
            resumeOrLaunchAfterWake(app, "bt-$source", "KX11 Bluetooth wake") { submitted ->
                if (!submitted) lastBtWakeElapsedMs.compareAndSet(now, NO_BT_WAKE)
                complete()
            }
        }
    }

    private fun stopIfTransient() {
        if (pendingBtWakes == 0 && !shouldRun(this)) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun scheduleHotspotEnable(
        app: Context,
        label: String,
        retryOnFailure: Boolean,
        onComplete: () -> Unit = {},
    ) {
        if (!CarHotspotSettings.shouldEnable(
                app,
                true,
                AirPlayPersistence.loadWirelessHotspotMode(app),
            )
        ) {
            onComplete()
            return
        }
        worker.execute {
            try {
                val first = runHotspotEnable(app, label)
                if (retryOnFailure && first != CarHotspotTethering.Result.READY && !worker.isShutdown) {
                    try {
                        Thread.sleep(BOOT_HOTSPOT_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                    runHotspotEnable(app, "$label-retry")
                }
            } finally {
                onComplete()
            }
        }
    }

    private fun runHotspotEnable(app: Context, label: String): CarHotspotTethering.Result? {
        val result = runCatching {
            CarHotspotTethering.enable(
                context = app,
                isCancelled = { destroyed },
                log = { msg -> Log.i(TAG, msg) },
            )
        }.onFailure {
            Log.w(TAG, "$label hotspot start threw: ${it.javaClass.simpleName}")
        }.getOrNull()
        Log.i(TAG, "$label hotspot result=$result")
        return result
    }

    private fun handlePotentialWake(source: String) {
        val wake = detector.evaluateWake(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
        Log.i(TAG, "Screen wake source=$source decision=${wake.decision} elapsedDeltaMs=${wake.elapsedDeltaMs} " +
            "deepSleepMs=${wake.deepSleepMs} active=${CarPlayBackgroundSession.active} canDrawOverlays=${Settings.canDrawOverlays(this)}")
        if (wake.decision != Kx11StrWakeDetector.Decision.STR_WAKE) return
        if (!shouldRun(this)) {
            stopForegroundCompat()
            stopSelf()
            return
        }
        // Genuine STR wake: uap0 is typically torn down across deep sleep and any previous
        // CarPlayBackgroundSession may still be stale (`hasSession() == true, active == false`).
        // Always bring up uap0 first, then reconnect or launch without being blocked by stale sessions.
        Log.i(TAG, "STR wake detected ($source); bringing up hotspot and resuming CarPlay")
        val app = applicationContext
        scheduleHotspotEnable(app, "str-$source", retryOnFailure = true)
        mainHandler.post {
            resumeOrLaunchAfterWake(app, "str-$source", "KX11 STR wake", canContinue = { shouldRun(app) })
        }
    }

    private fun resumeOrLaunchAfterWake(
        app: Context,
        label: String,
        reason: String,
        canContinue: () -> Boolean = { true },
        onComplete: (Boolean) -> Unit = {},
    ) {
        if (destroyed || !canContinue()) return
        if (CarPlayBackgroundSession.active) {
            onComplete(bringCarPlayToFront(app, "$label-active"))
            return
        }
        val openScreen = CarPlayScreen.current()
        if (openScreen != null) {
            openScreen.onVehicleStrWake(reason)
            onComplete(bringCarPlayToFront(app, "$label-reconnect"))
            return
        }
        if (CarPlayBackgroundSession.hasSession()) {
            // Stale background session whose Host Activity was already destroyed: tear it down
            // cleanly so DiPlay starts a fresh connection instead of adopting a dead controller.
            Log.i(TAG, "$label clearing stale background session without host activity")
            CarPlayBackgroundSession.stop {
                if (destroyed) return@stop
                mainHandler.post {
                    if (!destroyed && canContinue()) onComplete(launchDiPlayForAutoConnect(app, "$label-recreate"))
                }
            }
            return
        }
        onComplete(launchDiPlayForAutoConnect(app, label))
    }

    private fun bringCarPlayToFront(app: Context, label: String): Boolean {
        val intent = CarPlayScreen.intent(app).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
        )
        return requestActivity(app, label, intent)
    }

    private fun launchDiPlayForAutoConnect(app: Context, label: String): Boolean =
        requestActivity(app, label, buildLaunchIntent(app, autoLaunch = true))

    private fun requestActivity(app: Context, source: String, intent: Intent): Boolean {
        val target = requireNotNull(intent.component).shortClassName.substringAfterLast('.')
        val observation = WakeLaunch(source, target, SystemClock.elapsedRealtime())
        pendingWakeLaunch = observation
        val autoLaunch = intent.hasExtra(EXTRA_BOOT_AUTO_LAUNCH)
        try {
            app.startActivity(intent)
        } catch (error: RuntimeException) {
            if (pendingWakeLaunch === observation) pendingWakeLaunch = null
            StartupDiagnosticSnapshot.launchResult(app, error)
            Log.w(TAG, "$source could not request $target launch: ${error.javaClass.simpleName}")
            return false
        }
        StartupDiagnosticSnapshot.launchResult(app)
        Log.i(TAG, "$source requested $target launch (autoLaunch=$autoLaunch, canDrawOverlays=${Settings.canDrawOverlays(app)})")
        return true
    }

    private data class WakeLaunch(val source: String, val target: String, val requestedAtMs: Long)

    companion object {
        private const val TAG = "DiPlay-KX11Wake"
        private const val CHANNEL_ID = "diplay_kx11_wake_guard"
        private const val NOTIFICATION_ID = 2
        const val ACTION_BOOT_WAKE = "com.shihab.diplay.ACTION_KX11_BOOT_WAKE"
        const val ACTION_BT_WAKE = "com.shihab.diplay.ACTION_KX11_BT_WAKE"
        const val EXTRA_WAKE_SOURCE = "wake_source"
        const val EXTRA_BOOT_AUTO_LAUNCH = "com.shihab.diplay.EXTRA_KX11_BOOT_AUTO_LAUNCH"
        private const val EARLY_BOOT_UPTIME_MS = 45_000L
        private const val EARLY_BOOT_LAUNCH_DELAY_MS = 6_000L
        private const val WARM_BOOT_LAUNCH_DELAY_MS = 1_500L
        private const val BOOT_HOTSPOT_RETRY_DELAY_MS = 5_000L
        private const val BT_WAKE_COOLDOWN_MS = 15_000L
        private const val NO_BT_WAKE = Long.MIN_VALUE
        private const val FOCUS_OBSERVATION_WINDOW_MS = 30_000L
        private var pendingWakeLaunch: WakeLaunch? = null

        internal val bootWakeHandled = AtomicBoolean(false)
        internal val lastBtWakeElapsedMs = AtomicLong(NO_BT_WAKE)
        internal val autoLaunchToken: String = java.util.UUID.randomUUID().toString()

        internal fun bootLaunchDelayMs(uptimeMs: Long): Long =
            if (uptimeMs < EARLY_BOOT_UPTIME_MS) EARLY_BOOT_LAUNCH_DELAY_MS else WARM_BOOT_LAUNCH_DELAY_MS

        internal fun shouldRun(context: Context, model: String = Build.MODEL ?: ""): Boolean =
            Kx11DimSettings.isSupported(model) && AirPlayPersistence.loadAutoStartOnBoot(context)

        fun triggerBootWake(context: Context, source: String = "BootReceiver") {
            val app = context.applicationContext
            if (!shouldRun(app)) return
            val intent = Intent(app, Kx11WakeGuardService::class.java).apply {
                action = ACTION_BOOT_WAKE
                putExtra(EXTRA_WAKE_SOURCE, source)
            }
            startWakeIntent(app, intent, "boot wake ($source)")
        }

        fun triggerBtWake(context: Context, source: String = "PhoneBluetoothReceiver"): Boolean {
            val app = context.applicationContext
            if (!Kx11DimSettings.isSupported()) return false
            val intent = Intent(app, Kx11WakeGuardService::class.java).apply {
                action = ACTION_BT_WAKE
                putExtra(EXTRA_WAKE_SOURCE, source)
            }
            return startWakeIntent(app, intent, "BT wake ($source)")
        }

        private fun startWakeIntent(app: Context, intent: Intent, label: String): Boolean {
            val started = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "Could not trigger $label: ${error.javaClass.simpleName}")
                return false
            }
            if (started == null) Log.w(TAG, "Could not trigger $label: service start returned null")
            return started != null
        }

        internal fun onActivityWindowFocused(activityName: String) {
            val wake = pendingWakeLaunch ?: return
            val elapsed = SystemClock.elapsedRealtime() - wake.requestedAtMs
            if (elapsed !in 0L..FOCUS_OBSERVATION_WINDOW_MS) {
                pendingWakeLaunch = null
            } else if (activityName == wake.target) {
                pendingWakeLaunch = null
                Log.i(TAG, "Wake activity focused source=${wake.source} elapsedMs=$elapsed target=$activityName")
            }
        }

        internal fun buildLaunchIntent(context: Context, autoLaunch: Boolean = false): Intent =
            Intent(context, DiPlayActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                if (autoLaunch) {
                    putExtra(EXTRA_BOOT_AUTO_LAUNCH, autoLaunchToken)
                }
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }

        fun sync(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, Kx11WakeGuardService::class.java)
            if (shouldRun(app)) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        app.startForegroundService(intent)
                    } else {
                        app.startService(intent)
                    }
                }.onFailure {
                    Log.w(TAG, "Could not start Kx11WakeGuardService: ${it.javaClass.simpleName}: ${it.message}")
                }
            } else {
                runCatching { app.stopService(intent) }
            }
        }
    }
}
