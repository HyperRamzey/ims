//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

data class SipRtpPacketHeader(
    val version: Int,
    val padding: Boolean,
    val extension: Boolean,
    val csrcCount: Int,
    val marker: Boolean,
    val payloadType: Int,
    val sequenceNumber: Int,
    val timestamp: Long,
    val ssrc: Long,
    val payloadOffset: Int,
    val payloadLength: Int,
)

object SipRtpPacketParser {
    private const val RTP_FIXED_HEADER_BYTES = 12
    private const val RTP_VERSION = 2

    fun payloadType(packet: ByteArray): Int =
        if (packet.size >= 2) (packet[1].toUByte().toInt() and 0x7f) else -1

    /** Signed 16-bit wrapped RTP sequence delta: positive if [seq] is ahead of [base]. */
    fun seqDelta(seq: Int, base: Int): Int = ((seq - base) and 0xffff).toShort().toInt()

    /** Signed 32-bit wrapped RTP timestamp delta: positive if [ts] is ahead of [base]. */
    fun timestampDelta(ts: Long, base: Long): Long = (ts - base).toInt().toLong()

    fun parse(packet: ByteArray, packetLength: Int = packet.size): SipRtpPacketHeader? {
        if (packetLength < RTP_FIXED_HEADER_BYTES || packetLength > packet.size) return null

        val b0 = packet[0].toInt() and 0xff
        val version = (b0 ushr 6) and 0x03
        if (version != RTP_VERSION) return null

        val padding = (b0 and 0x20) != 0
        val extension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0f

        val b1 = packet[1].toInt() and 0xff
        val marker = (b1 and 0x80) != 0
        val payloadType = b1 and 0x7f

        val sequenceNumber =
            ((packet[2].toInt() and 0xff) shl 8) or
                (packet[3].toInt() and 0xff)

        val timestamp =
            ((packet[4].toLong() and 0xffL) shl 24) or
                ((packet[5].toLong() and 0xffL) shl 16) or
                ((packet[6].toLong() and 0xffL) shl 8) or
                (packet[7].toLong() and 0xffL)

        val ssrc =
            ((packet[8].toLong() and 0xffL) shl 24) or
                ((packet[9].toLong() and 0xffL) shl 16) or
                ((packet[10].toLong() and 0xffL) shl 8) or
                (packet[11].toLong() and 0xffL)

        var offset = RTP_FIXED_HEADER_BYTES + csrcCount * 4
        if (packetLength < offset) return null

        if (extension) {
            if (packetLength < offset + 4) return null
            val extLengthWords =
                ((packet[offset + 2].toInt() and 0xff) shl 8) or
                    (packet[offset + 3].toInt() and 0xff)
            offset += 4 + extLengthWords * 4
            if (packetLength < offset) return null
        }

        var payloadEnd = packetLength
        if (padding) {
            if (payloadEnd <= offset) return null
            val paddingCount = packet[payloadEnd - 1].toInt() and 0xff
            if (paddingCount == 0 || payloadEnd - paddingCount < offset) return null
            payloadEnd -= paddingCount
        }

        return SipRtpPacketHeader(
            version = version,
            padding = padding,
            extension = extension,
            csrcCount = csrcCount,
            marker = marker,
            payloadType = payloadType,
            sequenceNumber = sequenceNumber,
            timestamp = timestamp,
            ssrc = ssrc,
            payloadOffset = offset,
            payloadLength = payloadEnd - offset,
        )
    }
}
