package com.hai.helium.action;

import com.hai.helium.exec.OperationTable;
import com.hai.helium.exec.UserResolver;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.PackageState;

/**
 * 变更守卫（A-T01 / A-R10 / N-R02）：按 READ / UNDO / APPLY / FORCE_STOP 分支校验。
 */
public final class MutationGuard {

    public enum OpKind {
        READ,
        UNDO,
        APPLY,
        FORCE_STOP
    }

    public static final class GuardResult {
        public final boolean allowed;
        public final ActionStatus rejectStatus;
        public final String reason;

        private GuardResult(boolean allowed, ActionStatus rejectStatus, String reason) {
            this.allowed = allowed;
            this.rejectStatus = rejectStatus;
            this.reason = reason;
        }

        public static GuardResult ok() {
            return new GuardResult(true, ActionStatus.OK, null);
        }

        public static GuardResult reject(ActionStatus status, String reason) {
            return new GuardResult(false, status, reason);
        }
    }

    private MutationGuard() {
    }

    public static GuardResult check(OpKind kind,
                                    String pkg,
                                    int userId,
                                    boolean isSystemApp,
                                    ProtectedPackages.ProtectionSnapshot protection,
                                    PackageState.Exists targetExists,
                                    ManagedEntry entryForUndo) {
        if (!UserResolver.isOwnerUser(userId)) {
            return GuardResult.reject(ActionStatus.USER_MISMATCH, "Only owner user 0 supported");
        }
        if (!OperationTable.isValidPackageName(pkg)) {
            return GuardResult.reject(ActionStatus.UNSUPPORTED, "Invalid package name");
        }
        if (kind == OpKind.READ) {
            return GuardResult.ok();
        }

        if (kind == OpKind.UNDO) {
            // R10: HARD 与保护查询失败不阻止 UNDO；MISSING 转清除路径；AMBIGUOUS 仅允许有可追溯冻结记录者（N-R02）
            if (targetExists == PackageState.Exists.MISSING) {
                return GuardResult.reject(ActionStatus.TARGET_MISSING, "Target missing");
            }
            if (targetExists == PackageState.Exists.AMBIGUOUS) {
                boolean traceable = entryForUndo != null
                        && entryForUndo.frozen
                        && entryForUndo.frozenBy != null;
                if (!traceable) {
                    return GuardResult.reject(ActionStatus.TARGET_UNCERTAIN,
                            "Ambiguous state without traceable freeze record");
                }
            }
            return GuardResult.ok();
        }

        // APPLY & FORCE_STOP (R10)
        if (protection != null && protection.queryFailed) {
            return GuardResult.reject(ActionStatus.PROTECTED_UNKNOWN, "Protection query failed");
        }
        ProtectedPackages.ProtectionLevel level = ProtectedPackages.classify(pkg, isSystemApp, protection);
        if (level == ProtectedPackages.ProtectionLevel.HARD) {
            return GuardResult.reject(ActionStatus.PROTECTED, "Hard protected package: " + pkg);
        }
        if (targetExists == PackageState.Exists.MISSING) {
            return GuardResult.reject(ActionStatus.TARGET_MISSING, "Target missing");
        }
        if (targetExists == PackageState.Exists.AMBIGUOUS) {
            return GuardResult.reject(ActionStatus.TARGET_UNCERTAIN, "Target state uncertain");
        }
        return GuardResult.ok();
    }
}
