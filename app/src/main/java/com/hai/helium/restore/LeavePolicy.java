package com.hai.helium.restore;

import com.hai.helium.managed.SettingsStore;

/**
 * 自动冻结检测器策略与降级判定（纯 Java）。
 *
 * <p>Android 12（API &lt; 33）无需 {@code POST_NOTIFICATIONS} 运行时授权；
 * 仅当 {@code timing == LEAVE} 且缺少 Usage Access（或 API 33+ 缺少通知权限）时降级为
 * "息屏后 + 定时 15 分钟"（{@link EffectiveMode#DEGRADED_SCREEN_OFF_AND_TIMER}）。
 */
public final class LeavePolicy {

    public static final long DEFAULT_TIMER_INTERVAL_MS = 15L * 60L * 1000L;

    public enum EffectiveMode {
        USAGE_EVENTS_AND_SCREEN_OFF,
        SCREEN_OFF_ONLY,
        TIMER_ONLY,
        DEGRADED_SCREEN_OFF_AND_TIMER
    }

    public static final class Decision {
        public final EffectiveMode mode;
        public final boolean degraded;
        public final boolean usesUsageEvents;
        public final boolean usesScreenOff;
        public final boolean usesTimer;

        public Decision(EffectiveMode mode,
                        boolean degraded,
                        boolean usesUsageEvents,
                        boolean usesScreenOff,
                        boolean usesTimer) {
            this.mode = mode;
            this.degraded = degraded;
            this.usesUsageEvents = usesUsageEvents;
            this.usesScreenOff = usesScreenOff;
            this.usesTimer = usesTimer;
        }
    }

    private LeavePolicy() {
    }

    public static boolean isNotificationEffective(int sdkInt, boolean postNotificationsGranted) {
        return sdkInt < 33 || postNotificationsGranted;
    }

    public static Decision resolve(SettingsStore.AutoFreezeTiming timing,
                                   boolean hasUsageAccess,
                                   int sdkInt,
                                   boolean postNotificationsGranted) {
        SettingsStore.AutoFreezeTiming t = timing == null ? SettingsStore.AutoFreezeTiming.LEAVE : timing;
        boolean notifOk = isNotificationEffective(sdkInt, postNotificationsGranted);
        switch (t) {
            case SCREEN_OFF:
                return new Decision(EffectiveMode.SCREEN_OFF_ONLY, false, false, true, false);
            case TIMER:
                return new Decision(EffectiveMode.TIMER_ONLY, false, false, false, true);
            case LEAVE:
            default:
                if (hasUsageAccess && notifOk) {
                    return new Decision(EffectiveMode.USAGE_EVENTS_AND_SCREEN_OFF,
                            false, true, true, false);
                }
                return new Decision(EffectiveMode.DEGRADED_SCREEN_OFF_AND_TIMER,
                        true, false, true, true);
        }
    }
}
