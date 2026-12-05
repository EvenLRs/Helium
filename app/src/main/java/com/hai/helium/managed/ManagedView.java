package com.hai.helium.managed;

import com.hai.helium.HiddenSet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link HiddenSet}（框架收纳真相源）与 {@link ManagedStore}（台账与冻结意图）合并后的只读视图。
 *
 * <p>落实 architecture §5.2 不变式及 Q-M 派生 {@code missing} 视图：
 * <ul>
 *   <li>在 {@code HiddenSet} 但不在 {@code ManagedStore} → 隐式条目 {@code {iconHidden=true, frozen=false}}；</li>
 *   <li>在 {@code ManagedStore} 记 {@code iconHidden=true} 但不在 {@code HiddenSet} → 以 {@code ConfigStore} 为准，标 {@code needsVerification=true}，不回写磁盘；</li>
 *   <li>在 {@code ManagedStore} 记 {@code iconHidden=false} 但在 {@code HiddenSet} → 以 {@code ConfigStore} 为准（{@code iconHidden=true}）；</li>
 *   <li>{@code missing} 集合中的包从 {@link #activeEntries()} 排除，仅暴露于 {@link #missingEntries()}，永不持久化。</li>
 * </ul>
 */
public final class ManagedView {

    private final Map<String, ManagedEntry> allEntries;
    private final List<ManagedEntry> activeEntries;
    private final List<ManagedEntry> missingEntries;
    private final List<ManagedEntry> needsVerificationEntries;

    private ManagedView(Map<String, ManagedEntry> allEntries,
                        List<ManagedEntry> activeEntries,
                        List<ManagedEntry> missingEntries,
                        List<ManagedEntry> needsVerificationEntries) {
        this.allEntries = Collections.unmodifiableMap(allEntries);
        this.activeEntries = Collections.unmodifiableList(activeEntries);
        this.missingEntries = Collections.unmodifiableList(missingEntries);
        this.needsVerificationEntries = Collections.unmodifiableList(needsVerificationEntries);
    }

    public static ManagedView build(HiddenSet hiddenSet,
                                    ManagedStore.Snapshot storeSnapshot,
                                    Set<String> missing) {
        Set<String> hidden = hiddenSet == null ? Collections.emptySet() : hiddenSet.snapshot();
        Map<String, ManagedEntry> stored = storeSnapshot == null
                ? Collections.emptyMap()
                : storeSnapshot.entries;
        Set<String> missingSet = missing == null ? Collections.emptySet() : new LinkedHashSet<>(missing);

        Map<String, ManagedEntry> merged = new LinkedHashMap<>();
        List<ManagedEntry> active = new ArrayList<>();
        List<ManagedEntry> missingOut = new ArrayList<>();
        List<ManagedEntry> needsVerificationOut = new ArrayList<>();

        // 1. 先处理 ManagedStore 中已有条目
        for (ManagedEntry raw : stored.values()) {
            String pkg = raw.packageName;
            boolean inHidden = hidden.contains(pkg);
            ManagedEntry effective;
            if (raw.iconHidden && !inHidden) {
                // ConfigStore 为准，标"待核对"，不回写
                effective = raw.toBuilder()
                        .iconHidden(false)
                        .needsVerification(true)
                        .build();
            } else if (!raw.iconHidden && inHidden) {
                // ConfigStore 为准，呈现为 iconHidden=true
                effective = raw.toBuilder()
                        .iconHidden(true)
                        .needsVerification(false)
                        .build();
            } else {
                effective = raw.needsVerification
                        ? raw.toBuilder().needsVerification(false).build()
                        : raw;
            }
            merged.put(pkg, effective);
            if (effective.needsVerification) {
                needsVerificationOut.add(effective);
            }
            if (effective.inList()) {
                if (missingSet.contains(pkg)) {
                    missingOut.add(effective);
                } else {
                    active.add(effective);
                }
            }
        }

        // 2. 再补充仅在 HiddenSet 中的隐式条目（旧用户零迁移）
        for (String pkg : hidden) {
            if (!merged.containsKey(pkg)) {
                ManagedEntry implicit = ManagedEntry.implicitHidden(pkg);
                merged.put(pkg, implicit);
                if (missingSet.contains(pkg)) {
                    missingOut.add(implicit);
                } else {
                    active.add(implicit);
                }
            }
        }

        return new ManagedView(merged, active, missingOut, needsVerificationOut);
    }

    public ManagedEntry get(String packageName) {
        return allEntries.get(packageName);
    }

    public Map<String, ManagedEntry> allEntries() {
        return allEntries;
    }

    /** 仍在列表且未确认缺失的应用。 */
    public List<ManagedEntry> activeEntries() {
        return activeEntries;
    }

    /** Q-M：已确认不存在的应用（派生列表，不持久化）。 */
    public List<ManagedEntry> missingEntries() {
        return missingEntries;
    }

    /** ManagedStore 记为已收纳但 ConfigStore 中不存在的待核对条目。 */
    public List<ManagedEntry> needsVerificationEntries() {
        return needsVerificationEntries;
    }

    /** 当前有效收纳集合（排除 missing？注：ConfigStore 权威视图由调用方决定，此处返回 active+missing 中的 iconHidden）。 */
    public HiddenSet effectiveHiddenSet() {
        HiddenSet set = new HiddenSet();
        for (ManagedEntry e : allEntries.values()) {
            if (e.iconHidden) {
                set.add(e.packageName);
            }
        }
        return set;
    }
}
