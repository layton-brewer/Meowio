package com.nuvio.tv.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sign-in tokens and API keys before they are written to app storage, with an AES key
 * that lives in the Android Keystore and never leaves it.
 *
 * Sealed values carry a [PREFIX], so values saved by older versions (plain text) are still read
 * as they are; [isSealed] tells the startup migration which ones still need sealing. Nobody is
 * signed out by the update.
 */
object SecretCipher {
    private const val TAG = "SecretCipher"
    private const val PREFIX = "mws1:"
    private const val KEY_ALIAS = "com.meowio.tv.secrets.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val AAD = "meowio-secret".toByteArray(Charsets.UTF_8)

    @Volatile
    private var cachedKey: SecretKey? = null

    /**
     * Values already opened, by their stored form. Settings flows read the same keys on every
     * change (often on the main thread), and each Keystore call is a round trip to a system service.
     */
    private val opened = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun remember(stored: String, plain: String) {
        if (opened.size >= MAX_OPENED) opened.clear()
        opened[stored] = plain
    }

    private const val MAX_OPENED = 64

    fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    /**
     * Returns the stored form of [plain]. A blank value is stored as it is. If the Keystore is not
     * usable on this device the value is stored as plain text, as before, so sign-in keeps working.
     */
    fun seal(plain: String): String {
        if (plain.isEmpty() || isSealed(plain)) return plain
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            cipher.updateAAD(AAD)
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + encode(cipher.iv) + "." + encode(encrypted)
        } catch (error: Exception) {
            Log.w(TAG, "Keystore unavailable; keeping value unencrypted", error)
            plain
        }
    }

    /**
     * Returns the plain value of a stored one. Values written by older versions are returned as they
     * are. A sealed value this device can no longer open (its key is gone, for example after a
     * restore onto another device) reads as null, so the user is asked to sign in again.
     */
    fun open(stored: String?): String? {
        if (stored == null || !isSealed(stored)) return stored
        opened[stored]?.let { return it }
        return try {
            val body = stored.removePrefix(PREFIX)
            val parts = body.split('.', limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, decode(parts[0])))
            cipher.updateAAD(AAD)
            cipher.doFinal(decode(parts[1])).toString(Charsets.UTF_8).also { remember(stored, it) }
        } catch (error: Exception) {
            Log.w(TAG, "Could not open a stored secret", error)
            null
        }
    }

    private fun secretKey(): SecretKey {
        cachedKey?.let { return it }
        synchronized(this) {
            cachedKey?.let { return it }
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)
                ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                    init(
                        KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build()
                    )
                    generateKey()
                }
            cachedKey = key
            return key
        }
    }

    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
}
