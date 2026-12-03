package com.shilapi.xcertplay.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Kx11SmoothPcmPacerTest {
    @Test fun ringWrapsAndKeepsTheNewestWholeFramesOnOverflow() {
        val ring = PcmRingBuffer(capacityFrames = 5, frameBytes = 2)
        val output = ByteArray(10)
        val first = pcm(4) { it + 1 }
        assertEquals(0, ring.write(first, 0, 4))
        ring.read(output, 3)
        assertArrayEquals(pcm(3) { it + 1 }, output.copyOf(6))
        val next = pcm(5) { it + 5 }
        assertEquals(1, ring.write(next, 0, 5))
        ring.read(output, 5)
        assertArrayEquals(next, output)

        assertEquals(0, ring.write(first, 0, 2))
        val oversized = pcm(9) { it + 10 }
        assertEquals(5, ring.write(oversized, 2, 8))
        ring.read(output, 5)
        assertArrayEquals(oversized.copyOfRange(8, 18), output)
        assertEquals(0, ring.frames)
    }

    @Test fun firstSteadyBlockNeedsNoTrimAfterTheTrackIsPrimed() {
        val pacer = Kx11SmoothPcmPacer(48_000, 2, 500, TRACK_FRAMES)
        val pcm = ByteArray(24_000 * 4)
        val block = ByteArray(pacer.blockBytes)
        assertEquals(24_000, pacer.startFrames)
        assertEquals(16_320, pacer.ringTargetFrames)
        pacer.offer(pcm, 0, pcm.size - 4, 0L)
        assertFalse(pacer.readBlock(block, 0L, TAIL_NS, inputIdle = false, priming = true))
        pacer.offer(pcm, 0, 4, 0L)
        repeat(8) { assertTrue(pacer.readBlock(block, 0L, TAIL_NS, inputIdle = false, priming = true)) }

        assertEquals(pacer.ringTargetFrames, pacer.bufferedFrames)
        val before = pacer.trimFrames
        assertTrue(pacer.readBlock(block, BLOCK_NS, TAIL_NS, inputIdle = false))
        assertEquals(0L, pacer.trimFrames - before)
        assertEquals(pacer.ringTargetFrames - pacer.blockFrames, pacer.bufferedFrames)
    }

    @Test fun burstStartsAtWatermarkAndProducesUniformTwentyMillisecondBlocks() {
        val pacer = Kx11SmoothPcmPacer(48_000, 2, 500, TRACK_FRAMES)
        val burst = ByteArray(19_200 * 4)
        val block = ByteArray(pacer.blockBytes)
        fun offerBurst(now: Long) {
            repeat(18) { packet ->
                val start = 19_200 * packet / 18 * 4
                val end = 19_200 * (packet + 1) / 18 * 4
                pacer.offer(burst, start, end - start, now)
            }
        }
        assertEquals(960, pacer.blockFrames)
        offerBurst(0L)
        assertFalse(pacer.readBlock(block, BURST_NS - 1, TAIL_NS, inputIdle = true))
        offerBurst(BURST_NS)
        // Prime the 160 ms hardware capacity before starting, then follow its playback clock.
        repeat(8) { assertTrue(pacer.readBlock(block, BURST_NS, TAIL_NS, inputIdle = false, priming = true)) }
        for (step in 1..160) {
            val now = BURST_NS + step * BLOCK_NS
            // One 400 ms burst is released 200 ms late, then the sender returns to cadence.
            if (now == 1_000_000_000L || (now % BURST_NS == 0L && now != 800_000_000L)) offerBurst(now)
            assertTrue(pacer.readBlock(block, now, TAIL_NS, inputIdle = false))
            assertTrue(pacer.bufferedFrames < pacer.startFrames * 2)
        }
        assertEquals(0L, pacer.underruns)
        assertEquals(0L, pacer.droppedFrames)
        assertEquals(0L, pacer.trimFrames)
    }

    @Test fun absorbsFiftyTwoHzFasterSenderForTwoMinutes() = simulateDrift(52)

    @Test fun absorbsFiftyTwoHzSlowerSenderForTwoMinutes() = simulateDrift(-52)

    private fun simulateDrift(drift: Int) {
        val deviceRate = 48_077
        val senderRate = deviceRate + drift
        val pacer = Kx11SmoothPcmPacer(48_000, 2, 500, TRACK_FRAMES)
        val pcm = ByteArray(40_000 * 4)
        val block = ByteArray(pacer.blockBytes)
        val initialFrames = pacer.startFrames + deviceRate / 5
        pacer.offer(pcm, 0, initialFrames * 4, 0L)
        repeat(8) { assertTrue(pacer.readBlock(block, 0L, TAIL_NS, inputIdle = false, priming = true)) }
        var burst = 0L
        var firstWatermark = 0L
        var lastWatermark = 0L
        val blocks = 120 * deviceRate / pacer.blockFrames
        repeat(blocks) { index ->
            val now = index.toLong() * pacer.blockFrames * 1_000_000_000L / deviceRate
            while ((burst + 1) * BURST_NS <= now) {
                val frames = (((burst + 1) * senderRate * 2 / 5) - (burst * senderRate * 2 / 5)).toInt()
                burst++
                pacer.offer(pcm, 0, frames * 4, burst * BURST_NS)
            }
            assertTrue("drift=$drift block=$index", pacer.readBlock(block, now, TAIL_NS, inputIdle = false))
            val water = pacer.bufferedFrames
            assertTrue("drift=$drift block=$index water=$water", water in 1_000..35_000)
            if (index in blocks - 1000 until blocks - 500) firstWatermark += water
            if (index >= blocks - 500) lastWatermark += water
        }
        assertTrue("drift=$drift trim=${pacer.trimFrames}", pacer.trimFrames * drift > 0L)
        assertTrue("drift=$drift watermarkChange=${(lastWatermark - firstWatermark) / 500}",
            abs(lastWatermark - firstWatermark) / 500 < 960)
        assertEquals(0L, pacer.underruns)
        assertEquals(0L, pacer.droppedFrames)
    }

    @Test fun underrunFinishesAtSilenceThenWaitsAndFadesInAtWatermark() {
        val pacer = Kx11SmoothPcmPacer(48_000, 1, 300, TRACK_FRAMES)
        assertEquals(12_480, pacer.ringTargetFrames)
        assertEquals(20_160, pacer.startFrames)
        val tone = pcm(pacer.startFrames + 480) { 12_000 }
        val block = ByteArray(pacer.blockBytes)
        pacer.offer(tone, 0, tone.size, 0L)
        repeat(8) { assertTrue(pacer.readBlock(block, 0L, TAIL_NS, inputIdle = false, priming = true)) }
        repeat(13) { assertTrue(pacer.readBlock(block, it * BLOCK_NS, TAIL_NS, inputIdle = false)) }
        assertTrue(pacer.readBlock(block, 13 * BLOCK_NS, TAIL_NS, inputIdle = false))
        assertEquals(12_000, block.sample(240))
        assertEquals(0, block.sample(479))
        assertTrue(block.copyOfRange(480 * 2, block.size).all { it == 0.toByte() })
        assertTrue((241..479).all { block.sample(it - 1) - block.sample(it) in 50..51 })
        assertEquals(1L, pacer.underruns)
        assertTrue(pacer.rebuffering)

        pacer.offer(tone, 0, pacer.startFrames * 2 - 2, 400_000_000L)
        assertFalse(pacer.readBlock(block, 400_000_000L, TAIL_NS, inputIdle = false))
        pacer.offer(tone, 0, 2, 440_000_000L)
        assertTrue(pacer.readBlock(block, 440_000_000L, TAIL_NS, inputIdle = false))
        assertEquals(0, block.sample(0))
        assertEquals(12_000, block.sample(239))
        assertFalse(pacer.rebuffering)
    }

    @Test fun exactBlockBoundaryUnderrunRampsFromTheLastPlayedSample() {
        val pacer = Kx11SmoothPcmPacer(48_000, 1, 500, TRACK_FRAMES)
        val tone = pcm(pacer.startFrames) { -12_000 }
        val block = ByteArray(pacer.blockBytes)
        pacer.offer(tone, 0, tone.size, 0L)
        repeat(8) { assertTrue(pacer.readBlock(block, 0L, TAIL_NS, inputIdle = false, priming = true)) }
        repeat(17) { assertTrue(pacer.readBlock(block, it * BLOCK_NS, TAIL_NS, inputIdle = false)) }
        assertEquals(-12_000, block.sample(959))
        assertTrue(pacer.readBlock(block, 17 * BLOCK_NS, TAIL_NS, inputIdle = false))
        assertEquals(-12_000, block.sample(0))
        assertEquals(0, block.sample(239))
        assertEquals(1L, pacer.underruns)
    }

    @Test fun restartTrimsTwoSecondsOfBacklogAndFadesInTheNewestPcm() {
        val pacer = Kx11SmoothPcmPacer(48_000, 1, 500, 12_320)
        val block = ByteArray(pacer.blockBytes)
        val tone = pcm(96_000) { if (it < 96_000 - pacer.startFrames) -12_000 else 12_000 }
        pacer.offer(tone, 0, tone.size, 0L)
        assertTrue(pacer.readBlock(block, 0L, TAIL_NS, inputIdle = false, priming = true))
        assertFalse(pacer.rebuffering)
        pacer.offer(tone, tone.size - block.size, block.size, BLOCK_NS)
        pacer.trimForRestart()

        assertEquals(pacer.startFrames, pacer.bufferedFrames)
        assertEquals(96_000L - pacer.startFrames, pacer.trimFrames)
        assertTrue(pacer.rebuffering)
        assertTrue(pacer.readBlock(block, BLOCK_NS, TAIL_NS, inputIdle = false, priming = true))
        assertEquals(0, block.sample(0))
        assertTrue((1..239).all { block.sample(it) - block.sample(it - 1) in 50..51 })
        assertEquals(12_000, block.sample(239))
        assertEquals(12_000, block.sample(pacer.blockFrames - 1))
        assertFalse(pacer.rebuffering)
    }

    @Test fun onlyIdleTailsMayStartBelowWatermarkAndOverflowIsCountedInFrames() {
        val pacer = Kx11SmoothPcmPacer(48_000, 2, 500, TRACK_FRAMES)
        val block = ByteArray(pacer.blockBytes)
        pacer.offer(block, 0, block.size, 0L)
        assertFalse(pacer.readBlock(block, TAIL_NS - 1, TAIL_NS, inputIdle = true, priming = true))
        assertFalse(pacer.readBlock(block, TAIL_NS, TAIL_NS, inputIdle = false, priming = true))
        assertTrue(pacer.readBlock(block, TAIL_NS, TAIL_NS, inputIdle = true, priming = true))
        val oversized = ByteArray(96_071 * 4)
        pacer.offer(oversized, 0, oversized.size, TAIL_NS)
        assertEquals(96_000, pacer.bufferedFrames)
        assertEquals(71L, pacer.droppedFrames)
    }

    @Test fun clockCorrectionUsesSlowDeadbandAndBoundsBothDirections() {
        val clock = SoftClockResampler(48_000, 960, 24_000, 2)
        repeat(20) { assertEquals(0, clock.adjustment(34_000)) }
        clock.reset()
        repeat(1000) { assertEquals(0, clock.adjustment(26_880)) }
        for (direction in listOf(-1, 1)) {
            clock.reset()
            var correction = 0
            repeat(500) {
                correction = clock.adjustment(24_000 + direction * 20_000)
                assertTrue(abs(correction) * 10_000 <= 960 * 45)
            }
            assertEquals(direction * 4, correction)
        }
        assertEquals(1, SoftClockResampler(16_000, 320, 8_000, 4).maxAdjustment)
    }

    @Test fun resamplingKeepsStereoAlignedAndCreatesNoSpliceAtBlockSeams() {
        val clock = SoftClockResampler(48_000, 960, 24_000, 4)
        for (adjustment in -4..4) {
            val consumed = 960 + adjustment
            val input = pcm(consumed * 2) { if (it % 2 == 0) 10 * (it / 2) else -10 * (it / 2) }
            val output = ByteArray(960 * 4)
            clock.render(input, consumed, output)
            for (frame in 1 until 960) {
                val left = output.sample(frame * 2)
                assertEquals(-left, output.sample(frame * 2 + 1))
                assertTrue(left - output.sample((frame - 1) * 2) in 9..11)
            }
            assertEquals(0, output.sample(0))
            assertEquals(10, 10 * consumed - output.sample(959 * 2))
        }
    }

    private fun pcm(samples: Int, value: (Int) -> Int) = ByteArray(samples * 2).apply {
        for (index in 0 until samples) {
            val sample = value(index)
            this[index * 2] = sample.toByte()
            this[index * 2 + 1] = (sample shr 8).toByte()
        }
    }

    private fun ByteArray.sample(index: Int) = (this[index * 2].toInt() and 0xff) or (this[index * 2 + 1].toInt() shl 8)

    private companion object {
        const val TRACK_FRAMES = 7_680
        const val BLOCK_NS = 20_000_000L
        const val BURST_NS = 400_000_000L
        const val TAIL_NS = 500_000_000L
    }
}
