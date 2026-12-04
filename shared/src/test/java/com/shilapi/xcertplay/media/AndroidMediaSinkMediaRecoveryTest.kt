package com.shilapi.xcertplay.media

import android.media.AudioTrack
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, shadows = [AndroidMediaSinkMediaRecoveryTest.StallingTrack::class])
class AndroidMediaSinkMediaRecoveryTest {
    @Test fun fixedRateMusicStartsThroughTheNativeLargeBuffer() {
        val ready = CountDownLatch(1)
        val started = CountDownLatch(1)
        Renderer { if (it.startsWith("Audio: ready ")) ready.countDown() }.use { renderer ->
            renderer.call("start")
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val track = renderer.track()
            val output = shadow(track)
            assertEquals(72_000, track.bufferSizeInFrames)
            assertEquals(48_000, track.sampleRate)
            assertEquals(START_BYTES, renderer.get("startThresholdBytes"))
            assertNull(renderer.get("clockTrim"))
            assertTrue(renderer.reports.any { "bufferMs=1500 startMs=1000" in it && "clockTrim=off" in it })
            output.onPlay = { started.countDown() }

            renderer.call("submit", ByteArray(12 + START_BYTES), 0)

            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(START_BYTES, output.writtenBytes)
            assertEquals(setOf("carplay-audio"), output.writeThreads)
            assertFalse(Thread.getAllStackTraces().keys.any { it.name == "carplay-audio-pacer" })
        }
    }

    @Test fun unchangedPlaybackHeadRebuildsOnlyAfterTwoAndAHalfSeconds() {
        Renderer().use { renderer ->
            val oldTrack = renderer.startPlayback()
            val old = shadow(oldTrack)
            for (now in 500_000_000L..2_500_000_000L step 500_000_000L) {
                assertNull(renderer.watch(oldTrack, now))
                assertSame(oldTrack, renderer.track())
            }

            val replacement = renderer.watch(oldTrack, 3_000_000_000L)
            assertNotNull(replacement)
            assertSame(replacement, renderer.track())
            assertEquals(RELEASED_PLAYING_TRACK, old.lifecycle)
            assertEquals(1, renderer.reports.count { it == REBUILD_REPORT })
            assertReset(renderer, START_BYTES)
        }
    }

    @Test fun partialAndFailedWritesContinueOnTheReplacementTrack() {
        for (firstWrite in listOf(128, AudioTrack.ERROR_DEAD_OBJECT)) {
            Renderer().use { renderer ->
                val oldTrack = renderer.startPlayback()
                val old = shadow(oldTrack)
                renderer.armStallForNextWrite(oldTrack)
                val build = renderer.builder()
                renderer.set("buildMediaTrack", {
                    build().also { replacement ->
                        val output = shadow(replacement)
                        output.capacityFrames = 12_000
                        output.onWrite = { size ->
                            assertSame(replacement, renderer.track())
                            assertReset(renderer, 12_000 * 4 - 2048, fadeApplied = true)
                            size
                        }
                    }
                })
                old.onWrite = { firstWrite }

                renderer.call("writePcm", ByteArray(1024), 0, 1024)

                assertNotSame(oldTrack, renderer.track())
                assertEquals(RELEASED_PLAYING_TRACK, old.lifecycle)
                val transferred = 1024 - firstWrite.coerceAtLeast(0)
                assertEquals(transferred, shadow(renderer.track()).writtenBytes)
                assertEquals(transferred, renderer.get("prebufferBytes"))
                assertEquals(transferred / 4L, renderer.get("totalWrittenFrames"))
            }
        }
    }

    @Test fun invalidReplacementIsReleasedBeforeRestartingTheOriginalTrack() {
        Renderer().use { renderer ->
            val track = renderer.startPlayback()
            val build = renderer.builder()
            lateinit var invalid: AudioTrack
            renderer.set("buildMediaTrack", {
                build().also {
                    invalid = it
                    shadow(it).capacityFrames = 0
                }
            })
            renderer.armStallForNextWrite(track)
            shadow(track).onWrite = { AudioTrack.ERROR_DEAD_OBJECT }

            renderer.call("writePcm", ByteArray(1024), 0, 1024)

            assertSame(track, renderer.track())
            assertEquals(listOf("release"), shadow(invalid).lifecycle)
            assertEquals(listOf("play", "pause", "play"), shadow(track).lifecycle)
            assertTrue(renderer.reports.any { it.startsWith("Audio: media track rebuild failed; restarting existing track") })
        }
    }

    @Test fun closeDuringRebuildReleasesTheCandidateWithoutPublishingIt() {
        Renderer().use { renderer ->
            val track = renderer.startPlayback()
            val readyToClose = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val build = renderer.builder()
            lateinit var candidate: AudioTrack
            renderer.set("buildMediaTrack", {
                build().also {
                    candidate = it
                    readyToClose.countDown()
                    check(closed.await(5, TimeUnit.SECONDS))
                }
            })
            assertNull(renderer.watch(track, 1_000_000_000L))
            val rebuild = FutureTask { renderer.watch(track, 3_500_000_000L, writeStarted = 1_000_000_000L) }
            Thread(rebuild, "media-recovery-test").apply { isDaemon = true }.start()
            try {
                assertTrue(readyToClose.await(5, TimeUnit.SECONDS))
                renderer.close()
            } finally {
                closed.countDown()
            }

            assertNull(rebuild.get(5, TimeUnit.SECONDS))
            assertNull(renderer.get("track"))
            assertEquals(listOf("release"), shadow(candidate).lifecycle)
            assertEquals(1, shadow(track).lifecycle.count { it == "release" })
        }
    }

    private fun assertReset(renderer: Renderer, threshold: Int, fadeApplied: Boolean = false) {
        assertEquals(0L, renderer.get("totalWrittenFrames"))
        assertNull(renderer.get("lastPlaybackHeadFrames"))
        assertEquals(false, renderer.get("playbackStarted"))
        assertEquals(0, renderer.get("prebufferBytes"))
        assertEquals(fadeApplied, renderer.get("fadeApplied"))
        assertEquals(0L, renderer.get("stallSinceNs"))
        assertEquals(0, renderer.get("underrunsAtPlaybackStart"))
        assertEquals(0, renderer.get("headAtPlaybackStart"))
        assertEquals(threshold, renderer.get("startThresholdBytes"))
        assertEquals(0L, (renderer.get("bufferProgress") as AudioBufferProgress).queuedBytes(0))
    }

    private class Renderer(report: (String) -> Unit = {}) : Closeable {
        val reports = CopyOnWriteArrayList<String>()
        private val renderer = audioRendererFixture(AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96, "media"), 1000,
            report = { reports += it; report(it) }) as Closeable
        private val type = renderer.javaClass

        init {
            set("mediaClockTrimEnabled", false)
        }

        private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun get(name: String) = field(name).get(renderer)
        fun set(name: String, value: Any) = field(name).set(renderer, value)
        fun call(name: String, vararg args: Any): Any? = type.declaredMethods
            .single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(renderer, *args)
        fun track() = get("track") as AudioTrack

        @Suppress("UNCHECKED_CAST")
        fun builder() = get("buildMediaTrack") as () -> AudioTrack

        fun startPlayback(): AudioTrack {
            call("createTrack")
            call("writePcm", ByteArray(START_BYTES), 0, START_BYTES)
            val track = track()
            shadow(track).head = 10_000
            set("lastPlaybackHeadFrames", 10_000L)
            set("underrunsAtPlaybackStart", 3)
            set("headAtPlaybackStart", 100)
            return track
        }

        fun watch(track: AudioTrack, now: Long, writeStarted: Long = now) =
            call("watchMediaTrack", track, now, track.playbackHeadPosition, writeStarted)

        fun armStallForNextWrite(track: AudioTrack) {
            val now = System.nanoTime()
            assertNull(watch(track, now))
            set("stallSinceNs", now - 2_500_000_000L)
        }

        override fun close() {
            renderer.close()
            val worker = get("thread") as Thread
            worker.join(5000)
            assertFalse(worker.isAlive)
        }
    }

    @Implements(AudioTrack::class)
    class StallingTrack {
        @RealObject lateinit var track: AudioTrack
        val lifecycle = mutableListOf<String>()
        val writeThreads = mutableSetOf<String>()
        var head = 0
        var writtenBytes = 0
        var capacityFrames: Int? = null
        var onWrite: (Int) -> Int = { it }
        var onPlay: () -> Unit = {}
        private var playState = AudioTrack.PLAYSTATE_STOPPED

        @Implementation fun getPlaybackHeadPosition() = head
        @Implementation fun getBufferSizeInFrames(): Int = capacityFrames
            ?: ReflectionHelpers.getField<Int>(track, "mNativeBufferSizeInFrames")
        @Implementation fun getPlayState() = playState
        @Implementation fun getUnderrunCount() = 0
        @Implementation fun play() {
            playState = AudioTrack.PLAYSTATE_PLAYING
            lifecycle += "play"
            onPlay()
        }
        @Implementation fun pause() {
            playState = AudioTrack.PLAYSTATE_PAUSED
            lifecycle += "pause"
        }
        @Implementation fun stop() {
            playState = AudioTrack.PLAYSTATE_STOPPED
            lifecycle += "stop"
        }
        @Implementation fun flush() { lifecycle += "flush" }
        @Implementation fun release() { lifecycle += "release" }
        @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
            assertEquals(AudioTrack.WRITE_BLOCKING, mode)
            assertFalse("write to released track", "release" in lifecycle)
            writeThreads += Thread.currentThread().name
            val count = onWrite(size)
            writtenBytes += count.coerceAtLeast(0)
            return count
        }

        companion object {
            @JvmStatic @Implementation
            fun getMinBufferSize(sampleRate: Int, channelMask: Int, encoding: Int) = 4096
        }
    }

    private companion object {
        const val START_BYTES = 48_000 * 4
        const val REBUILD_REPORT = "Audio: media track stall detected; rebuilding track"
        val RELEASED_PLAYING_TRACK = listOf("play", "pause", "flush", "stop", "release")
        fun shadow(track: AudioTrack): StallingTrack = Shadow.extract(track)
    }
}
