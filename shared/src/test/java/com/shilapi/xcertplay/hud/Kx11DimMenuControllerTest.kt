package com.shilapi.xcertplay.hud

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Kx11DimMenuControllerTest {

    @Test
    fun obsoleteDismissDoesNotReleaseSuccessorWindow() {
        val owner = Kx11DimMenuController.ThemedWindowOwner()
        val first = Any()
        val second = Any()
        owner.shown(first)
        owner.shown(second)
        owner.dismissed(first)
        assertTrue(owner.active)
        owner.dismissed(second)
        owner.dismissed(second)
        assertFalse(owner.active)
    }

    interface FakeConnectWatcher {
        fun onConnected()
        fun onDisConnected()
        fun isReady(): Boolean
    }

    @Test
    fun connectWatcherProxyHandlesObjectMethodsWithoutNpeAndDispatchesCallbacks() {
        val connectedCount = AtomicInteger(0)
        val disconnectedCount = AtomicInteger(0)

        val proxy = Kx11DimMenuController.createConnectWatcherProxy(
            watcherInterface = FakeConnectWatcher::class.java,
            onConnected = { connectedCount.incrementAndGet() },
            onDisconnected = { disconnectedCount.incrementAndGet() },
        ) as FakeConnectWatcher

        // OEM AdaptAPI stores watchers inside HashSet/HashMap; hashCode/equals/toString must never NPE.
        val set = HashSet<FakeConnectWatcher>()
        assertTrue(set.add(proxy))
        assertTrue(set.contains(proxy))
        assertFalse(proxy.equals(Any()))
        assertTrue(proxy.equals(proxy))
        assertNotNull(proxy.toString())
        assertTrue(proxy.toString().startsWith("Kx11ConnectWatcher@"))

        // Unhandled primitive return methods must return safe defaults instead of null unboxing NPE.
        assertFalse(proxy.isReady())

        proxy.onConnected()
        proxy.onDisConnected()
        assertEquals(1, connectedCount.get())
        assertEquals(1, disconnectedCount.get())
    }

    @Suppress("unused")
    private object FakeDimMenuConstants {
        @JvmField val NAVI_MODE_OFF = 0
        @JvmField val NAVI_MODE_FULL = 1
        @JvmField val NAVI_MODE_SIMPLIFY = 2
        @JvmField val LABEL = "ignore-non-int"
    }

    @Test
    fun extractStaticIntConstantsEnumeratesModeIntegersOnly() {
        val found = linkedMapOf<String, Int>()
        Kx11DimMenuController.extractStaticIntConstants(FakeDimMenuConstants::class.java, found)
        assertEquals(0, found["FakeDimMenuConstants.NAVI_MODE_OFF"])
        assertEquals(1, found["FakeDimMenuConstants.NAVI_MODE_FULL"])
        assertEquals(2, found["FakeDimMenuConstants.NAVI_MODE_SIMPLIFY"])
        assertFalse(found.containsKey("FakeDimMenuConstants.LABEL"))
    }

    @Test
    fun resolveRestoreModePrefersOffOrNormalAndFallsBackToDefault() {
        assertEquals(0, Kx11DimMenuController.resolveRestoreMode(mapOf("NAVI_MODE_OFF" to 0, "NAVI_MODE_FULL" to 3)))
        assertEquals(1, Kx11DimMenuController.resolveRestoreMode(mapOf("NAVI_MODE_NORMAL" to 1, "NAVI_MODE_FULL" to 3)))
        assertEquals(Kx11DimMenuController.MODE_DEFAULT, Kx11DimMenuController.resolveRestoreMode(emptyMap()))
    }

    @Test
    fun probeModesSequentiallyPausesBetweenModesAndRestoresDefault() {
        val invoked = mutableListOf<Int>()
        val sleeps = mutableListOf<Long>()
        val steps = mutableListOf<String>()

        val summary = Kx11DimMenuController.probeModesSequentially(
            candidateModes = listOf(1, 2, 3),
            restoreMode = 0,
            stepDelayMs = 1_500L,
            invokeMode = { mode ->
                invoked.add(mode)
                Kx11DimMenuController.ProbeStepOutcome(true, "returned=true")
            },
            sleepFn = { ms ->
                sleeps.add(ms)
                true
            },
            onStep = { step -> steps.add(step) },
        )

        assertEquals(listOf(1, 2, 3, 0), invoked)
        assertEquals(listOf(1_500L, 1_500L, 1_500L), sleeps)
        assertFalse(summary.cancelled)
        assertTrue(summary.restoreSucceeded)
        assertEquals(4, summary.lines.size)
        assertEquals(4, steps.size)
        assertTrue(summary.lines.last().contains("restore switchNaviMode(0) [OK]"))
    }

    @Test
    fun probeModesSequentiallyStopsImmediatelyWhenCancelledAndReportsRestoreFailure() {
        val invoked = mutableListOf<Int>()
        var cancelled = false

        val summary = Kx11DimMenuController.probeModesSequentially(
            candidateModes = listOf(2, 3, 4),
            restoreMode = 1,
            stepDelayMs = 1_500L,
            invokeMode = { mode ->
                invoked.add(mode)
                if (mode == 2) cancelled = true
                // Simulate OEM returning false when restoring mode 1
                val ok = mode != 1
                Kx11DimMenuController.ProbeStepOutcome(ok, "returned=$ok")
            },
            isCancelled = { cancelled },
            sleepFn = { false },
        )

        // Must stop right after mode 2 (never touch 3 or 4) and still invoke restore(1).
        assertEquals(listOf(2, 1), invoked)
        assertTrue(summary.cancelled)
        assertFalse(summary.restoreSucceeded)
        assertTrue(summary.lines.last().contains("RESTORE_FAILED"))
    }

    @Test
    fun clearSafetyYieldIfIdleResetsStaleLatchOnlyWhenIdle() {
        Kx11DimMenuController.resetForTest()
        val latchField = Kx11DimMenuController::class.java.getDeclaredField("safetyYielded").apply { isAccessible = true }
        val naviField = Kx11DimMenuController::class.java.getDeclaredField("naviActive").apply { isAccessible = true }

        // While navigation is active, clearSafetyYieldIfIdle MUST preserve safetyYielded=true.
        latchField.setBoolean(Kx11DimMenuController, true)
        naviField.setBoolean(Kx11DimMenuController, true)
        Kx11DimMenuController.clearSafetyYieldIfIdle()
        assertTrue(latchField.getBoolean(Kx11DimMenuController))

        // Once navigation & themed window are both idle, stale latch clears cleanly so Plan 2 is unblocked.
        naviField.setBoolean(Kx11DimMenuController, false)
        Kx11DimMenuController.clearSafetyYieldIfIdle()
        assertFalse(latchField.getBoolean(Kx11DimMenuController))
        Kx11DimMenuController.resetForTest()
    }
}
