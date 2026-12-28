package at.quickme.prism.mac

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HttpAnswer(val status: Int, val body: ByteArray)

/** Any status is an answer. Only a connection that failed throws. */
suspend fun http(
    method: String,
    url: NSURL,
    headers: Map<String, String> = emptyMap(),
    body: ByteArray? = null,
    timeoutSeconds: Int = 30,
): HttpAnswer {
    val request = NSMutableURLRequest(url)
    request.setTimeoutInterval(timeoutSeconds.toDouble())
    request.setHTTPMethod(method)
    headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
    body?.let { request.setHTTPBody(it.toNSData()) }
    return suspendCancellableCoroutine { waiting ->
        val task = NSURLSession.sharedSession.dataTaskWithRequest(request) { data, response, error ->
            if (error != null) {
                waiting.resumeWithException(Problem(error.localizedDescription))
            } else {
                val status = (response as? NSHTTPURLResponse)?.statusCode ?: 0L
                waiting.resume(HttpAnswer(status.toInt(), data?.toByteArray() ?: ByteArray(0)))
            }
        }
        waiting.invokeOnCancellation { task.cancel() }
        task.resume()
    }
}
