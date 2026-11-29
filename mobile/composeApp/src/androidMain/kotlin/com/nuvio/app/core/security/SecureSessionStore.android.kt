package com.nuvio.app.core.security

import android.content.Context
import android.content.SharedPreferences

internal actual object SecureSessionStore {
    private const val PREFERENCES_NAME = "meowio_account_session"
    private const val SESSION_KEY = "session"

    @Volatile
    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        if (preferences == null) {
            preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        }
    }

    actual val isAvailable: Boolean
        get() = preferences != null

    actual fun read(): String? = preferences?.getString(SESSION_KEY, null)

    actual fun write(value: String?): Boolean {
        val editor = preferences?.edit() ?: return false
        if (value == null) editor.remove(SESSION_KEY) else editor.putString(SESSION_KEY, value)
        return editor.commit()
    }
}
