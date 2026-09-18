package com.hideappicon;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 隐藏集合。
 *
 * <p>纯逻辑，无 Android 依赖。
 *
 * <p><b>重要</b>：本类只记录"哪些包被隐藏"这一呈现层事实。
 * 它<b>不会</b>、也<b>不应该</b>对目标应用做任何状态修改：
 * 不修改包启用状态、不修改组件启用状态、不卸载、不清数据。
 */
public final class HiddenSet {

    private final Set<String> packages = new LinkedHashSet<>();

    public HiddenSet() {
    }

    public HiddenSet(Collection<String> initial) {
        replaceAll(initial);
    }

    /** 用给定集合替换当前内容。null 视为空。 */
    public void replaceAll(Collection<String> source) {
        packages.clear();
        if (source == null) {
            return;
        }
        for (String pkg : source) {
            add(pkg);
        }
    }

    /** @return 是否发生了新增（重复添加返回 false） */
    public boolean add(String packageName) {
        String normalized = Config.normalize(packageName);
        return normalized != null && packages.add(normalized);
    }

    /** @return 是否确实移除了某项 */
    public boolean remove(String packageName) {
        String normalized = Config.normalize(packageName);
        return normalized != null && packages.remove(normalized);
    }

    public boolean contains(String packageName) {
        String normalized = Config.normalize(packageName);
        return normalized != null && packages.contains(normalized);
    }

    public void clear() {
        packages.clear();
    }

    public boolean isEmpty() {
        return packages.isEmpty();
    }

    public int size() {
        return packages.size();
    }

    /** 返回按字典序排序的副本，供 UI 稳定展示。 */
    public List<String> toSortedList() {
        List<String> list = new ArrayList<>(packages);
        Collections.sort(list);
        return list;
    }

    /** 返回防御性副本。 */
    public Set<String> snapshot() {
        return new LinkedHashSet<>(packages);
    }
}
