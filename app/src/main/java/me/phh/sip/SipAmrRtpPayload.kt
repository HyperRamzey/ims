//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

internal data class SipAmrStorageFrame(
    val ft: Int,
    val q: Int,
    val codecFrame: ByteArray,
    val isSid: Boolean = false,
    val isNoData: Boolean = false,
)

internal object SipAmrRtpPayload {
    private const val MAX_TOC_ENTRIES = 16

    private val amrNbSpeechBitsByFt = intArrayOf(
        95,  // 4.75
        103, // 5.15
        118, // 5.90
        134, // 6.70
        148, // 7.40
        159, // 7.95
        204, // 10.2
        244, // 12.2
        39,  // SID
    )

    private val amrWbSpeechBitsByFt = intArrayOf(
        132, // 6.60
        177, // 8.85
        253, // 12.65
        285, // 14.25
        317, // 15.85
        365, // 18.25
        397, // 19.85
        461, // 23.05
        477, // 23.85
        40,  // SID
    )

    private fun speechBitsForFt(audioCodec: NegotiatedAudioCodec, ft: Int): Int? =
        when (audioCodec.sdpCodecName) {
            "AMR" -> amrNbSpeechBitsByFt.getOrNull(ft)
            "AMR-WB" -> amrWbSpeechBitsByFt.getOrNull(ft)
            else -> null
        }

    fun isSidFrameType(audioCodec: NegotiatedAudioCodec, ft: Int): Boolean =
        when (audioCodec.sdpCodecName) {
            "AMR-WB" -> ft == 9
            "AMR" -> ft == 8
            else -> false
        }

    fun isNoDataFrameType(ft: Int): Boolean = ft == 14 || ft == 15

    private class BitReader(
        private val data: ByteArray,
        private val startBit: Int,
        private val endBit: Int,
    ) {
        private var bit = startBit

        fun readBit(): Int? {
            if (bit >= endBit) return null
            val byteValue = data[bit / 8].toInt() and 0xff
            val value = (byteValue shr (7 - (bit % 8))) and 1
            bit++
            return value
        }

        fun readBits(count: Int): Int? {
            var value = 0
            repeat(count) {
                value = (value shl 1) or (readBit() ?: return null)
            }
            return value
        }
    }

    fun storageFrameSizeBytes(audioCodec: NegotiatedAudioCodec, ft: Int): Int? {
        val speechBits = speechBitsForFt(audioCodec, ft) ?: return null
        return 1 + ((speechBits + 7) / 8)
    }

    private fun buildRtpHeader(
        payloadType: Int,
        sequenceNumber: Int,
        timestamp: Int,
        marker: Boolean = false,
    ): ByteArray =
        byteArrayOf(
            0x80.toByte(),
            ((if (marker) 0x80 else 0) or (payloadType and 0x7f)).toByte(),
            (sequenceNumber shr 8).toByte(),
            (sequenceNumber and 0xff).toByte(),
            (timestamp shr 24).toByte(),
            ((timestamp shr 16) and 0xff).toByte(),
            ((timestamp shr 8) and 0xff).toByte(),
            (timestamp and 0xff).toByte(),
            0x03,
            0x00,
            0xd2.toByte(),
            0x00,
        )

    fun buildNoDataRtpPacket(
        audioCodec: NegotiatedAudioCodec,
        payloadType: Int,
        sequenceNumber: Int,
        timestamp: Int,
        marker: Boolean = false,
    ): ByteArray {
        val noDataPayload = when (audioCodec.sdpCodecName) {
            // Preserve current AMR-NB behavior: CMR=7 requests 12.2 kbit/s.
            "AMR" -> byteArrayOf(0x77.toByte(), 0xc0.toByte())
            // For AMR-WB, do not request a specific codec mode during no-data.
            // CMR=15, F=0, FT=15, Q=1.
            "AMR-WB" -> byteArrayOf(0xf7.toByte(), 0xc0.toByte())
            else -> byteArrayOf(0x77.toByte(), 0xc0.toByte())
        }

        return buildRtpHeader(
            payloadType = payloadType,
            sequenceNumber = sequenceNumber,
            timestamp = timestamp,
            marker = marker,
        ) + noDataPayload
    }

    fun buildBandwidthEfficientRtpPacketFromStorageFrame(
        audioCodec: NegotiatedAudioCodec,
        payloadType: Int,
        sequenceNumber: Int,
        timestamp: Int,
        storageFrame: ByteArray,
        marker: Boolean = false,
    ): ByteArray? {
        if (storageFrame.isEmpty()) return null

        // Android MediaCodec emits AMR storage-format frames:
        //   byte 0 = frame header: [0][FT(4)][Q][P][P]
        //   bytes 1..N = speech bits, MSB-first, octet padded.
        //
        // Build RFC 4867 bandwidth-efficient single-frame payload:
        //   CMR(4), F(1), FT(4), Q(1), speech bits...
        val ft = (storageFrame[0].toUByte().toInt() shr 3) and 0x0f
        val q = (storageFrame[0].toUByte().toInt() shr 2) and 0x01
        val frameSize = storageFrameSizeBytes(audioCodec, ft) ?: return null
        if (storageFrame.size < frameSize) return null

        val cmr = 0x0f // no codec-mode request
        val f = 0      // one frame only

        val payloadByte0 = (cmr shl 4) or (f shl 3) or (ft shr 1)
        val payloadByte1 = ((ft and 1) shl 7) or
            (q shl 6) or
            (storageFrame[1].toUByte().toInt() shr 2)

        val payloadRest = (1 until frameSize - 1).map { i ->
            val lo = (storageFrame[i].toUByte().toInt() and 0x03) shl 6
            val hi = (storageFrame[i + 1].toUByte().toInt() shr 2) and 0x3f
            lo or hi
        }.map { it.toByte() }.toByteArray()

        val payload = byteArrayOf(payloadByte0.toByte(), payloadByte1.toByte()) + payloadRest

        return buildRtpHeader(
            payloadType = payloadType,
            sequenceNumber = sequenceNumber,
            timestamp = timestamp,
            marker = marker,
        ) + payload
    }

    /**
     * Unpacks one or more RFC 4867 AMR / AMR-WB frames from an RTP packet,
     * supporting both bandwidth-efficient (§4.3) and octet-aligned (§4.4)
     * modes, multi-frame bundling (F=1), SID frames, and explicit NO_DATA /
     * SPEECH_LOST (FT=15 / FT=14) entries.
     */
    fun framesFromRtp(
        audioCodec: NegotiatedAudioCodec,
        packet: ByteArray,
        packetLength: Int,
        octetAligned: Boolean = audioCodec.octetAligned,
        rtpHeader: SipRtpPacketHeader? = null,
    ): List<SipAmrStorageFrame> {
        val header = rtpHeader ?: SipRtpPacketParser.parse(packet, packetLength)
            ?: return emptyList()
        if (header.payloadLength <= 0) return emptyList()

        return if (octetAligned) {
            framesFromOctetAlignedPayload(
                audioCodec = audioCodec,
                packet = packet,
                payloadOffset = header.payloadOffset,
                payloadEnd = header.payloadOffset + header.payloadLength,
            )
        } else {
            framesFromBandwidthEfficientPayload(
                audioCodec = audioCodec,
                packet = packet,
                payloadOffset = header.payloadOffset,
                payloadEnd = header.payloadOffset + header.payloadLength,
            )
        }
    }

    private fun framesFromBandwidthEfficientPayload(
        audioCodec: NegotiatedAudioCodec,
        packet: ByteArray,
        payloadOffset: Int,
        payloadEnd: Int,
    ): List<SipAmrStorageFrame> {
        val reader = BitReader(packet, payloadOffset * 8, payloadEnd * 8)

        // RFC 4867 §4.3 bandwidth-efficient:
        //   CMR(4), followed by one or more ToC entries [F(1), FT(4), Q(1)],
        //   followed immediately by the concatenated speech/SID bits for each ToC.
        reader.readBits(4) ?: return emptyList() // CMR

        val tocFt = IntArray(MAX_TOC_ENTRIES)
        val tocQ = IntArray(MAX_TOC_ENTRIES)
        var tocCount = 0
        while (true) {
            if (tocCount >= MAX_TOC_ENTRIES) return emptyList()
            val follow = reader.readBit() ?: return emptyList()
            val ft = reader.readBits(4) ?: return emptyList()
            val q = reader.readBit() ?: return emptyList()
            tocFt[tocCount] = ft
            tocQ[tocCount] = q
            tocCount++
            if (follow == 0) break
        }

        val frames = ArrayList<SipAmrStorageFrame>(tocCount)
        for (idx in 0 until tocCount) {
            val ft = tocFt[idx]
            val q = tocQ[idx]
            val storageHeader = (((ft and 0x0f) shl 3) or ((q and 0x01) shl 2)).toByte()

            if (isNoDataFrameType(ft)) {
                frames.add(
                    SipAmrStorageFrame(
                        ft = ft,
                        q = q,
                        codecFrame = byteArrayOf(storageHeader),
                        isSid = false,
                        isNoData = true,
                    ),
                )
                continue
            }

            val speechBits = speechBitsForFt(audioCodec, ft) ?: break
            val frameSize = 1 + ((speechBits + 7) / 8)
            val storage = ByteArray(frameSize)
            storage[0] = storageHeader

            var truncated = false
            for (bitIdx in 0 until speechBits) {
                val speechBit = reader.readBit()
                if (speechBit == null) {
                    truncated = true
                    break
                }
                if (speechBit == 0) continue
                val byteIndex = 1 + bitIdx / 8
                val shift = 7 - (bitIdx % 8)
                storage[byteIndex] = (storage[byteIndex].toInt() or (1 shl shift)).toByte()
            }
            if (truncated) break

            frames.add(
                SipAmrStorageFrame(
                    ft = ft,
                    q = q,
                    codecFrame = storage,
                    isSid = isSidFrameType(audioCodec, ft),
                    isNoData = false,
                ),
            )
        }
        return frames
    }

    private fun framesFromOctetAlignedPayload(
        audioCodec: NegotiatedAudioCodec,
        packet: ByteArray,
        payloadOffset: Int,
        payloadEnd: Int,
    ): List<SipAmrStorageFrame> {
        // RFC 4867 §4.4 octet-aligned:
        //   1 byte CMR [CMR(4), 0000], followed by 1-byte ToC entries
        //   [F(1), FT(4), Q(1), 00], followed by octet-aligned frame payloads.
        var pos = payloadOffset
        if (pos >= payloadEnd) return emptyList()
        pos++ // CMR octet

        val tocFt = IntArray(MAX_TOC_ENTRIES)
        val tocQ = IntArray(MAX_TOC_ENTRIES)
        var tocCount = 0
        while (true) {
            if (pos >= payloadEnd || tocCount >= MAX_TOC_ENTRIES) return emptyList()
            val toc = packet[pos++].toInt() and 0xff
            val follow = (toc ushr 7) and 0x01
            val ft = (toc ushr 3) and 0x0f
            val q = (toc ushr 2) and 0x01
            tocFt[tocCount] = ft
            tocQ[tocCount] = q
            tocCount++
            if (follow == 0) break
        }

        val frames = ArrayList<SipAmrStorageFrame>(tocCount)
        for (idx in 0 until tocCount) {
            val ft = tocFt[idx]
            val q = tocQ[idx]
            val storageHeader = (((ft and 0x0f) shl 3) or ((q and 0x01) shl 2)).toByte()

            if (isNoDataFrameType(ft)) {
                frames.add(
                    SipAmrStorageFrame(
                        ft = ft,
                        q = q,
                        codecFrame = byteArrayOf(storageHeader),
                        isSid = false,
                        isNoData = true,
                    ),
                )
                continue
            }

            val speechBits = speechBitsForFt(audioCodec, ft) ?: break
            val speechBytes = (speechBits + 7) / 8
            if (pos + speechBytes > payloadEnd) break

            val storage = ByteArray(1 + speechBytes)
            storage[0] = storageHeader
            System.arraycopy(packet, pos, storage, 1, speechBytes)
            pos += speechBytes

            frames.add(
                SipAmrStorageFrame(
                    ft = ft,
                    q = q,
                    codecFrame = storage,
                    isSid = isSidFrameType(audioCodec, ft),
                    isNoData = false,
                ),
            )
        }
        return frames
    }

    fun storageFrameFromBandwidthEfficientRtp(
        audioCodec: NegotiatedAudioCodec,
        packet: ByteArray,
        packetLength: Int,
    ): SipAmrStorageFrame? =
        framesFromRtp(
            audioCodec = audioCodec,
            packet = packet,
            packetLength = packetLength,
            octetAligned = false,
        ).firstOrNull { !it.isNoData }
}
