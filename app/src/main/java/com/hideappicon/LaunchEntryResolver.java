package com.hideappicon;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 启动入口解析。
 *
 * <p>纯逻辑，无 Android 依赖，可直接单元测试。
 *
 * <p><b>确定性规则</b>（同一应用每次解析结果一致）：
 * <ol>
 *   <li>优先使用 {@code CATEGORY_LAUNCHER} 入口；</li>
 *   <li>若有多个，按组件名（类名）<b>字典序</b>取第一个；</li>
 *   <li>无 launcher 入口时，退回 fallback 入口；</li>
 *   <li>都没有则返回 null（调用方须给出可见错误，不得静默失败）。</li>
 * </ol>
 */
public final class LaunchEntryResolver {

    private LaunchEntryResolver() {
    }

    /**
     * 选择启动组件。
     *
     * @param launcherComponents CATEGORY_LAUNCHER 入口（可为 null / 空）
     * @param fallbackComponent  兜底入口（可为 null）
     * @return 选定组件名；无可用入口时返回 null
     */
    public static String choose(List<String> launcherComponents, String fallbackComponent) {
        String primary = pickSmallest(launcherComponents);
        if (primary != null) {
            return primary;
        }
        return Config.normalize(fallbackComponent);
    }

    /**
     * 从候选中挑出字典序最小的非空组件名。null / 空 / 空白项被忽略。
     */
    public static String pickSmallest(List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<String> cleaned = new ArrayList<>(candidates.size());
        for (String candidate : candidates) {
            String normalized = Config.normalize(candidate);
            if (normalized != null) {
                cleaned.add(normalized);
            }
        }
        if (cleaned.isEmpty()) {
            return null;
        }
        Collections.sort(cleaned);
        return cleaned.get(0);
    }
}
