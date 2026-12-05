package com.hai.helium.auth;

/**
 * 认证触发策略纯逻辑（T11.2 / Q18）。
 */
public final class AuthPolicy {

    private AuthPolicy() {
    }

    public static boolean needsAuth(boolean enabled,
                                    int graceSeconds,
                                    boolean coldStart,
                                    boolean unlockedInMemory,
                                    long lastLeftElapsedMs,
                                    long nowElapsedMs) {
        if (!enabled) {
            return false;
        }
        if (coldStart || !unlockedInMemory) {
            return true;
        }
        if (graceSeconds < 0) {
            // 仅冷启动
            return false;
        }
        if (lastLeftElapsedMs <= 0L) {
            return false;
        }
        if (graceSeconds == 0) {
            // 立即
            return true;
        }
        long elapsed = nowElapsedMs - lastLeftElapsedMs;
        return elapsed > graceSeconds * 1000L;
    }
}
