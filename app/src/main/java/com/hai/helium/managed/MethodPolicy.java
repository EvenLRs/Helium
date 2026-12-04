package com.hai.helium.managed;

import com.hai.helium.exec.Capabilities;

/**
 * 冻结方式可用性策略（通道能力 × 受保护等级 × 全局方式 → 可用 / 置灰 / 原因键）。
 */
public final class MethodPolicy {

    public enum Availability {
        AVAILABLE,
        NO_CHANNEL,
        UNSUPPORTED_BY_CHANNEL,
        HARD_PROTECTED,
        PROTECTION_QUERY_FAILED,
        NO_GLOBAL_METHOD
    }

    private MethodPolicy() {
    }

    public static Availability evaluateForApp(FreezeMethod globalMethod,
                                              Capabilities capabilities,
                                              ProtectedPackages.ProtectionLevel protection,
                                              boolean protectionQueryFailed) {
        if (protectionQueryFailed) {
            return Availability.PROTECTION_QUERY_FAILED;
        }
        if (protection == ProtectedPackages.ProtectionLevel.HARD) {
            return Availability.HARD_PROTECTED;
        }
        if (capabilities == null || capabilities.methods.isEmpty()) {
            return Availability.NO_CHANNEL;
        }
        if (globalMethod == null) {
            return Availability.NO_GLOBAL_METHOD;
        }
        if (!capabilities.supports(globalMethod)) {
            return Availability.UNSUPPORTED_BY_CHANNEL;
        }
        return Availability.AVAILABLE;
    }

    public static Availability evaluateMethodOption(FreezeMethod method, Capabilities capabilities) {
        if (capabilities == null || capabilities.methods.isEmpty()) {
            return Availability.NO_CHANNEL;
        }
        if (!capabilities.supports(method)) {
            return Availability.UNSUPPORTED_BY_CHANNEL;
        }
        return Availability.AVAILABLE;
    }
}
