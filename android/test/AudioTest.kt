// What the phone's calls and audio mean for the assistant (core/AudioState.kt),
// on a plain JVM.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.core.AudioInputs
import at.quickme.prism.core.AudioOut
import at.quickme.prism.core.AudioState
import at.quickme.prism.core.AudioState.Call
import at.quickme.prism.core.CallNotice
import at.quickme.prism.core.LivePlaybackStreams

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun audioChecks() {
    fun of(i: AudioInputs) = AudioState.of(i)
    val idle = AudioInputs()

    // --- Calls ---
    check(of(idle).call == Call.IDLE && !of(idle).busy, "nothing going on is idle")
    check(of(idle.copy(callState = AudioState.CALL_STATE_RINGING)).call == Call.RINGING, "the telephony state rings")
    check(of(idle.copy(mode = AudioState.MODE_CALL_SCREENING)).call == Call.RINGING, "a screened call counts as ringing")
    val cellular = of(idle.copy(callState = AudioState.CALL_STATE_OFFHOOK, mode = AudioState.MODE_IN_CALL, communicationDevice = AudioOut.EARPIECE))
    check(cellular.call == Call.IN_CALL && cellular.where == AudioOut.EARPIECE && cellular.app == null, "a cellular call at the ear")
    check(of(idle.copy(callState = AudioState.CALL_STATE_OFFHOOK)).where == AudioOut.EARPIECE, "a cellular call without a device is at the ear")
    check(of(idle.copy(mode = AudioState.MODE_IN_CALL, communicationDevice = AudioOut.CAR)).where == AudioOut.CAR, "the mode alone is a cellular call, here in the car")
    check(
        of(idle.copy(callState = AudioState.CALL_STATE_OFFHOOK, mode = AudioState.MODE_IN_CALL, callNotification = CallNotice("Phone", false))).app == null,
        "a cellular call isn't named after the dialer's notification",
    )

    // --- The Mac ---
    val mac = of(idle.copy(callState = AudioState.CALL_STATE_OFFHOOK, mode = AudioState.MODE_CALL_REDIRECT))
    check(mac.call == Call.ELSEWHERE && mac.busy, "the bridge's call redirect is a call on the Mac")
    check("Mac" in mac.describe(), "the prompt says the call is on the Mac")

    // --- VoIP ---
    val stale = idle.copy(mode = AudioState.MODE_IN_COMMUNICATION)
    check(of(stale).call == Call.IDLE, "a VoIP mode left behind, with nothing else, isn't a call")
    check(of(stale.copy(voiceStreamActive = true)).call == Call.IN_CALL, "the mode with a voice stream running is a call")
    check(of(stale.copy(telecomInCall = true)).call == Call.IN_CALL, "the mode with Telecom's call is a call")
    val whatsapp = of(stale.copy(callNotification = CallNotice("WhatsApp", incoming = false), communicationDevice = AudioOut.HEADSET))
    check(whatsapp.call == Call.IN_CALL && whatsapp.app == "WhatsApp" && whatsapp.where == AudioOut.HEADSET, "a WhatsApp call on the headset, by its notification")
    check("WhatsApp call" in whatsapp.describe() && "headset" in whatsapp.describe(), "the prompt names the app and the headset")
    check(of(idle.copy(callNotification = CallNotice("Signal", incoming = true))).let { it.call == Call.RINGING && it.app == "Signal" }, "an incoming call notification rings")
    check(of(idle.copy(callNotification = CallNotice("Signal", incoming = false))).call == Call.IDLE, "an ongoing call notification alone, with no voice stream, isn't a call")
    check(of(idle.copy(callNotification = CallNotice("Signal", incoming = false), voiceStreamActive = true)).call == Call.IN_CALL, "an ongoing call notification with its voice stream is a call")
    check(of(idle.copy(mode = AudioState.MODE_RINGTONE)).call == Call.IDLE, "a ringtone mode with no call anywhere isn't ringing")
    check(of(idle.copy(mode = AudioState.MODE_RINGTONE, telecomInCall = true)).call == Call.RINGING, "a ringtone with Telecom's call rings")
    check(of(idle.copy(voiceStreamActive = true)).call == Call.IDLE, "a voice stream alone (a voice message) isn't a call")
    check(of(idle.copy(telecomInCall = true)).call == Call.IN_CALL, "Telecom's call alone is a call")

    val playback = LivePlaybackStreams<String>()
    playback.starting(emptySet(), 0)
    check(!playback.hasForeign(setOf("old"), 1), "Live recognizes its own reply track")
    playback.stopped(setOf("old"), 2, 502)
    playback.starting(setOf("old"), 3)
    check(!playback.hasForeign(setOf("old", "replacement"), 4), "Live ignores its released track while Android still reports it")
    check(playback.hasForeign(setOf("replacement", "call"), 5), "a released Live track cannot hide a new VoIP player")
    playback.stopped(setOf("replacement", "call"), 6, 506)
    check(playback.hasForeign(setOf("call"), 7), "a foreign voice player remains visible after Live stops")

    val callFirst = LivePlaybackStreams<String>()
    callFirst.starting(emptySet(), 0)
    callFirst.hasForeign(setOf("call"), 1)
    check(callFirst.hasForeign(setOf("call", "replacement"), 2), "a call appearing before Prism's reply still triggers the call guard")
    callFirst.stopped(setOf("call", "replacement"), 3, 503)
    check(callFirst.hasForeign(setOf("call"), 4), "an ambiguous player is visible immediately after Live stops")

    val delayed = LivePlaybackStreams<String>()
    delayed.starting(emptySet(), 0)
    delayed.stopped(setOf("call"), 1, 501)
    check(delayed.hasForeign(setOf("call"), 501), "an unconfirmed player cannot stay excluded after the release window")

    // --- What it says ---
    check(of(idle).describe() == "" && of(idle).voiceOff() == null, "idle says nothing")
    check(cellular.voiceOff() == "On a call: voice is off", "the overlay's line on a call")
    check(of(idle.copy(callState = AudioState.CALL_STATE_RINGING)).voiceOff()?.contains("ringing") == true, "the overlay's line while ringing")
    check("ear" in cellular.describe(), "the prompt says the phone is at the ear")
    check("watch" in of(idle.copy(mode = AudioState.MODE_IN_CALL, communicationDevice = AudioOut.WATCH)).describe(), "the prompt says the call is on the watch")

    // --- Bluetooth devices ---
    check(AudioOut.bluetooth(AudioOut.BT_CAR_AUDIO) == AudioOut.CAR && AudioOut.bluetooth(AudioOut.BT_HANDSFREE) == AudioOut.CAR, "car audio and hands-free are the car")
    check(AudioOut.bluetooth(AudioOut.BT_WRIST_WATCH) == AudioOut.WATCH, "a wrist watch is the watch")
    check(AudioOut.bluetooth(AudioOut.BT_LOUDSPEAKER) == AudioOut.BT_SPEAKER && AudioOut.bluetooth(AudioOut.BT_PORTABLE_AUDIO) == AudioOut.BT_SPEAKER, "speakers are speakers")
    check(AudioOut.bluetooth(AudioOut.BT_HEADPHONES) == AudioOut.HEADSET && AudioOut.bluetooth(AudioOut.BT_HEADSET) == AudioOut.HEADSET, "headphones and headsets are on the ears")
    check(AudioOut.bluetooth(null) == AudioOut.HEADSET, "an unknown Bluetooth device counts as a headset")
    check(AudioOut.HEADSET.onEars && !AudioOut.BT_SPEAKER.onEars && !AudioOut.CAR.onEars && !AudioOut.SPEAKER.onEars, "only headsets get the headphone earcons")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "Audio: $failed failed" }
}
