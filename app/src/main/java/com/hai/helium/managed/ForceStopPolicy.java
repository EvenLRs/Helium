package com.hai.helium.managed;

/**
 * Q-L：长按强行停止策略（硬保护应用禁止强行停止）。
 */
public final class ForceStopPolicy {

    public static final class Decision {
        public final boolean allowed;
        public final boolean queryFailed;

        public Decision(boolean allowed, boolean queryFailed) {
            this.allowed = allowed;
            this.queryFailed = queryFailed;
        }
    }

    private ForceStopPolicy() {
    }

    public static boolean allowed(String pkg, ProtectedPackages.ProtectionSnapshot snapshot) {
        return evaluate(pkg, snapshot).allowed;
    }

    public static Decision evaluate(String pkg, ProtectedPackages.ProtectionSnapshot snapshot) {
        if (snapshot != null && snapshot.queryFailed) {
            return new Decision(false, true);
        }
        ProtectedPackages.ProtectionLevel level = ProtectedPackages.classify(pkg, false, snapshot);
        return new Decision(level != ProtectedPackages.ProtectionLevel.HARD, false);
    }
}
