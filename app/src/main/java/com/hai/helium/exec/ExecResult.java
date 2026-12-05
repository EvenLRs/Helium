package com.hai.helium.exec;

/**
 * 通道执行结果（供上层引擎/状态机消费）。
 */
public final class ExecResult {

    public enum Status {
        OK,
        REJECTED,
        UNSUPPORTED,
        TIMEOUT,
        CHANNEL_LOST,
        PROTECTED,
        PROTECTED_UNKNOWN,
        TARGET_MISSING,
        TARGET_UNCERTAIN,
        USER_MISMATCH
    }

    public final Status status;
    public final int exitCode;
    public final String stdout;
    public final String stderrTail;
    public final int uid;
    public final PackageStateData stateData;
    public final int fgsState;

    public ExecResult(Status status, int exitCode, String stdout, String stderrTail,
                      int uid, PackageStateData stateData, int fgsState) {
        this.status = status;
        this.exitCode = exitCode;
        this.stdout = stdout;
        this.stderrTail = stderrTail;
        this.uid = uid;
        this.stateData = stateData;
        this.fgsState = fgsState;
    }

    public static ExecResult ok() {
        return new ExecResult(Status.OK, 0, "", "", -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public static ExecResult okWithStdout(String stdout) {
        return new ExecResult(Status.OK, 0, stdout == null ? "" : stdout, "", -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public static ExecResult okWithUid(int uid) {
        return new ExecResult(Status.OK, 0, String.valueOf(uid), "", uid, null, PackageStateData.FGS_UNKNOWN);
    }

    public static ExecResult of(Status status, String message) {
        return new ExecResult(status, -1, "", message, -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public boolean isOk() {
        return status == Status.OK;
    }
}
