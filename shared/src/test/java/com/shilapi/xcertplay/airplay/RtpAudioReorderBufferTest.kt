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
    fun `single packet at maxSpan plus one does not prematurely skip expected packet`() {
        val buf = RtpAudioReorderBuffer(maxSpan = 32)
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(10, dummy(10), 10, 0L, emit)
        buf.push(12, dummy(12), 12, 10_000_000L, emit)
        // Packet 44 is delta=33 (maxSpan + 1) relative to expected 11: must NOT force-flush 12.
        buf.push(44, dummy(44), 44, 20_000_000L, emit)
        assertEquals(listOf(10), emitted)
        assertTrue(buf.hasPending())

        // Expected 11 arrives within hold timeout -> 11 and buffered 12 emit cleanly without loss.
        buf.push(11, dummy(11), 11, 30_000_000L, emit)
        assertEquals(listOf(10, 11, 12), emitted)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `two consecutive packets past maxSpan confirm advance cleanly`() {
        val buf = RtpAudioReorderBuffer(maxSpan = 4)
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(1, dummy(1), 1, 0L, emit)
        buf.push(3, dummy(3), 3, 10_000_000L, emit)
        // Single packet 7 (delta 5 > maxSpan 4) is held as candidate, not flushing yet.
        buf.push(7, dummy(7), 7, 20_000_000L, emit)
        assertEquals(listOf(1), emitted)
        // Consecutive packet 8 confirms the new epoch and emits 7, 8 cleanly.
        buf.push(8, dummy(8), 8, 30_000_000L, emit)
        assertEquals(listOf(1, 7, 8), emitted)
        assertEquals(1L, buf.resyncCount)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `single wildly out-of-range packet does not resync or corrupt active stream`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(100, dummy(100), 100, 0L, emit)
        buf.push(102, dummy(102), 102, 10_000_000L, emit)
        // Single stray packet far outside maxJump (256) must NOT flush pending or resync.
        buf.push(20_000, dummy(20_000), 20_000, 15_000_000L, emit)
        assertEquals(listOf(100), emitted)
        assertEquals(0L, buf.resyncCount)
        assertTrue(buf.hasPending())

        // Normal missing packet 101 arrives -> stream continues seamlessly without 20_000.
        buf.push(101, dummy(101), 101, 20_000_000L, emit)
        assertEquals(listOf(100, 101, 102), emitted)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `two consecutive packets in a new epoch resync cleanly and discard stale pending`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(100, dummy(100), 100, 0L, emit)
        buf.push(102, dummy(102), 102, 10_000_000L, emit) // stale old-epoch pending packet
        // Sender restarts sequence space at 5000, 5001.
        buf.push(5000, dummy(5000), 5000, 20_000_000L, emit)
        assertEquals(listOf(100), emitted)
        buf.push(5001, dummy(5001), 5001, 30_000_000L, emit)
        // Old pending 102 is discarded instead of splicing epochs; new epoch emits 5000, 5001.
        assertEquals(listOf(100, 5000, 5001), emitted)
        assertEquals(1L, buf.resyncCount)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `nextDeadlineNs tracks exact earliest hold deadline`() {
        val buf = RtpAudioReorderBuffer()
        val emit: (ByteArray, Int) -> Unit = { _, _ -> }

        buf.push(10, dummy(10), 10, 1_000_000L, emit)
        assertEquals(null, buf.nextDeadlineNs())

        buf.push(12, dummy(12), 12, 50_000_000L, emit)
        assertEquals(300_000_000L, buf.nextDeadlineNs())

        buf.push(11, dummy(11), 11, 60_000_000L, emit)
        assertEquals(null, buf.nextDeadlineNs())
    }

    @Test
    fun `overdue predecessor arriving after holdTimeoutNs is dropped instead of replayed`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(10, dummy(10), 10, 0L, emit)
        buf.push(12, dummy(12), 12, 1_000_000L, emit)
        buf.drainExpired(250_999_999L, emit)
        assertEquals(listOf(10), emitted)
        buf.push(11, dummy(11), 11, 251_000_000L, emit)
        assertEquals(listOf(10, 12), emitted)
        assertEquals(1L, buf.gapFlushes)
        assertEquals(1L, buf.duplicatesDropped)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `ten successors held across 200 ms are emitted in order`() {
        val buf = RtpAudioReorderBuffer()
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(100, dummy(100), 100, 0L, emit)
        for (seq in 102..111) buf.push(seq, dummy(seq), seq, (seq - 101) * 20_000_000L, emit)
        buf.drainExpired(220_000_000L, emit)
        assertEquals(listOf(100), emitted)
        buf.push(101, dummy(101), 101, 220_000_000L, emit)
        assertEquals((100..111).toList(), emitted)
        assertEquals(0L, buf.gapFlushes)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `single jump between maxSpan and maxJump does not force-skip active stream`() {
        val buf = RtpAudioReorderBuffer(maxSpan = 32, maxJump = 256)
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(10, dummy(10), 10, 0L, emit)
        // Single stray packet at delta=89 (maxSpan < delta <= maxJump) must not skip expected 11.
        buf.push(100, dummy(100), 100, 10_000_000L, emit)
        buf.push(11, dummy(11), 11, 20_000_000L, emit)
        assertEquals(listOf(10, 11), emitted)
        assertEquals(0L, buf.resyncCount)
        assertFalse(buf.hasPending())
    }

    @Test
    fun `expired resync candidate beyond TTL does not trigger resync`() {
        val buf = RtpAudioReorderBuffer(resyncCandidateTtlNs = 500_000_000L)
        val emitted = mutableListOf<Int>()
        val emit: (ByteArray, Int) -> Unit = { _, sample -> emitted += sample }

        buf.push(10, dummy(10), 10, 0L, emit)
        buf.push(5000, dummy(5000), 5000, 10_000_000L, emit)
        // 5001 arrives 600 ms later (beyond 500 ms TTL) -> treated as a new unconfirmed candidate, not resync.
        buf.push(5001, dummy(5001), 5001, 610_000_000L, emit)
        assertEquals(listOf(10), emitted)
        assertEquals(0L, buf.resyncCount)
    }
}
