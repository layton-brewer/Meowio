package com.nuvio.app.core.sync

import com.nuvio.app.core.storage.DesktopStorage

internal actual object CrossDeviceSettingsStateStorage {
    private val store = DesktopStorage.store("meowio_cross_device_settings")

    actual fun load(profileId: Int): String? = store.getString(key(profileId))

    actual fun save(profileId: Int, value: String) {
        store.putString(key(profileId), value)
    }

    private fun key(profileId: Int) = "state_$profileId"
}
