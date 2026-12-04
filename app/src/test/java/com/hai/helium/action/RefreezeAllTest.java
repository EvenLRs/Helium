package com.hai.helium.action;

import static org.junit.Assert.assertEquals;

import com.hai.helium.HiddenSet;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.Operation;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class RefreezeAllTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void refreezesOnlyThawedActiveEntries() {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, quarantine, () -> 1000L);

        AtomicBoolean disabled = new AtomicBoolean(false);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, disabled.get() ? 3 : 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false, disabled.get() ? 3 : 0, false, null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.APPLY) {
                disabled.set(true);
            }
            return ExecResult.ok();
        });

        Map<String, ManagedEntry> entries = new HashMap<>();
        entries.put("com.thawed", ManagedEntry.builder("com.thawed")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());
        entries.put("com.already_frozen", ManagedEntry.builder("com.already_frozen")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).applied(AppliedState.FROZEN).build());
        entries.put("com.gone", ManagedEntry.builder("com.gone")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());

        ManagedView view = ManagedView.build(new HiddenSet(),
                new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                        entries, null, null, null, null, null, null),
                Collections.singleton("com.gone"));

        RefreezeAll refreeze = new RefreezeAll(new FreezeEngine(coord, reader, quarantine, () -> 1000L));
        RefreezeAll.BatchOutcome outcome = refreeze.execute(view, 0, FreezeMethod.DISABLE, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);

        assertEquals(1, outcome.succeeded);
        assertEquals(0, outcome.failed);
        assertEquals("com.thawed", outcome.results.get(0).packageName);
    }
}
