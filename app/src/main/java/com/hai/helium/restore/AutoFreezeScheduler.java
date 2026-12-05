package com.hai.helium.restore;

import com.hai.helium.action.ActionResult;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.PendingFreeze;
import com.hai.helium.managed.SettingsStore;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 自动冻结调度器（含外部解冻，005）（T8.1 / A-T07 / R07）：
 * <ul>
 *   <li>{@code autoFreeze == false} 时 {@link #register} 为纯空操作，零服务启动、零通道命令。</li>
 *   <li>R07：双维前台判断（{@link ForegroundKnowledge}），仅 {@code BACKGROUND ∧ NONE} 才冻结。</li>
 *   <li>退避 10s / 30s / 2m / 5m（最多 6 次），超次保留 {@code pending[]} 并标 {@code OVERDUE:}。</li>
 *   <li>{@link #disableAutoFreeze()} 递增 {@code epoch}、清空 {@code pending[]}，已排队任务不再发任何命令。</li>
 * </ul>
 */
public final class AutoFreezeScheduler {

    public static final long[] BACKOFF_MS = {
            10_000L, 30_000L, 120_000L, 300_000L, 300_000L, 300_000L
    };
    public static final int MAX_ATTEMPTS = 6;

    public interface ForegroundProbe {
        ForegroundKnowledge.ActivityState readActivity(String pkg);

        ForegroundKnowledge.ServiceState readService(String pkg);
    }

    public interface FreezePerformer {
        boolean isChannelReady();

        boolean isPackageMissing(String pkg);

        ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze);

        default ActionResult refreeze(String pkg,
                                      ManagedEntry currentEntry,
                                      FreezeMethod method,
                                      boolean forceStopOnFreeze,
                                      long capturedEpoch) {
            return refreeze(pkg, method, forceStopOnFreeze);
        }

        default ActionResult refreeze(String pkg,
                                      ManagedEntry currentEntry,
                                      FreezeMethod method,
                                      boolean forceStopOnFreeze,
                                      long capturedEpoch,
                                      String capturedPendingId) {
            return refreeze(pkg, currentEntry, method, forceStopOnFreeze, capturedEpoch);
        }
    }

    public interface TimingDecisionSupplier {
        LeavePolicy.Decision resolve();
    }

    public interface ServiceBridge {
        void ensureRunning();

        void scheduleRecheck(String pkg, long delayMs, long epoch);

        default void scheduleRecheck(String pkg, long delayMs, long epoch, String pendingId) {
            scheduleRecheck(pkg, delayMs, epoch);
        }

        void stopService();
    }

    public static final class EvalResult {
        public final String pkg;
        public final String pendingId;
        public final long epoch;
        public final AttemptOutcome outcome;

        public EvalResult(String pkg, String pendingId, long epoch, AttemptOutcome outcome) {
            this.pkg = pkg;
            this.pendingId = pendingId;
            this.epoch = epoch;
            this.outcome = outcome;
        }
    }

    public enum AttemptOutcome {
        SKIPPED_DISABLED,
        SKIPPED_EPOCH_MISMATCH,
        SKIPPED_NOT_DUE,
        REMOVED_NOT_MANAGED,
        REMOVED_MISSING,
        FROZEN,
        DEFERRED,
        OVERDUE,
        WAIT_CHANNEL
    }

    private final ManagedStore store;
    private final SettingsStore settings;
    private final PendingFreezeLedger ledger;
    private final OperationCoordinator.Clock clock;
    private final ServiceBridge serviceBridge;
    private final TimingDecisionSupplier decisionSupplier;
    private final Map<String, String> lastOverdueEvalKey = new ConcurrentHashMap<>();

    public AutoFreezeScheduler(ManagedStore store,
                               SettingsStore settings,
                               PendingFreezeLedger ledger,
                               OperationCoordinator.Clock clock,
                               ServiceBridge serviceBridge) {
        this(store, settings, ledger, clock, serviceBridge, null);
    }

    public AutoFreezeScheduler(ManagedStore store,
                               SettingsStore settings,
                               PendingFreezeLedger ledger,
                               OperationCoordinator.Clock clock,
                               ServiceBridge serviceBridge,
                               TimingDecisionSupplier decisionSupplier) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.serviceBridge = serviceBridge;
        this.decisionSupplier = decisionSupplier != null
                ? decisionSupplier
                : () -> LeavePolicy.resolve(settings.getAutoFreezeTiming(), true, 34, true);
    }

    /** 解冻成功后调用：仅当 autoFreeze=true 时登记并按有效模式计算期限。 */
    public boolean register(String pkg, String trigger) throws IOException {
        if (!settings.isAutoFreeze()) {
            return false;
        }
        long now = clock.nowMs();
        long dueAt = now + LeavePolicy.DEFAULT_TIMER_INTERVAL_MS;
        boolean ok = ledger.register(pkg, trigger, now, dueAt, settings.getAutoFreezeEpoch());
        if (ok && serviceBridge != null) {
            serviceBridge.ensureRunning();
        }
        return ok;
    }

    public static long effectiveDueMs(ManagedStore.PendingRecord r) {
        if (r == null) {
            return Long.MAX_VALUE;
        }
        return r.dueAtMs > 0 ? r.dueAtMs : (r.sinceMs + LeavePolicy.DEFAULT_TIMER_INTERVAL_MS);
    }

    /** 仅当条目已到期、未过退避窗口且未 OVERDUE 时才评估执行，绝不因重复广播/启动/READY 提前触发或连环递增。 */
    public AttemptOutcome evaluateIfDue(String pkg,
                                        long capturedEpoch,
                                        ForegroundProbe probe,
                                        FreezePerformer performer) throws IOException {
        return evaluateIfDue(pkg, capturedEpoch, null, probe, performer);
    }

    public AttemptOutcome evaluateIfDue(String pkg,
                                        long capturedEpoch,
                                        String capturedPendingId,
                                        ForegroundProbe probe,
                                        FreezePerformer performer) throws IOException {
        if (!settings.isAutoFreeze()) {
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (settings.getAutoFreezeEpoch() != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.Snapshot snap = store.load();
        ManagedStore.PendingRecord pendingRec = findPending(snap.pending, pkg);
        if (pendingRec == null) {
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (pendingRec.epoch > 0 && pendingRec.epoch != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (capturedPendingId != null && !capturedPendingId.equals(pendingRec.pendingId)) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (PendingFreezeLedger.isOverdue(pendingRec) || pendingRec.attempts >= MAX_ATTEMPTS) {
            return AttemptOutcome.OVERDUE;
        }
        long now = clock.nowMs();
        long effectiveDue = effectiveDueMs(pendingRec);
        if (now < effectiveDue || now < pendingRec.nextRetryAtMs) {
            return AttemptOutcome.SKIPPED_NOT_DUE;
        }
        return evaluateAndAct(pkg, capturedEpoch, capturedPendingId, probe, performer);
    }

    /** 真实恢复事件（通道恢复/权限补回）：对已到期条目重评一次，返回携带原 epoch 与 pendingId 的评估结果。 */
    public Map<String, EvalResult> reevaluateOnRecovery(ForegroundProbe probe, FreezePerformer performer)
            throws IOException {
        return reevaluateOnRecovery("RECOVERY:" + clock.nowMs(), probe, performer);
    }

    public Map<String, EvalResult> reevaluateOnRecovery(String recoveryKey,
                                                        ForegroundProbe probe,
                                                        FreezePerformer performer) throws IOException {
        Map<String, EvalResult> outcomes = new java.util.LinkedHashMap<>();
        if (!settings.isAutoFreeze()) {
            return outcomes;
        }
        long epoch = settings.getAutoFreezeEpoch();
        long now = clock.nowMs();
        for (ManagedStore.PendingRecord r : ledger.list()) {
            if (r.epoch > 0 && r.epoch != epoch) {
                continue;
            }
            if (PendingFreezeLedger.isOverdue(r) || r.attempts >= MAX_ATTEMPTS) {
                AttemptOutcome out = evaluateOverdueOnce(r.pkg, epoch, r.pendingId, recoveryKey, probe, performer);
                outcomes.put(r.pkg, new EvalResult(r.pkg, r.pendingId, epoch, out));
                continue;
            }
            if (now >= effectiveDueMs(r) && now >= r.nextRetryAtMs) {
                AttemptOutcome out = evaluateIfDue(r.pkg, epoch, r.pendingId, probe, performer);
                outcomes.put(r.pkg, new EvalResult(r.pkg, r.pendingId, epoch, out));
            }
        }
        return outcomes;
    }

    /** OVERDUE 在真实恢复或息屏时做一次去重的安全评估，不恢复周期重试、不递增次数。 */
    public AttemptOutcome evaluateOverdueOnce(String pkg,
                                              long capturedEpoch,
                                              String dedupKey,
                                              ForegroundProbe probe,
                                              FreezePerformer performer) throws IOException {
        return evaluateOverdueOnce(pkg, capturedEpoch, null, dedupKey, probe, performer);
    }

    public AttemptOutcome evaluateOverdueOnce(String pkg,
                                              long capturedEpoch,
                                              String expectedPendingId,
                                              String dedupKey,
                                              ForegroundProbe probe,
                                              FreezePerformer performer) throws IOException {
        if (!settings.isAutoFreeze()) {
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (settings.getAutoFreezeEpoch() != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.Snapshot snap = store.load();
        ManagedStore.PendingRecord pendingRec = findPending(snap.pending, pkg);
        if (pendingRec == null) {
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (pendingRec.epoch > 0 && pendingRec.epoch != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (expectedPendingId != null && !expectedPendingId.equals(pendingRec.pendingId)) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (!PendingFreezeLedger.isOverdue(pendingRec) && pendingRec.attempts < MAX_ATTEMPTS) {
            return AttemptOutcome.SKIPPED_NOT_DUE;
        }
        String dedupTarget = pkg + "#" + (pendingRec.pendingId != null ? pendingRec.pendingId : "");
        String effectiveKey = capturedEpoch + ":" + (dedupKey != null ? dedupKey : "DEFAULT");
        if (effectiveKey.equals(lastOverdueEvalKey.get(dedupTarget))) {
            return AttemptOutcome.OVERDUE;
        }
        lastOverdueEvalKey.put(dedupTarget, effectiveKey);

        ManagedEntry entry = snap.entries.get(pkg);
        if (!PendingFreeze.isPending(entry)) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (performer.isPackageMissing(pkg)) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.REMOVED_MISSING;
        }
        ForegroundKnowledge.Evaluation eval = ForegroundKnowledge.evaluate(
                probe.readActivity(pkg),
                probe.readService(pkg));
        if (!eval.canFreeze || !performer.isChannelReady()) {
            return AttemptOutcome.OVERDUE;
        }
        if (!settings.isAutoFreeze() || settings.getAutoFreezeEpoch() != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.PendingRecord recheckedBeforeRefreeze = findPending(store.load().pending, pkg);
        if (recheckedBeforeRefreeze == null
                || (pendingRec.pendingId != null && !pendingRec.pendingId.equals(recheckedBeforeRefreeze.pendingId))
                || (!PendingFreezeLedger.isOverdue(recheckedBeforeRefreeze) && recheckedBeforeRefreeze.attempts < MAX_ATTEMPTS)) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        FreezeMethod method = methodFor(entry, settings.getFreezeMethod());
        if (method == null) {
            return AttemptOutcome.OVERDUE;
        }
        ActionResult res = performer.refreeze(
                pkg, entry, method, settings.isForceStopOnFreeze(), capturedEpoch, pendingRec.pendingId);
        if (!settings.isAutoFreeze()) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (settings.getAutoFreezeEpoch() != capturedEpoch) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.PendingRecord currentAfterOverdue = findPending(store.load().pending, pkg);
        if (pendingRec.pendingId != null
                && (currentAfterOverdue == null || !pendingRec.pendingId.equals(currentAfterOverdue.pendingId))) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (res == null) {
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (res.isSuccess()) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.FROZEN;
        }
        if (removeIfNoLongerPending(res, pkg, pendingRec, capturedEpoch)) {
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (res.status == ActionStatus.TARGET_MISSING) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.REMOVED_MISSING;
        }
        return AttemptOutcome.OVERDUE;
    }

    /** LeaveDetector 回调或息屏/定时到期：校验当前有效模式、epoch 与待办实例身份。 */
    public AttemptOutcome onLeave(String pkg,
                                  String reason,
                                  ForegroundProbe probe,
                                  FreezePerformer performer) throws IOException {
        return onLeave(pkg, reason, settings.getAutoFreezeEpoch(), null, null, null, probe, performer);
    }

    public AttemptOutcome onLeave(String pkg,
                                  String reason,
                                  long capturedEpoch,
                                  ForegroundProbe probe,
                                  FreezePerformer performer) throws IOException {
        return onLeave(pkg, reason, capturedEpoch, null, null, null, probe, performer);
    }

    public AttemptOutcome onLeave(String pkg,
                                  String reason,
                                  long capturedEpoch,
                                  String capturedPendingId,
                                  SettingsStore.AutoFreezeTiming capturedTiming,
                                  String dedupKey,
                                  ForegroundProbe probe,
                                  FreezePerformer performer) throws IOException {
        if (!settings.isAutoFreeze()) {
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (settings.getAutoFreezeEpoch() != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (capturedTiming != null && settings.getAutoFreezeTiming() != capturedTiming) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.Snapshot snap = store.load();
        ManagedStore.PendingRecord pendingRec = findPending(snap.pending, pkg);
        if (pendingRec == null) {
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (pendingRec.epoch > 0 && pendingRec.epoch != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (capturedPendingId != null && !capturedPendingId.equals(pendingRec.pendingId)) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        LeavePolicy.Decision decision = decisionSupplier.resolve();
        boolean leaveAllowed = "LEAVE".equals(reason) && decision.usesUsageEvents;
        boolean screenOffAllowed = "SCREEN_OFF".equals(reason) && decision.usesScreenOff;
        if (("LEAVE".equals(reason) && !leaveAllowed)
                || ("SCREEN_OFF".equals(reason) && !screenOffAllowed)) {
            return AttemptOutcome.SKIPPED_NOT_DUE;
        }
        if (screenOffAllowed
                && (PendingFreezeLedger.isOverdue(pendingRec) || pendingRec.attempts >= MAX_ATTEMPTS)) {
            String effectiveDedup = dedupKey != null ? dedupKey : ("SCREEN_OFF:" + clock.nowMs());
            return evaluateOverdueOnce(pkg, capturedEpoch, pendingRec.pendingId, effectiveDedup, probe, performer);
        }
        if (leaveAllowed || screenOffAllowed) {
            ledger.markDue(pkg, reason, clock.nowMs(), capturedEpoch, capturedPendingId);
        }
        return evaluateIfDue(pkg, capturedEpoch, capturedPendingId, probe, performer);
    }

    /** 进程启动 / 回到前台对账：仅恢复检测，绝不"一启动就冻所有 pending"。 */
    public void reconcileOnStartup() {
        if (!settings.isAutoFreeze()) {
            if (serviceBridge != null) {
                serviceBridge.stopService();
            }
            return;
        }
        List<ManagedStore.PendingRecord> pending = ledger.list();
        if (pending.isEmpty()) {
            if (serviceBridge != null) {
                serviceBridge.stopService();
            }
        } else if (serviceBridge != null) {
            serviceBridge.ensureRunning();
        }
    }

    public void cancel(String pkg) throws IOException {
        ledger.remove(pkg);
        if (ledger.list().isEmpty() && serviceBridge != null) {
            serviceBridge.stopService();
        }
    }

    /** 关闭自动冻结：epoch++、清空 pending、停服务，排队任务不再发任何命令。 */
    public void disableAutoFreeze() throws IOException {
        settings.incrementAutoFreezeEpoch();
        settings.setAutoFreeze(false);
        settings.setAutoFreezeDegraded(false);
        ledger.clearAll();
        if (serviceBridge != null) {
            serviceBridge.stopService();
        }
    }

    /** 在协调器检查 epoch 与双维前台状态后决定冻结 / 延后 / overdue。 */
    public AttemptOutcome evaluateAndAct(String pkg,
                                         long capturedEpoch,
                                         ForegroundProbe probe,
                                         FreezePerformer performer) throws IOException {
        return evaluateAndAct(pkg, capturedEpoch, null, probe, performer);
    }

    public AttemptOutcome evaluateAndAct(String pkg,
                                         long capturedEpoch,
                                         String capturedPendingId,
                                         ForegroundProbe probe,
                                         FreezePerformer performer) throws IOException {
        if (!settings.isAutoFreeze()) {
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (settings.getAutoFreezeEpoch() != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.Snapshot snap = store.load();
        ManagedStore.PendingRecord pendingRec = findPending(snap.pending, pkg);
        if (pendingRec == null) {
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (capturedPendingId != null && !capturedPendingId.equals(pendingRec.pendingId)) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (PendingFreezeLedger.isOverdue(pendingRec) || pendingRec.attempts >= MAX_ATTEMPTS) {
            return AttemptOutcome.OVERDUE;
        }
        ManagedEntry entry = snap.entries.get(pkg);
        if (!PendingFreeze.isPending(entry)) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (performer.isPackageMissing(pkg)) {
            // Q-M：已不存在的包直接从 pending[] 丢弃
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.REMOVED_MISSING;
        }

        ForegroundKnowledge.Evaluation eval = ForegroundKnowledge.evaluate(
                probe.readActivity(pkg),
                probe.readService(pkg));
        if (!eval.canFreeze) {
            return deferOrOverdue(pkg, pendingRec, eval.reason.name(), capturedEpoch);
        }
        if (!performer.isChannelReady()) {
            // 通道不可用时保留 pending 等待恢复
            return AttemptOutcome.WAIT_CHANNEL;
        }
        // 二次检查 epoch 防关闭竞态
        if (!settings.isAutoFreeze() || settings.getAutoFreezeEpoch() != capturedEpoch) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.PendingRecord recheckedBeforeRefreeze = findPending(store.load().pending, pkg);
        if (recheckedBeforeRefreeze == null
                || (pendingRec.pendingId != null && !pendingRec.pendingId.equals(recheckedBeforeRefreeze.pendingId))) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        FreezeMethod method = methodFor(entry, settings.getFreezeMethod());
        if (method == null) {
            return AttemptOutcome.WAIT_CHANNEL;
        }
        ActionResult res = performer.refreeze(
                pkg, entry, method, settings.isForceStopOnFreeze(), capturedEpoch, pendingRec.pendingId);
        if (!settings.isAutoFreeze()) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (settings.getAutoFreezeEpoch() != capturedEpoch) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        ManagedStore.PendingRecord currentAfter = findPending(store.load().pending, pkg);
        if (pendingRec.pendingId != null
                && (currentAfter == null || !pendingRec.pendingId.equals(currentAfter.pendingId))) {
            return AttemptOutcome.SKIPPED_EPOCH_MISMATCH;
        }
        if (res == null) {
            return AttemptOutcome.SKIPPED_DISABLED;
        }
        if (res.isSuccess()) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.FROZEN;
        }
        if (removeIfNoLongerPending(res, pkg, pendingRec, capturedEpoch)) {
            return AttemptOutcome.REMOVED_NOT_MANAGED;
        }
        if (res.status == ActionStatus.TARGET_MISSING) {
            ledger.removeIfMatches(pkg, pendingRec.pendingId, capturedEpoch);
            stopIfEmpty();
            return AttemptOutcome.REMOVED_MISSING;
        }
        if (res.status == ActionStatus.CHANNEL_LOST) {
            return AttemptOutcome.WAIT_CHANNEL;
        }
        String failReason = res.status.name();
        return deferOrOverdue(pkg, pendingRec, failReason, capturedEpoch);
    }

    static FreezeMethod methodFor(ManagedEntry entry, FreezeMethod fallback) {
        if (entry != null && entry.applied == AppliedState.EXTERNALLY_THAWED) {
            return fallback;
        }
        return entry != null && entry.frozenBy != null ? entry.frozenBy : fallback;
    }

    private boolean removeIfNoLongerPending(ActionResult result, String pkg,
                                            ManagedStore.PendingRecord rec, long epoch) throws IOException {
        ActionStatus status = result.status;
        if (status != ActionStatus.UNKNOWN && status != ActionStatus.TIMEOUT
                && status != ActionStatus.CHANNEL_LOST) {
            return false;
        }
        if (PendingFreeze.isPending(store.load().entries.get(pkg))) {
            return false;
        }
        ledger.removeIfMatches(pkg, rec.pendingId, epoch);
        stopIfEmpty();
        return true;
    }

    private AttemptOutcome deferOrOverdue(String pkg,
                                          ManagedStore.PendingRecord rec,
                                          String reason,
                                          long capturedEpoch) throws IOException {
        if (PendingFreezeLedger.isOverdue(rec) || rec.attempts >= MAX_ATTEMPTS) {
            return AttemptOutcome.OVERDUE;
        }
        int nextAttempts = rec.attempts + 1;
        if (nextAttempts >= MAX_ATTEMPTS) {
            ledger.recordDeferIfMatches(pkg, rec.pendingId, capturedEpoch,
                    PendingFreezeLedger.OVERDUE_PREFIX + reason, MAX_ATTEMPTS, Long.MAX_VALUE);
            return AttemptOutcome.OVERDUE;
        }
        long delay = BACKOFF_MS[Math.min(nextAttempts - 1, BACKOFF_MS.length - 1)];
        if (ledger.recordDeferIfMatches(pkg, rec.pendingId, capturedEpoch,
                reason, nextAttempts, clock.nowMs() + delay) && serviceBridge != null) {
            serviceBridge.scheduleRecheck(pkg, delay, capturedEpoch, rec.pendingId);
        }
        return AttemptOutcome.DEFERRED;
    }

    private void stopIfEmpty() {
        if (ledger.list().isEmpty() && serviceBridge != null) {
            serviceBridge.stopService();
        }
    }

    static ManagedStore.PendingRecord findPending(List<ManagedStore.PendingRecord> list, String pkg) {
        for (ManagedStore.PendingRecord r : list) {
            if (pkg.equals(r.pkg)) {
                return r;
            }
        }
        return null;
    }
}
