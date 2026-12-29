package com.sanketptt.latchmic.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.sanketptt.latchmic.protocol.RelayConfig
import com.sanketptt.latchmic.protocol.User

/**
 * Secure credential & preferences store.
 * Uses AndroidX EncryptedSharedPreferences with a safe fallback to MODE_PRIVATE
 * if an OEM Keystore throws on initialization.
 */
class AuthStore(context: Context) {
    private val prefs: SharedPreferences = createPrefs(context.applicationContext)

    private fun createPrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                "sanket_latch_secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            ctx.getSharedPreferences("sanket_latch_prefs", Context.MODE_PRIVATE)
        }
    }

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value).apply()

    var user: User?
        get() {
            val id = prefs.getString(KEY_USER_ID, "") ?: ""
            val name = prefs.getString(KEY_USERNAME, "") ?: ""
            val email = prefs.getString(KEY_EMAIL, "") ?: ""
            return if (id.isBlank() && name.isBlank()) null else User(id, name, email)
        }
        set(value) {
            prefs.edit().apply {
                if (value == null) {
                    remove(KEY_USER_ID)
                    remove(KEY_USERNAME)
                    remove(KEY_EMAIL)
                } else {
                    putString(KEY_USER_ID, value.userId)
                    putString(KEY_USERNAME, value.username)
                    putString(KEY_EMAIL, value.email)
                }
            }.apply()
        }

    var selectedChannel: String
        get() = prefs.getString(KEY_CHANNEL, RelayConfig.DEFAULT_CHANNEL) ?: RelayConfig.DEFAULT_CHANNEL
        set(value) = prefs.edit().putString(KEY_CHANNEL, value).apply()

    var maxLatchMinutes: Int
        get() = prefs.getInt(KEY_MAX_MINUTES, RelayConfig.DEFAULT_MAX_MINUTES)
        set(value) = prefs.edit().putInt(KEY_MAX_MINUTES, value).apply()

    var plainMicInLatch: Boolean
        get() = prefs.getBoolean(KEY_PLAIN_MIC, true)
        set(value) = prefs.edit().putBoolean(KEY_PLAIN_MIC, value).apply()

    var voiceGateEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_GATE, false)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_GATE, value).apply()

    fun clearSession() {
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_USER_ID)
            .remove(KEY_USERNAME)
            .remove(KEY_EMAIL)
            .apply()
    }

    companion object {
        private const val KEY_TOKEN = "token"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_USERNAME = "username"
        private const val KEY_EMAIL = "email"
        private const val KEY_CHANNEL = "selected_channel"
        private const val KEY_MAX_MINUTES = "max_latch_minutes"
        private const val KEY_PLAIN_MIC = "plain_mic_latch"
        private const val KEY_VOICE_GATE = "voice_gate"
    }
}
