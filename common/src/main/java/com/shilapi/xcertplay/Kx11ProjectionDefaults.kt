package com.shilapi.xcertplay

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.network.CarHotspotSettings

/**
 * One-time safe default migration for KX11_A2: disables all HUD, three-finger fly-to-HUD,
 * ADB cluster activity, and secondary-display projection toggles on install/upgrade so the
 * vehicle's stock AR-HUD is never obscured unless the driver explicitly enables them.
 */
internal object Kx11ProjectionDefaults {
    private const val PREFS_NAME = "diplay_kx11_migrations"
    private const val KEY_HUD_RESET_V2 = "kx11_hud_reset_v2"
    private const val KEY_CLUSTER_BANDWIDTH_V1 = "kx11_cluster_bandwidth_v1"

    @Synchronized
    fun applyOnceIfNeeded(
        context: Context,
        model: String = Build.MODEL ?: "",
    ): Boolean {
        if (!CarHotspotSettings.isKx11A2(model)) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val resetHud = !prefs.getBoolean(KEY_HUD_RESET_V2, false)
        val reclaimBandwidth = !prefs.getBoolean(KEY_CLUSTER_BANDWIDTH_V1, false)
        if (!resetHud && !reclaimBandwidth) return false
        val migrations = prefs.edit()
        if (resetHud) {
            AirPlayPersistence.saveGeelyHudEnabled(context, false)
            VehicleMapSettings.setEnabled(context, false)
            AirPlayPersistence.saveClusterMapEnabled(context, false)
            GeelyHudProjection.setThreeFingerEnabled(context, false)
            AirPlayPersistence.saveAdbClusterEnabled(context, false)
            migrations.putBoolean(KEY_HUD_RESET_V2, true)
        }
        if (reclaimBandwidth) {
            // Finish the older full-navigation migration first so it cannot restore the hidden stream.
            Kx11ClusterDisplay.syncFullNaviClusterMapEnabled(context, model)
            if (!Kx11ClusterThemeSettings.isEnabled(context, model) && AirPlayPersistence.loadClusterMapEnabled(context)) {
                AirPlayPersistence.saveClusterMapEnabled(context, false)
            }
            migrations.putBoolean(KEY_CLUSTER_BANDWIDTH_V1, true)
        }
        migrations.apply()
        return true
    }
}
