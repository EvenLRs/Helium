package com.hai.helium.auth;

import androidx.biometric.BiometricManager;

/**
 * 强生物识别可用性判定（T11.3 / T09 / Q19：仅 BIOMETRIC_STRONG，禁止回退锁屏密码）。
 */
public enum BiometricAvailability {
    AVAILABLE,
    NO_HARDWARE,
    NONE_ENROLLED,
    WEAK_ONLY,
    TEMP_UNAVAILABLE,
    SECURITY_UPDATE_REQUIRED,
    UNSUPPORTED,
    UNKNOWN;

    /** 仅确认硬件永久缺失、强特征全部删除、或确实只剩弱时才可自动关闭保护（T09）。 */
    public boolean isConfirmedPermanentlyLost() {
        return this == NO_HARDWARE || this == NONE_ENROLLED || this == WEAK_ONLY;
    }

    public static BiometricAvailability map(int strongResult, int weakResult) {
        if (strongResult == BiometricManager.BIOMETRIC_SUCCESS) {
            return AVAILABLE;
        }
        if (strongResult == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE) {
            return weakResult == BiometricManager.BIOMETRIC_SUCCESS ? WEAK_ONLY : NO_HARDWARE;
        }
        if (strongResult == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) {
            return weakResult == BiometricManager.BIOMETRIC_SUCCESS ? WEAK_ONLY : NONE_ENROLLED;
        }
        if (strongResult == BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE) {
            return TEMP_UNAVAILABLE;
        }
        if (strongResult == BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED) {
            return SECURITY_UPDATE_REQUIRED;
        }
        if (strongResult == BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED) {
            return UNSUPPORTED;
        }
        return UNKNOWN;
    }
}
