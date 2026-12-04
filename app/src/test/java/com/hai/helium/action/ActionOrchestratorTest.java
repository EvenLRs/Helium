package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.MissingEntryCleaner;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.IconHideStrategy;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class ActionOrchestratorTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static class FakeIconHide implements IconHideStrategy {
        HiddenSet remote = new HiddenSet();
        ConfigStore.SaveStatus nextStatus = ConfigStore.SaveStatus.SUCCESS;
        boolean unconfirmed = false;
        int saveCount = 0;

        @Override public Status status() { return Status.AVAILABLE; }
        @Override public boolean dependsOnLsposed() { return true; }

        @Override
        public ConfigStore.Snapshot load() {
            try {
                java.lang.reflect.Constructor<ConfigStore.Snapshot> c =
                        ConfigStore.Snapshot.class.getDeclaredConstructor(
                                HiddenSet.class, boolean.class, boolean.class, boolean.class);
                c.setAccessible(true);
                return c.newInstance(new HiddenSet(remote.snapshot()), !unconfirmed, false, unconfirmed);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public ConfigStore.SaveResult save(HiddenSet hidden) {
            saveCount++;
            if (nextStatus == ConfigStore.SaveStatus.SUCCESS) {
                remote = new HiddenSet(hidden.snapshot());
                unconfirmed = false;
            } else if (nextStatus == ConfigStore.SaveStatus.UNKNOWN_STATE) {
                unconfirmed = true;
            }
            try {
                java.lang.reflect.Constructor<ConfigStore.SaveResult> c =
                        ConfigStore.SaveResult.class.getDeclaredConstructor(
                                ConfigStore.SaveStatus.class, String.class);
                c.setAccessible(true);
                return c.newInstance(nextStatus, null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Test
    public void step1UnknownAbortsStep3AndPreservesStash() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.old"));
        iconHide.nextStatus = ConfigStore.SaveStatus.UNKNOWN_STATE;

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Arrays.asList(
                new TransitionPlanner.AppChange("com.new", false, false, null, true, false, false, false, false, null),
                new TransitionPlanner.AppChange("com.old", true, false, null, false, false, false, false, false, null)
        ));

        ActionOrchestrator.BatchResult res = orch.execute(
                plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                null, null);

        assertTrue(res.abortedOnStep1Unknown);
        assertEquals(1, iconHide.saveCount);
        assertTrue(iconHide.remote.contains("com.old"));
    }

    @Test
    public void reinstalledMissingAppBeforeStep3IsPreservedAndNotCleared() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.reinstalled"))
                .buildForCommit());
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.reinstalled"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.reinstalled", true, false, null, false, false, false, true, true, null)
        ));

        ActionOrchestrator.BatchResult res = orch.execute(
                plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                null, null);

        assertTrue(res.reinstalledMissing.contains("com.reinstalled"));
        assertTrue(store.load().entries.containsKey("com.reinstalled"));
        assertTrue(iconHide.remote.contains("com.reinstalled"));
    }

    @Test
    public void removeAllSubmitsEmptySetWhenUnconfirmedAndPreservesFailedUndoStash() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.unconfirmed = true;

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == Operation.Kind.READ_STATE
                ? new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0)
                : ExecResult.of(ExecResult.Status.REJECTED, "fail"));

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        ManagedEntry failedEntry = ManagedEntry.builder("com.fail")
                .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE)
                .applied(AppliedState.FROZEN).build();
        ManagedView view = ManagedView.build(new HiddenSet(Collections.singletonList("com.fail")),
                new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                        Collections.singletonMap("com.fail", failedEntry),
                        null, null, null, null, null, null),
                Collections.emptySet());

        ActionOrchestrator.BatchResult res = orch.removeAll(view, 0, exec);
        assertEquals(1, iconHide.saveCount);
        assertTrue(iconHide.remote.contains("com.fail"));
        assertNotNull(res.step3SaveResult);
    }

    @Test
    public void bOnlyUsesLatestLoadAsBaselineAndPreservesExternalChanges() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Arrays.asList("com.remove", "com.keep_remote"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.remove", true, false, null, false, false, false, false, false, null)
        ));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                FakeExecutor.root(), null);

        assertFalse(iconHide.remote.contains("com.remove"));
        assertTrue(iconHide.remote.contains("com.keep_remote"));
    }

    @Test
    public void notConnectedDistinguishedFromUnknownState() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.nextStatus = ConfigStore.SaveStatus.NOT_CONNECTED;

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.new", false, false, null, true, false, false, false, false, null)
        ));
        ActionOrchestrator.BatchResult res = orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                FakeExecutor.root(), null);

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, res.step1SaveResult.status);
        assertFalse(res.abortedOnStep1Unknown);
        assertFalse(iconHide.unconfirmed);
    }

    @Test
    public void mixedFreezeAndStashFailuresReportedPerApp() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.remove_ok"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0);
            }
            return ExecResult.of(ExecResult.Status.REJECTED, "freeze fail");
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Arrays.asList(
                new TransitionPlanner.AppChange("com.freeze_fail", false, false, null, true, true, false, false, false, null),
                new TransitionPlanner.AppChange("com.remove_ok", true, false, null, false, false, false, false, false, null)
        ));
        ActionOrchestrator.BatchResult res = orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertTrue(res.appOutcomes.get("com.freeze_fail").step1Ok);
        assertFalse(res.appOutcomes.get("com.freeze_fail").step2Result.isSuccess());
        assertTrue(res.appOutcomes.get("com.remove_ok").step3Ok);
        assertFalse(iconHide.remote.contains("com.remove_ok"));
    }

    @Test
    public void bOnlyWhenUnconfirmedDoesNotOverwriteRemoteWithoutExplicitRestore() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.unconfirmed = true;
        iconHide.remote = new HiddenSet(Collections.singletonList("com.remove"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.remove", true, false, null, false, false, false, false, false, null)
        ));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                FakeExecutor.root(), null);

        assertEquals(0, iconHide.saveCount);
        assertTrue(iconHide.remote.contains("com.remove"));
    }

    @Test
    public void missingToAmbiguousBeforeStep3IsPreservedAndNotCleared() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.ambig"))
                .buildForCommit());
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.ambig"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, true), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.ambig", true, false, null, false, false, false, true, true, null)
        ));
        ActionOrchestrator.BatchResult res = orch.execute(
                plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                null, null);

        assertTrue(res.reinstalledMissing.contains("com.ambig"));
        assertTrue(store.load().entries.containsKey("com.ambig"));
        assertTrue(iconHide.remote.contains("com.ambig"));
    }

    @Test
    public void missingRemainsMissingAndIsClearedSuccessfully() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.gone"))
                .buildForCommit());
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.gone"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        java.util.concurrent.atomic.AtomicBoolean shortcutDisabled = new java.util.concurrent.atomic.AtomicBoolean(false);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, (pkg, u) -> {
            if ("com.gone".equals(pkg)) shortcutDisabled.set(true);
        });
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.gone", true, false, null, false, false, false, true, true, null)
        ));
        ActionOrchestrator.BatchResult res = orch.execute(
                plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                null, null);

        assertTrue(res.reinstalledMissing.isEmpty());
        assertFalse(store.load().entries.containsKey("com.gone"));
        assertFalse(iconHide.remote.contains("com.gone"));
        assertTrue(shortcutDisabled.get());
    }

    @Test
    public void removeAllWithInFlightIntentDoesZeroCleanup() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry entry = ManagedEntry.builder("com.inflight")
                .iconHidden(true)
                .frozen(true)
                .frozenBy(FreezeMethod.HIDE)
                .applied(AppliedState.UNKNOWN)
                .build();
        store.commit(store.load().toBuilder()
                .putEntry(entry)
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord(
                                "i-inflight", null, null, "UNDO", "com.inflight", 0, "UNHIDE",
                                FreezeMethod.HIDE, null, "FROZEN", com.hai.helium.managed.ChannelId.ROOT, null,
                                1000L, 11000L, ManagedStore.IntentPhase.ISSUED, false)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        // 窗口已过期，但命令无结束证据（commandFinished=false，exec 也未确认结束）
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 20000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.inflight"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, true, 0, false, null, "PARSED"), 0));
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 20000L);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner);

        ManagedView view = ManagedView.build(iconHide.remote, store.load(), Collections.emptySet());
        ActionOrchestrator.BatchResult res = orch.removeAll(view, 0, exec);

        // 零清理：不能清台账、不能清收纳、不能清 intent，且零 UNDO 命令发出
        ManagedStore.Snapshot after = store.load();
        assertTrue(after.entries.containsKey("com.inflight"));
        assertTrue(after.entries.get("com.inflight").frozen);
        assertEquals(1, after.intents.size());
        assertTrue(iconHide.remote.contains("com.inflight"));
        assertEquals(ActionStatus.UNKNOWN, res.appOutcomes.get("com.inflight").step2Result.status);
        for (com.hai.helium.exec.Operation op : exec.recorded()) {
            assertFalse(op.kind == com.hai.helium.exec.Operation.Kind.UNDO);
        }
    }

    @Test
    public void singleRemoveAndRemoveAllRetireTokenWithoutDisablingShortcut() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.single").iconHidden(true).frozen(true)
                        .frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.batch").iconHidden(true).frozen(true)
                        .frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());
        com.hai.helium.FakeSharedPreferences tokenPrefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm = new com.hai.helium.shortcut.ShortcutTokenManager(store, tokenPrefs);
        String singleToken = tm.ensureToken("com.single");
        String batchToken = tm.ensureToken("com.batch");

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(java.util.Arrays.asList("com.single", "com.batch"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        java.util.concurrent.atomic.AtomicInteger disabledCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, (pkg, u) -> disabledCalls.incrementAndGet());
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner, tm::retireToken);

        // 1) 普通单项移出 com.single
        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.single", true, true, FreezeMethod.DISABLE,
                        false, false, false, false, true, null)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        ManagedStore.Snapshot afterSingle = store.load();
        assertFalse(afterSingle.entries.containsKey("com.single"));
        assertEquals(0, disabledCalls.get());
        ManagedView viewAfterSingle = ManagedView.build(iconHide.remote, afterSingle, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                tm.verify(viewAfterSingle, afterSingle, "com.single", 0, singleToken, true));

        // 2) 全部移出 com.batch
        orch.removeAll(viewAfterSingle, 0, exec);
        ManagedStore.Snapshot afterBatch = store.load();
        assertFalse(afterBatch.entries.containsKey("com.batch"));
        assertEquals(0, disabledCalls.get());
        ManagedView viewAfterBatch = ManagedView.build(iconHide.remote, afterBatch, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                tm.verify(viewAfterBatch, afterBatch, "com.batch", 0, batchToken, true));
    }

    @Test
    public void retainedOrFailedRemovalDoesNotRetireToken() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.keep").iconHidden(true).frozen(true)
                        .frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.fail").iconHidden(true).frozen(true)
                        .frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());
        com.hai.helium.FakeSharedPreferences tokenPrefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm = new com.hai.helium.shortcut.ShortcutTokenManager(store, tokenPrefs);
        String keepToken = tm.ensureToken("com.keep");
        String failToken = tm.ensureToken("com.fail");

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(java.util.Arrays.asList("com.keep", "com.fail"));
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> op.kind == com.hai.helium.exec.Operation.Kind.UNDO
                ? ExecResult.of(ExecResult.Status.REJECTED, "denied")
                : new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0));
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null, tm::retireToken);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.fail", true, true, FreezeMethod.DISABLE,
                        false, false, false, false, true, null)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        ManagedStore.Snapshot after = store.load();
        assertTrue(after.retiredShortcuts.isEmpty());
        ManagedView view = ManagedView.build(iconHide.remote, after, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                tm.verify(view, after, "com.keep", 0, keepToken, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                tm.verify(view, after, "com.fail", 0, failToken, true));
    }

    @Test
    public void reAddAfterRemovalIssuesNewTokenWhileOldRemainsDirectLaunchAndForgedRejected() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.readd"))
                .buildForCommit());
        com.hai.helium.FakeSharedPreferences tokenPrefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm = new com.hai.helium.shortcut.ShortcutTokenManager(store, tokenPrefs);
        String oldToken = tm.ensureToken("com.readd");

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.readd"));
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null, tm::retireToken);

        // 移出
        TransitionPlanner.Plan removePlan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.readd", true, false, null,
                        false, false, false, false, true, null)));
        orch.execute(removePlan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        // 重新加入并签发新 token
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.readd"))
                .buildForCommit());
        iconHide.remote = new HiddenSet(Collections.singletonList("com.readd"));
        String newToken = tm.ensureToken("com.readd");
        assertFalse(oldToken.equals(newToken));

        ManagedStore.Snapshot snap = store.load();
        ManagedView view = ManagedView.build(iconHide.remote, snap, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                tm.verify(view, snap, "com.readd", 0, newToken, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                tm.verify(view, snap, "com.readd", 0, oldToken, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.REJECTED,
                tm.verify(view, snap, "com.readd", 0, "forged-token", true));
    }

    @Test
    public void retireTokenKeepsActiveTokenWhenTombstoneWriteFails() throws Exception {
        File storeFile = new File(tmp.getRoot(), "managed_v1.json");
        ManagedStore failingStore = new ManagedStore(storeFile);
        failingStore.setCrashHook((tmpFile, targetFile) -> {
            throw new java.io.IOException("disk full");
        });
        com.hai.helium.FakeSharedPreferences tokenPrefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm = new com.hai.helium.shortcut.ShortcutTokenManager(failingStore, tokenPrefs);
        String activeToken = tm.ensureToken("com.ro");

        try {
            tm.retireToken("com.ro", 0, 1000L);
            org.junit.Assert.fail("Expected IOException when tombstone commit fails");
        } catch (java.io.IOException expected) {
        }
        assertEquals(activeToken, tokenPrefs.getString("com.ro", null));
    }

    @Test
    public void stalePrefsTokenAfterTombstoneRotatesOnReAddAndOldTokenRemainsRetired() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        com.hai.helium.FakeSharedPreferences tokenPrefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm = new com.hai.helium.shortcut.ShortcutTokenManager(store, tokenPrefs);
        String oldToken = tm.ensureToken("com.stale");

        // 模拟写完墓碑后崩溃或 prefs 删除失败：墓碑已落盘，但 prefs 仍残留 oldToken
        tm.retireToken("com.stale", 0, 1000L);
        tokenPrefs.edit().putString("com.stale", oldToken).commit();

        // 重新加入后，墓碑优先：oldToken 仍只能直开（RETIRED_DIRECT_LAUNCH），不能拿回 VALID_ACTIVE
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.stale"))
                .buildForCommit());
        ManagedView view = ManagedView.build(new HiddenSet(Collections.singletonList("com.stale")),
                store.load(), Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                tm.verify(view, store.load(), "com.stale", 0, oldToken, true));

        // 签发时自动轮换出新 token
        String rotated = tm.ensureToken("com.stale");
        assertFalse(oldToken.equals(rotated));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                tm.verify(view, store.load(), "com.stale", 0, rotated, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                tm.verify(view, store.load(), "com.stale", 0, oldToken, true));
    }

    @Test
    public void clearIntentStagedContinuationAcrossPhasesAndRemoveAllReread() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.planned"))
                .putEntry(ManagedEntry.implicitHidden("com.ambig"))
                .putEntry(ManagedEntry.implicitHidden("com.reinstalled"))
                .replaceClearIntents(java.util.Arrays.asList(
                        new ManagedStore.ClearIntentRecord("c-planned",
                                Collections.singletonList("com.planned"), "PLANNED", 1000L,
                                Collections.singletonList("com.planned"),
                                Collections.singletonList("com.planned"), null),
                        new ManagedStore.ClearIntentRecord("c-hd",
                                java.util.Arrays.asList("com.ambig", "com.reinstalled"), "HIDDENSET_DONE", 1000L,
                                java.util.Arrays.asList("com.ambig", "com.reinstalled"),
                                java.util.Arrays.asList("com.ambig", "com.reinstalled"), null)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 2000L);
        AppStateReader reader = new AppStateReader(pkg -> {
            if ("com.planned".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(false, false, false, 0, false, false);
            }
            if ("com.reinstalled".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
            }
            return new AppStateReader.PublicQueryResult(false, false, false, 0, false, true); // AMBIGUOUS
        }, true);
        java.util.List<String> cleared = new java.util.ArrayList<>();
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, (pkg, u) -> cleared.add(pkg));
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.reinstalled"));
        ConfigStore.Snapshot confirmedHidden = iconHide.load();

        coord.reconcileClearIntents(reader, null, confirmedHidden, cleaner, 0);

        ManagedStore.Snapshot after = store.load();
        // c-planned 推进到 HIDDENSET_DONE → 清理 → COMMITTED → 删除记录
        assertFalse(after.entries.containsKey("com.planned"));
        assertTrue(cleared.contains("com.planned"));
        // com.reinstalled 保留条目，不清理、不禁用快捷方式
        assertTrue(after.entries.containsKey("com.reinstalled"));
        assertFalse(cleared.contains("com.reinstalled"));
        // com.ambig 仍为 AMBIGUOUS：保留条目与 HIDDENSET_DONE 待办
        assertTrue(after.entries.containsKey("com.ambig"));
        assertEquals(1, after.clearIntents.size());
        assertEquals("HIDDENSET_DONE", after.clearIntents.get(0).phase);
        assertEquals(Collections.singletonList("com.ambig"), after.clearIntents.get(0).packages);
    }

    @Test
    public void prefsRemoveFailureOnRemovalStillBlocksOldTokenViaPendingRetire() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.prefFail").iconHidden(false).frozen(true)
                        .frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());
        com.hai.helium.FakeSharedPreferences normalPrefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager setupTm = new com.hai.helium.shortcut.ShortcutTokenManager(store, normalPrefs);
        String oldToken = setupTm.ensureToken("com.prefFail");

        // 模拟真实的 prefs remove().commit() 返回 false：retireToken 抛 IOException，但 pendingRetires 已落盘，verify 仍拒绝旧令牌
        android.content.SharedPreferences failRemovePrefs = new android.content.SharedPreferences() {
            @Override public java.util.Map<String, ?> getAll() { return normalPrefs.getAll(); }
            @Override public String getString(String k, String d) { return normalPrefs.getString(k, d); }
            @Override public java.util.Set<String> getStringSet(String k, java.util.Set<String> d) { return normalPrefs.getStringSet(k, d); }
            @Override public int getInt(String k, int d) { return normalPrefs.getInt(k, d); }
            @Override public long getLong(String k, long d) { return normalPrefs.getLong(k, d); }
            @Override public float getFloat(String k, float d) { return normalPrefs.getFloat(k, d); }
            @Override public boolean getBoolean(String k, boolean d) { return normalPrefs.getBoolean(k, d); }
            @Override public boolean contains(String k) { return normalPrefs.contains(k); }
            @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
            @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
            @Override public android.content.SharedPreferences.Editor edit() {
                return new android.content.SharedPreferences.Editor() {
                    @Override public android.content.SharedPreferences.Editor putString(String k, String v) { return this; }
                    @Override public android.content.SharedPreferences.Editor putStringSet(String k, java.util.Set<String> v) { return this; }
                    @Override public android.content.SharedPreferences.Editor putInt(String k, int v) { return this; }
                    @Override public android.content.SharedPreferences.Editor putLong(String k, long v) { return this; }
                    @Override public android.content.SharedPreferences.Editor putFloat(String k, float v) { return this; }
                    @Override public android.content.SharedPreferences.Editor putBoolean(String k, boolean v) { return this; }
                    @Override public android.content.SharedPreferences.Editor remove(String k) { return this; }
                    @Override public android.content.SharedPreferences.Editor clear() { return this; }
                    @Override public boolean commit() { return false; }
                    @Override public void apply() {}
                };
            }
        };
        com.hai.helium.shortcut.ShortcutTokenManager failTm =
                new com.hai.helium.shortcut.ShortcutTokenManager(store, failRemovePrefs);

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null, failTm::retireToken);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.prefFail", false, true, FreezeMethod.DISABLE,
                        false, false, false, false, true, null)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        // 即使 prefs remove().commit() 失败，墓碑已落盘且 verify 拒绝旧令牌重新获权
        ManagedStore.Snapshot after = store.load();
        assertEquals(1, after.retiredShortcuts.size());
        ManagedView viewReAdd = ManagedView.build(new HiddenSet(Collections.singletonList("com.prefFail")),
                after.toBuilder().putEntry(ManagedEntry.implicitHidden("com.prefFail")).buildForCommit(),
                Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                failTm.verify(viewReAdd, after, "com.prefFail", 0, oldToken, true));
    }

    @Test
    public void plannedPersistFailureAbortsRemoteWriteInExecuteAndRemoveAll() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.miss"))
                .buildForCommit());
        store.setCrashHook((tmpFile, targetFile) -> {
            throw new java.io.IOException("cannot persist PLANNED");
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.miss"));
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner);

        // 1) execute 入口 PLANNED 落盘失败 → 禁止写远端 HiddenSet
        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.miss", true, false, null,
                        false, false, false, true, true, null)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
        assertEquals(0, iconHide.saveCount);

        // 2) removeAll 入口 PLANNED 落盘失败 → 禁止写远端 HiddenSet
        ManagedView view = ManagedView.build(iconHide.remote, store.load(), Collections.singleton("com.miss"));
        orch.removeAll(view, 0, null);
        assertEquals(0, iconHide.saveCount);
    }

    @Test
    public void pendingRetireSurvivesReloadAndRemoveAllRemoteFailureKeepsStashAndToken() throws Exception {
        // C1: ManagedStore.commit 和 update 必须保留 pendingRetires，真实落盘重建后仍生效
        File storeFile = new File(tmp.getRoot(), "managed_c1.json");
        ManagedStore store = new ManagedStore(storeFile);
        long now = 1000L;
        store.commit(store.load().toBuilder()
                .replacePendingRetires(Collections.singletonList(
                        new ManagedStore.PendingRetireRecord("com.c1", 0, now)))
                .buildForCommit());
        store.update(s -> s.toBuilder()
                .putEntry(ManagedEntry.builder("com.other").frozen(false).build())
                .buildForCommit());
        ManagedStore reloaded = new ManagedStore(storeFile);
        assertEquals(1, reloaded.load().pendingRetires.size());
        assertEquals("com.c1", reloaded.load().pendingRetires.get(0).pkg);

        // C2: removeAll 解冻成功但远端 HiddenSet 写入失败 → 不得提前清收纳位、不得删除条目、不得提前撤销令牌
        ManagedStore store2 = new ManagedStore(new File(tmp.getRoot(), "managed_c2.json"));
        com.hai.helium.FakeSharedPreferences prefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tokenMgr = new com.hai.helium.shortcut.ShortcutTokenManager(store2, prefs);
        String tok = tokenMgr.ensureToken("com.c2");
        store2.commit(store2.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.c2")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN)
                        .iconHidden(true).build())
                .buildForCommit());
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singleton("com.c2"));
        iconHide.nextStatus = ConfigStore.SaveStatus.UNKNOWN_STATE; // 远端写入失败
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store2, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, false, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(
                coord, iconHide, engine, reader, new MissingEntryCleaner(store2, null, null), tokenMgr::retireToken);
        FakeExecutor exec = new FakeExecutor(
                com.hai.helium.managed.ChannelId.ROOT,
                com.hai.helium.exec.Capabilities.fromUid(com.hai.helium.managed.ChannelId.ROOT, 0));
        exec.setHandler(op -> ExecResult.of(ExecResult.Status.OK, ""));

        ManagedView view = ManagedView.build(iconHide.remote, store2.load(), Collections.emptySet());
        orch.removeAll(view, 0, exec);

        ManagedStore.Snapshot after = store2.load();
        assertTrue(after.entries.containsKey("com.c2"));
        assertTrue(after.entries.get("com.c2").iconHidden);
        assertTrue(after.pendingRetires.isEmpty());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                tokenMgr.verify(view, after, "com.c2", 0, tok, true));
    }

    @Test
    public void clearIntentSaveLinkageTokenErrorPropagationAndPureLocalBlockedWhenRemoteHidden() throws Exception {
        // E1/E2/E3:
        // 1) execute 产生可核验 saveIntentId；当 remote 仍含 pkg（即使 removeFromHidden 为空）时 PLANNED 不得推进到 HIDDENSET_DONE
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_e1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.e1").iconHidden(true).build())
                .buildForCommit());
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singleton("com.e1"));
        iconHide.nextStatus = ConfigStore.SaveStatus.UNKNOWN_STATE;
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader missingReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, missingReader, q, () -> 1000L);
        AtomicInteger cleanCalls = new AtomicInteger(0);
        MissingEntryCleaner throwingCleaner = new MissingEntryCleaner(store, null, (pkg, u) -> {
            cleanCalls.incrementAndGet();
            throw new java.io.UncheckedIOException(new java.io.IOException("simulated retire failure"));
        });
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, missingReader, throwingCleaner);
        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.e1", true, false, null,
                        false, false, false, true, true, null)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
        ManagedStore.Snapshot s1 = store.load();
        assertEquals(1, s1.clearIntents.size());
        assertNotNull(s1.clearIntents.get(0).saveIntentId);
        assertEquals("PLANNED", s1.clearIntents.get(0).phase);
        assertEquals(0, cleanCalls.get());

        // 2) E1: 即使手头是纯本地记录（removeFromHidden 为空），只要远端仍包含该包，PLANNED 不得推进
        ManagedStore store2 = new ManagedStore(new File(tmp.getRoot(), "managed_e2.json"));
        store2.commit(store2.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.e2").iconHidden(false).build())
                .replaceClearIntents(Collections.singletonList(new ManagedStore.ClearIntentRecord(
                        "ci-local", Collections.singletonList("com.e2"), "PLANNED", 1000L,
                        Collections.emptyList(), Collections.emptyList(), null)))
                .buildForCommit());
        OperationCoordinator coord2 = new OperationCoordinator(store2, new QuarantineTracker(), () -> 2000L);
        FakeIconHide ih2 = new FakeIconHide();
        ih2.remote = new HiddenSet(Collections.singleton("com.e2"));
        coord2.reconcileClearIntents(missingReader, null, ih2.load(),
                new MissingEntryCleaner(store2, null, null), 0);
        assertEquals("PLANNED", store2.load().clearIntents.get(0).phase);

        // 3) E3: HIDDENSET_DONE 下撤销令牌抛 IOException 时不得吞掉并不得标记 COMMITTED
        ManagedStore store3 = new ManagedStore(new File(tmp.getRoot(), "managed_e3.json"));
        store3.commit(store3.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.e3").iconHidden(false).build())
                .replaceClearIntents(Collections.singletonList(new ManagedStore.ClearIntentRecord(
                        "ci-done", Collections.singletonList("com.e3"), "HIDDENSET_DONE", 1000L,
                        Collections.emptyList(), Collections.emptyList(), null)))
                .buildForCommit());
        OperationCoordinator coord3 = new OperationCoordinator(store3, new QuarantineTracker(), () -> 2000L);
        MissingEntryCleaner failRetireCleaner = new MissingEntryCleaner(store3, null, (pkg, u) -> {
            throw new java.io.UncheckedIOException(new java.io.IOException("retire io error"));
        });
        FakeIconHide ih3 = new FakeIconHide();
        coord3.reconcileClearIntents(missingReader, null, ih3.load(), failRetireCleaner, 0);
        assertEquals(1, store3.load().clearIntents.size());
        assertEquals("HIDDENSET_DONE", store3.load().clearIntents.get(0).phase);
    }

    @Test
    public void removeAllCrashWindowsPresentReinstallAmbiguousAndUnconfirmedKeepZeroCleanup() throws Exception {
        // E: removeAll 崩溃窗口：
        // 1) 远端未确认（unconfirmed）下即使处于 HIDDENSET_DONE，也不得清理 MISSING 或丢弃 PRESENT
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_e_rem.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.rm.miss").iconHidden(true).build())
                .putEntry(ManagedEntry.builder("com.rm.pres").iconHidden(true).build())
                .replaceClearIntents(Arrays.asList(
                        new ManagedStore.ClearIntentRecord(
                                "ci-rem-1", Arrays.asList("com.rm.miss", "com.rm.pres"), "HIDDENSET_DONE", 1000L,
                                Collections.singletonList("com.rm.miss"), Collections.singletonList("com.rm.miss"), "sv-1")))
                .buildForCommit());
        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 2000L);
        AppStateReader mixedReader = new AppStateReader(pkg -> {
            if ("com.rm.pres".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
            }
            if ("com.rm.amb".equals(pkg)) {
                return null;
            }
            return new AppStateReader.PublicQueryResult(false, false, false, 0, false, false);
        }, true);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.unconfirmed = true;
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        coord.reconcileClearIntents(mixedReader, null, iconHide.load(), cleaner, 0);
        // 远端未确认 → 零清理，clearIntent 保留
        assertTrue(store.load().entries.containsKey("com.rm.miss"));
        assertTrue(store.load().entries.containsKey("com.rm.pres"));
        assertEquals(1, store.load().clearIntents.size());

        // 2) 远端确认已移出后：com.rm.miss 被清理，com.rm.pres 保留条目且同步 iconHidden=false
        iconHide.unconfirmed = false;
        iconHide.remote = new HiddenSet(Collections.emptySet());
        coord.reconcileClearIntents(mixedReader, null, iconHide.load(), cleaner, 0);
        ManagedStore.Snapshot after = store.load();
        assertFalse(after.entries.containsKey("com.rm.miss"));
        assertTrue(after.entries.containsKey("com.rm.pres"));
        assertFalse(after.entries.get("com.rm.pres").iconHidden);
        assertEquals(0, after.clearIntents.size());
    }

    @Test
    public void c1CrashAfterRemoteSaveBeforeLocalCommitRotatesTokenOnReAddForExecuteAndRemoveAll() throws Exception {
        // C1：execute 与 removeAll 各一例：远端成功后、本地提交前退出 → 重建 → 先重加 → 得新令牌、旧令牌只能无特权直开
        for (boolean useRemoveAll : new boolean[] { false, true }) {
            File storeFile = new File(tmp.getRoot(), "managed_c1_crash_" + useRemoveAll + ".json");
            ManagedStore store = new ManagedStore(storeFile);
            com.hai.helium.FakeSharedPreferences prefs = new com.hai.helium.FakeSharedPreferences();
            com.hai.helium.shortcut.ShortcutTokenManager tm = new com.hai.helium.shortcut.ShortcutTokenManager(store, prefs);
            String oldToken = tm.ensureToken("com.c1stash");
            store.commit(store.load().toBuilder()
                    .putEntry(ManagedEntry.implicitHidden("com.c1stash"))
                    .buildForCommit());

            FakeIconHide iconHide = new FakeIconHide() {
                @Override
                public ConfigStore.SaveResult save(HiddenSet hidden) {
                    ConfigStore.SaveResult r = super.save(hidden);
                    // 远端成功后，模拟本地提交前崩溃（抛出 IOException 阻止本地提交）
                    store.setCrashHook((t, f) -> {
                        throw new java.io.IOException("crash after remote save");
                    });
                    return r;
                }
            };
            iconHide.remote = new HiddenSet(Collections.singletonList("com.c1stash"));
            QuarantineTracker q = new QuarantineTracker();
            OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
            AppStateReader reader = new AppStateReader(
                    pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
            FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
            ActionOrchestrator orch = new ActionOrchestrator(
                    coord, iconHide, engine, reader, new MissingEntryCleaner(store, null, null), tm::retireToken);

            if (!useRemoveAll) {
                TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                        new TransitionPlanner.AppChange("com.c1stash", true, false, null,
                                false, false, false, false, false, ManagedEntry.implicitHidden("com.c1stash"))));
                orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                        ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
            } else {
                ManagedView view = ManagedView.build(iconHide.remote, store.load(), Collections.emptySet());
                orch.removeAll(view, 0, null);
            }

            // 模拟进程重启并先重新加入 com.c1stash
            ManagedStore restartedStore = new ManagedStore(storeFile);
            assertEquals(1, restartedStore.load().saveIntents.size());
            com.hai.helium.shortcut.ShortcutTokenManager restartedTm =
                    new com.hai.helium.shortcut.ShortcutTokenManager(restartedStore, prefs);
            OperationCoordinator restartedCoord = new OperationCoordinator(restartedStore, new QuarantineTracker(), () -> 2000L);
            FreezeEngine restartedEngine = new FreezeEngine(restartedCoord, reader, new QuarantineTracker(), () -> 2000L);
            ActionOrchestrator restartedOrch = new ActionOrchestrator(
                    restartedCoord, iconHide, restartedEngine, reader,
                    new MissingEntryCleaner(restartedStore, null, null), restartedTm::retireToken);

            TransitionPlanner.Plan reAddPlan = TransitionPlanner.plan(Collections.singletonList(
                    new TransitionPlanner.AppChange("com.c1stash", false, false, null,
                            true, false, false, false, false, null)));
            restartedOrch.execute(reAddPlan, 0, FreezeMethod.DISABLE, false,
                    ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

            ManagedStore.Snapshot afterReAdd = restartedStore.load();
            assertTrue(afterReAdd.saveIntents.isEmpty());
            String newToken = restartedTm.ensureToken("com.c1stash");
            assertFalse(oldToken.equals(newToken));
            ManagedView reAddView = ManagedView.build(iconHide.remote, afterReAdd, Collections.emptySet());
            assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                    restartedTm.verify(reAddView, afterReAdd, "com.c1stash", 0, oldToken, true));
            assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                    restartedTm.verify(reAddView, afterReAdd, "com.c1stash", 0, newToken, true));
        }
    }

    @Test
    public void e3aCrashWindowsLegacyEmptyGuardAndUnresolvedSkip() throws Exception {
        // E3a ①：持久化后、写远端前退出重建 → 重试成功且无残留意图
        File f1 = new File(tmp.getRoot(), "managed_e3a_1.json");
        ManagedStore s1 = new ManagedStore(f1);
        s1.commit(s1.load().toBuilder().putEntry(ManagedEntry.implicitHidden("com.e3a1")).buildForCommit());
        FakeIconHide ih1 = new FakeIconHide() {
            @Override
            public ConfigStore.SaveResult save(HiddenSet hidden) {
                throw new RuntimeException("crash before remote write");
            }
        };
        ih1.remote = new HiddenSet(Collections.singletonList("com.e3a1"));
        AppStateReader missReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);
        OperationCoordinator c1 = new OperationCoordinator(s1, new QuarantineTracker(), () -> 1000L);
        ActionOrchestrator o1 = new ActionOrchestrator(
                c1, ih1, new FreezeEngine(c1, missReader, new QuarantineTracker(), () -> 1000L),
                missReader, new MissingEntryCleaner(s1, null, null));
        try {
            o1.execute(TransitionPlanner.plan(Collections.singletonList(
                    new TransitionPlanner.AppChange("com.e3a1", true, false, null,
                            false, false, false, true, true, null))),
                    0, FreezeMethod.DISABLE, false,
                    ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
        } catch (RuntimeException expected) {
        }
        assertEquals(1, s1.load().clearIntents.size());
        assertEquals(1, s1.load().saveIntents.size());

        // 重建后重试成功，无残留意图（含 saveIntents 与 clearIntents）
        ManagedStore s1b = new ManagedStore(f1);
        FakeIconHide ih1b = new FakeIconHide();
        ih1b.remote = new HiddenSet(Collections.singletonList("com.e3a1"));
        OperationCoordinator c1b = new OperationCoordinator(s1b, new QuarantineTracker(), () -> 2000L);
        c1b.reconcileClearIntents(missReader, null, ih1b.load(), new MissingEntryCleaner(s1b, null, null), 0);
        ActionOrchestrator o1b = new ActionOrchestrator(
                c1b, ih1b, new FreezeEngine(c1b, missReader, new QuarantineTracker(), () -> 2000L),
                missReader, new MissingEntryCleaner(s1b, null, null));
        ManagedView v1b = ManagedView.build(ih1b.remote, s1b.load(), Collections.singleton("com.e3a1"));
        o1b.removeAll(v1b, 0, null);
        assertTrue(s1b.load().clearIntents.isEmpty());
        assertTrue(s1b.load().saveIntents.isEmpty());
        assertFalse(s1b.load().entries.containsKey("com.e3a1"));

        // E3a ② + E1：远端已成功但阶段未记账(PLANNED) → 远端未知时零写零清两份保留；远端已不含目标时推进并清理两份，不残留 PLANNED saveIntent
        ManagedStore s2 = new ManagedStore(new File(tmp.getRoot(), "managed_e3a_2.json"));
        s2.commit(s2.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.e3a2"))
                .replaceClearIntents(Collections.singletonList(new ManagedStore.ClearIntentRecord(
                        "ci-2", Collections.singletonList("com.e3a2"), "PLANNED", 1000L,
                        Collections.singletonList("com.e3a2"), Collections.singletonList("com.e3a2"), "sv-2")))
                .replaceSaveIntents(Collections.singletonList(new ManagedStore.SaveIntentRecord(
                        "sv-2", "STEP3_CLEAR", Collections.emptyList(), Collections.singletonList("com.e3a2"),
                        Collections.singletonList("com.e3a2"), "PLANNED", 1000L)))
                .buildForCommit());
        OperationCoordinator c2 = new OperationCoordinator(s2, new QuarantineTracker(), () -> 2000L);
        FakeIconHide ih2 = new FakeIconHide();
        ih2.unconfirmed = true;
        c2.reconcileClearIntents(missReader, null, ih2.load(), new MissingEntryCleaner(s2, null, null), 0);
        assertEquals(1, s2.load().clearIntents.size());
        assertEquals(1, s2.load().saveIntents.size());
        assertTrue(s2.load().entries.containsKey("com.e3a2"));

        ih2.unconfirmed = false;
        ih2.remote = new HiddenSet(Collections.emptySet());
        c2.reconcileClearIntents(missReader, null, ih2.load(), new MissingEntryCleaner(s2, null, null), 0);
        assertTrue(s2.load().clearIntents.isEmpty());
        assertTrue(s2.load().saveIntents.isEmpty());
        assertFalse(s2.load().entries.containsKey("com.e3a2"));

        // E2a：saveIntentId 与 removeFromHidden 皆空的旧 HIDDENSET_DONE 记录视为未确认，保留不清
        ManagedStore sLegacy = new ManagedStore(new File(tmp.getRoot(), "managed_e2a.json"));
        sLegacy.commit(sLegacy.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.legacy.miss"))
                .replaceClearIntents(Collections.singletonList(new ManagedStore.ClearIntentRecord(
                        "ci-leg", Collections.singletonList("com.legacy.miss"), "HIDDENSET_DONE", 1000L,
                        Collections.emptyList(), Collections.emptyList(), null)))
                .buildForCommit());
        OperationCoordinator cLeg = new OperationCoordinator(sLegacy, new QuarantineTracker(), () -> 2000L);
        cLeg.reconcileClearIntents(missReader, null, ih2.load(), new MissingEntryCleaner(sLegacy, null, null), 0);
        assertEquals(1, sLegacy.load().clearIntents.size());
        assertTrue(sLegacy.load().entries.containsKey("com.legacy.miss"));

        // E2b：清理循环遇到 unresolvedIntentPackages 时整个跳过该包
        ManagedStore sUnres = new ManagedStore(new File(tmp.getRoot(), "managed_e2b.json"));
        sUnres.commit(sUnres.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.unres"))
                .replaceIntents(Collections.singletonList(new ManagedStore.IntentRecord(
                        "op-unres", null, null, "APPLY", "com.unres", 0, "DISABLE_USER",
                        null, FreezeMethod.DISABLE, "NORMAL", com.hai.helium.managed.ChannelId.ROOT,
                        null, 1000L, 11000L, ManagedStore.IntentPhase.ISSUED)))
                .replaceClearIntents(Collections.singletonList(new ManagedStore.ClearIntentRecord(
                        "ci-unres", Collections.singletonList("com.unres"), "HIDDENSET_DONE", 1000L,
                        Collections.singletonList("com.unres"), Collections.singletonList("com.unres"), "sv-unres")))
                .buildForCommit());
        OperationCoordinator cUnres = new OperationCoordinator(sUnres, new QuarantineTracker(), () -> 2000L);
        cUnres.reconcileClearIntents(missReader, null, ih2.load(), new MissingEntryCleaner(sUnres, null, null), 0);
        assertTrue(sUnres.load().entries.containsKey("com.unres"));
        assertEquals(1, sUnres.load().clearIntents.size());
    }

    @Test
    public void c1AndE1MixedBatchPersistFailureStillFrozenAndRealCrashSnapshotsAcrossBothEntrypoints() throws Exception {
        // C1 #1/#2 + E1：同批混合（普通移出 com.a + 缺失清除 com.b + 仅关收纳仍冻结 com.keepFrozen）
        for (boolean useRemoveAll : new boolean[] { false, true }) {
            // (a) 写前持久化 saveIntent/clearIntent 失败 → 零远端写入
            ManagedStore failStore = new ManagedStore(new File(tmp.getRoot(), "managed_c1_fail_" + useRemoveAll + ".json"));
            com.hai.helium.FakeSharedPreferences failPrefs = new com.hai.helium.FakeSharedPreferences();
            com.hai.helium.shortcut.ShortcutTokenManager failTm =
                    new com.hai.helium.shortcut.ShortcutTokenManager(failStore, failPrefs);
            failStore.commit(failStore.load().toBuilder()
                    .putEntry(ManagedEntry.implicitHidden("com.a"))
                    .buildForCommit());
            failStore.setCrashHook((t, f) -> {
                throw new java.io.IOException("pre-save persist failure");
            });
            FakeIconHide failIh = new FakeIconHide();
            failIh.remote = new HiddenSet(Collections.singletonList("com.a"));
            AppStateReader okReader = new AppStateReader(
                    pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
            OperationCoordinator failCoord = new OperationCoordinator(failStore, new QuarantineTracker(), () -> 1000L);
            ActionOrchestrator failOrch = new ActionOrchestrator(
                    failCoord, failIh, new FreezeEngine(failCoord, okReader, new QuarantineTracker(), () -> 1000L),
                    okReader, new MissingEntryCleaner(failStore, null, null), failTm::retireToken);
            if (!useRemoveAll) {
                failOrch.execute(TransitionPlanner.plan(Collections.singletonList(
                        new TransitionPlanner.AppChange("com.a", true, false, null,
                                false, false, false, false, false, ManagedEntry.implicitHidden("com.a")))),
                        0, FreezeMethod.DISABLE, false,
                        ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
            } else {
                ManagedView v = ManagedView.build(failIh.remote, failStore.load(), Collections.emptySet());
                failOrch.removeAll(v, 0, null);
            }
            assertEquals(0, failIh.saveCount);

            // (b) 混合批：远端写成功后、本地提交前崩溃（来自真实 execute 与 removeAll）
            File crashFile = new File(tmp.getRoot(), "managed_c1_mix_" + useRemoveAll + ".json");
            ManagedStore store = new ManagedStore(crashFile);
            com.hai.helium.FakeSharedPreferences prefs = new com.hai.helium.FakeSharedPreferences();
            com.hai.helium.shortcut.ShortcutTokenManager tm =
                    new com.hai.helium.shortcut.ShortcutTokenManager(store, prefs);
            String oldTokA = tm.ensureToken("com.a");
            String oldTokKeep = tm.ensureToken("com.keepFrozen");
            store.commit(store.load().toBuilder()
                    .putEntry(ManagedEntry.implicitHidden("com.a"))
                    .putEntry(ManagedEntry.implicitHidden("com.b.miss"))
                    .putEntry(ManagedEntry.builder("com.keepFrozen")
                            .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN)
                            .iconHidden(true).origEnabledRaw(0).build())
                    .buildForCommit());

            FakeIconHide ih = new FakeIconHide() {
                @Override
                public ConfigStore.SaveResult save(HiddenSet hidden) {
                    ConfigStore.SaveResult r = super.save(hidden);
                    store.setCrashHook((t, f) -> {
                        throw new java.io.IOException("crash after remote save");
                    });
                    return r;
                }
            };
            ih.remote = new HiddenSet(Arrays.asList("com.a", "com.b.miss", "com.keepFrozen"));
            AppStateReader mixReader = new AppStateReader(pkg -> {
                if ("com.b.miss".equals(pkg)) {
                    return new AppStateReader.PublicQueryResult(false, false, false, 0, false, false);
                }
                return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
            }, true);
            OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
            ActionOrchestrator orch = new ActionOrchestrator(
                    coord, ih, new FreezeEngine(coord, mixReader, new QuarantineTracker(), () -> 1000L),
                    mixReader, new MissingEntryCleaner(store, null, null), tm::retireToken);
            if (!useRemoveAll) {
                TransitionPlanner.Plan mixPlan = TransitionPlanner.plan(Arrays.asList(
                        new TransitionPlanner.AppChange("com.a", true, false, null,
                                false, false, false, false, false, ManagedEntry.implicitHidden("com.a")),
                        new TransitionPlanner.AppChange("com.b.miss", true, false, null,
                                false, false, false, true, true, ManagedEntry.implicitHidden("com.b.miss")),
                        new TransitionPlanner.AppChange("com.keepFrozen", true, true, FreezeMethod.DISABLE,
                                false, true, false, false, false,
                                store.load().entries.get("com.keepFrozen"))));
                orch.execute(mixPlan, 0, FreezeMethod.DISABLE, false,
                        ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
            } else {
                // removeAll 下先测 mixed (com.a + com.b.miss)
                store.update(s -> s.toBuilder().removeEntry("com.keepFrozen").buildForCommit());
                ih.remote = new HiddenSet(Arrays.asList("com.a", "com.b.miss"));
                ManagedView v = ManagedView.build(ih.remote, store.load(), Collections.singleton("com.b.miss"));
                orch.removeAll(v, 0, null);
            }

            // 验证崩溃快照：saveIntent 同时覆盖 com.a 与 com.b.miss 的移出增量，且 com.a 在 retirePackages 中，com.keepFrozen 不在 retirePackages 中
            ManagedStore reloaded = new ManagedStore(crashFile);
            ManagedStore.Snapshot snap = reloaded.load();
            assertEquals(1, snap.saveIntents.size());
            assertTrue(snap.saveIntents.get(0).removePackages.contains("com.a"));
            assertTrue(snap.saveIntents.get(0).removePackages.contains("com.b.miss"));
            assertTrue(snap.saveIntents.get(0).retirePackages.contains("com.a"));
            assertFalse(snap.saveIntents.get(0).retirePackages.contains("com.keepFrozen"));

            // E1：远端未知时零写零清，两份记录保留
            ih.unconfirmed = true;
            OperationCoordinator recCoord = new OperationCoordinator(reloaded, new QuarantineTracker(), () -> 2000L);
            recCoord.reconcileClearIntents(mixReader, null, ih.load(), new MissingEntryCleaner(reloaded, null, null), 0);
            recCoord.reconcileSaveIntents(ih.load(), null, 0);
            assertEquals(1, reloaded.load().clearIntents.size());
            assertEquals(1, reloaded.load().saveIntents.size());

            // E1 反例：即使 com.b.miss 不在远端，只要 com.a 仍在远端，不得删两份记录
            ih.unconfirmed = false;
            ih.remote = new HiddenSet(Collections.singletonList("com.a"));
            recCoord.reconcileClearIntents(mixReader, null, ih.load(), new MissingEntryCleaner(reloaded, null, null), 0);
            assertEquals(1, reloaded.load().clearIntents.size());
            assertEquals(1, reloaded.load().saveIntents.size());

            // 远端确认两者均已移出后，再先重新加入 com.a：com.a 签发新令牌且旧令牌只直开；com.keepFrozen 仍保留；两份记录清理
            ih.remote = new HiddenSet(Collections.emptySet());
            com.hai.helium.shortcut.ShortcutTokenManager recTm =
                    new com.hai.helium.shortcut.ShortcutTokenManager(reloaded, prefs);
            ActionOrchestrator recOrch = new ActionOrchestrator(
                    recCoord, ih, new FreezeEngine(recCoord, mixReader, new QuarantineTracker(), () -> 2000L),
                    mixReader, new MissingEntryCleaner(reloaded, null, null), recTm::retireToken);
            recOrch.execute(TransitionPlanner.plan(Collections.singletonList(
                    new TransitionPlanner.AppChange("com.a", false, false, null,
                            true, false, false, false, false, null))),
                    0, FreezeMethod.DISABLE, false,
                    ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
            ManagedStore.Snapshot finalSnap = reloaded.load();
            assertTrue(finalSnap.clearIntents.isEmpty());
            assertTrue(finalSnap.saveIntents.isEmpty());
            assertFalse(finalSnap.entries.containsKey("com.b.miss"));
            if (!useRemoveAll) {
                assertTrue(finalSnap.entries.containsKey("com.keepFrozen"));
                assertEquals(Integer.valueOf(0), finalSnap.entries.get("com.keepFrozen").origEnabledRaw);
                assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                        recTm.verify(ManagedView.build(ih.remote, finalSnap, Collections.emptySet()),
                                finalSnap, "com.keepFrozen", 0, oldTokKeep, true));
            }
            String newTokA = recTm.ensureToken("com.a");
            assertFalse(oldTokA.equals(newTokA));
            assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                    recTm.verify(ManagedView.build(ih.remote, finalSnap, Collections.emptySet()),
                            finalSnap, "com.a", 0, oldTokA, true));
        }
    }

    @Test
    public void e3aRemoveAllOldMissingReinstalledToPresentAndAmbiguousKeepsStash() throws Exception {
        // E3a ③：真实调用 removeAll，旧 missing 项中 com.pres 重装转为 PRESENT、com.amb 判为 AMBIGUOUS 均保留条目与收纳
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_e3a_removeall.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.pres"))
                .putEntry(ManagedEntry.implicitHidden("com.amb"))
                .putEntry(ManagedEntry.implicitHidden("com.gone"))
                .buildForCommit());
        FakeIconHide ih = new FakeIconHide();
        ih.remote = new HiddenSet(Arrays.asList("com.pres", "com.amb", "com.gone"));
        AppStateReader reader = new AppStateReader(pkg -> {
            if ("com.pres".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
            }
            if ("com.amb".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(false, false, false, 0, false, true);
            }
            return new AppStateReader.PublicQueryResult(false, false, false, 0, false, false);
        }, true);
        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(
                coord, ih, new FreezeEngine(coord, reader, new QuarantineTracker(), () -> 1000L),
                reader, new MissingEntryCleaner(store, null, null));

        ManagedView view = ManagedView.build(
                ih.remote, store.load(), new java.util.HashSet<>(Arrays.asList("com.pres", "com.amb", "com.gone")));
        orch.removeAll(view, 0, null);

        ManagedStore.Snapshot after = store.load();
        assertFalse(after.entries.containsKey("com.gone"));
        assertTrue(after.entries.containsKey("com.pres"));
        assertTrue(after.entries.get("com.pres").iconHidden);
        assertTrue(after.entries.containsKey("com.amb"));
        assertTrue(after.entries.get("com.amb").iconHidden);
        assertTrue(ih.remote.contains("com.pres"));
        assertTrue(ih.remote.contains("com.amb"));
        assertFalse(ih.remote.contains("com.gone"));
    }

    @Test
    public void c1MixedBatchWhenMissingTurnsAmbiguousStillRetiresRemovedPackageOnReAdd() throws Exception {
        // C1 ①：混合批（com.a 普通移出 + com.b.miss 缺失清除），远端写成功后本地提交前退出；
        // 重建后远端确认均已移出，但 com.b.miss 复读变为 AMBIGUOUS，接着直接重加 com.a → com.a 旧令牌必须被拒绝并签发新令牌
        File crashFile = new File(tmp.getRoot(), "managed_c1_ambig.json");
        ManagedStore store = new ManagedStore(crashFile);
        com.hai.helium.FakeSharedPreferences prefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm =
                new com.hai.helium.shortcut.ShortcutTokenManager(store, prefs);
        String oldTokA = tm.ensureToken("com.a");
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.a"))
                .putEntry(ManagedEntry.implicitHidden("com.b.miss"))
                .buildForCommit());

        FakeIconHide ih = new FakeIconHide() {
            @Override
            public ConfigStore.SaveResult save(HiddenSet hidden) {
                ConfigStore.SaveResult r = super.save(hidden);
                store.setCrashHook((t, f) -> {
                    throw new java.io.IOException("crash after remote save");
                });
                return r;
            }
        };
        ih.remote = new HiddenSet(Arrays.asList("com.a", "com.b.miss"));
        AppStateReader crashReader = new AppStateReader(pkg -> {
            if ("com.b.miss".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(false, false, false, 0, false, false);
            }
            return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
        }, true);
        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(
                coord, ih, new FreezeEngine(coord, crashReader, new QuarantineTracker(), () -> 1000L),
                crashReader, new MissingEntryCleaner(store, null, null), tm::retireToken);
        orch.execute(TransitionPlanner.plan(Arrays.asList(
                new TransitionPlanner.AppChange("com.a", true, false, null,
                        false, false, false, false, false, ManagedEntry.implicitHidden("com.a")),
                new TransitionPlanner.AppChange("com.b.miss", true, false, null,
                        false, false, false, true, true, ManagedEntry.implicitHidden("com.b.miss")))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        // 重建：远端确认已空，但 com.b.miss 复读为 AMBIGUOUS；直接重加 com.a
        ManagedStore reloaded = new ManagedStore(crashFile);
        AppStateReader ambigReader = new AppStateReader(pkg -> {
            if ("com.b.miss".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(false, false, false, 0, false, true);
            }
            return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
        }, true);
        com.hai.helium.shortcut.ShortcutTokenManager recTm =
                new com.hai.helium.shortcut.ShortcutTokenManager(reloaded, prefs);
        OperationCoordinator recCoord = new OperationCoordinator(reloaded, new QuarantineTracker(), () -> 2000L);
        ActionOrchestrator recOrch = new ActionOrchestrator(
                recCoord, ih, new FreezeEngine(recCoord, ambigReader, new QuarantineTracker(), () -> 2000L),
                ambigReader, new MissingEntryCleaner(reloaded, null, null), recTm::retireToken);
        recOrch.execute(TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", false, false, null,
                        true, false, false, false, false, null))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        ManagedStore.Snapshot after = reloaded.load();
        // com.b.miss 仍留 HIDDENSET_DONE，但 com.a 已被独立撤销并签发新令牌
        assertEquals(1, after.clearIntents.size());
        assertEquals("HIDDENSET_DONE", after.clearIntents.get(0).phase);
        String newTokA = recTm.ensureToken("com.a");
        assertFalse(oldTokA.equals(newTokA));
        ManagedView reAddView = ManagedView.build(ih.remote, after, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                recTm.verify(reAddView, after, "com.a", 0, oldTokA, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                recTm.verify(reAddView, after, "com.a", 0, newTokA, true));
    }

    @Test
    public void c1ExecuteSaveSucceededWithUnconfirmedReloadRetainsSaveIntentAndRotatesOnReAdd() throws Exception {
        // C1 ②：execute 普通移出 A，save 成功但紧接着 load 未确认 → 保留 saveIntent 直到对账完成，重加拒绝旧令牌并签发新令牌
        File storeFile = new File(tmp.getRoot(), "managed_c1_unconf.json");
        ManagedStore store = new ManagedStore(storeFile);
        com.hai.helium.FakeSharedPreferences prefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm =
                new com.hai.helium.shortcut.ShortcutTokenManager(store, prefs);
        String oldTok = tm.ensureToken("com.a");
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.a"))
                .buildForCommit());

        FakeIconHide ih = new FakeIconHide() {
            @Override
            public ConfigStore.SaveResult save(HiddenSet hidden) {
                ConfigStore.SaveResult r = super.save(hidden);
                this.unconfirmed = true; // save 成功后，紧接着 load 未确认
                return r;
            }
        };
        ih.remote = new HiddenSet(Collections.singletonList("com.a"));
        AppStateReader okReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(
                coord, ih, new FreezeEngine(coord, okReader, new QuarantineTracker(), () -> 1000L),
                okReader, new MissingEntryCleaner(store, null, null), tm::retireToken);
        orch.execute(TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", true, false, null,
                        false, false, false, false, false, ManagedEntry.implicitHidden("com.a")))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        // 读回未确认时，saveIntent 必须保留在磁盘上
        ManagedStore reloaded = new ManagedStore(storeFile);
        assertEquals(1, reloaded.load().saveIntents.size());

        // 后续远端恢复确认并重加 com.a → 完成对账清理 saveIntent，旧令牌被拒绝并签发新令牌
        ih.unconfirmed = false;
        com.hai.helium.shortcut.ShortcutTokenManager recTm =
                new com.hai.helium.shortcut.ShortcutTokenManager(reloaded, prefs);
        OperationCoordinator recCoord = new OperationCoordinator(reloaded, new QuarantineTracker(), () -> 2000L);
        ActionOrchestrator recOrch = new ActionOrchestrator(
                recCoord, ih, new FreezeEngine(recCoord, okReader, new QuarantineTracker(), () -> 2000L),
                okReader, new MissingEntryCleaner(reloaded, null, null), recTm::retireToken);
        recOrch.execute(TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", false, false, null,
                        true, false, false, false, false, null))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        ManagedStore.Snapshot after = reloaded.load();
        assertTrue(after.saveIntents.isEmpty());
        String newTok = recTm.ensureToken("com.a");
        assertFalse(oldTok.equals(newTok));
        ManagedView reAddView = ManagedView.build(ih.remote, after, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                recTm.verify(reAddView, after, "com.a", 0, oldTok, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                recTm.verify(reAddView, after, "com.a", 0, newTok, true));
    }

    @Test
    public void c1ReAddBlockedWhenReconcileSaveIntentPersistFailsThenRotatesAfterRecovery() throws Exception {
        // C1 三轮反例：
        // 1) 普通移出 A，save 成功但读回未确认 → saveIntent 落盘，旧 token 仍在
        File storeFile = new File(tmp.getRoot(), "managed_c1_reconcile_fail.json");
        ManagedStore store = new ManagedStore(storeFile);
        com.hai.helium.FakeSharedPreferences prefs = new com.hai.helium.FakeSharedPreferences();
        com.hai.helium.shortcut.ShortcutTokenManager tm =
                new com.hai.helium.shortcut.ShortcutTokenManager(store, prefs);
        String oldTok = tm.ensureToken("com.a");
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.a"))
                .buildForCommit());

        FakeIconHide ih = new FakeIconHide() {
            @Override
            public ConfigStore.SaveResult save(HiddenSet hidden) {
                ConfigStore.SaveResult r = super.save(hidden);
                this.unconfirmed = true;
                return r;
            }
        };
        ih.remote = new HiddenSet(Collections.singletonList("com.a"));
        AppStateReader okReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(
                coord, ih, new FreezeEngine(coord, okReader, new QuarantineTracker(), () -> 1000L),
                okReader, new MissingEntryCleaner(store, null, null), tm::retireToken);
        orch.execute(TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", true, false, null,
                        false, false, false, false, false, ManagedEntry.implicitHidden("com.a")))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
        assertEquals(1, store.load().saveIntents.size());
        assertFalse(ih.remote.contains("com.a"));

        // 2) 远端恢复确认已不含 A，重建并在本次重加期间让 reconcileSaveIntents 落盘抛 IOException
        ih.unconfirmed = false;
        ManagedStore restarted = new ManagedStore(storeFile);
        java.util.concurrent.atomic.AtomicBoolean allowStoreCommit = new java.util.concurrent.atomic.AtomicBoolean(false);
        restarted.setCrashHook((t, f) -> {
            if (!allowStoreCommit.get()) {
                throw new java.io.IOException("simulated transient commit failure in reconcileSaveIntents");
            }
        });
        com.hai.helium.shortcut.ShortcutTokenManager recTm =
                new com.hai.helium.shortcut.ShortcutTokenManager(restarted, prefs);
        OperationCoordinator recCoord = new OperationCoordinator(restarted, new QuarantineTracker(), () -> 2000L);
        ActionOrchestrator recOrch = new ActionOrchestrator(
                recCoord, ih, new FreezeEngine(recCoord, okReader, new QuarantineTracker(), () -> 2000L),
                okReader, new MissingEntryCleaner(restarted, null, null), recTm::retireToken);

        ActionOrchestrator.BatchResult blockedRes = recOrch.execute(TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", false, false, null,
                        true, false, false, false, false, null))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        // 断言：A 不得在撤销证据落盘前被重新收纳；saveIntent 仍在；旧 token 不得成为 VALID_ACTIVE
        assertFalse(ih.remote.contains("com.a"));
        assertEquals(1, restarted.load().saveIntents.size());
        assertEquals(ActionStatus.UNKNOWN, blockedRes.appOutcomes.get("com.a").step2Result.status);
        ManagedStore.Snapshot afterBlocked = restarted.load();
        ManagedView blockedView = ManagedView.build(ih.remote, afterBlocked, Collections.emptySet());
        assertFalse(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE
                == recTm.verify(blockedView, afterBlocked, "com.a", 0, oldTok, true));

        // 3) 落盘恢复后再次重加 A → 对账完成撤销，签发新 token，旧 token 仅能无特权直开
        allowStoreCommit.set(true);
        recOrch.execute(TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", false, false, null,
                        true, false, false, false, false, null))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);

        ManagedStore.Snapshot afterRecover = restarted.load();
        assertTrue(afterRecover.saveIntents.isEmpty());
        assertTrue(ih.remote.contains("com.a"));
        String newTok = recTm.ensureToken("com.a");
        assertFalse(oldTok.equals(newTok));
        ManagedView recView = ManagedView.build(ih.remote, afterRecover, Collections.emptySet());
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                recTm.verify(recView, afterRecover, "com.a", 0, oldTok, true));
        assertEquals(com.hai.helium.shortcut.ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                recTm.verify(recView, afterRecover, "com.a", 0, newTok, true));
    }
}
