package com.hai.helium.exec;

import com.hai.helium.managed.FreezeMethod;

/**
 * 冻结/解冻/强行停止命令构造器（T4.1 / A-T01 / A-T06）。
 *
 * <p>实际底层参数表与单条命令构造集中在 {@link OperationTable} 与 {@link RootCommandBuilder}，
 * 本类提供类型化工厂并校验 {@code userId == 0}。
 *
 * <p>R1 备注：{@code pm suspend} 在 HyperOS / Android 16 上的具体参数以 P4 设备实测为准。
 */
public final class PmCommands {

    private PmCommands() {
    }

    public static Operation apply(FreezeMethod method, String pkg, int userId) {
        requireValid(pkg, userId);
        if (method == null) {
            throw new IllegalArgumentException("FreezeMethod must not be null");
        }
        return Operation.apply(method, pkg, userId);
    }

    public static Operation undo(FreezeMethod method, String pkg, int userId, Integer origEnabledRaw) {
        requireValid(pkg, userId);
        if (method == null) {
            throw new IllegalArgumentException("FreezeMethod must not be null");
        }
        return Operation.undo(method, pkg, userId, origEnabledRaw);
    }

    public static Operation forceStop(String pkg, int userId) {
        requireValid(pkg, userId);
        return Operation.forceStop(pkg, userId);
    }

    public static Operation readState(String pkg, int userId) {
        requireValid(pkg, userId);
        return Operation.readState(pkg, userId);
    }

    private static void requireValid(String pkg, int userId) {
        if (userId != UserResolver.OWNER_USER_ID) {
            throw new IllegalArgumentException("Only owner user 0 supported, got " + userId);
        }
        if (!OperationTable.isValidPackageName(pkg)) {
            throw new IllegalArgumentException("Invalid package name: " + pkg);
        }
    }
}
