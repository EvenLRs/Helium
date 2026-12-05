package com.hai.helium;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Debug 冻结实验室专用测试包名白名单（A-T01：仅三个 flavor 完整包名、固定用户 0、仅 debug）。
 */
public final class TestTargets {

    public static final int FIXED_USER_ID = 0;

    public static final Set<String> PACKAGES = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "com.hai.helium.testtarget.a",
                    "com.hai.helium.testtarget.b",
                    "com.hai.helium.testtarget.c"
            )));

    private TestTargets() {
    }

    public static boolean isAllowed(String pkg, int userId) {
        return userId == FIXED_USER_ID && pkg != null && PACKAGES.contains(pkg);
    }
}
