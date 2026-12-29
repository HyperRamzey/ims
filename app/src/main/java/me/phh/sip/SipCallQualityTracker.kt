//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.telephony.CallQuality
import android.telephony.ims.ImsStreamMediaProfile
import kotlin.math.abs

/**
 * Thread-safe VoLTE CallQuality telemetry tracker (issue #11 §5c).
 *
 * Computes RFC 3550 interarrival jitter and active-speech packet loss without
 * miscounting DTX silence gaps or talkspurt-onset timestamp jumps as lost RTP
 * packets, then emits populated [CallQuality] snapshots for
 * `ImsCallSessionListener.callQualityChanged(...)`.
 */
internal class SipCallQualityTracker(
    val callId: String,
    val audioCodec: NegotiatedAudioCodec,
    private val startedAtElapsedMs: Long,
) {
    companion object {
        private const val RTP_INACTIVITY_THRESHOLD_MS = 4_000L
        private const val SETUP_SILENCE_WINDOW_MS = 20_000L
        private const val MAX_COUNTABLE_LOSS_GAP = 50
    }

    private val lock = Any()

    private var packetsTransmitted: Int = 0
    private var uplinkVoicePacketsTransmitted: Int = 0
    private var packetsReceived: Int = 0
    private var packetsNotReceived: Int = 0
    private var sidPacketsReceived: Int = 0
    private var duplicatePacketsReceived: Int = 0
    private var droppedRtpPackets: Int = 0
    private var voiceFramesPlayed: Int = 0
    private var noDataFramesPlayed: Int = 0

    // RFC 3550 §6.4.1 interarrival jitter estimator (in RTP timestamp units).
    // Uses wrapped 32-bit tsDelta paired with arrivalElapsedMs delta so 32-bit
    // RTP timestamp wraparound (0xFFFFFFFF -> 0x00000000) never spikes jitter.
    private var hasTransitAnchor = false
    private var lastRawArrivalElapsedMs = 0L
    private var lastRawArrivalTimestamp = 0L
    private var jitterTsUnits = 0.0
    private var sumJitterMs = 0L
    private var jitterSamples = 0
    private var maxJitterMs = 0

    // Post-reorder active-speech sequence tracking for accurate loss counting.
    private var hasOrderedAnchor = false
    private var lastOrderedSsrc = 0L
    private var lastOrderedSeq = 0
    private var lastOrderedTimestamp = 0L
    private var lastOrderedFrameCount = 1
    private var lastOrderedWasDtx = false

    private var minPlayoutDelayMillis = Long.MAX_VALUE
    private var maxPlayoutDelayMillis = 0L
    private var lastRtpReceivedElapsedMs = startedAtElapsedMs
    private var hasReceivedAnyRtp = false
    private var inDtxSilence = false

    fun onUplinkPacketTransmitted(isSpeech: Boolean) {
        synchronized(lock) {
            packetsTransmitted++
            if (isSpeech) {
                uplinkVoicePacketsTransmitted++
            }
        }
    }

    fun onDownlinkRtpPacketReceived(
        header: SipRtpPacketHeader,
        frames: List<SipAmrStorageFrame>,
        arrivalElapsedMs: Long,
    ) {
        synchronized(lock) {
            packetsReceived++
            lastRtpReceivedElapsedMs = arrivalElapsedMs
            hasReceivedAnyRtp = true

            val allDtx = frames.isNotEmpty() && frames.all { it.isSid || it.isNoData }
            if (frames.any { it.isSid }) {
                sidPacketsReceived++
            }
            inDtxSilence = allDtx

            val clockPerMs = audioCodec.rtpClockRate.toDouble() / 1000.0
            if (!hasTransitAnchor) {
                hasTransitAnchor = true
                lastRawArrivalElapsedMs = arrivalElapsedMs
                lastRawArrivalTimestamp = header.timestamp
            } else {
                val tsDelta = SipRtpPacketParser.timestampDelta(
                    header.timestamp,
                    lastRawArrivalTimestamp,
                )
                val maxNormalStep = audioCodec.rtpTimestampStep.toLong() * 4L
                if (!header.marker && tsDelta in 1L..maxNormalStep) {
                    val arrivalDeltaTsUnits =
                        (arrivalElapsedMs - lastRawArrivalElapsedMs).toDouble() * clockPerMs
                    val d = abs(arrivalDeltaTsUnits - tsDelta.toDouble())
                    jitterTsUnits += (d - jitterTsUnits) / 16.0
                    val jitterMs = (jitterTsUnits / clockPerMs).toInt().coerceAtLeast(0)
                    sumJitterMs += jitterMs
                    jitterSamples++
                    if (jitterMs > maxJitterMs) {
                        maxJitterMs = jitterMs
                    }
                }
                lastRawArrivalElapsedMs = arrivalElapsedMs
                lastRawArrivalTimestamp = header.timestamp
            }
        }
    }

    fun onOrderedPacketDelivered(packet: SipRtpEncodedPacket) {
        synchronized(lock) {
            val isDtxPacket = packet.frames.isNotEmpty() &&
                packet.frames.all { it.isSid || it.isNoData }
            val frameCount = packet.frames.size.coerceAtLeast(1)

            if (!hasOrderedAnchor || packet.ssrc != lastOrderedSsrc) {
                hasOrderedAnchor = true
                lastOrderedSsrc = packet.ssrc
                lastOrderedSeq = packet.seq
                lastOrderedTimestamp = packet.timestamp
                lastOrderedFrameCount = frameCount
                lastOrderedWasDtx = isDtxPacket
                return
            }

            val seqDelta = SipRtpPacketParser.seqDelta(packet.seq, lastOrderedSeq)
            val tsDelta = SipRtpPacketParser.timestampDelta(packet.timestamp, lastOrderedTimestamp)
            val expectedStepPerPacket =
                audioCodec.rtpTimestampStep.toLong() * lastOrderedFrameCount.toLong()
            val expectedTsDelta = seqDelta.toLong() * expectedStepPerPacket

            // Count missing RTP packets ONLY during continuous ACTIVE_SPEECH
            // where the RTP timestamp progressed proportionally to seqDelta
            // (excluding DTX silence gaps and M=1 talkspurt onsets).
            if (!packet.marker &&
                !lastOrderedWasDtx &&
                !isDtxPacket &&
                seqDelta in 2..MAX_COUNTABLE_LOSS_GAP &&
                abs(tsDelta - expectedTsDelta) <= audioCodec.rtpTimestampStep.toLong()
            ) {
                packetsNotReceived += (seqDelta - 1)
            }

            lastOrderedSeq = packet.seq
            lastOrderedTimestamp = packet.timestamp
            lastOrderedFrameCount = frameCount
            lastOrderedWasDtx = isDtxPacket
        }
    }

    fun onDownlinkReorderOutcome(outcome: SipReorderInsertOutcome) {
        synchronized(lock) {
            when (outcome) {
                SipReorderInsertOutcome.DUPLICATE -> duplicatePacketsReceived++
                SipReorderInsertOutcome.LATE_DROP -> droppedRtpPackets++
                SipReorderInsertOutcome.ACCEPTED -> Unit
            }
        }
    }

    fun onDownlinkDroppedPackets(count: Int) {
        if (count <= 0) return
        synchronized(lock) {
            droppedRtpPackets += count
        }
    }

    fun onPlayoutTick(
        kind: SipDownlinkPlayoutEngine.TickKind,
        queueDepthAfter: Int,
    ) {
        synchronized(lock) {
            when (kind) {
                SipDownlinkPlayoutEngine.TickKind.SPEECH -> {
                    voiceFramesPlayed++
                    val playoutDelayMs = queueDepthAfter.toLong() * audioCodec.frameDurationMs.toLong()
                    if (playoutDelayMs < minPlayoutDelayMillis) {
                        minPlayoutDelayMillis = playoutDelayMs
                    }
                    if (playoutDelayMs > maxPlayoutDelayMillis) {
                        maxPlayoutDelayMillis = playoutDelayMs
                    }
                }
                SipDownlinkPlayoutEngine.TickKind.COMFORT_NOISE,
                SipDownlinkPlayoutEngine.TickKind.ONSET_COMFORT_NOISE -> {
                    noDataFramesPlayed++
                }
                SipDownlinkPlayoutEngine.TickKind.STARTUP_SILENCE,
                SipDownlinkPlayoutEngine.TickKind.CONCEALED_UNDERRUN -> Unit
            }
        }
    }

    fun buildCallQuality(nowElapsedMs: Long): CallQuality {
        synchronized(lock) {
            val durationMs = (nowElapsedMs - startedAtElapsedMs)
                .coerceAtLeast(0L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            val avgJitterMs = if (jitterSamples > 0) (sumJitterMs / jitterSamples).toInt() else 0
            val totalExpectedRx = packetsReceived + packetsNotReceived
            val lossPercent =
                if (totalExpectedRx > 0) {
                    (packetsNotReceived.toDouble() * 100.0) / totalExpectedRx.toDouble()
                } else {
                    0.0
                }
            val downlinkLevel = computeQualityLevel(
                hasPackets = packetsReceived > 0,
                lossPercent = lossPercent,
                avgJitterMs = avgJitterMs,
            )
            val uplinkLevel =
                if (packetsTransmitted > 0) {
                    CallQuality.CALL_QUALITY_EXCELLENT
                } else {
                    CallQuality.CALL_QUALITY_NOT_AVAILABLE
                }
            val codecType = when (audioCodec.sdpCodecName) {
                "AMR-WB" -> ImsStreamMediaProfile.AUDIO_QUALITY_AMR_WB
                "AMR" -> ImsStreamMediaProfile.AUDIO_QUALITY_AMR
                else -> ImsStreamMediaProfile.AUDIO_QUALITY_NONE
            }
            val rtpInactivity = hasReceivedAnyRtp &&
                !inDtxSilence &&
                (nowElapsedMs - lastRtpReceivedElapsedMs) >= RTP_INACTIVITY_THRESHOLD_MS
            val rxSilence = durationMs >= SETUP_SILENCE_WINDOW_MS && voiceFramesPlayed == 0
            val txSilence = durationMs >= SETUP_SILENCE_WINDOW_MS && uplinkVoicePacketsTransmitted == 0
            val minDelay = if (minPlayoutDelayMillis == Long.MAX_VALUE) 0L else minPlayoutDelayMillis

            return CallQuality.Builder()
                .setDownlinkCallQualityLevel(downlinkLevel)
                .setUplinkCallQualityLevel(uplinkLevel)
                .setCallDurationMillis(durationMs)
                .setNumRtpPacketsTransmitted(packetsTransmitted)
                .setNumRtpPacketsReceived(packetsReceived)
                .setNumRtpPacketsTransmittedLost(0)
                .setNumRtpPacketsNotReceived(packetsNotReceived)
                .setAverageRelativeJitter(avgJitterMs)
                .setMaxRelativeJitter(maxJitterMs)
                .setAverageRoundTripTimeMillis(0)
                .setCodecType(codecType)
                .setRtpInactivityDetected(rtpInactivity)
                .setIncomingSilenceDetectedAtCallSetup(rxSilence)
                .setOutgoingSilenceDetectedAtCallSetup(txSilence)
                .setNumVoiceFrames(voiceFramesPlayed)
                .setNumNoDataFrames(noDataFramesPlayed)
                .setNumDroppedRtpPackets(droppedRtpPackets)
                .setMinPlayoutDelayMillis(minDelay)
                .setMaxPlayoutDelayMillis(maxPlayoutDelayMillis)
                .setNumRtpSidPacketsReceived(sidPacketsReceived)
                .setNumRtpDuplicatePackets(duplicatePacketsReceived)
                .build()
        }
    }

    private fun computeQualityLevel(
        hasPackets: Boolean,
        lossPercent: Double,
        avgJitterMs: Int,
    ): Int {
        if (!hasPackets) return CallQuality.CALL_QUALITY_NOT_AVAILABLE
        return when {
            lossPercent < 1.0 && avgJitterMs <= 20 -> CallQuality.CALL_QUALITY_EXCELLENT
            lossPercent < 3.0 && avgJitterMs <= 40 -> CallQuality.CALL_QUALITY_GOOD
            lossPercent < 5.0 && avgJitterMs <= 60 -> CallQuality.CALL_QUALITY_FAIR
            lossPercent < 10.0 && avgJitterMs <= 100 -> CallQuality.CALL_QUALITY_POOR
            else -> CallQuality.CALL_QUALITY_BAD
        }
    }
}
