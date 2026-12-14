package com.example.agyandroid.compose.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The derived key is 64 lowercase hex characters carried as ASCII bytes.
 * An early build encrypted the hex *encoding* of those bytes (128 chars)
 * by mistake; a stored value of that shape is decoded back to the true
 * key instead of signing with the double-encoded form.
 */
fun normalizeStoredDeviceKey(stored: ByteArray): String {
    val text = stored.decodeToString()
    if (text.length == 128 && text.all { it in '0'..'9' || it in 'a'..'f' }) {
        val decoded = ByteArray(64) { i ->
            val hi = Character.digit(text[i * 2], 16)
            val lo = Character.digit(text[i * 2 + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
        return decoded.decodeToString()
    }
    if (text.length == 64 && text.all { it in '0'..'9' || it in 'a'..'f' }) {
        return text
    }
    return stored.toHexLower()
}

/** What pairing handed this device, after derivation: id + derived key only. */
data class Credentials(val deviceId: String, val deviceKeyHex: String) {
    fun keyBytes(): ByteArray = deviceKeyHex.toByteArray(Charsets.UTF_8)
}

/**
 * Keeps the paired device's credentials in Android standard secure storage:
 * an AES-256-GCM key held by the AndroidKeyStore encrypts the device id and
 * the derived deviceKey before they touch SharedPreferences. The raw
 * pairing secret is never stored — deriving it once at pairing time and
 * discarding it means a phone backup exposes nothing beyond the key the
 * host itself verifies against.
 */
class CredentialVault(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("agy-vault", Context.MODE_PRIVATE)

    fun load(): Credentials? {
        val id = decryptField("device-id") ?: return null
        val storedKey = decryptFieldBytes("device-key") ?: return null
        if (id.isEmpty() || storedKey.isEmpty()) return null
        val normalized = normalizeStoredKey(storedKey)
        return Credentials(id, normalized)
    }

    fun save(credentials: Credentials) {
        encryptField("device-id", credentials.deviceId.toByteArray(Charsets.UTF_8))
        encryptField("device-key", credentials.keyBytes())
    }

    private fun normalizeStoredKey(stored: ByteArray): String =
        normalizeStoredDeviceKey(stored)

    /**
     * Removes the credentials synchronously; returns false when the
     * removal did not commit, so unpair can refuse to claim success
     * (A16) instead of having wiped the local data around live secrets.
     */
    fun clear(): Boolean {
        val committed = prefs.edit()
            .remove("device-id.iv").remove("device-id.enc")
            .remove("device-key.iv").remove("device-key.enc")
            .commit()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(KEY_ALIAS)) deleteEntry(KEY_ALIAS)
            }
        }
        return committed
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encryptField(name: String, plaintext: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(plaintext)
        prefs.edit()
            .putString("$name.iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("$name.enc", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    private fun decryptField(name: String): String? =
        decryptFieldBytes(name)?.decodeToString()

    private fun decryptFieldBytes(name: String): ByteArray? {
        val ivText = prefs.getString("$name.iv", null) ?: return null
        val encText = prefs.getString("$name.enc", null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP))
            )
            cipher.doFinal(Base64.decode(encText, Base64.NO_WRAP))
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val KEY_ALIAS = "agy-android-device-key"
    }
}
