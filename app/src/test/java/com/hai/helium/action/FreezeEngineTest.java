package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.OperationTable;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class FreezeEngineTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void applyRunsForceStopBeforeApplyThenVerifierAndUpdatesLedger() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        AtomicLong clock = new AtomicLong(1000L);
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, clock::get);

        AtomicBoolean disabled = new AtomicBoolean(false);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, disabled.get() ? 3 : 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, disabled.get() ? 3 : 0, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.APPLY) {
                disabled.set(true);
            }
            return ExecResult.ok();
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, clock::get);
        ActionResult res = engine.apply("com.example.a", 0, FreezeMethod.DISABLE, true, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(ActionStatus.OK, res.status);
        // Q-G: READ_STATE (pre) -> FORCE_STOP -> APPLY -> READ_STATE (verify)
        List<Operation> ops = exec.recorded();
        assertEquals(Operation.Kind.READ_STATE, ops.get(0).kind);
        assertEquals(Operation.Kind.FORCE_STOP, ops.get(1).kind);
        assertEquals(Operation.Kind.APPLY, ops.get(2).kind);
        assertEquals(Operation.Kind.READ_STATE, ops.get(3).kind);

        ManagedEntry saved = store.load().entries.get("com.example.a");
        assertTrue(saved.frozen);
        assertEquals(FreezeMethod.DISABLE, saved.frozenBy);
        assertEquals(Integer.valueOf(0), saved.origEnabledRaw);
        assertTrue(store.load().intents.isEmpty());
    }

    @Test
    public void forceStopFailureDoesNotBlockApplyAndApplyFailureSetsForceStopFlag() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.FORCE_STOP) {
                return ExecResult.ok();
            }
            return ExecResult.of(ExecResult.Status.REJECTED, "apply failed");
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, () -> 1000L);
        ActionResult res = engine.apply("com.example.a", 0, FreezeMethod.DISABLE, true, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(ActionStatus.FAILED_UNCHANGED, res.status);
        assertTrue(res.forceStopSentApplyFailed);
    }

    @Test
    public void undoRestoresDefaultVsEnabledAndDoesNotForceStop() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 2000L);

        AtomicInteger enabledState = new AtomicInteger(3);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, enabledState.get(), false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, enabledState.get(), false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                enabledState.set(0);
            }
            return ExecResult.ok();
        });

        ManagedEntry entry = ManagedEntry.builder("com.example.a")
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .origEnabledRaw(0)
                .applied(AppliedState.FROZEN)
                .build();

        FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, () -> 2000L);
        ActionResult res = engine.undo("com.example.a", 0, FreezeMethod.DISABLE, entry, exec, true);

        assertEquals(ActionStatus.OK, res.status);
        for (Operation op : exec.recorded()) {
            assertFalse(op.kind == Operation.Kind.FORCE_STOP);
            if (op.kind == Operation.Kind.UNDO) {
                assertEquals(OperationTable.OpCode.DEFAULT_STATE, op.toOpCode());
            }
        }
    }

    @Test
    public void protectionFailureAllowsUndoButBlocksApplyAndAmbiguousUndoRequiresRecord() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 1000L);
        AppStateReader presentReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> ExecResult.ok());

        FreezeEngine engine = new FreezeEngine(coord, presentReader, quarantine, () -> 1000L);
        ProtectedPackages.ProtectionSnapshot failedProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);

        ActionResult applyRes = engine.apply("com.example.a", 0, FreezeMethod.DISABLE, false, false,
                failedProt, exec, null);
        assertEquals(ActionStatus.PROTECTED_UNKNOWN, applyRes.status);

        // N-R02: AMBIGUOUS state without traceable freeze record -> rejected
        AppStateReader ambigReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, true),
                true);
        FreezeEngine ambigEngine = new FreezeEngine(coord, ambigReader, quarantine, () -> 1000L);
        ActionResult undoNoRecord = ambigEngine.undo("com.example.a", 0, FreezeMethod.HIDE, null, exec, true);
        assertEquals(ActionStatus.TARGET_UNCERTAIN, undoNoRecord.status);
    }

    @Test
    public void timeoutQuarantinesPackageAcrossAllChannelsAndReconcilerKeepsPendingRecheckInSettleWindow()
            throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        AtomicLong clock = new AtomicLong(1000L);
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, clock::get);

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false),
                true);
        FakeExecutor rootExec = FakeExecutor.root();
        rootExec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0);
            }
            return ExecResult.of(ExecResult.Status.TIMEOUT, "timed out");
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, clock::get);
        ActionResult res = engine.apply("com.example.a", 0, FreezeMethod.DISABLE, false, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), rootExec, null);
        assertEquals(ActionStatus.TIMEOUT, res.status);

        // Another channel cannot bypass quarantine during settle window
        FakeExecutor shizukuExec = FakeExecutor.shizukuAdb();
        ActionResult blocked = engine.apply("com.example.a", 0, FreezeMethod.DISABLE, false, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), shizukuExec, null);
        assertEquals(ActionStatus.QUARANTINED, blocked.status);

        // Startup reconciler within settle window keeps PENDING_RECHECK
        coord.reconcileOnStartup(reader, rootExec);
        assertEquals(1, store.load().intents.size());
        assertEquals(ManagedStore.IntentPhase.PENDING_RECHECK, store.load().intents.get(0).phase);
    }

    @Test
    public void disableRestoresDefaultVsEnabledSeparately() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 3000L);

        AtomicInteger enabledState = new AtomicInteger(3);
        java.util.List<Integer> observedTargetStates = new java.util.ArrayList<>();
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, enabledState.get(), false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, enabledState.get(), false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                observedTargetStates.add(op.origEnabledRaw);
                enabledState.set(op.origEnabledRaw != null && op.origEnabledRaw == 1 ? 1 : 0);
            }
            return ExecResult.ok();
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, () -> 3000L);

        ManagedEntry defaultOrig = ManagedEntry.builder("com.example.def")
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .origEnabledRaw(0)
                .applied(AppliedState.FROZEN)
                .build();
        assertEquals(ActionStatus.OK,
                engine.undo("com.example.def", 0, FreezeMethod.DISABLE, defaultOrig, exec, true).status);

        enabledState.set(3);
        ManagedEntry enabledOrig = ManagedEntry.builder("com.example.ena")
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .origEnabledRaw(1)
                .applied(AppliedState.FROZEN)
                .build();
        assertEquals(ActionStatus.OK,
                engine.undo("com.example.ena", 0, FreezeMethod.DISABLE, enabledOrig, exec, true).status);

        assertEquals(2, observedTargetStates.size());
        assertEquals(Integer.valueOf(0), observedTargetStates.get(0));
        assertEquals(Integer.valueOf(1), observedTargetStates.get(1));
    }

    @Test
    public void suspendOtherOwnerNotClaimedAsAttributed() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 4000L);

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, true, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 0, true, "com.other.parental", "PARSED"), 0);
            }
            return ExecResult.ok();
        });

        ManagedEntry entry = ManagedEntry.builder("com.example.a")
                .frozen(true)
                .frozenBy(FreezeMethod.SUSPEND)
                .applied(AppliedState.FROZEN)
                .build();
        FreezeEngine engine = new FreezeEngine(coord, reader, quarantine, () -> 4000L);
        ActionResult res = engine.undo("com.example.a", 0, FreezeMethod.SUSPEND, entry, exec, true);
        assertEquals(ActionStatus.STILL_SUSPENDED_OTHER_OWNER, res.status);
        assertFalse(res.launchableNow);
        assertFalse(res.attributed);
    }

    @Test
    public void timeoutQuarantineBlocksAllChannelsAndReleasesAfterConfirm() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 5000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false),
                true);
        FakeExecutor rootExec = FakeExecutor.root();
        rootExec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0);
            }
            return ExecResult.of(ExecResult.Status.TIMEOUT, "timed out");
        });

        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(5000L);
        OperationCoordinator reconcileCoord = new OperationCoordinator(store, quarantine, clock::get);
        FreezeEngine engine = new FreezeEngine(reconcileCoord, reader, quarantine, clock::get);
        assertEquals(ActionStatus.TIMEOUT,
                engine.apply("com.example.a", 0, FreezeMethod.DISABLE, false, false,
                        ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), rootExec, null).status);

        FakeExecutor shizukuExec = FakeExecutor.shizukuAdb();
        assertEquals(ActionStatus.QUARANTINED,
                engine.apply("com.example.a", 0, FreezeMethod.DISABLE, false, false,
                        ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), shizukuExec, null).status);

        clock.set(20_000L);
        quarantine.release("com.example.a");
        rootExec.setConfirmCommandsFinished(true);
        rootExec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));
        try {
            reconcileCoord.reconcileOnStartup(reader, rootExec);
        } catch (java.io.IOException ignored) {
        }
        AtomicBoolean shizukuDisabled = new AtomicBoolean(false);
        shizukuExec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                int st = shizukuDisabled.get() ? 3 : 0;
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, st, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.APPLY) {
                shizukuDisabled.set(true);
            }
            return ExecResult.ok();
        });
        assertEquals(ActionStatus.OK,
                engine.apply("com.example.a", 0, FreezeMethod.DISABLE, false, false,
                        ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), shizukuExec, null).status);
    }
}
