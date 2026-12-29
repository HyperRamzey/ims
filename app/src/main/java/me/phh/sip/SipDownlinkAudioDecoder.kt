//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.media.MediaCodec
import android.os.SystemClock
import android.telephony.Rlog
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class SipDownlinkAudioDecoderWorker(
    private val logTag: String,
    private val decoder: MediaCodec,
    private val pcmQueue: ArrayBlockingQueue<SipDecodedPlayoutFrame>,
    private val audioCodec: NegotiatedAudioCodec,
    private val callQualityTracker: SipCallQualityTracker?,
    private val callStopped: AtomicBoolean,
    private val callGeneration: AtomicInteger,
    private val generation: Int,
    encodedQueueCapacity: Int = DEFAULT_ENCODED_QUEUE_CAPACITY,
) {
    companion object {
        const val DEFAULT_ENCODED_QUEUE_CAPACITY = 32
        private const val DECODER_INPUT_TIMEOUT_US = 5_000L
        private const val DECODER_OUTPUT_TIMEOUT_US = 5_000L
        private const val FRAME_DURATION_US = 20_000L
    }

    private data class PendingFrameMeta(
        val seq: Int,
        val timestamp: Long,
        val marker: Boolean,
        val isSid: Boolean,
    )

    private val running = AtomicBoolean(true)
    private val packetQueue = ArrayBlockingQueue<SipRtpEncodedPacket>(encodedQueueCapacity)
    private val reorderBuffer = SipDownlinkRtpReorderBuffer()
    private val inFlightMetaByPtsUs = HashMap<Long, PendingFrameMeta>(32)
    private val synthesizedSidPtsUs = HashSet<Long>(16)
    private val encodedDropCount = AtomicInteger(0)
    private val decoderInputDropCount = AtomicInteger(0)

    private val workerThread = thread(name = "PhhDownlinkAudioDecoder") {
        runDecoderLoop()
    }

    fun offerPacket(packet: SipRtpEncodedPacket) {
        if (!running.get()) return
        if (packetQueue.offer(packet)) return

        packetQueue.poll()
        callQualityTracker?.onDownlinkDroppedPackets(1)
        if (!packetQueue.offer(packet)) {
            Rlog.w(logTag, "Downlink encoded queue still full after dropping oldest packet")
            return
        }

        val dropped = encodedDropCount.incrementAndGet()
        if (dropped <= 5 || dropped % 50 == 0) {
            Rlog.w(
                logTag,
                "Downlink encoded queue full; dropped oldest RTP packet " +
                    "dropCount=$dropped queued=${packetQueue.size}",
            )
        }
    }

    fun stop(timeoutMs: Long = 2_000L): Boolean {
        running.set(false)
        workerThread.interrupt()
        try {
            workerThread.join(timeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (workerThread.isAlive) {
            Rlog.w(
                logTag,
                "Downlink decoder worker did not stop within ${timeoutMs}ms",
            )
        }
        return !workerThread.isAlive
    }

    private fun offerPlayoutFrame(frame: SipDecodedPlayoutFrame) {
        if (!pcmQueue.offer(frame)) {
            pcmQueue.poll()
            callQualityTracker?.onDownlinkDroppedPackets(1)
            if (!pcmQueue.offer(frame)) {
                Rlog.w(logTag, "Downlink PCM queue still full after dropping oldest frame")
            }
        }
    }

    private fun pruneStaleMeta(currentPtsUs: Long) {
        val cutoff = currentPtsUs - 2_000_000L
        if (inFlightMetaByPtsUs.size > 64) {
            inFlightMetaByPtsUs.entries.removeIf { it.key < cutoff }
        }
        if (synthesizedSidPtsUs.size > 64) {
            synthesizedSidPtsUs.removeIf { it < cutoff }
        }
    }

    private fun drainDecoderOutput(firstTimeoutUs: Long, targetPtsUs: Long = -1L): Boolean {
        val outBufInfo = MediaCodec.BufferInfo()
        var drainTimeoutUs = firstTimeoutUs
        var drainedTarget = false
        while (running.get()) {
            val outBufIndex = decoder.dequeueOutputBuffer(outBufInfo, drainTimeoutUs)
            drainTimeoutUs = 0L
            if (outBufIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Rlog.d(logTag, "Decoder output format changed")
                continue
            }
            if (outBufIndex < 0) break

            val outBuf = decoder.getOutputBuffer(outBufIndex)!!
            val pcm = ByteArray(outBufInfo.size)
            outBuf.position(outBufInfo.offset)
            outBuf.limit(outBufInfo.offset + outBufInfo.size)
            outBuf.get(pcm)
            val pts = outBufInfo.presentationTimeUs
            decoder.releaseOutputBuffer(outBufIndex, false)

            if (pts == targetPtsUs) {
                drainedTarget = true
            }
            if (synthesizedSidPtsUs.remove(pts)) {
                inFlightMetaByPtsUs.remove(pts)
                continue
            }
            val meta = inFlightMetaByPtsUs.remove(pts) ?: continue
            offerPlayoutFrame(
                SipDecodedPlayoutFrame(
                    seq = meta.seq,
                    timestamp = meta.timestamp,
                    marker = meta.marker,
                    isSid = meta.isSid,
                    isNoData = false,
                    pcm = pcm,
                ),
            )
        }
        return drainedTarget
    }

    private fun decodeOrderedPacket(
        packet: SipRtpEncodedPacket,
        presentationTimeUs: Long,
    ): Long {
        callQualityTracker?.onOrderedPacketDelivered(packet)
        var ptsUs = presentationTimeUs
        for ((subIdx, amrFrame) in packet.frames.withIndex()) {
            val frameTimestamp = packet.timestamp + subIdx.toLong() * audioCodec.rtpTimestampStep.toLong()
            val frameMarker = packet.marker && subIdx == 0

            if (amrFrame.isNoData) {
                // Signal DTX_CNG entry directly without feeding NO_DATA to MediaCodec.
                offerPlayoutFrame(
                    SipDecodedPlayoutFrame(
                        seq = packet.seq,
                        timestamp = frameTimestamp,
                        marker = frameMarker,
                        isSid = false,
                        isNoData = true,
                        pcm = ByteArray(0),
                    ),
                )
                continue
            }

            val inBufIndex = decoder.dequeueInputBuffer(DECODER_INPUT_TIMEOUT_US)
            if (inBufIndex < 0) {
                val dropped = decoderInputDropCount.incrementAndGet()
                callQualityTracker?.onDownlinkDroppedPackets(1)
                if (dropped <= 5 || dropped % 50 == 0) {
                    Rlog.w(
                        logTag,
                        "Downlink decoder input unavailable; dropping codec frame " +
                            "dropCount=$dropped codecBytes=${amrFrame.codecFrame.size} " +
                            "queued=${packetQueue.size}",
                    )
                }
                if (amrFrame.isSid) {
                    offerPlayoutFrame(
                        SipDecodedPlayoutFrame(
                            seq = packet.seq,
                            timestamp = frameTimestamp,
                            marker = frameMarker,
                            isSid = true,
                            isNoData = false,
                            pcm = ByteArray(0),
                        ),
                    )
                }
                continue
            }
            decoderInputDropCount.set(0)

            val inBuf = decoder.getInputBuffer(inBufIndex)!!
            inBuf.clear()
            inBuf.put(amrFrame.codecFrame)
            val queuedPtsUs = ptsUs
            inFlightMetaByPtsUs[queuedPtsUs] = PendingFrameMeta(
                seq = packet.seq,
                timestamp = frameTimestamp,
                marker = frameMarker,
                isSid = amrFrame.isSid,
            )
            pruneStaleMeta(queuedPtsUs)
            decoder.queueInputBuffer(
                inBufIndex,
                0,
                amrFrame.codecFrame.size,
                queuedPtsUs,
                0,
            )
            ptsUs += FRAME_DURATION_US

            val drainedThisFrame = drainDecoderOutput(
                firstTimeoutUs = DECODER_OUTPUT_TIMEOUT_US,
                targetPtsUs = queuedPtsUs,
            )
            if (amrFrame.isSid && !drainedThisFrame) {
                // Ensure the playout engine always transitions to DTX_CNG on SID
                // even if the platform MediaCodec suppresses or delays SID PCM,
                // while suppressing any late PCM for queuedPtsUs so it is never
                // mislabeled as speech.
                inFlightMetaByPtsUs.remove(queuedPtsUs)
                synthesizedSidPtsUs.add(queuedPtsUs)
                offerPlayoutFrame(
                    SipDecodedPlayoutFrame(
                        seq = packet.seq,
                        timestamp = frameTimestamp,
                        marker = frameMarker,
                        isSid = true,
                        isNoData = false,
                        pcm = ByteArray(0),
                    ),
                )
            }
        }
        return ptsUs
    }

    private fun runDecoderLoop() {
        try {
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_URGENT_AUDIO,
            )
            Rlog.d(logTag, "Downlink decoder worker priority set to urgent audio")
        } catch (t: Throwable) {
            Rlog.w(logTag, "Failed to set downlink decoder worker priority", t)
        }

        var presentationTimeUs = 0L
        val readyPackets = ArrayList<SipRtpEncodedPacket>(8)
        try {
            while (
                running.get() &&
                    !callStopped.get() &&
                    callGeneration.get() == generation
            ) {
                drainDecoderOutput(firstTimeoutUs = 0L)

                val packet = packetQueue.poll(10L, TimeUnit.MILLISECONDS)
                readyPackets.clear()
                if (packet != null) {
                    val outcome = reorderBuffer.insert(packet, readyPackets)
                    callQualityTracker?.onDownlinkReorderOutcome(outcome)
                }
                reorderBuffer.drainExpired(SystemClock.elapsedRealtime(), readyPackets)

                for (ordered in readyPackets) {
                    if (!running.get() || callStopped.get() || callGeneration.get() != generation) {
                        break
                    }
                    presentationTimeUs = decodeOrderedPacket(ordered, presentationTimeUs)
                }
            }
        } catch (_: InterruptedException) {
            // Normal during call teardown.
        } catch (t: Throwable) {
            if (running.get()) {
                Rlog.w(logTag, "Downlink decoder worker failed", t)
            }
        }

        Rlog.d(
            logTag,
            "Downlink decoder worker exiting: running=${running.get()} " +
                "callStopped=${callStopped.get()} " +
                "genMismatch=${callGeneration.get() != generation} " +
                "encodedQueued=${packetQueue.size} reorderPending=${reorderBuffer.pendingCount()} " +
                "reordered=${reorderBuffer.reorderedPackets} " +
                "dups=${reorderBuffer.duplicatePackets} " +
                "lateDrops=${reorderBuffer.lateDroppedPackets} " +
                "pcmQueued=${pcmQueue.size}",
        )
    }
}
