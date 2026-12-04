package com.hai.helium.restore;

/**
 * R07：自动冻结的双维前台判断模型。
 *
 * <p>仅当 {@code ActivityState == BACKGROUND && ServiceState == NONE} 时允许冻结；
 * 其余情况一律安全延后并记录明确的 {@link DeferReason}。
 */
public final class ForegroundKnowledge {

    public enum ActivityState {
        FOREGROUND,
        BACKGROUND,
        UNKNOWN
    }

    public enum ServiceState {
        ACTIVE_FGS,
        NONE,
        UNKNOWN
    }

    public enum DeferReason {
        NONE,
        IN_USE,
        ACTIVE_SERVICE,
        UNKNOWN_STATE
    }

    public static final class Evaluation {
        public final boolean canFreeze;
        public final DeferReason reason;

        public Evaluation(boolean canFreeze, DeferReason reason) {
            this.canFreeze = canFreeze;
            this.reason = reason;
        }
    }

    private ForegroundKnowledge() {
    }

    public static Evaluation evaluate(ActivityState activity, ServiceState service) {
        ActivityState act = activity == null ? ActivityState.UNKNOWN : activity;
        ServiceState svc = service == null ? ServiceState.UNKNOWN : service;
        if (act == ActivityState.FOREGROUND) {
            return new Evaluation(false, DeferReason.IN_USE);
        }
        if (svc == ServiceState.ACTIVE_FGS) {
            return new Evaluation(false, DeferReason.ACTIVE_SERVICE);
        }
        if (act == ActivityState.BACKGROUND && svc == ServiceState.NONE) {
            return new Evaluation(true, DeferReason.NONE);
        }
        return new Evaluation(false, DeferReason.UNKNOWN_STATE);
    }
}
