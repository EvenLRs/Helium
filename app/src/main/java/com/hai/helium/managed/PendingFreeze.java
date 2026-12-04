package com.hai.helium.managed;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Q15a 一键冻结待冻结集合计算（纯逻辑）。
 *
 * <p>只包含冻结区中「在氦里临时解冻（{@code entry.frozen && entry.thawed}）」的应用；
 * 不包括 {@code UNKNOWN}、外部解冻（{@code EXTERNALLY_THAWED}）与 {@code missing} 条目。
 */
public final class PendingFreeze {

    private PendingFreeze() {
    }

    public static List<ManagedEntry> compute(ManagedView view) {
        if (view == null) {
            return Collections.emptyList();
        }
        return compute(view.activeEntries());
    }

    public static List<ManagedEntry> compute(List<ManagedEntry> activeEntries) {
        if (activeEntries == null || activeEntries.isEmpty()) {
            return Collections.emptyList();
        }
        List<ManagedEntry> result = new ArrayList<>();
        for (ManagedEntry entry : activeEntries) {
            if (entry != null
                    && entry.frozen
                    && entry.thawed
                    && entry.applied != AppliedState.UNKNOWN
                    && entry.applied != AppliedState.EXTERNALLY_THAWED) {
                result.add(entry);
            }
        }
        return Collections.unmodifiableList(result);
    }
}
