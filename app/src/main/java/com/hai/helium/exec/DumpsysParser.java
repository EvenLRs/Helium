package com.hai.helium.exec;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析 {@code dumpsys package} 与 {@code dumpsys activity services} 输出（R02 / R06 / R07 / N-R03）。
 *
 * <p>保守原则：解析失败、输出截断或无法匹配目标包/用户时，一律返回保守未知状态，绝不误判为正常或无前台服务。
 */
public final class DumpsysParser {

    private static final Pattern USER_HEADER = Pattern.compile("^\\s*User\\s+(\\d+):");
    private static final Pattern INSTALLED_LINE = Pattern.compile("(?<=^|\\s)installed=(true|false)(?=$|\\s)");
    private static final Pattern HIDDEN_LINE = Pattern.compile("(?<=^|\\s)hidden=(true|false)(?=$|\\s)");
    private static final Pattern ENABLED_LINE = Pattern.compile("(?<=^|\\s)enabled=(\\d+)(?=$|\\s)");
    private static final Pattern SUSPENDED_LINE = Pattern.compile("(?<=^|\\s)suspended=(true|false)(?=$|\\s)");
    private static final Pattern SUSPEND_OWNER = Pattern.compile("(?<=^|\\s)suspend(?:ing|edBy)Package=([^\\s,;\\]]+)");

    private DumpsysParser() {
    }

    public static PackageStateData parsePackageState(String stdout, int exitCode, String expectedPkg, int userId) {
        if (exitCode != 0 || stdout == null || stdout.trim().isEmpty()) {
            return null;
        }
        String lower = stdout.toLowerCase(Locale.ROOT);
        if (lower.contains("unable to find package") || lower.contains("unknown package")) {
            return new PackageStateData(false, false, false, 0, false, null, "NOT_FOUND");
        }
        if (expectedPkg != null && !stdout.contains("Package [" + expectedPkg + "]")) {
            return null;
        }

        boolean inTargetUser = false;
        boolean sawUserSection = false;
        Boolean installed = null;
        Boolean hidden = null;
        Integer enabled = null;
        Boolean suspended = null;
        String suspendOwner = null;

        String[] lines = stdout.split("\\r?\\n");
        for (String line : lines) {
            Matcher userMatcher = USER_HEADER.matcher(line);
            if (userMatcher.find()) {
                int parsedUser = Integer.parseInt(userMatcher.group(1));
                inTargetUser = (parsedUser == userId);
                if (inTargetUser) {
                    sawUserSection = true;
                }
            }
            if (!inTargetUser) {
                continue;
            }
            Matcher mInstalled = INSTALLED_LINE.matcher(line);
            if (mInstalled.find()) {
                installed = Boolean.parseBoolean(mInstalled.group(1));
            }
            Matcher mHidden = HIDDEN_LINE.matcher(line);
            if (mHidden.find()) {
                hidden = Boolean.parseBoolean(mHidden.group(1));
            }
            Matcher mEnabled = ENABLED_LINE.matcher(line);
            if (mEnabled.find()) {
                try {
                    enabled = Integer.parseInt(mEnabled.group(1));
                } catch (NumberFormatException ignored) {
                    enabled = null;
                }
            }
            Matcher mSuspended = SUSPENDED_LINE.matcher(line);
            if (mSuspended.find()) {
                suspended = Boolean.parseBoolean(mSuspended.group(1));
            }
            Matcher mOwner = SUSPEND_OWNER.matcher(line);
            if (mOwner.find()) {
                suspendOwner = mOwner.group(1);
            }
        }

        if (!sawUserSection || installed == null) {
            return null;
        }
        return new PackageStateData(
                true,
                installed,
                hidden != null && hidden,
                enabled != null ? enabled : 0,
                suspended != null && suspended,
                suspendOwner,
                "PARSED",
                enabled != null,
                hidden != null,
                suspended != null);
    }

    /**
     * 解析 {@code dumpsys activity services <pkg>}（R07 / N-R03）。
     *
     * <p>只有命令成功且输出完整、明确属于目标包/用户且无活跃前台服务时才返回 {@link PackageStateData#FGS_NONE}；
     * 检测到 {@code isForeground=true} 返回 {@link PackageStateData#FGS_ACTIVE}；
     * 其余（失败、权限拒绝、输出异常或含糊）返回 {@link PackageStateData#FGS_UNKNOWN}。
     */
    public static int parseFgsState(String stdout, int exitCode, String expectedPkg, int userId) {
        if (exitCode != 0 || stdout == null || expectedPkg == null) {
            return PackageStateData.FGS_UNKNOWN;
        }
        String trimmed = stdout.trim();
        if (trimmed.isEmpty()) {
            return PackageStateData.FGS_UNKNOWN;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.contains("permission denial") || lower.contains("securityexception")
                || lower.contains("exception") || lower.contains("bad service")) {
            return PackageStateData.FGS_UNKNOWN;
        }
        if (trimmed.contains("(nothing)") && trimmed.contains("ACTIVITY MANAGER SERVICES")) {
            return PackageStateData.FGS_NONE;
        }
        if (!trimmed.contains("ACTIVITY MANAGER SERVICES")) {
            return PackageStateData.FGS_UNKNOWN;
        }
        String[] lines = trimmed.split("\\r?\\n");
        boolean matchingRecord = false;
        for (String line : lines) {
            if (line.contains("* ServiceRecord{")) {
                matchingRecord = line.contains(" u" + userId + " " + expectedPkg + "/");
            } else if (matchingRecord && line.contains("isForeground=true")) {
                return PackageStateData.FGS_ACTIVE;
            }
        }
        return PackageStateData.FGS_NONE;
    }
}
