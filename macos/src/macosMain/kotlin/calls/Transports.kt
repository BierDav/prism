// The two ways a phone reaches this Mac: TCP, and an L2CAP channel of
// Bluetooth LE.

package at.quickme.prism.mac.calls

import at.quickme.prism.mac.SerialQueue
import at.quickme.prism.mac.onMain
import at.quickme.prism.mac.wifi.bytes
import at.quickme.prism.mac.wifi.dispatched
import at.quickme.prism.mac.withLock
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.CoreBluetooth.CBL2CAPChannel
import platform.CoreFoundation.CFErrorCopyDescription
import platform.CoreFoundation.CFRunLoopGetCurrent
import platform.CoreFoundation.CFRunLoopPerformBlock
import platform.CoreFoundation.CFRunLoopRef
import platform.CoreFoundation.CFRunLoopStop
import platform.CoreFoundation.CFRunLoopWakeUp
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSInputStream
import platform.Foundation.NSLock
import platform.Foundation.NSMachPort
import platform.Foundation.NSOutputStream
import platform.Foundation.NSQualityOfServiceUserInteractive
import platform.Foundation.NSRunLoop
import platform.Foundation.NSStream
import platform.Foundation.NSStreamDelegateProtocol
import platform.Foundation.NSStreamEvent
import platform.Foundation.NSStreamEventEndEncountered
import platform.Foundation.NSStreamEventErrorOccurred
import platform.Foundation.NSStreamEventHasBytesAvailable
import platform.Foundation.NSStreamEventHasSpaceAvailable
import platform.Foundation.NSThread
import platform.Foundation.distantFuture
import platform.Foundation.runMode
import platform.Network.NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT
import platform.Network.NW_PARAMETERS_DISABLE_PROTOCOL
import platform.Network.nw_connection_cancel
import platform.Network.nw_connection_copy_endpoint
import platform.Network.nw_connection_receive
import platform.Network.nw_connection_send
import platform.Network.nw_connection_set_queue
import platform.Network.nw_connection_set_state_changed_handler
import platform.Network.nw_connection_start
import platform.Network.nw_connection_state_cancelled
import platform.Network.nw_connection_state_failed
import platform.Network.nw_connection_state_ready
import platform.Network.nw_connection_t
import platform.Network.nw_endpoint_get_hostname
import platform.Network.nw_error_copy_cf_error
import platform.Network.nw_error_t
import platform.Network.nw_listener_cancel
import platform.Network.nw_listener_create_with_port
import platform.Network.nw_listener_set_new_connection_handler
import platform.Network.nw_listener_set_queue
import platform.Network.nw_listener_set_state_changed_handler
import platform.Network.nw_listener_start
import platform.Network.nw_listener_state_failed
import platform.Network.nw_listener_state_ready
import platform.Network.nw_parameters_create_secure_tcp
import platform.Network.nw_tcp_options_set_enable_keepalive
import platform.Network.nw_tcp_options_set_keepalive_count
import platform.Network.nw_tcp_options_set_keepalive_idle_time
import platform.Network.nw_tcp_options_set_keepalive_interval
import platform.Network.nw_tcp_options_set_no_delay
import platform.darwin.NSObject

private val nw_error_t.text: String get() = this?.let { CFBridgingRelease(CFErrorCopyDescription(nw_error_copy_cf_error(it))) as? String } ?: "unknown error"

/** Listens for the phone on [CallProtocol.PORT]. The callbacks run on [queue]. */
class CallListener(private val queue: SerialQueue, onState: (problem: String?) -> Unit, onTransport: (CallTransport) -> Unit) {
    private val listener = nw_listener_create_with_port(
        CallProtocol.PORT.toString(),
        nw_parameters_create_secure_tcp(NW_PARAMETERS_DISABLE_PROTOCOL) { tcp ->
            nw_tcp_options_set_no_delay(tcp, true)
            nw_tcp_options_set_enable_keepalive(tcp, true)
            nw_tcp_options_set_keepalive_idle_time(tcp, 10u)
            nw_tcp_options_set_keepalive_interval(tcp, 5u)
            nw_tcp_options_set_keepalive_count(tcp, 3u)
        },
    )

    init {
        nw_listener_set_queue(listener, queue.queue)
        nw_listener_set_new_connection_handler(listener) { connection -> onTransport(TcpTransport(connection)) }
        nw_listener_set_state_changed_handler(listener) { state, error ->
            when (state) {
                nw_listener_state_ready -> onState(null)
                nw_listener_state_failed -> onState(error.text)
            }
        }
        nw_listener_start(listener)
    }

    fun cancel() = nw_listener_cancel(listener)
}

private class TcpTransport(private val connection: nw_connection_t) : CallTransport {
    override val peer = nw_endpoint_get_hostname(nw_connection_copy_endpoint(connection))?.toKString() ?: "?"
    override val isBluetooth = false

    // All of this belongs to the queue, on which the link writes too.
    override var backlog = 0
        private set
    private var isFinished = false
    private var closed: (String) -> Unit = {}

    override fun start(queue: SerialQueue, ready: () -> Unit, received: (ByteArray) -> Unit, closed: (String) -> Unit) {
        this.closed = closed
        nw_connection_set_queue(connection, queue.queue)
        nw_connection_set_state_changed_handler(connection) { state, error ->
            when (state) {
                nw_connection_state_ready -> {
                    ready()
                    receive(received)
                }
                nw_connection_state_failed -> cancel("failed: ${error.text}")
                nw_connection_state_cancelled -> cancel("cancelled")
            }
        }
        nw_connection_start(connection)
    }

    private fun receive(received: (ByteArray) -> Unit) {
        nw_connection_receive(connection, 1u, 65_536u) { data, _, isComplete, error ->
            data.bytes().takeIf { it.isNotEmpty() }?.let(received)
            when {
                error != null -> cancel("receive: ${error.text}")
                isComplete -> cancel("the phone closed it")
                !isFinished -> receive(received)
            }
        }
    }

    override fun write(data: ByteArray) {
        backlog += data.size
        nw_connection_send(connection, data.dispatched(), NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, true) { error ->
            backlog -= data.size
            if (error != null) cancel("send: ${error.text}")
        }
    }

    override fun cancel(reason: String) {
        if (isFinished) return
        isFinished = true
        nw_connection_cancel(connection)
        closed(reason)
        // The handlers hold this object, and the connection holds the handlers.
        nw_connection_set_state_changed_handler(connection, null)
    }
}

/** The channel's streams run on a thread of their own. What they read goes to the link's queue. */
class L2capTransport(private val channel: CBL2CAPChannel, override val peer: String) : CallTransport {
    override val isBluetooth = true

    /** Called on the main thread when it is closed. */
    var onFinished: (reason: String) -> Unit = {}

    private val input: NSInputStream = channel.inputStream!!
    private val output: NSOutputStream = channel.outputStream!!
    private val lock = NSLock()
    private var outgoing = ByteArray(0)
    private var isFinished = false
    private var loop: CFRunLoopRef? = null
    private var queue: SerialQueue? = null
    private var received: (ByteArray) -> Unit = {}
    private var closed: (String) -> Unit = {}

    /** Belongs to the streams' thread. */
    private var isStopped = false
    private val events = Events { stream, event -> handle(stream, event) }

    override val backlog: Int get() = lock.withLock { outgoing.size }

    override fun start(queue: SerialQueue, ready: () -> Unit, received: (ByteArray) -> Unit, closed: (String) -> Unit) {
        lock.withLock {
            this.queue = queue
            this.received = received
            this.closed = closed
        }
        NSThread { run(queue, ready) }.apply {
            name = "prism.calls.l2cap"
            qualityOfService = NSQualityOfServiceUserInteractive
            start()
        }
    }

    private fun run(queue: SerialQueue, ready: () -> Unit) {
        val runLoop = NSRunLoop.currentRunLoop
        val isCancelled = lock.withLock {
            loop = CFRunLoopGetCurrent()
            isFinished
        }
        if (isCancelled) return
        // Keeps the run loop alive whatever the streams do.
        runLoop.addPort(NSMachPort(), NSDefaultRunLoopMode)
        val streams = listOf<NSStream>(input, output)
        for (stream in streams) {
            stream.delegate = events
            stream.scheduleInRunLoop(runLoop, NSDefaultRunLoopMode)
            stream.open()
        }
        queue.async(ready)
        while (!isStopped) runLoop.runMode(NSDefaultRunLoopMode, NSDate.distantFuture)
        for (stream in streams) {
            stream.delegate = null
            stream.removeFromRunLoop(runLoop, NSDefaultRunLoopMode)
            stream.close()
        }
    }

    private fun onStreams(loop: CFRunLoopRef, action: () -> Unit) {
        CFRunLoopPerformBlock(loop, kCFRunLoopDefaultMode, action)
        CFRunLoopWakeUp(loop)
    }

    override fun write(data: ByteArray) {
        val loop = lock.withLock {
            if (isFinished) return@withLock null
            outgoing += data
            loop
        }
        loop?.let { onStreams(it, ::flush) }
    }

    /** As much as the stream takes. */
    private fun flush() {
        while (output.hasSpaceAvailable) {
            val chunk = lock.withLock { outgoing.copyOf(minOf(outgoing.size, 4096)) }
            if (chunk.isEmpty()) return
            val written = chunk.asUByteArray().usePinned { output.write(it.addressOf(0), chunk.size.toULong()) }.toInt()
            if (written <= 0) {
                if (written < 0) cancel("write: ${output.streamError?.localizedDescription ?: "failed"}")
                return
            }
            lock.withLock { outgoing = outgoing.copyOfRange(minOf(written, outgoing.size), outgoing.size) }
        }
    }

    private fun read() {
        val part = UByteArray(4096)
        var data = ByteArray(0)
        while (input.hasBytesAvailable) {
            val count = part.usePinned { input.read(it.addressOf(0), part.size.toULong()) }.toInt()
            if (count < 0) cancel("read: ${input.streamError?.localizedDescription ?: "failed"}")
            if (count <= 0) break
            data += part.asByteArray().copyOf(count)
        }
        val (queue, received) = lock.withLock { queue to received }
        if (data.isNotEmpty()) queue?.async { received(data) }
    }

    private fun handle(stream: NSStream, event: NSStreamEvent) {
        when (event) {
            NSStreamEventHasBytesAvailable -> read()
            NSStreamEventHasSpaceAvailable -> flush()
            NSStreamEventEndEncountered -> cancel("the phone closed the channel")
            NSStreamEventErrorOccurred -> cancel("stream error: ${stream.streamError?.localizedDescription ?: "unknown"}")
        }
    }

    override fun cancel(reason: String) {
        val isFirst = lock.withLock { !isFinished.also { isFinished = true } }
        if (!isFirst) return
        val (loop, queue, closed) = lock.withLock {
            outgoing = ByteArray(0)
            Triple(loop, queue, closed)
        }
        loop?.let {
            onStreams(it) {
                isStopped = true
                CFRunLoopStop(it)
            }
        }
        queue?.async { closed(reason) }
        onMain { onFinished(reason) }
    }
}

private class Events(private val handle: (NSStream, NSStreamEvent) -> Unit) : NSObject(), NSStreamDelegateProtocol {
    override fun stream(aStream: NSStream, handleEvent: NSStreamEvent) = handle(aStream, handleEvent)
}
