package com.shilapi.xcertplay

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.network.CarHotspotStatus
import com.shilapi.xcertplay.network.CarHotspotTethering
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Kx11WakeReliabilityTest.WakeApplication::class,
    shadows = [Kx11WakeReliabilityTest.HotspotStart::class, Kx11WakeReliabilityTest.HotspotOff::class,
        CarHotspotAdbGrantTest.WritePermission::class])
class Kx11WakeReliabilityTest {
    private val app get() = RuntimeEnvironment.getApplication() as WakeApplication
    private val looper get() = shadowOf(Looper.getMainLooper())
    private var service: ServiceController<Kx11WakeGuardService>? = null

    @Before fun setUp() {
        ShadowBuild.setModel("KX11_A2")
        CarPlayBackgroundSession.clear()
        Kx11WakeGuardService.bootWakeHandled.set(false)
        Kx11WakeGuardService.lastBtWakeElapsedMs.set(Long.MIN_VALUE)
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        HotspotStart.started = CountDownLatch(1)
        CarHotspotAdbGrantTest.WritePermission.allowed = false
    }

    @After fun tearDown() {
        service?.destroy()
        CarPlayBackgroundSession.clear()
    }

    @Test fun onlyCurrentOwnersCurrentTransportErrorClearsActiveEvenWithMenuOpen() {
        val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        val current = transportListener(host, 1)
        val old = transportListener(host, 0)
        ReflectionHelpers.setField(host, "restartGeneration", 1)
        ReflectionHelpers.setField(host, "menuOpen", true)
        CarPlayBackgroundSession.active = true
        try {
            current.onTransportError("non-owner transport error")
            assertTrue(CarPlayBackgroundSession.active)
            ReflectionHelpers.setField(CarPlayBackgroundSession, "owner", host)
            old.onTransportError("old transport error")
            assertTrue(CarPlayBackgroundSession.active)
            ReflectionHelpers.setField(host, "startupRetryStopped", true)
            current.onTransportError("transport error after startup retry stopped")
            assertTrue(CarPlayBackgroundSession.active)
            ReflectionHelpers.setField(host, "startupRetryStopped", false)
            assertFalse(ReflectionHelpers.getField<Boolean>(host, "recoveryPendingAfterMenu"))

            current.onTransportError("current transport error with menu open")
            assertFalse(CarPlayBackgroundSession.active)
            assertTrue(ReflectionHelpers.getField<Boolean>(host, "recoveryPendingAfterMenu"))

            ReflectionHelpers.setField(host, "menuOpen", false)
            CarPlayBackgroundSession.active = true
            current.onTransportError("current transport error with menu closed")
            assertFalse(CarPlayBackgroundSession.active)
        } finally {
            ReflectionHelpers.getField<Handler>(host, "mainHandler").removeCallbacksAndMessages(null)
        }
    }

    @Test fun bootWakePreparesWirelessHotspotAndStopsInactiveBackgroundSessionBeforeRelaunch() {
        configureManualHotspot()
        AirPlayPersistence.saveWirelessEnabled(app, false)
        val finishStop = staleBackgroundSession()
        startBootWake()
        assertTrue(HotspotStart.started.await(3, TimeUnit.SECONDS))
        advanceBootDelay()
        assertNull(shadowOf(app).nextStartedActivity)
        finishStop()
        looper.idle()
        assertWakeLaunch()
    }

    @Test fun turningOffAutostartDuringAsyncTeardownPreventsBootLaunch() {
        val finishStop = staleBackgroundSession()
        startBootWake()
        advanceBootDelay()
        AirPlayPersistence.saveAutoStartOnBoot(app, false)
        finishStop()
        looper.idle()
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun turningOffAutostartBeforeBootDelayExpiresPreventsTeardown() {
        ReflectionHelpers.setField(CarPlayBackgroundSession, "stopAction",
            { _: () -> Unit -> error("Stale session was stopped after autostart was disabled") })
        startBootWake()
        AirPlayPersistence.saveAutoStartOnBoot(app, false)
        advanceBootDelay()
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun destroyingServiceDuringAsyncTeardownPreventsBootLaunch() {
        val finishStop = staleBackgroundSession()
        startBootWake()
        advanceBootDelay()
        service!!.destroy()
        service = null
        finishStop()
        looper.idle()
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun btActivityStartFailureReleasesServiceCooldown() {
        val guard = createWakeGuard()
        app.rejectNextActivity = true
        val wake = Intent(Kx11WakeGuardService.ACTION_BT_WAKE)
        guard.onStartCommand(wake, 0, 1)
        looper.idle()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(Long.MIN_VALUE, Kx11WakeGuardService.lastBtWakeElapsedMs.get())
        guard.onStartCommand(wake, 0, 2)
        looper.idle()
        assertWakeLaunch()
    }

    @Test fun transientBtWakeWaitsForStaleSessionTeardownEvenWhenHotspotPreparationIsSkipped() {
        AirPlayPersistence.saveAutoStartOnBoot(app, false)
        val finishStop = staleBackgroundSession()
        val guard = createWakeGuard()
        guard.onStartCommand(Intent(Kx11WakeGuardService.ACTION_BT_WAKE), 0, 1)
        looper.idle()
        assertFalse(shadowOf(guard).isStoppedBySelf)
        assertNull(shadowOf(app).nextStartedActivity)
        finishStop()
        looper.idle()
        assertWakeLaunch()
        assertTrue(shadowOf(guard).isStoppedBySelf)
    }

    @Test fun freshBootIntentTakesPriorityOverUsbAutoConnectAndAllowsAutomaticHotspot() {
        configureUsbAutoConnect()
        configureManualHotspot()
        CarHotspotAdbGrantTest.WritePermission.allowed = true
        val intent = Kx11WakeGuardService.buildLaunchIntent(app, autoLaunch = true)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, intent).create()
        try {
            val activity = controller.get()
            // The source-only build has no production authentication assets.
            ReflectionHelpers.setField(activity, "setupError", null)
            controller.start().resume()
            looper.idle()
            assertWirelessHandoff(activity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun reusedActivityLeavesSettingsAndConsumesBootIntentOnce() {
        configureUsbAutoConnect()
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent().putExtra("page", "settings")).create().start().resume()
        try {
            val activity = controller.get()
            ReflectionHelpers.setField(activity, "setupError", null)
            assertEquals("settings", ReflectionHelpers.getField<String>(activity, "page"))
            controller.pause().newIntent(Kx11WakeGuardService.buildLaunchIntent(app, autoLaunch = true)).resume()
            looper.idle()
            assertWirelessHandoff(activity)
            controller.pause().resume()
            looper.idle()
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun focusClosesOnlyTheMatchingWakeObservationAndLogsOnce() {
        startBootWake()
        advanceBootDelay()
        val wake = assertWakeLaunch()
        val logs = { ShadowLog.getLogsForTag("DiPlay-KX11Wake").map { it.msg } }
        assertTrue(logs().contains("boot-test requested DiPlayActivity launch (autoLaunch=true, canDrawOverlays=false)"))
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, wake).create()
        try {
            looper.idleFor(Duration.ofMillis(42))
            Kx11WakeGuardService.onActivityWindowFocused("CarPlayHostActivity")
            assertFalse(logs().any { it.startsWith("Wake activity focused") })
            controller.get().onWindowFocusChanged(true)
            controller.get().onWindowFocusChanged(true)
            assertEquals(listOf("Wake activity focused source=boot-test elapsedMs=42 target=DiPlayActivity"),
                logs().filter { it.startsWith("Wake activity focused") })
        } finally {
            controller.destroy()
        }
    }

    private fun createWakeGuard(): Kx11WakeGuardService =
        Robolectric.buildService(Kx11WakeGuardService::class.java).create().also { service = it }.get()

    private fun startBootWake() {
        val wake = Intent(Kx11WakeGuardService.ACTION_BOOT_WAKE).putExtra(Kx11WakeGuardService.EXTRA_WAKE_SOURCE, "test")
        createWakeGuard().onStartCommand(wake, 0, 1)
    }

    private fun advanceBootDelay() {
        looper.idleFor(Duration.ofMillis(Kx11WakeGuardService.bootLaunchDelayMs(SystemClock.uptimeMillis())))
    }

    private fun staleBackgroundSession(): () -> Unit {
        var finish: (() -> Unit)? = null
        val stop: (() -> Unit) -> Unit = { finish = it }
        ReflectionHelpers.setField(CarPlayBackgroundSession, "stopAction", stop)
        return {
            CarPlayBackgroundSession.clear()
            checkNotNull(finish) { "Wake never requested stale session teardown" }.invoke()
        }
    }

    private fun assertWakeLaunch(): Intent {
        val intent = requireNotNull(shadowOf(app).nextStartedActivity)
        assertTrue(DiPlayActivity.isLauncherIntent(intent))
        assertEquals(Kx11WakeGuardService.autoLaunchToken,
            intent.getStringExtra(Kx11WakeGuardService.EXTRA_BOOT_AUTO_LAUNCH))
        return intent
    }

    private fun configureUsbAutoConnect() {
        DiPlayPreferences.saveAutoConnect(app, true)
        DiPlayPreferences.saveDefaultConnectionMode(app, DefaultConnectionMode.USB)
        DiPlayPreferences.savePhone(app, "00:11:22:33:44:55", "Test iPhone")
        AirPlayPersistence.saveWirelessEnabled(app, false)
    }

    private fun configureManualHotspot() {
        CarHotspotSettings.setEnabled(app, true)
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveManualHotspotSsid(app, "Test hotspot")
        AirPlayPersistence.saveManualHotspotPassphrase(app, "test-wifi")
    }

    private fun assertWirelessHandoff(activity: DiPlayActivity) {
        assertEquals("home", ReflectionHelpers.getField<String>(activity, "page"))
        assertFalse(ReflectionHelpers.getField<Boolean>(activity, "initialLaunch"))
        assertFalse(activity.intent.hasExtra(Kx11WakeGuardService.EXTRA_BOOT_AUTO_LAUNCH))
        assertTrue(AirPlayPersistence.loadWirelessEnabled(app))
        assertEquals(DefaultConnectionMode.USB, DiPlayPreferences.defaultConnectionMode(app))
        assertEquals(CarPlayHostActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun transportListener(host: CarPlayHostActivity, generation: Int): AirPlaySessionListener =
        ReflectionHelpers.callInstanceMethod(host, "createSessionListener",
            ReflectionHelpers.ClassParameter(Int::class.javaPrimitiveType, generation))

    class WakeApplication : Application() {
        var rejectNextActivity = false

        override fun startActivity(intent: Intent) {
            if (rejectNextActivity) {
                rejectNextActivity = false
                throw SecurityException()
            }
            super.startActivity(intent)
        }
    }

    @Implements(CarHotspotTethering::class, isInAndroidSdk = false)
    class HotspotStart {
        @Implementation
        fun enable(context: Context, isCancelled: () -> Boolean, timeoutMillis: Long, log: (String) -> Unit):
            CarHotspotTethering.Result {
            started.countDown()
            return CarHotspotTethering.Result.READY
        }

        companion object {
            lateinit var started: CountDownLatch
        }
    }

    @Implements(CarHotspotStatus::class, isInAndroidSdk = false)
    class HotspotOff {
        @Implementation fun isEnabled(context: Context): Boolean? = false
    }
}
