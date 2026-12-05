package com.hai.helium.action;

import com.hai.helium.exec.Capabilities;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 全局切换冻结方式用例（P6 / Q21 / Q22 / A-T03 / A-R03 / A-R04）。
 */
public final class SwitchFreezeMethod {

    public enum FailureDecision {
        CONTINUE,
        CONTINUE_NO_MORE_ASKING,
        STOP_KEEP_NEW,
        STOP_ROLLBACK
    }

    public static final class Plan {
        public final FreezeMethod fromMethod;
        public final FreezeMethod toMethod;
        public final List<ManagedEntry> affected;
        public final int skippedThawedCount;
        public final int skippedMissingCount;
        public final boolean targetSupported;

        public Plan(FreezeMethod fromMethod, FreezeMethod toMethod,
                    List<ManagedEntry> affected, int skippedThawedCount,
                    int skippedMissingCount, boolean targetSupported) {
            this.fromMethod = fromMethod;
            this.toMethod = toMethod;
            this.affected = Collections.unmodifiableList(new ArrayList<>(affected));
            this.skippedThawedCount = skippedThawedCount;
            this.skippedMissingCount = skippedMissingCount;
            this.targetSupported = targetSupported;
        }
    }

    public static final class RunResult {
        public final ManagedStore.SwitchJobRecord job;
        public final boolean awaitingDecision;
        public final boolean completed;

        public RunResult(ManagedStore.SwitchJobRecord job, boolean awaitingDecision, boolean completed) {
            this.job = job;
            this.awaitingDecision = awaitingDecision;
            this.completed = completed;
        }
    }

    private final OperationCoordinator coordinator;
    private final SettingsStore settings;
    private final FreezeEngine engine;
    private final AppStateReader stateReader;

    public SwitchFreezeMethod(OperationCoordinator coordinator,
                              SettingsStore settings,
                              FreezeEngine engine,
                              AppStateReader stateReader) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.stateReader = Objects.requireNonNull(stateReader, "stateReader");
    }

    public static Plan plan(ManagedView view,
                            FreezeMethod fromMethod,
                            FreezeMethod target,
                            Capabilities capabilities) {
        boolean supported = target != null && capabilities != null && capabilities.supports(target);
        List<ManagedEntry> affected = new ArrayList<>();
        int skippedThawed = 0;
        int skippedMissing = view == null ? 0 : view.missingEntries().size();

        if (view != null && target != null) {
            for (ManagedEntry e : view.activeEntries()) {
                if (!e.frozen || e.applied == AppliedState.EXTERNALLY_THAWED) {
                    continue;
                }
                if (e.thawed) {
                    skippedThawed++;
                    continue;
                }
                if (e.frozenBy != null && e.frozenBy != target) {
                    affected.add(e);
                } else if (e.applied == AppliedState.UNKNOWN) {
                    // R03: UNCERTAIN 项先纳入待核实，运行时只读核实后再决定是否 undo
                    affected.add(e);
                }
            }
        }
        return new Plan(fromMethod, target, affected, skippedThawed, skippedMissing, supported);
    }

    /** 启动切换作业（R04 固定持久化次序：STARTING → settings.commit() → RUNNING）。 */
    public RunResult start(Plan plan,
                           int userId,
                           boolean forceStopOnFreeze,
                           ProtectedPackages.ProtectionSnapshot protection,
                           PrivilegedExecutor executor) throws IOException {
        if (!plan.targetSupported) {
            throw new IllegalArgumentException("Target method unsupported: " + plan.toMethod);
        }
        String jobId = UUID.randomUUID().toString();
        List<ManagedStore.SwitchItemRecord> items = new ArrayList<>();
        for (ManagedEntry e : plan.affected) {
            items.add(new ManagedStore.SwitchItemRecord(
                    UUID.randomUUID().toString(),
                    e.packageName,
                    "PENDING",
                    null,
                    e.frozenBy,
                    null));
        }
        ManagedStore.SwitchJobRecord starting = new ManagedStore.SwitchJobRecord(
                jobId, plan.fromMethod, plan.toMethod, "STARTING",
                null, null, null, false, System.currentTimeMillis(), items);

        coordinator.runGlobalCritical(() -> {
            coordinator.updateStore(s -> s.toBuilder()
                    .replaceSwitchJobs(Collections.singletonList(starting))
                    .buildForCommit());
            settings.setFreezeMethod(plan.toMethod);
            ManagedStore.SwitchJobRecord running = new ManagedStore.SwitchJobRecord(
                    jobId, plan.fromMethod, plan.toMethod, "RUNNING",
                    null, null, null, false, starting.createdAtMs, items);
            coordinator.updateStore(s -> s.toBuilder()
                    .replaceSwitchJobs(Collections.singletonList(running))
                    .buildForCommit());
            return null;
        });

        return driveJob(jobId, userId, forceStopOnFreeze, protection, executor);
    }

    /**
     * 提交 Q22 失败询问决定（R03：逐轮 decisionId 一次性消费，旧轮或重放忽略）。
     */
    public RunResult submitDecision(String jobId,
                                    String decisionId,
                                    FailureDecision decision,
                                    int userId,
                                    boolean forceStopOnFreeze,
                                    ProtectedPackages.ProtectionSnapshot protection,
                                    PrivilegedExecutor executor) throws IOException {
        ManagedStore.SwitchJobRecord job = findJob(jobId);
        if (job == null || !"AWAITING_DECISION".equals(job.phase)) {
            return new RunResult(job, false, job != null && "DONE".equals(job.phase));
        }
        if (job.decisionId == null || !job.decisionId.equals(decisionId)) {
            // R03: 过期或重放 decisionId 一律忽略
            return new RunResult(job, true, false);
        }

        if (decision == FailureDecision.STOP_KEEP_NEW) {
            List<ManagedStore.SwitchItemRecord> finalized = new ArrayList<>();
            for (ManagedStore.SwitchItemRecord it : job.items) {
                if ("PENDING".equals(it.itemState)) {
                    finalized.add(new ManagedStore.SwitchItemRecord(
                            it.itemId, it.pkg, "UNPROCESSED", null, it.beforeMethod, it.afterMethod));
                } else {
                    finalized.add(it);
                }
            }
            ManagedStore.SwitchJobRecord done = new ManagedStore.SwitchJobRecord(
                    job.jobId, job.fromMethod, job.toMethod, "DONE",
                    null, null, null, false, job.createdAtMs, finalized);
            saveJob(done);
            return new RunResult(done, false, true);
        }

        if (decision == FailureDecision.STOP_ROLLBACK) {
            return rollback(job, userId, forceStopOnFreeze, protection, executor);
        }

        boolean noMore = decision == FailureDecision.CONTINUE_NO_MORE_ASKING || job.noMoreAsking;
        ManagedStore.SwitchJobRecord resumed = new ManagedStore.SwitchJobRecord(
                job.jobId, job.fromMethod, job.toMethod, "RUNNING",
                null, null, null, noMore, job.createdAtMs, job.items);
        saveJob(resumed);
        return driveJob(jobId, userId, forceStopOnFreeze, protection, executor);
    }

    private RunResult driveJob(String jobId,
                               int userId,
                               boolean forceStopOnFreeze,
                               ProtectedPackages.ProtectionSnapshot protection,
                               PrivilegedExecutor executor) throws IOException {
        ManagedStore.SwitchJobRecord job = findJob(jobId);
        if (job == null) {
            return new RunResult(null, false, true);
        }

        List<ManagedStore.SwitchItemRecord> items = new ArrayList<>(job.items);
        boolean noMoreAsking = job.noMoreAsking;

        for (int idx = 0; idx < items.size(); idx++) {
            ManagedStore.SwitchItemRecord item = items.get(idx);
            if (!"PENDING".equals(item.itemState)) {
                continue;
            }

            ManagedStore.Snapshot storeSnap = coordinator.loadStore();
            ManagedEntry entry = storeSnap.entries.get(item.pkg);

            // R03 / W3-R3-T01: 若条目标记为 UNKNOWN 或无可靠方式，先只读核实；
            // 仅在完整特权确认已全部解冻时标 UNPROCESSED，否则保守保持 UNCERTAIN，零系统 undo。
            FreezeMethod oldMethod = item.beforeMethod;
            if (oldMethod == null || (entry != null && entry.applied == AppliedState.UNKNOWN)) {
                PackageState st = stateReader.read(item.pkg, userId, executor);
                if (st.exists == PackageState.Exists.AMBIGUOUS || st.readFailed) {
                    items.set(idx, new ManagedStore.SwitchItemRecord(
                            item.itemId, item.pkg, "UNCERTAIN", "READ_FAILED", null, null));
                    if (!noMoreAsking) {
                        return pauseForDecision(job, item.pkg, "READ_FAILED", noMoreAsking, items);
                    }
                    continue;
                }
                if (OperationCoordinator.isConfirmedAllUnfrozen(st)) {
                    items.set(idx, new ManagedStore.SwitchItemRecord(
                            item.itemId, item.pkg, "UNPROCESSED", "ALREADY_THAWED", null, null));
                    continue;
                }
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, "UNCERTAIN", "STATE_UNCONFIRMED", null, null));
                if (!noMoreAsking) {
                    return pauseForDecision(job, item.pkg, "STATE_UNCONFIRMED", false, items);
                }
                continue;
            }

            if (oldMethod == job.toMethod) {
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, "SWITCHED", null, oldMethod, job.toMethod));
                continue;
            }

            // 1. 按旧方式解冻
            ActionResult undoRes = engine.undo(item.pkg, userId, oldMethod, entry, executor, false);
            if (!undoRes.isSuccess()) {
                String reason = mapFailureReason(undoRes.status);
                String nextState = undoRes.status == ActionStatus.UNKNOWN ? "UNCERTAIN" : "FAILED_OLD_KEPT";
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, nextState, reason, oldMethod, oldMethod));
                if (!noMoreAsking) {
                    return pauseForDecision(job, item.pkg, reason, false, items);
                }
                continue;
            }

            // 2. 按新方式冻结（Q-G: apply 前先强停）
            ManagedEntry afterUndo = coordinator.loadStore().entries.get(item.pkg);
            ActionResult applyRes = engine.apply(
                    item.pkg, userId, job.toMethod, forceStopOnFreeze,
                    false, protection, executor, afterUndo);
            if (!applyRes.isSuccess()) {
                // undo 已成功但 apply 失败：真实状态为已临时解冻（FAILED_THAWED，可由一键冻结重试，T03）
                markEntryThawedAfterSwitchFailure(item.pkg);
                String reason = mapFailureReason(applyRes.status);
                String nextState = applyRes.status == ActionStatus.UNKNOWN ? "UNCERTAIN" : "FAILED_THAWED";
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, nextState, reason, oldMethod, null));
                if (!noMoreAsking) {
                    return pauseForDecision(job, item.pkg, reason, false, items);
                }
                continue;
            }

            items.set(idx, new ManagedStore.SwitchItemRecord(
                    item.itemId, item.pkg, "SWITCHED", null, oldMethod, job.toMethod));
            saveJob(new ManagedStore.SwitchJobRecord(
                    job.jobId, job.fromMethod, job.toMethod, "RUNNING",
                    null, null, null, noMoreAsking, job.createdAtMs, items));
        }

        ManagedStore.SwitchJobRecord done = new ManagedStore.SwitchJobRecord(
                job.jobId, job.fromMethod, job.toMethod, "DONE",
                null, null, null, noMoreAsking, job.createdAtMs, items);
        saveJob(done);
        return new RunResult(done, false, true);
    }

    /** Q22 回退：全局先写回旧方式，只处理 SWITCHED 项，回退中不再询问。 */
    public RunResult rollback(ManagedStore.SwitchJobRecord job,
                              int userId,
                              boolean forceStopOnFreeze,
                              ProtectedPackages.ProtectionSnapshot protection,
                              PrivilegedExecutor executor) throws IOException {
        if (job.fromMethod == null) {
            return new RunResult(job, false, true);
        }
        coordinator.runGlobalCritical(() -> {
            ManagedStore.SwitchJobRecord rbStart = new ManagedStore.SwitchJobRecord(
                    job.jobId, job.fromMethod, job.toMethod, "ROLLBACK_STARTING",
                    null, null, null, false, job.createdAtMs, job.items);
            saveJob(rbStart);
            settings.setFreezeMethod(job.fromMethod);
            ManagedStore.SwitchJobRecord rbRun = new ManagedStore.SwitchJobRecord(
                    job.jobId, job.fromMethod, job.toMethod, "ROLLBACK_RUNNING",
                    null, null, null, false, job.createdAtMs, job.items);
            saveJob(rbRun);
            return null;
        });

        List<ManagedStore.SwitchItemRecord> items = new ArrayList<>(job.items);
        for (int idx = 0; idx < items.size(); idx++) {
            ManagedStore.SwitchItemRecord item = items.get(idx);
            if (!"SWITCHED".equals(item.itemState)) {
                continue;
            }
            ManagedEntry entry = coordinator.loadStore().entries.get(item.pkg);
            ActionResult undoNew = engine.undo(item.pkg, userId, job.toMethod, entry, executor, false);
            if (!undoNew.isSuccess()) {
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, "ROLLBACK_FAILED",
                        mapFailureReason(undoNew.status), item.beforeMethod, job.toMethod));
                continue;
            }
            ManagedEntry afterUndo = coordinator.loadStore().entries.get(item.pkg);
            ActionResult applyOld = engine.apply(
                    item.pkg, userId, job.fromMethod, forceStopOnFreeze,
                    false, protection, executor, afterUndo);
            if (!applyOld.isSuccess()) {
                markEntryThawedAfterSwitchFailure(item.pkg);
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, "ROLLBACK_FAILED",
                        mapFailureReason(applyOld.status), item.beforeMethod, null));
            } else {
                items.set(idx, new ManagedStore.SwitchItemRecord(
                        item.itemId, item.pkg, "ROLLED_BACK",
                        null, item.beforeMethod, job.fromMethod));
            }
        }

        ManagedStore.SwitchJobRecord done = new ManagedStore.SwitchJobRecord(
                job.jobId, job.fromMethod, job.toMethod, "DONE",
                null, null, null, false, job.createdAtMs, items);
        saveJob(done);
        return new RunResult(done, false, true);
    }

    private RunResult pauseForDecision(ManagedStore.SwitchJobRecord job,
                                       String awaitingPkg,
                                       String reason,
                                       boolean noMoreAsking,
                                       List<ManagedStore.SwitchItemRecord> items) throws IOException {
        String decisionId = UUID.randomUUID().toString();
        ManagedStore.SwitchJobRecord paused = new ManagedStore.SwitchJobRecord(
                job.jobId, job.fromMethod, job.toMethod, "AWAITING_DECISION",
                decisionId, awaitingPkg, reason, noMoreAsking, job.createdAtMs, items);
        saveJob(paused);
        return new RunResult(paused, true, false);
    }

    private void markEntryThawedAfterSwitchFailure(String pkg) {
        try {
            coordinator.updateStore(s -> {
                ManagedEntry e = s.entries.get(pkg);
                if (e == null) return null;
                ManagedEntry updated = e.toBuilder()
                        .frozen(true)
                        .frozenBy(null)
                        .appliedBy(null)
                        .thawed(true)
                        .applied(AppliedState.THAWED)
                        .build();
                return s.toBuilder().putEntry(updated).buildForCommit();
            });
        } catch (IOException ignored) {
        }
    }

    private ManagedStore.SwitchJobRecord findJob(String jobId) {
        for (ManagedStore.SwitchJobRecord j : coordinator.loadStore().switchJobs) {
            if (j.jobId.equals(jobId)) return j;
        }
        return null;
    }

    private void saveJob(ManagedStore.SwitchJobRecord job) throws IOException {
        coordinator.updateStore(s -> s.toBuilder()
                .replaceSwitchJobs(Collections.singletonList(job))
                .buildForCommit());
    }

    private static String mapFailureReason(ActionStatus status) {
        if (status == null) return "UNKNOWN";
        switch (status) {
            case CHANNEL_LOST: return "CHANNEL_UNAVAILABLE";
            case UNSUPPORTED: return "UNSUPPORTED";
            case PROTECTED:
            case PROTECTED_UNKNOWN: return "PROTECTED";
            case TIMEOUT: return "TIMEOUT";
            default: return status.name();
        }
    }
}
