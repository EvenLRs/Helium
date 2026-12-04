package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.HiddenSet;
import com.hai.helium.exec.Capabilities;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class RollbackTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void rollbackAllSuccessRestoresOldGlobalMethodAndEntries() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);

        Map<String, ManagedEntry> entries = new LinkedHashMap<>();
        entries.put("com.a", ManagedEntry.builder("com.a")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        entries.put("com.b", ManagedEntry.builder("com.b")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        store.commit(new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                entries, null, null, null, null, null, null));

        AtomicBoolean aDisabled = new AtomicBoolean(true);
        AtomicBoolean aSuspended = new AtomicBoolean(false);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true,
                        "com.a".equals(pkg) ? (aDisabled.get() ? 3 : 0) : 3,
                        "com.a".equals(pkg) && aSuspended.get(), false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false,
                                "com.a".equals(op.pkg) ? (aDisabled.get() ? 3 : 0) : 3,
                                "com.a".equals(op.pkg) && aSuspended.get(), null, "PARSED"),
                        0);
            }
            if ("com.b".equals(op.pkg)) {
                return ExecResult.of(ExecResult.Status.REJECTED, "b fail");
            }
            if (op.kind == Operation.Kind.UNDO) {
                if (op.method == FreezeMethod.DISABLE) aDisabled.set(false);
                if (op.method == FreezeMethod.SUSPEND) aSuspended.set(false);
            } else if (op.kind == Operation.Kind.APPLY) {
                if (op.method == FreezeMethod.DISABLE) aDisabled.set(true);
                if (op.method == FreezeMethod.SUSPEND) aSuspended.set(true);
            }
            return ExecResult.ok();
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult paused = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        SwitchFreezeMethod.RunResult rolledBack = switcher.submitDecision(
                paused.job.jobId, paused.job.decisionId,
                SwitchFreezeMethod.FailureDecision.STOP_ROLLBACK, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);

        assertTrue(rolledBack.completed);
        assertFalse(rolledBack.awaitingDecision);
        assertEquals(FreezeMethod.DISABLE, settings.getFreezeMethod());
        assertEquals("ROLLED_BACK", rolledBack.job.items.get(0).itemState);
        assertEquals("FAILED_OLD_KEPT", rolledBack.job.items.get(1).itemState);
    }

    @Test
    public void rollbackPartialFailureNeverAsksAgainAndPreservesOldGlobalMethod() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);

        Map<String, ManagedEntry> entries = new LinkedHashMap<>();
        entries.put("com.a", ManagedEntry.builder("com.a")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        entries.put("com.b", ManagedEntry.builder("com.b")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        store.commit(new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                entries, null, null, null, null, null, null));

        AtomicBoolean aDisabled = new AtomicBoolean(true);
        AtomicBoolean aSuspended = new AtomicBoolean(false);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true,
                        "com.a".equals(pkg) ? (aDisabled.get() ? 3 : 0) : 3,
                        "com.a".equals(pkg) && aSuspended.get(), false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false,
                                "com.a".equals(op.pkg) ? (aDisabled.get() ? 3 : 0) : 3,
                                "com.a".equals(op.pkg) && aSuspended.get(), null, "PARSED"),
                        0);
            }
            if ("com.b".equals(op.pkg)) {
                return ExecResult.of(ExecResult.Status.REJECTED, "b fail");
            }
            if (op.kind == Operation.Kind.UNDO && op.method == FreezeMethod.SUSPEND) {
                return ExecResult.of(ExecResult.Status.REJECTED, "rollback undo fail");
            }
            if (op.kind == Operation.Kind.UNDO && op.method == FreezeMethod.DISABLE) {
                aDisabled.set(false);
            } else if (op.kind == Operation.Kind.APPLY && op.method == FreezeMethod.SUSPEND) {
                aSuspended.set(true);
            }
            return ExecResult.ok();
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult paused = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        SwitchFreezeMethod.RunResult rolledBack = switcher.submitDecision(
                paused.job.jobId, paused.job.decisionId,
                SwitchFreezeMethod.FailureDecision.STOP_ROLLBACK, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);

        assertTrue(rolledBack.completed);
        assertFalse(rolledBack.awaitingDecision);
        assertEquals(FreezeMethod.DISABLE, settings.getFreezeMethod());
        assertEquals("ROLLBACK_FAILED", rolledBack.job.items.get(0).itemState);
        assertEquals("FAILED_OLD_KEPT", rolledBack.job.items.get(1).itemState);
    }
}
