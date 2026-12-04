package com.hai.helium.managed;

/**
 * 氦最后一次确认的冻结实际状态（与 {@link ManagedEntry#frozen} 意图区分）。
 */
public enum AppliedState {
    NORMAL,
    FROZEN,
    THAWED,
    EXTERNALLY_THAWED,
    UNKNOWN
}
