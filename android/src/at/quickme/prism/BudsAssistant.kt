// The Pixel Buds' touch and hold opens Prism (docs/pixel-buds.md). The buds
// send the hold over Google's assistant protocol (core/Gsound.kt) to whatever
// app holds their control and voice channels; the Google app lets go of them
// while it is not the digital assistant, and without anyone on them the buds
// play a declining chime. PrismAssistantService runs this while Prism is the
// digital assistant: Android binds the service only then. On every headset
// that offers both channels and connects (or is connected when Prism becomes
// the assistant), it opens the session as the Google app does; a hold then
// opens Prism's overlay, which listens as soon as it opens. Prism listens with
// its own microphone path (Voice.kt); the buds' stream, which a hold begins,
// is ended a few seconds later, as the Google app ends it once it stops
// listening, so the next hold begins a new one.
//
// BLUETOOTH_CONNECT is a runtime permission; as the Device Owner Prism grants
// it to itself (Dpc.setUp).

package at.quickme.prism

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.IntentCompat
import at.quickme.prism.core.Gsound
import java.io.IOException
import java.io.OutputStream
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "PrismBuds"

/** After a headset connects, the wait before Prism asks for its channels (its profiles come first). */
private const val CONNECT_DELAY_MS = 1500L

/** Tries per connection; the Google app may still hold the channels for a moment. */
private const val ATTEMPTS = 3
private const val RETRY_MS = 3000L

/** How long the buds' voice stream runs after a hold, as long as in the tests. */
private const val END_VOICE_MS = 3000L

@SuppressLint("MissingPermission") // permitted() before anything else
internal class BudsAssistant(private val context: Context, private val onHold: () -> Unit) {
    companion object {
        /** When the buds' last hold was taken (elapsed realtime): their chime opens the mic, not Prism's (Earcons.kt). */
        @Volatile
        var lastHold = 0L
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val links = ConcurrentHashMap<String, Link>()
    @Volatile private var running = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            // The channels are RFCOMM, on the classic link; an LE link (Fast Pair, LE Audio) coming or going leaves them.
            if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_BREDR) == BluetoothDevice.TRANSPORT_LE) return
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> main.postDelayed({ connect(device) }, CONNECT_DELAY_MS)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> links.remove(device.address)?.close()
            }
        }
    }

    private fun permitted() = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (running) return
        // The update that asks for BLUETOOTH_CONNECT can bind this service before anything else ran Dpc.setUp.
        if (!permitted()) Dpc.setUp(context)
        if (!permitted()) {
            Log.i(TAG, "no BLUETOOTH_CONNECT: the buds' hold stays with the buds")
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        running = true
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        // Sent by the Bluetooth stack, protected: no other app can send them.
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        // Headsets already connected: the ones playing audio.
        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                try {
                    proxy.connectedDevices.forEach(::connect)
                } finally {
                    adapter.closeProfileProxy(profile, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) = Unit
        }, BluetoothProfile.A2DP)
    }

    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacksAndMessages(null)
        try {
            context.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // never registered
        }
        links.values.forEach { it.close() }
        links.clear()
    }

    private fun connect(device: BluetoothDevice) {
        if (!running || links.containsKey(device.address)) return
        val uuids = try {
            device.uuids?.map { it.uuid }.orEmpty()
        } catch (e: SecurityException) {
            return
        }
        if (Gsound.CONTROL !in uuids || Gsound.VOICE !in uuids) return
        val link = Link(device)
        if (links.putIfAbsent(device.address, link) == null) link.start()
    }

    /** The session with one headset, on its own thread until the headset or Prism goes. */
    private inner class Link(private val device: BluetoothDevice) : Thread("PrismBuds") {
        @Volatile private var closed = false
        @Volatile private var control: BluetoothSocket? = null
        @Volatile private var voice: BluetoothSocket? = null
        private val endVoice = Runnable { send(Gsound.END_VOICE) }

        override fun run() {
            try {
                for (attempt in 1..ATTEMPTS) {
                    if (closed) return
                    try {
                        serve()
                        return
                    } catch (e: IOException) {
                        closeSockets()
                        if (closed) return
                        Log.i(TAG, "${device.address}: attempt $attempt: $e")
                        if (attempt < ATTEMPTS) sleep(RETRY_MS)
                    }
                }
            } catch (e: InterruptedException) {
                // closed
            } finally {
                closeSockets()
                links.remove(device.address, this)
            }
        }

        private fun serve() {
            val c = device.createRfcommSocketToServiceRecord(Gsound.CONTROL).also { control = it }
            c.connect()
            val v = device.createRfcommSocketToServiceRecord(Gsound.VOICE).also { voice = it }
            v.connect()
            // The buds' microphone, which Prism doesn't use: read and dropped.
            Thread({
                val buffer = ByteArray(1024)
                try {
                    val input = v.inputStream
                    do {
                        val read = input.read(buffer)
                    } while (read >= 0)
                } catch (e: IOException) {
                    // closed with the session
                }
            }, "PrismBudsVoice").start()

            val out = c.outputStream
            for ((frame, pause) in Gsound.opening(SystemClock.elapsedRealtime(), TimeZone.getDefault().id)) {
                write(out, frame)
                if (pause > 0) sleep(pause)
            }
            Log.i(TAG, "${device.address}: the buds' hold opens Prism")

            val input = c.inputStream
            while (!closed) {
                val frame = Gsound.read(input) ?: break
                if (!frame.isHold) continue
                write(out, Gsound.ACCEPT)
                lastHold = SystemClock.elapsedRealtime()
                main.post { if (running) onHold() }
                main.removeCallbacks(endVoice)
                main.postDelayed(endVoice, END_VOICE_MS)
            }
            if (!closed) Log.i(TAG, "${device.address}: session ended")
        }

        private fun write(out: OutputStream, frame: ByteArray) = synchronized(this) {
            out.write(frame)
            out.flush()
        }

        /** From the main thread: a write to a live socket takes no time. */
        private fun send(frame: ByteArray) {
            val out = try {
                control?.outputStream
            } catch (e: IOException) {
                null
            } ?: return
            try {
                write(out, frame)
            } catch (e: IOException) {
                Log.i(TAG, "${device.address}: $e")
            }
        }

        fun close() {
            closed = true
            main.removeCallbacks(endVoice)
            closeSockets()
            interrupt()
        }

        private fun closeSockets() {
            for (socket in listOf(control, voice)) {
                try {
                    socket?.close()
                } catch (e: IOException) {
                    // already closed
                }
            }
            control = null
            voice = null
        }
    }
}
