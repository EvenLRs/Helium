package com.hai.helium.auth;

import androidx.biometric.BiometricPrompt;
import androidx.fragment.app.FragmentActivity;

import java.util.Objects;

/**
 * 生物识别门控状态机（T11.4 / T09 / Q18 / Q19）。
 */
public final class AuthGate {

    public enum State {
        UNLOCKED,
        LOCKED,
        AUTHENTICATING,
        FAILED,
        LOCKOUT,
        LOCKOUT_PERMANENT,
        DISABLED_AUTO
    }

    public interface StateListener {
        void onStateChanged(State state);
    }

    public static final long DETOUR_TTL_MS = 60_000L;

    private final AuthSettings settings;
    private final BiometricAuthenticator authenticator;
    private final StateListener listener;

    private State state = State.UNLOCKED;
    private boolean initialized;
    private boolean unlockedInMemory;
    private long lastLeftElapsedMs;
    private long detourIssuedAtMs = -1L;
    private BiometricAuthenticator.Handle activeHandle;
    private boolean autoDisabledNoticePending;

    public AuthGate(AuthSettings settings,
                    BiometricAuthenticator authenticator,
                    StateListener listener) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        this.listener = listener;
        if (settings.isEnabled()) {
            this.state = State.LOCKED;
        }
    }

    public State state() {
        return state;
    }

    public boolean isUnlocked() {
        return state == State.UNLOCKED || state == State.DISABLED_AUTO;
    }

    public boolean isAutoDisabledNoticePending() {
        return autoDisabledNoticePending;
    }

    public void dismissAutoDisabledNotice() {
        autoDisabledNoticePending = false;
    }

    /** 签发有界一次性内部绕行凭证（<= 60s，T09）。 */
    public void beginInternalDetour(long nowElapsedMs) {
        detourIssuedAtMs = nowElapsedMs;
    }

    public void onStart(long nowElapsedMs) {
        boolean cold = !initialized;
        initialized = true;

        boolean detourValid = detourIssuedAtMs >= 0L && (nowElapsedMs - detourIssuedAtMs) <= DETOUR_TTL_MS;
        detourIssuedAtMs = -1L;

        if (!settings.isEnabled()) {
            unlockedInMemory = true;
            setState(State.UNLOCKED);
            return;
        }
        if (detourValid && unlockedInMemory) {
            setState(State.UNLOCKED);
            return;
        }
        if (AuthPolicy.needsAuth(true, settings.getGraceSeconds(), cold,
                unlockedInMemory, lastLeftElapsedMs, nowElapsedMs)) {
            unlockedInMemory = false;
            setState(State.LOCKED);
        }
    }

    public void onStopped(long nowElapsedMs, boolean isChangingConfigurations) {
        if (isChangingConfigurations) {
            return;
        }
        if (unlockedInMemory) {
            lastLeftElapsedMs = nowElapsedMs;
        }
    }

    /** 请求解锁（含可用性检查与重入保护）。 */
    public void requestUnlock(FragmentActivity activity,
                              String title,
                              String subtitle,
                              String negativeButtonText) {
        if (!settings.isEnabled()) {
            unlockedInMemory = true;
            setState(State.UNLOCKED);
            return;
        }
        if (state == State.AUTHENTICATING) {
            return;
        }
        BiometricAvailability avail = authenticator.checkAvailability();
        if (avail.isConfirmedPermanentlyLost()) {
            settings.setEnabled(false);
            unlockedInMemory = true;
            autoDisabledNoticePending = true;
            setState(State.DISABLED_AUTO);
            return;
        }
        if (avail != BiometricAvailability.AVAILABLE) {
            setState(State.LOCKED);
            return;
        }

        setState(State.AUTHENTICATING);
        activeHandle = authenticator.authenticate(activity, title, subtitle, negativeButtonText,
                new BiometricAuthenticator.Callback() {
                    @Override
                    public void onSucceeded() {
                        activeHandle = null;
                        unlockedInMemory = true;
                        setState(State.UNLOCKED);
                    }

                    @Override
                    public void onFailedAttempt() {
                        // T09: 非终态，不改状态
                    }

                    @Override
                    public void onError(int errorCode, String message) {
                        activeHandle = null;
                        if (errorCode == BiometricPrompt.ERROR_LOCKOUT_PERMANENT) {
                            setState(State.LOCKOUT_PERMANENT);
                        } else if (errorCode == BiometricPrompt.ERROR_LOCKOUT) {
                            setState(State.LOCKOUT);
                        } else {
                            setState(State.FAILED);
                        }
                    }
                });
    }

    /** 设置页开启或关闭生物识别前的验证（先验证成功才写设置）。 */
    public void verifyForSettingChange(FragmentActivity activity,
                                       boolean targetEnabled,
                                       String title,
                                       String subtitle,
                                       String negativeButtonText,
                                       SettingChangeCallback callback) {
        BiometricAvailability avail = authenticator.checkAvailability();
        if (avail != BiometricAvailability.AVAILABLE) {
            if (!targetEnabled && avail.isConfirmedPermanentlyLost()) {
                settings.setEnabled(false);
                callback.onCompleted(true);
            } else {
                callback.onCompleted(false);
            }
            return;
        }
        authenticator.authenticate(activity, title, subtitle, negativeButtonText,
                new BiometricAuthenticator.Callback() {
                    @Override
                    public void onSucceeded() {
                        settings.setEnabled(targetEnabled);
                        unlockedInMemory = true;
                        callback.onCompleted(true);
                    }

                    @Override
                    public void onFailedAttempt() {
                    }

                    @Override
                    public void onError(int errorCode, String message) {
                        callback.onCompleted(false);
                    }
                });
    }

    public interface SettingChangeCallback {
        void onCompleted(boolean applied);
    }

    public void cancelActivePrompt() {
        if (activeHandle != null) {
            activeHandle.cancel();
            activeHandle = null;
        }
    }

    private void setState(State next) {
        if (this.state != next) {
            this.state = next;
            if (listener != null) {
                listener.onStateChanged(next);
            }
        }
    }
}
