package com.hideappicon;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 可启动应用模型：包名 + <b>明确 component</b>。
 *
 * <p>隐藏与启动都以"包 + 明确 component"为单位，避免依赖桌面图标存在。
 */
public final class LaunchableApp {

    public final String packageName;
    public final String label;
    /** CATEGORY_LAUNCHER 入口的组件名列表。 */
    public final List<String> launcherComponents;
    /** 兜底入口组件名，可为 null。 */
    public final String fallbackComponent;
    public final boolean systemApp;

    public LaunchableApp(String packageName,
                         String label,
                         List<String> launcherComponents,
                         String fallbackComponent,
                         boolean systemApp) {
        this.packageName = packageName;
        this.label = label == null ? "" : label;
        this.launcherComponents = launcherComponents == null
                ? Collections.<String>emptyList()
                : launcherComponents;
        this.fallbackComponent = fallbackComponent;
        this.systemApp = systemApp;
    }

    /**
     * 解析出确定的启动组件；无可用入口时返回 null。
     */
    public String resolvedComponent() {
        return LaunchEntryResolver.choose(launcherComponents, fallbackComponent);
    }

    /**
     * 是否具备可启动入口。
     */
    public boolean isLaunchable() {
        return resolvedComponent() != null;
    }

    /** 用于搜索与排序的展示文本。 */
    public String searchKey() {
        return (label + " " + packageName).toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return label + " (" + packageName + ")";
    }
}
