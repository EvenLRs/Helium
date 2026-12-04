package com.hai.helium.shortcut;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.managed.ManagedStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

public class ShortcutIdTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void shortcutIdUsesRestoreOpenPrefix() {
        assertEquals("restore-open:com.example.a", ShortcutTokenManager.shortcutId("com.example.a"));
    }

    @Test
    public void ensureTokenReusesExistingAndRetireWritesTombstone() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, prefs);

        String t1 = mgr.ensureToken("com.example.a");
        String t2 = mgr.ensureToken("com.example.a");
        assertEquals(32, t1.length());
        assertEquals(t1, t2);

        mgr.retireToken("com.example.a", 0, 1000L);
        ManagedStore.Snapshot snap = store.load();
        assertTrue(prefs.getString("com.example.a", null) == null);
        assertEquals(1, snap.retiredShortcuts.size());

        // Re-adding issues a new token distinct from retired one
        String t3 = mgr.ensureToken("com.example.a");
        assertNotEquals(t1, t3);
    }

    @Test
    public void shortcutPublisherUpdatesPinnedSameIdAndReturnsUpdated() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, prefs);

        java.util.concurrent.atomic.AtomicInteger updateCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger pinCount = new java.util.concurrent.atomic.AtomicInteger(0);
        ShortcutPublisher.PinResult res = ShortcutPublisher.publishWithBackend(
                mgr, "com.example.a", true,
                token -> {
                    updateCount.incrementAndGet();
                    return true;
                },
                token -> {
                    pinCount.incrementAndGet();
                    return true;
                });
        assertEquals(ShortcutPublisher.PinResult.UPDATED, res);
        assertEquals(1, updateCount.get());
        assertEquals(0, pinCount.get());

        ShortcutPublisher.PinResult failRes = ShortcutPublisher.publishWithBackend(
                mgr, "com.example.a", true,
                token -> false,
                token -> true);
        assertEquals(ShortcutPublisher.PinResult.FAILED, failRes);
    }

    @Test
    public void requestPinProductionEntryCoversPinUpdateFailureAndReAdd() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        ShortcutTokenManager mgr = new ShortcutTokenManager(store, prefs);

        java.util.Set<String> pinnedIds = new java.util.HashSet<>();
        java.util.List<String> updatedIds = new java.util.ArrayList<>();
        final String[] lastBuiltId = new String[1];
        ShortcutPublisher.Backend fakeBackend = new ShortcutPublisher.Backend() {
            @Override public boolean isPinned(String shortcutId) { return pinnedIds.contains(shortcutId); }
            @Override public boolean isRequestPinSupported() { return true; }
            @Override public boolean requestPin(androidx.core.content.pm.ShortcutInfoCompat info) {
                pinnedIds.add(lastBuiltId[0]);
                return true;
            }
            @Override public boolean updateShortcuts(androidx.core.content.pm.ShortcutInfoCompat info) {
                updatedIds.add(lastBuiltId[0]);
                return true;
            }
        };

        // 1) 未固定时走 requestPin → REQUESTED
        ShortcutPublisher pub = new ShortcutPublisher(null, mgr, null, fakeBackend,
                (pkg, label, icon, token) -> {
                    lastBuiltId[0] = ShortcutTokenManager.shortcutId(pkg);
                    return null;
                });
        assertEquals(ShortcutPublisher.PinResult.REQUESTED, pub.requestPin("com.example.a", "App A", null));
        assertTrue(pinnedIds.contains("restore-open:com.example.a"));
        String firstToken = prefs.getString("com.example.a", null);

        // 2) 移出撤销后再重加并再次 requestPin：已固定同 ID 走 updateShortcuts → UPDATED，新 token 与旧不同
        mgr.retireToken("com.example.a", 0, 1000L);
        assertEquals(ShortcutPublisher.PinResult.UPDATED, pub.requestPin("com.example.a", "App A", null));
        assertEquals(1, updatedIds.size());
        assertEquals("restore-open:com.example.a", updatedIds.get(0));
        assertNotEquals(firstToken, prefs.getString("com.example.a", null));
    }
}
