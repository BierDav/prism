// The keys the NetBird adb endpoint (AdbEndpoint.kt) lets in, and its own
// TLS certificate. Pure JVM (android/test/AdbWireTest.kt).
//
// The allowlist is the setting `adb_keys`: adb public keys as in an
// `adbkey.pub` (base64 of adb's RSAPublicKey struct, then a comment), one per
// line. With TLS the host proves it holds the private key in the handshake
// (its certificate is self-signed, made from adbkey: adb's
// GenerateX509Certificate); what counts is the certificate's public key.
// Fingerprints are adb's: MD5 of the struct, as Android's "Allow USB
// debugging?" prompt shows them.

package at.quickme.prism.shell.adb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal class AdbKey(val modulus: BigInteger, val exponent: BigInteger, val fingerprint: String) {
    fun matches(key: PublicKey): Boolean = key is RSAPublicKey && key.modulus == modulus && key.publicExponent == exponent
}

internal object AdbKeys {
    /** adb's RSAPublicKey: len, n0inv, n[64], rr[64], exponent (little-endian 32-bit words). */
    private const val WORDS = 64
    private const val STRUCT_SIZE = 4 + 4 + WORDS * 4 + WORDS * 4 + 4

    /** The setting's keys, and how many lines were not keys. */
    fun parse(text: String): Pair<List<AdbKey>, Int> {
        val keys = ArrayList<AdbKey>()
        var bad = 0
        for (line in text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }) {
            val blob = try {
                Base64.getDecoder().decode(line.substringBefore(' ').substringBefore('\t'))
            } catch (e: IllegalArgumentException) {
                null
            }
            val key = blob?.let(::decode)
            if (key == null) bad++ else if (keys.none { it.fingerprint == key.fingerprint }) keys.add(key)
        }
        return keys to bad
    }

    fun decode(blob: ByteArray): AdbKey? {
        if (blob.size != STRUCT_SIZE || AdbWire.le32(blob, 0) != WORDS) return null
        val n = BigInteger(1, blob.copyOfRange(8, 8 + WORDS * 4).reversedArray())
        val e = BigInteger.valueOf(AdbWire.le32(blob, STRUCT_SIZE - 4).toLong() and 0xffffffffL)
        if (n.bitLength() != WORDS * 32 || !n.testBit(0) || e < BigInteger.valueOf(3) || !e.testBit(0)) return null
        // The struct must be the one adb makes from (n, e): no other bytes pass.
        if (!encode(n, e).contentEquals(blob)) return null
        return AdbKey(n, e, fingerprint(blob))
    }

    /** adb's struct for an RSA-2048 key; null for any other key. */
    fun encode(key: PublicKey): ByteArray? =
        if (key is RSAPublicKey && key.modulus.bitLength() == WORDS * 32) encode(key.modulus, key.publicExponent) else null

    private fun encode(n: BigInteger, e: BigInteger): ByteArray {
        val out = ByteArray(STRUCT_SIZE)
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32)
        val rr = BigInteger.ONE.shiftLeft(WORDS * 32 * 2).mod(n)
        AdbWire.putLe32(out, 0, WORDS)
        AdbWire.putLe32(out, 4, n0inv.toInt())
        littleEndian(n).copyInto(out, 8)
        littleEndian(rr).copyInto(out, 8 + WORDS * 4)
        AdbWire.putLe32(out, STRUCT_SIZE - 4, e.toInt())
        return out
    }

    private fun littleEndian(x: BigInteger): ByteArray {
        val be = x.toByteArray()
        val out = ByteArray(WORDS * 4)
        for (i in 0 until minOf(be.size, out.size)) out[i] = be[be.size - 1 - i]
        return out
    }

    fun fingerprint(blob: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(blob).joinToString(":") { "%02X".format(it) }

    /** For the log: adb's fingerprint of an RSA-2048 key, else the SHA-256 of any other key. */
    fun describe(key: PublicKey?): String {
        if (key == null) return "no key"
        encode(key)?.let { return "adb key " + fingerprint(it) }
        return key.algorithm + " key sha256:" + MessageDigest.getInstance("SHA-256").digest(key.encoded).joinToString("") { "%02x".format(it) }
    }

    // --- The endpoint's own certificate ---

    /**
     * A fresh P-256 key and a self-signed certificate for it, made at each
     * start of the server. The host doesn't check it (adb's client accepts
     * any server certificate, as with wireless debugging).
     */
    fun serverIdentity(now: Date = Date()): Pair<KeyPair, X509Certificate> {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val ecdsaSha256 = seq(byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02))
        val name = seq(set(seq(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) + tlv(0x0c, "prism_shell".toByteArray()))))
        // DER allows the leading 0 only before a set high bit; adb's TLS refuses the certificate otherwise.
        val serial = ByteArray(9).also { SecureRandom().nextBytes(it); it[0] = 0; it[1] = (it[1].toInt() or 0x80).toByte() }
        val day = 24 * 3600_000L
        val tbs = seq(
            tlv(0xa0, tlv(0x02, byteArrayOf(2))),
            tlv(0x02, serial),
            ecdsaSha256,
            name,
            seq(time(Date(now.time - day)), time(Date(now.time + 365 * day))),
            name,
            kp.public.encoded,
        )
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(kp.private)
            update(tbs)
            sign()
        }
        val der = seq(tbs, ecdsaSha256, tlv(0x03, byteArrayOf(0) + sig))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        return kp to cert
    }

    private fun time(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, f.format(d).toByteArray(Charsets.US_ASCII))
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))

    private fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))

    private fun concat(parts: Array<out ByteArray>): ByteArray = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            else -> { out.write(0x82); out.write(n ushr 8); out.write(n and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }
}
