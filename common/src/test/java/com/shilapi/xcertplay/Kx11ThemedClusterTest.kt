package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.TextureView
import android.widget.FrameLayout
import android.graphics.Color
import android.graphics.Canvas
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class Kx11ThemedClusterTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        app.getSharedPreferences("diplay_kx11_dim", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun telemetryParsersDecodeRealKx11CarServiceOutputAndFallbackGracefully() {
        val sample = """
            Property:0x11600207,status: 0,timestamp:101223569,zone:0x0,floatValues: [22.2222],int32Values: []
            Property:0x11600305,status: 0,timestamp:101223602,zone:0x0,floatValues: [2450.0],int32Values: []
            Property:0x11400400,status: 0,timestamp:101223633,zone:0x0,floatValues: [],int32Values: [8]
            Property:0x11600307,status: 0,timestamp:101223697,zone:0x0,floatValues: [27500.0],int32Values: []
            Property:0x11200407,status: 0,timestamp:101223811,zone:0x0,floatValues: [],int32Values: [1]
        """.trimIndent()

        val parsed = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(sample, 1000L))
        assertEquals(80.0f, parsed.speedKmh, 0.2f)
        assertEquals(2450.0f, parsed.rpm, 0.1f)
        assertTrue(parsed.rpmFromLiveSensor)
        assertEquals("D", parsed.gearLabel)
        assertEquals(0.5f, parsed.fuelPct, 0.01f)
        assertTrue(parsed.nightMode)
        assertTrue(parsed.powerReservePct in 40f..90f)

        // When car is moving (>3 km/h) but live RPM reports 0, estimateRpm kicks in smoothly.
        val missingRpm = """
            Property:0x11600207,status: 0,timestamp:1900000000,floatValues: [16.6667],int32Values: []
            Property:0x11600305,status: 0,floatValues: [0.0],int32Values: []
            Property:0x11400400,status: 0,floatValues: [],int32Values: [8]
        """.trimIndent()
        val fallback = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(missingRpm, 2000L))
        assertEquals(60.0f, fallback.speedKmh, 0.2f)
        assertFalse(fallback.rpmFromLiveSensor)
        assertTrue("Fallback RPM should be realistic driving RPM, was ${fallback.rpm}", fallback.rpm in 1400f..5500f)

        fun parkedSample(rpm: String) = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(
            missingRpm.replace("[16.6667]", "[0]").replace("[0.0]", "[$rpm]"), 2000L))
        for (invalid in listOf("-1", "65535")) {
            assertFalse(parkedSample(invalid).rpmFromLiveSensor)
        }
        val upperLimit = parkedSample("8500")
        assertTrue(upperLimit.rpmFromLiveSensor)
        assertEquals(8500f, upperLimit.rpm, 0f)

        // Gear mapping & idle Rolls-Royce Power Reserve
        assertEquals("P", Kx11TelemetryMath.mapVehicleGearCode(4))
        assertEquals("R", Kx11TelemetryMath.mapVehicleGearCode(2))
        assertEquals("N", Kx11TelemetryMath.mapVehicleGearCode(1))
        assertEquals("D", Kx11TelemetryMath.mapVehicleGearCode(8))
        assertEquals(100f, Kx11TelemetryMath.computePowerReservePct(800f, 0f), 0.5f)
    }

    @Test
    fun themeSettingsDefaultDisabledAndNotifyObserversOnInstantSwitch() {
        assertFalse(Kx11ClusterThemeSettings.isEnabled(app, model = "KX11_A2"))
        assertFalse(Kx11ClusterThemeSettings.isEnabled(app, model = "CS11_A4"))
        assertEquals(Kx11ClusterTheme.SINGER_HERITAGE, Kx11ClusterThemeSettings.selectedTheme(app))

        var notifications = 0
        val stop = Kx11ClusterThemeSettings.observe { notifications++ }
        try {
            Kx11ClusterThemeSettings.setEnabled(app, true)
            assertTrue(Kx11ClusterThemeSettings.isEnabled(app, model = "KX11_A2"))
            assertFalse(Kx11ClusterThemeSettings.isEnabled(app, model = "CS11_A4"))

            Kx11ClusterThemeSettings.setSelectedTheme(app, Kx11ClusterTheme.SAAB_NIGHT_PANEL)
            assertEquals(Kx11ClusterTheme.SAAB_NIGHT_PANEL, Kx11ClusterThemeSettings.selectedTheme(app))
            assertEquals(2, notifications)
        } finally {
            stop()
        }
    }

    @Test
    fun failedOrPartialReadsCannotPublishOldSpeedOrAnInventedGear() {
        val speed = "Property:0x11600207,status: 0,timestamp:999000000,floatValues: [22.22]"
        val gear = "Property:0x11400400,status: 0,int32Values: [8]"
        for (raw in listOf("Permission denied", speed, gear, "$speed\n" + gear.replace("[8]", "[0]"),
                "$gear\n" + speed.replace("status: 0", "status: 1"), "$gear\n" + speed.replace("22.22", "NaN"))) {
            assertNull(raw, Kx11TelemetryMath.parseBatchedAdbOutput(raw, 2000L))
        }
        assertNull(Kx11TelemetryMath.parseBatchedAdbOutput("$speed\n$gear", 4000L))
        val prev = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput("$speed\n$gear", 1000L))
        assertFalse(Kx11VehicleTelemetryClient.visiblyChanged(prev, prev.copy(speedKmh = prev.speedKmh + 0.1f)))
        assertTrue(Kx11VehicleTelemetryClient.visiblyChanged(prev, prev.copy(speedKmh = prev.speedKmh + 0.3f)))
        assertTrue(Kx11VehicleTelemetryClient.visiblyChanged(prev, null))
    }

    @Test
    fun themedWindowStaysInsideFactoryBoundsAndWaitsForEachStreamsFirstFrame() {
        val id = ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi", 5)
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(id)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        val presentation = ClusterMapPresentation(app, display, kx11Themed = true) {}
        val buffer = SurfaceTexture(0)
        try {
            presentation.create()
            val window = requireNotNull(presentation.window)
            val bounds = window.attributes
            val safe = Kx11ClusterDisplay.defaultSafeAreaRect()
            assertTrue(bounds.width > 0 && bounds.height > 0)
            assertTrue(bounds.x >= safe.left && bounds.x + bounds.width <= safe.right)
            assertTrue(bounds.y >= safe.top && bounds.y + bounds.height <= safe.bottom)
            val content = requireNotNull(window.findViewById<FrameLayout>(android.R.id.content))
            val root = content.getChildAt(0) as FrameLayout
            val texture = root.getChildAt(0) as TextureView
            val overlay = root.getChildAt(1) as Kx11ThemedClusterView
            // Verify TextureView covers the entire center map stage cutout without top/bottom transparency gaps.
            val mapLp = texture.layoutParams as FrameLayout.LayoutParams
            val expectedStageW = (Kx11ThemedClusterView.STAGE_RIGHT - Kx11ThemedClusterView.STAGE_LEFT) *
                bounds.width / Kx11ThemedClusterView.BASE_W
            val expectedStageH = (Kx11ThemedClusterView.STAGE_BOTTOM - Kx11ThemedClusterView.STAGE_TOP) *
                bounds.height / Kx11ThemedClusterView.BASE_H
            assertTrue("mapWidth=${mapLp.width} must cover cutout $expectedStageW", mapLp.width >= expectedStageW.toInt())
            assertTrue("mapHeight=${mapLp.height} must cover cutout $expectedStageH", mapLp.height >= expectedStageH.toInt())
            val (sx, sy) = ClusterMapPresentation.kx11CenterCropScale(mapLp.width, mapLp.height)
            assertTrue("1920x720 into ~408x365 stage should scale X > 1 for aspect-preserving center-crop", sx > 2.0f)
            assertEquals(1f, sy, 0.0001f)
            fun mapVisible() = ReflectionHelpers.getField<Boolean>(overlay, "mapActive")
            presentation.setKx11NavigationActive(true)
            presentation.setStreamActive(true)
            assertFalse(mapVisible())
            requireNotNull(texture.surfaceTextureListener).onSurfaceTextureUpdated(buffer)
            assertTrue(mapVisible())
            presentation.setKx11NavigationActive(false)
            assertFalse(mapVisible())
            presentation.setStreamActive(false)
            presentation.setKx11NavigationActive(true)
            presentation.setStreamActive(true)
            assertFalse(mapVisible())
        } finally {
            buffer.release()
            presentation.dismiss()
            ShadowDisplayManager.removeDisplay(id)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun allFourThemesRenderDistinctFacesWithAnOpenMapOrAnOpaqueMusicCenter() {
        val colors = mutableSetOf<Int>()
        for (style in Kx11ClusterTheme.entries) {
            Kx11ClusterThemeSettings.setSelectedTheme(app, style)
            val view = Kx11ThemedClusterView(app)
            view.layout(0, 0, 960, 360)
            val bitmap = Bitmap.createBitmap(960, 360, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.density = 320
                view.draw(canvas)
                colors.add(bitmap.getPixel(4, 4))
                assertEquals(255, Color.alpha(bitmap.getPixel(480, 180)))
                view.setMapActive(true)
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertEquals(style.name, 0, Color.alpha(bitmap.getPixel(480, 180)))
                assertEquals(255, Color.alpha(bitmap.getPixel(950, 180)))
            } finally {
                bitmap.recycle()
            }
        }
        assertEquals(4, colors.size)
    }
}
