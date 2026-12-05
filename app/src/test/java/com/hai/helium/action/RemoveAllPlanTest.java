package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.MissingEntryCleaner;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.IconHideStrategy;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

public class RemoveAllPlanTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void unconfirmedEmptyMirrorStillResubmitsEmptySetAndCleansMissing() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.gone").iconHidden(true).frozen(true).build())
                .buildForCommit());

        AtomicInteger saveCalls = new AtomicInteger(0);
        IconHideStrategy iconHide = new IconHideStrategy() {
            @Override public Status status() { return Status.AVAILABLE; }
            @Override public boolean dependsOnLsposed() { return true; }
            @Override public ConfigStore.Snapshot load() {
                try {
                    java.lang.reflect.Constructor<ConfigStore.Snapshot> c =
                            ConfigStore.Snapshot.class.getDeclaredConstructor(
                                    HiddenSet.class, boolean.class, boolean.class, boolean.class);
                    c.setAccessible(true);
                    return c.newInstance(new HiddenSet(), false, true, true);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
            @Override public ConfigStore.SaveResult save(HiddenSet hidden) {
                saveCalls.incrementAndGet();
                assertTrue(hidden.isEmpty());
                try {
                    java.lang.reflect.Constructor<ConfigStore.SaveResult> c =
                            ConfigStore.SaveResult.class.getDeclaredConstructor(
                                    ConfigStore.SaveStatus.class, String.class);
                    c.setAccessible(true);
                    return c.newInstance(ConfigStore.SaveStatus.SUCCESS, null);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
        };

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        ActionOrchestrator orch = new ActionOrchestrator(coord, iconHide, engine, reader, cleaner);

        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.singleton("com.gone"));
        FakeExecutor exec = FakeExecutor.root();
        orch.removeAll(view, 0, exec);

        assertEquals(1, saveCalls.get());
        assertFalse(store.load().entries.containsKey("com.gone"));
        assertTrue(exec.recorded().isEmpty());
    }
}
