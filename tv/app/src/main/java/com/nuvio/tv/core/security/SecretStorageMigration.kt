package com.nuvio.tv.core.security

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encrypts sign-in tokens and API keys that older versions saved as plain text.
 *
 * Runs once per app start in the background. Each value is read and written back sealed, so the
 * user stays signed in; values that are already sealed are left alone. Stores that were never
 * created are skipped, so this never makes new files.
 */
@Singleton
class SecretStorageMigration @Inject constructor(
    @ApplicationContext private val context: Context,
    private val factory: ProfileDataStoreFactory
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch {
            for (profileId in 1..ProfileManager.MAX_PROFILES) {
                for ((feature, keyNames) in SECRET_KEYS) {
                    runCatching { sealProfileStore(profileId, feature, keyNames) }
                        .onFailure { Log.w(TAG, "Could not encrypt saved keys in $feature for profile $profileId", it) }
                }
            }
        }
    }

    private suspend fun sealProfileStore(profileId: Int, feature: String, keyNames: List<String>) {
        val fileName = if (profileId == 1) feature else "${feature}_p$profileId"
        if (!File(context.filesDir, "datastore/$fileName.preferences_pb").exists()) return
        if (factory.isProfileDeleted(profileId)) return
        factory.get(profileId, feature).edit { prefs ->
            keyNames.forEach { name ->
                val key = stringPreferencesKey(name)
                val stored = prefs[key] ?: return@forEach
                if (stored.isNotEmpty() && !SecretCipher.isSealed(stored)) {
                    val sealed = SecretCipher.seal(stored)
                    // Only replace the plain value once it reads back exactly; otherwise keep it.
                    if (SecretCipher.isSealed(sealed) && SecretCipher.open(sealed) == stored) {
                        prefs[key] = sealed
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "SecretStorageMigration"

        /** Saved secrets per store, matching the keys the data stores seal on write. */
        val SECRET_KEYS: Map<String, List<String>> = mapOf(
            "debrid_settings" to listOf("torbox_api_key", "premiumize_api_key", "real_debrid_api_key"),
            "mdblist_settings" to listOf("mdblist_api_key"),
            "ai_assistant" to listOf("ai_api_key"),
            "trakt_auth_store" to listOf("access_token", "refresh_token")
        )
    }
}
