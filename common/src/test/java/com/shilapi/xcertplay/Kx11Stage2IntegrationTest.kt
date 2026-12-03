package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.cluster.Kx11ClusterFocusController
import com.shilapi.xcertplay.cluster.runOfficialClusterSwitch
import com.shilapi.xcertplay.hud.Kx11DimSettings
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class Kx11Stage2IntegrationTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        app.getSharedPreferences("diplay_kx11_dim", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_kx11_migrations", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun dimNaviAndClusterMediaDefaultEnabledOnKx11A2AndDisabledElsewhere() {
        assertTrue(Kx11DimSettings.isSupported("KX11_A2"))
        assertTrue(Kx11DimSettings.naviHudEnabled(app, model = "KX11_A2"))
        assertTrue(Kx11DimSettings.clusterMediaEnabled(app, model = "KX11_A2"))
        assertTrue(Kx11DimSettings.noDuckMusicEnabled(app, model = "KX11_A2"))
        assertFalse(Kx11DimSettings.clusterFullNaviLayoutEnabled(app, model = "KX11_A2"))

        assertFalse(Kx11DimSettings.isSupported("CS11_A4"))
        assertFalse(Kx11DimSettings.naviHudEnabled(app, model = "CS11_A4"))
        assertFalse(Kx11DimSettings.clusterMediaEnabled(app, model = "CS11_A4"))
        assertFalse(Kx11DimSettings.noDuckMusicEnabled(app, model = "CS11_A4"))
        assertFalse(Kx11DimSettings.clusterFullNaviLayoutEnabled(app, model = "CS11_A4"))

        // User opt-out is persisted and respected
        Kx11DimSettings.setNaviHudEnabled(app, false)
        Kx11DimSettings.setClusterMediaEnabled(app, false)
        assertFalse(Kx11DimSettings.naviHudEnabled(app, model = "KX11_A2"))
        assertFalse(Kx11DimSettings.clusterMediaEnabled(app, model = "KX11_A2"))
    }

    @Test
    fun strWakeDetectorDistinguishesGenuineSuspendFromInDriveScreenToggleAndEnforcesCooldown() {
        val detector = Kx11StrWakeDetector(minDeepSleepMs = 5_000L, cooldownMs = 30_000L)

        // First wake without baseline records baseline and does not trigger
        assertEquals(Kx11StrWakeDetector.Decision.NO_BASELINE, detector.onScreenWake(10_000L, 10_000L))

        // Driver turns off screen for 2 minutes while driving (no kernel suspend -> elapsed == uptime)
        detector.onScreenOff(20_000L, 20_000L)
        assertEquals(
            Kx11StrWakeDetector.Decision.SHALLOW_WAKE,
            detector.onScreenWake(140_000L, 140_000L),
        )

        // Overnight STR suspend: elapsed advances by 8 hours, uptime only advances by 300ms
        detector.onScreenOff(200_000L, 200_000L)
        val afterOvernightElapsed = 200_000L + 8 * 3_600_000L
        val afterOvernightUptime = 200_000L + 300L
        assertEquals(
            Kx11StrWakeDetector.Decision.STR_WAKE,
            detector.onScreenWake(afterOvernightElapsed, afterOvernightUptime),
        )

        // Duplicate wake signal (e.g., ACTION_SCREEN_ON + DisplayListener) within 30s is suppressed
        detector.onScreenOff(afterOvernightElapsed + 1_000L, afterOvernightUptime + 1_000L)
        assertEquals(
            Kx11StrWakeDetector.Decision.COOLDOWN,
            detector.onScreenWake(afterOvernightElapsed + 12_000L, afterOvernightUptime + 2_000L),
        )

        // Next STR sleep after cooldown triggers cleanly again
        detector.onScreenOff(afterOvernightElapsed + 40_000L, afterOvernightUptime + 30_000L)
        assertEquals(
            Kx11StrWakeDetector.Decision.STR_WAKE,
            detector.onScreenWake(afterOvernightElapsed + 100_000L, afterOvernightUptime + 30_500L),
        )
    }

    @Test
    fun wakeGuardRunsOnlyWhenKx11AndAutoStartOnBootEnabled() {
        assertFalse(Kx11WakeGuardService.shouldRun(app, model = "KX11_A2"))
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        assertTrue(Kx11WakeGuardService.shouldRun(app, model = "KX11_A2"))
        assertFalse(Kx11WakeGuardService.shouldRun(app, model = "CS11_A4"))
    }

    @Test
    fun duplicateOffKeepsTheEarliestBaselineAndDuplicateOnDoesNotReopenTheCycle() {
        val detector = Kx11StrWakeDetector()
        detector.onScreenOff(1_000, 1_000)
        detector.onScreenOff(15_000, 1_100)
        val wake = detector.evaluateWake(16_000, 1_200)
        assertEquals(Kx11StrWakeDetector.Decision.STR_WAKE, wake.decision)
        assertEquals(15_000L, wake.elapsedDeltaMs)
        assertEquals(14_800L, wake.deepSleepMs)
        assertEquals(Kx11StrWakeDetector.Decision.SHALLOW_WAKE, detector.onScreenWake(90_000, 1_300))
    }

    @Test
    fun litStartupAndLateOffBroadcastCannotCreateAnOffCycle() {
        ShadowBuild.setModel("KX11_A2")
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(display).setState(Display.STATE_ON)
        val service = Robolectric.buildService(Kx11WakeGuardService::class.java).create()
        try {
            val receiver = ReflectionHelpers.getField<BroadcastReceiver>(service.get(), "screenReceiver")
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
            receiver.onReceive(app, Intent(Intent.ACTION_SCREEN_ON))
            receiver.onReceive(app, Intent(Intent.ACTION_SCREEN_OFF))
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
            receiver.onReceive(app, Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(app).nextStartedActivity)
            val logs = ShadowLog.getLogsForTag("DiPlay-KX11Wake").filter { it.msg.startsWith("Screen wake") }
            assertEquals(2, logs.size)
            assertTrue(logs.all { it.msg.contains("source=ACTION_SCREEN_ON decision=SHALLOW_WAKE") })
        } finally {
            service.destroy()
        }
    }

    @Test
    fun offStartupUsesTheCurrentScreenOffBaselineForStrWake() {
        ShadowBuild.setModel("KX11_A2")
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(display).setState(Display.STATE_OFF)
        val service = Robolectric.buildService(Kx11WakeGuardService::class.java).create()
        try {
            val receiver = ReflectionHelpers.getField<BroadcastReceiver>(service.get(), "screenReceiver")
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
            shadowOf(display).setState(Display.STATE_ON)
            receiver.onReceive(app, Intent(Intent.ACTION_SCREEN_ON))
            assertTrue(ShadowLog.getLogsForTag("DiPlay-KX11Wake").any {
                it.msg.contains("decision=STR_WAKE elapsedDeltaMs=10000 deepSleepMs=10000")
            })
        } finally {
            service.destroy()
        }
    }

    @Test
    fun destroyRemovesQueuedWakeTasks() {
        ShadowBuild.setModel("KX11_A2")
        AirPlayPersistence.saveAutoStartOnBoot(app, true)
        Kx11WakeGuardService.bootWakeHandled.set(false)
        CarPlayBackgroundSession.clear()
        val service = Robolectric.buildService(Kx11WakeGuardService::class.java).create()
        service.get().onStartCommand(Intent(Kx11WakeGuardService.ACTION_BOOT_WAKE), 0, 1)
        val handler = ReflectionHelpers.getField<Handler>(service.get(), "mainHandler")
        val queued = Runnable { error("Wake handler ran after service destruction") }
        val delay = Kx11WakeGuardService.bootLaunchDelayMs(SystemClock.uptimeMillis())
        handler.postDelayed(queued, delay)
        assertTrue(handler.hasCallbacks(queued))
        service.destroy()
        assertFalse(handler.hasCallbacks(queued))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(delay))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun manifestsDeclareRequiredDimQueriesArtworkProviderAndWakeGuard() {
        val repoRoot = locateRepoRoot()
        val sharedManifest = File(repoRoot, "shared/src/main/AndroidManifest.xml").readText()
        val queries = sharedManifest.substringAfter("<queries>").substringBefore("</queries>")
        val commonManifest = File(repoRoot, "common/src/main/AndroidManifest.xml").readText()

        assertTrue(
            "shared manifest must query com.autolink.diminteraction for Android 11+ visibility",
            sharedManifest.contains("com.autolink.diminteraction"),
        )
        assertTrue(
            "shared manifest must query com.geely.dimservice for DimMenuInteraction visibility",
            sharedManifest.contains("com.geely.dimservice"),
        )
        assertTrue(
            "shared manifest must query com.ecarx.car for AdaptAPI visibility",
            sharedManifest.contains("com.ecarx.car"),
        )
        assertTrue(
            "shared manifest must query GEELY_DIM_MENU_SERVICE action",
            sharedManifest.contains("android.intent.action.GEELY_DIM_MENU_SERVICE"),
        )
        assertTrue(queries.contains("<package android:name=\"com.autolink.multiwindow.service\" />"))
        assertTrue(queries.contains("<package android:name=\"com.geely.naviService\" />"))
        assertTrue(
            "common manifest must declare Kx11ArtworkProvider",
            commonManifest.contains("com.shilapi.xcertplay.Kx11ArtworkProvider"),
        )
        assertTrue(
            "common manifest must declare Kx11WakeGuardService",
            commonManifest.contains("com.shilapi.xcertplay.Kx11WakeGuardService"),
        )
        assertTrue(
            "BootReceiver must handle MY_PACKAGE_REPLACED for wake guard resurrection after update",
            commonManifest.contains("android.intent.action.MY_PACKAGE_REPLACED"),
        )
        assertTrue(
            "Kx11WakeGuardService must be protected by signature VEHICLE_BRIDGE permission when exported",
            commonManifest.contains("android:permission=\"com.geely.desktop.permission.VEHICLE_BRIDGE\""),
        )
    }

    @Test
    fun switchServiceProbeReportsMissingTargetsAlongsideDisplays() {
        val targets = listOf(
            "com.autolink.multiwindow.service/.MultiWindowService",
            "com.geely.dimservice/.service.DimService",
            "com.geely.naviService/.NaviService",
            "com.autolink.diminteraction/.DIMNaviInteractioncService",
        )
        targets.forEach { target ->
            shadowOf(app).declareComponentUnbindable(requireNotNull(ComponentName.unflattenFromString(target)))
        }
        val report = Kx11ClusterFocusController.probeAllDisplays(app)
        assertTrue(report.startsWith("[Displays]"))
        assertTrue(report.contains("[Cluster switch services] bindService flags=0"))
        for (target in targets) {
            assertTrue(
                report,
                report.contains("$target packageVisible=false resolved=false exported=unknown permission=unknown bind=false"),
            )
        }
        assertTrue(report.contains("action=android.intent.action.GEELY_DIM_MENU_SERVICE actionResolved=none"))
        assertTrue(report.substringAfter("[Cluster switch services]").contains("\n\n[AdaptAPI DIM interfaces]"))
    }

    @Test
    fun adaptApiProbeReportsAbsentSdkClassesOnRobolectric() {
        val report = Kx11ClusterFocusController.probeAdaptApiDimInterfaces(app)

        assertTrue(report.startsWith("[AdaptAPI DIM interfaces]"))
        assertTrue(report.contains("com.ecarx.xui.adaptapi.diminteraction.DimInteraction: absent"))
    }

    @Test
    fun adaptApiProbeDescribesPublicMethodsAndFiltersConstants() {
        val stub = DimSdkStub::class.java
        val report = Kx11ClusterFocusController.describeSdkClass(
            stub.name,
            requireNotNull(stub.classLoader),
            includeAllMethods = true,
            filterConstants = true,
        )

        assertEquals(
            listOf(
                stub.name,
                "getMode(): int",
                "supportsMode(int, String): boolean",
                "constants: 7 total, 7 shown",
                "DIM_STATE=0x1a",
                "MAP_STYLE=0x3c",
                "MODE_LABEL=cluster",
                "NAVI_STATE=0x2b",
                "PROJ_STATE=0x5e",
                "SCREEN_ID=0x4d",
                "SWITCH_STATE=0x6f",
            ),
            report.lineSequence().map(String::trim).toList(),
        )
    }

    @Test
    fun officialSwitchProbeAndResetUseOnlyTheDocumentedCallsInOrder() {
        ShadowBuild.setModel("KX11_A2")
        val dim = OfficialDimStub()
        val token = Kx11ClusterFocusController.beginLabSession()
        val restored = CountDownLatch(1)
        var probeReport = ""
        var restoreReport = ""
        try {
            Kx11ClusterFocusController.probeOfficialClusterSwitchApis(app, token, { dim }) { probeReport = it }
            Kx11ClusterFocusController.restoreClusterDefaults(app, token, onComplete = {
                restoreReport = it
                restored.countDown()
            })
            assertTrue(restored.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("getShowPresentationOption", "updateExtensionInfo(35)", "requestDimSwitchTabWindow(2)",
                "updateExtensionInfo(33)", "requestDimSwitchTabWindow(5)"), dim.calls)
            assertFalse(dim.forbiddenCall)
            assertTrue(probeReport.contains("getShowPresentationOption() -> 7"))
            assertTrue(probeReport.contains("updateExtensionInfo(EXT_KEY_DIM_DISPLAY_MODE=0x23) -> OK"))
            assertTrue(probeReport.contains("requestDimSwitchTabWindow(2) -> OK"))
            assertTrue(restoreReport.contains("updateExtensionInfo(EXT_KEY_DIM_DISPLAY_MODE=0x21) -> OK"))
            assertTrue(restoreReport.contains("requestDimSwitchTabWindow(5) -> OK"))
        } finally {
            Kx11ClusterFocusController.endLabSession(app, token)
            ShadowBuild.reset()
        }
    }

    @Test
    fun officialSwitchReportsFailuresAndAttemptsTheOtherKnownCall() {
        val dim = OfficialDimStub(failExtension = true)
        val report = runOfficialClusterSwitch(dim, restore = false)
        assertTrue(report.contains("updateExtensionInfo(EXT_KEY_DIM_DISPLAY_MODE=0x23) -> ERROR: IllegalStateException"))
        assertTrue(report.contains("requestDimSwitchTabWindow(2) -> OK"))
        assertFalse(dim.forbiddenCall)
        dim.calls.clear()
        val cancelled = runOfficialClusterSwitch(dim, restore = false) { false }
        assertTrue(cancelled.contains("SKIP: lab session inactive"))
        assertEquals(listOf("getShowPresentationOption"), dim.calls)
    }

    class OfficialDimStub(private val failExtension: Boolean = false) {
        val calls = mutableListOf<String>()
        var forbiddenCall = false

        fun getShowPresentationOption(): Int {
            calls += "getShowPresentationOption"
            return 7
        }

        fun getNaviInteraction() = this
        fun getDimMenuInteraction() = this

        fun updateExtensionInfo(info: Bundle) {
            assertEquals(setOf("EXT_KEY_DIM_DISPLAY_MODE"), info.keySet())
            calls += "updateExtensionInfo(${info.getInt("EXT_KEY_DIM_DISPLAY_MODE")})"
            check(!failExtension)
        }

        fun requestDimSwitchTabWindow(tab: Int) {
            calls += "requestDimSwitchTabWindow($tab)"
        }

        @Suppress("UNUSED_PARAMETER")
        fun setPresentationToDimSwitch(id: Int, pkg: String, action: String, enabled: Boolean) {
            forbiddenCall = true
        }
    }

    class DimSdkStub {
        fun supportsMode(mode: Int, display: String): Boolean = mode == DIM_STATE && display.isNotEmpty()

        fun getMode(): Int = DIM_STATE

        companion object {
            const val DIM_STATE = 0x1a
            const val NAVI_STATE = 0x2b
            const val MAP_STYLE = 0x3c
            const val MODE_LABEL = "cluster"
            const val SCREEN_ID = 0x4dL
            const val PROJ_STATE = 0x5e
            const val SWITCH_STATE = 0x6f
            const val SDK_VERSION = 1

            @JvmField var DIM_MUTABLE = 0
        }

        @JvmField val dimInstance = 0
    }

    @Test
    fun switchServiceProbeReportsBindingResultsAndUnbindsOnCallbackOrTimeout() {
        val menu = requireNotNull(ComponentName.unflattenFromString("com.geely.dimservice/.service.DimService"))
        val navi = requireNotNull(ComponentName.unflattenFromString("com.geely.naviService/.NaviService"))
        val menuAction = Intent("android.intent.action.GEELY_DIM_MENU_SERVICE").setPackage(menu.packageName)
        val service = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = menu.packageName
                name = menu.className
                exported = true
                permission = "test.permission.SWITCH_CLUSTER"
            }
        }
        val pm = shadowOf(app.packageManager)
        pm.addResolveInfoForIntent(Intent().setComponent(menu), service)
        pm.addResolveInfoForIntent(menuAction, service)

        val attempts = mutableMapOf<ComponentName, ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                assertEquals(0, flags)
                val component = requireNotNull(intent.component)
                assertNull(attempts.put(component, connection))
                return when (component) {
                    menu, navi -> true
                    else -> if (component.packageName == "com.autolink.multiwindow.service") {
                        throw SecurityException()
                    } else {
                        false
                    }
                }
            }

            override fun unbindService(connection: ServiceConnection) {
                unbound += connection
            }
        }

        val report = Kx11ClusterFocusController.probeClusterSwitchServices(context)
        assertEquals(4, attempts.size)
        assertTrue(report, report.contains("resolved=true exported=true permission=test.permission.SWITCH_CLUSTER bind=true"))
        assertTrue(report, report.contains("actionResolved=${menu.flattenToShortString()}"))
        assertTrue(report, report.contains("bind=SecurityException"))
        assertEquals(2, unbound.size)

        val menuConnection = attempts.getValue(menu)
        val naviConnection = attempts.getValue(navi)
        menuConnection.onServiceConnected(menu, Binder())
        assertTrue(menuConnection in unbound)
        assertFalse(naviConnection in unbound)
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(1, unbound.count { it === menuConnection })
        assertEquals(1, unbound.count { it === naviConnection })
    }

    @Test
    fun switchingHostsCancelsForegroundLossAndIgnoresTheOldHostPausing() {
        val a = Any()
        val b = Any()
        val looper = shadowOf(Looper.getMainLooper())
        fun hostResumed() = ReflectionHelpers.getField<Boolean>(CarPlayMediaKeys, "hostResumed")

        try {
            CarPlayMediaKeys.onHostResumedChanged(a, true)
            CarPlayMediaKeys.onHostResumedChanged(a, false)
            looper.idleFor(100, TimeUnit.MILLISECONDS)
            assertTrue(hostResumed())

            CarPlayMediaKeys.onHostResumedChanged(b, true)
            looper.idleFor(500, TimeUnit.MILLISECONDS)
            assertTrue(hostResumed())

            CarPlayMediaKeys.onHostResumedChanged(a, false)
            looper.idleFor(500, TimeUnit.MILLISECONDS)
            assertTrue(hostResumed())

            CarPlayMediaKeys.onHostResumedChanged(b, false)
            looper.idleFor(100, TimeUnit.MILLISECONDS)
            CarPlayMediaKeys.onHostResumedChanged(b, true)
            looper.idleFor(500, TimeUnit.MILLISECONDS)
            assertTrue(hostResumed())

            CarPlayMediaKeys.onHostResumedChanged(b, false)
            looper.idleFor(249, TimeUnit.MILLISECONDS)
            assertTrue(hostResumed())
            looper.idleFor(1, TimeUnit.MILLISECONDS)
            assertFalse(hostResumed())
        } finally {
            CarPlayMediaKeys.onHostResumedChanged(a, false)
            CarPlayMediaKeys.onHostResumedChanged(b, false)
            looper.idleFor(250, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun geelyMediaKeyInterceptionRespectsForegroundLockAndBackgroundPlayback() {
        // CarPlay foreground always owns wheel media keys, even after interruption or permanent focus loss.
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = false, ownsAudioFocus = true, hostResumed = true, carPlayPlaying = true))
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = false, ownsAudioFocus = false, hostResumed = true, carPlayPlaying = false))
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = true, ownsAudioFocus = false, hostResumed = true, carPlayPlaying = false))
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = true, ownsAudioFocus = false, hostResumed = true, carPlayPlaying = true))

        // Background playback and a paused session that still owns focus keep the wheel media keys.
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = false, ownsAudioFocus = true, hostResumed = false, carPlayPlaying = true))
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = false, ownsAudioFocus = false, hostResumed = false, carPlayPlaying = true))
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = true, ownsAudioFocus = true, hostResumed = false, carPlayPlaying = true))
        assertTrue(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = false, ownsAudioFocus = true, hostResumed = false, carPlayPlaying = false))

        // Without focus, background idle playback or permanent loss returns the wheel keys to the OEM.
        assertFalse(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = false, ownsAudioFocus = false, hostResumed = false, carPlayPlaying = false))
        assertFalse(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = true, ownsAudioFocus = false, hostResumed = false, carPlayPlaying = true))
        assertFalse(CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(permanentFocusLost = true, ownsAudioFocus = false, hostResumed = false, carPlayPlaying = false))
    }

    @Test
    fun oemMediaDetectionUsesExactPackageNames() {
        for (pkg in listOf(
            "com.netease.cloudmusic.iot", "com.netease.cloudmusic", "com.tencent.qqmusiccar",
            "com.tencent.qqmusic", "com.kugou.android.auto", "com.kugou.android",
            "cn.kuwo.kwmusiccar", "com.ximalaya.ting.android.car", "com.geely.multimedia",
            "com.ecarx.multimedia", "com.ecarx.mediacenter", "com.autolink.music",
            "com.autolink.radio", "com.geely.radio", "com.geely.btmusic", "com.ecarx.btmusic",
        )) {
            assertTrue(pkg, CarPlayMediaKeys.isOemMediaAppPackage(pkg))
        }
        for (pkg in listOf(
            null, "", "com.geely.desktop", "com.android.systemui", "com.android.settings",
            "com.autonavi.amapauto", "com.android.inputmethod.latin", "com.shihab.diplay",
            "com.shihab.diplay.hudtest", "com.netease.cloudmusic.iot.other",
        )) {
            assertFalse(pkg, CarPlayMediaKeys.isOemMediaAppPackage(pkg))
        }
    }

    @Test
    fun pausedCarPlayYieldsKeysOnlyToForegroundOemMediaAndTakesThemBackOnResume() {
        fun intercept(pkg: String, hostResumed: Boolean, playing: Boolean = false) =
            CarPlayMediaKeys.shouldInterceptGeelyMediaKeys(
                permanentFocusLost = false,
                ownsAudioFocus = true,
                hostResumed = hostResumed,
                carPlayPlaying = playing,
                oemMediaAppForeground = CarPlayMediaKeys.isOemMediaAppPackage(pkg),
            )

        assertTrue(intercept("com.geely.desktop", hostResumed = false))
        assertTrue(intercept("com.shihab.diplay", hostResumed = false))
        assertFalse(intercept("com.netease.cloudmusic.iot", hostResumed = false))
        assertFalse(intercept("com.netease.cloudmusic.iot", hostResumed = false, playing = true))
        assertTrue(intercept("com.autonavi.amapauto", hostResumed = false))
        assertTrue(intercept("com.netease.cloudmusic.iot", hostResumed = true))
    }

    @Test
    fun foregroundMediaResumeIntentDistinguishesPlayPauseAndTrackChanges() {
        val toggleAndTrackButtons = listOf(
            CarPlayMediaButton.PLAY_PAUSE,
            CarPlayMediaButton.NEXT,
            CarPlayMediaButton.PREVIOUS,
        )
        for (button in toggleAndTrackButtons) {
            assertTrue(CarPlayMediaKeys.shouldTriggerForegroundMediaResumeIntent(
                button, hostResumed = true, permanentFocusLost = false, carPlayPlaying = false,
            ))
            assertFalse(CarPlayMediaKeys.shouldTriggerForegroundMediaResumeIntent(
                button, hostResumed = true, permanentFocusLost = false, carPlayPlaying = true,
            ))
            for (playing in listOf(false, true)) {
                assertTrue(CarPlayMediaKeys.shouldTriggerForegroundMediaResumeIntent(
                    button, hostResumed = true, permanentFocusLost = true, carPlayPlaying = playing,
                ))
            }
        }

        assertTrue(CarPlayMediaKeys.shouldTriggerForegroundMediaResumeIntent(
            CarPlayMediaButton.PLAY, hostResumed = true, permanentFocusLost = false, carPlayPlaying = true,
        ))
        assertFalse(CarPlayMediaKeys.shouldTriggerForegroundMediaResumeIntent(
            CarPlayMediaButton.PAUSE, hostResumed = true, permanentFocusLost = true, carPlayPlaying = false,
        ))
    }

    @Test
    fun backgroundMediaButtonsNeverTriggerForegroundResumeIntent() {
        val buttons = listOf(
            CarPlayMediaButton.PLAY,
            CarPlayMediaButton.PAUSE,
            CarPlayMediaButton.PLAY_PAUSE,
            CarPlayMediaButton.NEXT,
            CarPlayMediaButton.PREVIOUS,
        )
        for (button in buttons) {
            for (lost in listOf(false, true)) {
                for (playing in listOf(false, true)) {
                    assertFalse(CarPlayMediaKeys.shouldTriggerForegroundMediaResumeIntent(
                        button, hostResumed = false, permanentFocusLost = lost, carPlayPlaying = playing,
                    ))
                }
            }
        }
    }

    @Test
    fun filterGeelyBridgeKeysStripsMediaKeysWhileKeepingVoiceKey() {
        val defaultKeys = intArrayOf(200085, 200087, 200088, 200231, 210005, 210006)
        assertEquals(defaultKeys.toList(), CarPlayMediaKeys.filterGeelyBridgeKeys(defaultKeys, true).toList())
        assertEquals(listOf(200231), CarPlayMediaKeys.filterGeelyBridgeKeys(defaultKeys, false).toList())
        // Media-only custom profile drops to empty so updateBridgeKeys closes the bridge lease cleanly.
        val mediaOnly = intArrayOf(200085, 200087, 200088)
        assertTrue(CarPlayMediaKeys.filterGeelyBridgeKeys(mediaOnly, false).isEmpty())
    }

    @Test
    fun bootWakeDelayWaitsLongerDuringEarlyBoot() {
        assertEquals(6_000L, Kx11WakeGuardService.bootLaunchDelayMs(15_000L))
        assertEquals(1_500L, Kx11WakeGuardService.bootLaunchDelayMs(60_000L))
    }

    @Test
    fun kx11FindDisplaySelectsDisplay4AcrossAllDisplaysAndRejectsPassengerAndHudDisplays() {
        val dm = app.getSystemService(DisplayManager::class.java)
        val addedIds = mutableListOf<Int>()
        try {
            // Simulate KX11_A2's real 5-display topology:
            // id1=TYPE_INTERNAL(1) 800x480 local:132, id2=TYPE_EXTERNAL(2) 1920x720 160dpi local:5,
            // id3=TYPE_INTERNAL(1) 1920x720 320dpi local:130 (HUD), id4=TYPE_INTERNAL(1) 1920x720 320dpi local:131 (cluster).
            val id1 = ShadowDisplayManager.addDisplay("w400dp-h240dp-xhdpi", 1).also { addedIds += it }
            val id2 = ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi", 2).also { addedIds += it }
            val id3 = ShadowDisplayManager.addDisplay("w960dp-h360dp-xhdpi", 1).also { addedIds += it }
            val id4 = ShadowDisplayManager.addDisplay("w960dp-h360dp-xhdpi", 1).also { addedIds += it }
            listOf(id1, id2, id3, id4).forEach { id ->
                shadowOf(dm.getDisplay(id)).setFlags(0x8b)
            }

            // Confirm AOSP DISPLAY_CATEGORY_PRESENTATION omits internal Display 4 just like KX11_A2 firmware.
            val presentationIds = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).map { it.displayId }
            assertFalse("Presentation category should omit internal Display 4", id4 in presentationIds)

            // 1) Primary uniqueId path: matches local:131 and rejects local:5 (passenger) and local:130 (HUD).
            setDisplayUniqueId(id1, "local:132")
            setDisplayUniqueId(id2, "local:5")
            setDisplayUniqueId(id3, "local:130")
            setDisplayUniqueId(id4, "local:131")

            ShadowBuild.setModel("KX11_A2")
            assertEquals(id4, ClusterMapPresentation.findDisplay(app)?.displayId)

            // Non-KX11 model must not select KX11's Display 4 via KX11 path.
            ShadowBuild.setModel("GENERIC_CAR")
            assertNull(ClusterMapPresentation.findDisplay(app))

            // 2) Fallback path when uniqueId is null: requires displayId == 4 && densityDpi == 320.
            listOf(id1, id2, id3, id4).forEach { setDisplayUniqueId(it, null) }
            assertEquals(4, id4)
            ShadowBuild.setModel("KX11_A2")
            assertEquals(4, ClusterMapPresentation.findDisplay(app)?.displayId)
        } finally {
            ShadowBuild.reset()
            addedIds.forEach { ShadowDisplayManager.removeDisplay(it) }
        }
    }

    private fun setDisplayUniqueId(displayId: Int, uniqueId: String?) {
        val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val dmg = dmgClass.getMethod("getInstance").invoke(null)
        val info = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dmg, displayId)!!
        info.javaClass.getField("uniqueId").set(info, uniqueId)
        val shadowDmg = org.robolectric.shadow.api.Shadow.extract<Any>(dmg)
        shadowDmg.javaClass.getDeclaredMethod("changeDisplay", Int::class.javaPrimitiveType, info.javaClass)
            .apply { isAccessible = true }
            .invoke(shadowDmg, displayId, info)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }

    @Test
    fun kx11SyncFullNaviAlignsLegacyClusterMapFlagOnceWithoutFightingOptOut() {
        // Legacy Stage 2.2 state: full-navi layout enabled while cluster_map_enabled stayed false -> aligned once
        Kx11DimSettings.setClusterFullNaviLayoutEnabled(app, true)
        assertTrue(Kx11ClusterDisplay.syncFullNaviClusterMapEnabled(app, model = "KX11_A2"))
        assertTrue(AirPlayPersistence.loadClusterMapEnabled(app))
        // Second call is idempotent no-op and never fights a later opt-out
        AirPlayPersistence.saveClusterMapEnabled(app, false)
        assertFalse(Kx11ClusterDisplay.syncFullNaviClusterMapEnabled(app, model = "KX11_A2"))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(app))

        // Fresh install on non-KX11 device is never touched
        resetPrefs()
        Kx11DimSettings.setClusterFullNaviLayoutEnabled(app, true)
        assertFalse(Kx11ClusterDisplay.syncFullNaviClusterMapEnabled(app, model = "CS11_A4"))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(app))
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "shared/src/main/AndroidManifest.xml").isFile &&
                File(dir, "common/src/main/AndroidManifest.xml").isFile
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate DiPlay repository root from ${System.getProperty("user.dir")}")
    }
}
