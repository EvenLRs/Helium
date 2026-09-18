package com.hideappicon;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * 配置键与序列化工具。
 *
 * <p>纯逻辑，无 Android 依赖，可直接单元测试。
 *
 * <p>序列化格式：每行一个包名（按字典序输出），便于人工排查与稳定 diff。
 */
public final class Config {

    /** libxposed remote preferences 的分组名。 */
    public static final String PREFS_GROUP = "hide_app_icon";

    /** 模块本地镜像的 SharedPreferences 文件名（仅用于展示）。 */
    public static final String LOCAL_MIRROR_PREFS = "hide_app_icon_local_mirror";

    /** 远程配置中保存隐藏集合的键。 */
    public static final String KEY_HIDDEN_PACKAGES = "hidden_packages";

    /** 远程配置中保存结构版本的键。 */
    public static final String KEY_SCHEMA_VERSION = "schema_version";

    /** 当前配置结构版本。 */
    public static final int SCHEMA_VERSION = 1;

    /** 分隔符。 */
    public static final char SEPARATOR = '\n';

    /**
     * 默认目标桌面包名。
     *
     * <p><b>证据说明</b>：该包名作为小米 / HyperOS 桌面的标识，来自公开通用认知与既有社区资料，
     * <b>本机无 HyperOS 真机可验证</b>，因此这是一个<b>待真机确认的假设</b>，不是已验证事实。
     * 实现上必须保持可配置（见 {@code scope.list} 与 README），真机确认后可直接修正。
     */
    public static final String DEFAULT_TARGET_LAUNCHER = "com.miui.home";

    private Config() {
    }

    /**
     * 把包名集合序列化为字符串。null / 空 / 空白项被忽略；结果按字典序稳定输出。
     */
    public static String serialize(Collection<String> packages) {
        if (packages == null || packages.isEmpty()) {
            return "";
        }
        Set<String> sorted = new TreeSet<>();
        for (String pkg : packages) {
            String normalized = normalize(pkg);
            if (normalized != null) {
                sorted.add(normalized);
            }
        }
        StringBuilder builder = new StringBuilder();
        for (String pkg : sorted) {
            if (builder.length() > 0) {
                builder.append(SEPARATOR);
            }
            builder.append(pkg);
        }
        return builder.toString();
    }

    /**
     * 反序列化。对 null / 空 / 空白 / 多余空行均安全，不抛异常。
     */
    public static Set<String> deserialize(String raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String line : raw.split(String.valueOf(SEPARATOR))) {
            String normalized = normalize(line);
            if (normalized != null) {
                result.add(normalized);
            }
        }
        return result;
    }

    /**
     * 规范化单个包名；无效输入返回 null。包名中的空白会被裁剪。
     */
    public static String normalize(String packageName) {
        if (packageName == null) {
            return null;
        }
        String trimmed = packageName.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
