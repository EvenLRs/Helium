package com.hai.helium.action;

/**
 * 冻结 / 解冻 / 强行停止操作结果状态码（T4.3 / A-R06 / A-R10）。
 */
public enum ActionStatus {
    OK,
    ALREADY_IN_STATE,
    FAILED_UNCHANGED,
    UNKNOWN,
    TIMEOUT,
    CHANNEL_LOST,
    UNSUPPORTED,
    PROTECTED,
    PROTECTED_UNKNOWN,
    TARGET_MISSING,
    TARGET_UNCERTAIN,
    USER_MISMATCH,
    STILL_SUSPENDED_OTHER_OWNER,
    READ_ONLY_STORE,
    QUARANTINED
}
