package com.shilapi.xcertplay

import android.content.Context
import android.media.AudioDeviceInfo
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.hud.Kx11DimSettings
import com.shilapi.xcertplay.hud.Kx11HudMode
import com.shilapi.xcertplay.media.AudioOutputDevice
import com.shilapi.xcertplay.network.CarHotspotSettings
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class Kx11ProjectionDefaultsTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("vehicle_map_projection", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("geely_projection_layout", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_kx11_migrations", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_kx11_dim", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("diplay_car_hotspot", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun resetsAllFiveHudAndProjectionTogglesOnceOnKx11A2() {
        AirPlayPersistence.saveGeelyHudEnabled(app, true)
        VehicleMapSettings.setEnabled(app, true)
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        GeelyHudProjection.setThreeFingerEnabled(app, true)
        AirPlayPersistence.saveAdbClusterEnabled(app, true)

        // Simulate an older v1 migration marker to verify v2 still clears newly added toggles.
        app.getSharedPreferences("diplay_kx11_migrations", Context.MODE_PRIVATE)
            .edit().putBoolean("kx11_hud_reset_v1", true).commit()

        assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
        assertFalse(AirPlayPersistence.loadGeelyHudEnabled(app))
        assertFalse(VehicleMapSettings.enabled(app))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(app))
        assertFalse(GeelyHudProjection.threeFingerEnabled(app))
        assertFalse(AirPlayPersistence.loadAdbClusterEnabled(app))

        // Manual re-enabling by the driver must be preserved on subsequent launches.
        AirPlayPersistence.saveGeelyHudEnabled(app, true)
        VehicleMapSettings.setEnabled(app, true)
        GeelyHudProjection.setThreeFingerEnabled(app, true)
        assertFalse(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
        assertTrue(AirPlayPersistence.loadGeelyHudEnabled(app))
        assertTrue(VehicleMapSettings.enabled(app))
        assertTrue(GeelyHudProjection.threeFingerEnabled(app))
    }

    @Test
    fun doesNotModifyNonKx11Models() {
        AirPlayPersistence.saveGeelyHudEnabled(app, true)
        VehicleMapSettings.setEnabled(app, true)
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        GeelyHudProjection.setThreeFingerEnabled(app, true)
        AirPlayPersistence.saveAdbClusterEnabled(app, true)

        assertFalse(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "CS11_A4"))
        assertTrue(AirPlayPersistence.loadGeelyHudEnabled(app))
        assertTrue(VehicleMapSettings.enabled(app))
        assertTrue(AirPlayPersistence.loadClusterMapEnabled(app))
        assertTrue(GeelyHudProjection.threeFingerEnabled(app))
        assertTrue(AirPlayPersistence.loadAdbClusterEnabled(app))
        assertFalse(migrations().getBoolean("kx11_cluster_bandwidth_v1", false))
        assertFalse(migrations().getBoolean("kx11_minimal_stable_v1", false))
    }

    @Test
    fun upgradesLegacyWirelessBuffersOnceAndPreservesTheInheritedWiredDelay() {
        val airplay = app.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        migrations().edit().putBoolean("kx11_hud_reset_v2", true)
            .putBoolean("kx11_cluster_bandwidth_v1", true)
            .putBoolean("kx11_minimal_stable_v1", true).commit()

        for (legacyMillis in listOf(300, 500)) {
            airplay.edit().clear().putInt("media_buffer_ms", legacyMillis).commit()
            migrations().edit().remove("kx11_audio_buffer_1000_v1").commit()

            assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
            assertTrue(migrations().getBoolean("kx11_audio_buffer_1000_v1", false))
            assertEquals(1000, AirPlayPersistence.loadMediaBufferMillis(app, wireless = true))
            assertEquals(legacyMillis, AirPlayPersistence.loadMediaBufferMillis(app, wireless = false))

            for (chosenMillis in listOf(500, 300)) {
                AirPlayPersistence.saveMediaBufferMillis(app, wireless = true, millis = chosenMillis)
                assertFalse(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
                assertEquals(chosenMillis, AirPlayPersistence.loadMediaBufferMillis(app, wireless = true))
                assertEquals(legacyMillis, AirPlayPersistence.loadMediaBufferMillis(app, wireless = false))
            }
        }
    }

    @Test
    fun audioBufferUpgradeOnlyRunsOnKx11AndPreservesExplicitWiredDelay() {
        AirPlayPersistence.saveMediaBufferMillis(app, wireless = false, millis = 50)
        AirPlayPersistence.saveMediaBufferMillis(app, wireless = true, millis = 500)

        assertFalse(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "CS11_A4"))
        assertFalse(migrations().getBoolean("kx11_audio_buffer_1000_v1", false))
        assertEquals(500, AirPlayPersistence.loadMediaBufferMillis(app, wireless = true))
        assertEquals(50, AirPlayPersistence.loadMediaBufferMillis(app, wireless = false))

        assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
        assertEquals(1000, AirPlayPersistence.loadMediaBufferMillis(app, wireless = true))
        assertEquals(50, AirPlayPersistence.loadMediaBufferMillis(app, wireless = false))
    }

    @Test
    fun clearsResidualClusterStreamAfterHudMigrationAndPreservesLaterOptIn() {
        migrations().edit().putBoolean("kx11_hud_reset_v2", true).commit()
        AirPlayPersistence.saveGeelyHudEnabled(app, true)
        AirPlayPersistence.saveClusterMapEnabled(app, true)

        assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
        assertTrue(migrations().getBoolean("kx11_cluster_bandwidth_v1", false))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(app))
        assertTrue(AirPlayPersistence.loadGeelyHudEnabled(app))

        AirPlayPersistence.saveClusterMapEnabled(app, true)
        assertFalse(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
        assertTrue(AirPlayPersistence.loadClusterMapEnabled(app))
    }

    @Test
    fun olderFullNavigationSyncCannotRestoreTheHiddenStream() {
        migrations().edit().putBoolean("kx11_hud_reset_v2", true).commit()
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        Kx11DimSettings.setClusterFullNaviLayoutEnabled(app, true)

        assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
        assertFalse(Kx11ClusterDisplay.syncFullNaviClusterMapEnabled(app, model = "KX11_A2"))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(app))
    }

    @Test
    fun minimalUpgradeClearsExperimentalProjectionOnceAndPreservesCoreSettings() {
        val model = "KX11_A2"
        migrations().edit().putBoolean("kx11_hud_reset_v2", true)
            .putBoolean("kx11_cluster_bandwidth_v1", true).commit()
        Kx11DimSettings.setHudMode(app, Kx11HudMode.MAP_OVERLAY)
        Kx11DimSettings.setHudMapDisplayId(app, 1)
        Kx11DimSettings.setClusterFullNaviLayoutEnabled(app, true)
        Kx11ClusterThemeSettings.setEnabled(app, true)
        Kx11ClusterThemeSettings.setCalibrationGridEnabled(app, true)
        VehicleMapSettings.setEnabled(app, true)
        AirPlayPersistence.saveClusterMapEnabled(app, true)
        Kx11DimSettings.setClusterMediaEnabled(app, false)
        Kx11DimSettings.setNoDuckMusicEnabled(app, false)
        VehicleAudioRoutes.set(app, VehicleAudioRole.NAVIGATION,
            AudioOutputDevice(1, AudioDeviceInfo.TYPE_BUS, Kx11HeadrestAudioRoute.NAVIGATION_BUS_ADDRESS, "Headrest"))
        AirPlayPersistence.saveCarBluetoothAudio(app, true)
        CarHotspotSettings.setEnabled(app, true)

        assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model))
        assertTrue(migrations().getBoolean("kx11_minimal_stable_v1", false))
        assertEquals(Kx11HudMode.OEM_DIM, Kx11DimSettings.hudMode(app, model))
        assertFalse(VehicleMapSettings.enabled(app))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(app))
        assertFalse(Kx11DimSettings.clusterFullNaviLayoutEnabled(app, model))
        assertFalse(Kx11ClusterThemeSettings.isEnabled(app, model))
        assertFalse(Kx11ClusterThemeSettings.calibrationGridEnabled(app, model))
        assertFalse(Kx11DimSettings.clusterMediaEnabled(app, model))
        assertFalse(Kx11DimSettings.noDuckMusicEnabled(app, model))
        assertTrue(Kx11HeadrestAudioRoute.isEnabled(app))
        assertTrue(AirPlayPersistence.loadCarBluetoothAudio(app))
        assertTrue(CarHotspotSettings.enabled(app))

        Kx11ClusterThemeSettings.setCalibrationGridEnabled(app, true)
        assertFalse(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model))
        assertTrue(Kx11ClusterThemeSettings.calibrationGridEnabled(app, model))
    }

    @Test
    fun minimalUpgradePreservesBothExplicitOemHudChoices() {
        for (mode in listOf(Kx11HudMode.OFF, Kx11HudMode.OEM_DIM)) {
            migrations().edit().remove("kx11_minimal_stable_v1").commit()
            Kx11DimSettings.setHudMode(app, mode)

            assertTrue(Kx11ProjectionDefaults.applyOnceIfNeeded(app, model = "KX11_A2"))
            assertEquals(mode, Kx11DimSettings.hudMode(app, model = "KX11_A2"))
        }
    }

    @Test
    fun enablesAdbHotspotSettingsEligibilityOnKx11A2Android11() {
        assertTrue(CarHotspotSetup.supportsAdbHotspot(app, model = "KX11_A2"))
        assertFalse(CarHotspotSetup.supportsAdbHotspot(app, model = "CS11_A4"))

        val kx11Supported = CarHotspotSetup.supportsAdbHotspot(app, model = "KX11_A2")
        assertTrue(CarHotspotSettings.visible(kx11Supported, LocalAdb.Access.READY))
        assertTrue(CarHotspotSettings.visible(kx11Supported, LocalAdb.Access.NOT_APPROVED))
        assertFalse(CarHotspotSettings.visible(kx11Supported, LocalAdb.Access.UNREACHABLE))
    }

    private fun migrations() = app.getSharedPreferences("diplay_kx11_migrations", Context.MODE_PRIVATE)
}
