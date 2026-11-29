package com.nuvio.app.core.security

/**
 * Encrypts sign-in tokens and API keys before they are written to app storage.
 *
 * Android uses an AES key held in the Android Keystore; iPhone and iPad use a key kept in the
 * Apple Keychain. Sealed values carry a prefix, so plain values saved by older versions are still
 * read as they are and are sealed the next time they are read or saved. Nobody is signed out by
 * the update. If the secure key store is not usable on a device, values are kept as before.
 */
expect object SecretCipher {
    /** True when [stored] was written by [seal]. */
    fun isSealed(stored: String?): Boolean

    /** The stored form of [plain]; blank values are stored as they are. */
    fun seal(plain: String): String

    /**
     * The plain value of [stored]. Plain values from older versions come back as they are. A sealed
     * value this device can no longer open reads as null, so the user is asked to sign in again.
     */
    fun open(stored: String?): String?
}

/**
 * Reads a secret saved under one key: opens it, and if an older version saved it as plain text,
 * writes it back sealed through [rewrite] so later reads find it encrypted.
 */
internal inline fun readSecret(stored: String?, rewrite: (String) -> Unit): String? {
    if (stored == null) return null
    if (stored.isNotEmpty() && !SecretCipher.isSealed(stored)) {
        val sealed = SecretCipher.seal(stored)
        if (SecretCipher.isSealed(sealed) && SecretCipher.open(sealed) == stored) rewrite(sealed)
        return stored
    }
    return SecretCipher.open(stored)
}
