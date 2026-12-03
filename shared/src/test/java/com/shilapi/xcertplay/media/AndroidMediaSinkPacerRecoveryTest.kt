package com.shilapi.xcertplay.media

import android.media.AudioTrack
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, shadows = [AndroidMediaSinkPacerRecoveryTest.StallingTrack::class])
class AndroidMediaSinkPacerRecoveryTest {
    @Test fun frozenHeadWithLessThanOneBlockOfEstimatedSpaceStillWritesAndRecovers() {
        verifyRecovery(queuedFrames = 11_520, firstWrite = 3_200)
    }

    @Test fun repeatedZeroWritesWithNoEstimatedQueueStillTriggerRecovery() {
        verifyRecovery(queuedFrames = 0, firstWrite = 0)
    }

    private fun verifyRecovery(queuedFrames: Int, firstWrite: Int) {
        val reports = mutableListOf<String>()
        var now = 0L
        var rebuiltAt = 0L
        val renderer = audioRendererFixture(AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96, "media"), 500,
            report = {
                reports += it
                if (it == REBUILD_REPORT) rebuiltAt = now
            }) as Closeable
        val type = renderer.javaClass
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun track() = field("track").get(renderer) as AudioTrack
        renderer.use {
            field("mediaClockTrimEnabled").setBoolean(renderer, false)
            type.getDeclaredMethod("createTrack").apply { isAccessible = true }.invoke(renderer)
            val oldTrack = track()
            val old = Shadow.extract<StallingTrack>(oldTrack)
            old.head = 1_082_880
            oldTrack.play()
            field("playbackStarted").setBoolean(renderer, true)
            (field("bufferProgress").get(renderer) as AudioBufferProgress).written((old.head + queuedFrames) * 4)
            val pacer = field("pcmPacer").get(renderer) as Kx11SmoothPcmPacer
            val pcm = ByteArray(96_000 * 4)
            pacer.offer(pcm, 0, pcm.size, now)

            val clock = {
                now += POLL_NS
                check(now < 5_000_000_000L) { "Timed out waiting for the stalled track to be replaced" }
                now
            }
            val attempts = mutableListOf<Int>()
            old.onWrite = { size ->
                attempts += size
                if (attempts.size == 1) firstWrite else 0
            }
            old.onRelease = {
                val replacement = track()
                assertNotSame(oldTrack, replacement)
                val new = Shadow.extract<StallingTrack>(replacement)
                new.onWrite = { size ->
                    if (new.playing) {
                        new.head += size / 4
                        field("running").setBoolean(renderer, false)
                        size
                    } else {
                        val count = minOf(size, TRACK_FRAMES * 4 - new.writtenBytes)
                        new.writtenBytes += count
                        count
                    }
                }
            }

            type.getDeclaredMethod("paceTrack", AudioTrack::class.java, Kx11SmoothPcmPacer::class.java, Function0::class.java)
                .apply { isAccessible = true }.invoke(renderer, oldTrack, pacer, clock)

            assertEquals(pacer.blockBytes, attempts.first())
            assertEquals(pacer.blockBytes - firstWrite, attempts[1])
            assertEquals(listOf("play", "pause", "flush", "stop", "release"), old.lifecycle)
            val new = Shadow.extract<StallingTrack>(track())
            assertEquals(listOf("play"), new.lifecycle)
            assertEquals(TRACK_FRAMES * 4, new.writtenBytes)
            assertTrue(new.head > 0)
            assertEquals(1, reports.count { it == REBUILD_REPORT })
            val firstDemandAt = if (queuedFrames > 0) POLL_NS else 2 * POLL_NS
            assertEquals(2_500_000_000L, rebuiltAt - firstDemandAt)
        }
    }

    @Implements(AudioTrack::class)
    class StallingTrack {
        val lifecycle = mutableListOf<String>()
        var playing = false
        var head = 0
        var writtenBytes = 0
        var onWrite: (Int) -> Int = { error("Unexpected write") }
        var onRelease: () -> Unit = {}

        @Implementation fun getPlaybackHeadPosition() = head
        @Implementation fun getBufferSizeInFrames() = TRACK_FRAMES
        @Implementation fun getUnderrunCount() = 0
        @Implementation fun play() { playing = true; lifecycle += "play" }
        @Implementation fun pause() { playing = false; lifecycle += "pause" }
        @Implementation fun flush() { lifecycle += "flush" }
        @Implementation fun stop() { lifecycle += "stop" }
        @Implementation fun release() { lifecycle += "release"; onRelease() }
        @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
            assertEquals(AudioTrack.WRITE_NON_BLOCKING, mode)
            return onWrite(size)
        }

        companion object {
            @JvmStatic @Implementation
            fun getMinBufferSize(sampleRate: Int, channelMask: Int, encoding: Int) = TRACK_FRAMES
        }
    }

    private companion object {
        const val TRACK_FRAMES = 12_320
        const val POLL_NS = 50_000_000L
        const val REBUILD_REPORT = "Audio: media track stall detected; rebuilding paced track"
    }
}
