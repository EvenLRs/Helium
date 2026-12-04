package com.hai.helium.managed;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Objects;

/**
 * 全局设置持久化（{@code SharedPreferences("helium_settings")}）。
 *
 * <p>纯 Java + {@link SharedPreferences} 接口，可直接用 {@code FakeSharedPreferences} 做 JVM 单测。
 */
public final class SettingsStore {

    public static final String PREFS_NAME = "helium_settings";

    public static final String KEY_FREEZE_METHOD = "freeze_method";
    public static final String KEY_DEFAULT_ICON_HIDDEN = "default_icon_hidden";
    public static final String KEY_DEFAULT_FROZEN_USER = "default_frozen_user";
    public static final String KEY_DEFAULT_FROZEN_SYSTEM = "default_frozen_system";
    public static final String KEY_FORCE_STOP_ON_FREEZE = "force_stop_on_freeze";
    public static final String KEY_AUTO_FREEZE = "auto_freeze";
    public static final String KEY_AUTO_FREEZE_TIMING = "auto_freeze_timing";
    public static final String KEY_AUTO_FREEZE_DEGRADED = "auto_freeze_degraded";
    public static final String KEY_AUTO_FREEZE_EPOCH = "auto_freeze_epoch";
    public static final String KEY_CHANNEL_PREFERENCE = "channel_preference";
    public static final String KEY_ONBOARDING_DONE = "onboarding_done";
    public static final String KEY_ONBOARDING_STEP = "onboarding_step";
    public static final String KEY_ONBOARDING_DRAFT_METHOD = "onboarding_draft_method";

    public enum AutoFreezeTiming {
        LEAVE,
        SCREEN_OFF,
        TIMER
    }

    public enum ChannelPreference {
        AUTO,
        ROOT,
        SHIZUKU
    }

    public enum OnboardingStep {
        AUTH,
        METHOD,
        DONE
    }

    private final SharedPreferences prefs;

    public SettingsStore(SharedPreferences prefs) {
        this.prefs = Objects.requireNonNull(prefs, "prefs");
    }

    public static SettingsStore from(Context context) {
        return new SettingsStore(
                context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
    }

    /** 全局唯一冻结方式；尚未选择 / 未启用冻结时为 null。 */
    public FreezeMethod getFreezeMethod() {
        return parseEnum(FreezeMethod.class, prefs.getString(KEY_FREEZE_METHOD, null), null);
    }

    public void setFreezeMethod(FreezeMethod method) {
        prefs.edit().putString(KEY_FREEZE_METHOD, method == null ? null : method.name()).commit();
    }

    public boolean isDefaultIconHidden() {
        return prefs.getBoolean(KEY_DEFAULT_ICON_HIDDEN, true);
    }

    public void setDefaultIconHidden(boolean value) {
        prefs.edit().putBoolean(KEY_DEFAULT_ICON_HIDDEN, value).apply();
    }

    /** Q16：普通应用默认收纳开 + 冻结开。 */
    public boolean isDefaultFrozenUser() {
        return prefs.getBoolean(KEY_DEFAULT_FROZEN_USER, true);
    }

    public void setDefaultFrozenUser(boolean value) {
        prefs.edit().putBoolean(KEY_DEFAULT_FROZEN_USER, value).apply();
    }

    /** Q16：系统应用默认收纳开 + 冻结关。 */
    public boolean isDefaultFrozenSystem() {
        return prefs.getBoolean(KEY_DEFAULT_FROZEN_SYSTEM, false);
    }

    public void setDefaultFrozenSystem(boolean value) {
        prefs.edit().putBoolean(KEY_DEFAULT_FROZEN_SYSTEM, value).apply();
    }

    public boolean isForceStopOnFreeze() {
        return prefs.getBoolean(KEY_FORCE_STOP_ON_FREEZE, true);
    }

    public void setForceStopOnFreeze(boolean value) {
        prefs.edit().putBoolean(KEY_FORCE_STOP_ON_FREEZE, value).apply();
    }

    /** Q5：自动冻结默认关闭。 */
    public boolean isAutoFreeze() {
        return prefs.getBoolean(KEY_AUTO_FREEZE, false);
    }

    public void setAutoFreeze(boolean value) {
        prefs.edit().putBoolean(KEY_AUTO_FREEZE, value).apply();
    }

    public AutoFreezeTiming getAutoFreezeTiming() {
        return parseEnum(AutoFreezeTiming.class,
                prefs.getString(KEY_AUTO_FREEZE_TIMING, null), AutoFreezeTiming.LEAVE);
    }

    public void setAutoFreezeTiming(AutoFreezeTiming timing) {
        prefs.edit().putString(KEY_AUTO_FREEZE_TIMING,
                (timing == null ? AutoFreezeTiming.LEAVE : timing).name()).apply();
    }

    public boolean isAutoFreezeDegraded() {
        return prefs.getBoolean(KEY_AUTO_FREEZE_DEGRADED, false);
    }

    public void setAutoFreezeDegraded(boolean degraded) {
        prefs.edit().putBoolean(KEY_AUTO_FREEZE_DEGRADED, degraded).apply();
    }

    public long getAutoFreezeEpoch() {
        return prefs.getLong(KEY_AUTO_FREEZE_EPOCH, 0L);
    }

    public long incrementAutoFreezeEpoch() {
        long next = getAutoFreezeEpoch() + 1L;
        prefs.edit().putLong(KEY_AUTO_FREEZE_EPOCH, next).commit();
        return next;
    }

    public ChannelPreference getChannelPreference() {
        return parseEnum(ChannelPreference.class,
                prefs.getString(KEY_CHANNEL_PREFERENCE, null), ChannelPreference.AUTO);
    }

    public void setChannelPreference(ChannelPreference pref) {
        prefs.edit().putString(KEY_CHANNEL_PREFERENCE,
                (pref == null ? ChannelPreference.AUTO : pref).name()).apply();
    }

    public boolean isOnboardingDone() {
        return prefs.getBoolean(KEY_ONBOARDING_DONE, false);
    }

    public void setOnboardingDone(boolean done) {
        prefs.edit().putBoolean(KEY_ONBOARDING_DONE, done).commit();
    }

    public OnboardingStep getOnboardingStep() {
        return parseEnum(OnboardingStep.class,
                prefs.getString(KEY_ONBOARDING_STEP, null), null);
    }

    public void setOnboardingStep(OnboardingStep step) {
        prefs.edit().putString(KEY_ONBOARDING_STEP, step == null ? null : step.name()).apply();
    }

    public FreezeMethod getOnboardingDraftMethod() {
        return parseEnum(FreezeMethod.class,
                prefs.getString(KEY_ONBOARDING_DRAFT_METHOD, null), null);
    }

    public void setOnboardingDraftMethod(FreezeMethod method) {
        prefs.edit().putString(KEY_ONBOARDING_DRAFT_METHOD,
                method == null ? null : method.name()).apply();
    }

    /**
     * T12：点击"开始使用"时在同一 {@link SharedPreferences.Editor#commit()} 中原子写入
     * 全局冻结方式与 {@code onboardingDone=true}，并清理引导草稿。
     */
    public boolean commitOnboardingCompletion(FreezeMethod selectedMethod) {
        SharedPreferences.Editor editor = prefs.edit()
                .putBoolean(KEY_ONBOARDING_DONE, true)
                .remove(KEY_ONBOARDING_STEP)
                .remove(KEY_ONBOARDING_DRAFT_METHOD);
        if (selectedMethod != null) {
            editor.putString(KEY_FREEZE_METHOD, selectedMethod.name());
        }
        return editor.commit();
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> cls, String raw, E fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(cls, raw);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }
}
