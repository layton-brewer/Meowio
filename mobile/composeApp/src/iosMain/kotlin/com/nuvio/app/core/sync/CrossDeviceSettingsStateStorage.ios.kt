package com.nuvio.app.core.sync

import platform.Foundation.NSUserDefaults

internal actual object CrossDeviceSettingsStateStorage {
    actual fun load(profileId: Int): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(key(profileId))

    actual fun save(profileId: Int, value: String) {
        NSUserDefaults.standardUserDefaults.setObject(value, forKey = key(profileId))
    }

    private fun key(profileId: Int) = "meowio_cross_device_settings_$profileId"
}
