package com.hai.helium;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 带桌面入口的应用和最近一次枚举时可用的启动组件。
 *
 * <p>冻结中的应用可以没有可用组件，解冻后应重新查询。
 */
public final class LaunchableApp {

    public final String packageName;
    public final String label;
    /** 最近一次枚举时可用的 CATEGORY_LAUNCHER 组件名列表。 */
    public final List<String> launcherComponents;
    /** 兜底入口组件名，可为 null。 */
    public final String fallbackComponent;
    public final AppType type;

    public LaunchableApp(String packageName,
                         String label,
                         List<String> launcherComponents,
                         String fallbackComponent,
                         AppType type) {
        this.packageName = packageName;
        this.label = label == null ? "" : label;
        this.launcherComponents = launcherComponents == null
                ? Collections.<String>emptyList()
                : launcherComponents;
        this.fallbackComponent = fallbackComponent;
        this.type = type;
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
