package com.nuvio.app.core.sync

import com.nuvio.app.core.storage.DesktopStorage

internal actual object CrossDeviceSettingsStateStorage {
    private val store = DesktopStorage.store("meowio_cross_device_settings")

    actual fun load(profileId: Int): String? = store.getString(key(profileId))

    actual fun save(profileId: Int, value: String) {
        store.putString(key(profileId), value)
    }

    actual fun clear(profileId: Int) {
        store.remove(key(profileId))
    }

    actual fun clearAll() {
        // Profile slots are 1..6; a few spare keep this safe if more are ever added.
        store.removeAll((0..32).map(::key))
    }

    private fun key(profileId: Int) = "state_$profileId"
}
