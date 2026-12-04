package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.IconHideStrategy;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class SingleRemoveWithoutStaleUndoTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static class FakeIconHide implements IconHideStrategy {
        HiddenSet remote = new HiddenSet();

        @Override public Status status() { return Status.AVAILABLE; }
        @Override public boolean dependsOnLsposed() { return true; }

        @Override
        public ConfigStore.Snapshot load() {
            try {
                Constructor<ConfigStore.Snapshot> c = ConfigStore.Snapshot.class.getDeclaredConstructor(
                        HiddenSet.class, boolean.class, boolean.class, boolean.class);
                c.setAccessible(true);
                return c.newInstance(new HiddenSet(remote.snapshot()), true, false, false);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public ConfigStore.SaveResult save(HiddenSet hidden) {
            remote = new HiddenSet(hidden.snapshot());
            try {
                Constructor<ConfigStore.SaveResult> c = ConfigStore.SaveResult.class.getDeclaredConstructor(
                        ConfigStore.SaveStatus.class, String.class);
                c.setAccessible(true);
                return c.newInstance(ConfigStore.SaveStatus.SUCCESS, null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Test
    public void reproducesLabSuspendThenUnsuspendThenSingleRemoveWithGlobalDisableDoesNotSendSecondUndo() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.c"));

        AtomicInteger enabledSetting = new AtomicInteger(0);
        boolean[] suspended = {false};
        List<Operation> undoOps = new ArrayList<>();

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, enabledSetting.get(), suspended[0], false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, enabledSetting.get(), suspended[0],
                                suspended[0] ? "com.hai.helium" : null, "PARSED"),
                        0);
            }
            if (op.kind == Operation.Kind.APPLY && op.method == FreezeMethod.SUSPEND) {
                suspended[0] = true;
            } else if (op.kind == Operation.Kind.UNDO) {
                undoOps.add(op);
                if (op.method == FreezeMethod.SUSPEND) {
                    suspended[0] = false;
                } else if (op.method == FreezeMethod.DISABLE) {
                    enabledSetting.set(op.origEnabledRaw != null ? op.origEnabledRaw : 1);
                }
            }
            return ExecResult.ok();
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);

        // 1. Lab APPLY SUSPEND
        ActionResult applyRes = engine.apply("com.c", 0, FreezeMethod.SUSPEND, false, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec,
                ManagedEntry.builder("com.c").iconHidden(true).build());
        assertTrue(applyRes.isSuccess());

        // 2. Lab UNDO SUSPEND (markAsHeliumThawed=true -> frozen=true, THAWED, frozenBy=null, origEnabledRaw=null)
        ManagedEntry afterApply = store.load().entries.get("com.c");
        ActionResult undoRes = engine.undo("com.c", 0, FreezeMethod.SUSPEND, afterApply, exec, true);
        assertTrue(undoRes.isSuccess());
        assertEquals(1, undoOps.size());
        assertEquals(FreezeMethod.SUSPEND, undoOps.get(0).method);

        // Seed pending[] as well to verify pending[] is cleared on removal
        store.commit(store.load().toBuilder()
                .replacePending(Collections.singletonList(new ManagedStore.PendingRecord("com.c", 1000L, "LAUNCH", 0, null)))
                .buildForCommit());

        // 3. Single remove from ManageScreen while globalMethod is DISABLE
        ManagedEntry thawedEntry = store.load().entries.get("com.c");
        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.c", true, true, thawedEntry.frozenBy, false, false, false, false, true, thawedEntry)));
        assertTrue("Already thawed entry must not schedule system undo", plan.step2UndoFreeze.isEmpty());

        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);
        ActionOrchestrator.BatchResult batch = orch.execute(
                plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertTrue(batch.appOutcomes.get("com.c").step2Result.isSuccess());
        assertEquals("Must NOT send a second system undo", 1, undoOps.size());
        assertEquals("enabled must remain 0", 0, enabledSetting.get());
        assertNull(store.load().entries.get("com.c"));
        assertTrue(store.load().pending.isEmpty());
        assertFalse(iconHide.remote.contains("com.c"));
    }

    @Test
    public void productPathTemporaryThawThenSingleRemoveSendsNoSystemUndo() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry thawed = ManagedEntry.builder("com.prod")
                .iconHidden(false)
                .frozen(true)
                .frozenBy(null)
                .applied(AppliedState.THAWED)
                .thawed(true)
                .build();
        store.commit(store.load().toBuilder()
                .putEntry(thawed)
                .replacePending(Collections.singletonList(new ManagedStore.PendingRecord("com.prod", 100L, "LAUNCH", 0, null)))
                .buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        AtomicInteger undoCalls = new AtomicInteger(0);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.prod", false, true, null, false, false, false, false, true, thawed)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(0, undoCalls.get());
        assertNull(store.load().entries.get("com.prod"));
        assertTrue(store.load().pending.isEmpty());
    }

    @Test
    public void stillFrozenSuspendSingleRemoveExecutesOnlyUnsuspendAndDisableRestoresOrigEnabled() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry susEntry = ManagedEntry.builder("com.sus")
                .frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.FROZEN).build();
        ManagedEntry dis0 = ManagedEntry.builder("com.dis0")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).origEnabledRaw(0).build();
        ManagedEntry dis1 = ManagedEntry.builder("com.dis1")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).origEnabledRaw(1).build();
        store.commit(store.load().toBuilder()
                .putEntry(susEntry).putEntry(dis0).putEntry(dis1).buildForCommit());

        int[] dis0Enabled = {3};
        int[] dis1Enabled = {3};
        boolean[] susState = {true};
        List<Operation> undoOps = new ArrayList<>();

        AppStateReader reader = new AppStateReader(pkg -> {
            if ("com.sus".equals(pkg)) return new AppStateReader.PublicQueryResult(true, true, true, 0, susState[0], false);
            if ("com.dis0".equals(pkg)) return new AppStateReader.PublicQueryResult(true, true, true, dis0Enabled[0], false, false);
            return new AppStateReader.PublicQueryResult(true, true, true, dis1Enabled[0], false, false);
        }, true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                int en = "com.dis0".equals(op.pkg) ? dis0Enabled[0]
                        : ("com.dis1".equals(op.pkg) ? dis1Enabled[0] : 0);
                boolean s = "com.sus".equals(op.pkg) && susState[0];
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, en, s, s ? "com.hai.helium" : null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                undoOps.add(op);
                if ("com.sus".equals(op.pkg) && op.method == FreezeMethod.SUSPEND) {
                    susState[0] = false;
                } else if ("com.dis0".equals(op.pkg) && op.method == FreezeMethod.DISABLE) {
                    dis0Enabled[0] = op.origEnabledRaw;
                } else if ("com.dis1".equals(op.pkg) && op.method == FreezeMethod.DISABLE) {
                    dis1Enabled[0] = op.origEnabledRaw;
                }
            }
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, new FakeIconHide(), engine, reader, null);

        List<TransitionPlanner.AppChange> changes = new ArrayList<>();
        changes.add(new TransitionPlanner.AppChange("com.sus", false, true, FreezeMethod.SUSPEND, false, false, false, false, true, susEntry));
        changes.add(new TransitionPlanner.AppChange("com.dis0", false, true, FreezeMethod.DISABLE, false, false, false, false, true, dis0));
        changes.add(new TransitionPlanner.AppChange("com.dis1", false, true, FreezeMethod.DISABLE, false, false, false, false, true, dis1));

        orch.execute(TransitionPlanner.plan(changes), 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(3, undoOps.size());
        assertEquals(FreezeMethod.SUSPEND, undoOps.get(0).method);
        assertEquals(0, dis0Enabled[0]);
        assertEquals(1, dis1Enabled[0]);
        assertTrue(store.load().entries.isEmpty());
    }

    @Test
    public void unknownStateWithoutReliableMethodDoesNotGuessGlobalMethodAndMarksUnknown() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry unknownMethod = ManagedEntry.builder("com.mystery")
                .frozen(true)
                .frozenBy(null)
                .applied(AppliedState.FROZEN)
                .thawed(false)
                .build();
        store.commit(store.load().toBuilder().putEntry(unknownMethod).buildForCommit());

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, true), true);
        AtomicInteger undoCalls = new AtomicInteger(0);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, new FakeIconHide(), engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.mystery", false, true, null, false, false, false, false, true, unknownMethod)));
        ActionOrchestrator.BatchResult batch = orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(0, undoCalls.get());
        assertEquals(ActionStatus.UNKNOWN, batch.appOutcomes.get("com.mystery").step2Result.status);
        ManagedEntry after = store.load().entries.get("com.mystery");
        assertNotNull(after);
        assertEquals(AppliedState.UNKNOWN, after.applied);
    }

    @Test
    public void externallyThawedSingleRemoveAndRemoveAllSendZeroUndoWhenConfirmedThawed() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry ext = ManagedEntry.builder("com.ext")
                .iconHidden(true)
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .applied(AppliedState.EXTERNALLY_THAWED)
                .origEnabledRaw(0)
                .build();
        store.commit(store.load().toBuilder()
                .putEntry(ext)
                .replacePending(Collections.singletonList(new ManagedStore.PendingRecord("com.ext", 100L, "LAUNCH", 0, null)))
                .buildForCommit());

        AtomicInteger enabledSetting = new AtomicInteger(1); // externally set to 1
        AtomicInteger undoCalls = new AtomicInteger(0);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, enabledSetting.get(), false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, false, enabledSetting.get(), false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.ext"));
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        // Single remove: zero undo, enabled stays 1, pending & entry cleared
        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.ext", true, true, FreezeMethod.DISABLE, false, false, false, false, true, ext)));
        orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(0, undoCalls.get());
        assertEquals(1, enabledSetting.get());
        assertNull(store.load().entries.get("com.ext"));
        assertTrue(store.load().pending.isEmpty());
        assertFalse(iconHide.remote.contains("com.ext"));

        // removeAll on EXTERNALLY_THAWED: also zero undo and keeps enabled=1
        store.commit(store.load().toBuilder().putEntry(ext).buildForCommit());
        iconHide.remote = new HiddenSet(Collections.singletonList("com.ext"));
        com.hai.helium.managed.ManagedView view = com.hai.helium.managed.ManagedView.build(
                iconHide.remote, store.load(), Collections.emptySet());
        orch.removeAll(view, 0, exec);
        assertEquals(0, undoCalls.get());
        assertEquals(1, enabledSetting.get());
        assertNull(store.load().entries.get("com.ext"));
    }

    @Test
    public void noMethodWithMultiFlagsOrPublicOnlyEmptyDoesNotSendUndoAndMarksUnknown() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry multi = ManagedEntry.builder("com.multi")
                .frozen(true).frozenBy(null).applied(AppliedState.FROZEN).build();
        ManagedEntry pubOnly = ManagedEntry.builder("com.pubonly")
                .frozen(true).frozenBy(null).applied(AppliedState.FROZEN).build();
        store.commit(store.load().toBuilder().putEntry(multi).putEntry(pubOnly).buildForCommit());

        AtomicInteger undoCalls = new AtomicInteger(0);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE && "com.multi".equals(op.pkg)) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, true, 0, true, "com.other", "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, new FakeIconHide(), engine, reader, null);

        // Multi-flag without recorded frozenBy -> must NOT guess first flag, marks UNKNOWN
        orch.execute(TransitionPlanner.plan(Collections.singletonList(
                        new TransitionPlanner.AppChange("com.multi", false, true, null, false, false, false, false, true, multi))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);
        assertEquals(0, undoCalls.get());
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.multi").applied);

        // Public-only empty (executor == null) -> cannot prove HIDE/SUSPEND unfrozen, marks UNKNOWN
        orch.execute(TransitionPlanner.plan(Collections.singletonList(
                        new TransitionPlanner.AppChange("com.pubonly", false, true, null, false, false, false, false, true, pubOnly))),
                0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), null, null);
        assertEquals(0, undoCalls.get());
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.pubonly").applied);
    }

    @Test
    public void externallyRefrozenDisableOrThirdPartySuspendDoesNotUndoOrLoseEntry() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry extDis = ManagedEntry.builder("com.ext.dis2")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.EXTERNALLY_THAWED).origEnabledRaw(0).build();
        ManagedEntry extSus = ManagedEntry.builder("com.ext.sus3p")
                .frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.EXTERNALLY_THAWED).build();
        store.commit(store.load().toBuilder().putEntry(extDis).putEntry(extSus).buildForCommit());

        AtomicInteger undoCalls = new AtomicInteger(0);
        AppStateReader reader = new AppStateReader(pkg -> {
            if ("com.ext.dis2".equals(pkg)) return new AppStateReader.PublicQueryResult(true, true, true, 2, false, false);
            return new AppStateReader.PublicQueryResult(true, true, true, 0, true, false);
        }, true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                if ("com.ext.dis2".equals(op.pkg)) {
                    return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                            new PackageStateData(true, true, false, 2, false, null, "PARSED"), 0);
                }
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, false, 0, true, "com.other", "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, new FakeIconHide(), engine, reader, null);

        // Single remove before reconcile -> marks UNKNOWN, zero undo, keeps entries
        List<TransitionPlanner.AppChange> changes = new ArrayList<>();
        changes.add(new TransitionPlanner.AppChange("com.ext.dis2", false, true, FreezeMethod.DISABLE, false, false, false, false, true, extDis));
        changes.add(new TransitionPlanner.AppChange("com.ext.sus3p", false, true, FreezeMethod.SUSPEND, false, false, false, false, true, extSus));
        orch.execute(TransitionPlanner.plan(changes), 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(0, undoCalls.get());
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.ext.dis2").applied);
        assertNull(store.load().entries.get("com.ext.dis2").frozenBy);
        assertNull(store.load().entries.get("com.ext.dis2").origEnabledRaw);
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.ext.sus3p").applied);

        // Subsequent removeAll also sends zero undo and keeps entries
        com.hai.helium.managed.ManagedView view = com.hai.helium.managed.ManagedView.build(
                new HiddenSet(), store.load(), Collections.emptySet());
        ActionOrchestrator.BatchResult removeAllRes = orch.removeAll(view, 0, exec);
        assertEquals(0, undoCalls.get());
        assertNotNull(store.load().entries.get("com.ext.dis2"));
        assertNotNull(store.load().entries.get("com.ext.sus3p"));
        assertFalse(removeAllRes.appOutcomes.get("com.ext.dis2").step2Result.isSuccess());
    }

    @Test
    public void removeAllKeepsUnconfirmedEntriesWithAndWithoutStashAndReportsFailure() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry noStash = ManagedEntry.builder("com.unk.nostash")
                .iconHidden(false).frozen(true).frozenBy(null).applied(AppliedState.UNKNOWN).build();
        ManagedEntry withStash = ManagedEntry.builder("com.unk.stash")
                .iconHidden(true).frozen(true).frozenBy(null).applied(AppliedState.FROZEN).build();
        store.commit(store.load().toBuilder().putEntry(noStash).putEntry(withStash).buildForCommit());

        AtomicInteger undoCalls = new AtomicInteger(0);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.unk.stash"));
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        com.hai.helium.managed.ManagedView view = com.hai.helium.managed.ManagedView.build(
                iconHide.remote, store.load(), Collections.emptySet());
        // Pass null executor (incomplete public-only readback) -> both must stay UNKNOWN and be reported as failed
        ActionOrchestrator.BatchResult res = orch.removeAll(view, 0, null);

        assertEquals(0, undoCalls.get());
        assertNotNull(store.load().entries.get("com.unk.nostash"));
        assertNotNull(store.load().entries.get("com.unk.stash"));
        assertEquals(ActionStatus.UNKNOWN, res.appOutcomes.get("com.unk.nostash").step2Result.status);
        assertEquals(ActionStatus.UNKNOWN, res.appOutcomes.get("com.unk.stash").step2Result.status);
        assertTrue(iconHide.remote.contains("com.unk.stash"));
    }

    @Test
    public void retryAfterStep2SuccessStep3FailDoesNotRepeatUndoAndStep1CommittedSkipsStep1() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry entry = ManagedEntry.builder("com.s2ok")
                .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).origEnabledRaw(0).build();
        store.commit(store.load().toBuilder().putEntry(entry).buildForCommit());

        int[] enabled = {3};
        AtomicInteger undoCalls = new AtomicInteger(0);
        AtomicInteger applyCalls = new AtomicInteger(0);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, enabled[0], false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, false, enabled[0], false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                undoCalls.incrementAndGet();
                enabled[0] = 0;
            } else if (op.kind == Operation.Kind.APPLY) {
                applyCalls.incrementAndGet();
                enabled[0] = 3;
            }
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);

        // First run: Step 2 undo succeeds, Step 3 fails
        AtomicInteger saveCalls = new AtomicInteger(0);
        final boolean[] failStep3 = {true};
        IconHideStrategy flakyIconHide = new IconHideStrategy() {
            HiddenSet remote = new HiddenSet(Collections.singletonList("com.s2ok"));
            @Override public Status status() { return Status.AVAILABLE; }
            @Override public boolean dependsOnLsposed() { return true; }
            @Override public ConfigStore.Snapshot load() {
                try {
                    Constructor<ConfigStore.Snapshot> c = ConfigStore.Snapshot.class.getDeclaredConstructor(
                            HiddenSet.class, boolean.class, boolean.class, boolean.class);
                    c.setAccessible(true);
                    return c.newInstance(new HiddenSet(remote.snapshot()), true, false, false);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
            @Override public ConfigStore.SaveResult save(HiddenSet hidden) {
                saveCalls.incrementAndGet();
                ConfigStore.SaveStatus st = failStep3[0]
                        ? ConfigStore.SaveStatus.FAILED_RESTORED
                        : ConfigStore.SaveStatus.SUCCESS;
                if (st == ConfigStore.SaveStatus.SUCCESS) remote = new HiddenSet(hidden.snapshot());
                try {
                    Constructor<ConfigStore.SaveResult> c = ConfigStore.SaveResult.class.getDeclaredConstructor(
                            ConfigStore.SaveStatus.class, String.class);
                    c.setAccessible(true);
                    return c.newInstance(st, null);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
        };

        ActionOrchestrator orch = new ActionOrchestrator(coord, flakyIconHide, engine, reader, null);
        TransitionPlanner.Plan stalePlan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.s2ok", true, true, FreezeMethod.DISABLE, false, false, false, false, false, entry)));
        orch.execute(stalePlan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);
        assertEquals(1, undoCalls.get());

        // Immediate retry with the SAME stalePlan -> Step 2 undo must NOT repeat!
        failStep3[0] = false;
        orch.execute(stalePlan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);
        assertEquals(1, undoCalls.get());
        assertNull(store.load().entries.get("com.s2ok"));

        // Step 1 already committed + previous apply UNKNOWN -> retry with stalePlan skips Step 1 & skips apply
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.s1unk").iconHidden(true).frozen(false).applied(AppliedState.UNKNOWN).build())
                .buildForCommit());
        // Seed remote HiddenSet with com.s1unk already hidden
        flakyIconHide.save(new HiddenSet(Collections.singletonList("com.s1unk")));
        saveCalls.set(0);
        TransitionPlanner.Plan staleAddPlan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.s1unk", false, false, null, true, true, false, false, false, null)));
        ActionOrchestrator.BatchResult unkRetryRes = orch.execute(staleAddPlan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);
        assertEquals(0, saveCalls.get());
        assertEquals(0, applyCalls.get());
        assertEquals(ActionStatus.UNKNOWN, unkRetryRes.appOutcomes.get("com.s1unk").step2Result.status);
    }

    @Test
    public void endToEndFirstApplyIssuedThenUnknownKeepsIntentAndRetryDoesNotRepeatForceStopOrApply() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        AtomicInteger forceStopCalls = new AtomicInteger(0);
        AtomicInteger applyCalls = new AtomicInteger(0);
        final boolean[] failReadAfterApply = {false};

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, 0, false, failReadAfterApply[0]),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                if (failReadAfterApply[0]) {
                    return new ExecResult(ExecResult.Status.REJECTED, 1, "", "read err", -1, null, 0);
                }
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.FORCE_STOP) forceStopCalls.incrementAndGet();
            if (op.kind == Operation.Kind.APPLY) {
                applyCalls.incrementAndGet();
                failReadAfterApply[0] = true; // readback after apply fails -> UNKNOWN
            }
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, new FakeIconHide(), engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.e2e", false, false, null, true, true, false, false, false, null)));
        ActionOrchestrator.BatchResult first = orch.execute(plan, 0, FreezeMethod.DISABLE, true,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(1, forceStopCalls.get());
        assertEquals(1, applyCalls.get());
        assertEquals(ActionStatus.UNKNOWN, first.appOutcomes.get("com.e2e").step2Result.status);
        assertTrue(first.appOutcomes.get("com.e2e").step2Result.commandIssued);
        assertEquals(1, store.load().intents.size());

        // Retry with same plan while readback is still ambiguous -> zero second force-stop/apply
        ActionOrchestrator.BatchResult retry = orch.execute(plan, 0, FreezeMethod.DISABLE, true,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);
        assertEquals(1, forceStopCalls.get());
        assertEquals(1, applyCalls.get());
        assertEquals(ActionStatus.UNKNOWN, retry.appOutcomes.get("com.e2e").step2Result.status);
        assertFalse(retry.appOutcomes.get("com.e2e").step2Result.commandIssued);
        assertEquals(1, store.load().intents.size());
    }

    @Test
    public void hideUndoTimeoutWithMissingHiddenFieldDoesNotSettleThawedOrRemoveStash() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry entry = ManagedEntry.builder("com.hide.to")
                .iconHidden(true).frozen(true).frozenBy(FreezeMethod.HIDE).applied(AppliedState.FROZEN).build();
        store.commit(store.load().toBuilder().putEntry(entry).buildForCommit());

        FakeIconHide iconHide = new FakeIconHide();
        iconHide.remote = new HiddenSet(Collections.singletonList("com.hide.to"));

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                // Dumpsys missing hidden= field
                String dump = "Package [com.hide.to] (1):\n  User 0: installed=true enabled=0\n";
                PackageStateData parsed = com.hai.helium.exec.DumpsysParser.parsePackageState(dump, 0, "com.hide.to", 0);
                return new ExecResult(ExecResult.Status.OK, 0, dump, "", 0, parsed, 0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                return new ExecResult(ExecResult.Status.TIMEOUT, -1, "", "timeout", -1, null, 0);
            }
            return ExecResult.ok();
        });

        long[] clock = {1000L};
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> clock[0]);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> clock[0]);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.hide.to", true, true, FreezeMethod.HIDE, false, false, false, false, true, entry)));
        ActionOrchestrator.BatchResult r1 = orch.execute(plan, 0, FreezeMethod.HIDE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertEquals(ActionStatus.TIMEOUT, r1.appOutcomes.get("com.hide.to").step2Result.status);
        assertEquals(1, store.load().intents.size());
        assertTrue(q.isQuarantined("com.hide.to", clock[0]));
        assertTrue(iconHide.remote.contains("com.hide.to"));

        // Retry past settle window, but dumpsys still lacks hidden= field -> must NOT settle THAWED or remove stash!
        clock[0] = 50_000L;
        ActionOrchestrator.BatchResult r2 = orch.execute(plan, 0, FreezeMethod.HIDE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);
        assertEquals(ActionStatus.UNKNOWN, r2.appOutcomes.get("com.hide.to").step2Result.status);
        assertEquals(1, store.load().intents.size());
        assertTrue(store.load().entries.get("com.hide.to").frozen);
        assertEquals(AppliedState.UNKNOWN, store.load().entries.get("com.hide.to").applied);
        assertTrue(iconHide.remote.contains("com.hide.to"));
    }
}
