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
import java.util.Arrays;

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

        int added = ledger.backfillThawed(
                Arrays.asList(presentThawed, missingThawed, stillFrozen),
                pkg -> !"com.missing".equals(pkg),
                5000L);
        assertEquals(1, added);
        assertEquals(1, ledger.list().size());
        assertEquals("com.a", ledger.list().get(0).pkg);
    }
}
