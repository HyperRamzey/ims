//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

object SipAudioTrackFactory {
    fun createVoiceCallTrack(
        audioCodec: NegotiatedAudioCodec = SipAudioCodecs.AMR_NB,
    ): AudioTrack {
        val frameBytes = ((audioCodec.sampleRate / 50) * audioCodec.channelCount * 2)
            .coerceAtLeast(320)
        val rawMinBuffer = AudioTrack.getMinBufferSize(
            audioCodec.sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val safeMinBuffer = if (rawMinBuffer > 0) rawMinBuffer else frameBytes
        val bufferSize = maxOf(safeMinBuffer * 3, frameBytes * 6)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(audioCodec.sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
}
