package com.hai.helium.exec;

import java.util.List;

/**
 * R01：为 libsu {@code Shell.cmd(singleString)} 生成<b>恰好一条</b>安全单引号引用的命令字符串。
 */
public final class RootCommandBuilder {

    private RootCommandBuilder() {
    }

    public static String buildSingleCommand(OperationTable.OpCode op, String pkg, int userId) {
        List<String> argv = OperationTable.buildArgv(op, pkg, userId);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < argv.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(singleQuote(argv.get(i)));
        }
        return sb.toString();
    }

    /** 构建带 su 侧完成标记写入的单条命令，仅在命令真正退出后写入退出码到 markerPath。 */
    public static String buildSingleCommandWithMarker(OperationTable.OpCode op,
                                                      String pkg,
                                                      int userId,
                                                      String markerPath) {
        String base = buildSingleCommand(op, pkg, userId);
        if (markerPath == null || markerPath.isEmpty()) {
            return base;
        }
        return base + "; _he=$?; printf '%s\\n' \"$_he\" > " + singleQuote(markerPath) + "; (exit $_he)";
    }

    static String singleQuote(String token) {
        return "'" + token.replace("'", "'\\''") + "'";
    }
}
