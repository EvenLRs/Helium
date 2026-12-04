package com.hai.helium.auth;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 {@code androidx.biometric:biometric:1.1.0} 的生物识别认证封装
 * （仅 {@code BIOMETRIC_STRONG}，无锁屏密码回退，Q19 / T09）。
 */
public interface BiometricAuthenticator {

    interface Callback {
        void onSucceeded();
        /** 非终态：单次生物特征不匹配。 */
        void onFailedAttempt();
        /** 终态错误（含用户取消/负向按钮/临时锁定/永久锁定）。 */
        void onError(int errorCode, String message);
    }

    interface Handle {
        void cancel();
    }

    BiometricAvailability checkAvailability();

    Handle authenticate(FragmentActivity activity,
                        String title,
                        String subtitle,
                        String negativeButtonText,
                        Callback callback);

    static BiometricAuthenticator androidx(Context context) {
        final Context appCtx = context.getApplicationContext();
        return new BiometricAuthenticator() {
            @Override
            public BiometricAvailability checkAvailability() {
                BiometricManager bm = BiometricManager.from(appCtx);
                int strong = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG);
                int weak = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK);
                return BiometricAvailability.map(strong, weak);
            }

            @Override
            public Handle authenticate(FragmentActivity activity,
                                       String title,
                                       String subtitle,
                                       String negativeButtonText,
                                       Callback callback) {
                if (activity == null) {
                    callback.onError(BiometricPrompt.ERROR_HW_UNAVAILABLE, "No FragmentActivity");
                    return () -> {};
                }
                AtomicReference<BiometricPrompt> promptRef = new AtomicReference<>();
                BiometricPrompt prompt = new BiometricPrompt(
                        activity,
                        ContextCompat.getMainExecutor(activity),
                        new BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                                callback.onSucceeded();
                            }

                            @Override
                            public void onAuthenticationFailed() {
                                callback.onFailedAttempt();
                            }

                            @Override
                            public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                                callback.onError(errorCode, errString.toString());
                            }
                        });
                promptRef.set(prompt);

                BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                        .setTitle(title)
                        .setSubtitle(subtitle)
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                        .setNegativeButtonText(negativeButtonText)
                        .build();

                prompt.authenticate(info);
                return () -> {
                    BiometricPrompt p = promptRef.get();
                    if (p != null) {
                        p.cancelAuthentication();
                    }
                };
            }
        };
    }
}
