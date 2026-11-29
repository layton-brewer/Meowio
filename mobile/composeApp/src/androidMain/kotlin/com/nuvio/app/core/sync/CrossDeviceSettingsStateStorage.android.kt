package com.nuvio.app.core.sync

import android.content.Context
import android.content.SharedPreferences

internal actual object CrossDeviceSettingsStateStorage {
    private const val preferencesName = "meowio_cross_device_settings"

    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    }

    actual fun load(profileId: Int): String? = preferences?.getString(key(profileId), null)

    actual fun save(profileId: Int, value: String) {
        preferences?.edit()?.putString(key(profileId), value)?.apply()
    }

    actual fun clear(profileId: Int) {
        preferences?.edit()?.remove(key(profileId))?.apply()
    }

    actual fun clearAll() {
        preferences?.edit()?.clear()?.apply()
    }

    private fun key(profileId: Int) = "state_$profileId"
}
