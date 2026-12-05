package com.hai.helium.exec;

import com.hai.helium.Config;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 类型化特权操作表（R01 / R10，取代旧 CommandPolicy）。
 *
 * <p>Root 与 Shizuku 共用本表：Shizuku 服务端使用 {@link #buildArgv} 固定参数数组，
 * Root 使用 {@link RootCommandBuilder} 将其安全引用为恰好一条命令字符串。
 */
public final class OperationTable {

    public static final String HELIUM_PACKAGE = "com.hai.helium";
    public static final Pattern PACKAGE_PATTERN = Pattern.compile("^[A-Za-z0-9._]+$");

    /** 服务端静态硬保护名单：仅拦截 APPLY 类与 FORCE_STOP（R10）。 */
    public static final Set<String> STATIC_HARD_PROTECTED = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    HELIUM_PACKAGE,
                    "android",
                    "com.android.systemui",
                    "com.android.settings",
                    "com.android.phone",
                    "com.android.shell",
                    Config.DEFAULT_TARGET_LAUNCHER
            )));

    public enum OpCode {
        PROBE_ID(1, Category.READ, false, false),
        READ_PACKAGE_STATE(2, Category.READ, true, false),
        READ_FGS_STATE(3, Category.READ, true, false),
        DISABLE_USER(4, Category.APPLY, true, false),
        ENABLE(5, Category.UNDO, true, false),
        DEFAULT_STATE(6, Category.UNDO, true, false),
        HIDE(7, Category.APPLY, true, true),
        UNHIDE(8, Category.UNDO, true, true),
        SUSPEND(9, Category.APPLY, true, false),
        UNSUSPEND(10, Category.UNDO, true, false),
        FORCE_STOP(11, Category.FORCE_STOP, true, false),
        GRANT_USAGE_ACCESS(12, Category.GRANT, false, false);

        public enum Category {
            READ,
            APPLY,
            UNDO,
            FORCE_STOP,
            GRANT
        }

        public final int code;
        public final Category category;
        public final boolean requiresPackage;
        public final boolean requiresRootUid;

        OpCode(int code, Category category, boolean requiresPackage, boolean requiresRootUid) {
            this.code = code;
            this.category = category;
            this.requiresPackage = requiresPackage;
            this.requiresRootUid = requiresRootUid;
        }

        public static OpCode fromCode(int code) {
            for (OpCode op : values()) {
                if (op.code == code) {
                    return op;
                }
            }
            return null;
        }
    }

    public static final class ValidationResult {
        public final boolean ok;
        public final OpCode opCode;
        public final int rejectOutcome;
        public final String reason;

        private ValidationResult(boolean ok, OpCode opCode, int rejectOutcome, String reason) {
            this.ok = ok;
            this.opCode = opCode;
            this.rejectOutcome = rejectOutcome;
            this.reason = reason;
        }

        public static ValidationResult ok(OpCode opCode) {
            return new ValidationResult(true, opCode, PrivResult.OUTCOME_OK, null);
        }

        public static ValidationResult fail(int outcome, String reason) {
            return new ValidationResult(false, null, outcome, reason);
        }
    }

    private OperationTable() {
    }

    public static boolean isValidPackageName(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 255) {
            return false;
        }
        if (".".equals(pkg) || "..".equals(pkg) || pkg.contains("..")) {
            return false;
        }
        return PACKAGE_PATTERN.matcher(pkg).matches();
    }

    /**
     * 校验请求合法性（R01 + R10）：
     * <ul>
     *   <li>未知 op → {@link PrivResult#OUTCOME_UNSUPPORTED}；</li>
     *   <li>userId ≠ 0 → {@link PrivResult#OUTCOME_USER_MISMATCH}；</li>
     *   <li>不需要 pkg 的操作若携带 pkg → {@link PrivResult#OUTCOME_REJECTED}；</li>
     *   <li>需要 pkg 的操作包名不合法 → {@link PrivResult#OUTCOME_REJECTED}；</li>
     *   <li>静态硬保护仅拦截 APPLY 与 FORCE_STOP（不拦截 READ 与 UNDO）→ {@link PrivResult#OUTCOME_PROTECTED}；</li>
     *   <li>HIDE/UNHIDE 需服务 uid 0 → {@link PrivResult#OUTCOME_UNSUPPORTED}。</li>
     * </ul>
     */
    public static ValidationResult validate(int op, String pkg, int userId, int serviceUid,
                                            Set<String> extraStaticProtected) {
        OpCode opCode = OpCode.fromCode(op);
        if (opCode == null) {
            return ValidationResult.fail(PrivResult.OUTCOME_UNSUPPORTED, "Unknown op: " + op);
        }
        if (userId != 0) {
            return ValidationResult.fail(PrivResult.OUTCOME_USER_MISMATCH, "Only user 0 supported");
        }
        if (opCode.requiresPackage) {
            if (!isValidPackageName(pkg)) {
                return ValidationResult.fail(PrivResult.OUTCOME_REJECTED, "Invalid package name");
            }
        } else {
            if (pkg != null && !pkg.isEmpty()) {
                return ValidationResult.fail(PrivResult.OUTCOME_REJECTED, "Package must be empty for " + opCode);
            }
        }
        if (opCode.requiresRootUid && serviceUid != 0) {
            return ValidationResult.fail(PrivResult.OUTCOME_UNSUPPORTED, opCode + " requires uid 0");
        }
        if (opCode.category == OpCode.Category.APPLY || opCode.category == OpCode.Category.FORCE_STOP) {
            if (STATIC_HARD_PROTECTED.contains(pkg)
                    || (extraStaticProtected != null && extraStaticProtected.contains(pkg))) {
                return ValidationResult.fail(PrivResult.OUTCOME_PROTECTED, "Protected package: " + pkg);
            }
        }
        return ValidationResult.ok(opCode);
    }

    /** 构造固定参数列表（供 Shizuku ProcessBuilder 与 RootCommandBuilder 共用）。 */
    public static List<String> buildArgv(OpCode op, String pkg, int userId) {
        if (userId != 0) {
            throw new IllegalArgumentException("Only user 0 supported");
        }
        if (op.requiresPackage && !isValidPackageName(pkg)) {
            throw new IllegalArgumentException("Invalid package name");
        }
        if (!op.requiresPackage && pkg != null && !pkg.isEmpty()) {
            throw new IllegalArgumentException("Unexpected package argument for " + op);
        }
        String userStr = Integer.toString(userId);
        switch (op) {
            case PROBE_ID:
                return Arrays.asList("id", "-u");
            case READ_PACKAGE_STATE:
                return Arrays.asList("dumpsys", "package", pkg);
            case READ_FGS_STATE:
                return Arrays.asList("dumpsys", "activity", "services", pkg);
            case DISABLE_USER:
                return Arrays.asList("pm", "disable-user", "--user", userStr, pkg);
            case ENABLE:
                return Arrays.asList("pm", "enable", "--user", userStr, pkg);
            case DEFAULT_STATE:
                return Arrays.asList("pm", "default-state", "--user", userStr, pkg);
            case HIDE:
                return Arrays.asList("pm", "hide", "--user", userStr, pkg);
            case UNHIDE:
                return Arrays.asList("pm", "unhide", "--user", userStr, pkg);
            case SUSPEND:
                return Arrays.asList("pm", "suspend", "--user", userStr, pkg);
            case UNSUSPEND:
                return Arrays.asList("pm", "unsuspend", "--user", userStr, pkg);
            case FORCE_STOP:
                return Arrays.asList("am", "force-stop", "--user", userStr, pkg);
            case GRANT_USAGE_ACCESS:
                return Arrays.asList("appops", "set", "--user", userStr, HELIUM_PACKAGE, "GET_USAGE_STATS", "allow");
            default:
                throw new IllegalArgumentException("Unhandled op: " + op);
        }
    }
}
