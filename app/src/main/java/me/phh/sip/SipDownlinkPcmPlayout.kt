//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.media.AudioTrack
import android.os.SystemClock
import android.telephony.CallQuality
import android.telephony.Rlog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal object SipDownlinkPcmPlayout {
    private const val CALL_QUALITY_REPORT_INTERVAL_MS = 5_000L

    fun start(
        logTag: String,
        audioTrack: AudioTrack,
        audioCodec: NegotiatedAudioCodec,
        buffers: SipDownlinkPcmPlayoutBuffers,
        echoCancellation: SipEchoCancellationSession,
        callQualityTracker: SipCallQualityTracker?,
        onCallQualityReport: ((String, CallQuality) -> Unit)?,
        callStopped: AtomicBoolean,
        callGeneration: AtomicInteger,
        generation: Int,
    ): Thread =
        thread(name = "PhhDownlinkPcmPlayout") {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                Rlog.d(logTag, "Downlink PCM playout thread priority set to urgent audio")
            } catch (t: Throwable) {
                Rlog.w(logTag, "Failed to set downlink PCM playout thread priority", t)
            }

            val engine = SipDownlinkPlayoutEngine(
                frameBytes = buffers.frameBytes,
                silenceFrame = buffers.silenceFrame,
            )
            var lastQualityReportAtMs = SystemClock.elapsedRealtime()
            var nextWriteAtMs = lastQualityReportAtMs + 60L
            var prevState = engine.state

            Rlog.d(
                logTag,
                "Downlink PCM playout started: frameBytes=${buffers.frameBytes} " +
                    "codec=${audioCodec.name}/${audioCodec.sampleRate} gen=$generation",
            )
            try {
                while (buffers.running.get() && !callStopped.get() && callGeneration.get() == generation) {
                    val now = SystemClock.elapsedRealtime()
                    val sleepMs = nextWriteAtMs - now
                    if (sleepMs > 0L) Thread.sleep(sleepMs.coerceAtMost(40L))

                    val tick = engine.nextTick(buffers.pcmQueue)
                    if (tick.droppedOverflow > 0) {
                        callQualityTracker?.onDownlinkDroppedPackets(tick.droppedOverflow)
                        Rlog.w(
                            logTag,
                            "Downlink PCM playout shed overflow frames=${tick.droppedOverflow} " +
                                "queued=${tick.queueDepthAfter} gen=$generation",
                        )
                    }
                    if (tick.state != prevState) {
                        Rlog.d(
                            logTag,
                            "Downlink PCM playout state $prevState -> ${tick.state} " +
                                "queued=${tick.queueDepthAfter} gen=$generation",
                        )
                        prevState = tick.state
                    }
                    if (tick.kind == SipDownlinkPlayoutEngine.TickKind.CONCEALED_UNDERRUN) {
                        if (tick.activeFillerFrames == 1 ||
                            tick.activeFillerFrames == SipDownlinkPlayoutEngine.DOWNLINK_UNDERRUN_CONCEALMENT_FRAMES
                        ) {
                            Rlog.d(
                                logTag,
                                "Downlink PCM playout concealed underrun frames=${tick.activeFillerFrames} " +
                                    "queued=${tick.queueDepthAfter} gen=$generation",
                            )
                        }
                    } else if (tick.recoveredFromUnderrun > 0) {
                        Rlog.d(
                            logTag,
                            "Downlink PCM playout recovered after fillerFrames=${tick.recoveredFromUnderrun} " +
                                "queued=${tick.queueDepthAfter} gen=$generation",
                        )
                    }

                    callQualityTracker?.onPlayoutTick(tick.kind, tick.queueDepthAfter)

                    echoCancellation.processRender(
                        pcm = tick.pcm,
                        generation = generation,
                    )
                    val writeStartedAtMs = SystemClock.elapsedRealtime()
                    val written = audioTrack.write(
                        tick.pcm,
                        0,
                        tick.pcm.size,
                        AudioTrack.WRITE_BLOCKING,
                    )
                    if (written < 0) {
                        Rlog.w(logTag, "Downlink AudioTrack write failed: error=$written")
                    } else if (written != tick.pcm.size) {
                        Rlog.w(
                            logTag,
                            "Downlink AudioTrack short write: " +
                                "written=$written expected=${tick.pcm.size}",
                        )
                    }

                    if (callQualityTracker != null &&
                        onCallQualityReport != null &&
                        writeStartedAtMs - lastQualityReportAtMs >= CALL_QUALITY_REPORT_INTERVAL_MS
                    ) {
                        lastQualityReportAtMs = writeStartedAtMs
                        try {
                            onCallQualityReport(
                                callQualityTracker.callId,
                                callQualityTracker.buildCallQuality(writeStartedAtMs),
                            )
                        } catch (t: Throwable) {
                            Rlog.w(logTag, "Periodic CallQuality report failed", t)
                        }
                    }

                    val stepMs = (audioCodec.frameDurationMs.toLong() - tick.advanceScheduleMs)
                        .coerceAtLeast(10L)
                    nextWriteAtMs = maxOf(
                        nextWriteAtMs + stepMs,
                        writeStartedAtMs + stepMs,
                    )
                }
            } catch (_: InterruptedException) {
                // Normal during call teardown.
            } catch (t: Throwable) {
                Rlog.w(logTag, "Downlink PCM playout failed", t)
            }
            Rlog.d(
                logTag,
                "Downlink PCM playout exiting: running=${buffers.running.get()} " +
                    "callStopped=${callStopped.get()} genMismatch=${callGeneration.get() != generation} " +
                    "state=${engine.state} voiceFrames=${engine.voiceFramesOut} " +
                    "noDataFrames=${engine.noDataFramesOut} " +
                    "concealedUnderruns=${engine.concealedUnderrunTicks} " +
                    "overflowDrops=${engine.droppedOverflowFrames} " +
                    "queued=${buffers.pcmQueue.size}",
            )
        }
}
