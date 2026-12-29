//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.telephony.Rlog

object SipAudioRecordRouting {
    private val EXTERNAL_COMM_ROUTE_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
    )

    private val WIRED_OR_USB_HEADSET_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
    )

    fun pinBuiltinMic(
        logTag: String,
        context: Context,
        audioRecord: AudioRecord,
    ): AudioManager {
        // Pin capture to the built-in mic when the active communication route
        // is earpiece/speaker so the Samsung HAL cannot reroute capture to the
        // baseband PCM path (pcmC0D110c) that produces silence for software
        // IMS, while leaving preferredDevice unset whenever an external headset
        // or Bluetooth communication route is active.
        val audioManager = context.getSystemService(AudioManager::class.java)
        val activeCommDevice = try {
            audioManager.communicationDevice
        } catch (_: Throwable) {
            null
        }
        if (activeCommDevice != null) {
            if (activeCommDevice.type in EXTERNAL_COMM_ROUTE_TYPES) {
                Rlog.d(
                    logTag,
                    "AudioRecord active communication device is external " +
                        "(type=${activeCommDevice.type} id=${activeCommDevice.id} " +
                        "name=${activeCommDevice.productName}); leaving preferredDevice unset",
                )
                return audioManager
            }
        } else {
            val wiredInput = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type in WIRED_OR_USB_HEADSET_TYPES }
            if (wiredInput != null) {
                Rlog.d(
                    logTag,
                    "AudioRecord wired/USB headset input detected with unset communicationDevice " +
                        "(type=${wiredInput.type} id=${wiredInput.id} name=${wiredInput.productName}); " +
                        "leaving preferredDevice unset",
                )
                return audioManager
            }
        }

        val builtinMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (builtinMic != null) {
            audioRecord.preferredDevice = builtinMic
            Rlog.d(
                logTag,
                "AudioRecord preferredDevice set to builtin mic: " +
                    "id=${builtinMic.id} name=${builtinMic.productName} " +
                    "activeCommType=${activeCommDevice?.type}",
            )
        } else {
            Rlog.w(logTag, "AudioRecord: no TYPE_BUILTIN_MIC found, proceeding without preferredDevice")
        }
        return audioManager
    }
}
