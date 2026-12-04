package com.hai.helium.action;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;
import com.hai.helium.RestoreGate;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.MissingEntryCleaner;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.IconHideStrategy;
import com.hai.helium.platform.PackageState;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 批量保存与全部移出编排器（T5.13 / T5.15 / T5.27 / A-T05 / A-R02 / A-R05 / N-R01）。
 */
public final class ActionOrchestrator {

    public interface ProgressListener {
        void onProgress(int done, int total, String currentPackage);
    }

    public static final class AppOutcome {
        public final String packageName;
        public final boolean step1Ok;
        public final ActionResult step2Result;
        public final boolean step3Ok;
        public final boolean missingCleared;
        public final boolean reinstalledSkipped;

        public AppOutcome(String packageName, boolean step1Ok, ActionResult step2Result,
                          boolean step3Ok, boolean missingCleared, boolean reinstalledSkipped) {
            this.packageName = packageName;
            this.step1Ok = step1Ok;
            this.step2Result = step2Result;
            this.step3Ok = step3Ok;
            this.missingCleared = missingCleared;
            this.reinstalledSkipped = reinstalledSkipped;
        }
    }

    public static final class BatchResult {
        public final ConfigStore.SaveResult step1SaveResult;
        public final ConfigStore.SaveResult step3SaveResult;
        public final ConfigStore.Snapshot latestSnapshot;
        public final Map<String, AppOutcome> appOutcomes;
        public final Set<String> reinstalledMissing;
        public final boolean abortedOnStep1Unknown;

        public BatchResult(ConfigStore.SaveResult step1SaveResult,
                           ConfigStore.SaveResult step3SaveResult,
                           ConfigStore.Snapshot latestSnapshot,
                           Map<String, AppOutcome> appOutcomes,
                           Set<String> reinstalledMissing,
                           boolean abortedOnStep1Unknown) {
            this.step1SaveResult = step1SaveResult;
            this.step3SaveResult = step3SaveResult;
            this.latestSnapshot = latestSnapshot;
            this.appOutcomes = Collections.unmodifiableMap(appOutcomes);
            this.reinstalledMissing = Collections.unmodifiableSet(reinstalledMissing);
            this.abortedOnStep1Unknown = abortedOnStep1Unknown;
        }
    }

    public interface TokenRetirer {
        void retire(String pkg, int userId, long nowMs) throws IOException;
    }

    private final OperationCoordinator coordinator;
    private final IconHideStrategy iconHide;
    private final FreezeEngine freezeEngine;
    private final AppStateReader stateReader;
    private final MissingEntryCleaner missingCleaner;
    private final TokenRetirer tokenRetirer;

    public ActionOrchestrator(OperationCoordinator coordinator,
                              IconHideStrategy iconHide,
                              FreezeEngine freezeEngine,
                              AppStateReader stateReader,
                              MissingEntryCleaner missingCleaner) {
        this(coordinator, iconHide, freezeEngine, stateReader, missingCleaner, null);
    }

    public ActionOrchestrator(OperationCoordinator coordinator,
                              IconHideStrategy iconHide,
                              FreezeEngine freezeEngine,
                              AppStateReader stateReader,
                              MissingEntryCleaner missingCleaner,
                              TokenRetirer tokenRetirer) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.iconHide = Objects.requireNonNull(iconHide, "iconHide");
        this.freezeEngine = Objects.requireNonNull(freezeEngine, "freezeEngine");
        this.stateReader = Objects.requireNonNull(stateReader, "stateReader");
        this.missingCleaner = missingCleaner;
        this.tokenRetirer = tokenRetirer;
    }

    public BatchResult execute(TransitionPlanner.Plan plan,
                               int userId,
                               FreezeMethod globalMethod,
                               boolean forceStopOnFreeze,
                               ProtectedPackages.ProtectionSnapshot protection,
                               PrivilegedExecutor executor,
                               ProgressListener progress) {
        ManagedStore.Snapshot storeSnap = coordinator.loadStore();
        if (storeSnap.isReadOnly()) {
            return new BatchResult(null, null, null, Collections.emptyMap(),
                    Collections.emptySet(), false);
        }

        // W3-R4-T01 / W3-R5-T01: 若存在未完成的在途意图，先按真实状态对账；
        // 仍未解决的 intent 按包挡住重发、台账清理与步骤③。
        if (!storeSnap.intents.isEmpty()) {
            try {
                coordinator.reconcileOnStartup(stateReader, executor);
            } catch (IOException ignored) {
            }
            storeSnap = coordinator.loadStore();
        }
        if (!storeSnap.clearIntents.isEmpty() && missingCleaner != null) {
            try {
                coordinator.reconcileClearIntents(
                        stateReader, executor, iconHide.load(), missingCleaner, userId);
            } catch (IOException ignored) {
            }
            storeSnap = coordinator.loadStore();
        }
        if (!storeSnap.saveIntents.isEmpty()) {
            try {
                coordinator.reconcileSaveIntents(
                        iconHide.load(),
                        tokenRetirer == null ? null : tokenRetirer::retire,
                        userId);
            } catch (IOException ignored) {
            }
            storeSnap = coordinator.loadStore();
        }
        Set<String> unresolvedIntentPkgs = OperationCoordinator.unresolvedIntentPackages(storeSnap);
        Set<String> pendingRetireEvidencePkgs = new LinkedHashSet<>();
        for (ManagedStore.SaveIntentRecord sv : storeSnap.saveIntents) {
            if (sv != null && sv.retirePackages != null) {
                pendingRetireEvidencePkgs.addAll(sv.retirePackages);
            }
        }
        ConfigStore.Snapshot preConfig = iconHide.load();
        boolean preConfigConfirmed = preConfig != null
                && preConfig.synced
                && !preConfig.unconfirmed
                && !preConfig.degraded
                && preConfig.hidden != null;

        List<TransitionPlanner.AppChange> effectiveChanges = new ArrayList<>(plan.byPackage.size());
        Map<String, ActionResult> preCompletedStep2 = new LinkedHashMap<>();
        for (TransitionPlanner.AppChange origChange : plan.byPackage.values()) {
            String pkg = origChange.packageName;
            ManagedEntry freshEntry = storeSnap.entries.get(pkg);
            boolean freshIcon = preConfigConfirmed
                    ? preConfig.hidden.contains(pkg)
                    : origChange.oldIconHidden;
            boolean freshFrozen = freshEntry != null ? freshEntry.frozen : false;
            FreezeMethod freshFrozenBy = freshEntry != null ? freshEntry.frozenBy : null;

            // 未解决的在途 intent 或待撤销证据尚未落盘 → 按包挡住重加、重发与步骤③
            if (unresolvedIntentPkgs.contains(pkg)
                    || (pendingRetireEvidencePkgs.contains(pkg)
                            && (origChange.newIconHidden || origChange.newFrozen))) {
                preCompletedStep2.put(pkg, ActionResult.of(
                        ActionStatus.UNKNOWN, pkg, null,
                        pendingRetireEvidencePkgs.contains(pkg)
                                ? "Pending token retirement must be reconciled before re-adding"
                                : "Unresolved in-flight operation"));
                effectiveChanges.add(new TransitionPlanner.AppChange(
                        pkg, freshIcon, freshFrozen, freshFrozenBy,
                        freshIcon, freshFrozen,
                        origChange.isSystemApp, false, false, freshEntry, false));
                continue;
            }
            // 前次 apply 已发出但结果 UNKNOWN → 必须先对账确认，禁止直接重排 apply
            if (!origChange.isMissing && origChange.newFrozen && freshEntry != null
                    && freshEntry.applied == AppliedState.UNKNOWN) {
                preCompletedStep2.put(pkg, ActionResult.of(
                        ActionStatus.UNKNOWN, pkg, null, "Previous operation unconfirmed"));
                effectiveChanges.add(new TransitionPlanner.AppChange(
                        pkg, freshIcon, freshFrozen, freshFrozenBy,
                        origChange.newIconHidden, freshFrozen,
                        origChange.isSystemApp, false, false, freshEntry, false));
                continue;
            }
            // 步骤②已在上一轮完成（例如②undo 成功而③失败）→ 跳过重复 undo/apply
            if (!origChange.isMissing && !origChange.explicitRefreeze
                    && freshFrozen == origChange.newFrozen
                    && origChange.oldFrozen != origChange.newFrozen) {
                preCompletedStep2.put(pkg, ActionResult.of(
                        ActionStatus.ALREADY_IN_STATE, pkg, freshFrozenBy, "Step 2 already in target state"));
            }
            effectiveChanges.add(new TransitionPlanner.AppChange(
                    pkg, freshIcon, freshFrozen, freshFrozenBy,
                    origChange.newIconHidden, origChange.newFrozen,
                    origChange.isSystemApp, origChange.isMissing, origChange.clearMissing,
                    freshEntry, origChange.explicitRefreeze));
        }
        plan = TransitionPlanner.plan(effectiveChanges);

        ConfigStore.SaveResult step1Res = null;
        ConfigStore.Snapshot step3BaselineSnap = null;
        Set<String> step2Failed = new LinkedHashSet<>();
        Map<String, ActionResult> step2Results = new LinkedHashMap<>(preCompletedStep2);
        for (Map.Entry<String, ActionResult> e : preCompletedStep2.entrySet()) {
            if (!e.getValue().isSuccess()) {
                step2Failed.add(e.getKey());
            }
        }

        // 步骤①：开收纳
        if (plan.hasStep1()) {
            ConfigStore.Snapshot baseSnap = preConfig != null ? preConfig : iconHide.load();
            HiddenSet step1Target = TransitionPlanner.buildStep1Target(baseSnap.hidden, plan);
            step1Res = iconHide.save(step1Target);
            if (step1Res.status == ConfigStore.SaveStatus.UNKNOWN_STATE) {
                // T05: 步骤① UNKNOWN_STATE → 中止步骤③，保全收纳
                Map<String, AppOutcome> aborted = new LinkedHashMap<>();
                for (String pkg : plan.byPackage.keySet()) {
                    aborted.put(pkg, new AppOutcome(pkg, false, null, false, false, false));
                }
                return new BatchResult(step1Res, null, iconHide.load(), aborted,
                        Collections.emptySet(), true);
            }
            step3BaselineSnap = iconHide.load();
        }

        // 步骤②：冻结 / 解冻（每个非 missing 应用独立）
        int totalStep2 = plan.step2ApplyFreeze.size() + plan.step2UndoFreeze.size() + plan.step2ClearFrozenOnly.size();
        int done = 0;
        for (TransitionPlanner.AppChange c : plan.step2ApplyFreeze) {
            if (progress != null) progress.onProgress(done, totalStep2, c.packageName);
            ActionResult res = freezeEngine.apply(
                    c.packageName, userId, globalMethod, forceStopOnFreeze,
                    c.isSystemApp, protection, executor, c.existingEntry);
            step2Results.put(c.packageName, res);
            if (!res.isSuccess()) {
                step2Failed.add(c.packageName);
            }
            done++;
        }
        for (TransitionPlanner.AppChange c : plan.step2ClearFrozenOnly) {
            if (progress != null) progress.onProgress(done, totalStep2, c.packageName);
            updateFrozenFlagCleared(c.packageName, c.oldIconHidden);
            step2Results.put(c.packageName, ActionResult.of(
                    ActionStatus.ALREADY_IN_STATE, c.packageName, null, "Already thawed; cleared freeze intent"));
            done++;
        }
        for (TransitionPlanner.AppChange c : plan.step2UndoFreeze) {
            if (progress != null) progress.onProgress(done, totalStep2, c.packageName);
            FreezeMethod method = c.oldFrozenBy != null
                    ? c.oldFrozenBy
                    : (c.existingEntry != null ? c.existingEntry.frozenBy : null);
            ActionResult res;
            if (c.existingEntry != null && c.existingEntry.applied == AppliedState.EXTERNALLY_THAWED) {
                // W3-T02 / W3-R2-T01: 移出前复核外部解冻证据；仍已解冻则仅清理台账与待办，零系统 undo；
                // 再次外部冻结且缺严格氦归因时标 UNKNOWN 并清旧方法/原值，零 undo。
                PackageState st = stateReader.read(c.packageName, userId, executor);
                if (st.exists == PackageState.Exists.MISSING) {
                    res = ActionResult.of(ActionStatus.TARGET_MISSING, c.packageName, method, "Target missing");
                } else if (OperationCoordinator.isConfirmedExternallyThawed(method, st)) {
                    updateFrozenFlagCleared(c.packageName, c.oldIconHidden);
                    res = ActionResult.of(ActionStatus.ALREADY_IN_STATE, c.packageName, method, "Externally thawed; cleared");
                } else if (OperationCoordinator.isConfirmedRefrozen(method, st)
                        && OperationCoordinator.hasStrictHeliumAttribution(method, st)) {
                    res = freezeEngine.undo(c.packageName, userId, method, c.existingEntry, executor, false);
                    if (res.isSuccess()) {
                        updateFrozenFlagCleared(c.packageName, c.oldIconHidden);
                    }
                } else {
                    markEntryUnknown(c.packageName);
                    res = ActionResult.of(ActionStatus.UNKNOWN, c.packageName, method, "Unconfirmed state");
                }
            } else if (c.existingEntry != null && c.existingEntry.applied == AppliedState.UNKNOWN) {
                // W3-R2-T01: UNKNOWN 条目禁止沿用旧 frozenBy 发 undo；仅完整特权确认已全部解冻时清理。
                PackageState st = stateReader.read(c.packageName, userId, executor);
                if (st.exists == PackageState.Exists.MISSING) {
                    res = ActionResult.of(ActionStatus.TARGET_MISSING, c.packageName, null, "Target missing");
                } else if (OperationCoordinator.isConfirmedAllUnfrozen(st)) {
                    updateFrozenFlagCleared(c.packageName, c.oldIconHidden);
                    res = ActionResult.of(ActionStatus.ALREADY_IN_STATE, c.packageName, null, "Confirmed unfrozen");
                } else {
                    markEntryUnknown(c.packageName);
                    res = ActionResult.of(ActionStatus.UNKNOWN, c.packageName, null, "State unknown");
                }
            } else if (method == null) {
                // W3-T03: 无可信方式或归因时，仅在完整特权确认已全部解冻时清理；其余保守保留 UNKNOWN，零系统 undo
                PackageState st = stateReader.read(c.packageName, userId, executor);
                if (st.exists == PackageState.Exists.MISSING) {
                    res = ActionResult.of(ActionStatus.TARGET_MISSING, c.packageName, null, "Target missing");
                } else if (OperationCoordinator.isConfirmedAllUnfrozen(st)) {
                    updateFrozenFlagCleared(c.packageName, c.oldIconHidden);
                    res = ActionResult.of(ActionStatus.ALREADY_IN_STATE, c.packageName, null, "Confirmed unfrozen");
                } else {
                    markEntryUnknown(c.packageName);
                    res = ActionResult.of(ActionStatus.UNKNOWN, c.packageName, null, "State unknown without reliable method");
                }
            } else {
                res = freezeEngine.undo(c.packageName, userId, method, c.existingEntry, executor, false);
                if (res.isSuccess()) {
                    // 取消冻结后清理冻结位，iconHidden 由最终已确认 HiddenSet 读回统一同步
                    updateFrozenFlagCleared(c.packageName, c.oldIconHidden);
                }
            }
            step2Results.put(c.packageName, res);
            if (!res.isSuccess()) {
                step2Failed.add(c.packageName);
            }
            done++;
        }

        // R02：步骤③前复读待清除的 missing 应用，若窗口内已重新安装则保留条目不清除
        Set<String> reinstalled = new LinkedHashSet<>();
        List<String> confirmedToClear = new ArrayList<>();
        for (TransitionPlanner.AppChange c : plan.clearMissingEntries) {
            PackageState st = stateReader.read(c.packageName, userId, executor);
            if (st.exists == PackageState.Exists.PRESENT) {
                reinstalled.add(c.packageName);
            } else if (st.exists == PackageState.Exists.MISSING) {
                confirmedToClear.add(c.packageName);
            } else {
                // AMBIGUOUS 永不清除
                reinstalled.add(c.packageName);
            }
        }

        // 步骤③：关收纳 + 合并清除 missing（R05：有步骤①用其回读；B-only 重新 load()）
        // R02/R04 + C1/E1：先计算实际远端目标与完整增量，任何远端写之前先持久化 clearIntent/saveIntent(PLANNED)；落盘失败则中止远端写
        boolean needClear = !confirmedToClear.isEmpty() && missingCleaner != null;
        boolean needHiddenSetStep3 = !plan.step3RemoveStash.isEmpty();
        if (step3BaselineSnap == null && (needClear || needHiddenSetStep3)) {
            step3BaselineSnap = iconHide.load();
        }
        boolean willSaveStep3 = false;
        HiddenSet step3Target = null;
        if (needHiddenSetStep3 && (plan.hasStep1() || !step3BaselineSnap.unconfirmed)) {
            step3Target = TransitionPlanner.buildStep3Target(
                    step3BaselineSnap.hidden, plan, step2Failed, reinstalled);
            willSaveStep3 = !step3Target.snapshot().equals(step3BaselineSnap.hidden.snapshot())
                    || step3BaselineSnap.unconfirmed;
        }
        List<String> baselineList = step3BaselineSnap != null && step3BaselineSnap.hidden != null
                ? new ArrayList<>(step3BaselineSnap.hidden.snapshot())
                : Collections.emptyList();
        List<String> actualRemoveFromHidden = new ArrayList<>();
        if (step3Target != null) {
            for (String pkg : baselineList) {
                if (!step3Target.contains(pkg)) {
                    actualRemoveFromHidden.add(pkg);
                }
            }
        } else if (needClear) {
            for (String pkg : confirmedToClear) {
                if (baselineList.contains(pkg)) {
                    actualRemoveFromHidden.add(pkg);
                }
            }
        }
        List<String> step3RetirePkgs = new ArrayList<>();
        if (tokenRetirer != null) {
            for (TransitionPlanner.AppChange c : plan.byPackage.values()) {
                if (c.isMissing
                        || unresolvedIntentPkgs.contains(c.packageName)
                        || step2Failed.contains(c.packageName)) {
                    continue;
                }
                // C1：仅真正退出管理（不再冻结且不再收纳）的包才登记 retirePackages；仍保持冻结的包不得撤销
                boolean exitingManagement = !c.newFrozen && !c.newIconHidden
                        && (c.oldFrozen || c.oldIconHidden);
                if (exitingManagement) {
                    step3RetirePkgs.add(c.packageName);
                }
            }
        }

        ManagedStore.ClearIntentRecord plannedClear = null;
        String step3SaveIntentId = null;
        if (needClear) {
            step3SaveIntentId = UUID.randomUUID().toString();
            plannedClear = persistClearIntentPlanned(
                    confirmedToClear, baselineList, actualRemoveFromHidden,
                    step3SaveIntentId, "STEP3_CLEAR", step3RetirePkgs);
            if (plannedClear == null) {
                return new BatchResult(step1Res, null, step3BaselineSnap, Collections.emptyMap(),
                        reinstalled, false);
            }
        } else if (willSaveStep3 && (!actualRemoveFromHidden.isEmpty() || !step3RetirePkgs.isEmpty())) {
            step3SaveIntentId = persistSaveIntentPlanned(
                    "STEP3_SAVE", actualRemoveFromHidden, baselineList, step3RetirePkgs);
            if (step3SaveIntentId == null) {
                return new BatchResult(step1Res, null, step3BaselineSnap, Collections.emptyMap(),
                        reinstalled, false);
            }
        }

        ConfigStore.SaveResult step3Res = null;
        if (needHiddenSetStep3) {
            if (!plan.hasStep1() && step3BaselineSnap.unconfirmed) {
                step3Res = step1Res; // null -> 保留未确认
            } else if (willSaveStep3) {
                step3Res = iconHide.save(step3Target);
            }
        }

        boolean step3HiddenOk = !needHiddenSetStep3
                || (step3Res != null && step3Res.isApplied())
                || (step3Res == null && step3BaselineSnap != null
                        && step3BaselineSnap.synced && !step3BaselineSnap.unconfirmed && !step3BaselineSnap.degraded);

        ConfigStore.Snapshot finalSnap = iconHide.load();
        boolean finalConfirmed = finalSnap != null
                && finalSnap.synced
                && !finalSnap.unconfirmed
                && !finalSnap.degraded
                && finalSnap.hidden != null;

        // 仅在步骤③确认成功后推进 HIDDENSET_DONE → 统一逐包复读清理 → COMMITTED（R02/R04）
        if (plannedClear != null && step3HiddenOk) {
            advanceAndCompleteClearIntent(plannedClear, userId, executor, finalSnap, finalConfirmed);
        }
        if (finalConfirmed && missingCleaner != null && !coordinator.loadStore().clearIntents.isEmpty()) {
            try {
                coordinator.reconcileClearIntents(stateReader, executor, finalSnap, missingCleaner, userId);
            } catch (IOException ignored) {
            }
        }
        if (finalConfirmed && !coordinator.loadStore().saveIntents.isEmpty()) {
            try {
                coordinator.reconcileSaveIntents(
                        finalSnap, tokenRetirer == null ? null : tokenRetirer::retire, userId);
            } catch (IOException ignored) {
            }
        }

        // 按已确认的 HiddenSet 实际读回值同步所有涉及条目的 iconHidden 镜像（与移出同提交写入 pendingRetires）
        if (finalConfirmed) {
            for (TransitionPlanner.AppChange c : plan.byPackage.values()) {
                if (c.isMissing && confirmedToClear.contains(c.packageName) && step3HiddenOk) {
                    continue;
                }
                boolean actualHidden = finalSnap.hidden.contains(c.packageName);
                syncEntryIconHidden(c.packageName, actualHidden, userId);
            }
        }

        // D28：普通移出确认后将旧快捷方式令牌转为墓碑（保留项/失败项/未决项不撤销；不调用 disableShortcuts）
        if (tokenRetirer != null && step3HiddenOk) {
            ManagedStore.Snapshot afterSync = coordinator.loadStore();
            long now = System.currentTimeMillis();
            for (TransitionPlanner.AppChange c : plan.byPackage.values()) {
                if (c.isMissing
                        || unresolvedIntentPkgs.contains(c.packageName)
                        || step2Failed.contains(c.packageName)) {
                    continue;
                }
                boolean wasRemoval = (c.oldFrozen && !c.newFrozen) || (c.oldIconHidden && !c.newIconHidden);
                if (wasRemoval && afterSync.entries.get(c.packageName) == null) {
                    try {
                        tokenRetirer.retire(c.packageName, userId, now);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        if (step3SaveIntentId != null && finalConfirmed && step3HiddenOk && plannedClear == null) {
            try {
                coordinator.removeSaveIntent(step3SaveIntentId);
            } catch (IOException ignored) {
            }
        }

        Map<String, AppOutcome> outcomes = new LinkedHashMap<>();
        for (TransitionPlanner.AppChange c : plan.byPackage.values()) {
            boolean s1 = !c.newIconHidden || c.oldIconHidden || (step1Res != null && step1Res.isApplied());
            ActionResult s2 = step2Results.get(c.packageName);
            boolean s3 = !c.oldIconHidden || c.newIconHidden || (step3HiddenOk && !step2Failed.contains(c.packageName));
            boolean cleared = confirmedToClear.contains(c.packageName) && step3HiddenOk;
            boolean re = reinstalled.contains(c.packageName);
            outcomes.put(c.packageName, new AppOutcome(c.packageName, s1, s2, s3, cleared, re));
        }
        return new BatchResult(step1Res, step3Res, finalSnap, outcomes, reinstalled, false);
    }

    /**
     * T5.15 / A-T05 / A-R05：全部移出列表。
     */
    public BatchResult removeAll(ManagedView view,
                                 int userId,
                                 PrivilegedExecutor executor) {
        if (view == null) {
            return new BatchResult(null, null, null, Collections.emptyMap(),
                    Collections.emptySet(), false);
        }
        ManagedStore.Snapshot storeSnap = coordinator.loadStore();
        if (!storeSnap.isReadOnly() && !storeSnap.intents.isEmpty()) {
            try {
                coordinator.reconcileOnStartup(stateReader, executor);
            } catch (IOException ignored) {
            }
            storeSnap = coordinator.loadStore();
        }
        if (!storeSnap.isReadOnly() && !storeSnap.saveIntents.isEmpty()) {
            try {
                coordinator.reconcileSaveIntents(
                        iconHide.load(),
                        tokenRetirer == null ? null : tokenRetirer::retire,
                        userId);
            } catch (IOException ignored) {
            }
            storeSnap = coordinator.loadStore();
        }
        Set<String> unresolvedIntentPkgs = OperationCoordinator.unresolvedIntentPackages(storeSnap);

        ConfigStore.Snapshot baseline = iconHide.load();
        Set<String> keepHidden = new LinkedHashSet<>();
        Map<String, ActionResult> step2Results = new LinkedHashMap<>();
        List<String> clearMissing = new ArrayList<>();

        for (ManagedEntry e : view.activeEntries()) {
            if (unresolvedIntentPkgs.contains(e.packageName)) {
                step2Results.put(e.packageName, ActionResult.of(
                        ActionStatus.UNKNOWN, e.packageName, e.frozenBy, "Unresolved in-flight operation"));
                if (e.iconHidden) {
                    keepHidden.add(e.packageName);
                }
                continue;
            }
            if (e.frozen) {
                FreezeMethod method = e.frozenBy;
                if (e.applied == AppliedState.EXTERNALLY_THAWED) {
                    PackageState st = stateReader.read(e.packageName, userId, executor);
                    if (OperationCoordinator.isConfirmedExternallyThawed(method, st)) {
                        updateFrozenFlagCleared(e.packageName, e.iconHidden);
                        step2Results.put(e.packageName, ActionResult.of(
                                ActionStatus.ALREADY_IN_STATE, e.packageName, method, "Externally thawed; cleared"));
                    } else if (OperationCoordinator.isConfirmedRefrozen(method, st)
                            && OperationCoordinator.hasStrictHeliumAttribution(method, st)) {
                        ActionResult res = freezeEngine.undo(e.packageName, userId, method, e, executor, false);
                        step2Results.put(e.packageName, res);
                        if (res.isSuccess()) {
                            updateFrozenFlagCleared(e.packageName, e.iconHidden);
                        } else if (e.iconHidden) {
                            keepHidden.add(e.packageName);
                        }
                    } else {
                        markEntryUnknown(e.packageName);
                        step2Results.put(e.packageName, ActionResult.of(
                                ActionStatus.UNKNOWN, e.packageName, method, "Unconfirmed state"));
                        if (e.iconHidden) {
                            keepHidden.add(e.packageName);
                        }
                    }
                } else if (e.applied == AppliedState.UNKNOWN) {
                    PackageState st = stateReader.read(e.packageName, userId, executor);
                    if (OperationCoordinator.isConfirmedAllUnfrozen(st)) {
                        updateFrozenFlagCleared(e.packageName, e.iconHidden);
                        step2Results.put(e.packageName, ActionResult.of(
                                ActionStatus.ALREADY_IN_STATE, e.packageName, null, "Confirmed unfrozen"));
                    } else {
                        markEntryUnknown(e.packageName);
                        step2Results.put(e.packageName, ActionResult.of(
                                ActionStatus.UNKNOWN, e.packageName, null, "State unknown"));
                        if (e.iconHidden) {
                            keepHidden.add(e.packageName);
                        }
                    }
                } else if (method != null) {
                    ActionResult res = freezeEngine.undo(e.packageName, userId, method, e, executor, false);
                    step2Results.put(e.packageName, res);
                    if (res.isSuccess()) {
                        updateFrozenFlagCleared(e.packageName, e.iconHidden);
                    } else if (e.iconHidden) {
                        // R05：解冻失败但原本收纳者保留在保留集中
                        keepHidden.add(e.packageName);
                    }
                } else if (e.thawed && e.applied == AppliedState.THAWED) {
                    updateFrozenFlagCleared(e.packageName, e.iconHidden);
                } else {
                    PackageState st = stateReader.read(e.packageName, userId, executor);
                    if (OperationCoordinator.isConfirmedAllUnfrozen(st)) {
                        updateFrozenFlagCleared(e.packageName, e.iconHidden);
                        step2Results.put(e.packageName, ActionResult.of(
                                ActionStatus.ALREADY_IN_STATE, e.packageName, null, "Confirmed unfrozen"));
                    } else {
                        markEntryUnknown(e.packageName);
                        step2Results.put(e.packageName, ActionResult.of(
                                ActionStatus.UNKNOWN, e.packageName, null, "State unknown without reliable method"));
                        if (e.iconHidden) {
                            keepHidden.add(e.packageName);
                        }
                    }
                }
            }
        }
        for (ManagedEntry m : view.missingEntries()) {
            if (unresolvedIntentPkgs.contains(m.packageName)) {
                if (m.iconHidden) {
                    keepHidden.add(m.packageName);
                }
                continue;
            }
            // 全部移出前复读 missing 状态：PRESENT / AMBIGUOUS 保留，仅确认 MISSING 才加入清除
            PackageState st = stateReader.read(m.packageName, userId, null);
            if (st.exists == PackageState.Exists.MISSING) {
                clearMissing.add(m.packageName);
            } else {
                if (m.iconHidden) {
                    keepHidden.add(m.packageName);
                }
            }
        }

        boolean shouldSave = RestoreGate.decide(baseline.hidden.size(), baseline.unconfirmed)
                == RestoreGate.Decision.SHOW_CONFIRM || !baseline.hidden.isEmpty();
        List<String> baselineList = baseline != null && baseline.hidden != null
                ? new ArrayList<>(baseline.hidden.snapshot())
                : Collections.emptyList();
        List<String> actualRemoveFromHidden = new ArrayList<>();
        for (String pkg : baselineList) {
            if (!keepHidden.contains(pkg)) {
                actualRemoveFromHidden.add(pkg);
            }
        }
        List<String> removeAllRetirePkgs = new ArrayList<>();
        if (tokenRetirer != null) {
            for (ManagedEntry e : view.activeEntries()) {
                ActionResult step2Res = step2Results.get(e.packageName);
                if (!keepHidden.contains(e.packageName)
                        && (step2Res == null || step2Res.isSuccess())
                        && !unresolvedIntentPkgs.contains(e.packageName)) {
                    removeAllRetirePkgs.add(e.packageName);
                }
            }
        }

        ManagedStore.ClearIntentRecord plannedClear = null;
        String removeAllSaveIntentId = null;
        if (!clearMissing.isEmpty() && missingCleaner != null) {
            removeAllSaveIntentId = UUID.randomUUID().toString();
            plannedClear = persistClearIntentPlanned(
                    clearMissing, baselineList, actualRemoveFromHidden,
                    removeAllSaveIntentId, "REMOVE_ALL", removeAllRetirePkgs);
            if (plannedClear == null) {
                return new BatchResult(null, null, baseline, Collections.emptyMap(),
                        Collections.emptySet(), false);
            }
        } else if (shouldSave && (!actualRemoveFromHidden.isEmpty() || !removeAllRetirePkgs.isEmpty())) {
            removeAllSaveIntentId = persistSaveIntentPlanned(
                    "REMOVE_ALL", actualRemoveFromHidden, baselineList, removeAllRetirePkgs);
            if (removeAllSaveIntentId == null) {
                return new BatchResult(null, null, baseline, Collections.emptyMap(),
                        Collections.emptySet(), false);
            }
        }
        ConfigStore.SaveResult saveRes = null;
        if (shouldSave) {
            saveRes = iconHide.save(new HiddenSet(keepHidden));
        }

        boolean remoteOk = saveRes != null
                ? saveRes.isApplied()
                : (baseline.synced && !baseline.unconfirmed && !baseline.degraded);
        ConfigStore.Snapshot finalSnap = iconHide.load();
        boolean finalConfirmed = finalSnap != null
                && finalSnap.synced
                && !finalSnap.unconfirmed
                && !finalSnap.degraded
                && finalSnap.hidden != null;
        if (plannedClear != null && remoteOk) {
            boolean confirmedOrSaved = finalConfirmed || (saveRes != null && saveRes.isApplied());
            advanceAndCompleteClearIntent(plannedClear, userId, null, finalSnap, confirmedOrSaved);
        }
        if (finalConfirmed && missingCleaner != null && !coordinator.loadStore().clearIntents.isEmpty()) {
            try {
                coordinator.reconcileClearIntents(stateReader, executor, finalSnap, missingCleaner, userId);
            } catch (IOException ignored) {
            }
        }
        if (finalConfirmed && !coordinator.loadStore().saveIntents.isEmpty()) {
            try {
                coordinator.reconcileSaveIntents(
                        finalSnap, tokenRetirer == null ? null : tokenRetirer::retire, userId);
            } catch (IOException ignored) {
            }
        }
        if (saveRes == null || saveRes.isApplied()) {
            // 清理纯收纳残留条目（同提交写入 pendingRetires 防止移出后重加漏洞）
            try {
                long now = System.currentTimeMillis();
                coordinator.updateStore(s -> {
                    ManagedStore.Snapshot.Builder b = s.toBuilder();
                    List<ManagedStore.PendingRetireRecord> nextPendingRetires =
                            new ArrayList<>(s.pendingRetires);
                    for (ManagedEntry e : view.activeEntries()) {
                        ActionResult step2Res = step2Results.get(e.packageName);
                        if (!keepHidden.contains(e.packageName)
                                && (step2Res == null || step2Res.isSuccess())
                                && !unresolvedIntentPkgs.contains(e.packageName)) {
                            b.removeEntry(e.packageName);
                            if (tokenRetirer != null) {
                                addPendingRetireIfAbsent(nextPendingRetires, e.packageName, userId, now);
                            }
                        }
                    }
                    b.replacePendingRetires(nextPendingRetires);
                    return b.buildForCommit();
                });
            } catch (IOException ignored) {
            }
            if (tokenRetirer != null) {
                ManagedStore.Snapshot afterRemoveAll = coordinator.loadStore();
                long now = System.currentTimeMillis();
                for (ManagedEntry e : view.activeEntries()) {
                    if (keepHidden.contains(e.packageName)
                            || unresolvedIntentPkgs.contains(e.packageName)) {
                        continue;
                    }
                    ActionResult step2Res = step2Results.get(e.packageName);
                    if (step2Res != null && !step2Res.isSuccess()) {
                        continue;
                    }
                    if (afterRemoveAll.entries.get(e.packageName) == null) {
                        try {
                            tokenRetirer.retire(e.packageName, userId, now);
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
            if (removeAllSaveIntentId != null && plannedClear == null) {
                try {
                    coordinator.removeSaveIntent(removeAllSaveIntentId);
                } catch (IOException ignored) {
                }
            }
        }

        Map<String, AppOutcome> outcomes = new LinkedHashMap<>();
        for (ManagedEntry e : view.activeEntries()) {
            outcomes.put(e.packageName, new AppOutcome(
                    e.packageName, true, step2Results.get(e.packageName),
                    saveRes == null || saveRes.isApplied(), false, false));
        }
        return new BatchResult(null, saveRes, finalSnap, outcomes, Collections.emptySet(), false);
    }

    private String persistSaveIntentPlanned(String step,
                                            List<String> removePackages,
                                            List<String> baselinePackages,
                                            List<String> retirePackages) {
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        ManagedStore.SaveIntentRecord rec = new ManagedStore.SaveIntentRecord(
                id, step, Collections.emptyList(), removePackages, baselinePackages,
                retirePackages, "PLANNED", now);
        try {
            coordinator.updateStore(s -> {
                List<ManagedStore.SaveIntentRecord> si = new ArrayList<>(s.saveIntents);
                si.add(rec);
                return s.toBuilder().replaceSaveIntents(si).buildForCommit();
            });
            return id;
        } catch (IOException e) {
            return null;
        }
    }

    private ManagedStore.ClearIntentRecord persistClearIntentPlanned(List<String> packages,
                                                                     List<String> baselineHidden,
                                                                     List<String> removeFromHidden,
                                                                     String saveIntentId,
                                                                     String step,
                                                                     List<String> retirePackages) {
        String clearId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        ManagedStore.ClearIntentRecord rec = new ManagedStore.ClearIntentRecord(
                clearId, packages, "PLANNED", now,
                baselineHidden, removeFromHidden, saveIntentId);
        ManagedStore.SaveIntentRecord saveRec = saveIntentId != null
                ? new ManagedStore.SaveIntentRecord(
                        saveIntentId, step, Collections.emptyList(), removeFromHidden,
                        baselineHidden, retirePackages, "PLANNED", now)
                : null;
        try {
            coordinator.updateStore(s -> {
                List<ManagedStore.ClearIntentRecord> ci = new ArrayList<>(s.clearIntents);
                ci.add(rec);
                ManagedStore.Snapshot.Builder b = s.toBuilder().replaceClearIntents(ci);
                if (saveRec != null) {
                    List<ManagedStore.SaveIntentRecord> si = new ArrayList<>(s.saveIntents);
                    si.add(saveRec);
                    b.replaceSaveIntents(si);
                }
                return b.buildForCommit();
            });
            return rec;
        } catch (IOException e) {
            return null;
        }
    }

    private void advanceAndCompleteClearIntent(ManagedStore.ClearIntentRecord rec,
                                               int userId,
                                               PrivilegedExecutor executor,
                                               ConfigStore.Snapshot finalSnap,
                                               boolean finalConfirmed) {
        try {
            coordinator.updateClearIntent(rec, rec.packages, "HIDDENSET_DONE");
            coordinator.completeClearIntentFromHiddenSetDone(
                    rec, stateReader, executor, finalSnap, finalConfirmed, missingCleaner, userId);
        } catch (IOException ignored) {
        }
    }

    private void syncEntryIconHidden(String pkg, boolean iconHidden, int userId) {
        try {
            long now = System.currentTimeMillis();
            coordinator.updateStore(s -> {
                ManagedEntry existing = s.entries.get(pkg);
                if (iconHidden) {
                    if (existing == null) {
                        return s.toBuilder().putEntry(ManagedEntry.implicitHidden(pkg)).buildForCommit();
                    }
                    if (existing.iconHidden) {
                        return null;
                    }
                    return s.toBuilder().putEntry(existing.toBuilder().iconHidden(true).build()).buildForCommit();
                } else {
                    if (existing == null || !existing.iconHidden) {
                        return null;
                    }
                    ManagedEntry next = existing.toBuilder().iconHidden(false).build();
                    ManagedStore.Snapshot.Builder b = s.toBuilder();
                    if (next.inList()) {
                        b.putEntry(next);
                    } else {
                        b.removeEntry(pkg);
                        if (tokenRetirer != null) {
                            List<ManagedStore.PendingRetireRecord> nextPendingRetires =
                                    new ArrayList<>(s.pendingRetires);
                            addPendingRetireIfAbsent(nextPendingRetires, pkg, userId, now);
                            b.replacePendingRetires(nextPendingRetires);
                        }
                    }
                    return b.buildForCommit();
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static void addPendingRetireIfAbsent(List<ManagedStore.PendingRetireRecord> list,
                                                 String pkg,
                                                 int userId,
                                                 long nowMs) {
        for (ManagedStore.PendingRetireRecord r : list) {
            if (pkg.equals(r.pkg) && userId == r.userId) {
                return;
            }
        }
        list.add(new ManagedStore.PendingRetireRecord(pkg, userId, nowMs));
    }

    private void markEntryUnknown(String pkg) {
        try {
            coordinator.updateStore(s -> {
                ManagedEntry existing = s.entries.get(pkg);
                if (existing == null) return null;
                return s.toBuilder()
                        .putEntry(existing.toBuilder()
                                .applied(AppliedState.UNKNOWN)
                                .frozenBy(null)
                                .origEnabledRaw(null)
                                .build())
                        .buildForCommit();
            });
        } catch (IOException ignored) {
        }
    }

    private void updateFrozenFlagCleared(String pkg, boolean keepIconHidden) {
        try {
            coordinator.updateStore(s -> {
                ManagedEntry existing = s.entries.get(pkg);
                List<ManagedStore.PendingRecord> nextPending = new ArrayList<>(s.pending.size());
                boolean pendingRemoved = false;
                for (ManagedStore.PendingRecord r : s.pending) {
                    if (pkg.equals(r.pkg)) {
                        pendingRemoved = true;
                    } else {
                        nextPending.add(r);
                    }
                }
                ManagedStore.Snapshot.Builder b = s.toBuilder();
                if (pendingRemoved) {
                    b.replacePending(nextPending);
                }
                if (existing == null) {
                    return pendingRemoved ? b.buildForCommit() : null;
                }
                ManagedEntry next = existing.toBuilder()
                        .iconHidden(keepIconHidden)
                        .frozen(false)
                        .frozenBy(null)
                        .appliedBy(null)
                        .applied(AppliedState.NORMAL)
                        .thawed(false)
                        .thawedAtMs(0L)
                        .origEnabledRaw(null)
                        .build();
                if (!next.inList()) {
                    b.removeEntry(pkg);
                    if (tokenRetirer != null) {
                        List<ManagedStore.PendingRetireRecord> nextPendingRetires =
                                new ArrayList<>(s.pendingRetires);
                        addPendingRetireIfAbsent(nextPendingRetires, pkg, 0, System.currentTimeMillis());
                        b.replacePendingRetires(nextPendingRetires);
                    }
                    return b.buildForCommit();
                }
                return b.putEntry(next).buildForCommit();
            });
        } catch (IOException ignored) {
        }
    }
}
