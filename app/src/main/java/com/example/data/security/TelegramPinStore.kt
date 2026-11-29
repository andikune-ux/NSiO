package com.example.data.security

import android.content.Context

/** Optional device-local Telegram access PIN. Disabled unless the user enables it. */
object TelegramPinStore {
    private const val PREFS = "nsio_telegram_pin"
    private const val KEY_PIN = "encrypted_pin"

    fun isEnabled(context: Context): Boolean = getPin(context)?.matches(Regex("\\d{4,8}")) == true

    fun getPin(context: Context): String? {
        val stored = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PIN, null) ?: return null
        return PinVault.decrypt(context, stored).takeIf { it.matches(Regex("\\d{4,8}")) }
    }

    fun setPin(context: Context, pin: String) {
        require(pin.matches(Regex("\\d{4,8}"))) { "PIN Telegram harus terdiri dari 4 sampai 8 angka." }
        check(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PIN, PinVault.encrypt(context, pin)).commit()) {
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
