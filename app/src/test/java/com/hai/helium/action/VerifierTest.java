package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.exec.PackageStateData;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.platform.AppStateReader;

import org.junit.Test;

public class VerifierTest {

    @Test
    public void commandOkButStateUnchangedIsFailedUnchanged() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, false, false),
                true);
        ActionResult res = Verifier.verifyApply(FreezeMethod.DISABLE, "com.a", 0,
                reader, null, ExecResult.ok(), true);
        assertEquals(ActionStatus.FAILED_UNCHANGED, res.status);
        assertTrue(res.forceStopSentApplyFailed);
    }

    @Test
    public void commandFailedButTargetStateObservedIsUnknown() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 3, false, false),
                true);
        ActionResult res = Verifier.verifyApply(FreezeMethod.DISABLE, "com.a", 0,
                reader, null, ExecResult.of(ExecResult.Status.REJECTED, "err"), false);
        assertEquals(ActionStatus.UNKNOWN, res.status);
    }

    @Test
    public void suspendUndoStillSuspendedByOtherOwnerReportsDistinctStatus() {
        AppStateReader reader = new AppStateReader(
                pkg -> new AppStateReader.PublicQueryResult(true, true, true, 0, true, false),
                true);
        FakeExecutor exec = FakeExecutor.root();
        exec.setHandler(op -> new ExecResult(ExecResult.Status.OK, 0, "", "", -1,
                new PackageStateData(true, true, false, 0, true, "com.other.parental", "PARSED"), 0));

        ActionResult res = Verifier.verifyUndo(FreezeMethod.SUSPEND, "com.a", 0,
                reader, exec, ExecResult.ok());
        assertEquals(ActionStatus.STILL_SUSPENDED_OTHER_OWNER, res.status);
        assertFalse(res.launchableNow);
        assertFalse(res.attributed);
    }
}
