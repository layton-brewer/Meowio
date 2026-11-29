package com.nuvio.app.features.trakt

import com.nuvio.app.core.security.readSecret
import com.nuvio.app.core.security.SecretCipher
import android.content.Context
import android.content.SharedPreferences
import com.nuvio.app.core.storage.ProfileScopedKey

internal actual object TraktAuthStorage {
    private const val preferencesName = "nuvio_trakt_auth"
    private const val payloadKey = "trakt_auth_payload"

    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    }

    actual fun loadPayload(profileId: Int): String? {
        val key = ProfileScopedKey.of(payloadKey, profileId)
        return readSecret(preferences?.getString(key, null)) { sealed ->
            preferences?.edit()?.putString(key, sealed)?.apply()
        }
    }

    actual fun savePayload(profileId: Int, payload: String) {
        preferences
            ?.edit()
            ?.putString(ProfileScopedKey.of(payloadKey, profileId), SecretCipher.seal(payload))
            ?.apply()
    }

    actual fun removeProfile(profileId: Int) {
        preferences
            ?.edit()
            ?.remove(ProfileScopedKey.of(payloadKey, profileId))
            ?.apply()
    }
}
