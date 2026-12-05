package com.hai.helium.action;

import com.hai.helium.HiddenSet;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 批量保存三步编排规划器（T5.12 / T5.27 / §5.5 顺序）。
 *
 * <p>严格保证"图标永不先于冻结露出"：
 * <ol>
 *   <li>步骤①：先对所有「新开启收纳（!oldIconHidden && newIconHidden）」的包写入 {@code HiddenSet}；</li>
 *   <li>步骤②：对非 missing 包执行冻结/解冻（missing 包跳过步骤②）；</li>
 *   <li>步骤③：对「关闭收纳（oldIconHidden && !newIconHidden）」或「确认清除的 missing 包」移除收纳；
 *       若步骤②对该包失败，则保留其收纳状态不移除。</li>
 * </ol>
 */
public final class TransitionPlanner {

    public static final class AppChange {
        public final String packageName;
        public final boolean oldIconHidden;
        public final boolean oldFrozen;
        public final FreezeMethod oldFrozenBy;
        public final boolean newIconHidden;
        public final boolean newFrozen;
        public final boolean isSystemApp;
        public final boolean isMissing;
        public final boolean clearMissing;
        public final ManagedEntry existingEntry;
        public final boolean explicitRefreeze;

        public AppChange(String packageName,
                         boolean oldIconHidden, boolean oldFrozen, FreezeMethod oldFrozenBy,
                         boolean newIconHidden, boolean newFrozen,
                         boolean isSystemApp, boolean isMissing, boolean clearMissing,
                         ManagedEntry existingEntry) {
            this(packageName, oldIconHidden, oldFrozen, oldFrozenBy, newIconHidden, newFrozen,
                    isSystemApp, isMissing, clearMissing, existingEntry, false);
        }

        public AppChange(String packageName,
                         boolean oldIconHidden, boolean oldFrozen, FreezeMethod oldFrozenBy,
                         boolean newIconHidden, boolean newFrozen,
                         boolean isSystemApp, boolean isMissing, boolean clearMissing,
                         ManagedEntry existingEntry, boolean explicitRefreeze) {
            this.packageName = packageName;
            this.oldIconHidden = oldIconHidden;
            this.oldFrozen = oldFrozen;
            this.oldFrozenBy = oldFrozenBy;
            this.newIconHidden = newIconHidden;
            this.newFrozen = newFrozen;
            this.isSystemApp = isSystemApp;
            this.isMissing = isMissing;
            this.clearMissing = clearMissing;
            this.existingEntry = existingEntry;
            this.explicitRefreeze = explicitRefreeze;
        }
    }

    public static final class Plan {
        public final List<AppChange> step1AddStash;
        public final List<AppChange> step2ApplyFreeze;
        public final List<AppChange> step2UndoFreeze;
        public final List<AppChange> step2ClearFrozenOnly;
        public final List<AppChange> step3RemoveStash;
        public final List<AppChange> clearMissingEntries;
        public final Map<String, AppChange> byPackage;

        public Plan(List<AppChange> step1AddStash,
                    List<AppChange> step2ApplyFreeze,
                    List<AppChange> step2UndoFreeze,
                    List<AppChange> step3RemoveStash,
                    List<AppChange> clearMissingEntries,
                    Map<String, AppChange> byPackage) {
            this(step1AddStash, step2ApplyFreeze, step2UndoFreeze, Collections.emptyList(),
                    step3RemoveStash, clearMissingEntries, byPackage);
        }

        public Plan(List<AppChange> step1AddStash,
                    List<AppChange> step2ApplyFreeze,
                    List<AppChange> step2UndoFreeze,
                    List<AppChange> step2ClearFrozenOnly,
                    List<AppChange> step3RemoveStash,
                    List<AppChange> clearMissingEntries,
                    Map<String, AppChange> byPackage) {
            this.step1AddStash = Collections.unmodifiableList(step1AddStash);
            this.step2ApplyFreeze = Collections.unmodifiableList(step2ApplyFreeze);
            this.step2UndoFreeze = Collections.unmodifiableList(step2UndoFreeze);
            this.step2ClearFrozenOnly = Collections.unmodifiableList(step2ClearFrozenOnly);
            this.step3RemoveStash = Collections.unmodifiableList(step3RemoveStash);
            this.clearMissingEntries = Collections.unmodifiableList(clearMissingEntries);
            this.byPackage = Collections.unmodifiableMap(byPackage);
        }

        public boolean hasStep1() {
            return !step1AddStash.isEmpty();
        }

        public boolean hasStep2() {
            return !step2ApplyFreeze.isEmpty() || !step2UndoFreeze.isEmpty();
        }

        public boolean hasStep3() {
            return !step3RemoveStash.isEmpty() || !clearMissingEntries.isEmpty();
        }
    }

    private TransitionPlanner() {
    }

    public static Plan plan(List<AppChange> changes) {
        List<AppChange> step1 = new ArrayList<>();
        List<AppChange> step2Apply = new ArrayList<>();
        List<AppChange> step2Undo = new ArrayList<>();
        List<AppChange> step2ClearOnly = new ArrayList<>();
        List<AppChange> step3 = new ArrayList<>();
        List<AppChange> clearMissing = new ArrayList<>();
        Map<String, AppChange> byPkg = new LinkedHashMap<>();

        if (changes != null) {
            for (AppChange c : changes) {
                if (c == null || c.packageName == null) {
                    continue;
                }
                byPkg.put(c.packageName, c);
                if (c.isMissing) {
                    if (c.clearMissing) {
                        clearMissing.add(c);
                        if (c.oldIconHidden) {
                            step3.add(c);
                        }
                    }
                    continue;
                }
                if (!c.oldIconHidden && c.newIconHidden) {
                    step1.add(c);
                }
                if ((!c.oldFrozen && c.newFrozen) || (c.explicitRefreeze && c.newFrozen)) {
                    step2Apply.add(c);
                } else if (c.oldFrozen && !c.newFrozen) {
                    boolean alreadyThawedNoMethod = c.existingEntry != null
                            && c.existingEntry.thawed
                            && c.existingEntry.applied == AppliedState.THAWED
                            && c.existingEntry.frozenBy == null;
                    if (alreadyThawedNoMethod) {
                        step2ClearOnly.add(c);
                    } else {
                        step2Undo.add(c);
                    }
                }
                if (c.oldIconHidden && !c.newIconHidden) {
                    step3.add(c);
                }
            }
        }
        return new Plan(step1, step2Apply, step2Undo, step2ClearOnly, step3, clearMissing, byPkg);
    }

    /** 根据基线集合计算步骤①的目标 HiddenSet。 */
    public static HiddenSet buildStep1Target(HiddenSet baseline, Plan plan) {
        Set<String> next = baseline == null ? new LinkedHashSet<>() : new LinkedHashSet<>(baseline.snapshot());
        for (AppChange c : plan.step1AddStash) {
            next.add(c.packageName);
        }
        return new HiddenSet(next);
    }

    /**
     * 根据步骤①返回的（或重读的）基线集合计算步骤③的目标 HiddenSet，
     * 排除步骤②失败项与窗口内被重新安装的 missing 项。
     */
    public static HiddenSet buildStep3Target(HiddenSet baseline,
                                             Plan plan,
                                             Set<String> step2FailedPackages,
                                             Set<String> reinstalledMissingPackages) {
        Set<String> next = baseline == null ? new LinkedHashSet<>() : new LinkedHashSet<>(baseline.snapshot());
        for (AppChange c : plan.step3RemoveStash) {
            if (step2FailedPackages != null && step2FailedPackages.contains(c.packageName)) {
                continue;
            }
            if (c.isMissing && reinstalledMissingPackages != null
                    && reinstalledMissingPackages.contains(c.packageName)) {
                continue;
            }
            next.remove(c.packageName);
        }
        return new HiddenSet(next);
    }
}
