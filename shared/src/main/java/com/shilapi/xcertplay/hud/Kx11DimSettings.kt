package com.shilapi.xcertplay.hud

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.network.CarHotspotSettings

enum class Kx11HudMode { OFF, OEM_DIM, MAP_OVERLAY }

enum class Kx11HudMapGravity { CENTER, LEFT, RIGHT, BOTTOM }

/**
 * Settings for KX11_A2 OEM DIM QNX integration (native AR-HUD/cluster navigation and cluster music).
 * Enabled by default on KX11_A2 because these use native QNX Binder APIs without drawing any
 * third-party overlay windows over the vehicle's stock HUD.
 */
object Kx11DimSettings {
    const val DIM_PACKAGE_NAME = "com.autolink.diminteraction"

    private const val PREFS_NAME = "diplay_kx11_dim"
    private const val KEY_NAVI_HUD_ENABLED = "kx11_dim_navi_hud_enabled"
    private const val KEY_HUD_MODE = "hud_mode"
    private const val KEY_HUD_MAP_DISPLAY_ID = "hud_map_display_id"
    private const val KEY_HUD_MAP_SCALE_PERCENT = "hud_map_scale_percent"
    private const val KEY_HUD_MAP_GRAVITY = "hud_map_gravity"
    private const val KEY_HUD_OVERLAY_TELEMETRY_ENABLED = "hud_overlay_telemetry_enabled"
    private const val KEY_CLUSTER_MEDIA_ENABLED = "kx11_dim_cluster_media_enabled"
    private const val KEY_NO_DUCK_MUSIC_ENABLED = "kx11_no_duck_music_enabled"
    private const val KEY_CLUSTER_FULL_NAVI_LAYOUT = "kx11_cluster_full_navi_layout"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isSupported(model: String = Build.MODEL ?: ""): Boolean =
        CarHotspotSettings.isKx11A2(model)

    val hudMapDisplayIds = listOf(3, 1)
    val hudMapScalePercents = listOf(60, 75, 90, 100)

    fun hudMode(context: Context, model: String = Build.MODEL ?: ""): Kx11HudMode {
        if (!isSupported(model)) return Kx11HudMode.OFF
        val stored = prefs(context)
        val mode = stored.getString(KEY_HUD_MODE, null)
        return Kx11HudMode.entries.firstOrNull { it.name == mode }
            ?: if (stored.getBoolean(KEY_NAVI_HUD_ENABLED, true)) Kx11HudMode.OEM_DIM else Kx11HudMode.OFF
    }

    fun naviHudEnabled(context: Context, model: String = Build.MODEL ?: ""): Boolean =
        hudMode(context, model) == Kx11HudMode.OEM_DIM

    fun setNaviHudEnabled(context: Context, enabled: Boolean) {
        setHudMode(context, if (enabled) Kx11HudMode.OEM_DIM else Kx11HudMode.OFF)
    }

    fun setHudMode(context: Context, mode: Kx11HudMode) {
        prefs(context).edit().putString(KEY_HUD_MODE, mode.name)
            .putBoolean(KEY_NAVI_HUD_ENABLED, mode == Kx11HudMode.OEM_DIM).apply()
    }

    fun hudMapDisplayId(context: Context): Int =
        prefs(context).getInt(KEY_HUD_MAP_DISPLAY_ID, 3).takeIf { it in hudMapDisplayIds } ?: 3

    fun setHudMapDisplayId(context: Context, displayId: Int) {
        require(displayId in hudMapDisplayIds)
        prefs(context).edit().putInt(KEY_HUD_MAP_DISPLAY_ID, displayId).apply()
    }

    fun hudMapScalePercent(context: Context): Int =
        prefs(context).getInt(KEY_HUD_MAP_SCALE_PERCENT, 75).takeIf { it in hudMapScalePercents } ?: 75

    fun setHudMapScalePercent(context: Context, percent: Int) {
        require(percent in hudMapScalePercents)
        prefs(context).edit().putInt(KEY_HUD_MAP_SCALE_PERCENT, percent).apply()
    }

    fun hudMapGravity(context: Context): Kx11HudMapGravity {
        val stored = prefs(context).getString(KEY_HUD_MAP_GRAVITY, null)
        return Kx11HudMapGravity.entries.firstOrNull { it.name == stored } ?: Kx11HudMapGravity.CENTER
    }

    fun setHudMapGravity(context: Context, gravity: Kx11HudMapGravity) {
        prefs(context).edit().putString(KEY_HUD_MAP_GRAVITY, gravity.name).apply()
    }

    fun hudOverlayTelemetryEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HUD_OVERLAY_TELEMETRY_ENABLED, true)

    fun setHudOverlayTelemetryEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HUD_OVERLAY_TELEMETRY_ENABLED, enabled).apply()
    }

    fun clusterMediaEnabled(context: Context, model: String = Build.MODEL ?: ""): Boolean {
        if (!isSupported(model)) return false
        return prefs(context).getBoolean(KEY_CLUSTER_MEDIA_ENABLED, true)
    }

    fun setClusterMediaEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLUSTER_MEDIA_ENABLED, enabled).apply()
    }

    fun noDuckMusicEnabled(context: Context, model: String = Build.MODEL ?: ""): Boolean {
        if (!isSupported(model)) return false
        return prefs(context).getBoolean(KEY_NO_DUCK_MUSIC_ENABLED, true)
    }

    fun setNoDuckMusicEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NO_DUCK_MUSIC_ENABLED, enabled).apply()
    }

    /** Experimental: edge-triggered switchNaviMode(3) when CarPlay guidance starts; off by default. */
    fun clusterFullNaviLayoutEnabled(context: Context, model: String = Build.MODEL ?: ""): Boolean {
        if (!isSupported(model)) return false
        return prefs(context).getBoolean(KEY_CLUSTER_FULL_NAVI_LAYOUT, false)
    }

    fun setClusterFullNaviLayoutEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLUSTER_FULL_NAVI_LAYOUT, enabled).apply()
    }
}
