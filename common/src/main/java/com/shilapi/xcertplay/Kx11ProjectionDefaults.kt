package com.shilapi.xcertplay

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.hud.Kx11DimSettings
import com.shilapi.xcertplay.hud.Kx11HudMode
import com.shilapi.xcertplay.network.CarHotspotSettings

/**
 * One-time KX11_A2 migrations that protect the stock HUD and cluster from experimental projection.
 */
internal object Kx11ProjectionDefaults {
    private const val PREFS_NAME = "diplay_kx11_migrations"
    private const val KEY_HUD_RESET_V2 = "kx11_hud_reset_v2"
    private const val KEY_CLUSTER_BANDWIDTH_V1 = "kx11_cluster_bandwidth_v1"
    private const val KEY_MINIMAL_STABLE_V1 = "kx11_minimal_stable_v1"

    @Synchronized
    fun applyOnceIfNeeded(
        context: Context,
        model: String = Build.MODEL ?: "",
    ): Boolean {
        if (!CarHotspotSettings.isKx11A2(model)) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val resetHud = !prefs.getBoolean(KEY_HUD_RESET_V2, false)
        val reclaimBandwidth = !prefs.getBoolean(KEY_CLUSTER_BANDWIDTH_V1, false)
        val cleanMinimal = !prefs.getBoolean(KEY_MINIMAL_STABLE_V1, false)
        if (!resetHud && !reclaimBandwidth && !cleanMinimal) return false
        val migrations = prefs.edit()
        if (resetHud) {
            AirPlayPersistence.saveGeelyHudEnabled(context, false)
            VehicleMapSettings.setEnabled(context, false)
            AirPlayPersistence.saveClusterMapEnabled(context, false)
            GeelyHudProjection.setThreeFingerEnabled(context, false)
            AirPlayPersistence.saveAdbClusterEnabled(context, false)
            migrations.putBoolean(KEY_HUD_RESET_V2, true)
        }
        if (cleanMinimal) {
            if (Kx11DimSettings.hudMode(context, model) == Kx11HudMode.MAP_OVERLAY) {
                Kx11DimSettings.setHudMode(context, Kx11HudMode.OEM_DIM)
            }
            VehicleMapSettings.setEnabled(context, false)
            VehicleMapProjection.close(null)
            AirPlayPersistence.saveClusterMapEnabled(context, false)
            Kx11DimSettings.setClusterFullNaviLayoutEnabled(context, false)
            Kx11ClusterThemeSettings.setEnabled(context, false)
            Kx11ClusterThemeSettings.setCalibrationGridEnabled(context, false)
            migrations.putBoolean(KEY_MINIMAL_STABLE_V1, true)
        }
        if (reclaimBandwidth || cleanMinimal) {
            Kx11ClusterDisplay.syncFullNaviClusterMapEnabled(context, model)
        }
        if (reclaimBandwidth) {
            if (!Kx11ClusterThemeSettings.isEnabled(context, model) && AirPlayPersistence.loadClusterMapEnabled(context)) {
                AirPlayPersistence.saveClusterMapEnabled(context, false)
            }
            migrations.putBoolean(KEY_CLUSTER_BANDWIDTH_V1, true)
        }
        migrations.apply()
        return true
    }
}
