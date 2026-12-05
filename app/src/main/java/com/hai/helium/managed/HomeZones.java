package com.hai.helium.managed;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 主页两区划分（纯逻辑）。
 *
 * <p>规则：每应用最多只出现在一个区；{@code frozen} → 冻结区（无论是否同时收纳）；
 * {@code iconHidden && !frozen} → 收纳区；已确认 {@code missing} 的条目由 {@link ManagedView#activeEntries()} 排除。
 */
public final class HomeZones {

    public final List<ManagedEntry> iconOnly;
    public final List<ManagedEntry> frozen;

    private HomeZones(List<ManagedEntry> iconOnly, List<ManagedEntry> frozen) {
        this.iconOnly = Collections.unmodifiableList(iconOnly);
        this.frozen = Collections.unmodifiableList(frozen);
    }

    public static HomeZones partition(ManagedView view) {
        if (view == null) {
            return new HomeZones(Collections.emptyList(), Collections.emptyList());
        }
        return partition(view.activeEntries());
    }

    public static HomeZones partition(List<ManagedEntry> activeEntries) {
        List<ManagedEntry> iconOnly = new ArrayList<>();
        List<ManagedEntry> frozen = new ArrayList<>();
        if (activeEntries != null) {
            for (ManagedEntry entry : activeEntries) {
                if (entry == null) {
                    continue;
                }
                Zone zone = entry.zone();
                if (zone == Zone.FROZEN) {
                    frozen.add(entry);
                } else if (zone == Zone.ICON_ONLY) {
                    iconOnly.add(entry);
                }
            }
        }
        return new HomeZones(iconOnly, frozen);
    }

    public boolean isEmpty() {
        return iconOnly.isEmpty() && frozen.isEmpty();
    }
}
