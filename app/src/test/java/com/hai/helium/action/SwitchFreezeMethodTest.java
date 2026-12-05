package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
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

public class SwitchFreezeMethodTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void planSkipsThawedQ21AndMissingQm() {
        Map<String, ManagedEntry> entries = new LinkedHashMap<>();
        entries.put("com.frozen", ManagedEntry.builder("com.frozen")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        entries.put("com.thawed", ManagedEntry.builder("com.thawed")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());
        entries.put("com.gone", ManagedEntry.builder("com.gone")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());

        ManagedView view = ManagedView.build(new HiddenSet(),
                new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                        entries, null, null, null, null, null, null),
                Collections.singleton("com.gone"));

        SwitchFreezeMethod.Plan pOk = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000));
        assertTrue(pOk.targetSupported);
        assertEquals(1, pOk.affected.size());
        assertEquals("com.frozen", pOk.affected.get(0).packageName);
        assertEquals(1, pOk.skippedThawedCount);
        assertEquals(1, pOk.skippedMissingCount);
    }

    @Test
    public void unsupportedTargetRejectedInPlan() {
        ManagedView view = ManagedView.build(new HiddenSet(),
                ManagedStore.Snapshot.empty(ManagedStore.StoreState.EMPTY),
                Collections.emptySet());
        SwitchFreezeMethod.Plan pUnsupported = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.HIDE, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000));
        assertFalse(pUnsupported.targetSupported);
    }

    @Test
    public void undoOldMethodFailurePausesAndMarksFailedOldKept() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == Operation.Kind.READ_STATE
                ? new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0)
                : ExecResult.of(ExecResult.Status.REJECTED, "undo fail"));

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult res = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(res.awaitingDecision);
        assertEquals("FAILED_OLD_KEPT", res.job.items.get(0).itemState);
    }

    @Test
    public void undoSuccessThenApplyNewFailureMarksFailedThawed() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());

        AtomicBoolean disabled = new AtomicBoolean(true);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, disabled.get() ? 3 : 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, disabled.get() ? 3 : 0, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                disabled.set(false);
                return ExecResult.ok();
            }
            return ExecResult.of(ExecResult.Status.REJECTED, "apply fail");
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult res = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(res.awaitingDecision);
        assertEquals("FAILED_THAWED", res.job.items.get(0).itemState);
        assertTrue(store.load().entries.get("com.a").thawed);
    }

    @Test
    public void midwayChannelLostMapsToChannelUnavailable() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == Operation.Kind.READ_STATE
                ? new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0)
                : ExecResult.of(ExecResult.Status.CHANNEL_LOST, "binder dead"));

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult res = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(res.awaitingDecision);
        assertEquals("CHANNEL_UNAVAILABLE", res.job.awaitingReason);
    }

    @Test
    public void continueAsksAgainAndStaleDecisionIdReplayIsIgnored() throws Exception {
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

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == Operation.Kind.READ_STATE
                ? new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0)
                : ExecResult.of(ExecResult.Status.REJECTED, "undo fail"));

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult r1 = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        String d1 = r1.job.decisionId;
        assertNotNull(d1);

        // Stale replay ignored
        SwitchFreezeMethod.RunResult stale = switcher.submitDecision(r1.job.jobId, "wrong-id",
                SwitchFreezeMethod.FailureDecision.CONTINUE, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(stale.awaitingDecision);
        assertEquals("com.a", stale.job.awaitingPkg);

        // Continue -> pauses at com.b with a fresh decisionId
        SwitchFreezeMethod.RunResult r2 = switcher.submitDecision(r1.job.jobId, d1,
                SwitchFreezeMethod.FailureDecision.CONTINUE, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(r2.awaitingDecision);
        assertEquals("com.b", r2.job.awaitingPkg);
        assertNotEquals(d1, r2.job.decisionId);
    }

    @Test
    public void continueNoMoreAskingSummarizesAtEndWithoutSecondPrompt() throws Exception {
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

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == Operation.Kind.READ_STATE
                ? new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0)
                : ExecResult.of(ExecResult.Status.REJECTED, "undo fail"));

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult r1 = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        SwitchFreezeMethod.RunResult r2 = switcher.submitDecision(r1.job.jobId, r1.job.decisionId,
                SwitchFreezeMethod.FailureDecision.CONTINUE_NO_MORE_ASKING, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);

        assertTrue(r2.completed);
        assertFalse(r2.awaitingDecision);
        assertEquals("FAILED_OLD_KEPT", r2.job.items.get(0).itemState);
        assertEquals("FAILED_OLD_KEPT", r2.job.items.get(1).itemState);
    }

    @Test
    public void stopKeepNewMarksFailedAndUnprocessedCorrectly() throws Exception {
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

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == Operation.Kind.READ_STATE
                ? new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0)
                : ExecResult.of(ExecResult.Status.REJECTED, "undo fail"));

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult r1 = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        SwitchFreezeMethod.RunResult r2 = switcher.submitDecision(r1.job.jobId, r1.job.decisionId,
                SwitchFreezeMethod.FailureDecision.STOP_KEEP_NEW, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);

        assertTrue(r2.completed);
        assertEquals(FreezeMethod.SUSPEND, settings.getFreezeMethod());
        assertEquals("FAILED_OLD_KEPT", r2.job.items.get(0).itemState);
        assertEquals("UNPROCESSED", r2.job.items.get(1).itemState);
    }

    @Test
    public void uncertainItemReadsOnlyFirstBeforeDeciding() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);

        Map<String, ManagedEntry> entries = new LinkedHashMap<>();
        entries.put("com.u", ManagedEntry.builder("com.u")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.UNKNOWN).build());
        store.commit(new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                entries, null, null, null, null, null, null));

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, true), true);
        FakeExecutor exec = FakeExecutor.root();
        java.util.List<Operation.Kind> kinds = new java.util.ArrayList<>();
        exec.setHandler(op -> {
            kinds.add(op.kind);
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "read failed");
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        SwitchFreezeMethod.RunResult res = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(res.awaitingDecision);
        assertEquals("UNCERTAIN", res.job.items.get(0).itemState);
        assertFalse(kinds.contains(Operation.Kind.UNDO));
        assertFalse(kinds.contains(Operation.Kind.APPLY));
    }
}
