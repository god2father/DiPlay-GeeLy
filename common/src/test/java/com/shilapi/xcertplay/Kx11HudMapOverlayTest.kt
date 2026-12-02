package com.shilapi.xcertplay

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import com.shilapi.xcertplay.hud.Kx11DimSettings
import com.shilapi.xcertplay.hud.Kx11HudMapGravity
import com.shilapi.xcertplay.hud.Kx11HudMode
import java.io.File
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Kx11HudMapOverlayTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun reset() {
        ShadowBuild.setModel("KX11_A2")
        for (name in listOf("diplay_kx11_dim", "vehicle_map_projection")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun mapsLegacyOptInAndOptOut() {
        val prefs = app.getSharedPreferences("diplay_kx11_dim", Context.MODE_PRIVATE)
        assertEquals(Kx11HudMode.OEM_DIM, Kx11DimSettings.hudMode(app))
        prefs.edit().putBoolean("kx11_dim_navi_hud_enabled", false).apply()
        assertEquals(Kx11HudMode.OFF, Kx11DimSettings.hudMode(app))
        prefs.edit().putBoolean("kx11_dim_navi_hud_enabled", true).apply()
        assertEquals(Kx11HudMode.OEM_DIM, Kx11DimSettings.hudMode(app))
    }

    @Test
    fun modesAreMutuallyExclusiveAndLeavingMapDisablesProjection() {
        for (next in listOf(Kx11HudMode.OFF, Kx11HudMode.OEM_DIM)) {
            Kx11HudMapOverlay.applyMode(app, Kx11HudMode.MAP_OVERLAY)
            assertEquals(Kx11HudMode.MAP_OVERLAY, Kx11DimSettings.hudMode(app))
            assertFalse(Kx11DimSettings.naviHudEnabled(app))
            assertTrue(VehicleMapSettings.enabled(app))
            Kx11HudMapOverlay.applyMode(app, next)
            assertEquals(next, Kx11DimSettings.hudMode(app))
            assertEquals(next == Kx11HudMode.OEM_DIM, Kx11DimSettings.naviHudEnabled(app))
            assertFalse(VehicleMapSettings.enabled(app))
            assertNull(VehicleMapSettings.plan(app))
        }
    }

    @Test
    fun nonKx11KeepsExistingVehicleMapSetting() {
        ShadowBuild.setModel("GENERIC_CAR")
        VehicleMapSettings.setEnabled(app, true)
        Kx11HudMapOverlay.applyMode(app, Kx11HudMode.MAP_OVERLAY)
        assertFalse(Kx11HudMapOverlay.active(app))
        assertTrue(VehicleMapSettings.enabled(app))
    }

    @Test
    fun routeTwoUsesOnlyTheChosenDisplayAndPersistsOptions() {
        val screens = listOf(
            ShadowDisplayManager.addDisplay("w800dp-h480dp-mdpi", 1),
            ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi", 2),
            ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi", 1),
        )
        try {
            assertEquals(listOf(1, 2, 3), screens)
            assertEquals(3, Kx11DimSettings.hudMapDisplayId(app))
            assertEquals(75, Kx11DimSettings.hudMapScalePercent(app))
            assertEquals(Kx11HudMapGravity.CENTER, Kx11DimSettings.hudMapGravity(app))
            assertTrue(Kx11DimSettings.hudOverlayTelemetryEnabled(app))
            VehicleMapSettings.setVehicleMode(app, true)
            Kx11HudMapOverlay.applyMode(app, Kx11HudMode.MAP_OVERLAY)
            assertEquals(3, VehicleMapSettings.plan(app)?.screen?.id)
            assertTrue(VehicleMapSettings.plan(app)?.kx11Hud == true)
            assertFalse(VehicleMapSettings.plan(app)?.vehicleMode == true)

            Kx11DimSettings.setHudMapDisplayId(app, 1)
            Kx11DimSettings.setHudMapScalePercent(app, 60)
            Kx11DimSettings.setHudMapGravity(app, Kx11HudMapGravity.BOTTOM)
            Kx11DimSettings.setHudOverlayTelemetryEnabled(app, false)
            Kx11HudMapOverlay.applyMode(app, Kx11HudMode.OFF)
            Kx11HudMapOverlay.applyMode(app, Kx11HudMode.MAP_OVERLAY)
            assertEquals(1, Kx11DimSettings.hudMapDisplayId(app))
            assertEquals(1, VehicleMapSettings.plan(app)?.screen?.id)
            assertEquals(1, VehicleMapSettings.screen(app)?.id)
            assertEquals(60, Kx11DimSettings.hudMapScalePercent(app))
            assertEquals(Kx11HudMapGravity.BOTTOM, Kx11DimSettings.hudMapGravity(app))
            assertFalse(Kx11DimSettings.hudOverlayTelemetryEnabled(app))
            ShadowDisplayManager.removeDisplay(1)
            assertNull(VehicleMapSettings.plan(app))
            Kx11DimSettings.setHudMapDisplayId(app, 3)
            Kx11HudMapOverlay.applyMode(app, Kx11HudMode.MAP_OVERLAY)
            assertEquals(3, VehicleMapSettings.plan(app)?.screen?.id)
            assertEquals(3, VehicleMapSettings.screen(app)?.id)
        } finally {
            screens.filter { app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(it) != null }
                .forEach(ShadowDisplayManager::removeDisplay)
        }
    }

    @Test
    fun layoutIsExactForEveryScaleAndPhysicalAlignment() {
        val alignments = mapOf(
            Kx11HudMapGravity.CENTER to Gravity.CENTER,
            Kx11HudMapGravity.LEFT to (Gravity.LEFT or Gravity.CENTER_VERTICAL),
            Kx11HudMapGravity.RIGHT to (Gravity.RIGHT or Gravity.CENTER_VERTICAL),
            Kx11HudMapGravity.BOTTOM to (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL),
        )
        val sizes = mapOf(60 to (1152 to 432), 75 to (1440 to 540), 90 to (1728 to 648), 100 to (1920 to 720))
        for ((percent, size) in sizes) {
            for ((preset, gravity) in alignments) {
                assertEquals(HudMapLayout(size.first, size.second, gravity),
                    computeHudMapLayout(1920, 720, percent, preset))
            }
        }
        assertEquals(HudMapLayout(600, 360, Gravity.CENTER), computeHudMapLayout(800, 480, 75, Kx11HudMapGravity.CENTER))
    }

    @Test
    @Config(sdk = [29])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hudSettingsAtLargeFontFitCompactFullAndRtlLayouts() {
        val directory = File("build/reports/kx11-hud-settings").apply { mkdirs() }
        for ((name, qualifiers, widthDp) in listOf(
            Triple("compact-zh", "zh-rCN-w320dp-h720dp-xhdpi", 320),
            Triple("full-en", "en-rUS-w960dp-h720dp-mdpi", 960),
            Triple("compact-ar-rtl", "ar-rSA-w320dp-h720dp-xhdpi", 320),
        )) {
            RuntimeEnvironment.setQualifiers(qualifiers)
            val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
            val appInfo = activity.applicationInfo
            val originalFlags = appInfo.flags
            try {
                activity.setTheme(android.R.style.Theme_Material_NoActionBar)
                // The mobile manifest enables RTL, but the common library test manifest does not.
                appInfo.flags = originalFlags or ApplicationInfo.FLAG_SUPPORTS_RTL
                val config = Configuration(activity.resources.configuration).apply {
                    fontScale = 1.5f
                    setLayoutDirection(locales[0])
                }
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
                assertEquals(1.5f, activity.resources.configuration.fontScale)
                val card = DiPlayActivity::class.java.getDeclaredMethod("card").apply { isAccessible = true }
                    .invoke(activity) as LinearLayout
                card.layoutDirection = config.layoutDirection
                DiPlayActivity::class.java.getDeclaredMethod(
                    "kx11HudControls", LinearLayout::class.java, Kx11HudMode::class.java,
                ).apply { isAccessible = true }.invoke(activity, card, Kx11HudMode.MAP_OVERLAY)
                val width = (widthDp * activity.resources.displayMetrics.density).toInt()
                card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                card.layout(0, 0, width, card.measuredHeight)
                val choices = (0 until card.childCount).map(card::getChildAt).filterIsInstance<Button>()
                assertEquals(4, choices.size)
                val direction = if (name.endsWith("-rtl")) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                for (choice in choices) {
                    assertEquals(direction, choice.layoutDirection)
                    assertTrue(choice.text.toString(),
                        choice.layout.height <= choice.height - choice.compoundPaddingTop - choice.compoundPaddingBottom)
                }
                val bitmap = Bitmap.createBitmap(width, card.measuredHeight, Bitmap.Config.ARGB_8888)
                try {
                    card.draw(Canvas(bitmap))
                    File(directory, "$name.png").outputStream().use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally {
                    bitmap.recycle()
                }
            } finally {
                appInfo.flags = originalFlags
                activity.finish()
            }
        }
    }
}
