package com.hai.helium.managed

import java.util.Collections

/** 005：冻结区中氦临时解冻或被外部解冻的待冻结条目。 */
object PendingFreeze {

    /** 是否仍需冻结。条目是否存在于当前用户由调用方判断。 */
    @JvmStatic
    fun isPending(entry: ManagedEntry?): Boolean =
        entry != null &&
            entry.frozen &&
            entry.applied != AppliedState.UNKNOWN &&
            (entry.thawed || entry.applied == AppliedState.EXTERNALLY_THAWED)

    @JvmStatic
    fun compute(view: ManagedView?): List<ManagedEntry> {
        if (view == null) return emptyList()
        return compute(view.activeEntries())
    }

    @JvmStatic
    fun compute(activeEntries: List<ManagedEntry>?): List<ManagedEntry> {
        if (activeEntries.isNullOrEmpty()) return emptyList()
        val result = ArrayList<ManagedEntry>()
        for (entry in activeEntries) {
            if (isPending(entry)) {
                result.add(entry)
            }
        }
        return Collections.unmodifiableList(result)
    }
}
