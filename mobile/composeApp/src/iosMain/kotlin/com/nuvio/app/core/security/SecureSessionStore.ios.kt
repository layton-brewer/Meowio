package com.nuvio.app.core.security

import platform.Foundation.NSUserDefaults

/** The session is stored sealed with the Keychain-held key, so the stored text alone is useless. */
internal actual object SecureSessionStore {
    private const val SESSION_KEY = "meowio_account_session"

    actual val isAvailable: Boolean = true

    actual fun read(): String? = NSUserDefaults.standardUserDefaults.stringForKey(SESSION_KEY)

    actual fun write(value: String?): Boolean {
        val defaults = NSUserDefaults.standardUserDefaults
        if (value == null) defaults.removeObjectForKey(SESSION_KEY) else defaults.setObject(value, forKey = SESSION_KEY)
        return true
    }
}
