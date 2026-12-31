// Live as a call Android knows (Telecom's transactional calls, Android 14+,
// through androidx.core.telecom), so that headsets treat it as one. Pixel
// Buds' "Tap to mute and unmute" (the Pixel Buds app) works only during a
// call: Pixel's dcservice, an InCallService that includes self-managed calls,
// tells the buds whether the call's mute is controllable, and turns their tap
// into a mute request. A self-managed call is controllable only through
// core-telecom's local call silence extension: without it dcservice tells the
// buds "not controllable" and they send no tap (docs/pixel-buds.md, "Tap to
// mute in Live"). Without a call the tap is a media play/pause (LE Audio's
// media control): it resumed the last player, whose focus ended Live.
//
// The call carries state: Live keeps its own audio (LiveConversation), its
// notification and its foreground service (LiveCall.kt). But Telecom decides
// where a call plays, and on Android 17 that outranks the speaker Live asks
// AudioManager for. Without a headset an audio call starts on the earpiece, and
// a video call on the speaker: so Live's is a video call, though it has no
// video. Should it land on the earpiece all the same, core-telecom asks for the
// speaker at once (as for any video call), and Live once Android takes the
// request ([useSpeaker]). The call's
// silence and Live's mute go together both ways; a disconnect from elsewhere
// (a car, a watch, another call) ends Live. It can't be held, and Telecom
// dials no phone call while it is up (it asks in a dialog whether to end it,
// and refuses further ones: "Call cannot be placed due to your
// at.quickme.prism call"). So for a call the owner asks Prism for it ends first
// ([finish], LiveCall.handOver), and a new one starts after that call.
//
// Telecom keeps the audio focus locked for as long as the call is up, on hold
// too, and Gboard's voice typing doesn't start without the focus. So a muted
// Live that has gone quiet is no call (LiveCall.settle); the buds' tap is then
// a media key ([LiveTap]), and an unmute makes it a call again.

package at.quickme.prism.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import at.quickme.prism.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import androidx.core.telecom.extensions.LocalCallSilenceExtension
import at.quickme.prism.AudioContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Live's call in Telecom while [LiveCall] runs one; does nothing before Android 14. Main thread. */
internal class LiveTelecom(
    private val context: Context,
    /** The call's mute changed (the buds' tap, a watch, a car). */
    private val onMute: (Boolean) -> Unit,
    /** Telecom ended the call (another call, a car's or watch's hang up). */
    private val onDisconnect: () -> Unit,
    /** Live's last call, while it still ends: Telecom would have to choose between the two. */
    private val after: Job? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var ended = false
    /** Runs for as long as Telecom has the call. */
    private var running: Job? = null
    /** Live's mute, as the call last heard it: the silence the call starts with, too. */
    private var muted = false
    /** Telecom's own (the whole phone's) mute, which another surface may set. */
    private var telecomMuted = false
    private var call: CallControlScope? = null
    private var silence: LocalCallSilenceExtension? = null

    /** Whether the call is up in Telecom: then Telecom holds the call's audio focus, not Live. */
    var up = false
        private set

    fun start() {
        if (started || ended || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        started = true
        // Up from the request on: Telecom takes the call's audio focus as the
        // call starts, before it says the call is active, and Live must not
        // take that loss for another app's.
        setUp(true)
        running = scope.launch {
            try {
                after?.join()
                if (ended) return@launch
                add()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No call: Live runs as before, without the buds' tap to mute.
                Log.w(TAG, "Live's call not added to Telecom", e)
            }
            // The call is over, whoever ended it.
            call = null
            silence = null
            if (!ended) setUp(false)
        }
    }

    /** Live's own mute (its button, the notification): the call's silence follows, and with it the buds'. */
    fun mute(on: Boolean) {
        if (ended || on == muted) return
        muted = on
        val silence = silence ?: return // sent as the call's initial silence
        scope.launch { silence.updateIsLocallySilenced(on) }
        // Telecom's own mute (a watch's, say) would keep the mic silent under an unmuted Live.
        if (!on && telecomMuted) context.getSystemService(AudioManager::class.java)?.isMicrophoneMute = false
    }

    fun end() = end(counted = false)

    /** [counted]: Android may count the call for a moment longer, which [finish] sees to. */
    private fun end(counted: Boolean) {
        if (ended) return
        ended = true
        if (counted) up = false else setUp(false)
        // Still being added: onCall ends it as it comes up. Cancelled here
        // instead, core-telecom would leave it dialing in Telecom for as long as
        // Prism runs, and Android would refuse every other call.
        val call = call ?: return
        scope.launch {
            call.disconnect(DisconnectCause(DisconnectCause.LOCAL))
            scope.cancel()
        }
    }

    /** [end], and waits until Telecom has let go of the call (also one still being added): it takes another only then. */
    suspend fun finish() {
        end(counted = true)
        try {
            if (withTimeoutOrNull(FINISH_MS) { running?.join() ?: Unit } == null) Log.w(TAG, "Telecom still has Live's call")
        } finally {
            // The phone's call state follows Telecom late. Taken for the
            // phone's own, the call would end the Live that goes on without it.
            main.launch {
                delay(COUNTED_MS)
                setUp(false)
            }
        }
    }

    private fun setUp(value: Boolean) {
        up = value
        if (value) latest = this
        // (Else Live's next call is up already.)
        if (latest === this) AudioContext.liveTelecomCall = value
    }

    @SuppressLint("MissingPermission") // MANAGE_OWN_CALLS, a normal permission, in the manifest
    private suspend fun add() {
        val calls = CallsManager(context)
        // Without it Telecom makes the call an audio call.
        calls.registerAppWithTelecom(CallsManager.CAPABILITY_SUPPORTS_VIDEO_CALLING)
        val attributes = CallAttributesCompat(
            displayName = "Live with Prism",
            address = Uri.fromParts(SCHEME, "live", null),
            direction = CallAttributesCompat.DIRECTION_OUTGOING,
            // For the speaker from the first moment: an audio call is on the earpiece for its first second.
            callType = CallAttributesCompat.CALL_TYPE_VIDEO_CALL,
            // No hold: another call disconnects Live's, as a phone call ends Live anyway.
            callCapabilities = 0,
        )
        calls.addCallWithExtensions(
            attributes,
            onAnswer = {},
            onDisconnect = { disconnected("disconnect ${it.code}") },
            onSetActive = {},
            // Asked to hold (another call): Live has no hold, it ends.
            onSetInactive = { disconnected("inactive") },
        ) {
            // What makes the call's mute controllable to Pixel's dcservice, and so to the buds.
            val silence = addLocalCallSilenceExtension(initialCallSilenceState = muted) { silenced ->
                if (!ended) {
                    Log.i(TAG, "call silence=$silenced")
                    muted = silenced
                    onMute(silenced)
                    // A remote surface's request is only a request: the call's silence changes,
                    // for dcservice and the buds, when Live reports it. Without this the buds
                    // still saw Live unmuted, and every tap asked to mute again.
                    this@LiveTelecom.silence?.updateIsLocallySilenced(silenced)
                }
            }
            onCall {
                if (ended) {
                    disconnect(DisconnectCause(DisconnectCause.LOCAL))
                    return@onCall
                }
                call = this
                this@LiveTelecom.silence = silence
                val active = setActive()
                if (active !is CallControlResult.Success) {
                    Log.w(TAG, "Live's call didn't go active: $active")
                    return@onCall
                }
                Log.i(TAG, "Live is a call in Telecom")
                // Live's mute may have changed while the call came up.
                silence.updateIsLocallySilenced(muted)
                launch { useSpeaker() }
                // Telecom's own mute, from a surface without the extension: Live follows it.
                launch {
                    isMuted.collect { on ->
                        if (on == telecomMuted) return@collect
                        telecomMuted = on
                        if (!ended) {
                            Log.i(TAG, "Telecom mute=$on")
                            onMute(on)
                        }
                    }
                }
            }
        }
    }

    private fun disconnected(why: String) {
        if (ended) return
        Log.i(TAG, "Telecom ended Live's call: $why")
        ended = true
        call = null
        silence = null
        setUp(false)
        onDisconnect()
    }

    /**
     * Keeps the call off the earpiece while the phone has only its own devices.
     * A headset gets the call from Telecom, also one that connects later. One
     * that just left may still be listed for a moment: hence the tries.
     * Asked before the audio is on the earpiece, Android 17 refuses, and
     * Telecom takes the next request only 3 s later.
     */
    private suspend fun CallControlScope.useSpeaker() {
        val audio = context.getSystemService(AudioManager::class.java)
        combine(currentCallEndpoint, availableEndpoints) { current, available ->
            available.firstOrNull { it.type == CallEndpointCompat.TYPE_SPEAKER }
                .takeIf { current.type == CallEndpointCompat.TYPE_EARPIECE }
        }.collectLatest { speaker ->
            if (speaker == null) return@collectLatest
            // Cancelled once the call has left the earpiece.
            repeat(SPEAKER_TRIES) {
                delay(SPEAKER_RETRY_MS)
                // (AudioService may hold its locks for a while: not on the main thread.)
                val onEarpiece = withContext(Dispatchers.IO) {
                    audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
                        AudioContext.handsetOnly(audio.availableCommunicationDevices)
                }
                // The request names no call: a late one would move the next call.
                if (ended) return@collectLatest
                if (onEarpiece) {
                    Log.i(TAG, "Live's call to the speaker: ${requestEndpointChange(speaker)}")
                }
            }
        }
    }

    private companion object {
        const val TAG = "PrismLive"
        const val SCHEME = "prism"
        const val FINISH_MS = 3_000L
        /** How long Android may count a call that Telecom has let go of. */
        const val COUNTED_MS = 1_000L
        /** Outlasts the call. */
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        /** Whose call [AudioContext.liveTelecomCall] tells of. */
        var latest: LiveTelecom? = null
        const val SPEAKER_TRIES = 20
        const val SPEAKER_RETRY_MS = 250L
    }
}
