package com.shilapi.xcertplay.airplay

/**
 * Lightweight 16-bit RTP sequence reorder and deduplication buffer for realtime wireless UDP music
 * (`streamType == 102`).
 *
 * On automotive Wi-Fi SoftAP links (such as KX11_A2 `uap0`), bursts of UDP music packets regularly
 * arrive out of order (1–14 packets ahead followed milliseconds later by the earlier packets).
 * Passing out-of-order frames directly into the AAC-LC decoder produces audible ~40–300 ms stutters
 * even when zero packets are actually lost.
 *
 * Design guarantees:
 * - Zero added latency for in-order packets (`seq == expectedSeq` emits immediately).
 * - Duplicate / already-emitted sequence numbers are dropped silently instead of replaying audio.
 * - Keyed by absolute 16-bit RTP sequence number so partial gaps and timeouts never shift or drop
 *   buffered successors.
 * - Out-of-order packets wait at most [holdTimeoutNs] (default 120 ms) or [maxSpan] packets before
 *   advancing past a genuine packet loss so playback never stalls.
 */
internal class RtpAudioReorderBuffer(
    private val holdTimeoutNs: Long = DEFAULT_HOLD_TIMEOUT_NS,
    private val maxSpan: Int = DEFAULT_MAX_SPAN,
    private val maxJump: Int = DEFAULT_MAX_JUMP,
) {
    internal class Packet(
        val sequence: Int,
        val rtp: ByteArray,
        val sample: Int,
        val arrivedNs: Long,
    )

    private var initialized = false
    private var expectedSeq = 0
    // Keyed by absolute 16-bit RTP sequence number (0..65535). Never exceeds maxSpan entries.
    private val pending = HashMap<Int, Packet>(64)
    private var oldestPendingNs = 0L

    var reorderedPackets: Long = 0L
        private set
    var duplicatesDropped: Long = 0L
        private set
    var gapFlushes: Long = 0L
        private set

    fun hasPending(): Boolean = pending.isNotEmpty()

    /**
     * Submits one decrypted RTP packet and invokes [emit] for every packet ready to play in exact
     * sequence order.
     */
    fun push(
        sequence: Int,
        rtp: ByteArray,
        sample: Int,
        nowNs: Long,
        emit: (rtp: ByteArray, sample: Int) -> Unit,
    ) {
        val seq = sequence and SEQ_MASK
        if (!initialized) {
            initialized = true
            expectedSeq = (seq + 1) and SEQ_MASK
            emit(rtp, sample)
            return
        }

        val delta = seqDelta(expectedSeq, seq)
        when {
            delta == 0 -> {
                emit(rtp, sample)
                expectedSeq = (expectedSeq + 1) and SEQ_MASK
                drainContiguous(emit)
                drainExpired(nowNs, emit)
            }
            delta < 0 -> {
                if (-delta > maxJump) {
                    // Sender restarted its RTP sequence space; flush pending and resync cleanly.
                    flushAllPending(emit)
                    expectedSeq = (seq + 1) and SEQ_MASK
                    emit(rtp, sample)
                } else {
                    duplicatesDropped++
                }
            }
            delta > maxJump -> {
                // Large forward jump (stream restart / seek): flush pending and resync.
                flushAllPending(emit)
                expectedSeq = (seq + 1) and SEQ_MASK
                emit(rtp, sample)
            }
            else -> {
                // Out-of-order future packet (delta in 1..maxJump).
                if (pending.containsKey(seq)) {
                    duplicatesDropped++
                } else {
                    if (pending.isEmpty() || nowNs < oldestPendingNs) {
                        oldestPendingNs = nowNs
                    }
                    pending[seq] = Packet(seq, rtp, sample, nowNs)
                    reorderedPackets++
                }
                while (pending.isNotEmpty() && maxPendingDelta() > maxSpan) {
                    advanceToNextPending(emit)
                }
                drainExpired(nowNs, emit)
            }
        }
    }

    /**
     * Advances past a genuinely lost packet once the oldest buffered successor has waited at least
     * [holdTimeoutNs].
     */
    fun drainExpired(nowNs: Long, emit: (rtp: ByteArray, sample: Int) -> Unit) {
        while (pending.isNotEmpty() && nowNs - oldestPendingNs >= holdTimeoutNs) {
            advanceToNextPending(emit)
        }
    }

    private fun advanceToNextPending(emit: (rtp: ByteArray, sample: Int) -> Unit) {
        var minDelta = Int.MAX_VALUE
        var nextSeq = -1
        val stale = ArrayList<Int>()
        for ((seq, _) in pending) {
            val d = seqDelta(expectedSeq, seq)
            if (d < 0) {
                stale.add(seq)
            } else if (d < minDelta) {
                minDelta = d
                nextSeq = seq
            }
        }
        for (s in stale) pending.remove(s)
        if (nextSeq < 0) {
            recomputeOldestPendingNs()
            return
        }
        gapFlushes++
        expectedSeq = nextSeq
        drainContiguous(emit)
    }

    private fun drainContiguous(emit: (rtp: ByteArray, sample: Int) -> Unit) {
        var drained = false
        while (true) {
            val next = pending.remove(expectedSeq) ?: break
            emit(next.rtp, next.sample)
            expectedSeq = (expectedSeq + 1) and SEQ_MASK
            drained = true
        }
        if (drained) {
            recomputeOldestPendingNs()
        }
    }

    private fun maxPendingDelta(): Int {
        var maxD = 0
        for (seq in pending.keys) {
            val d = seqDelta(expectedSeq, seq)
            if (d > maxD) maxD = d
        }
        return maxD
    }

    private fun flushAllPending(emit: (rtp: ByteArray, sample: Int) -> Unit) {
        if (pending.isEmpty()) return
        val ordered = pending.values.sortedBy { seqDelta(expectedSeq, it.sequence) }
        pending.clear()
        oldestPendingNs = 0L
        for (pkt in ordered) {
            emit(pkt.rtp, pkt.sample)
        }
    }

    private fun recomputeOldestPendingNs() {
        if (pending.isEmpty()) {
            oldestPendingNs = 0L
            return
        }
        var oldest = Long.MAX_VALUE
        for (pkt in pending.values) {
            if (pkt.arrivedNs < oldest) oldest = pkt.arrivedNs
        }
        oldestPendingNs = if (oldest == Long.MAX_VALUE) 0L else oldest
    }

    companion object {
        const val DEFAULT_HOLD_TIMEOUT_NS = 120_000_000L // 120 ms — well inside 300–1000 ms music buffer
        const val DEFAULT_MAX_SPAN = 32
        const val DEFAULT_MAX_JUMP = 256
        private const val SEQ_MASK = 0xffff

        /** Signed 16-bit RTP sequence difference `seq - expected` in `[-32768, 32767]`. */
        internal fun seqDelta(expected: Int, seq: Int): Int {
            val raw = (seq - expected) and SEQ_MASK
            return if (raw >= 0x8000) raw - 0x10000 else raw
        }
    }
}
