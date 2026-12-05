package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.ConfigStore;
import com.hai.helium.HiddenSet;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.MissingEntryCleaner;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.IconHideStrategy;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;

public class ClearMissingPlanTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void missingClearSkipsStep2JoinsStep3AndPreservesOnSaveFailure() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.gone"))
                .buildForCommit());

        TransitionPlanner.AppChange clear = new TransitionPlanner.AppChange(
                "com.gone", true, true, FreezeMethod.DISABLE,
                false, false, false, true, true,
                store.load().entries.get("com.gone"));
        TransitionPlanner.Plan plan = TransitionPlanner.plan(Collections.singletonList(clear));

        assertFalse(plan.hasStep2());
        assertTrue(plan.hasStep3());
        assertEquals(1, plan.clearMissingEntries.size());

        // When IconHideStrategy.save returns UNKNOWN_STATE, entry must be preserved
        IconHideStrategy failingIconHide = new IconHideStrategy() {
            @Override public Status status() { return Status.AVAILABLE; }
            @Override public boolean dependsOnLsposed() { return true; }
            @Override public ConfigStore.Snapshot load() {
                try {
                    java.lang.reflect.Constructor<ConfigStore.Snapshot> c =
                            ConfigStore.Snapshot.class.getDeclaredConstructor(
                                    HiddenSet.class, boolean.class, boolean.class, boolean.class);
                    c.setAccessible(true);
                    return c.newInstance(new HiddenSet(Collections.singletonList("com.gone")), true, false, false);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
            @Override public ConfigStore.SaveResult save(HiddenSet hidden) {
                try {
                    java.lang.reflect.Constructor<ConfigStore.SaveResult> c =
                            ConfigStore.SaveResult.class.getDeclaredConstructor(
                                    ConfigStore.SaveStatus.class, String.class);
                    c.setAccessible(true);
                    return c.newInstance(ConfigStore.SaveStatus.UNKNOWN_STATE, "unknown");
                } catch (Exception e) { throw new RuntimeException(e); }
            }
        };

        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader missingReader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, missingReader, q, () -> 1000L);
        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, null, null);
        ActionOrchestrator orch = new ActionOrchestrator(coord, failingIconHide, engine, missingReader, cleaner);

        FakeExecutor exec = FakeExecutor.root();
        ActionOrchestrator.BatchResult res = orch.execute(plan, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec, null);

        assertFalse(res.appOutcomes.get("com.gone").missingCleared);
        assertTrue(store.load().entries.containsKey("com.gone"));
    }
}
