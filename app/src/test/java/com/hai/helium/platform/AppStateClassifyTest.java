package com.hai.helium.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.FreezeMethod;

import org.junit.Test;

public class AppStateClassifyTest {

    @Test
    public void installedAndHiddenIsPresentAndHidden() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, true, true, 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, true, 0, false, null, "PARSED"), 0));

        PackageState state = reader.read("com.a", 0, exec);
        assertEquals(PackageState.Exists.PRESENT, state.exists);
        assertTrue(state.hidden);
        assertTrue(state.activeFreezeKinds.contains(FreezeMethod.HIDE));
    }

    @Test
    public void uninstalledForUserEvenWithKeepDataIsMissing() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, true, false, 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, false, false, 0, false, null, "PARSED"), 0));

        PackageState state = reader.read("com.a", 0, exec);
        assertEquals(PackageState.Exists.MISSING, state.exists);
        assertFalse(state.installedFlag);
    }

    @Test
    public void channelFailureOnReadReturnsAmbiguousNeverMissing() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(false, false, false, 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> ExecResult.of(ExecResult.Status.CHANNEL_LOST, "lost"));

        PackageState state = reader.read("com.a", 0, exec);
        assertEquals(PackageState.Exists.AMBIGUOUS, state.exists);
        assertTrue(state.readFailed);
    }

    @Test
    public void publicAndPrivilegedMismatchReturnsAmbiguous() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, false, false, 0, false, null, "PARSED"), 0));

        PackageState state = reader.read("com.a", 0, exec);
        assertEquals(PackageState.Exists.AMBIGUOUS, state.exists);
    }
}
