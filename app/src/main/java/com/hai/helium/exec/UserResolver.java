package com.hai.helium.exec;

import android.os.Process;

/**
 * 用户身份解析（A-T06）：禁止使用非 SDK 的 {@code UserHandle.myUserId()}，
 * 统一使用公开 {@code Process.myUid() / 100000}。
 */
public final class UserResolver {

    public static final int PER_USER_RANGE = 100_000;
    public static final int OWNER_USER_ID = 0;

    public interface UidSupplier {
        int myUid();
    }

    private UserResolver() {
    }

    public static int resolveCurrentUserId() {
        return resolveUserId(Process::myUid);
    }

    public static int resolveUserId(UidSupplier supplier) {
        if (supplier == null) {
            return -1;
        }
        try {
            int uid = supplier.myUid();
            if (uid < 0) {
                return -1;
            }
            return uid / PER_USER_RANGE;
        } catch (Throwable t) {
            return -1;
        }
    }

    public static boolean isOwnerUser(int userId) {
        return userId == OWNER_USER_ID;
    }
}
