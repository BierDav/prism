// What Android really gave a recorder, for the recordings (docs/recordings.md).

package at.quickme.prism.recordings

import android.media.AudioDeviceInfo
import android.media.AudioRecord
import android.media.MediaRecorder
import at.quickme.prism.core.MicInfo

/** Null until it records. */
internal fun micInfo(mic: AudioRecord): MicInfo? = mic.activeRecordingConfiguration?.let {
    MicInfo(name(it.audioSource), it.format.sampleRate, name(mic.routedDevice))
}

private fun name(source: Int): String = when (source) {
    MediaRecorder.AudioSource.UNPROCESSED -> "unprocessed"
    MediaRecorder.AudioSource.VOICE_RECOGNITION -> "voice_recognition"
    MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "voice_call"
    else -> "other"
}

private fun name(device: AudioDeviceInfo?): String = when (device?.type) {
    null -> ""
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
    else -> "other"
}
