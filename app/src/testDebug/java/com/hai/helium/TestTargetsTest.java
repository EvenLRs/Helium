package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.action.FreezeEngine;
import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.action.QuarantineTracker;
import com.hai.helium.action.SwitchFreezeMethod;
import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class TestTargetsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void allowsOnlyThreeTestTargetPackagesAndUserZero() {
        assertTrue(TestTargets.isAllowed("com.hai.helium.testtarget.a", 0));
        assertTrue(TestTargets.isAllowed("com.hai.helium.testtarget.b", 0));
        assertTrue(TestTargets.isAllowed("com.hai.helium.testtarget.c", 0));

        assertFalse(TestTargets.isAllowed("com.hai.helium.testtarget.d", 0));
        assertFalse(TestTargets.isAllowed("com.android.settings", 0));
        assertFalse(TestTargets.isAllowed("com.hai.helium.testtarget.a", 10));
    }

    @Test
    public void switchMethodUndoFaultInjectionFailsAndLogs() throws Exception {
        List<String> logs = new ArrayList<>();
        UiSimulation sim = UiSimulation.Companion.fromRaw(
                null,
                "com.hai.helium.testtarget.a:UNDO,com.hai.helium.testtarget.b:UNDO",
                false,
                msg -> {
                    logs.add(msg);
                    return kotlin.Unit.INSTANCE;
                });
        assertTrue(logs.stream().anyMatch(m -> m.contains("HeliumFaultInject rules loaded:")));

        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.builder("com.hai.helium.testtarget.a")
                        .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE)
                        .applied(AppliedState.FROZEN).build())
                .buildForCommit());
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        settings.setFreezeMethod(FreezeMethod.DISABLE);
        QuarantineTracker q = new QuarantineTracker();
        OperationCoordinator coord = new OperationCoordinator(store, q, () -> 1000L);
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false), true);
        FreezeEngine engine = new FreezeEngine(coord, reader, q, () -> 1000L);
        SwitchFreezeMethod switcher = new SwitchFreezeMethod(coord, settings, engine, reader);

        FakeExecutor realExec = FakeExecutor.root();
        realExec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 3, false, null, "PARSED"), 0));
        PrivilegedExecutor wrapped = sim.wrapExecutor(realExec);

        ManagedView view = ManagedView.build(new HiddenSet(Collections.singletonList("com.hai.helium.testtarget.a")),
                store.load(), Collections.emptySet());
        SwitchFreezeMethod.Plan plan = SwitchFreezeMethod.plan(
                view, FreezeMethod.DISABLE, FreezeMethod.HIDE, realExec.capabilities());
        SwitchFreezeMethod.RunResult outcome = switcher.start(
                plan, 0, false,
                ProtectedPackages.ProtectionSnapshot.of(Collections.emptySet(), false),
                wrapped);

        assertEquals("AWAITING_DECISION", outcome.job.phase);
        assertTrue(logs.stream().anyMatch(m -> m.contains("Injected failure: pkg=com.hai.helium.testtarget.a op=UNDO")));
    }
}
