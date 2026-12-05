package com.hai.helium.shortcut;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.HiddenSet;
import com.hai.helium.exec.Capabilities;
import com.hai.helium.exec.ChannelAvailability;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class TrampolineDecisionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void activeTokenMatchesSynthesizedHiddenSetEntry() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, new FakeSharedPreferences());
        String token = mgr.ensureToken("com.hidden.only");

        HiddenSet hiddenOnly = new HiddenSet(Collections.singleton("com.hidden.only"));
        ManagedView view = ManagedView.build(hiddenOnly, store.load(), Collections.emptySet());

        assertEquals(ShortcutTokenManager.VerifyDecision.VALID_ACTIVE,
                mgr.verify(view, store.load(), "com.hidden.only", 0, token, true));
    }

    @Test
    public void retiredTombstoneAllowsDirectLaunchOnlyAndNeverActive() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, new FakeSharedPreferences());
        String oldToken = mgr.ensureToken("com.a");
        mgr.retireToken("com.a", 0, 1000L);

        ManagedView emptyView = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        assertEquals(ShortcutTokenManager.VerifyDecision.RETIRED_DIRECT_LAUNCH,
                mgr.verify(emptyView, store.load(), "com.a", 0, oldToken, true));
    }

    @Test
    public void forgedMissingOrWrongUserTokenIsRejected() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, new FakeSharedPreferences());
        String token = mgr.ensureToken("com.a");
        ManagedView view = ManagedView.build(new HiddenSet(Collections.singleton("com.a")),
                store.load(), Collections.emptySet());

        assertEquals(ShortcutTokenManager.VerifyDecision.REJECTED,
                mgr.verify(view, store.load(), "com.a", 0, "forged-token", true));
        assertEquals(ShortcutTokenManager.VerifyDecision.REJECTED,
                mgr.verify(view, store.load(), "com.a", 0, null, true));
        assertEquals(ShortcutTokenManager.VerifyDecision.REJECTED,
                mgr.verify(view, store.load(), "com.a", 10, token, true));
    }

    @Test
    public void missingAppReturnsMissingAppForValidOrRetiredToken() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, new FakeSharedPreferences());
        String token = mgr.ensureToken("com.a");
        ManagedView view = ManagedView.build(new HiddenSet(Collections.singleton("com.a")),
                store.load(), Collections.emptySet());

        assertEquals(ShortcutTokenManager.VerifyDecision.MISSING_APP,
                mgr.verify(view, store.load(), "com.a", 0, token, false));

        mgr.retireToken("com.a", 0, 1000L);
        assertEquals(ShortcutTokenManager.VerifyDecision.MISSING_APP,
                mgr.verify(view, store.load(), "com.a", 0, token, false));
    }

    @Test
    public void coldStartChannelWaiterWaitsUpToOnePointFiveSeconds() {
        AtomicLong clock = new AtomicLong(0L);
        AtomicInteger polls = new AtomicInteger(0);
        ChannelStatus ready = new ChannelStatus(
                ChannelAvailability.READY,
                Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000),
                ChannelId.SHIZUKU_ADB,
                false, false, ChannelAvailability.READY, 2000);

        ChannelStatus resReady = ChannelWaiter.awaitReady(
                () -> polls.incrementAndGet() >= 3 ? ready : ChannelStatus.probing(),
                clock::get,
                clock::addAndGet,
                ChannelWaiter.COLD_START_TIMEOUT_MS);
        assertTrue(resReady.isReady());

        // Timeout case -> returns non-ready probing status
        AtomicLong timeoutClock = new AtomicLong(0L);
        ChannelStatus resTimeout = ChannelWaiter.awaitReady(
                ChannelStatus::probing,
                timeoutClock::get,
                timeoutClock::addAndGet,
                ChannelWaiter.COLD_START_TIMEOUT_MS);
        assertFalse(resTimeout.isReady());
        assertEquals(1_500L, timeoutClock.get());
    }
}
