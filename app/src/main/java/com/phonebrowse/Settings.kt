package com.phonebrowse

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Everything lives in EncryptedSharedPreferences; only the API key really needs it. */
@Suppress("DEPRECATION") // security-crypto is deprecated but still works, and is what was asked for.
class Settings(private val context: Context) {
    private val prefs: SharedPreferences = try {
        open()
    } catch (e: Exception) {
        // The Keystore key can be lost (e.g. after some system updates), which makes the file
        // unreadable for good. Start fresh rather than crash on every launch.
        context.deleteSharedPreferences(FILE)
        open()
    }

    private fun open() = EncryptedSharedPreferences.create(
        context,
        FILE,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    var apiKey: String
        get() = prefs.getString("api_key", "")!!
        set(v) = prefs.edit().putString("api_key", v.trim()).apply()

    var model: String
        get() = prefs.getString("model", DEFAULT_MODEL)!!
        set(v) = prefs.edit().putString("model", v.trim().ifEmpty { DEFAULT_MODEL }).apply()

    var maxSteps: Int
        get() = prefs.getInt("max_steps", DEFAULT_MAX_STEPS)
        set(v) = prefs.edit().putInt("max_steps", v.coerceIn(1, 500)).apply()

    var desktopSite: Boolean
        get() = prefs.getBoolean("desktop_site", false)
        set(v) = prefs.edit().putBoolean("desktop_site", v).apply()

    /** From dashboard.ngrok.com; identifies the user's own ngrok account. */
    var ngrokToken: String
        get() = prefs.getString("ngrok_token", "")!!
        set(v) = prefs.edit().putString("ngrok_token", v.trim()).apply()

    var ngrokDomain: String
        get() = prefs.getString("ngrok_domain", "")!!
        set(v) = prefs.edit().putString("ngrok_domain", v.trim().removePrefix("https://").trimEnd('/')).apply()

    /** What other agents must present. Kept between sessions, so they needn't be set up again. */
    val authCode: String
        get() = prefs.getString("auth_code", null) ?: renewAuthCode()

    fun renewAuthCode(): String =
        RemoteServer.newAuthCode().also { prefs.edit().putString("auth_code", it).apply() }

    var lastUrl: String
        get() = prefs.getString("last_url", "https://www.google.com/")!!
        set(v) = prefs.edit().putString("last_url", v).apply()

    companion object {
        private const val FILE = "settings"
        const val DEFAULT_MODEL = "claude-sonnet-5-6"
        const val DEFAULT_MAX_STEPS = 40
    }
}
