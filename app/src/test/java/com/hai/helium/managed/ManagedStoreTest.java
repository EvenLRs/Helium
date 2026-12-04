package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class ManagedStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void emptyStoreWhenNoFileExists() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedStore.Snapshot snap = store.load();
        assertEquals(ManagedStore.StoreState.EMPTY, snap.state);
        assertTrue(snap.entries.isEmpty());
        assertFalse(snap.isReadOnly());
    }

    @Test
    public void roundTripAllSectionsAtomically() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        ManagedEntry entry = ManagedEntry.builder("com.example.a")
                .iconHidden(true)
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .appliedBy(ChannelId.ROOT)
                .applied(AppliedState.FROZEN)
                .appliedAtMs(1000L)
                .verifiedAtMs(1500L)
                .label("App A")
                .origEnabledRaw(0)
                .build();

        ManagedStore.Snapshot next = store.load().toBuilder()
                .putEntry(entry)
                .replacePending(Collections.singletonList(
                        new ManagedStore.PendingRecord("com.example.a", 2000L, "LEAVE", 1, "FGS_ACTIVE")))
                .replaceIntents(Collections.singletonList(
                        new ManagedStore.IntentRecord("i1", "j1", "it1", "APPLY",
                                "com.example.a", 0, "APPLY",
                                FreezeMethod.DISABLE, FreezeMethod.SUSPEND,
                                "NORMAL", ChannelId.ROOT, 0, 3000L, 12000L,
                                ManagedStore.IntentPhase.ISSUED)))
                .replaceClearIntents(Collections.singletonList(
                        new ManagedStore.ClearIntentRecord("c1", Arrays.asList("com.gone"), "PLANNED", 4000L)))
                .replaceSaveIntents(Collections.singletonList(
                        new ManagedStore.SaveIntentRecord("s1", "STEP_1",
                                Arrays.asList("com.add"), Arrays.asList("com.rem"),
                                Arrays.asList("com.base"), "PLANNED", 5000L)))
                .replaceSwitchJobs(Collections.singletonList(
                        new ManagedStore.SwitchJobRecord("j1", FreezeMethod.DISABLE, FreezeMethod.SUSPEND,
                                "AWAITING_DECISION", "d1", "com.example.a", "CHANNEL_LOST", false, 6000L,
                                Collections.singletonList(new ManagedStore.SwitchItemRecord(
                                        "it1", "com.example.a", "FAILED_THAWED", "CHANNEL_LOST",
                                        FreezeMethod.DISABLE, null)))))
                .replaceRetiredShortcuts(Collections.singletonList(
                        new ManagedStore.RetiredShortcutRecord("hash123", "com.example.a", 0, 7000L)))
                .buildForCommit();

        store.commit(next);

        ManagedStore.Snapshot reloaded = store.load();
        assertEquals(ManagedStore.StoreState.LOADED, reloaded.state);
        assertEquals(entry, reloaded.entries.get("com.example.a"));
        assertEquals(1, reloaded.pending.size());
        assertEquals("FGS_ACTIVE", reloaded.pending.get(0).deferReason);
        assertEquals(1, reloaded.intents.size());
        assertEquals(ManagedStore.IntentPhase.ISSUED, reloaded.intents.get(0).phase);
        assertEquals(1, reloaded.clearIntents.size());
        assertEquals(1, reloaded.saveIntents.size());
        assertEquals(1, reloaded.switchJobs.size());
        assertEquals("d1", reloaded.switchJobs.get(0).decisionId);
        assertEquals(1, reloaded.retiredShortcuts.size());
    }

    @Test
    public void corruptFileIsBackedUpToBadAndRecoveredAsCorrupt() throws IOException {
        File target = new File(tmp.getRoot(), "managed_v1.json");
        Files.write(target.toPath(), "{not-valid-json".getBytes(StandardCharsets.UTF_8));

        ManagedStore store = new ManagedStore(target);
        ManagedStore.Snapshot snap = store.load();
        assertEquals(ManagedStore.StoreState.CORRUPT, snap.state);
        assertTrue(snap.entries.isEmpty());
        assertFalse(target.exists());
        assertTrue(new File(tmp.getRoot(), "managed_v1.json.bad").exists());

        // Subsequent load before any commit still reports CORRUPT (not EMPTY)
        assertEquals(ManagedStore.StoreState.CORRUPT, store.load().state);
    }

    @Test
    public void higherSchemaIsReadOnlyAndRejectsCommit() throws IOException {
        File target = new File(tmp.getRoot(), "managed_v1.json");
        Files.write(target.toPath(), "{\"schema\":99,\"entries\":[]}".getBytes(StandardCharsets.UTF_8));

        ManagedStore store = new ManagedStore(target);
        ManagedStore.Snapshot snap = store.load();
        assertEquals(ManagedStore.StoreState.HIGHER_SCHEMA, snap.state);
        assertTrue(snap.isReadOnly());

        try {
            store.commit(snap.toBuilder().putEntry(ManagedEntry.implicitHidden("com.a")).buildForCommit());
            fail("Expected ReadOnlyStoreException");
        } catch (ManagedStore.ReadOnlyStoreException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void crashBeforeRenamePreservesPreviousCommittedFile() throws IOException {
        File target = new File(tmp.getRoot(), "managed_v1.json");
        ManagedStore store = new ManagedStore(target);
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.original"))
                .buildForCommit());

        store.setCrashHook((tempFile, targetFile) -> {
            throw new IOException("Simulated crash before rename");
        });

        try {
            store.commit(store.load().toBuilder()
                    .putEntry(ManagedEntry.implicitHidden("com.new"))
                    .buildForCommit());
            fail("Expected IOException");
        } catch (IOException ignored) {
        }

        store.setCrashHook(null);
        ManagedStore.Snapshot afterCrash = store.load();
        assertEquals(1, afterCrash.entries.size());
        assertTrue(afterCrash.entries.containsKey("com.original"));
        assertFalse(afterCrash.entries.containsKey("com.new"));
    }

    @Test
    public void concurrentUpdatesAreSerializedWithoutLoss() throws Exception {
        File target = new File(tmp.getRoot(), "managed_v1.json");
        ManagedStore store = new ManagedStore(target);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            final String pkg = "com.concurrent." + i;
            pool.submit(() -> {
                try {
                    store.update(s -> s.toBuilder().putEntry(ManagedEntry.implicitHidden(pkg)).buildForCommit());
                } catch (IOException e) {
                    throw new RuntimeException(e);
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS));
        pool.shutdown();

        List<String> keys = new java.util.ArrayList<>(store.load().entries.keySet());
        assertEquals(threads, keys.size());
    }
}
