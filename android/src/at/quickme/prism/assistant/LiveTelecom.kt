// Live as a call Android knows (Telecom's transactional calls, Android 14+),
// so that headsets treat it as one. Pixel Buds' "Tap to mute and unmute"
// (the Pixel Buds app) works only during a call: Pixel's dcservice, an
// InCallService that includes self-managed calls, syncs the call's mute with
// the buds and turns a tap into InCallService.setMuted, which reaches the
// call as onMuteStateChanged. Without a call the tap is a media play/pause
// (LE Audio's media control): it resumed the last player, whose focus
// ended Live (docs/pixel-buds.md, "Tap to mute in Live").
//
// The call only carries state: Live keeps its own audio (LiveConversation),
// its notification and its foreground service (LiveCall.kt). Telecom's
// mute and Live's go together both ways; a disconnect from elsewhere (a
// car, a watch, another call) ends Live.

package at.quickme.prism.assistant

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.CallAttributes
import android.telecom.CallControl
import android.telecom.CallControlCallback
import android.telecom.CallEndpoint
import android.telecom.CallEventCallback
import android.telecom.CallException
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.annotation.RequiresApi
import at.quickme.prism.AudioContext
import java.util.function.Consumer

/** Live's call in Telecom while [LiveCall] runs one; does nothing before Android 14. Main thread. */
internal class LiveTelecom(
    private val context: Context,
    /** Telecom's mute changed (the buds' tap, a watch, a car). */
    private val onMute: (Boolean) -> Unit,
    /** Telecom ended the call (another call, a car's or watch's hang up). */
    private val onDisconnect: () -> Unit,
) {
    private var control: Any? = null
    private var ended = false
    /** The mute Live asked for before the call was up: sent once it is. */
    private var pendingMute: Boolean? = null

    /** Whether the call is up in Telecom: then Telecom holds the call's audio focus, not Live. */
    var up = false
        private set

    fun start() {
        if (ended || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        try {
            add()
        } catch (e: RuntimeException) {
            // No call: Live runs as before, without the buds' tap to mute.
            Log.w(TAG, "Live's call not added to Telecom", e)
            setUp(false)
        }
    }

    /** Live's own mute (its button, the notification): Telecom's follows, and with it the buds'. */
    fun mute(on: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || ended) return
        val call = control as? CallControl
        if (call == null) {
            pendingMute = on
            return
        }
        call.requestMuteState(on, context.mainExecutor, failure("mute=$on"))
    }

    fun end() {
        if (ended) return
        ended = true
        setUp(false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        (control as? CallControl)?.disconnect(DisconnectCause(DisconnectCause.LOCAL), context.mainExecutor, failure("disconnect"))
        control = null
    }

    private fun setUp(value: Boolean) {
        up = value
        AudioContext.liveTelecomCall = value
    }

    @SuppressLint("MissingPermission") // MANAGE_OWN_CALLS, a normal permission, in the manifest
    // CAPABILITY_SELF_MANAGED: deprecated in Android 17's SDK, still what
    // Telecom asks of a transactional call's account on Android 14 to 16 (as
    // androidx.core.telecom registers it).
    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun add() {
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return
        val handle = PhoneAccountHandle(ComponentName(context, LiveCallService::class.java), ACCOUNT)
        telecom.registerPhoneAccount(
            PhoneAccount.builder(handle, "Live with Prism")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED or PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS)
                .setSupportedUriSchemes(listOf(SCHEME))
                .build(),
        )
        val attributes = CallAttributes.Builder(handle, CallAttributes.DIRECTION_OUTGOING, "Live with Prism", Uri.fromParts(SCHEME, "live", null))
            .setCallType(CallAttributes.AUDIO_CALL)
            // No hold: another call disconnects Live's, as a phone call ends Live anyway.
            .setCallCapabilities(0)
            .build()
        // Up from the request on: Telecom takes the call's audio focus as the
        // call starts, before it says the call is active, and Live must not
        // take that loss for another app's.
        setUp(true)
        telecom.addCall(attributes, context.mainExecutor, object : OutcomeReceiver<CallControl, CallException> {
            override fun onResult(call: CallControl) {
                if (ended) {
                    call.disconnect(DisconnectCause(DisconnectCause.LOCAL), context.mainExecutor, failure("disconnect"))
                    return
                }
                control = call
                call.setActive(context.mainExecutor, object : OutcomeReceiver<Void, CallException> {
                    override fun onResult(result: Void?) {
                        if (ended) return
                        Log.i(TAG, "Live is a call in Telecom")
                        pendingMute?.let { mute(it) }
                        pendingMute = null
                    }

                    override fun onError(error: CallException) {
                        Log.w(TAG, "Live's call didn't go active (${error.code})", error)
                    }
                })
            }

            override fun onError(error: CallException) {
                Log.w(TAG, "Telecom didn't add Live's call (${error.code})", error)
                if (!ended) setUp(false)
            }
        }, controls, events)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun failure(what: String) = object : OutcomeReceiver<Void, CallException> {
        override fun onResult(result: Void?) {}
        override fun onError(error: CallException) {
            Log.w(TAG, "Telecom: $what failed (${error.code})", error)
        }
    }

    @get:RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private val controls by lazy {
        object : CallControlCallback {
            override fun onSetActive(wasCompleted: Consumer<Boolean>) = wasCompleted.accept(!ended)
            // Asked to hold (another call): Live has no hold, it ends.
            override fun onSetInactive(wasCompleted: Consumer<Boolean>) {
                wasCompleted.accept(true)
                disconnected("inactive")
            }
            override fun onAnswer(videoState: Int, wasCompleted: Consumer<Boolean>) = wasCompleted.accept(false)
            override fun onDisconnect(cause: DisconnectCause, wasCompleted: Consumer<Boolean>) {
                wasCompleted.accept(true)
                disconnected("disconnect ${cause.code}")
            }
            override fun onCallStreamingStarted(wasCompleted: Consumer<Boolean>) = wasCompleted.accept(false)
        }
    }

    @get:RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private val events by lazy {
        object : CallEventCallback {
            override fun onMuteStateChanged(isMuted: Boolean) {
                if (ended) return
                Log.i(TAG, "Telecom mute=$isMuted")
                onMute(isMuted)
            }
            override fun onCallEndpointChanged(endpoint: CallEndpoint) {}
            override fun onAvailableCallEndpointsChanged(endpoints: List<CallEndpoint>) {}
            override fun onCallStreamingFailed(reason: Int) {}
            override fun onEvent(event: String, extras: android.os.Bundle) {}
        }
    }

    private fun disconnected(why: String) {
        if (ended) return
        Log.i(TAG, "Telecom ended Live's call: $why")
        ended = true
        control = null
        setUp(false)
        onDisconnect()
    }

    private companion object {
        const val TAG = "PrismLive"
        const val ACCOUNT = "live"
        const val SCHEME = "prism"
    }
}
