package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
import com.hai.helium.managed.PendingFreeze;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class ExternalThawReconcileTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void detectsExternalThawForDisableHideAndSuspendIndependentlyAndPreservesIntent() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.dis")
                        .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.hide")
                        .frozen(true).frozenBy(FreezeMethod.HIDE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.sus.thawed")
                        .frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.sus.kept")
                        .frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.FROZEN).build())
                .buildForCommit());

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, 0, "com.sus.kept".equals(pkg), false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                boolean stillSus = "com.sus.kept".equals(op.pkg);
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, 0, stillSus,
                                stillSus ? "com.hai.helium" : null, "PARSED"),
                        0);
            }
            return ExecResult.ok();
        });

        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 2000L);
        int updated = coord.reconcileExternalThaw(reader, exec, 0);
        assertEquals(3, updated);

        ManagedStore.Snapshot after = store.load();
        assertEquals(AppliedState.EXTERNALLY_THAWED, after.entries.get("com.dis").applied);
        assertTrue(after.entries.get("com.dis").frozen);
        assertTrue(after.entries.get("com.dis").iconHidden);
        assertEquals(FreezeMethod.DISABLE, after.entries.get("com.dis").frozenBy);

        assertEquals(AppliedState.EXTERNALLY_THAWED, after.entries.get("com.hide").applied);
        assertEquals(AppliedState.EXTERNALLY_THAWED, after.entries.get("com.sus.thawed").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.sus.kept").applied);
    }

    @Test
    public void doesNotMisclassifyHeliumThawedOrAmbiguousOrReadFailedOrMissing() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.helium.thawed")
                        .frozen(true).frozenBy(null).applied(AppliedState.THAWED).thawed(true).build())
                .putEntry(ManagedEntry.builder("com.read.fail")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.missing")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.hide.nopriv")
                        .frozen(true).frozenBy(FreezeMethod.HIDE).applied(AppliedState.FROZEN).build())
                .buildForCommit());

        AppStateReader reader = new AppStateReader(pkg -> {
            if ("com.read.fail".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(false, false, false, 0, false, true);
            }
            if ("com.missing".equals(pkg)) {
                return new AppStateReader.PublicQueryResult(false, false, false, 0, false, false);
            }
            return new AppStateReader.PublicQueryResult(true, true, true, 0, false, false);
        }, true);

        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 2000L);
        assertEquals(0, coord.reconcileExternalThaw(reader, null, 0));

        ManagedStore.Snapshot after = store.load();
        assertEquals(AppliedState.THAWED, after.entries.get("com.helium.thawed").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.read.fail").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.missing").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.hide.nopriv").applied);
    }

    @Test
    public void concurrentProtectionSkipsOnVersionMismatchOrActiveIntent() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.dis")
                        .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .buildForCommit());
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 2000L);

        long staleVer = coord.currentVersion();
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.other").frozen(true).build())
                .buildForCommit());
        assertEquals(0, coord.reconcileExternalThaw(reader, null, 0, staleVer));
        assertEquals(AppliedState.FROZEN, store.load().entries.get("com.dis").applied);

        // Active intent blocks reconciliation
        coord.recordIntent(null, null, "APPLY", "com.other", 0, "APPLY",
                null, FreezeMethod.DISABLE, "NORMAL", ChannelId.ROOT, 0, 5000L);
        assertEquals(0, coord.reconcileExternalThaw(reader, null, 0));
        assertEquals(AppliedState.FROZEN, store.load().entries.get("com.dis").applied);
    }

    @Test
    public void includesExternallyThawedInFabPendingButExcludesFromSwitchPlanAndDirectLaunchesWithoutUndo() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry ext = ManagedEntry.builder("com.ext")
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .applied(AppliedState.EXTERNALLY_THAWED)
                .build();
        store.commit(store.load().toBuilder().putEntry(ext).buildForCommit());

        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        assertEquals(Collections.singletonList(ext.packageName),
                PendingFreeze.compute(view).stream().map(entry -> entry.packageName)
                        .collect(java.util.stream.Collectors.toList()));

        Capabilities caps = FakeExecutor.root().capabilities();
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.DISABLE, FreezeMethod.SUSPEND, caps);
        assertTrue(plan.affected.isEmpty());

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        AtomicInteger undoCalls = new AtomicInteger(0);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });
        AtomicBoolean launched = new AtomicBoolean(false);
        ThawAndOpen thawAndOpen = new ThawAndOpen(
                engine, reader,
                (pkg, u) -> pkg + "/.Main",
                (pkg, comp, u) -> {
                    launched.set(true);
                    return true;
                },
                () -> 1000L, ms -> {});

        ThawAndOpen.Outcome out = thawAndOpen.execute(ext, 0, ThawAndOpen.Origin.HOME, exec, () -> false);
        assertEquals(ThawAndOpen.Status.OPENED, out.status);
        assertTrue(launched.get());
        assertEquals(0, undoCalls.get());
    }

    @Test
    public void dumpsysParserMissingMalformedAndUnknownIntNeverTriggerExternalThaw() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.dis.missing").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.dis.malformed").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.dis.unknownint").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.dis.disabled3").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.dis.enabled1").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.hide.missing").frozen(true).frozenBy(FreezeMethod.HIDE).applied(AppliedState.FROZEN).build())
                .putEntry(ManagedEntry.builder("com.sus.missing").frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.FROZEN).build())
                .buildForCommit());

        AppStateReader reader = new AppStateReader(pkg -> {
            int en = "com.dis.unknownint".equals(pkg) ? 5
                    : ("com.dis.disabled3".equals(pkg) ? 3
                    : ("com.dis.enabled1".equals(pkg) ? 1 : 0));
            return new AppStateReader.PublicQueryResult(true, true, true, en, false, false);
        }, true);

        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind != Operation.Kind.READ_STATE) return ExecResult.ok();
            String p = op.pkg;
            String dump;
            if ("com.dis.missing".equals(p) || "com.hide.missing".equals(p) || "com.sus.missing".equals(p)) {
                dump = "Package [" + p + "] (1):\n  User 0: ceDataInode=1 installed=true\n";
            } else if ("com.dis.malformed".equals(p)) {
                dump = "Package [" + p + "] (1):\n  User 0: installed=true enabled=abc hidden=maybe suspended=maybe\n";
            } else if ("com.dis.unknownint".equals(p)) {
                dump = "Package [" + p + "] (1):\n  User 0: installed=true enabled=5 hidden=false suspended=false\n";
            } else if ("com.dis.disabled3".equals(p)) {
                dump = "Package [" + p + "] (1):\n  User 0: installed=true enabled=3 hidden=false suspended=false\n";
            } else {
                dump = "Package [" + p + "] (1):\n  User 0: installed=true enabled=1 hidden=false suspended=false\n";
            }
            PackageStateData parsed = com.hai.helium.exec.DumpsysParser.parsePackageState(dump, 0, p, 0);
            return new ExecResult(ExecResult.Status.OK, 0, dump, "", 0, parsed, 0);
        });

        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 3000L);
        int updated = coord.reconcileExternalThaw(reader, exec, 0);
        assertEquals(1, updated);

        ManagedStore.Snapshot after = store.load();
        assertEquals(AppliedState.FROZEN, after.entries.get("com.dis.missing").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.dis.malformed").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.dis.unknownint").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.dis.disabled3").applied);
        assertEquals(AppliedState.EXTERNALLY_THAWED, after.entries.get("com.dis.enabled1").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.hide.missing").applied);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.sus.missing").applied);
    }

    @Test
    public void reconcileIsBidirectionalWhenExternallyRefrozen() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.dis").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.EXTERNALLY_THAWED).build())
                .putEntry(ManagedEntry.builder("com.hide").frozen(true).frozenBy(FreezeMethod.HIDE).applied(AppliedState.EXTERNALLY_THAWED).build())
                .putEntry(ManagedEntry.builder("com.sus.self").frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.EXTERNALLY_THAWED).build())
                .putEntry(ManagedEntry.builder("com.sus.other").frozen(true).frozenBy(FreezeMethod.SUSPEND).applied(AppliedState.EXTERNALLY_THAWED).build())
                .buildForCommit());

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        !"com.hide".equals(pkg), true, true,
                        "com.dis".equals(pkg) ? 3 : 0,
                        pkg.startsWith("com.sus"), false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind != Operation.Kind.READ_STATE) return ExecResult.ok();
            String p = op.pkg;
            String owner = "com.sus.self".equals(p) ? "com.hai.helium" : ("com.sus.other".equals(p) ? "com.other.freezer" : null);
            return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                    new PackageStateData(true, true, "com.hide".equals(p),
                            "com.dis".equals(p) ? 3 : 0, p.startsWith("com.sus"), owner, "PARSED"),
                    0);
        });

        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 4000L);
        assertEquals(4, coord.reconcileExternalThaw(reader, exec, 0));

        ManagedStore.Snapshot after = store.load();
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.dis").applied);
        assertEquals(null, after.entries.get("com.dis").frozenBy);
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.hide").applied);
        assertEquals(null, after.entries.get("com.hide").frozenBy);
        assertEquals(AppliedState.FROZEN, after.entries.get("com.sus.self").applied);
        assertEquals(AppliedState.UNKNOWN, after.entries.get("com.sus.other").applied);
        assertEquals(null, after.entries.get("com.sus.other").frozenBy);
    }

    @Test
    public void dumpsysParserRejectsSubstringPrefixAndIntegerOverflow() {
        String dumpPrefix = "Package [com.p] (1):\n"
                + "  User 0: installed=true enabled=0.5 hidden=false-extra suspended=true_ish\n";
        PackageStateData p1 = com.hai.helium.exec.DumpsysParser.parsePackageState(dumpPrefix, 0, "com.p", 0);
        assertFalse(p1.enabledPresent);
        assertFalse(p1.hiddenPresent);
        assertFalse(p1.suspendedPresent);

        String dumpOverflow = "Package [com.p] (1):\n"
                + "  User 0: installed=true enabled=99999999999999999999 hidden=false suspended=false\n";
        PackageStateData p2 = com.hai.helium.exec.DumpsysParser.parsePackageState(dumpOverflow, 0, "com.p", 0);
        assertFalse(p2.enabledPresent);
        assertTrue(p2.hiddenPresent);
        assertTrue(p2.suspendedPresent);
    }

    @Test
    public void unknownEntryZeroUndoInThawAndOpenAndSwitchFreezeMethod() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry unk = ManagedEntry.builder("com.unk")
                .frozen(true)
                .frozenBy(null)
                .applied(AppliedState.UNKNOWN)
                .build();
        store.commit(store.load().toBuilder().putEntry(unk).buildForCommit());

        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, true, false), true);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);

        AtomicInteger undoCalls = new AtomicInteger(0);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, true, 0, true, "com.other", "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) undoCalls.incrementAndGet();
            return ExecResult.ok();
        });

        // 1. ThawAndOpen launchable -> OPENED directly with zero undo
        AtomicBoolean launched = new AtomicBoolean(false);
        ThawAndOpen thawLaunchable = new ThawAndOpen(
                engine, reader,
                (pkg, u) -> pkg + "/.Main",
                (pkg, comp, u) -> { launched.set(true); return true; },
                () -> 1000L, ms -> {});
        ThawAndOpen.Outcome outOpen = thawLaunchable.execute(unk, 0, ThawAndOpen.Origin.HOME, exec, () -> false);
        assertEquals(ThawAndOpen.Status.OPENED, outOpen.status);
        assertTrue(launched.get());
        assertEquals(0, undoCalls.get());

        // 2. ThawAndOpen non-launchable -> THAW_FAILED ("State unconfirmed") with zero undo
        ThawAndOpen thawNoComp = new ThawAndOpen(
                engine, reader, (pkg, u) -> null, (pkg, comp, u) -> false, () -> 1000L, ms -> {});
        ThawAndOpen.Outcome outFail = thawNoComp.execute(unk, 0, ThawAndOpen.Origin.SHORTCUT, exec, () -> false);
        assertEquals(ThawAndOpen.Status.THAW_FAILED, outFail.status);
        assertEquals(0, undoCalls.get());

        // 3. SwitchFreezeMethod skips UNKNOWN with zero undo and lists UNCERTAIN in job items
        com.hai.helium.managed.SettingsStore settings =
                new com.hai.helium.managed.SettingsStore(new com.hai.helium.FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan swPlan = SwitchFreezeMethod.plan(
                view, FreezeMethod.DISABLE, FreezeMethod.SUSPEND, exec.capabilities());
        SwitchFreezeMethod.RunResult swRes = switcher.start(
                swPlan, 0, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                exec);
        assertEquals(0, undoCalls.get());
        assertEquals(1, swRes.job.items.size());
        assertEquals("UNCERTAIN", swRes.job.items.get(0).itemState);
        assertTrue(swRes.awaitingDecision);
    }

    @Test
    public void switchPausesForDecisionOnStateUnconfirmedBeforeSubsequentPackages() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a.unk").frozen(true).frozenBy(null).applied(AppliedState.UNKNOWN).build())
                .putEntry(ManagedEntry.builder("com.b.dis").frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).origEnabledRaw(0).build())
                .buildForCommit());

        boolean[] disB = {true};
        AtomicInteger undoCalls = new AtomicInteger(0);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true,
                        "com.b.dis".equals(pkg) && disB[0] ? 3 : 0, "com.a.unk".equals(pkg), false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                boolean isA = "com.a.unk".equals(op.pkg);
                return new ExecResult(ExecResult.Status.OK, 0, "", "", 0,
                        new PackageStateData(true, true, false,
                                !isA && disB[0] ? 3 : 0, isA, isA ? "com.other" : null, "PARSED"),
                        0);
            }
            if (op.kind == Operation.Kind.UNDO) {
                undoCalls.incrementAndGet();
                if ("com.b.dis".equals(op.pkg)) disB[0] = false;
            }
            return ExecResult.ok();
        });

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        com.hai.helium.managed.SettingsStore settings =
                new com.hai.helium.managed.SettingsStore(new com.hai.helium.FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);

        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan swPlan = SwitchFreezeMethod.plan(
                view, FreezeMethod.DISABLE, FreezeMethod.SUSPEND, exec.capabilities());
        SwitchFreezeMethod.RunResult res = switcher.start(
                swPlan, 0, false,
                com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                exec);

        assertTrue(res.awaitingDecision);
        assertEquals("com.a.unk", res.job.awaitingPkg);
        assertEquals("UNCERTAIN", res.job.items.get(0).itemState);
        assertEquals("PENDING", res.job.items.get(1).itemState);
        assertEquals(0, undoCalls.get());
        assertTrue(disB[0]);
    }
}
