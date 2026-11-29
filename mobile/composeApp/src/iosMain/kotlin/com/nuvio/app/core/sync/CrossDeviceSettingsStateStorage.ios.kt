package com.nuvio.app.core.sync

import platform.Foundation.NSUserDefaults

internal actual object CrossDeviceSettingsStateStorage {
    actual fun load(profileId: Int): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(key(profileId))

    actual fun save(profileId: Int, value: String) {
        NSUserDefaults.standardUserDefaults.setObject(value, forKey = key(profileId))
    }

    actual fun clear(profileId: Int) {
        NSUserDefaults.standardUserDefaults.removeObjectForKey(key(profileId))
    }

    actual fun clearAll() {
        // Profile slots are 1..6; a few spare keep this safe if more are ever added.
        for (profileId in 0..32) clear(profileId)
    }

    private fun key(profileId: Int) = "meowio_cross_device_settings_$profileId"
}
