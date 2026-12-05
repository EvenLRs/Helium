package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.hai.helium.FakeSharedPreferences;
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
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

public class MismatchUnifyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void unifyVerifiesUncertainEntryReadOnlyBeforeSwitching() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.SUSPEND);

        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.uncertain")
                        .frozen(true).frozenBy(null).applied(AppliedState.UNKNOWN).build())
                .buildForCommit());

        AtomicBoolean disabled = new AtomicBoolean(true);
        AtomicBoolean suspended = new AtomicBoolean(false);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(
                        true, true, true, disabled.get() ? 3 : 0, suspended.get(), false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> {
            if (op.kind == Operation.Kind.READ_STATE) {
                return new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                        new PackageStateData(true, true, false,
                                disabled.get() ? 3 : 0, suspended.get(), null, "PARSED"), 0);
            }
            if (op.kind == Operation.Kind.UNDO) disabled.set(false);
            if (op.kind == Operation.Kind.APPLY) suspended.set(true);
            return ExecResult.ok();
        });

        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);
        ManagedView view = ManagedView.build(new HiddenSet(), store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(view, FreezeMethod.SUSPEND,
                FreezeMethod.SUSPEND, Capabilities.fromUid(ChannelId.ROOT, 0));

        assertEquals(1, plan.affected.size());
        SwitchFreezeMethod.RunResult res = switcher.start(plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false), exec);
        assertTrue(res.awaitingDecision);
        assertEquals("UNCERTAIN", res.job.items.get(0).itemState);
        assertTrue(disabled.get());
        assertEquals(null, store.load().entries.get("com.uncertain").frozenBy);
    }
}
