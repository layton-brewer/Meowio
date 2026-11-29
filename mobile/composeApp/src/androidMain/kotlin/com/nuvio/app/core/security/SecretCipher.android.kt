package com.nuvio.app.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual object SecretCipher {
    private const val TAG = "SecretCipher"
    private const val PREFIX = "mws1:"
    private const val KEY_ALIAS = "com.meowio.app.secrets.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val AAD = "meowio-secret".toByteArray(Charsets.UTF_8)

    @Volatile
    private var cachedKey: SecretKey? = null

    /**
     * Values already opened, by their stored form. Settings are read again on every change, and
     * each Keystore call is a round trip to a system service.
     */
    private val opened = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun remember(stored: String, plain: String) {
        if (opened.size >= MAX_OPENED) opened.clear()
        opened[stored] = plain
    }

    private const val MAX_OPENED = 64

    actual fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    actual fun seal(plain: String): String {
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

    actual fun open(stored: String?): String? {
        if (stored == null || !isSealed(stored)) return stored
        opened[stored]?.let { return it }
        return try {
            val parts = stored.removePrefix(PREFIX).split('.', limit = 2)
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
