package com.example.ps2chdtool;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Penyimpanan preferensi ringan agar pilihan pengguna (verifikasi, preset
 * kompresi, jenis media, mode) tetap tersimpan antar sesi. Opsi berbahaya
 * seperti "hapus sumber otomatis" sengaja TIDAK disimpan.
 */
final class Settings {

    private static final String PREFS = "ps2chdtool_settings";

    private final SharedPreferences prefs;

    Settings(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    boolean getBool(String key, boolean def) {
        try {
            return prefs.getBoolean(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    int getInt(String key, int def) {
        try {
            return prefs.getInt(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    String getString(String key, String def) {
        try {
            return prefs.getString(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    void setBool(String key, boolean value) {
        try {
            prefs.edit().putBoolean(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    void setInt(String key, int value) {
        try {
            prefs.edit().putInt(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    void setString(String key, String value) {
        try {
            prefs.edit().putString(key, value).apply();
        } catch (Throwable ignored) {
        }
    }
}
