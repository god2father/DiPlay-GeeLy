package com.shilapi.xcertplay.airplay

/**
 * Zero-boxing 16-bit RTP sequence reorder and deduplication buffer for realtime wireless UDP music
 * (`streamType == 102`).
 *
 * Uses a fixed 64-slot ring array (`SLOT_COUNT = 64 > DEFAULT_MAX_SPAN = 32`) indexed by
 * `seq and SLOT_MASK` to eliminate HashMap boxing and per-packet scanning allocations on the
 * audio receive hot path.
 *
 * Design guarantees:
 * - Always drains expired gaps BEFORE accepting a newly arrived packet so late predecessors arriving
 *   after [holdTimeoutNs] (default 250 ms) are dropped instead of being replayed past deadline.
 * - Zero added latency for in-order packets (`seq == expectedSeq` emits immediately).
 * - Duplicate / already-emitted sequence numbers are dropped silently instead of replaying audio.
 * - Any single jump beyond [maxSpan] (including `maxSpan < delta <= maxJump` and far jumps) requires
 *   two consecutive packets (`seq`, `seq + 1`) within [resyncCandidateTtlNs] before advancing/resyncing,
 *   so a single stray/corrupt packet can never force-skip an active in-order stream or splice epochs.
 */
internal class RtpAudioReorderBuffer(
    private val holdTimeoutNs: Long = DEFAULT_HOLD_TIMEOUT_NS,
    private val maxSpan: Int = DEFAULT_MAX_SPAN,
    private val maxJump: Int = DEFAULT_MAX_JUMP,
    private val resyncCandidateTtlNs: Long = DEFAULT_RESYNC_CANDIDATE_TTL_NS,
) {
    internal class Packet(
        val sequence: Int,
        val rtp: ByteArray,
        val sample: Int,
        val arrivedNs: Long,
    )

    private var initialized = false
    private var expectedSeq = 0

    // Fixed power-of-two ring indexed by `seq and SLOT_MASK`. Always holds <= maxSpan (< 64) entries.
    private val slots = arrayOfNulls<Packet>(SLOT_COUNT)
    private var pendingCount = 0
    private var oldestPendingNs = 0L

    // Two-packet confirmation state with TTL for jumps exceeding maxSpan or sequence restarts.
    private var resyncCandidate: Packet? = null

    var reorderedPackets: Long = 0L
        private set
    var duplicatesDropped: Long = 0L
        private set
    var gapFlushes: Long = 0L
        private set
    var resyncCount: Long = 0L
        private set

    fun hasPending(): Boolean = pendingCount > 0

    /** Absolute monotonic deadline (`System.nanoTime()`) for the oldest buffered packet, or `null`. */
    fun nextDeadlineNs(): Long? = if (pendingCount > 0) oldestPendingNs + holdTimeoutNs else null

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

        // Enforce the hold deadline BEFORE evaluating the newly arrived packet so an overdue
        // predecessor cannot bypass expiration and replay past deadline.
        drainExpired(nowNs, emit)
        expireStaleResyncCandidate(nowNs)

        val delta = seqDelta(expectedSeq, seq)
        if (delta in -maxJump..maxSpan) {
            resyncCandidate = null
        }

        when {
            delta == 0 -> {
                emit(rtp, sample)
                expectedSeq = (expectedSeq + 1) and SEQ_MASK
                drainContiguous(emit)
            }
            delta in -maxJump..-1 -> {
                duplicatesDropped++
            }
            delta in 1..maxSpan -> {
                // Normal in-window out-of-order future packet.
                val slotIdx = seq and SLOT_MASK
                val existing = slots[slotIdx]
                if (existing != null && existing.sequence == seq) {
                    duplicatesDropped++
                    return
                }
                while (pendingCount > 0 && slots[seq and SLOT_MASK] != null) {
                    advanceToNextPending(emit)
                    val newDelta = seqDelta(expectedSeq, seq)
                    if (newDelta <= 0) {
                        if (newDelta == 0) {
                            emit(rtp, sample)
                            expectedSeq = (expectedSeq + 1) and SEQ_MASK
                            drainContiguous(emit)
                        } else {
                            duplicatesDropped++
                        }
                        return
                    }
                }
                if (pendingCount == 0 || nowNs < oldestPendingNs) {
                    oldestPendingNs = nowNs
                }
                slots[seq and SLOT_MASK] = Packet(seq, rtp, sample, nowNs)
                pendingCount++
                reorderedPackets++
            }
            else -> {
                // Any jump beyond maxSpan (including delta == maxSpan + 1) or backward jump
                // (< -maxJump) requires two consecutive packets within TTL before advancing or
                // resyncing so NO single stray packet (e.g. 10 -> 12 -> 44 -> 11) can ever skip
                // a live in-order packet.
                handleResyncCandidate(seq, rtp, sample, nowNs, emit)
            }
        }
    }

    private fun handleResyncCandidate(
        seq: Int,
        rtp: ByteArray,
        sample: Int,
        nowNs: Long,
        emit: (rtp: ByteArray, sample: Int) -> Unit,
    ) {
        val candidate = resyncCandidate
        if (candidate != null &&
            nowNs - candidate.arrivedNs in 0..resyncCandidateTtlNs &&
            seq == ((candidate.sequence + 1) and SEQ_MASK)
        ) {
            resyncCandidate = null
            clearPending()
            resyncCount++
            expectedSeq = (seq + 1) and SEQ_MASK
            emit(candidate.rtp, candidate.sample)
            emit(rtp, sample)
        } else {
            if (candidate != null) duplicatesDropped++
            resyncCandidate = Packet(seq, rtp, sample, nowNs)
        }
    }

    private fun expireStaleResyncCandidate(nowNs: Long) {
        val candidate = resyncCandidate ?: return
        if (nowNs - candidate.arrivedNs > resyncCandidateTtlNs || nowNs < candidate.arrivedNs) {
            resyncCandidate = null
            duplicatesDropped++
        }
    }

    /**
     * Advances past a genuinely lost packet once the oldest buffered successor has waited at least
     * [holdTimeoutNs]. Safe to call on every receive path (including bad/short/duplicate packets).
     */
    fun drainExpired(nowNs: Long, emit: (rtp: ByteArray, sample: Int) -> Unit) {
        while (pendingCount > 0 && nowNs - oldestPendingNs >= holdTimeoutNs) {
            advanceToNextPending(emit)
        }
    }

    private fun advanceToNextPending(emit: (rtp: ByteArray, sample: Int) -> Unit) {
        var minDelta = Int.MAX_VALUE
        var nextSeq = -1
        for (i in 0 until SLOT_COUNT) {
            val pkt = slots[i] ?: continue
            val d = seqDelta(expectedSeq, pkt.sequence)
            if (d < 0) {
                slots[i] = null
                pendingCount--
            } else if (d < minDelta) {
                minDelta = d
                nextSeq = pkt.sequence
            }
        }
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
        while (pendingCount > 0) {
            val slotIdx = expectedSeq and SLOT_MASK
            val next = slots[slotIdx]
            if (next == null || next.sequence != expectedSeq) break
            slots[slotIdx] = null
            pendingCount--
            emit(next.rtp, next.sample)
            expectedSeq = (expectedSeq + 1) and SEQ_MASK
            drained = true
        }
        if (drained) {
            recomputeOldestPendingNs()
        }
    }

    private fun clearPending() {
        if (pendingCount == 0) return
        slots.fill(null)
        pendingCount = 0
        oldestPendingNs = 0L
    }

    private fun recomputeOldestPendingNs() {
        if (pendingCount == 0) {
            oldestPendingNs = 0L
            return
        }
        var oldest = Long.MAX_VALUE
        for (i in 0 until SLOT_COUNT) {
            val pkt = slots[i] ?: continue
            if (pkt.arrivedNs < oldest) oldest = pkt.arrivedNs
        }
        oldestPendingNs = if (oldest == Long.MAX_VALUE) 0L else oldest
    }

    companion object {
        const val DEFAULT_HOLD_TIMEOUT_NS = 250_000_000L // Covers ~200 ms Wi-Fi reordering in the music stream.
        const val DEFAULT_MAX_SPAN = 32
        const val DEFAULT_MAX_JUMP = 256
        const val DEFAULT_RESYNC_CANDIDATE_TTL_NS = 500_000_000L
        private const val SLOT_COUNT = 64
        private const val SLOT_MASK = SLOT_COUNT - 1
        private const val SEQ_MASK = 0xffff

        /** Signed 16-bit RTP sequence difference `seq - expected` in `[-32768, 32767]`. */
        internal fun seqDelta(expected: Int, seq: Int): Int {
            val raw = (seq - expected) and SEQ_MASK
            return if (raw >= 0x8000) raw - 0x10000 else raw
        }
    }
}
