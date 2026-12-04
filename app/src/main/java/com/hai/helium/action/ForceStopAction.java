package com.hai.helium.action;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.PackageState;

/**
 * 强行停止单应用用例（T9.2 / A-T15 / Q-L）。
 *
 * <p>对 HARD 保护或保护查询失败的应用直接返回 {@link ResultStatus#REJECTED_PROTECTED}，
 * 零通道命令；且永不改写 {@code ManagedStore} / {@code HiddenSet}。
 */
public final class ForceStopAction {

    public enum ResultStatus {
        SENT,
        FAILED,
        UNCONFIRMED,
        REJECTED_PROTECTED,
        CHANNEL_UNAVAILABLE,
        USER_MISMATCH
    }

    public static final class Outcome {
        public final ResultStatus status;
        public final String message;

        public Outcome(ResultStatus status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    public Outcome run(String pkg,
                       int userId,
                       boolean isSystemApp,
                       ProtectedPackages.ProtectionSnapshot protection,
                       PrivilegedExecutor executor) {
        MutationGuard.GuardResult guard = MutationGuard.check(
                MutationGuard.OpKind.FORCE_STOP,
                pkg,
                userId,
                isSystemApp,
                protection,
                PackageState.Exists.PRESENT,
                null);
        if (!guard.allowed) {
            if (guard.rejectStatus == ActionStatus.USER_MISMATCH) {
                return new Outcome(ResultStatus.USER_MISMATCH, guard.reason);
            }
            return new Outcome(ResultStatus.REJECTED_PROTECTED, guard.reason);
        }
        if (executor == null) {
            return new Outcome(ResultStatus.CHANNEL_UNAVAILABLE, "No active channel");
        }
        ExecResult res = executor.run(Operation.forceStop(pkg, userId));
        if (res == null) {
            return new Outcome(ResultStatus.FAILED, "Null exec result");
        }
        switch (res.status) {
            case OK:
                return new Outcome(ResultStatus.SENT, null);
            case TIMEOUT:
                return new Outcome(ResultStatus.UNCONFIRMED, res.stderrTail);
            case CHANNEL_LOST:
                return new Outcome(ResultStatus.CHANNEL_UNAVAILABLE, res.stderrTail);
            case PROTECTED:
            case PROTECTED_UNKNOWN:
                return new Outcome(ResultStatus.REJECTED_PROTECTED, res.stderrTail);
            case USER_MISMATCH:
                return new Outcome(ResultStatus.USER_MISMATCH, res.stderrTail);
            default:
                return new Outcome(ResultStatus.FAILED, res.stderrTail);
        }
    }
}
