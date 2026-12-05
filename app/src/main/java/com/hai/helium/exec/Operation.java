package com.hai.helium.exec;

import com.hai.helium.managed.FreezeMethod;

/**
 * 显式特权操作意图（A-T11）。
 */
public final class Operation {

    public enum Kind {
        APPLY,
        UNDO,
        FORCE_STOP,
        GRANT_USAGE,
        PROBE,
        READ_STATE,
        READ_FGS
    }

    public final Kind kind;
    public final FreezeMethod method;
    public final String pkg;
    public final int userId;
    public final Integer origEnabledRaw;
    public final String opId;

    private Operation(Kind kind, FreezeMethod method, String pkg, int userId, Integer origEnabledRaw) {
        this(kind, method, pkg, userId, origEnabledRaw, null);
    }

    private Operation(Kind kind, FreezeMethod method, String pkg, int userId, Integer origEnabledRaw, String opId) {
        this.kind = kind;
        this.method = method;
        this.pkg = pkg;
        this.userId = userId;
        this.origEnabledRaw = origEnabledRaw;
        this.opId = opId;
    }

    public Operation withOpId(String opId) {
        return new Operation(kind, method, pkg, userId, origEnabledRaw, opId);
    }

    public static Operation probeId() {
        return new Operation(Kind.PROBE, null, null, 0, null);
    }

    public static Operation readState(String pkg, int userId) {
        return new Operation(Kind.READ_STATE, null, pkg, userId, null);
    }

    public static Operation readFgs(String pkg, int userId) {
        return new Operation(Kind.READ_FGS, null, pkg, userId, null);
    }

    public static Operation apply(FreezeMethod method, String pkg, int userId) {
        return new Operation(Kind.APPLY, method, pkg, userId, null);
    }

    public static Operation undo(FreezeMethod method, String pkg, int userId, Integer origEnabledRaw) {
        return new Operation(Kind.UNDO, method, pkg, userId, origEnabledRaw);
    }

    public static Operation forceStop(String pkg, int userId) {
        return new Operation(Kind.FORCE_STOP, null, pkg, userId, null);
    }

    public static Operation grantUsage(int userId) {
        return new Operation(Kind.GRANT_USAGE, null, null, userId, null);
    }

    public OperationTable.OpCode toOpCode() {
        switch (kind) {
            case PROBE:
                return OperationTable.OpCode.PROBE_ID;
            case READ_STATE:
                return OperationTable.OpCode.READ_PACKAGE_STATE;
            case READ_FGS:
                return OperationTable.OpCode.READ_FGS_STATE;
            case FORCE_STOP:
                return OperationTable.OpCode.FORCE_STOP;
            case GRANT_USAGE:
                return OperationTable.OpCode.GRANT_USAGE_ACCESS;
            case APPLY:
                if (method == FreezeMethod.DISABLE) return OperationTable.OpCode.DISABLE_USER;
                if (method == FreezeMethod.HIDE) return OperationTable.OpCode.HIDE;
                if (method == FreezeMethod.SUSPEND) return OperationTable.OpCode.SUSPEND;
                throw new IllegalArgumentException("APPLY requires method");
            case UNDO:
                if (method == FreezeMethod.DISABLE) {
                    // R06: DEFAULT (0) -> default-state; ENABLED (1) / 未知 / 外部导入 -> enable
                    if (origEnabledRaw != null && origEnabledRaw == 0) {
                        return OperationTable.OpCode.DEFAULT_STATE;
                    }
                    return OperationTable.OpCode.ENABLE;
                }
                if (method == FreezeMethod.HIDE) return OperationTable.OpCode.UNHIDE;
                if (method == FreezeMethod.SUSPEND) return OperationTable.OpCode.UNSUSPEND;
                throw new IllegalArgumentException("UNDO requires method");
            default:
                throw new IllegalStateException("Unexpected kind: " + kind);
        }
    }
}
