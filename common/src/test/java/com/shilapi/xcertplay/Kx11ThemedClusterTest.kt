package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import com.shilapi.xcertplay.cluster.DiPlayClusterActivity
import com.shilapi.xcertplay.cluster.Kx11ClusterFocusController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDisplayManager
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class Kx11ThemedClusterTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        app.getSharedPreferences("diplay_kx11_dim", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun telemetryParsersDecodeRealKx11CarServiceOutputWithoutFakeRpm() {
        val sample = """
            Property:0x11600207,status: 0,timestamp:101223569,zone:0x0,floatValues: [22.2222],int32Values: []
            Property:0x11600305,status: 0,timestamp:101223602,zone:0x0,floatValues: [2450.0],int32Values: []
            Property:0x11400400,status: 0,timestamp:101223633,zone:0x0,floatValues: [],int32Values: [8]
            Property:0x11600307,status: 0,timestamp:101223697,zone:0x0,floatValues: [27500.0],int32Values: []
            Property:0x11200407,status: 0,timestamp:101223811,zone:0x0,floatValues: [],int32Values: [1]
        """.trimIndent()

        val parsed = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(sample, 1000L))
        assertEquals(80.0f, parsed.speedKmh, 0.2f)
        assertEquals(2450.0f, parsed.rpm ?: -1f, 0.1f)
        assertTrue(parsed.rpmFromLiveSensor)
        assertEquals("D", parsed.gearLabel)
        assertFalse(parsed.isReverseGear)
        assertEquals(0.5f, parsed.fuelPct, 0.01f)
        assertTrue(parsed.nightMode)

        // Honest automotive design: when car is moving (>3 km/h) and ENGINE_RPM is 0.0, NEVER fabricate RPM.
        val missingRpm = """
            Property:0x11600207,status: 0,timestamp:1900000000,floatValues: [16.6667],int32Values: []
            Property:0x11600305,status: 0,floatValues: [0.0],int32Values: []
            Property:0x11400400,status: 0,floatValues: [],int32Values: [8]
        """.trimIndent()
        val honest = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(missingRpm, 2000L))
        assertEquals(60.0f, honest.speedKmh, 0.2f)
        assertFalse(honest.rpmFromLiveSensor)
        assertNull("RPM must remain null instead of fabricating fake RPM", honest.rpm)

        fun parkedSample(rpm: String) = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(
            missingRpm.replace("[16.6667]", "[0]").replace("[0.0]", "[$rpm]"), 2000L))
        for (invalid in listOf("-1", "65535")) {
            assertFalse(parkedSample(invalid).rpmFromLiveSensor)
            assertNull(parkedSample(invalid).rpm)
        }
        val upperLimit = parkedSample("8500")
        assertTrue(upperLimit.rpmFromLiveSensor)
        assertEquals(8500f, upperLimit.rpm ?: -1f, 0f)

        // Standard AOSP VehicleGear bitmask mapping (0x0000..0x0800)
        assertEquals("--", Kx11TelemetryMath.mapVehicleGearCode(0))
        assertEquals("N", Kx11TelemetryMath.mapVehicleGearCode(1))
        assertEquals("R", Kx11TelemetryMath.mapVehicleGearCode(2))
        assertEquals("P", Kx11TelemetryMath.mapVehicleGearCode(4))
        assertEquals("D", Kx11TelemetryMath.mapVehicleGearCode(8))
        assertEquals("M1", Kx11TelemetryMath.mapVehicleGearCode(0x0010))
        assertEquals("M8", Kx11TelemetryMath.mapVehicleGearCode(0x0800))

        // Reverse gear detection
        val reverseSample = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(
            missingRpm.replace("[8]", "[2]"), 2000L))
        assertEquals("R", reverseSample.gearLabel)
        assertTrue(reverseSample.isReverseGear)
    }

    @Test
    fun tripIntegratorComputesDistanceDurationAndAverageSpeed() {
        val trip = Kx11TripIntegrator()
        // 72 km/h = 20 m/s. Over 10 seconds -> 0.2 km, avg 72 km/h.
        trip.onSpeedSample(72f, 1_000L)
        trip.onSpeedSample(72f, 6_000L)
        val (distKm, durSec, avgKmh) = trip.onSpeedSample(72f, 11_000L)
        assertEquals(0.2f, distKm, 0.01f)
        assertEquals(10L, durSec)
        assertEquals(72f, avgKmh, 0.5f)
    }

    @Test
    fun themeAndCalibrationGridSettingsDefaultDisabledAndNotifyObservers() {
        assertFalse(Kx11ClusterThemeSettings.isEnabled(app, model = "KX11_A2"))
        assertFalse(Kx11ClusterThemeSettings.calibrationGridEnabled(app, model = "KX11_A2"))
        assertFalse(Kx11ClusterThemeSettings.isEnabled(app, model = "CS11_A4"))

        var notifications = 0
        val stop = Kx11ClusterThemeSettings.observe { notifications++ }
        try {
            Kx11ClusterThemeSettings.setEnabled(app, true)
            Kx11ClusterThemeSettings.setCalibrationGridEnabled(app, true)
            assertTrue(Kx11ClusterThemeSettings.isEnabled(app, model = "KX11_A2"))
            assertTrue(Kx11ClusterThemeSettings.calibrationGridEnabled(app, model = "KX11_A2"))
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
    fun fullScreen1920x720PresentationCoversDisplay4AndSwitchesModesCleanly() {
        val id = ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi", 5)
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(id)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        val presentation = ClusterMapPresentation(app, display, kx11Themed = true) {}
        val buffer = SurfaceTexture(0)
        try {
            presentation.create()
            val window = requireNotNull(presentation.window)
            val bounds = window.attributes
            assertEquals(0, bounds.x)
            assertEquals(0, bounds.y)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, bounds.width)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, bounds.height)
            assertTrue((bounds.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
            assertTrue((bounds.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)

            val content = requireNotNull(window.findViewById<FrameLayout>(android.R.id.content))
            val root = content.getChildAt(0) as FrameLayout
            val texture = root.getChildAt(0) as TextureView
            val overlay = root.getChildAt(1) as Kx11DualWingClusterView
            assertFalse(overlay.fullMapMode)

            presentation.setKx11NavigationActive(true)
            presentation.setStreamActive(true)
            assertFalse("Waits for first frame before revealing map mode", overlay.fullMapMode)
            requireNotNull(texture.surfaceTextureListener).onSurfaceTextureUpdated(buffer)
            assertTrue(overlay.fullMapMode)

            presentation.setKx11NavigationActive(false)
            assertFalse(overlay.fullMapMode)
        } finally {
            buffer.release()
            presentation.dismiss()
            ShadowDisplayManager.removeDisplay(id)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun dualWingAndCalibrationGridRenderCleanlyAcrossFull1920x720Canvas() {
        val view = Kx11DualWingClusterView(app)
        view.layout(0, 0, 960, 360)
        val bitmap = Bitmap.createBitmap(960, 360, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            // Mode B (Dual-Wing Fusion): opaque dark seamless background matching QNX black level.
            view.setFullMapMode(false)
            view.draw(canvas)
            assertEquals(255, Color.alpha(bitmap.getPixel(4, 4)))
            assertEquals(255, Color.alpha(bitmap.getPixel(480, 180)))

            // Mode A (Full-Map Scrim): center is transparent to reveal CarPlay map, top/bottom scrims darken edges.
            view.setFullMapMode(true)
            bitmap.eraseColor(Color.TRANSPARENT)
            view.draw(canvas)
            assertTrue("Top scrim should darken top band", Color.alpha(bitmap.getPixel(480, 4)) > 150)
            assertEquals("Center map area must remain transparent", 0, Color.alpha(bitmap.getPixel(480, 180)))

            // Calibration grid overlays cleanly without crashing.
            view.setCalibrationGridEnabled(true)
            view.draw(canvas)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun clusterActivityStateParserExtractsVisibleAndBounds() {
        val visibleState = DiPlayClusterActivity.parseClusterActivityState(
            """{"visible":true,"unobscuredBounds":[48,135,1872,615]}""",
        )
        assertTrue(visibleState.visible)
        assertEquals(Rect(48, 135, 1872, 615), visibleState.unobscuredBounds)

        val hiddenState = DiPlayClusterActivity.parseClusterActivityState(
            """{"visible":false}""",
        )
        assertFalse(hiddenState.visible)
        assertNull(hiddenState.unobscuredBounds)
    }

    interface FakeFocusOwnershipCallback {
        fun onAppFocusOwnershipGranted(appType: Int)
        fun onAppFocusOwnershipLost(appType: Int)
    }

    @Test
    fun focusOwnershipProxyDispatchesGrantedAndLostCallbacks() {
        val granted = AtomicInteger(0)
        val lost = AtomicInteger(0)
        val proxy = Kx11ClusterFocusController.createOwnershipCallbackProxy(
            callbackInterface = FakeFocusOwnershipCallback::class.java,
            onGranted = { if (it == 1) granted.incrementAndGet() },
            onLost = { if (it == 1) lost.incrementAndGet() },
        ) as FakeFocusOwnershipCallback

        proxy.onAppFocusOwnershipGranted(1)
        proxy.onAppFocusOwnershipLost(1)
        assertEquals(1, granted.get())
        assertEquals(1, lost.get())
        assertTrue(proxy.toString().startsWith("Kx11FocusCallback@"))
    }
}
