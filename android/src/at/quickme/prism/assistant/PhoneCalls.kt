// Phone calls Prism places for the owner: the assistant's call_phone, a spoken
// "call Mama" (LocalActionExecutor.kt), a card's call button, and a call the
// Mac asks for (Calls.kt). Telecom's placeCall, which needs no window in
// front: Live runs with the overlay closed. While Live runs it makes way for
// the call (LiveCall.handOver, core/PhoneHandoff.kt).
//
// placeCall says nothing about a call that Telecom refuses or that fails (no
// service), so a call counts as placed only once the phone dials it.

package at.quickme.prism.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.telecom.TelecomManager
import at.quickme.prism.Log
import at.quickme.prism.AudioContext
import at.quickme.prism.assistant.core.LineState
import at.quickme.prism.assistant.core.PhoneCallWatch
import at.quickme.prism.assistant.core.PhoneLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object PhoneCalls {
    private const val TAG = "PrismCalls"

    /** One call is asked for at a time: the next once the phone took this one, or didn't. */
    private val placing = Mutex()

    /** Calls [number]; throws, saying so, when the phone didn't take the call. */
    @SuppressLint("MissingPermission") // CALL_PHONE: Grants.require
    suspend fun place(c: Context, number: String) {
        Grants.require(c, Manifest.permission.CALL_PHONE)
        val app = c.applicationContext
        val dial = { app.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", number, null), Bundle()) }
        val placed = placing.withLock {
            LiveCall.handOver(app, dial) ?: run {
                val line = line(app)
                // In a call already (the owner confirmed this one): that one doesn't tell whether this one began.
                val another = line.state() != LineState.Idle
                dial()
                another || line.follow(PhoneCallWatch(line.now())) { it != PhoneCallWatch.Step.Starting } == PhoneCallWatch.Step.OnCall
            }
        }
        Log.i(TAG, "a call was asked for, placed=$placed")
        if (!placed) throw IllegalStateException(NOT_PLACED)
        launchedAt = SystemClock.elapsedRealtime()
    }

    /** The phone's calls, read off the main thread (AudioContext). */
    fun line(app: Context) = object : PhoneLine {
        override suspend fun state() = withContext(Dispatchers.IO) { AudioContext.line(app) }
        override suspend fun microphoneBusy() = withContext(Dispatchers.IO) { AudioContext.voiceRecording(app) }
        override fun now() = SystemClock.elapsedRealtime()
        override suspend fun changed(ms: Long) {
            withTimeoutOrNull(ms) { AudioContext.state.drop(1).first() }
        }
    }

    private const val NOT_PLACED = "The phone didn't place the call: it didn't go through."
}
