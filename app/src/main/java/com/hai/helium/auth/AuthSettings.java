package com.hai.helium.auth;

import android.content.Context;
import android.content.SharedPreferences;

import com.hai.helium.managed.SettingsStore;

import java.util.Objects;

/**
 * 生物识别认证设置（T11.2 / Q18 / Q19：默认关闭，无锁屏密码回退）。
 */
public final class AuthSettings {

    public static final String KEY_AUTH_ENABLED = "biometric_auth_enabled";
    public static final String KEY_AUTH_GRACE_SECONDS = "biometric_auth_grace_seconds";

    public static final int GRACE_IMMEDIATE = 0;
    public static final int GRACE_30_SECONDS = 30;
    public static final int GRACE_5_MINUTES = 300;
    public static final int GRACE_COLD_START_ONLY = -1;

    private final SharedPreferences prefs;

    public AuthSettings(SharedPreferences prefs) {
        this.prefs = Objects.requireNonNull(prefs, "prefs");
    }

    public static AuthSettings from(Context context) {
        return new AuthSettings(context.getApplicationContext()
                .getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE));
    }

    public boolean isEnabled() {
        return prefs.getBoolean(KEY_AUTH_ENABLED, false);
    }

    public void setEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTH_ENABLED, enabled).commit();
    }

    public int getGraceSeconds() {
        return prefs.getInt(KEY_AUTH_GRACE_SECONDS, GRACE_30_SECONDS);
    }

    public void setGraceSeconds(int seconds) {
        prefs.edit().putInt(KEY_AUTH_GRACE_SECONDS, seconds).apply();
    }
}
