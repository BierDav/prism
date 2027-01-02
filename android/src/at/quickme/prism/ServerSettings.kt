// Signed, encrypted settings bundles published by Fleet to Prism hosts
// (android/publish.py, worker/src/android_settings.rs):
//
//   GET /v1/android/settings   (from every configured Prism host)
//
// Each bundle is signed with the publisher's pinned P-256 key
// (`settings_signer`), encrypted for this device with its AES-256 key
// (`settings_key`), and carries a strictly increasing `revision`. The phone
// fetches from all reachable hosts, selects the highest valid revision, and
// applies it atomically into Settings.provision. A stale host can never roll
// back newer settings, and enrollment-only keys are never overwritten.

package at.quickme.prism

import android.content.Context
import at.quickme.prism.assistant.PrismHosts
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal data class VerifiedSettings(val revision: Long, val values: Map<String, String?>)

internal object SettingsBundle {
    private const val MAX_BODY = 64 * 1024
    private const val MAX_VALUE_BYTES = 4096
    private val DEVICE_PATTERN = Regex("[a-z0-9][a-z0-9-]{0,62}")
    private val strictJson = Json { ignoreUnknownKeys = false }

    @Serializable
    private data class Envelope(
        val device: String,
        val revision: Long,
        val bundle: String,
        val signature: String,
    )

    fun verifyAndDecrypt(
        rawJson: String,
        expectedDevice: String,
        signerBase64: String,
        keyBase64: String,
    ): VerifiedSettings? {
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_BODY) return null
        if (!DEVICE_PATTERN.matches(expectedDevice)) return null
        val envelope = try {
            strictJson.decodeFromString(Envelope.serializer(), rawJson)
        } catch (_: Exception) {
            return null
        }
        if (envelope.device != expectedDevice || envelope.revision <= 0L) return null

        val decoder = Base64.getDecoder()
        val signerBytes = runCatching { decoder.decode(signerBase64.trim()) }.getOrNull() ?: return null
        val keyBytes = runCatching { decoder.decode(keyBase64.trim()) }.getOrNull() ?: return null
        val sealed = runCatching { decoder.decode(envelope.bundle.trim()) }.getOrNull() ?: return null
        val sigBytes = runCatching { decoder.decode(envelope.signature.trim()) }.getOrNull() ?: return null
        if (signerBytes.size != 65 || signerBytes[0] != 0x04.toByte()) return null
        if (keyBytes.size != 32 || sealed.size <= 12 + 16) return null

        val header = "prism-settings-v1\n${envelope.device}\n${envelope.revision}\n".toByteArray(Charsets.UTF_8)
        val ok = try {
            val x = BigInteger(1, signerBytes.copyOfRange(1, 33))
            val y = BigInteger(1, signerBytes.copyOfRange(33, 65))
            val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            val ecSpec = params.getParameterSpec(ECParameterSpec::class.java)
            val pubKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), ecSpec))
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(pubKey)
                update(header)
                update(sealed)
                verify(sigBytes)
            }
        } catch (_: Exception) {
            false
        }
        if (!ok) return null

        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, sealed, 0, 12))
            cipher.updateAAD(header)
            cipher.doFinal(sealed, 12, sealed.size - 12).toString(Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }

        val parsed = try {
            Json.parseToJsonElement(plaintext).jsonObject
        } catch (_: Exception) {
            return null
        }
        if (parsed.isEmpty()) return null

        val out = LinkedHashMap<String, String?>(parsed.size)
        for ((k, element) in parsed) {
            when (element) {
                is JsonNull -> out[k] = null
                is JsonPrimitive -> {
                    if (!element.isString) return null
                    val v = element.content
                    if (v.toByteArray(Charsets.UTF_8).size > MAX_VALUE_BYTES) return null
                    out[k] = v
                }
                else -> return null
            }
        }
        return VerifiedSettings(envelope.revision, out)
    }

    /** Picks the highest valid revision strictly newer than [lastRevision]. */
    fun selectNewest(
        candidates: List<String>,
        expectedDevice: String,
        lastRevision: Long,
        signerBase64: String,
        keyBase64: String,
    ): VerifiedSettings? {
        var best: VerifiedSettings? = null
        for (raw in candidates) {
            val verified = verifyAndDecrypt(raw, expectedDevice, signerBase64, keyBase64) ?: continue
            if (verified.revision <= lastRevision) continue
            if (best == null || verified.revision > best.revision) best = verified
        }
        return best
    }
}

object ServerSettings {
    private const val TAG = "PrismSettings"
    internal val ENROLLMENT_ONLY = setOf(
        "settings_key", "settings_signer", "prism_url", "netbird_setup_key",
        "netbird_management_url", "remote_buttons",
    )

    /** Fetches signed settings bundles from all configured hosts; returns false to retry later. */
    @JvmStatic
    @Synchronized
    fun sync(c: Context): Boolean {
        val app = c.applicationContext
        if (Sample.on(app)) return true
        val hosts = PrismHosts.current
        val token = Settings.uploadToken(app)
        val signer = Settings.value(app, "settings_signer")
        val key = Settings.value(app, "settings_key")
        if (hosts.peers.isEmpty() || token.isEmpty() || signer.isEmpty() || key.isEmpty()) return true

        val device = Settings.deviceName(app)
        val prefs = app.getSharedPreferences("server-settings", Context.MODE_PRIVATE)
        val lastRevision = Settings.bundleRevision(app)

        val candidates = ArrayList<String>()
        var reachable = 0
        val http = hosts.client()
        runBlocking {
            for (peer in hosts.peers) {
                try {
                    val resp = http.request("$peer/v1/android/settings") {
                        method = HttpMethod.Get
                        header("Authorization", "Bearer $token")
                        header("Accept", "application/json")
                        timeout {
                            connectTimeoutMillis = 5_000
                            socketTimeoutMillis = 10_000
                            requestTimeoutMillis = 15_000
                        }
                    }
                    when (resp.status.value) {
                        200 -> {
                            reachable++
                            candidates.add(resp.bodyAsText())
                        }
                        404 -> reachable++
                        401, 403 -> {
                            reachable++
                            Log.w(TAG, "settings unauthorized on $peer (HTTP ${resp.status.value})")
                        }
                        else -> Log.w(TAG, "settings fetch failed on $peer (HTTP ${resp.status.value})")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Log.w(TAG, "settings host unreachable $peer: ${e.message}")
                } catch (e: RuntimeException) {
                    Log.w(TAG, "settings fetch error $peer: ${e.message}")
                }
            }
        }
        if (reachable == 0) return false
        if (candidates.isEmpty()) return true

        val newest = SettingsBundle.selectNewest(candidates, device, lastRevision, signer, key) ?: return true
        val values = HashMap<String, String?>()
        for ((k, value) in newest.values) {
            if (k !in Settings.KEYS || k in ENROLLMENT_ONLY) {
                Log.w(TAG, "ignoring the published $k") // a name, never a value
                continue
            }
            values[k] = value
        }
        return try {
            val changed = Settings.provisionBundle(app, values, newest.revision)
            prefs.edit()
                .putLong("at", System.currentTimeMillis())
                .commit()
            if (changed.isNotEmpty()) {
                Log.i(TAG, "new settings from Prism (rev ${newest.revision}): " + changed.joinToString(", "))
                Settings.applied(app)
            }
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "the published settings were refused: " + e.message)
            false
        }
    }
}
