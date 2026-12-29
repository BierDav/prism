// Network.framework: whether there is a network path, and whether the internet
// works over Wi-Fi.

package at.quickme.prism.mac.wifi

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import platform.Network.nw_connection_cancel
import platform.Network.nw_connection_create
import platform.Network.nw_connection_receive
import platform.Network.nw_connection_send
import platform.Network.nw_connection_set_queue
import platform.Network.nw_connection_set_state_changed_handler
import platform.Network.nw_connection_start
import platform.Network.nw_connection_state_failed
import platform.Network.nw_connection_state_ready
import platform.Network.nw_connection_state_waiting
import platform.Network.nw_connection_t
import platform.Network.nw_content_context_create
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_parameters_copy_default_protocol_stack
import platform.Network.nw_parameters_create
import platform.Network.nw_parameters_set_required_interface_type
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_create_with_type
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_protocol_stack_set_transport_protocol
import platform.Network.nw_tcp_create_options
import platform.darwin.dispatch_data_apply
import platform.darwin.dispatch_data_create
import platform.darwin.dispatch_data_t
import platform.darwin.dispatch_queue_create

/** @property isExpensive what macOS says of a phone's hotspot */
data class NetworkPath(val isSatisfied: Boolean, val isExpensive: Boolean) {
    companion object {
        /** The path now and at every change, over any interface or [onlyWiFi]. */
        fun changes(onlyWiFi: Boolean = false): Flow<NetworkPath> = callbackFlow {
            val monitor = if (onlyWiFi) nw_path_monitor_create_with_type(nw_interface_type_wifi) else nw_path_monitor_create()
            nw_path_monitor_set_queue(monitor, dispatch_queue_create("at.quickme.prism.path", null))
            nw_path_monitor_set_update_handler(monitor) { path ->
                val isSatisfied = nw_path_get_status(path) == nw_path_status_satisfied
                trySend(NetworkPath(isSatisfied, isSatisfied && nw_path_is_expensive(path)))
            }
            nw_path_monitor_start(monitor)
            awaitClose { nw_path_monitor_cancel(monitor) }
        }
    }
}

private const val REQUEST = "GET /hotspot-detect.html HTTP/1.1\r\nHost: captive.apple.com\r\nUser-Agent: Prism\r\n" +
    "Cache-Control: no-cache\r\nPragma: no-cache\r\nConnection: close\r\n\r\n"

/**
 * Whether captive.apple.com answers "Success" within 5 s: a captive portal answers something else. A
 * plain connection, because NSURLSession can't be bound to Wi-Fi.
 */
suspend fun hasInternetOverWiFi(): Boolean {
    val answer = withTimeoutOrNull(5000) { answerOverWiFi("captive.apple.com", REQUEST).first() }.orEmpty()
    val status = answer.substringBefore("\r\n").split(' ')
    return status.first().startsWith("HTTP/1.") && status.getOrNull(1) == "200" && "Success" in answer.substringAfter("\r\n\r\n", "")
}

/**
 * Kotlin/Native wraps NW_PARAMETERS_DISABLE_PROTOCOL in another block, so Network.framework
 * leaves TLS on. Build the plain TCP stack explicitly. The default message context is another
 * sentinel that Kotlin/Native can't bridge, so create one for the request.
 */
internal class ProbeOptions {
    val parameters = nw_parameters_create().also {
        nw_protocol_stack_set_transport_protocol(nw_parameters_copy_default_protocol_stack(it), nw_tcp_create_options())
        nw_parameters_set_required_interface_type(it, nw_interface_type_wifi)
    }
    val context = nw_content_context_create("probe")
}

/** All that [host] answers on port 80 until it closes the connection, or "" if it can't be reached. */
private fun answerOverWiFi(host: String, request: String): Flow<String> = callbackFlow {
    val options = ProbeOptions()
    val connection = nw_connection_create(nw_endpoint_create_host(host, "80"), options.parameters)
    var received = ByteArray(0)

    fun receive(connection: nw_connection_t) {
        nw_connection_receive(connection, 1u, 65_536u) { data, _, isComplete, error ->
            received += data.bytes()
            if (isComplete || error != null || received.size > 65_536) trySend(received.decodeToString()) else receive(connection)
        }
    }

    nw_connection_set_queue(connection, dispatch_queue_create("at.quickme.prism.probe", null))
    nw_connection_set_state_changed_handler(connection) { state, _ ->
        when (state) {
            nw_connection_state_failed, nw_connection_state_waiting -> trySend("")
            nw_connection_state_ready ->
                nw_connection_send(connection, request.encodeToByteArray().dispatched(), options.context, true) { error ->
                    if (error == null) receive(connection) else trySend("")
                }
        }
    }
    nw_connection_start(connection)
    awaitClose { nw_connection_cancel(connection) }
}

/** Copied: without a destructor, libdispatch keeps its own copy. */
fun ByteArray.dispatched(): dispatch_data_t = usePinned { dispatch_data_create(it.addressOf(0), size.convert(), null, null) }

fun dispatch_data_t.bytes(): ByteArray {
    var bytes = ByteArray(0)
    if (this != null) {
        dispatch_data_apply(this) { _, _, part, size ->
            bytes += part!!.reinterpret<ByteVar>().readBytes(size.toInt())
            true
        }
    }
    return bytes
}
