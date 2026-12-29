//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.content.Context
import android.media.AudioRecord
import android.media.MediaCodec
import android.telephony.Rlog

data class SipUplinkAudioCapture(
    val audioRecord: AudioRecord,
    val bufferSize: Int,
    val previousAudioMode: Int,
)

object SipUplinkAudioCaptureStarter {
    fun start(
        logTag: String,
        context: Context,
        audioCodec: NegotiatedAudioCodec,
        encoder: MediaCodec,
    ): SipUplinkAudioCapture? {
        // DANGER: Don't open the mic before the user acknowledged opening the call!

        val minBufferSize = SipAudioRecordFactory.minBufferSize(audioCodec)
        if (minBufferSize <= 0) {
            Rlog.e(logTag, "AudioRecord.getMinBufferSize failed: $minBufferSize")
            try {
                encoder.stop()
            } catch (_: Throwable) {
            }
            try {
                encoder.release()
            } catch (_: Throwable) {
            }
            return null
        }

        val frameBytes = ((audioCodec.sampleRate / 50) * audioCodec.channelCount * 2)
            .coerceAtLeast(320)
        val recordBufferSize = maxOf(minBufferSize * 2, frameBytes * 4)

        val audioRecord = try {
            SipAudioRecordFactory.createVoiceCommunicationRecord(
                bufferSize = recordBufferSize,
                audioCodec = audioCodec,
            )
        } catch (t: Throwable) {
            Rlog.e(logTag, "AudioRecord creation failed with bufferSize=$recordBufferSize", t)
            try {
                encoder.stop()
            } catch (_: Throwable) {
            }
            try {
                encoder.release()
            } catch (_: Throwable) {
            }
            return null
        }
        Rlog.d(
            logTag,
            "AudioRecord created with bufferSize=$recordBufferSize " +
                "(minBufferSize=$minBufferSize, readChunk=$minBufferSize), state=${audioRecord.state}",
        )

        val audioManager = SipAudioRecordRouting.pinBuiltinMic(
            logTag = logTag,
            context = context,
            audioRecord = audioRecord,
        )

        val previousAudioMode = SipAudioRecordStarter.startForImsUplink(
            logTag = logTag,
            audioManager = audioManager,
            audioRecord = audioRecord,
            encoder = encoder,
        ) ?: return null

        return SipUplinkAudioCapture(
            audioRecord = audioRecord,
            bufferSize = minBufferSize,
            previousAudioMode = previousAudioMode,
        )
    }
}
