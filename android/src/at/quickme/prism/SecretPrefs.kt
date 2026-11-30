// Tokens the app keeps for itself (Matrix's through MAS): private
// preferences, never backed up or transferred (data_extraction_rules.xml),
// each value AES-GCM encrypted with a key in the Android Keystore that never
// leaves it. A value that no longer decrypts (the key was lost) reads as
// absent: the owner signs in again.

package at.quickme.prism

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SecretPrefs(c: Context, name: String) {
    private val prefs: SharedPreferences = c.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "$key no longer decrypts (${e.javaClass.simpleName})")
            null
        }
    }

    /** Writes every pair at once; a null value removes the key. */
    fun put(vararg values: Pair<String, String?>) {
        val edit = prefs.edit()
        for ((key, value) in values) {
            if (value == null) {
                edit.remove(key)
                continue
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val sealed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            edit.putString(key, Base64.encodeToString(sealed, Base64.NO_WRAP))
        }
        edit.commit()
    }

    fun clear() {
        prefs.edit().clear().commit()
    }

    private companion object {
        const val TAG = "SecretPrefs"
        const val ALIAS = "prism-secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12

        @Synchronized
        fun key(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }
    }
}
