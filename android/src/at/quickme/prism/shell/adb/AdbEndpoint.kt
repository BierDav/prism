// The shell server's adb endpoint on NetBird: TCP 15555 on the phone's
// NetBird address only, so the cluster's adb server can `adb connect
// <NetBird IP>:15555` and see an ordinary device, while adbd itself listens
// only for wireless debugging (TLS, on trusted Wi-Fi) and nothing listens on
// 5555. It is a network-facing root-equivalent shell (uid 2000), so:
//
//  - It listens only while Prism hands it at least one allowed key and the
//    phone's NetBird address, and only while that address sits on a tun
//    interface (a VPN's; checked every 10 s), never on a wildcard address. A
//    new address moves it; no address stops it and ends its connections.
//  - Connections come from 100.64.0.0/10 (NetBird) only.
//  - Before TLS only the host's CNXN and STLS are accepted (AdbWire.handshake),
//    as adbd does for wireless debugging. TLS 1.3 only, with a client
//    certificate whose public key is in the setting `adb_keys` (AdbKeys);
//    any other key fails the handshake, without a prompt. No service runs
//    before TLS. Every refusal is logged (tag PrismAdb) with the peer and,
//    for a key, its adb fingerprint.
//  - Limits: 4 handshakes at a time, each done within 10 s; 4 connections;
//    64 streams each (AdbConnection); packets of at most 256 KiB (4 KiB
//    before TLS); a malformed packet ends the connection.
//
// The key rotation is a settings change: Prism hands the new keys over
// (PRISM_SET_ADB), and connections with a key no longer allowed end.

package at.quickme.prism.shell.adb

import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

internal class AdbEndpoint(private val banner: String) {
    companion object {
        private const val TAG = "PrismAdb"
        const val PORT = 15555
        private const val MAX_CONNECTIONS = 4
        private const val MAX_HANDSHAKES = 4
        private const val HANDSHAKE_MS = 10_000L
        private const val CHECK_MS = 10_000L
        private const val ALIAS = "prism_shell"

        /** A dotted-quad NetBird address (100.64.0.0/10), or null. */
        fun netbirdAddress(ip: String): Inet4Address? {
            if (!Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(ip)) return null
            val a = try {
                InetAddress.getByName(ip) as? Inet4Address
            } catch (e: IOException) {
                null
            } ?: return null
            return a.takeIf { inNetbird(it) }
        }

        fun inNetbird(a: InetAddress): Boolean {
            val b = a.address
            return a is Inet4Address && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
        }
    }

    /** Configuration and the listener: one thread, so they never race. */
    private val control: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "prism-adb").apply { isDaemon = true }
    }

    @Volatile private var keys: List<AdbKey> = emptyList()
    private var wantedIp = "" // control thread
    private var server: ServerSocket? = null // control thread
    private var boundIp = "" // control thread
    private val connections = HashSet<AdbConnection>() // guarded by itself
    private val handshakes = Semaphore(MAX_HANDSHAKES)

    private val tls: SSLSocketFactory by lazy {
        val (kp, cert) = AdbKeys.serverIdentity()
        SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(Identity(kp.private, cert)), arrayOf<TrustManager>(Allowlist()), SecureRandom())
        }.socketFactory
    }

    init {
        control.scheduleWithFixedDelay(::update, CHECK_MS, CHECK_MS, TimeUnit.MILLISECONDS)
    }

    /** From Prism: the setting `adb_keys` and the phone's NetBird address ("" while NetBird is down). */
    fun configure(keysText: String, ip: String) {
        control.execute {
            val (k, bad) = AdbKeys.parse(keysText)
            if (bad > 0) Log.w(TAG, "$bad lines of adb_keys are not adb public keys; ignored")
            if (k.map { it.fingerprint } != keys.map { it.fingerprint }) {
                Log.i(TAG, if (k.isEmpty()) "no adb keys allowed" else "allowed adb keys: " + k.joinToString { it.fingerprint })
            }
            keys = k
            wantedIp = ip
            val gone = synchronized(connections) { connections.filter { c -> k.none { it.fingerprint == c.key.fingerprint } } }
            for (c in gone) {
                Log.i(TAG, "${c.peer}: its key ${c.key.fingerprint} is no longer allowed")
                c.close()
            }
            update()
        }
    }

    /** Listens on the wanted address, or stops; on the control thread. */
    private fun update() {
        val want = if (keys.isEmpty()) null else netbirdAddress(wantedIp)?.takeIf(::onTunnel)
        val ip = want?.hostAddress ?: ""
        val s = server
        if (ip == boundIp && (want == null || (s != null && !s.isClosed))) return
        if (s != null) {
            closeQuietly(s)
            server = null
            Log.i(TAG, "stopped listening on $boundIp:$PORT")
            val all = synchronized(connections) { ArrayList(connections) }
            all.forEach { it.close() }
        }
        boundIp = ""
        if (want == null) return
        val fresh = ServerSocket()
        try {
            fresh.reuseAddress = true
            fresh.bind(InetSocketAddress(want, PORT), 16)
        } catch (e: IOException) {
            closeQuietly(fresh)
            Log.w(TAG, "can't listen on $ip:$PORT: ${e.message}") // again in 10 s
            return
        }
        server = fresh
        boundIp = ip
        Log.i(TAG, "listening on $ip:$PORT")
        AdbServices.thread("prism-adb-accept") { accept(fresh) }
    }

    /** Whether [a] is on a VPN's tun interface (NetBird's), not on Wi-Fi or mobile data (CGNAT uses 100.64/10 too). */
    private fun onTunnel(a: Inet4Address): Boolean = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { ni ->
            ni.isUp && ni.name.startsWith("tun") && ni.inetAddresses.toList().contains(a)
        }
    } catch (e: IOException) {
        false
    }

    private fun accept(server: ServerSocket) {
        while (true) {
            val c = try {
                server.accept()
            } catch (e: IOException) {
                return // closed by update()
            }
            val from = c.inetAddress
            if (!inNetbird(from)) {
                Log.w(TAG, "refused ${from.hostAddress}: not a NetBird address")
                closeQuietly(c)
                continue
            }
            if (!handshakes.tryAcquire()) {
                Log.w(TAG, "refused ${from.hostAddress}: $MAX_HANDSHAKES handshakes already running")
                closeQuietly(c)
                continue
            }
            AdbServices.thread("prism-adb-conn") { serve(c) }
        }
    }

    /** One connection: the handshake (holding a handshake slot), then its streams. */
    private fun serve(c: Socket) {
        val peer = "${c.inetAddress.hostAddress}:${c.port}"
        val deadline = control.schedule({ closeQuietly(c) }, HANDSHAKE_MS, TimeUnit.MILLISECONDS)
        var slot = true
        var conn: AdbConnection? = null
        try {
            c.tcpNoDelay = true
            c.soTimeout = HANDSHAKE_MS.toInt()
            val hello = AdbWire.handshake(c.getInputStream(), c.getOutputStream())
            val s = tls.createSocket(c, c.inetAddress.hostAddress, c.port, true) as SSLSocket
            s.useClientMode = false
            s.needClientAuth = true
            s.enabledProtocols = arrayOf("TLSv1.3")
            s.startHandshake()
            val presented = s.session.peerCertificates.firstOrNull()?.publicKey
            val key = keys.firstOrNull { presented != null && it.matches(presented) }
                ?: throw SSLException("no allowed key after the handshake") // the allowlist changed meanwhile
            deadline.cancel(false)
            s.soTimeout = 0
            c.soTimeout = 0
            val connection = AdbConnection(s, hello, peer, key, banner)
            synchronized(connections) {
                if (connections.size >= MAX_CONNECTIONS) {
                    Log.w(TAG, "refused $peer: $MAX_CONNECTIONS connections already")
                    connection.close()
                    return
                }
                connections.add(connection)
            }
            conn = connection
            handshakes.release()
            slot = false
            Log.i(TAG, "$peer connected with adb key ${key.fingerprint}")
            connection.run()
        } catch (e: AdbProtocolException) {
            Log.w(TAG, "refused $peer before TLS: ${e.message}")
        } catch (e: SSLException) {
            Log.w(TAG, "refused $peer: TLS: ${e.message}")
        } catch (e: IOException) {
            if (conn == null) Log.w(TAG, "refused $peer: ${e.javaClass.simpleName} ${e.message ?: ""} in the handshake")
        } finally {
            deadline.cancel(false)
            if (slot) handshakes.release()
            conn?.let { synchronized(connections) { connections.remove(it) } }
            closeQuietly(c)
        }
    }

    /** Only allowed adb keys, whatever their certificate says otherwise (adb's are self-signed). */
    private inner class Allowlist : X509ExtendedTrustManager() {
        private fun check(chain: Array<out X509Certificate>?, who: String?) {
            val k = chain?.firstOrNull()?.publicKey
            if (k == null || keys.none { it.matches(k) }) {
                Log.w(TAG, "refused ${AdbKeys.describe(k)} from ${who ?: "?"}")
                throw CertificateException("this key is not allowed")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
            check(chain, socket?.inetAddress?.hostAddress)

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
            check(chain, engine?.peerHost)

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain, null)

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
            throw CertificateException("server only")

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
            throw CertificateException("server only")

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("server only")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Our P-256 certificate (AdbKeys.serverIdentity). */
    private class Identity(private val key: PrivateKey, private val cert: X509Certificate) : X509ExtendedKeyManager() {
        private fun alias(keyType: String?) = if (keyType == null || keyType.startsWith("EC")) ALIAS else null

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = alias(keyType)

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(keyType)

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = alias(keyType)?.let { arrayOf(it) }

        override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(cert) else null

        override fun getPrivateKey(alias: String?) = if (alias == ALIAS) key else null

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }
}
