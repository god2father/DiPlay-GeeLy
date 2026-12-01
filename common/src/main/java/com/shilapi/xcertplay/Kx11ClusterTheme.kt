package com.shilapi.xcertplay

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.Kx11DimSettings
import java.util.concurrent.CopyOnWriteArrayList

/** Rendered in the KX11 instrument display's app-owned Presentation. */
internal enum class Kx11ClusterTheme(
    val id: String,
    val titleRes: Int,
) {
    DUAL_WING_FUSION("dual_wing_fusion", R.string.kx11_theme_dual_wing_fusion),
    SINGER_HERITAGE("singer_heritage", R.string.kx11_theme_singer_heritage),
    PORSCHE_911("porsche_911", R.string.kx11_theme_porsche_911),
    ROLLS_ROYCE("rolls_royce", R.string.kx11_theme_rolls_royce),
    SAAB_NIGHT_PANEL("saab_night_panel", R.string.kx11_theme_saab_night_panel);

    val isDualWing: Boolean get() = this == DUAL_WING_FUSION

    companion object {
        fun fromId(raw: String?): Kx11ClusterTheme =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: DUAL_WING_FUSION
    }
}

internal object Kx11ClusterThemeSettings {
    private const val PREFS_NAME = "diplay_kx11_dim"
    private const val KEY_THEME_CLUSTER_ENABLED = "kx11_themed_cluster_enabled"
    private const val KEY_THEME_ID = "kx11_themed_cluster_id"
    private const val KEY_CALIBRATION_GRID_ENABLED = "kx11_cluster_calibration_grid"

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isSupported(model: String = Build.MODEL ?: ""): Boolean =
        Kx11DimSettings.isSupported(model)

    /** Off by default so the factory 3-zone cluster stays untouched unless opted in. */
    fun isEnabled(context: Context, model: String = Build.MODEL ?: ""): Boolean {
        if (!isSupported(model)) return false
        return prefs(context).getBoolean(KEY_THEME_CLUSTER_ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_THEME_CLUSTER_ENABLED, enabled).apply()
        notifyListeners()
    }

    fun selectedTheme(context: Context): Kx11ClusterTheme =
        Kx11ClusterTheme.fromId(prefs(context).getString(KEY_THEME_ID, Kx11ClusterTheme.DUAL_WING_FUSION.id))

    fun setSelectedTheme(context: Context, theme: Kx11ClusterTheme) {
        prefs(context).edit().putString(KEY_THEME_ID, theme.id).apply()
        notifyListeners()
    }

    /** Temporary debug toggle: 1920x720 pixel calibration grid overlay on Display 4 (off by default). */
    fun calibrationGridEnabled(context: Context, model: String = Build.MODEL ?: ""): Boolean {
        if (!isSupported(model)) return false
        return prefs(context).getBoolean(KEY_CALIBRATION_GRID_ENABLED, false)
    }

    fun setCalibrationGridEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CALIBRATION_GRID_ENABLED, enabled).apply()
        notifyListeners()
    }

    fun observe(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }
}
