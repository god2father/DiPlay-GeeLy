package com.shilapi.xcertplay.media

/** Single decoder producer and single playback consumer. No device I/O under the buffer lock. */
internal class Kx11SmoothPcmPacer(sampleRate: Int, channels: Int, targetMillis: Int, trackFrames: Int) {
    private val frameBytes = channels * 2
    val blockFrames = sampleRate / 50
    val blockBytes = blockFrames * frameBytes
    private val targetFrames = sampleRate * targetMillis / 1000
    val ringTargetFrames = maxOf(sampleRate * 260 / 1000, targetFrames - trackFrames)
    val startFrames = maxOf(targetFrames, ringTargetFrames + trackFrames)
    private val fadeFrames = sampleRate / 200
    private val ring = PcmRingBuffer(sampleRate * 2, frameBytes)
    private val clock = SoftClockResampler(sampleRate, blockFrames, ringTargetFrames, frameBytes)
    private val source = ByteArray((blockFrames + clock.maxAdjustment) * frameBytes)
    private val lastFrame = ByteArray(frameBytes)
    private var lastOfferNs = 0L
    @Volatile var trimFrames = 0L
        private set
    @Volatile var underruns = 0L
        private set
    @Volatile var rebuffering = true
        private set
    private var overflowFrames = 0L

    @get:Synchronized val bufferedFrames: Int get() = ring.frames
    @get:Synchronized val droppedFrames: Long get() = overflowFrames

    @Synchronized
    fun offer(pcm: ByteArray, offset: Int, length: Int, nowNs: Long) {
        val frames = length / frameBytes
        if (frames == 0) return
        overflowFrames += ring.write(pcm, offset, frames)
        lastOfferNs = nowNs
    }

    /** Called by the playback consumer when it replaces a stalled AudioTrack. */
    @Synchronized
    fun trimForRestart() {
        val staleFrames = (ring.frames - startFrames).coerceAtLeast(0)
        ring.discard(staleFrames)
        trimFrames += staleFrames
        lastFrame.fill(0)
        rebuffering = true
    }

    /** Produces one complete PCM block, or waits for the start/recovery watermark. */
    fun readBlock(output: ByteArray, nowNs: Long, tailWaitNs: Long, inputIdle: Boolean, priming: Boolean = false): Boolean {
        val fadeIn = rebuffering
        val frames = synchronized(this) {
            val available = ring.frames
            val tailReady = inputIdle && nowNs - lastOfferNs >= tailWaitNs
            if (priming && available < blockFrames && !tailReady) return false
            if (fadeIn) {
                if (available == 0 || (available < startFrames && !tailReady)) return false
                clock.reset()
                rebuffering = false
            }
            val adjustment = if (priming) 0 else clock.adjustment(available)
            val inputFrames = blockFrames + adjustment
            if (available >= inputFrames) {
                ring.read(source, inputFrames)
                inputFrames
            } else {
                val tailFrames = minOf(available, blockFrames)
                ring.read(source, tailFrames)
                rebuffering = true
                underruns++
                tailFrames
            }
        }

        if (!rebuffering) {
            clock.render(source, frames, output)
            trimFrames += frames - blockFrames
        } else {
            source.copyInto(output, endIndex = frames * frameBytes)
            // If the last packet ended mid-fade, extend its last sample to finish the ramp.
            if (frames > 0) output.copyInto(lastFrame, 0, (frames - 1) * frameBytes, frames * frameBytes)
            for (frame in frames until fadeFrames) lastFrame.copyInto(output, frame * frameBytes)
            val fadeEnd = maxOf(frames, fadeFrames)
            fade(output, fadeEnd - fadeFrames, fadeFrames, fadeIn = false)
            output.fill(0, fadeEnd * frameBytes, blockBytes)
        }
        if (fadeIn) fade(output, 0, fadeFrames, fadeIn = true)
        output.copyInto(lastFrame, 0, blockBytes - frameBytes, blockBytes)
        return true
    }

    private fun fade(pcm: ByteArray, firstFrame: Int, frames: Int, fadeIn: Boolean) {
        for (frame in 0 until frames) {
            val gain = if (fadeIn) frame else frames - 1 - frame
            val offset = (firstFrame + frame) * frameBytes
            for (channel in 0 until frameBytes step 2) {
                val index = offset + channel
                pcm.putPcm16(index, pcm.pcm16(index) * gain / (frames - 1))
            }
        }
    }
}

/** A fixed S16LE frame ring. A write never waits for space and keeps the newest PCM. */
internal class PcmRingBuffer(private val capacityFrames: Int, private val frameBytes: Int) {
    private val bytes = ByteArray(capacityFrames * frameBytes)
    private var head = 0
    var frames = 0
        private set

    fun write(source: ByteArray, offset: Int, count: Int): Int {
        val retained = minOf(count, capacityFrames)
        val skipped = count - retained
        val evicted = (frames + retained - capacityFrames).coerceAtLeast(0)
        discard(evicted)
        val tail = (head + frames) % capacityFrames
        val start = offset + skipped * frameBytes
        val first = minOf(retained, capacityFrames - tail) * frameBytes
        source.copyInto(bytes, tail * frameBytes, start, start + first)
        source.copyInto(bytes, 0, start + first, start + retained * frameBytes)
        frames += retained
        return skipped + evicted
    }

    fun read(output: ByteArray, count: Int) {
        val first = minOf(count, capacityFrames - head) * frameBytes
        bytes.copyInto(output, 0, head * frameBytes, head * frameBytes + first)
        bytes.copyInto(output, first, 0, count * frameBytes - first)
        discard(count)
    }

    fun discard(count: Int) {
        head = (head + count) % capacityFrames
        frames -= count
    }
}

internal class SoftClockResampler(
    sampleRate: Int,
    private val blockFrames: Int,
    private val targetFrames: Int,
    private val frameBytes: Int,
) {
    val maxAdjustment = minOf(4, blockFrames * 45 / 10_000)
    private val deadZoneFrames = sampleRate * 60 / 1000
    private val alpha = 1.0 - Math.exp(-blockFrames.toDouble() / (sampleRate * 4.0))
    private var average = targetFrames.toDouble()
    private var fraction = 0.0

    fun reset() {
        average = targetFrames.toDouble()
        fraction = 0.0
    }

    fun adjustment(bufferedFrames: Int): Int {
        average += alpha * (bufferedFrames - average)
        val error = average - targetFrames
        val outside = when {
            error > deadZoneFrames -> error - deadZoneFrames
            error < -deadZoneFrames -> error + deadZoneFrames
            else -> {
                fraction = 0.0
                return 0
            }
        }
        // Spread fractional corrections across blocks, with one frame per extra 20 ms of error.
        val desired = (outside / blockFrames).coerceIn(-maxAdjustment.toDouble(), maxAdjustment.toDouble())
        val exact = desired + fraction
        val frames = exact.toInt()
        fraction = exact - frames
        return frames
    }

    fun render(input: ByteArray, inputFrames: Int, output: ByteArray) {
        if (inputFrames == blockFrames) {
            input.copyInto(output, endIndex = blockFrames * frameBytes)
            return
        }
        // Keep both endpoints exact so the following block starts at the next source frame.
        val denominator = blockFrames - 1
        for (frame in 0 until blockFrames) {
            val position = frame * (inputFrames - 1)
            val index = position / denominator * frameBytes
            val weight = position % denominator
            for (channel in 0 until frameBytes step 2) {
                val a = input.pcm16(index + channel)
                val value = if (weight == 0) a else {
                    val b = input.pcm16(index + frameBytes + channel)
                    a + (b - a) * weight / denominator
                }
                output.putPcm16(frame * frameBytes + channel, value)
            }
        }
    }
}

private fun ByteArray.pcm16(index: Int): Int =
    (this[index].toInt() and 0xff) or (this[index + 1].toInt() shl 8)

private fun ByteArray.putPcm16(index: Int, value: Int) {
    this[index] = value.toByte()
    this[index + 1] = (value shr 8).toByte()
}
