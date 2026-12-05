package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ProtectedPackages;
import com.hai.helium.platform.PackageState;

import org.junit.Test;

import java.util.Collections;

public class MutationGuardTest {

    @Test
    public void readBranchAllowsHardAndQueryFailed() {
        ProtectedPackages.ProtectionSnapshot failedProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        assertTrue(MutationGuard.check(MutationGuard.OpKind.READ, "com.android.systemui", 0,
                true, failedProt, PackageState.Exists.PRESENT, null).allowed);
    }

    @Test
    public void undoBranchAllowsHardAndQueryFailedRejectsMissing() {
        ProtectedPackages.ProtectionSnapshot okProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), false);
        ProtectedPackages.ProtectionSnapshot failedProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        assertTrue(MutationGuard.check(MutationGuard.OpKind.UNDO, "com.android.systemui", 0,
                true, failedProt, PackageState.Exists.PRESENT, null).allowed);
        assertEquals(ActionStatus.TARGET_MISSING,
                MutationGuard.check(MutationGuard.OpKind.UNDO, "com.example.a", 0,
                        false, okProt, PackageState.Exists.MISSING, null).rejectStatus);
    }

    @Test
    public void applyBranchRejectsHardAndQueryFailed() {
        ProtectedPackages.ProtectionSnapshot okProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), false);
        ProtectedPackages.ProtectionSnapshot failedProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        assertEquals(ActionStatus.PROTECTED,
                MutationGuard.check(MutationGuard.OpKind.APPLY, "com.android.systemui", 0,
                        true, okProt, PackageState.Exists.PRESENT, null).rejectStatus);
        assertEquals(ActionStatus.PROTECTED_UNKNOWN,
                MutationGuard.check(MutationGuard.OpKind.APPLY, "com.example.a", 0,
                        false, failedProt, PackageState.Exists.PRESENT, null).rejectStatus);
    }

    @Test
    public void forceStopBranchRejectsHardAndQueryFailed() {
        ProtectedPackages.ProtectionSnapshot okProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), false);
        ProtectedPackages.ProtectionSnapshot failedProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), true);
        assertEquals(ActionStatus.PROTECTED,
                MutationGuard.check(MutationGuard.OpKind.FORCE_STOP, "com.android.systemui", 0,
                        true, okProt, PackageState.Exists.PRESENT, null).rejectStatus);
        assertEquals(ActionStatus.PROTECTED_UNKNOWN,
                MutationGuard.check(MutationGuard.OpKind.FORCE_STOP, "com.example.a", 0,
                        false, failedProt, PackageState.Exists.PRESENT, null).rejectStatus);
    }

    @Test
    public void userMismatchRejectedOnAllBranches() {
        ProtectedPackages.ProtectionSnapshot okProt = ProtectedPackages.ProtectionSnapshot.of(
                Collections.emptySet(), false);
        for (MutationGuard.OpKind kind : MutationGuard.OpKind.values()) {
            assertEquals(ActionStatus.USER_MISMATCH,
                    MutationGuard.check(kind, "com.example.a", 10,
                            false, okProt, PackageState.Exists.PRESENT, null).rejectStatus);
        }
    }
}
