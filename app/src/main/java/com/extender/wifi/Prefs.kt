package com.extender.wifi

import android.content.Context
import java.security.SecureRandom

class Prefs(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("extender_prefs", Context.MODE_PRIVATE)

    var passphrase: String
        get() {
            val saved = sp.getString(KEY_PASS, null)
            if (saved != null && saved.length in 8..63) return saved
            return newPassphrase()
        }
        set(value) {
            sp.edit().putString(KEY_PASS, value).apply()
        }

    fun newPassphrase(): String {
        val chars = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
        val fresh = (1..10).map { chars[random.nextInt(chars.length)] }.joinToString("")
        sp.edit().putString(KEY_PASS, fresh).apply()
        return fresh
    }

    /** True while the user wants the extender running (used to restart it after a system kill). */
    var wantRunning: Boolean
        get() = sp.getBoolean(KEY_WANT, false)
        set(value) {
            sp.edit().putBoolean(KEY_WANT, value).apply()
        }

    /** True while the user wants the client VPN connected (used to restore it after a system kill). */
    var wantConnected: Boolean
        get() = sp.getBoolean(KEY_WANT_CLIENT, false)
        set(value) {
            sp.edit().putBoolean(KEY_WANT_CLIENT, value).apply()
        }

    fun saveConfig(config: ExtenderConfig) {
        sp.edit().putString(KEY_CONFIG, config.toUriString()).apply()
    }

    fun lastConfig(): ExtenderConfig? =
        sp.getString(KEY_CONFIG, null)?.let { ExtenderConfig.parse(it) }

    companion object {
        const val NETWORK_NAME = "DIRECT-EX-WifiExtender"
        const val PROXY_PORT = 8080
        const val DNS_PORT = 5300
        private const val KEY_PASS = "passphrase"
        private const val KEY_WANT = "want_running"
        private const val KEY_CONFIG = "last_config"
        private const val KEY_WANT_CLIENT = "want_connected"
    }
}
