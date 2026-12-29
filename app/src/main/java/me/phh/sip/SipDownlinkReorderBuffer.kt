//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

internal data class SipRtpEncodedPacket(
    val seq: Int,
    val ssrc: Long,
    val timestamp: Long,
    val marker: Boolean,
    val arrivedAtMs: Long,
    val frames: List<SipAmrStorageFrame>,
)

internal enum class SipReorderInsertOutcome {
    ACCEPTED,
    DUPLICATE,
    LATE_DROP,
}

/**
 * Bounded 16-bit sequence-number reorder buffer sitting ahead of the stateful
 * AMR / AMR-WB MediaCodec decoder so minor LTE/IMS packet swaps (e.g. seq 102
 * arriving 10 ms before seq 101) never corrupt ACELP predictor state.
 */
internal class SipDownlinkRtpReorderBuffer(
    private val maxWindowPackets: Int = DEFAULT_MAX_WINDOW_PACKETS,
    private val maxHoldMs: Long = DEFAULT_MAX_HOLD_MS,
) {
    companion object {
        const val DEFAULT_MAX_WINDOW_PACKETS = 6
        const val DEFAULT_MAX_HOLD_MS = 40L
        private const val STREAM_RESET_SEQ_JUMP = 1000
    }

    private var activeSsrc: Long? = null
    private var nextExpectedSeq: Int? = null
    private val pending = HashMap<Int, SipRtpEncodedPacket>(maxWindowPackets * 2)

    var duplicatePackets: Int = 0
        private set
    var lateDroppedPackets: Int = 0
        private set
    var reorderedPackets: Int = 0
        private set

    fun pendingCount(): Int = pending.size

    fun insert(
        packet: SipRtpEncodedPacket,
        out: MutableList<SipRtpEncodedPacket>,
    ): SipReorderInsertOutcome {
        val currentSsrc = activeSsrc
        val expected = nextExpectedSeq

        if (currentSsrc == null || expected == null) {
            activeSsrc = packet.ssrc
            nextExpectedSeq = (packet.seq + 1) and 0xffff
            out.add(packet)
            return SipReorderInsertOutcome.ACCEPTED
        }

        if (packet.ssrc != currentSsrc) {
            flushAll(out)
            activeSsrc = packet.ssrc
            nextExpectedSeq = (packet.seq + 1) and 0xffff
            out.add(packet)
            return SipReorderInsertOutcome.ACCEPTED
        }

        val delta = SipRtpPacketParser.seqDelta(packet.seq, expected)

        if (delta < -STREAM_RESET_SEQ_JUMP || delta > STREAM_RESET_SEQ_JUMP) {
            flushAll(out)
            nextExpectedSeq = (packet.seq + 1) and 0xffff
            out.add(packet)
            return SipReorderInsertOutcome.ACCEPTED
        }

        if (delta < 0) {
            if (delta == -1) {
                duplicatePackets++
                return SipReorderInsertOutcome.DUPLICATE
            }
            lateDroppedPackets++
            return SipReorderInsertOutcome.LATE_DROP
        }

        if (delta == 0) {
            out.add(packet)
            nextExpectedSeq = (expected + 1) and 0xffff
            drainConsecutive(out)
            return SipReorderInsertOutcome.ACCEPTED
        }

        if (delta <= maxWindowPackets) {
            if (pending.containsKey(packet.seq)) {
                duplicatePackets++
                return SipReorderInsertOutcome.DUPLICATE
            }
            pending[packet.seq] = packet
            if (pending.size >= maxWindowPackets) {
                advanceToEarliestPendingAndDrain(out)
            }
            return SipReorderInsertOutcome.ACCEPTED
        }

        // Gap larger than our reorder window: emit any buffered packets in order,
        // then jump straight to this packet.
        flushAll(out)
        nextExpectedSeq = (packet.seq + 1) and 0xffff
        out.add(packet)
        return SipReorderInsertOutcome.ACCEPTED
    }

    fun drainExpired(
        nowMs: Long,
        out: MutableList<SipRtpEncodedPacket>,
    ) {
        while (pending.isNotEmpty()) {
            val expected = nextExpectedSeq ?: break
            val earliest = earliestPending(expected) ?: break
            if (nowMs - earliest.arrivedAtMs < maxHoldMs) break
            nextExpectedSeq = earliest.seq
            drainConsecutive(out)
        }
    }

    fun flushAll(out: MutableList<SipRtpEncodedPacket>) {
        if (pending.isEmpty()) return
        val base = nextExpectedSeq ?: 0
        val ordered = pending.values.sortedBy { SipRtpPacketParser.seqDelta(it.seq, base) }
        pending.clear()
        for (pkt in ordered) {
            out.add(pkt)
            nextExpectedSeq = (pkt.seq + 1) and 0xffff
        }
    }

    private fun earliestPending(expected: Int): SipRtpEncodedPacket? {
        var best: SipRtpEncodedPacket? = null
        var bestDelta = Int.MAX_VALUE
        for (pkt in pending.values) {
            val d = SipRtpPacketParser.seqDelta(pkt.seq, expected)
            if (d in 0 until bestDelta) {
                bestDelta = d
                best = pkt
            }
        }
        return best
    }

    private fun advanceToEarliestPendingAndDrain(out: MutableList<SipRtpEncodedPacket>) {
        val expected = nextExpectedSeq ?: return
        val earliest = earliestPending(expected) ?: return
        nextExpectedSeq = earliest.seq
        drainConsecutive(out)
    }

    private fun drainConsecutive(out: MutableList<SipRtpEncodedPacket>) {
        var expected = nextExpectedSeq ?: return
        while (true) {
            val next = pending.remove(expected) ?: break
            out.add(next)
            reorderedPackets++
            expected = (expected + 1) and 0xffff
        }
        nextExpectedSeq = expected
    }
}
