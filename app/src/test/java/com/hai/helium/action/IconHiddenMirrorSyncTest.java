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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public class IconHiddenMirrorSyncTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static ConfigStore.Snapshot newConfigSnapshot(
            HiddenSet hidden, boolean synced, boolean degraded, boolean unconfirmed) {
        try {
            Constructor<ConfigStore.Snapshot> c = ConfigStore.Snapshot.class.getDeclaredConstructor(
                    HiddenSet.class, boolean.class, boolean.class, boolean.class);
            c.setAccessible(true);
            return c.newInstance(hidden, synced, degraded, unconfirmed);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static ConfigStore.SaveResult newSaveResult(ConfigStore.SaveStatus status) {
        try {
            Constructor<ConfigStore.SaveResult> c = ConfigStore.SaveResult.class.getDeclaredConstructor(
                    ConfigStore.SaveStatus.class, String.class);
            c.setAccessible(true);
            return c.newInstance(status, null);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static class FakeIconHide implements IconHideStrategy {
        HiddenSet remote = new HiddenSet();
        ConfigStore.SaveStatus nextStatus = ConfigStore.SaveStatus.SUCCESS;
        boolean synced = true;
        boolean degraded = false;
        boolean unconfirmed = false;

        @Override public Status status() { return synced ? Status.AVAILABLE : Status.DISCONNECTED; }
        @Override public boolean dependsOnLsposed() { return true; }

        @Override
        public ConfigStore.Snapshot load() {
            return newConfigSnapshot(new HiddenSet(remote.snapshot()), synced, degraded, unconfirmed);
        }

        @Override
        public ConfigStore.SaveResult save(HiddenSet hidden) {
            if (nextStatus == ConfigStore.SaveStatus.SUCCESS) {
                remote = new HiddenSet(hidden.snapshot());
                unconfirmed = false;
                synced = true;
            } else if (nextStatus == ConfigStore.SaveStatus.UNKNOWN_STATE) {
                unconfirmed = true;
            }
            return newSaveResult(nextStatus);
        }
    }

    @Test
    public void repairIconHiddenMirrorFixesBothMismatchesIdempotentlyWithoutTouchingOtherState() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.true_in_ledger")
                        .iconHidden(true)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.THAWED)
                        .thawed(true)
                        .build())
                .putEntry(ManagedEntry.builder("com.false_in_ledger")
                        .iconHidden(false)
                        .frozen(true)
                        .frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.FROZEN)
                        .build())
                .replacePending(Collections.singletonList(
                        new ManagedStore.PendingRecord("com.true_in_ledger", 100L, "LAUNCH", 0, null)))
                .replaceRetiredShortcuts(Collections.singletonList(
                        new ManagedStore.RetiredShortcutRecord("tok-1", "com.true_in_ledger", 0, 100L)))
                .buildForCommit());

        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        HiddenSet remote = new HiddenSet(Arrays.asList("com.false_in_ledger", "com.only_in_hiddenset"));
        ConfigStore.Snapshot confirmed = newConfigSnapshot(remote, true, false, false);

        int changed = coord.repairIconHiddenMirror(confirmed);
        assertEquals(2, changed);

        ManagedStore.Snapshot after = store.load();
        assertFalse(after.entries.get("com.true_in_ledger").iconHidden);
        assertTrue(after.entries.get("com.true_in_ledger").frozen);
        assertTrue(after.entries.get("com.true_in_ledger").thawed);
        assertTrue(after.entries.get("com.false_in_ledger").iconHidden);
        assertNull("Repair must not create entries for packages only in HiddenSet",
                after.entries.get("com.only_in_hiddenset"));
        assertEquals(1, after.pending.size());
        assertEquals(1, after.retiredShortcuts.size());
        assertEquals("tok-1", after.retiredShortcuts.get(0).tokenHash);

        // Idempotent second call
        long verBeforeSecond = coord.currentVersion();
        assertEquals(0, coord.repairIconHiddenMirror(confirmed));
        assertEquals(verBeforeSecond, coord.currentVersion());
    }

    @Test
    public void repairIconHiddenMirrorSkipsOnUnconfirmedDisconnectedDegradedReadOnlyAndConcurrent() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.a").iconHidden(true).frozen(true).build())
                .buildForCommit());

        OperationCoordinator coord = new OperationCoordinator(store, new QuarantineTracker(), () -> 1000L);
        HiddenSet empty = new HiddenSet();

        assertEquals(0, coord.repairIconHiddenMirror(newConfigSnapshot(empty, true, false, true)));
        assertEquals(0, coord.repairIconHiddenMirror(newConfigSnapshot(empty, false, false, false)));
        assertEquals(0, coord.repairIconHiddenMirror(newConfigSnapshot(empty, true, true, false)));
        assertTrue(store.load().entries.get("com.a").iconHidden);

        // Concurrent version mismatch
        long staleVer = coord.currentVersion();
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.b").iconHidden(false).frozen(true).build())
                .buildForCommit());
        assertEquals(0, coord.repairIconHiddenMirror(newConfigSnapshot(empty, true, false, false), staleVer));
        assertTrue(store.load().entries.get("com.a").iconHidden);

        // Read-only higher schema
        File roFile = new File(tmp.getRoot(), "managed_ro.json");
        String roContent = "{\"schema\":99,\"entries\":[]}";
        Files.write(roFile.toPath(), roContent.getBytes(StandardCharsets.UTF_8));
        ManagedStore roStore = new ManagedStore(roFile);
        OperationCoordinator roCoord = new OperationCoordinator(roStore, new QuarantineTracker(), () -> 1000L);
        assertTrue(roStore.load().isReadOnly());
        assertEquals(0, roCoord.repairIconHiddenMirror(newConfigSnapshot(empty, true, false, false)));
        assertEquals(roContent, new String(Files.readAllBytes(roFile.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void orchestratorSyncsIconHiddenWhenFrozenStaysOnAcrossTwoIndependentSaves() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry initial = ManagedEntry.builder("com.a")
                .iconHidden(false)
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .applied(AppliedState.FROZEN)
                .build();
        store.commit(store.load().toBuilder().putEntry(initial).buildForCommit());

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        // Save 1: frozen stays ON, stash false -> true
        TransitionPlanner.Plan p1 = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.a", false, true, FreezeMethod.DISABLE, true, true, false, false, false, initial)));
        orch.execute(p1, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), FakeExecutor.root(), null);

        assertTrue(iconHide.remote.contains("com.a"));
        ManagedEntry after1 = store.load().entries.get("com.a");
        assertNotNull(after1);
        assertTrue(after1.frozen);
        assertTrue(after1.iconHidden);

        // Save 2: frozen stays ON, stash true -> false
        TransitionPlanner.Plan p2 = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.a", true, true, FreezeMethod.DISABLE, false, true, false, false, false, after1)));
        orch.execute(p2, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), FakeExecutor.root(), null);

        assertFalse(iconHide.remote.contains("com.a"));
        ManagedEntry after2 = store.load().entries.get("com.a");
        assertNotNull(after2);
        assertTrue(after2.frozen);
        assertFalse(after2.iconHidden);
    }

    @Test
    public void orchestratorPartialFailureSyncsConfirmedActualHiddenSetAndSkipsUnconfirmed() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        FakeIconHide iconHide = new FakeIconHide();
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false), true);
        FakeExecutor failingExec = FakeExecutor.root();
        failingExec.setHandler(op -> op.kind == Operation.Kind.APPLY
                ? new ExecResult(ExecResult.Status.REJECTED, 1, "", "err", -1, null, 0)
                : new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, false, null, "PARSED"), 0));
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, null);

        // Step 1 succeeds (hidden=true), Step 2 freeze fails -> actual confirmed HiddenSet has com.a
        TransitionPlanner.Plan p1 = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange("com.a", false, false, null, true, true, false, false, false, null)));
        orch.execute(p1, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), failingExec, null);

        ManagedEntry afterPartial = store.load().entries.get("com.a");
        assertNotNull(afterPartial);
        assertTrue("Confirmed HiddenSet has com.a so mirror must be true even when step2 failed",
                afterPartial.iconHidden);
        assertFalse(afterPartial.frozen);

        // Unconfirmed readback must NOT overwrite mirror
        iconHide.nextStatus = ConfigStore.SaveStatus.UNKNOWN_STATE;
        TransitionPlanner.Plan p2 = TransitionPlanner.plan(Collections.singletonList(
                new TransitionPlanner.AppChange(
                        "com.a", true, false, null, false, false, false, false, true, afterPartial)));
        orch.execute(p2, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), FakeExecutor.root(), null);

        assertTrue("Unconfirmed HiddenSet must not overwrite mirror to false",
                store.load().entries.get("com.a").iconHidden);
    }

    @Test
    public void legacyAppliedByExternalEntryLoadsWithoutCrash() throws Exception {
        File legacyFile = new File(tmp.getRoot(), "managed_legacy.json");
        String json = "{\"schema\":1,\"entries\":[{\"pkg\":\"com.legacy\",\"iconHidden\":false,\"frozen\":true,\"frozenBy\":\"DISABLE\",\"appliedBy\":\"EXTERNAL\",\"applied\":\"FROZEN\"}]}";
        Files.write(legacyFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
        ManagedStore store = new ManagedStore(legacyFile);
        ManagedStore.Snapshot snap = store.load();
        assertEquals(ManagedStore.StoreState.LOADED, snap.state);
        ManagedEntry entry = snap.entries.get("com.legacy");
        assertNotNull(entry);
        assertEquals(com.hai.helium.managed.ChannelId.EXTERNAL, entry.appliedBy);
        assertTrue(entry.frozen);
    }
}
