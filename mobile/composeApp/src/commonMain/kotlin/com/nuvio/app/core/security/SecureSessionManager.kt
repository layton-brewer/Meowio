package com.nuvio.app.core.security

import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.SettingsSessionManager
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.supabaseJson
import kotlin.concurrent.Volatile
import kotlinx.coroutines.delay

/** Where the encrypted account session is kept on each platform. */
internal expect object SecureSessionStore {
    /** False until the platform store is ready; the session manager then works as before. */
    val isAvailable: Boolean
    fun read(): String?
    fun write(value: String?): Boolean
}

/**
 * Keeps the Meowio account session encrypted (Android Keystore, Apple Keychain).
 *
 * Older versions kept it as plain text in the library's default store. The first load moves it
 * over and removes the plain copy only after the encrypted one reads back, so the update never
 * signs anyone out. Where encryption is unavailable, the session is kept as before.
 */
@OptIn(SupabaseInternal::class)
internal class SecureSessionManager(
    private val legacy: SessionManager = SettingsSessionManager()
) : SessionManager {

    override suspend fun saveSession(session: UserSession) {
        val sealed = sealedOrNull(session)
        if (sealed == null || !SecureSessionStore.write(sealed)) {
            // An older encrypted copy would be loaded first, and its refresh token is already spent.
            if (SecureSessionStore.isAvailable) runCatching { SecureSessionStore.write(null) }
            legacy.saveSession(session)
            return
        }
        // A copy left in the old store would be loaded again after a later failure; drop it.
        runCatching { legacy.deleteSession() }
    }

    override suspend fun loadSession(): UserSession? {
        unreadableAtLoad = false
        var sealedButUnreadable = false
        if (SecureSessionStore.isAvailable) {
            SecureSessionStore.read()?.let { stored ->
                // The Keystore can fail for a moment (busy, just after an OS update): try a few times.
                for (wait in OPEN_RETRY_DELAYS_MS) {
                    SecretCipher.open(stored)?.let(::decode)?.let { return it }
                    delay(wait)
                }
                SecretCipher.open(stored)?.let(::decode)?.let { return it }
                sealedButUnreadable = true
            }
        }
        val legacySession = runCatching { legacy.loadSession() }.getOrNull()
        if (legacySession == null) {
            // A session exists but cannot be opened on this device (Keystore error, a phone transfer,
            // a restore without the key). It is not a sign-out by the server: say so, so local data
            // is kept for when the same account signs in again.
            unreadableAtLoad = sealedButUnreadable
            return null
        }
        val sealed = sealedOrNull(legacySession)
        if (sealed != null && SecureSessionStore.write(sealed) && SecureSessionStore.read() == sealed) {
            runCatching { legacy.deleteSession() }
        }
        return legacySession
    }

    override suspend fun deleteSession() {
        if (SecureSessionStore.isAvailable) SecureSessionStore.write(null)
        runCatching { legacy.deleteSession() }
    }

    private fun sealedOrNull(session: UserSession): String? {
        if (!SecureSessionStore.isAvailable) return null
        val json = supabaseJson.encodeToString(UserSession.serializer(), session)
        val sealed = SecretCipher.seal(json)
        return sealed.takeIf { SecretCipher.isSealed(it) && SecretCipher.open(it) == json }
    }

    companion object {
        private val OPEN_RETRY_DELAYS_MS = listOf(100L, 300L, 1_000L)

        /** True when the last load found a stored session that could not be opened. */
        @Volatile
        var unreadableAtLoad: Boolean = false
            private set

        /** Reports the flag once, so a later real sign-out by the server is handled as one. */
        fun consumeUnreadableAtLoad(): Boolean = unreadableAtLoad.also { unreadableAtLoad = false }
    }

    private fun decode(json: String): UserSession? =
        runCatching { supabaseJson.decodeFromString(UserSession.serializer(), json) }.getOrNull()
}
