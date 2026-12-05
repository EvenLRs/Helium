package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class PendingLedgerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void registerIsNoOpWhenAutoFreezeDisabled() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);

        assertFalse(ledger.register("com.a", "LAUNCH", 1000L));
        assertTrue(ledger.list().isEmpty());
    }

    @Test
    public void markDueDeduplicatesPerPackageAndTracksOverdue() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);

        assertTrue(ledger.register("com.a", "LAUNCH", 1000L));
        assertTrue(ledger.markDue("com.a", "SCREEN_OFF", 2000L));
        assertTrue(ledger.markDue("com.a", "TIMER", 3000L));
        assertEquals(1, ledger.list().size());
        assertEquals("TIMER", ledger.list().get(0).trigger);

        ledger.recordDefer("com.a", PendingFreezeLedger.OVERDUE_PREFIX + "ACTIVE_SERVICE", 6);
        assertTrue(PendingFreezeLedger.isOverdue(ledger.list().get(0)));
    }

    @Test
    public void backfillThawedSkipsMissingPackages() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);

        ManagedEntry presentThawed = ManagedEntry.builder("com.a")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.THAWED).thawed(true).build();
        ManagedEntry missingThawed = ManagedEntry.builder("com.missing")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.THAWED).thawed(true).build();
        ManagedEntry stillFrozen = ManagedEntry.builder("com.b")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).thawed(false).build();

        store.update(snapshot -> snapshot.toBuilder()
                .putEntry(presentThawed).putEntry(missingThawed).putEntry(stillFrozen).buildForCommit());

        int added = ledger.backfillThawed(
                Arrays.asList(presentThawed, missingThawed, stillFrozen),
                pkg -> !"com.missing".equals(pkg),
                5000L);
        assertEquals(1, added);
        assertEquals(1, ledger.list().size());
        assertEquals("com.a", ledger.list().get(0).pkg);
    }

    @Test
    public void readOnlyLedgerRejectsWritesAndCanStillBeClearedAsANoOp() throws Exception {
        File file = new File(tmp.getRoot(), "managed_v1.json");
        String futureSchema = "{\"schema\":999}";
        Files.writeString(file.toPath(), futureSchema);
        ManagedStore store = new ManagedStore(file);
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);

        assertTrue(store.load().isReadOnly());
        assertFalse(ledger.register("com.x", "LAUNCH", 1000L));
        ledger.clearAll();
        assertEquals(futureSchema, Files.readString(file.toPath()));
    }

    @Test
    public void updatingOnePendingPackageDoesNotOverwriteAnotherPackagesFreeze() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setAutoFreeze(true);
        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        ManagedEntry thawed = ManagedEntry.builder("com.x")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.THAWED).thawed(true).build();
        ManagedEntry frozen = thawed.toBuilder().applied(AppliedState.FROZEN).thawed(false).build();
        assertTrue(ledger.register("com.y", "LAUNCH", 1000L));
        store.update(snapshot -> {
            var pending = new ArrayList<>(snapshot.pending);
            for (int index = 0; index < 512; index++) {
                pending.add(new ManagedStore.PendingRecord("com.extra" + index, 1000L, "LAUNCH", 0, null));
            }
            return snapshot.toBuilder().replacePending(pending).buildForCommit();
        });

        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 48; iteration++) {
                store.update(snapshot -> snapshot.toBuilder().putEntry(thawed).buildForCommit());
                CyclicBarrier start = new CyclicBarrier(2);
                var due = workers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return ledger.markDue("com.y", "LEAVE", 2000L);
                });
                var freeze = workers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    // Let the pending writer begin loading first, so the freeze competes with its write.
                    Thread.sleep(1L);
                    return store.update(snapshot -> snapshot.toBuilder().putEntry(frozen).buildForCommit());
                });
                assertTrue(due.get(5, TimeUnit.SECONDS));
                freeze.get(5, TimeUnit.SECONDS);
                ManagedStore.Snapshot actual = store.load();
                assertEquals(AppliedState.FROZEN, actual.entries.get("com.x").applied);
                assertEquals("com.y", actual.pending.get(0).pkg);
                assertEquals("LEAVE", actual.pending.get(0).trigger);
            }
        } finally {
            workers.shutdownNow();
        }
    }
}
