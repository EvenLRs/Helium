package com.hai.helium.managed;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 005：冻结区中氦临时解冻或被外部解冻的待冻结条目。 */
public final class PendingFreeze {

    private PendingFreeze() {
    }

    /** 是否仍需冻结。条目是否存在于当前用户由调用方判断。 */
    public static boolean isPending(ManagedEntry entry) {
        return entry != null && entry.frozen && entry.applied != AppliedState.UNKNOWN
                && (entry.thawed || entry.applied == AppliedState.EXTERNALLY_THAWED);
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
            if (isPending(entry)) {
                result.add(entry);
            }
        }
        return Collections.unmodifiableList(result);
    }
}
