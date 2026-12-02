package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.TextureView
import android.view.View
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
import org.robolectric.Robolectric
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
            Property:0x11600305,status: 0,timestamp:1900000000,floatValues: [0.0],int32Values: []
            Property:0x11400400,status: 0,floatValues: [],int32Values: [8]
        """.trimIndent()
        val honest = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(missingRpm, 2000L))
        assertEquals(60.0f, honest.speedKmh, 0.2f)
        assertFalse(honest.rpmFromLiveSensor)
        assertNull("RPM must remain null instead of fabricating fake RPM", honest.rpm)

        // ADB RPM without a timestamp must NOT be trusted as a fresh live reading.
        val untimestampedRpm = """
            Property:0x11600207,status: 0,timestamp:1900000000,floatValues: [0.0],int32Values: []
            Property:0x11600305,status: 0,floatValues: [2200.0],int32Values: []
            Property:0x11400400,status: 0,floatValues: [],int32Values: [4]
        """.trimIndent()
        val noTsRpm = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(untimestampedRpm, 2000L))
        assertFalse(noTsRpm.rpmFromLiveSensor)
        assertNull(noTsRpm.rpm)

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
        assertEquals(Kx11ClusterTheme.DUAL_WING_FUSION, Kx11ClusterThemeSettings.selectedTheme(app))
        assertTrue(Kx11ClusterTheme.DUAL_WING_FUSION.isDualWing)
        assertFalse(Kx11ClusterTheme.PORSCHE_911.isDualWing)
        assertEquals(5, Kx11ClusterTheme.entries.size)

        var notifications = 0
        val stop = Kx11ClusterThemeSettings.observe { notifications++ }
        try {
            Kx11ClusterThemeSettings.setEnabled(app, true)
            Kx11ClusterThemeSettings.setSelectedTheme(app, Kx11ClusterTheme.PORSCHE_911)
            Kx11ClusterThemeSettings.setCalibrationGridEnabled(app, true)
            assertTrue(Kx11ClusterThemeSettings.isEnabled(app, model = "KX11_A2"))
            assertEquals(Kx11ClusterTheme.PORSCHE_911, Kx11ClusterThemeSettings.selectedTheme(app))
            assertTrue(Kx11ClusterThemeSettings.calibrationGridEnabled(app, model = "KX11_A2"))
            assertEquals(3, notifications)
        } finally {
            stop()
        }
    }

    @Test
    fun failedOrPartialReadsDecoupleGearSafetyFromSpeedFreshness() {
        val speed = "Property:0x11600207,status: 0,timestamp:999000000,floatValues: [22.22]"
        val gear = "Property:0x11400400,status: 0,int32Values: [8]"
        val reverseGear = "Property:0x11400400,status: 0,int32Values: [2]"

        // Pure errors return null.
        assertNull(Kx11TelemetryMath.parseBatchedAdbOutput("Permission denied", 2000L))

        // Speed without a valid gear stays gear-UNKNOWN (fail-closed for display safety).
        val speedOnly = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(speed, 2000L))
        assertEquals(Kx11GearSafety.UNKNOWN, speedOnly.gearSafety)
        assertTrue(speedOnly.speedValid)

        // Reverse gear MUST still be published even when speed is missing, invalid, or stale.
        for (raw in listOf(
            reverseGear,
            "$reverseGear\n" + speed.replace("status: 0", "status: 1"),
            "$reverseGear\n" + speed.replace("22.22", "NaN"),
        )) {
            val revOnly = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(raw, 2000L))
            assertEquals(Kx11GearSafety.REVERSE, revOnly.gearSafety)
            assertFalse(revOnly.speedValid)
        }

        // Moving speed older than 2.5s marks speedValid=false while preserving known gear safety.
        val staleMoving = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput("$speed\n$gear", 4000L))
        assertFalse(staleMoving.speedValid)
        assertEquals(Kx11GearSafety.SAFE_NON_REVERSE, staleMoving.gearSafety)

        // Non-Park (Drive) stationary zero speed older than 2.5s must NOT be treated as fresh speed.
        val driveZeroStale = "Property:0x11600207,status: 0,timestamp:999000000,floatValues: [0.0]\n" +
            "Property:0x11400400,status: 0,int32Values: [8]"
        val driveStaleParsed = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(driveZeroStale, 10_000L))
        assertFalse(driveStaleParsed.speedValid)

        // Trusted Park zero speed older than 2.5s stays valid AND preserves its real timestamp.
        val parkedZero = "Property:0x11600207,status: 0,timestamp:999000000,floatValues: [0.0]\n" +
            "Property:0x11400400,status: 0,int32Values: [4]"
        val stationary = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput(parkedZero, 10_000L))
        assertEquals(0f, stationary.speedKmh, 0.01f)
        assertEquals("P", stationary.gearLabel)
        assertEquals(Kx11GearSafety.SAFE_NON_REVERSE, stationary.gearSafety)
        assertTrue(stationary.speedValid)
        assertTrue(stationary.stationaryParked)
        assertEquals(999L, stationary.updatedAtMs)
        assertTrue(stationary.isSpeedFreshAt(10_000L))

        val prev = requireNotNull(Kx11TelemetryMath.parseBatchedAdbOutput("$speed\n$gear", 1000L))
        assertFalse(Kx11VehicleTelemetryClient.visiblyChanged(prev, prev.copy(speedKmh = prev.speedKmh + 0.1f)))
        assertTrue(Kx11VehicleTelemetryClient.visiblyChanged(prev, prev.copy(speedKmh = prev.speedKmh + 0.3f)))
        assertTrue(Kx11VehicleTelemetryClient.visiblyChanged(prev, prev.copy(fuelPct = prev.fuelPct + 0.02f)))
        assertTrue(Kx11VehicleTelemetryClient.visiblyChanged(prev, prev.copy(nightMode = !prev.nightMode)))
        assertTrue(Kx11VehicleTelemetryClient.visiblyChanged(prev, null))
    }

    @Test
    fun dualSourceGearArbitrationPrefersAnyReverseAndFailsClosedOnConflict() {
        // Stale Park on GEAR_SELECTION vs Reverse on CURRENT_GEAR -> REVERSE MUST WIN.
        assertEquals(
            Kx11TelemetryMath.GEAR_REVERSE to Kx11GearSafety.REVERSE,
            Kx11TelemetryMath.resolveDualSourceGear(Kx11TelemetryMath.GEAR_PARK, Kx11TelemetryMath.GEAR_REVERSE),
        )
        assertEquals(
            Kx11TelemetryMath.GEAR_REVERSE to Kx11GearSafety.REVERSE,
            Kx11TelemetryMath.resolveDualSourceGear(Kx11TelemetryMath.GEAR_REVERSE, Kx11TelemetryMath.GEAR_DRIVE),
        )
        // Conflicting non-reverse gears (Park vs Drive) -> fail closed to UNKNOWN.
        assertEquals(
            Kx11TelemetryMath.GEAR_UNKNOWN to Kx11GearSafety.UNKNOWN,
            Kx11TelemetryMath.resolveDualSourceGear(Kx11TelemetryMath.GEAR_PARK, Kx11TelemetryMath.GEAR_DRIVE),
        )
        // Automatic transmission Drive selection + M3 actual ratio -> SAFE_NON_REVERSE.
        assertEquals(
            Kx11TelemetryMath.GEAR_DRIVE to Kx11GearSafety.SAFE_NON_REVERSE,
            Kx11TelemetryMath.resolveDualSourceGear(Kx11TelemetryMath.GEAR_DRIVE, 0x0040),
        )

        // Sub-millisecond future timestamps (-500 us) MUST be rejected in pure nanosecond domain.
        assertNull(Kx11TelemetryMath.freshContinuousTimestampMs(nanos = 1_000_500_000L, nowNanos = 1_000_000_000L))
        assertEquals(1_000L, Kx11TelemetryMath.freshContinuousTimestampMs(nanos = 1_000_000_000L, nowNanos = 1_000_500_000L))
    }

    @Test
    fun versionedGearSlotPreventsStaleSyncPollFromOverwritingNewerReverseOrErrorCallback() {
        val slot = Kx11VersionedGearSlot()
        // Synchronous poll starts at version 0 and reads Drive (8)...
        val pollStartVer = slot.currentVersion()
        // ...before the poll commits, an ON_CHANGE callback delivers Reverse (2)!
        slot.onEvent(Kx11TimedSample(Kx11TelemetryMath.GEAR_REVERSE, 5_000_000_000L))
        // Stale poll commit MUST be rejected so Reverse is never overwritten by Drive.
        assertFalse(slot.commitPollIfUnchanged(pollStartVer, Kx11TimedSample(Kx11TelemetryMath.GEAR_DRIVE, 4_000_000_000L)))
        assertEquals(Kx11TelemetryMath.GEAR_REVERSE, slot.currentSample()?.value)

        // Same guard when an error callback clears the slot mid-poll:
        val pollStartVer2 = slot.currentVersion()
        slot.onEvent(null)
        assertFalse(slot.commitPollIfUnchanged(pollStartVer2, Kx11TimedSample(Kx11TelemetryMath.GEAR_PARK, 6_000_000_000L)))
        assertNull(slot.currentSample())
    }

    @Test
    fun visibilityGateEnforcesFailClosedYieldAcrossReverseUnknownAndFocusLoss() {
        // 1. Starts unknown -> hidden (fail-closed, never covers 360 camera on startup in R).
        val gate = Kx11ClusterVisibilityGate()
        assertFalse(gate.isVisible)

        // 2. Confirmed Park/Drive -> visible.
        assertTrue(gate.updateGearSafety(Kx11GearSafety.SAFE_NON_REVERSE))

        // 3. Enter Reverse -> hidden; then telemetry read failure (UNKNOWN) -> MUST remain hidden!
        assertFalse(gate.updateGearSafety(Kx11GearSafety.REVERSE))
        assertFalse(gate.updateGearSafety(Kx11GearSafety.UNKNOWN))

        // 4. Back to Drive -> visible; then OEM takes focus -> hidden; then Reverse -> Drive MUST NOT override focus loss!
        assertTrue(gate.updateGearSafety(Kx11GearSafety.SAFE_NON_REVERSE))
        assertFalse(gate.updateFocusOwned(false))
        assertFalse(gate.updateGearSafety(Kx11GearSafety.REVERSE))
        assertFalse("Exiting Reverse must not override active focus loss", gate.updateGearSafety(Kx11GearSafety.SAFE_NON_REVERSE))

        // 5. Only regaining focus while gear is safe restores visibility.
        assertTrue(gate.updateFocusOwned(true))
    }

    @Test
    fun fullScreen1920x720PresentationCoversDisplay4AndSwitchesModesCleanly() {
        val id = ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi", 5)
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(id)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        val visibilityEvents = mutableListOf<Boolean>()
        val presentation = ClusterMapPresentation(
            context = app,
            display = display,
            kx11Themed = true,
            onKx11VisibilityChanged = { visibilityEvents += it },
        ) {}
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
            // Fail-closed until non-reverse gear is confirmed.
            assertFalse(presentation.mapVisible)
            assertEquals(0f, window.attributes.alpha, 0.01f)

            presentation.setKx11GearSafety(Kx11GearSafety.SAFE_NON_REVERSE)
            assertTrue(presentation.mapVisible)
            assertEquals(1f, window.attributes.alpha, 0.01f)

            // Focus loss must not be undone by entering/exiting Reverse.
            presentation.setKx11FocusOwned(false)
            assertFalse(presentation.mapVisible)
            presentation.setKx11GearSafety(Kx11GearSafety.REVERSE)
            presentation.setKx11GearSafety(Kx11GearSafety.SAFE_NON_REVERSE)
            assertFalse(presentation.mapVisible)
            assertEquals(listOf(true, false), visibilityEvents)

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
    fun clusterActivityStateParserExtractsAospBundleAndStructuredJsonFailClosed() {
        val visibleState = DiPlayClusterActivity.parseClusterActivityState(
            """{"visible":true,"unobscuredBounds":[48,135,1872,615]}""",
        )
        assertTrue(visibleState.visible)
        assertEquals(Rect(48, 135, 1872, 615), visibleState.unobscuredBounds)

        // Explicit JSON null for unobscuredBounds MUST mark hasBoundsField=true with null rect (fail-closed).
        val nullBounds = DiPlayClusterActivity.parseClusterActivityState("""{"visible":true,"unobscuredBounds":null}""")
        assertTrue(nullBounds.hasBoundsField)
        assertNull(nullBounds.unobscuredBounds)

        // Missing visible field must default to FALSE (never AOSP fromBundle's implicit true).
        val missingVisible = DiPlayClusterActivity.parseClusterActivityState("""{"unobscuredBounds":[48,135,1872,615]}""")
        assertFalse(missingVisible.visible)

        // Real AOSP platform Bundle keys as literal strings (independent of production constants).
        val aospBundle = Bundle().apply {
            putBoolean("android.car:activityState.visible", true)
            putParcelable("android.car:activityState.unobscured", Rect(48, 135, 1872, 615))
        }
        val aospIntent = Intent().apply {
            putExtra("android.car.cluster.ClusterActivityState", aospBundle)
        }
        val parsedAosp = requireNotNull(DiPlayClusterActivity.extractClusterActivityState(aospIntent))
        assertTrue(parsedAosp.visible)
        assertEquals(Rect(48, 135, 1872, 615), parsedAosp.unobscuredBounds)

        // AOSP Bundle missing explicit visible key -> fail closed.
        val missingKeyBundle = Bundle().apply {
            putParcelable("android.car:activityState.unobscured", Rect(48, 135, 1872, 615))
        }
        assertFalse(DiPlayClusterActivity.parseClusterActivityStateBundle(missingKeyBundle).visible)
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

    @Test
    fun classicThemedPresentationCoversDisplay4WithCenterCropMapStage() {
        Kx11ClusterThemeSettings.setSelectedTheme(app, Kx11ClusterTheme.PORSCHE_911)
        val ids = List(4) { ShadowDisplayManager.addDisplay("w960dp-h360dp-xhdpi", 1) }
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(ids.last())
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        val presentation = ClusterMapPresentation(app, display, kx11Themed = true, kx11DualWing = false) {}
        val buffer = SurfaceTexture(0)
        try {
            presentation.create()
            val window = requireNotNull(presentation.window)
            val bounds = window.attributes
            val displaySize = ClusterMapPresentation.sizeOf(display)
            assertEquals(4, display.displayId)
            assertEquals(1920, displaySize.x)
            assertEquals(720, displaySize.y)
            assertEquals(0, bounds.x)
            assertEquals(0, bounds.y)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, bounds.width)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, bounds.height)
            assertEquals(Gravity.TOP or Gravity.LEFT, bounds.gravity)
            val requiredFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            assertEquals(requiredFlags, bounds.flags and requiredFlags)
            assertEquals(0, bounds.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)

            val content = requireNotNull(window.findViewById<FrameLayout>(android.R.id.content))
            val root = content.getChildAt(0) as FrameLayout
            val texture = root.getChildAt(0) as TextureView
            val overlay = root.getChildAt(1) as Kx11ThemedClusterView
            root.measure(
                View.MeasureSpec.makeMeasureSpec(displaySize.x, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(displaySize.y, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, displaySize.x, displaySize.y)
            assertEquals(displaySize.x, overlay.width)
            assertEquals(displaySize.y, overlay.height)
            assertEquals(Kx11ThemedClusterView.STAGE_LEFT.toInt(), texture.left)
            assertEquals(Kx11ThemedClusterView.STAGE_TOP.toInt(), texture.top)
            assertEquals(Kx11ThemedClusterView.STAGE_RIGHT.toInt(), texture.right)
            assertEquals(Kx11ThemedClusterView.STAGE_BOTTOM.toInt(), texture.bottom)

            val listener = requireNotNull(texture.surfaceTextureListener)
            listener.onSurfaceTextureAvailable(buffer, texture.width, texture.height)
            val center = floatArrayOf(texture.width / 2f, texture.height / 2f)
            val crop = texture.getTransform(Matrix())
            val mappedCenter = center.copyOf()
            crop.mapPoints(mappedCenter)
            assertEquals(center[0], mappedCenter[0], 0.01f)
            assertEquals(center[1], mappedCenter[1], 0.01f)
            val croppedBounds = RectF(0f, 0f, texture.width.toFloat(), texture.height.toFloat())
            crop.mapRect(croppedBounds)
            assertEquals(1920f / 720f, croppedBounds.width() / croppedBounds.height(), 0.001f)
            assertEquals(texture.height.toFloat(), croppedBounds.height(), 0.01f)
            listener.onSurfaceTextureSizeChanged(buffer, 1920, 720)
            assertTrue(texture.getTransform(Matrix()).isIdentity)
            presentation.setKx11NavigationActive(true)
            presentation.setStreamActive(true)
            listener.onSurfaceTextureUpdated(buffer)
            listener.onSurfaceTextureDestroyed(buffer)
        } finally {
            buffer.release()
            presentation.dismiss()
            ids.forEach(ShadowDisplayManager::removeDisplay)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun allFourClassicThemesRemainSelectableAndRenderDistinctFaces() {
        val classicThemes = listOf(
            Kx11ClusterTheme.SINGER_HERITAGE,
            Kx11ClusterTheme.PORSCHE_911,
            Kx11ClusterTheme.ROLLS_ROYCE,
            Kx11ClusterTheme.SAAB_NIGHT_PANEL,
        )
        val colors = mutableSetOf<Int>()
        for (style in classicThemes) {
            Kx11ClusterThemeSettings.setSelectedTheme(app, style)
            val view = Kx11ThemedClusterView(app)
            view.layout(0, 0, 1920, 720)
            val bitmap = Bitmap.createBitmap(1920, 720, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.density = 320
                view.draw(canvas)
                colors.add(bitmap.getPixel(4, 4))
                assertEquals(255, Color.alpha(bitmap.getPixel(960, 360)))
                view.setMapActive(true)
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertEquals(style.name, 0, Color.alpha(bitmap.getPixel(960, 360)))
                assertEquals(255, Color.alpha(bitmap.getPixel(1900, 360)))
            } finally {
                bitmap.recycle()
            }
        }
        assertEquals(4, colors.size)
    }

    @Test
    fun clusterActivityStartsHiddenClipsBoundsAndRecomputesAuthorizationOnNewIntent() {
        DiPlayClusterActivity.bypassDeviceCheckForTest = true
        val stateBundle = Bundle().apply {
            putBoolean("android.car:activityState.visible", true)
            putParcelable("android.car:activityState.unobscured", Rect(48, 135, 240, 300))
        }
        val launchIntent = Intent().apply {
            putExtra("android.car.cluster.ClusterActivityState", stateBundle)
        }
        val controller = Robolectric.buildActivity(DiPlayClusterActivity::class.java, launchIntent).setup()
        val activity = controller.get()
        try {
            // Even when AAOS sends visible=true, unknown initial gear must keep window hidden.
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)
            val applied = requireNotNull(activity.appliedUnobscuredBounds)
            val lp = activity.clusterViewForTest()?.layoutParams as FrameLayout.LayoutParams
            assertEquals(applied.left, lp.leftMargin)
            assertEquals(applied.top, lp.topMargin)
            assertEquals(applied.width(), lp.width)
            assertEquals(applied.height(), lp.height)

            // Confirmed non-reverse gear unlocks display.
            activity.setGearSafetyForTest(Kx11GearSafety.SAFE_NON_REVERSE)
            assertEquals(1f, activity.window.attributes.alpha, 0.01f)

            // Explicit JSON null bounds MUST fail closed (never expand to full screen).
            val nullBoundsIntent = Intent().apply {
                putExtra("android.car.cluster.ClusterActivityState", """{"visible":true,"unobscuredBounds":null}""")
            }
            controller.newIntent(nullBoundsIntent)
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)

            // Inverted/empty bounds via onNewIntent MUST fail closed (never expand to full screen).
            val badBoundsIntent = Intent().apply {
                putExtra(
                    "android.car.cluster.ClusterActivityState",
                    Bundle().apply {
                        putBoolean("android.car:activityState.visible", true)
                        putParcelable("android.car:activityState.unobscured", Rect(300, 300, 100, 100))
                    },
                )
            }
            controller.newIntent(badBoundsIntent)
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)

            // Restore valid bounds, then verify an unauthorized empty onNewIntent revokes visibility.
            controller.newIntent(launchIntent)
            assertEquals(1f, activity.window.attributes.alpha, 0.01f)
            controller.newIntent(Intent())
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)

            // Re-authorize and verify Reverse -> UNKNOWN and FocusLoss -> exit Reverse fail closed.
            controller.newIntent(launchIntent)
            assertEquals(1f, activity.window.attributes.alpha, 0.01f)
            activity.setGearSafetyForTest(Kx11GearSafety.REVERSE)
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)
            activity.setGearSafetyForTest(Kx11GearSafety.UNKNOWN)
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)

            activity.setGearSafetyForTest(Kx11GearSafety.SAFE_NON_REVERSE)
            assertEquals(1f, activity.window.attributes.alpha, 0.01f)
            activity.setFocusOwnedForTest(false)
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)
            activity.setGearSafetyForTest(Kx11GearSafety.REVERSE)
            activity.setGearSafetyForTest(Kx11GearSafety.SAFE_NON_REVERSE)
            assertEquals(0f, activity.window.attributes.alpha, 0.01f)

            assertTrue(DiPlayClusterActivity.dismissActive())
            assertTrue(activity.isFinishing)
        } finally {
            DiPlayClusterActivity.bypassDeviceCheckForTest = false
            controller.destroy()
        }
    }
}
