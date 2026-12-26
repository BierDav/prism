package at.quickme.prism.shared

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// The JVM's runner for test/ (`./gradlew :shared:jvmTest`): the
// JDK's HTTP server on loopback for the Ktor call, and ssh-keygen (on PATH)
// to verify SSHSIG signatures. JNA loads the host's librocky_prism_ffi for
// the replica from the resources the uniffi plugin adds.
class JvmTest {
    @Test
    fun sharedChecks() = runChecks(System.getenv("SSH_KEYGEN") ?: "ssh-keygen")
}

private fun runChecks(sshKeygen: String) {
    val served = Probe(name = "served", count = 42, tags = listOf("ktor"), note = "okhttp")
    val body = PrismShared.json.encodeToString(Probe.serializer(), served).toByteArray()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/probe") { exchange ->
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.createContext("/prism-events/json") { exchange ->
        val ok = exchange.requestHeaders.getFirst("Authorization") == "Bearer relay-token" &&
            exchange.requestURI.query == "since=1h"
        val stream = pushStreamLines.joinToString("\n", postfix = "\n").toByteArray()
        exchange.sendResponseHeaders(if (ok) 200 else 403, if (ok) stream.size.toLong() else -1)
        if (ok) exchange.responseBody.use { it.write(stream) } else exchange.close()
    }
    server.createContext("/prism-events,gmessages-phone/json") { exchange ->
        val ok = exchange.requestHeaders.getFirst("Authorization") == "Bearer relay-token" &&
            exchange.requestURI.rawPath == "/prism-events,gmessages-phone/json" && exchange.requestURI.query == "since=1h"
        val stream = multiTopicLines.joinToString("\n", postfix = "\n").toByteArray()
        exchange.sendResponseHeaders(if (ok) 200 else 400, if (ok) stream.size.toLong() else -1)
        if (ok) exchange.responseBody.use { it.write(stream) } else exchange.close()
    }
    server.createContext("/prism-events,refused/json") { exchange ->
        exchange.sendResponseHeaders(403, -1)
        exchange.close()
    }
    server.start()
    try {
        runBlocking {
            sharedTests("http://127.0.0.1:${server.address.port}/probe", served)
            approvalTests()
            hostFormatTests()
            apiTests("http://127.0.0.1:${server.address.port}")
            // librocky_prism_ffi from the resources (buildSrc/src/main/kotlin/generateBindings.kt).
            replicaTests(Files.createTempDirectory("replica-test").resolve("prism").toString())
        }
    } finally {
        server.stop(0)
    }
    sshSigTests(sshKeygen)
    extrasRetryTests()
    println("shared tests passed on the JVM: ${PrismShared.version()}")
}

/**
 * A refused extra topic is tried again once its time is up, while
 * prism-events' own connection is still open, and the reconnect resumes
 * since the last message seen.
 */
private fun extrasRetryTests() {
    val requests = Collections.synchronizedList(ArrayList<String>())
    val pool = Executors.newCachedThreadPool()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.executor = pool
    // prism-events alone: one message, then the connection stays open (ntfy's stream).
    server.createContext("/prism-events/json") { exchange ->
        requests.add("events " + exchange.requestURI.query)
        exchange.sendResponseHeaders(200, 0)
        try {
            exchange.responseBody.write(("""{"id":"a1","event":"message","topic":"prism-events","message":"x"}""" + "\n").toByteArray())
            exchange.responseBody.flush()
            Thread.sleep(30_000)
        } catch (e: Exception) {
            // The client went away, or the test is over.
        } finally {
            exchange.close()
        }
    }
    // The extra topic: refused the first time, allowed later (the ACL got fixed).
    server.createContext("/prism-events,later/json") { exchange ->
        val first = requests.none { it.startsWith("later") }
        requests.add("later " + exchange.requestURI.query)
        if (first) {
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
            return@createContext
        }
        val line = """{"id":"l1","event":"message","topic":"later","message":"hello"}""" + "\n"
        exchange.sendResponseHeaders(200, 0)
        try {
            exchange.responseBody.write(line.toByteArray())
            exchange.responseBody.flush()
            Thread.sleep(30_000)
        } catch (e: Exception) {
        } finally {
            exchange.close()
        }
    }
    server.start()
    try {
        runBlocking {
            val got = CompletableDeferred<String>()
            val stream = RelayStream({ "http://127.0.0.1:${server.address.port}" }, { "relay-token" }, since = "") {}
            stream.extrasRetrySeconds = 2
            stream.extraTopics = { listOf("later") }
            stream.onOther = { _, message -> got.complete(message) }
            val collecting = launch { stream.messages.collect {} }
            try {
                val message = withTimeout(15_000) { got.await() }
                check(message == "hello") { "extra topic after the retry: $message" }
            } finally {
                collecting.cancel()
            }
        }
        val seen = requests.toList()
        check(seen.size >= 3 && seen[0] == "later since=1h" && seen[1] == "events since=1h" && seen[2] == "later since=a1") {
            "refused, prism-events alone, then both again since the last message: $seen"
        }
    } finally {
        server.stop(0)
        pool.shutdownNow()
    }
}

/** Signatures from SshSig that `ssh-keygen -Y verify` accepts, and rejects when the message changed. */
private fun sshSigTests(sshKeygen: String) {
    val work = Files.createTempDirectory("sshsig-test").toFile()
    val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
    val approval = Approval(id = "x", title = "Run the backup", source = "david-server", requestedAt = 1, expiresAt = 2)
    for (round in 0 until 16) {
        val pair = generator.generateKeyPair()
        val point = ecPoint(pair.public as ECPublicKey)
        val (message, namespace) =
            if (round % 2 == 0) Approvals.message(approval.copy(id = "x$round")) to Approvals.NAMESPACE
            else Enrollment.message("host$round") to Enrollment.NAMESPACE
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(SshSig.signedData(message, namespace))
            sign()
        }
        val signers = File(work, "signers").apply { writeText("owner namespaces=\"$namespace\" ${SshSig.publicKeyLine(point)}\n") }
        val sig = File(work, "message.sig").apply { writeText(SshSig.armor(namespace, point, der)) }
        val msg = File(work, "message").apply { writeBytes(message) }
        val verified = verify(sshKeygen, signers, sig, msg, namespace)
        msg.writeBytes(message + 'x'.code.toByte())
        val tampered = verify(sshKeygen, signers, sig, msg, namespace)
        check(verified && !tampered) { "SSHSIG round $round (verified $verified, tampered verified $tampered)" }
    }
}

private fun verify(sshKeygen: String, signers: File, sig: File, msg: File, namespace: String): Boolean =
    ProcessBuilder(sshKeygen, "-Y", "verify", "-f", signers.path, "-I", "owner", "-n", namespace, "-s", sig.path)
        .redirectInput(msg).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0
