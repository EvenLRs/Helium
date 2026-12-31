package com.hai.helium.action;

import com.hai.helium.ConfigStore;
import com.hai.helium.exec.BootIdReader;
import com.hai.helium.exec.OperationTable;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.MissingEntryCleaner;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * 进程级操作协调器与写前意图日志对账器（A-T04 / A-R04）。
 */
public final class OperationCoordinator {

    public interface Clock {
        long nowMs();
    }

    private final ManagedStore managedStore;
    private final QuarantineTracker quarantine;
    private final Clock clock;
    private final Object globalLock = new Object();

    public OperationCoordinator(ManagedStore managedStore, QuarantineTracker quarantine, Clock clock) {
        this.managedStore = Objects.requireNonNull(managedStore, "managedStore");
        this.quarantine = Objects.requireNonNull(quarantine, "quarantine");
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    public Object lockForPackage(String pkg) {
        return managedStore.lockForPackage(pkg);
    }

    public <T> T runGlobalCritical(GlobalCriticalTask<T> task) throws IOException {
        synchronized (globalLock) {
            return task.run();
        }
    }

    public interface GlobalCriticalTask<T> {
        T run() throws IOException;
    }

    public long currentVersion() {
        return managedStore.currentVersion();
    }

    public ManagedStore.Snapshot loadStore() {
        return managedStore.load();
    }

    public ManagedStore.Snapshot updateStore(Function<ManagedStore.Snapshot, ManagedStore.Snapshot> mutator)
            throws IOException {
        synchronized (globalLock) {
            return managedStore.update(mutator);
        }
    }

    /** 写前记录意图（INTENT）。 */
    public String recordIntent(String jobId, String itemId, String step,
                               String pkg, int userId, String op,
                               FreezeMethod fromMethod, FreezeMethod toMethod,
                               String origState, com.hai.helium.managed.ChannelId channel,
                               Integer origEnabledRaw, long settleWindowMs) throws IOException {
        String id = UUID.randomUUID().toString();
        long now = clock.nowMs();
        ManagedStore.IntentRecord rec = new ManagedStore.IntentRecord(
                id, jobId, itemId, step, pkg, userId, op, fromMethod, toMethod,
                origState, channel, origEnabledRaw, now, now + settleWindowMs,
                ManagedStore.IntentPhase.INTENT);
        updateStore(snap -> {
            List<ManagedStore.IntentRecord> next = new ArrayList<>(snap.intents);
            next.add(rec);
            return snap.toBuilder().replaceIntents(next).buildForCommit();
        });
        return id;
    }

    public static Set<String> unresolvedIntentPackages(ManagedStore.Snapshot snap) {
        Set<String> pkgs = new LinkedHashSet<>();
        if (snap == null || snap.intents == null) {
            return pkgs;
        }
        for (ManagedStore.IntentRecord r : snap.intents) {
            if (r != null && r.phase != ManagedStore.IntentPhase.COMMITTED && r.pkg != null) {
                pkgs.add(r.pkg);
            }
        }
        return pkgs;
    }

    public void markIntentIssued(String intentId) throws IOException {
        markIntentIssued(intentId, BootIdReader.read(), 0L);
    }

    public void markIntentIssued(String intentId, String dispatchBootId) throws IOException {
        markIntentIssued(intentId, dispatchBootId, 0L);
    }

    public void markIntentIssued(String intentId, String dispatchBootId, long generation) throws IOException {
        updateStore(snap -> {
            List<ManagedStore.IntentRecord> next = new ArrayList<>();
            for (ManagedStore.IntentRecord r : snap.intents) {
                if (r.id.equals(intentId)) {
                    next.add(new ManagedStore.IntentRecord(
                            r.id, r.jobId, r.itemId, r.step, r.pkg, r.userId, r.op,
                            r.fromMethod, r.toMethod, r.origState, r.channel, r.origEnabledRaw,
                            r.issuedAtMs, r.settleUntilMs, ManagedStore.IntentPhase.ISSUED,
                            r.commandFinished, dispatchBootId != null ? dispatchBootId : r.dispatchBootId,
                            generation > 0L ? generation : r.generation));
                } else {
                    next.add(r);
                }
            }
            return snap.toBuilder().replaceIntents(next).buildForCommit();
        });
    }

    public void markIntentCommandFinished(String intentId) throws IOException {
        if (intentId == null) {
            return;
        }
        updateStore(snap -> {
            List<ManagedStore.IntentRecord> next = new ArrayList<>();
            boolean changed = false;
            for (ManagedStore.IntentRecord r : snap.intents) {
                if (r.id.equals(intentId) && !r.commandFinished) {
                    next.add(new ManagedStore.IntentRecord(
                            r.id, r.jobId, r.itemId, r.step, r.pkg, r.userId, r.op,
                            r.fromMethod, r.toMethod, r.origState, r.channel, r.origEnabledRaw,
                            r.issuedAtMs, r.settleUntilMs, r.phase, true, r.dispatchBootId, r.generation));
                    changed = true;
                } else {
                    next.add(r);
                }
            }
            return changed ? snap.toBuilder().replaceIntents(next).buildForCommit() : null;
        });
    }

    /** 原子提交条目台账更新并删除已完成意图（R04）。 */
    public void commitEntryAndClearIntent(String intentId, ManagedEntry updatedEntry) throws IOException {
        updateStore(snap -> {
            ManagedStore.Snapshot.Builder b = snap.toBuilder();
            if (updatedEntry != null) {
                if (updatedEntry.inList()) {
                    b.putEntry(updatedEntry);
                } else {
                    b.removeEntry(updatedEntry.packageName);
                }
            }
            List<ManagedStore.IntentRecord> next = new ArrayList<>();
            for (ManagedStore.IntentRecord r : snap.intents) {
                if (!r.id.equals(intentId)) {
                    next.add(r);
                }
            }
            b.replaceIntents(next);
            return b.buildForCommit();
        });
    }

    /**
     * 启动对账（IntentReconciler，A-T04 / A-R04）。
     *
     * <p>{@code AWAITING_DECISION} 作业不自动继续；对未完成意图按真实状态与 settle 窗口对账。
     */
    public void reconcileOnStartup(AppStateReader reader, PrivilegedExecutor executor) throws IOException {
        ManagedStore.Snapshot snap = loadStore();
        if (snap.isReadOnly() || snap.intents.isEmpty()) {
            return;
        }
        for (ManagedStore.IntentRecord initialIntent : snap.intents) {
            if (initialIntent.pkg == null || initialIntent.phase == ManagedStore.IntentPhase.COMMITTED) {
                continue;
            }
            // 与 FreezeEngine 共用包锁：正在执行中的冻结/解冻结束后再对账，避免把它误判为结果不明。
            // 锁顺序：包锁 -> globalLock -> 存储锁。
            synchronized (lockForPackage(initialIntent.pkg)) {
                ManagedStore.Snapshot currentSnap = loadStore();
                if (currentSnap.isReadOnly()) {
                    return;
                }
                ManagedStore.IntentRecord intent = findIntent(currentSnap, initialIntent.id);
                if (intent == null || intent.phase == ManagedStore.IntentPhase.COMMITTED) {
                    continue;
                }
                long now = clock.nowMs();
                // W3-R5-T01: 仍在超时隔离中则命令尚未确认结束，禁止结算或清理 intent
                if (quarantine.isQuarantined(intent.pkg, now)) {
                    markEntryUnknown(intent.pkg);
                    markIntentPhase(intent.id, ManagedStore.IntentPhase.PENDING_RECHECK);
                    continue;
                }

                // 阻断一/二：无论是否命中目标状态，结算前均须具备可靠的"已结束"或"未派发"证据
                String currentBootId = executor != null ? executor.currentBootId() : BootIdReader.read();
                boolean commandEnded = intent.commandFinished
                        || intent.phase == ManagedStore.IntentPhase.INTENT
                        || BootIdReader.hasRebooted(intent.dispatchBootId, currentBootId)
                        || (executor != null && executor.isCommandConfirmedFinished(
                                intent.id, intent.channel, intent.dispatchBootId, intent.generation));
                if (!commandEnded) {
                    markEntryUnknown(intent.pkg);
                    markIntentPhase(intent.id, ManagedStore.IntentPhase.PENDING_RECHECK);
                    continue;
                }

                boolean isApply = "APPLY".equals(intent.step);
                FreezeMethod method = isApply ? intent.toMethod : intent.fromMethod;

                // 三重条件：字段明确出现(*Present) + Exists.PRESENT + 两次读回原始字段值稳定一致
                PackageState state = reader.read(intent.pkg, intent.userId, executor);
                if (!hasCompleteReconcileEvidence(state, method)) {
                    markEntryUnknown(intent.pkg);
                    continue;
                }
                PackageState state2 = reader.read(intent.pkg, intent.userId, executor);
                if (!hasCompleteReconcileEvidence(state2, method)) {
                    markEntryUnknown(intent.pkg);
                    continue;
                }

                if (!hasConsistentRawFields(state, state2, method)) {
                    // 两次读回原始字段值不一致（如 2→3、1→0 或所有者变化）→ 标 UNKNOWN 并保留 intent
                    markEntryUnknown(intent.pkg);
                    continue;
                }

                boolean inTarget = isTargetReached(state, method, isApply, intent);
                ManagedEntry existing = currentSnap.entries.get(intent.pkg);
                if (inTarget) {
                    ManagedEntry base = existing != null ? existing : ManagedEntry.builder(intent.pkg).build();
                    ManagedEntry committed = isApply
                            ? base.toBuilder()
                                    .frozen(true)
                                    .frozenBy(method)
                                    .appliedBy(intent.channel)
                                    .applied(AppliedState.FROZEN)
                                    .thawed(false)
                                    .origEnabledRaw(intent.origEnabledRaw)
                                    .verifiedAtMs(now)
                                    .build()
                            : base.toBuilder()
                                    .frozenBy(null)
                                    .appliedBy(null)
                                    .applied(AppliedState.THAWED)
                                    .thawed(true)
                                    .thawedAtMs(now)
                                    .verifiedAtMs(now)
                                    .build();
                    commitEntryAndClearIntent(intent.id, committed);
                    quarantine.release(intent.pkg);
                } else if (now < intent.settleUntilMs) {
                    // R04: 仍在 settle 窗口内且稳定读到原状态 → 保持 PENDING_RECHECK 并跨通道隔离
                    quarantine.quarantine(intent.pkg, intent.settleUntilMs);
                    markIntentPhase(intent.id, ManagedStore.IntentPhase.PENDING_RECHECK);
                } else {
                    ManagedEntry confirmedEntry = buildConfirmedPostSettleEntry(
                            existing, method, isApply, state, now);
                    commitEntryAndClearIntent(intent.id, confirmedEntry);
                    quarantine.release(intent.pkg);
                }
            }
        }
    }

    private static ManagedStore.IntentRecord findIntent(ManagedStore.Snapshot snap, String intentId) {
        for (ManagedStore.IntentRecord r : snap.intents) {
            if (r.id.equals(intentId)) {
                return r;
            }
        }
        return null;
    }

    private static ManagedEntry buildConfirmedPostSettleEntry(ManagedEntry existing,
                                                              FreezeMethod method,
                                                              boolean isApply,
                                                              PackageState state,
                                                              long now) {
        if (isApply) {
            if (existing == null) {
                return null;
            }
            AppliedState restored = existing.thawed
                    ? AppliedState.THAWED
                    : (existing.frozen ? AppliedState.EXTERNALLY_THAWED : AppliedState.NORMAL);
            return existing.toBuilder()
                    .applied(restored)
                    .verifiedAtMs(now)
                    .build();
        }
        // UNDO 结束后的真实状态回写
        if (method == FreezeMethod.DISABLE && (state.enabledSetting == 0 || state.enabledSetting == 1)) {
            if (existing == null) {
                return null;
            }
            return existing.toBuilder()
                    .frozenBy(null)
                    .appliedBy(null)
                    .applied(AppliedState.THAWED)
                    .thawed(true)
                    .thawedAtMs(now)
                    .origEnabledRaw(state.enabledSetting)
                    .verifiedAtMs(now)
                    .build();
        }
        if (method == FreezeMethod.SUSPEND && state.suspended
                && !Verifier.isHeliumOrShellOwner(state.suspendOwner)) {
            if (existing == null) {
                return null;
            }
            return existing.toBuilder()
                    .frozenBy(null)
                    .origEnabledRaw(null)
                    .applied(AppliedState.UNKNOWN)
                    .verifiedAtMs(now)
                    .build();
        }
        if (existing == null) {
            return null;
        }
        return existing.toBuilder()
                .frozen(true)
                .frozenBy(method)
                .applied(AppliedState.FROZEN)
                .thawed(false)
                .verifiedAtMs(now)
                .build();
    }

    private static boolean hasCompleteReconcileEvidence(PackageState state, FreezeMethod method) {
        if (state == null || state.readFailed || state.exists != PackageState.Exists.PRESENT || method == null) {
            return false;
        }
        switch (method) {
            case DISABLE:
                return state.enabledPresent
                        && (state.isDisabled() || state.enabledSetting == 0 || state.enabledSetting == 1);
            case HIDE:
                return state.privilegedReadUsed && state.hiddenPresent;
            case SUSPEND:
                return state.privilegedReadUsed && state.suspendedPresent;
            default:
                return false;
        }
    }

    private static boolean hasConsistentRawFields(PackageState s1, PackageState s2, FreezeMethod method) {
        switch (method) {
            case DISABLE:
                return s1.enabledPresent && s2.enabledPresent && s1.enabledSetting == s2.enabledSetting;
            case HIDE:
                return s1.hiddenPresent && s2.hiddenPresent && s1.hidden == s2.hidden;
            case SUSPEND:
                return s1.suspendedPresent && s2.suspendedPresent
                        && s1.suspended == s2.suspended
                        && Objects.equals(s1.suspendOwner, s2.suspendOwner);
            default:
                return false;
        }
    }

    private static boolean isTargetReached(PackageState state, FreezeMethod method, boolean isApply,
                                           ManagedStore.IntentRecord intent) {
        if (isApply) {
            if (method == FreezeMethod.SUSPEND) {
                return state.suspended && Verifier.isHeliumOrShellOwner(state.suspendOwner);
            }
            return Verifier.isFrozenByMethod(state, method);
        }
        switch (method) {
            case DISABLE:
                if (state.enabledSetting != 0 && state.enabledSetting != 1) {
                    return false;
                }
                if (intent != null && intent.origEnabledRaw != null
                        && (intent.origEnabledRaw == 0 || intent.origEnabledRaw == 1)) {
                    return state.enabledSetting == intent.origEnabledRaw;
                }
                return true;
            case HIDE:
                return !state.hidden;
            case SUSPEND:
                return !state.suspended;
            default:
                return false;
        }
    }

    private void markIntentPhase(String intentId, ManagedStore.IntentPhase phase) throws IOException {
        updateStore(snap -> {
            List<ManagedStore.IntentRecord> next = new ArrayList<>();
            for (ManagedStore.IntentRecord r : snap.intents) {
                if (r.id.equals(intentId)) {
                    next.add(new ManagedStore.IntentRecord(
                            r.id, r.jobId, r.itemId, r.step, r.pkg, r.userId, r.op,
                            r.fromMethod, r.toMethod, r.origState, r.channel, r.origEnabledRaw,
                            r.issuedAtMs, r.settleUntilMs, phase, r.commandFinished, r.dispatchBootId, r.generation));
                } else {
                    next.add(r);
                }
            }
            return snap.toBuilder().replaceIntents(next).buildForCommit();
        });
    }

    private void markEntryUnknown(String pkg) throws IOException {
        updateStore(snap -> {
            ManagedEntry existing = snap.entries.get(pkg);
            if (existing == null) {
                return null;
            }
            ManagedEntry updated = existing.toBuilder().applied(AppliedState.UNKNOWN).build();
            return snap.toBuilder().putEntry(updated).buildForCommit();
        });
    }

    /**
     * R02/R04 缺失清除事务启动/刷新续办：
     * <ul>
     *   <li>{@code COMMITTED} → 直接清理事务记录；</li>
     *   <li>{@code PLANNED} → 仅在已确认 {@link ConfigStore.Snapshot} 显示远端已移除目标包时推进到 {@code HIDDENSET_DONE}；
     *       若远端未移除则撤销 {@code PLANNED}；若远端未确认则保留；</li>
     *   <li>{@code HIDDENSET_DONE} → 逐包重读存在性：仅仍 {@code MISSING} 才幂等清理，{@code PRESENT} 保留并同步镜像，
     *       {@code AMBIGUOUS} 留作待办不清理；全部处理完后推进 {@code COMMITTED} 再清理记录。</li>
     * </ul>
     */
    public int reconcileClearIntents(AppStateReader reader,
                                     PrivilegedExecutor executor,
                                     ConfigStore.Snapshot configSnapshot,
                                     MissingEntryCleaner cleaner,
                                     int userId) throws IOException {
        ManagedStore.Snapshot snap = loadStore();
        if (snap.isReadOnly() || snap.clearIntents.isEmpty()) {
            return 0;
        }
        boolean configConfirmed = configSnapshot != null
                && configSnapshot.synced
                && !configSnapshot.unconfirmed
                && !configSnapshot.degraded
                && configSnapshot.hidden != null;
        int handled = 0;

        for (ManagedStore.ClearIntentRecord rec : new ArrayList<>(snap.clearIntents)) {
            if ("COMMITTED".equals(rec.phase)) {
                removeClearIntent(rec.id);
                handled++;
                continue;
            }
            String phase = rec.phase;
            if ("PLANNED".equals(phase)) {
                if (!configConfirmed) {
                    // 远端状态未知或未同步：保留 clearIntent 与关联 saveIntent，零写零清
                    continue;
                }
                ManagedStore.SaveIntentRecord linkedSave = findSaveIntent(snap.saveIntents, rec.saveIntentId);
                boolean anyStillHidden = false;
                for (String pkg : rec.packages) {
                    if (configSnapshot.hidden.contains(pkg)) {
                        anyStillHidden = true;
                        break;
                    }
                }
                if (!anyStillHidden && linkedSave != null) {
                    for (String pkg : linkedSave.removePackages) {
                        if (configSnapshot.hidden.contains(pkg)) {
                            anyStillHidden = true;
                            break;
                        }
                    }
                }
                if (anyStillHidden) {
                    // 远端仍包含目标包：保留 clearIntent(PLANNED)，将关联 saveIntent 标为 UNCONFIRMED（不残留 PLANNED）
                    if (linkedSave != null && "PLANNED".equals(linkedSave.phase)) {
                        updateSaveIntentPhase(linkedSave.id, "UNCONFIRMED");
                    }
                    continue;
                }
                updateClearIntent(rec, rec.packages, "HIDDENSET_DONE");
                if (linkedSave != null) {
                    if (linkedSave.retirePackages.isEmpty()) {
                        removeSaveIntent(linkedSave.id);
                    } else {
                        updateSaveIntentPhase(linkedSave.id, "READY_RETIRE");
                    }
                }
                phase = "HIDDENSET_DONE";
                handled++;
            }
            if ("HIDDENSET_DONE".equals(phase)) {
                if (reader == null) {
                    continue;
                }
                if (completeClearIntentFromHiddenSetDone(
                        rec, reader, executor, configSnapshot, configConfirmed, cleaner, userId)) {
                    handled++;
                }
            }
        }
        return handled;
    }

    /** 即时路径与启动恢复共享的 HIDDENSET_DONE 逐包复读与幂等清理逻辑（含 E2a/E2b 门禁）。 */
    public boolean completeClearIntentFromHiddenSetDone(ManagedStore.ClearIntentRecord rec,
                                                        AppStateReader reader,
                                                        PrivilegedExecutor executor,
                                                        ConfigStore.Snapshot configSnapshot,
                                                        boolean configConfirmed,
                                                        MissingEntryCleaner cleaner,
                                                        int userId) throws IOException {
        if (!configConfirmed || configSnapshot == null || configSnapshot.hidden == null) {
            return false;
        }
        // E2a：saveIntentId 与 removeFromHidden 皆空的旧记录视为未确认，保留不清
        if ((rec.saveIntentId == null || rec.saveIntentId.isEmpty())
                && (rec.removeFromHidden == null || rec.removeFromHidden.isEmpty())) {
            return false;
        }
        Set<String> unresolvedPkgs = unresolvedIntentPackages(loadStore());
        List<String> stillMissing = new ArrayList<>();
        List<String> stillAmbiguous = new ArrayList<>();
        for (String pkg : rec.packages) {
            // E2b：有未决特权操作的包整体跳过，零台账清理、零令牌/快捷方式清理
            if (unresolvedPkgs.contains(pkg)) {
                stillAmbiguous.add(pkg);
                continue;
            }
            PackageState st = reader.read(pkg, userId, executor);
            if (st.exists == PackageState.Exists.MISSING) {
                if (configSnapshot.hidden.contains(pkg)) {
                    stillAmbiguous.add(pkg);
                } else {
                    stillMissing.add(pkg);
                }
            } else if (st.exists == PackageState.Exists.PRESENT) {
                syncIconHiddenIfPresent(pkg, configSnapshot.hidden.contains(pkg));
            } else {
                stillAmbiguous.add(pkg);
            }
        }
        if (!stillMissing.isEmpty() && cleaner != null) {
            try {
                cleaner.clear(stillMissing, userId);
            } catch (IOException | java.io.UncheckedIOException e) {
                return false;
            }
        }
        if (stillAmbiguous.isEmpty()) {
            updateClearIntent(rec, rec.packages, "COMMITTED");
            removeClearIntent(rec.id);
            if (rec.saveIntentId != null) {
                ManagedStore.SaveIntentRecord sv = findSaveIntent(loadStore().saveIntents, rec.saveIntentId);
                if (sv != null && sv.retirePackages.isEmpty()) {
                    removeSaveIntent(rec.saveIntentId);
                }
            }
        } else {
            updateClearIntent(rec, stillAmbiguous, "HIDDENSET_DONE");
        }
        return true;
    }

    public interface SaveRetirer {
        void retire(String pkg, int userId, long retiredAtMs) throws IOException;
    }

    /** C1：对账未完成的 saveIntent（远端已不含目标包 → 补提交本地条目并幂等 retireToken）。 */
    public int reconcileSaveIntents(ConfigStore.Snapshot configSnapshot,
                                    SaveRetirer tokenRetirer,
                                    int userId) throws IOException {
        boolean configConfirmed = configSnapshot != null
                && configSnapshot.synced
                && !configSnapshot.unconfirmed
                && !configSnapshot.degraded
                && configSnapshot.hidden != null;
        if (!configConfirmed) {
            return 0;
        }
        ManagedStore.Snapshot snap = loadStore();
        if (snap.isReadOnly() || snap.saveIntents.isEmpty()) {
            return 0;
        }
        Set<String> linkedClearSaveIds = new LinkedHashSet<>();
        for (ManagedStore.ClearIntentRecord ci : snap.clearIntents) {
            if (ci.saveIntentId != null) {
                linkedClearSaveIds.add(ci.saveIntentId);
            }
        }
        Set<String> unresolved = unresolvedIntentPackages(snap);
        int handled = 0;
        long now = clock.nowMs();
        for (ManagedStore.SaveIntentRecord sv : new ArrayList<>(snap.saveIntents)) {
            boolean linkedToClear = linkedClearSaveIds.contains(sv.id);
            if (linkedToClear && sv.retirePackages.isEmpty()) {
                continue;
            }
            boolean removeDone = true;
            for (String pkg : sv.removePackages) {
                if (configSnapshot.hidden.contains(pkg)) {
                    removeDone = false;
                    break;
                }
            }
            for (String pkg : sv.retirePackages) {
                if (configSnapshot.hidden.contains(pkg)) {
                    removeDone = false;
                    break;
                }
            }
            boolean addDone = true;
            for (String pkg : sv.addPackages) {
                if (!configSnapshot.hidden.contains(pkg)) {
                    addDone = false;
                    break;
                }
            }
            if (removeDone && addDone) {
                List<String> toRetire = new ArrayList<>();
                updateStore(s -> {
                    ManagedStore.Snapshot.Builder b = s.toBuilder();
                    List<ManagedStore.PendingRecord> nextPending = new ArrayList<>(s.pending);
                    List<ManagedStore.PendingRetireRecord> nextPendingRetires = new ArrayList<>(s.pendingRetires);
                    for (String pkg : sv.retirePackages) {
                        if (unresolved.contains(pkg)) {
                            continue;
                        }
                        b.removeEntry(pkg);
                        nextPending.removeIf(p -> pkg.equals(p.pkg));
                        boolean hasPr = false;
                        for (ManagedStore.PendingRetireRecord pr : nextPendingRetires) {
                            if (pkg.equals(pr.pkg) && pr.userId == userId) {
                                hasPr = true;
                                break;
                            }
                        }
                        if (!hasPr) {
                            nextPendingRetires.add(new ManagedStore.PendingRetireRecord(pkg, userId, now));
                        }
                        toRetire.add(pkg);
                    }
                    List<ManagedStore.SaveIntentRecord> nextSv = new ArrayList<>();
                    for (ManagedStore.SaveIntentRecord r : s.saveIntents) {
                        if (!sv.id.equals(r.id)) {
                            nextSv.add(r);
                        } else if (linkedToClear) {
                            // 仍被未决 clearIntent（如 B 处于 AMBIGUOUS）引用时，清空已补偿的 retirePackages，保留关联记录供 clearIntent 收尾
                            nextSv.add(new ManagedStore.SaveIntentRecord(
                                    r.id, r.step, r.addPackages, r.removePackages, r.baselinePackages,
                                    java.util.Collections.emptyList(), "READY_RETIRE", r.createdAtMs));
                        }
                    }
                    b.replacePending(nextPending);
                    b.replacePendingRetires(nextPendingRetires);
                    b.replaceSaveIntents(nextSv);
                    return b.buildForCommit();
                });
                if (tokenRetirer != null) {
                    for (String pkg : toRetire) {
                        try {
                            tokenRetirer.retire(pkg, userId, now);
                        } catch (IOException ignored) {
                        }
                    }
                }
                handled++;
            } else if (!linkedToClear && "PLANNED".equals(sv.phase)) {
                updateSaveIntentPhase(sv.id, "UNCONFIRMED");
            }
        }
        return handled;
    }

    public void removeSaveIntent(String saveIntentId) throws IOException {
        if (saveIntentId == null) {
            return;
        }
        updateStore(s -> {
            List<ManagedStore.SaveIntentRecord> next = new ArrayList<>(s.saveIntents.size());
            boolean changed = false;
            for (ManagedStore.SaveIntentRecord r : s.saveIntents) {
                if (saveIntentId.equals(r.id)) {
                    changed = true;
                } else {
                    next.add(r);
                }
            }
            return changed ? s.toBuilder().replaceSaveIntents(next).buildForCommit() : null;
        });
    }

    private void updateSaveIntentPhase(String saveIntentId, String newPhase) throws IOException {
        if (saveIntentId == null) {
            return;
        }
        updateStore(s -> {
            List<ManagedStore.SaveIntentRecord> next = new ArrayList<>(s.saveIntents.size());
            boolean changed = false;
            for (ManagedStore.SaveIntentRecord r : s.saveIntents) {
                if (saveIntentId.equals(r.id) && !newPhase.equals(r.phase)) {
                    next.add(new ManagedStore.SaveIntentRecord(
                            r.id, r.step, r.addPackages, r.removePackages, r.baselinePackages,
                            r.retirePackages, newPhase, r.createdAtMs));
                    changed = true;
                } else {
                    next.add(r);
                }
            }
            return changed ? s.toBuilder().replaceSaveIntents(next).buildForCommit() : null;
        });
    }

    private static ManagedStore.SaveIntentRecord findSaveIntent(List<ManagedStore.SaveIntentRecord> list, String id) {
        if (id == null || list == null) {
            return null;
        }
        for (ManagedStore.SaveIntentRecord r : list) {
            if (id.equals(r.id)) {
                return r;
            }
        }
        return null;
    }

    public void updateClearIntent(ManagedStore.ClearIntentRecord target,
                                  List<String> packages,
                                  String newPhase) throws IOException {
        updateStore(s -> {
            List<ManagedStore.ClearIntentRecord> next = new ArrayList<>(s.clearIntents.size());
            boolean found = false;
            for (ManagedStore.ClearIntentRecord r : s.clearIntents) {
                if (r.id.equals(target.id)) {
                    next.add(new ManagedStore.ClearIntentRecord(
                            r.id, packages, newPhase, r.createdAtMs,
                            r.baselineHidden, r.removeFromHidden, r.saveIntentId));
                    found = true;
                } else {
                    next.add(r);
                }
            }
            if (!found) {
                return null;
            }
            return s.toBuilder().replaceClearIntents(next).buildForCommit();
        });
    }

    public void removeClearIntent(String clearId) throws IOException {
        updateStore(s -> {
            List<ManagedStore.ClearIntentRecord> next = new ArrayList<>(s.clearIntents.size());
            boolean removed = false;
            for (ManagedStore.ClearIntentRecord r : s.clearIntents) {
                if (r.id.equals(clearId)) {
                    removed = true;
                } else {
                    next.add(r);
                }
            }
            return removed ? s.toBuilder().replaceClearIntents(next).buildForCommit() : null;
        });
    }

    private void syncIconHiddenIfPresent(String pkg, boolean actualHidden) throws IOException {
        updateStore(s -> {
            ManagedEntry existing = s.entries.get(pkg);
            if (existing == null || existing.iconHidden == actualHidden) {
                return null;
            }
            return s.toBuilder().putEntry(existing.toBuilder().iconHidden(actualHidden).build()).buildForCommit();
        });
    }

    /**
     * 历史镜像一次性幂等修复：仅在已确认的 {@link ConfigStore.Snapshot} 下，
     * 按实际 {@code HiddenSet} 同步现有条目的 {@code iconHidden}。
     * 不新增/删除条目，不写远端，不动冻结、待办与令牌；
     * 在 UNKNOWN、断连、只读、存在未完成意图或并发版本变化时不写。
     */
    public int repairIconHiddenMirror(ConfigStore.Snapshot configSnapshot) throws IOException {
        return repairIconHiddenMirror(configSnapshot, -1L);
    }

    public int repairIconHiddenMirror(ConfigStore.Snapshot configSnapshot,
                                      long expectedStoreVersion) throws IOException {
        if (configSnapshot == null
                || !configSnapshot.synced
                || configSnapshot.unconfirmed
                || configSnapshot.degraded
                || configSnapshot.hidden == null) {
            return 0;
        }
        if (managedStore.load().isReadOnly()) {
            return 0;
        }
        final int[] repaired = {0};
        updateStore(snap -> {
            if (snap.isReadOnly()) {
                return null;
            }
            if (expectedStoreVersion >= 0 && managedStore.currentVersion() != expectedStoreVersion) {
                return null;
            }
            if (!snap.intents.isEmpty()) {
                return null;
            }
            ManagedStore.Snapshot.Builder b = snap.toBuilder();
            int changed = 0;
            for (ManagedEntry entry : snap.entries.values()) {
                boolean actualHidden = configSnapshot.hidden.contains(entry.packageName);
                if (entry.iconHidden != actualHidden) {
                    b.putEntry(entry.toBuilder().iconHidden(actualHidden).build());
                    changed++;
                }
            }
            if (changed == 0) {
                return null;
            }
            repaired[0] = changed;
            return b.buildForCommit();
        });
        return repaired[0];
    }

    /**
     * D15 只读对账：按受管条目的 {@code frozenBy} 读回实际冻结状态，
     * 仅在明确确认已被外部解冻时标记 {@link AppliedState#EXTERNALLY_THAWED} 并保留管理意图。
     * <ul>
     *   <li>{@code THAWED}（氦内临时解冻）、{@code UNKNOWN} 与 {@code EXTERNALLY_THAWED} 不重写；</li>
     *   <li>读回失败、缺失、状态不明确，或 {@code HIDE}/{@code SUSPEND} 缺少特权读回时不推断；</li>
     *   <li>受协调器版本与 {@code intents} 空闲约束，并发写入时不误写。</li>
     * </ul>
     */
    public int reconcileExternalThaw(AppStateReader stateReader,
                                     PrivilegedExecutor executor,
                                     int userId) throws IOException {
        return reconcileExternalThaw(stateReader, executor, userId, -1L);
    }

    public int reconcileExternalThaw(AppStateReader stateReader,
                                     PrivilegedExecutor executor,
                                     int userId,
                                     long expectedStoreVersion) throws IOException {
        if (stateReader == null) {
            return 0;
        }
        ManagedStore.Snapshot initial = managedStore.load();
        if (initial.isReadOnly() || !initial.intents.isEmpty()) {
            return 0;
        }
        Map<String, AppliedState> detectedTransitions = new java.util.LinkedHashMap<>();
        Map<String, FreezeMethod> expectedFrozenBy = new java.util.LinkedHashMap<>();
        for (ManagedEntry entry : initial.entries.values()) {
            if (entry == null
                    || !entry.frozen
                    || entry.frozenBy == null
                    || entry.thawed
                    || entry.applied == AppliedState.UNKNOWN) {
                continue;
            }
            PackageState st = stateReader.read(entry.packageName, userId, executor);
            if (st == null || st.readFailed || st.exists != PackageState.Exists.PRESENT) {
                continue;
            }
            if (entry.applied == AppliedState.EXTERNALLY_THAWED) {
                // W3-R2-T01: 外部再次冻结时，仅在有严格氦归因证明（SUSPEND 且所有者为氦）时恢复 FROZEN；
                // DISABLE / HIDE / 第三方或无所有者 SUSPEND 均缺归因证明，标 UNKNOWN 并清除旧方法/原值。
                if (isConfirmedRefrozen(entry.frozenBy, st)) {
                    AppliedState nextState = hasStrictHeliumAttribution(entry.frozenBy, st)
                            ? AppliedState.FROZEN
                            : AppliedState.UNKNOWN;
                    detectedTransitions.put(entry.packageName, nextState);
                    expectedFrozenBy.put(entry.packageName, entry.frozenBy);
                }
            } else if (isConfirmedExternallyThawed(entry.frozenBy, st)) {
                detectedTransitions.put(entry.packageName, AppliedState.EXTERNALLY_THAWED);
                expectedFrozenBy.put(entry.packageName, entry.frozenBy);
            }
        }
        if (detectedTransitions.isEmpty()) {
            return 0;
        }
        final int[] updatedCount = {0};
        updateStore(snap -> {
            if (snap.isReadOnly() || !snap.intents.isEmpty()) {
                return null;
            }
            if (expectedStoreVersion >= 0 && managedStore.currentVersion() != expectedStoreVersion) {
                return null;
            }
            ManagedStore.Snapshot.Builder b = snap.toBuilder();
            int changed = 0;
            for (Map.Entry<String, AppliedState> e : detectedTransitions.entrySet()) {
                String pkg = e.getKey();
                AppliedState nextState = e.getValue();
                ManagedEntry current = snap.entries.get(pkg);
                if (current == null
                        || !current.frozen
                        || current.frozenBy != expectedFrozenBy.get(pkg)
                        || current.thawed
                        || current.applied == AppliedState.UNKNOWN
                        || current.applied == nextState) {
                    continue;
                }
                ManagedEntry.Builder eb = current.toBuilder()
                        .applied(nextState)
                        .verifiedAtMs(clock.nowMs());
                if (nextState == AppliedState.UNKNOWN) {
                    eb.frozenBy(null).origEnabledRaw(null);
                }
                b.putEntry(eb.build());
                changed++;
            }
            if (changed == 0) {
                return null;
            }
            updatedCount[0] = changed;
            return b.buildForCommit();
        });
        return updatedCount[0];
    }

    public static boolean isConfirmedExternallyThawed(FreezeMethod method, PackageState st) {
        if (method == null || st == null || st.readFailed || st.exists != PackageState.Exists.PRESENT) {
            return false;
        }
        switch (method) {
            case DISABLE:
                return st.enabledPresent && (st.enabledSetting == 0 || st.enabledSetting == 1);
            case HIDE:
                return st.privilegedReadUsed && st.hiddenPresent && !st.hidden;
            case SUSPEND:
                return st.privilegedReadUsed && st.suspendedPresent && !st.suspended;
            default:
                return false;
        }
    }

    public static boolean isConfirmedRefrozen(FreezeMethod method, PackageState st) {
        if (method == null || st == null || st.readFailed || st.exists != PackageState.Exists.PRESENT) {
            return false;
        }
        switch (method) {
            case DISABLE:
                return st.enabledPresent && st.isDisabled();
            case HIDE:
                return st.privilegedReadUsed && st.hiddenPresent && st.hidden;
            case SUSPEND:
                return st.privilegedReadUsed && st.suspendedPresent && st.suspended;
            default:
                return false;
        }
    }

    public static boolean hasStrictHeliumAttribution(FreezeMethod method, PackageState st) {
        return method == FreezeMethod.SUSPEND
                && st != null
                && OperationTable.HELIUM_PACKAGE.equals(st.suspendOwner);
    }

    public static boolean isConfirmedAllUnfrozen(PackageState st) {
        return st != null
                && !st.readFailed
                && st.exists == PackageState.Exists.PRESENT
                && st.privilegedReadUsed
                && st.enabledPresent && (st.enabledSetting == 0 || st.enabledSetting == 1)
                && st.hiddenPresent && !st.hidden
                && st.suspendedPresent && !st.suspended;
    }
}
