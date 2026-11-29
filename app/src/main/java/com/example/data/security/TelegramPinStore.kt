package com.example.data.security

import android.content.Context

/** Optional device-local Telegram access PIN. Disabled unless the user enables it. */
object TelegramPinStore {
    private const val PREFS = "nsio_telegram_pin"
    private const val KEY_PIN = "encrypted_pin"
    private const val KEY_ENABLED = "pin_enabled"
    private const val DEFAULT_PIN = "1234"

    fun isEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ENABLED, false)) return true
        // Preserve PINs created by older NSiO versions before the enabled flag existed.
        val stored = prefs.getString(KEY_PIN, null) ?: return false
        return PinVault.decrypt(context, stored).matches(Regex("\\d{4,8}"))
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        check(prefs.edit().putBoolean(KEY_ENABLED, enabled).commit()) {
            "Status PIN Telegram gagal disimpan."
        }
    }

    fun getPin(context: Context): String? {
        if (!isEnabled(context)) return null
        val stored = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PIN, null)
        return stored?.let { PinVault.decrypt(context, it) }
            ?.takeIf { it.matches(Regex("\\d{4,8}")) }
            ?: DEFAULT_PIN
    }

    fun setPin(context: Context, pin: String) {
        require(pin.matches(Regex("\\d{4,8}"))) { "PIN Telegram harus terdiri dari 4 sampai 8 angka." }
        check(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PIN, PinVault.encrypt(context, pin))
            .putBoolean(KEY_ENABLED, true)
            .commit()) {
            "PIN Telegram gagal disimpan."
        }
    }

    fun clear(context: Context) {
        check(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().clear().commit()) {
            "PIN Telegram gagal dihapus dari penyimpanan lokal."
        }
    }
}
