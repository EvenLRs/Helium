package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.hai.helium.exec.ExecResult;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.managed.ProtectedPackages;

import org.junit.Test;

import java.util.Collections;

public class ForceStopResultTest {

    @Test
    public void hardProtectedAndQueryFailedReturnRejectedProtectedWithZeroCommands() {
        ForceStopAction action = new ForceStopAction();
        FakeExecutor exec = FakeExecutor.root();

        ProtectedPackages.ProtectionSnapshot hard = ProtectedPackages.ProtectionSnapshot.of(
                Collections.singleton("com.android.systemui"), false);
        ForceStopAction.Outcome hardRes = action.run("com.android.systemui", 0, true, hard, exec);
        assertEquals(ForceStopAction.ResultStatus.REJECTED_PROTECTED, hardRes.status);

        ProtectedPackages.ProtectionSnapshot failedProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        ForceStopAction.Outcome protFailRes = action.run("com.example.a", 0, false, failedProt, exec);
        assertEquals(ForceStopAction.ResultStatus.REJECTED_PROTECTED, protFailRes.status);

        assertTrue(exec.recorded().isEmpty());
    }

    @Test
    public void okTimeoutAndRejectedMapToSentUnconfirmedAndFailed() {
        ForceStopAction action = new ForceStopAction();
        ProtectedPackages.ProtectionSnapshot okProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), false);
        FakeExecutor exec = FakeExecutor.root();

        assertEquals(ForceStopAction.ResultStatus.SENT,
                action.run("com.example.a", 0, false, okProt, exec).status);

        exec.setHandler(op -> ExecResult.of(ExecResult.Status.TIMEOUT, "timeout"));
        assertEquals(ForceStopAction.ResultStatus.UNCONFIRMED,
                action.run("com.example.a", 0, false, okProt, exec).status);

        exec.setHandler(op -> ExecResult.of(ExecResult.Status.REJECTED, "err"));
        assertEquals(ForceStopAction.ResultStatus.FAILED,
                action.run("com.example.a", 0, false, okProt, exec).status);
    }
}
