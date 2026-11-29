package com.nuvio.tv.core.security

import android.content.Context
import android.util.Log
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.SettingsSessionManager
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.supabaseJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Keeps the Meowio account session encrypted with a key from the Android Keystore.
 *
 * Older versions kept the session as plain text in the library's default store. The first load
 * moves it here and removes the plain copy only after the encrypted one reads back, so updating
 * never signs anyone out.
 */
@OptIn(SupabaseInternal::class)
class KeystoreSessionManager(
    context: Context,
    private val legacy: SessionManager = SettingsSessionManager()
) : SessionManager {

    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    override suspend fun saveSession(session: UserSession) {
        val json = supabaseJson.encodeToString(UserSession.serializer(), session)
        val sealed = SecretCipher.seal(json)
        if (!SecretCipher.isSealed(sealed)) {
            // No usable Keystore on this device: keep the old behaviour so sign-in still works.
            saveToLegacy(session)
            return
        }
        val written = withContext(Dispatchers.IO) {
            preferences.edit().putString(SESSION_KEY, sealed).commit()
        }
        if (!written) {
            saveToLegacy(session)
            return
        }
        // A plain copy left in the old store (from a failed move) would outlive this session; drop it.
        runCatching { legacy.deleteSession() }
    }

    /**
     * Saves to the plain store and drops any older encrypted copy: [loadSession] reads the encrypted
     * copy first, and its refresh token is already spent, which would sign the user out.
     */
    private suspend fun saveToLegacy(session: UserSession) {
        withContext(Dispatchers.IO) { runCatching { preferences.edit().remove(SESSION_KEY).commit() } }
        legacy.saveSession(session)
    }

    override suspend fun loadSession(): UserSession? {
        val stored = withContext(Dispatchers.IO) { preferences.getString(SESSION_KEY, null) }
        if (stored != null) {
            val session = SecretCipher.open(stored)?.let(::decode)
            if (session != null) return session
        }
        val legacySession = runCatching { legacy.loadSession() }.getOrNull() ?: return null
        migrate(legacySession)
        return legacySession
    }

    override suspend fun deleteSession() {
        withContext(Dispatchers.IO) { preferences.edit().remove(SESSION_KEY).commit() }
        runCatching { legacy.deleteSession() }
    }

    private suspend fun migrate(session: UserSession) {
        runCatching {
            val json = supabaseJson.encodeToString(UserSession.serializer(), session)
            val sealed = SecretCipher.seal(json)
            if (!SecretCipher.isSealed(sealed) || SecretCipher.open(sealed) != json) return
            val written = withContext(Dispatchers.IO) {
                preferences.edit().putString(SESSION_KEY, sealed).commit()
            }
            if (written) legacy.deleteSession()
        }.onFailure { Log.w(TAG, "Could not move the account session to encrypted storage", it) }
    }

    private fun decode(json: String): UserSession? =
        runCatching { supabaseJson.decodeFromString(UserSession.serializer(), json) }.getOrNull()

    private companion object {
        const val TAG = "KeystoreSessionManager"
        const val PREFERENCES_NAME = "meowio_account_session"
        const val SESSION_KEY = "session"
    }
}
