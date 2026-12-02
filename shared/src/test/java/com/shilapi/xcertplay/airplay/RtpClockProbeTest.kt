package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtpClockProbeTest {
    @Test fun measuresTheClockOnceAfterTheWindow() {
        val probe = RtpClockProbe(windowNs = 1_000_000_000L)
        assertNull(probe.observe(1_000, 0L))
        assertNull(probe.observe(1_000 + 8_000, 500_000_000L))
        assertEquals(16_000, probe.observe(1_000 + 16_000, 1_000_000_000L))
        assertNull(probe.observe(1_000 + 32_000, 2_000_000_000L))
    }

    @Test fun countsAcrossTheUnsignedTimestampWrap() {
        val probe = RtpClockProbe(windowNs = 1_000_000_000L)
        probe.observe(-24_000, 0L)
        assertEquals(48_000, probe.observe(24_000, 1_000_000_000L))
    }

    @Test fun implausibleUnsignedDeltaStartsANewWindow() {
        val probe = RtpClockProbe(windowNs = 1_000_000_000L)
        assertNull(probe.observe(200_000, 0L))
        assertNull(probe.observe(100_000, 1_000_000_000L))
        assertNull(probe.observe(124_000, 1_500_000_000L))
        assertEquals(48_000, probe.observe(148_000, 2_000_000_000L))
        assertNull(probe.observe(196_000, 3_000_000_000L))
    }

    @Test fun acceptsTheMaximumPlausibleRate() {
        val probe = RtpClockProbe(windowNs = 1_000_000_000L)
        assertNull(probe.observe(1, 0L))
        assertEquals(384_000, probe.observe(384_001, 1_000_000_000L))
    }
}
