package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtpAudioReorderBufferTest {

    private fun dummy(seq: Int) = byteArrayOf((seq ushr 8).toByte(), seq.toByte())

    @Test
    fun `in-order packets pass through with zero buffering`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        for (seq in 100..105) {
            buf.push(seq, dummy(seq), seq * 1024, seq * 21_000_000L) { _, sample ->
                emitted += sample / 1024
            }
            assertFalse(buf.hasPending())
        }
        assertEquals(listOf(100, 101, 102, 103, 104, 105), emitted)
        assertEquals(0L, buf.reorderedPackets)
        assertEquals(0L, buf.duplicatesDropped)
    }

    @Test
    fun `reordered Wi-Fi burst is restored to exact sequence order`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        // Simulates real KX11_A2 log: expected=40169, received=40171..40174 before 40169, 40170 arrive.
        buf.push(40168, dummy(40168), 40168, 0L, emit)
        buf.push(40171, dummy(40171), 40171, 20_000_000L, emit)
        buf.push(40172, dummy(40172), 40172, 21_000_000L, emit)
        buf.push(40170, dummy(40170), 40170, 25_000_000L, emit)
        assertEquals(listOf(40168), emitted)
        assertTrue(buf.hasPending())

        // Missing packet 40169 arrives 10 ms later -> all 4 contiguous packets flush in order.
        buf.push(40169, dummy(40169), 40169, 30_000_000L, emit)
        assertEquals(listOf(40168, 40169, 40170, 40171, 40172), emitted)
        assertFalse(buf.hasPending())
        assertEquals(3L, buf.reorderedPackets)
        assertEquals(0L, buf.gapFlushes)
    }

    @Test
    fun `partial gap arrival keeps remaining buffered packets aligned`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(100, dummy(100), 100, 0L, emit)
        // 103 arrives first while both 101 and 102 are still in flight.
        buf.push(103, dummy(103), 103, 10_000_000L, emit)
        // 101 arrives: emits 101, but 102 is still missing so 103 stays buffered.
        buf.push(101, dummy(101), 101, 20_000_000L, emit)
        assertEquals(listOf(100, 101), emitted)
        assertTrue(buf.hasPending())

        // 102 arrives: emits 102 and immediately drains buffered 103.
        buf.push(102, dummy(102), 102, 30_000_000L, emit)
        assertEquals(listOf(100, 101, 102, 103), emitted)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `duplicates and late arrivals after emission are dropped`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(10, dummy(10), 10, 0L, emit)
        buf.push(11, dummy(11), 11, 10_000_000L, emit)
        buf.push(11, dummy(11), 11, 12_000_000L, emit) // duplicate
        buf.push(10, dummy(10), 10, 15_000_000L, emit) // late duplicate
        assertEquals(listOf(10, 11), emitted)
        assertEquals(2L, buf.duplicatesDropped)
    }

    @Test
    fun `16-bit sequence wraparound reorders cleanly`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(65534, dummy(65534), 1, 0L, emit)
        buf.push(1, dummy(1), 4, 10_000_000L, emit)
        buf.push(0, dummy(0), 3, 15_000_000L, emit)
        buf.push(65535, dummy(65535), 2, 20_000_000L, emit)
        assertEquals(listOf(1, 2, 3, 4), emitted)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `genuine packet loss flushes all contiguous successors after hold timeout`() {
        val buf = RtpAudioReorderBuffer(holdTimeoutNs = 100_000_000L)
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(50, dummy(50), 50, 0L, emit)
        // Packet 51 is truly lost; 52, 53, 54 arrive.
        buf.push(52, dummy(52), 52, 20_000_000L, emit)
        buf.push(53, dummy(53), 53, 40_000_000L, emit)
        buf.push(54, dummy(54), 54, 60_000_000L, emit)
        assertEquals(listOf(50), emitted)

        // Before timeout: still waiting.
        buf.drainExpired(110_000_000L, emit)
        assertEquals(listOf(50), emitted)

        // Past 100 ms timeout: advances past missing 51 and emits 52, 53, 54 without dropping any.
        buf.drainExpired(125_000_000L, emit)
        assertEquals(listOf(50, 52, 53, 54), emitted)
        assertFalse(buf.hasPending())
        assertEquals(1L, buf.gapFlushes)
    }

    @Test
    fun `maxSpan overflow advances past missing packet cleanly`() {
        val buf = RtpAudioReorderBuffer(maxSpan = 4)
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(1, dummy(1), 1, 0L, emit)
        // Packet 2 is lost; 3..6 arrive (delta for 6 is 4 == maxSpan).
        buf.push(3, dummy(3), 3, 10_000_000L, emit)
        buf.push(4, dummy(4), 4, 20_000_000L, emit)
        buf.push(6, dummy(6), 6, 30_000_000L, emit)
        assertEquals(listOf(1), emitted)

        // Packet 7 arrives (delta 5 > maxSpan 4): advances past missing 2, emits 3 & 4, keeps 6 & 7.
        buf.push(7, dummy(7), 7, 40_000_000L, emit)
        assertEquals(listOf(1, 3, 4), emitted)
        assertTrue(buf.hasPending())

        // Packet 5 arrives -> drains 5, 6, 7.
        buf.push(5, dummy(5), 5, 50_000_000L, emit)
        assertEquals(listOf(1, 3, 4, 5, 6, 7), emitted)
        assertFalse(buf.hasPending())
    }
}
