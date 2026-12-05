package com.hai.helium.action;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PmCommands;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.PendingFreeze;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;

import java.io.IOException;
import java.util.Objects;

/**
 * 冻结引擎（T4.4 / Q-G / R06 / R10）。
 *
 * <p>Q-G 已决顺序（不可更改）：{@code forceStop（若开启） → apply → Verifier}；
 * {@code forceStop} 失败不阻止 {@code apply}；{@code undo} 不强行停止。
 */
public final class FreezeEngine {

    private static final long SETTLE_WINDOW_MS = 10_000L;

    private final OperationCoordinator coordinator;
    private final AppStateReader stateReader;
    private final QuarantineTracker quarantine;
    private final OperationCoordinator.Clock clock;

    public FreezeEngine(OperationCoordinator coordinator,
                        AppStateReader stateReader,
                        QuarantineTracker quarantine,
                        OperationCoordinator.Clock clock) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.stateReader = Objects.requireNonNull(stateReader, "stateReader");
        this.quarantine = Objects.requireNonNull(quarantine, "quarantine");
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    /**
     * 施加冻结。
     */
    ActionResult applyPending(String pkg,
                              int userId,
                              FreezeMethod method,
                              boolean forceStopOnFreeze,
                              ProtectedPackages.ProtectionSnapshot protection,
                              PrivilegedExecutor executor) {
        synchronized (coordinator.lockForPackage(pkg)) {
            ManagedEntry latest = coordinator.loadStore().entries.get(pkg);
            if (latest == null || !latest.frozen) {
                return ActionResult.of(ActionStatus.TARGET_MISSING, pkg, method, "No longer managed");
            }
            if (!PendingFreeze.isPending(latest)) {
                ActionStatus status = latest.applied == AppliedState.FROZEN
                        ? ActionStatus.ALREADY_IN_STATE : ActionStatus.UNKNOWN;
                return ActionResult.of(status, pkg, method, "No longer pending");
            }
            return apply(pkg, userId, method, forceStopOnFreeze, false, protection, executor, latest);
        }
    }

    public ActionResult apply(String pkg,
                              int userId,
                              FreezeMethod method,
                              boolean forceStopOnFreeze,
                              boolean isSystemApp,
                              ProtectedPackages.ProtectionSnapshot protection,
                              PrivilegedExecutor executor,
                              ManagedEntry currentEntry) {
        return apply(pkg, userId, method, forceStopOnFreeze, isSystemApp,
                protection, executor, currentEntry, null);
    }

    public ActionResult apply(String pkg,
                              int userId,
                              FreezeMethod method,
                              boolean forceStopOnFreeze,
                              boolean isSystemApp,
                              ProtectedPackages.ProtectionSnapshot protection,
                              PrivilegedExecutor executor,
                              ManagedEntry currentEntry,
                              java.util.function.BooleanSupplier abortBeforeMutation) {
        synchronized (coordinator.lockForPackage(pkg)) {
            long now = clock.nowMs();
            if (quarantine.isQuarantined(pkg, now)) {
                return ActionResult.of(ActionStatus.QUARANTINED, pkg, method, "Package quarantined after timeout");
            }
            ManagedStore.Snapshot snap = coordinator.loadStore();
            if (snap.isReadOnly()) {
                return ActionResult.of(ActionStatus.READ_ONLY_STORE, pkg, method, "Store is read-only");
            }
            if (OperationCoordinator.unresolvedIntentPackages(snap).contains(pkg)) {
                return ActionResult.of(ActionStatus.UNKNOWN, pkg, method, "Unresolved in-flight operation");
            }
            if (executor == null || !executor.capabilities().supports(method)) {
                return ActionResult.of(ActionStatus.UNSUPPORTED, pkg, method, "Channel does not support " + method);
            }

            PackageState preState = stateReader.read(pkg, userId, executor);
            ManagedEntry effectiveEntry = currentEntry != null ? currentEntry : snap.entries.get(pkg);
            MutationGuard.GuardResult guard = MutationGuard.check(
                    MutationGuard.OpKind.APPLY, pkg, userId, isSystemApp, protection,
                    preState.exists, effectiveEntry);
            if (!guard.allowed) {
                return ActionResult.of(guard.rejectStatus, pkg, method, guard.reason);
            }

            // W3-R3-T01(b): 外部解冻项显式重冻前，必须核对原维度及全部现存冻结维度；
            // 若已被外部重新冻结（含跨维度）或关键读回不完整，则零 force-stop、零 apply，标 UNKNOWN。
            if (effectiveEntry != null && effectiveEntry.applied == AppliedState.EXTERNALLY_THAWED) {
                if (!OperationCoordinator.isConfirmedAllUnfrozen(preState)) {
                    ManagedEntry unknownEntry = effectiveEntry.toBuilder()
                            .applied(AppliedState.UNKNOWN)
                            .frozenBy(null)
                            .origEnabledRaw(null)
                            .verifiedAtMs(now)
                            .build();
                    if (abortBeforeMutation != null && abortBeforeMutation.getAsBoolean()) {
                        return null;
                    }
                    try {
                        coordinator.commitEntryAndClearIntent(null, unknownEntry);
                    } catch (IOException ignored) {
                    }
                    return new ActionResult(ActionStatus.UNKNOWN, pkg, method,
                            executor.channelId(), preState, false, false, false, false,
                            "Externally refrozen or unconfirmed before explicit refreeze");
                }
            }

            // 幂等：已在目标冻结状态则直接同步台账返回
            if (Verifier.isFrozenByMethod(preState, method)) {
                ManagedEntry base = effectiveEntry != null ? effectiveEntry : ManagedEntry.builder(pkg).build();
                ManagedEntry updated = base.toBuilder()
                        .frozen(true)
                        .frozenBy(method)
                        .appliedBy(executor.channelId())
                        .applied(AppliedState.FROZEN)
                        .thawed(false)
                        .verifiedAtMs(now)
                        .build();
                if (abortBeforeMutation != null && abortBeforeMutation.getAsBoolean()) {
                    return null;
                }
                try {
                    coordinator.commitEntryAndClearIntent(null, updated);
                } catch (IOException ignored) {
                }
                return new ActionResult(ActionStatus.ALREADY_IN_STATE, pkg, method,
                        executor.channelId(), preState, false, false, true, null);
            }

            if (abortBeforeMutation != null && abortBeforeMutation.getAsBoolean()) {
                return null;
            }
            Integer origEnabled = method == FreezeMethod.DISABLE ? preState.enabledSetting : null;
            String intentId;
            try {
                intentId = coordinator.recordIntent(null, null, "APPLY", pkg, userId,
                        method.name(), null, method, preState.isDisabled() ? "FROZEN" : "NORMAL",
                        executor.channelId(), origEnabled, SETTLE_WINDOW_MS);
                if (abortBeforeMutation != null && abortBeforeMutation.getAsBoolean()) {
                    coordinator.commitEntryAndClearIntent(intentId, null);
                    return null;
                }
                coordinator.markIntentIssued(intentId, executor.currentBootId(), executor.currentGeneration());
                if (abortBeforeMutation != null && abortBeforeMutation.getAsBoolean()) {
                    coordinator.commitEntryAndClearIntent(intentId, null);
                    return null;
                }
            } catch (IOException e) {
                return ActionResult.of(ActionStatus.READ_ONLY_STORE, pkg, method, e.getMessage());
            }

            // Q-G：先强行停止（若开启），失败不阻止 apply
            boolean forceStopSent = false;
            if (forceStopOnFreeze) {
                ExecResult fsRes = executor.run(PmCommands.forceStop(pkg, userId));
                forceStopSent = fsRes.isOk();
            }

            // 再 apply（携带 opId 以供跨进程/重连查询）
            ExecResult applyRes = executor.run(PmCommands.apply(method, pkg, userId).withOpId(intentId));
            boolean definiteTerminal = applyRes.status != ExecResult.Status.TIMEOUT
                    && applyRes.status != ExecResult.Status.CHANNEL_LOST;
            if (!definiteTerminal) {
                quarantine.quarantine(pkg, clock.nowMs() + SETTLE_WINDOW_MS);
            } else {
                try {
                    coordinator.markIntentCommandFinished(intentId);
                } catch (IOException ignored) {
                }
            }

            // 再 Verifier 读回验证
            ActionResult verified = Verifier.verifyApply(
                    method, pkg, userId, stateReader, executor, applyRes, forceStopSent);

            if (verified.isSuccess()) {
                quarantine.release(pkg);
                ManagedEntry base = effectiveEntry != null ? effectiveEntry : ManagedEntry.builder(pkg).build();
                ManagedEntry updated = base.toBuilder()
                        .frozen(true)
                        .frozenBy(method)
                        .appliedBy(executor.channelId())
                        .applied(AppliedState.FROZEN)
                        .appliedAtMs(now)
                        .verifiedAtMs(now)
                        .thawed(false)
                        .origEnabledRaw(origEnabled)
                        .build();
                try {
                    coordinator.commitEntryAndClearIntent(intentId, updated);
                } catch (IOException ignored) {
                }
            } else if (verified.status == ActionStatus.UNKNOWN
                    || verified.status == ActionStatus.TIMEOUT
                    || verified.status == ActionStatus.CHANNEL_LOST) {
                ManagedEntry base = effectiveEntry != null ? effectiveEntry : ManagedEntry.builder(pkg).build();
                ManagedEntry updated = base.toBuilder()
                        .applied(AppliedState.UNKNOWN)
                        .verifiedAtMs(now)
                        .build();
                try {
                    coordinator.updateStore(s -> s.toBuilder().putEntry(updated).buildForCommit());
                } catch (IOException ignored) {
                }
            } else {
                try {
                    coordinator.commitEntryAndClearIntent(intentId, null);
                } catch (IOException ignored) {
                }
            }
            return verified;
        }
    }

    /**
     * 解除冻结（按 {@code method} 即 {@code frozenBy} 执行；undo 不强行停止）。
     */
    public ActionResult undo(String pkg,
                             int userId,
                             FreezeMethod method,
                             ManagedEntry currentEntry,
                             PrivilegedExecutor executor,
                             boolean markAsHeliumThawed) {
        synchronized (coordinator.lockForPackage(pkg)) {
            long now = clock.nowMs();
            if (quarantine.isQuarantined(pkg, now)) {
                return ActionResult.of(ActionStatus.QUARANTINED, pkg, method, "Package quarantined after timeout");
            }
            ManagedStore.Snapshot snap = coordinator.loadStore();
            if (snap.isReadOnly()) {
                return ActionResult.of(ActionStatus.READ_ONLY_STORE, pkg, method, "Store is read-only");
            }
            if (OperationCoordinator.unresolvedIntentPackages(snap).contains(pkg)) {
                return ActionResult.of(ActionStatus.UNKNOWN, pkg, method, "Unresolved in-flight operation");
            }
            if (executor == null || !executor.capabilities().supports(method)) {
                return ActionResult.of(ActionStatus.UNSUPPORTED, pkg, method, "Channel does not support " + method);
            }

            PackageState preState = stateReader.read(pkg, userId, executor);
            MutationGuard.GuardResult guard = MutationGuard.check(
                    MutationGuard.OpKind.UNDO, pkg, userId, false, null,
                    preState.exists, currentEntry);
            if (!guard.allowed) {
                return ActionResult.of(guard.rejectStatus, pkg, method, guard.reason);
            }

            Integer origEnabled = currentEntry != null ? currentEntry.origEnabledRaw : null;
            String intentId;
            try {
                intentId = coordinator.recordIntent(null, null, "UNDO", pkg, userId,
                        method.name(), method, null, "FROZEN",
                        executor.channelId(), origEnabled, SETTLE_WINDOW_MS);
                coordinator.markIntentIssued(intentId, executor.currentBootId(), executor.currentGeneration());
            } catch (IOException e) {
                return ActionResult.of(ActionStatus.READ_ONLY_STORE, pkg, method, e.getMessage());
            }

            ExecResult undoRes = executor.run(PmCommands.undo(method, pkg, userId, origEnabled).withOpId(intentId));
            boolean definiteTerminal = undoRes.status != ExecResult.Status.TIMEOUT
                    && undoRes.status != ExecResult.Status.CHANNEL_LOST;
            if (!definiteTerminal) {
                quarantine.quarantine(pkg, clock.nowMs() + SETTLE_WINDOW_MS);
            } else {
                try {
                    coordinator.markIntentCommandFinished(intentId);
                } catch (IOException ignored) {
                }
            }

            ActionResult verified = Verifier.verifyUndo(
                    method, pkg, userId, stateReader, executor, undoRes);

            if (verified.isSuccess()) {
                quarantine.release(pkg);
                if (currentEntry != null) {
                    ManagedEntry updated = currentEntry.toBuilder()
                            .frozenBy(null)
                            .appliedBy(null)
                            .applied(markAsHeliumThawed ? AppliedState.THAWED : AppliedState.NORMAL)
                            .thawed(markAsHeliumThawed)
                            .thawedAtMs(markAsHeliumThawed ? now : 0L)
                            .verifiedAtMs(now)
                            .build();
                    try {
                        coordinator.commitEntryAndClearIntent(intentId, updated);
                    } catch (IOException ignored) {
                    }
                } else {
                    try {
                        coordinator.commitEntryAndClearIntent(intentId, null);
                    } catch (IOException ignored) {
                    }
                }
            } else if (verified.status == ActionStatus.UNKNOWN
                    || verified.status == ActionStatus.TIMEOUT
                    || verified.status == ActionStatus.CHANNEL_LOST) {
                if (currentEntry != null) {
                    ManagedEntry updated = currentEntry.toBuilder()
                            .applied(AppliedState.UNKNOWN)
                            .verifiedAtMs(now)
                            .build();
                    try {
                        coordinator.updateStore(s -> s.toBuilder().putEntry(updated).buildForCommit());
                    } catch (IOException ignored) {
                    }
                }
            } else {
                try {
                    coordinator.commitEntryAndClearIntent(intentId, null);
                } catch (IOException ignored) {
                }
            }
            return verified;
        }
    }

    /** 强行停止（受保护检查 + 不改列表/冻结状态）。 */
    public ActionResult forceStop(String pkg,
                                  int userId,
                                  boolean isSystemApp,
                                  ProtectedPackages.ProtectionSnapshot protection,
                                  PrivilegedExecutor executor) {
        if (executor == null || !executor.capabilities().forceStop) {
            return ActionResult.of(ActionStatus.UNSUPPORTED, pkg, null, "Force stop unsupported");
        }
        PackageState preState = stateReader.read(pkg, userId, executor);
        MutationGuard.GuardResult guard = MutationGuard.check(
                MutationGuard.OpKind.FORCE_STOP, pkg, userId, isSystemApp, protection,
                preState.exists, null);
        if (!guard.allowed) {
            return ActionResult.of(guard.rejectStatus, pkg, null, guard.reason);
        }
        ExecResult res = executor.run(PmCommands.forceStop(pkg, userId));
        if (res.status == ExecResult.Status.TIMEOUT) {
            return ActionResult.of(ActionStatus.TIMEOUT, pkg, null, res.stderrTail);
        }
        if (res.status == ExecResult.Status.CHANNEL_LOST) {
            return ActionResult.of(ActionStatus.CHANNEL_LOST, pkg, null, res.stderrTail);
        }
        if (res.isOk()) {
            return ActionResult.of(ActionStatus.OK, pkg, null, null);
        }
        return ActionResult.of(ActionStatus.FAILED_UNCHANGED, pkg, null, res.stderrTail);
    }
}
