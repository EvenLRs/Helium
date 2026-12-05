package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.List;

public class OperationTableTest {

    @Test
    public void rootAndShizukuBuildEquivalentCommands() {
        List<String> argv = OperationTable.buildArgv(
                OperationTable.OpCode.DISABLE_USER, "com.example.app", 0);
        assertEquals(5, argv.size());
        assertEquals("pm", argv.get(0));
        assertEquals("disable-user", argv.get(1));
        assertEquals("--user", argv.get(2));
        assertEquals("0", argv.get(3));
        assertEquals("com.example.app", argv.get(4));

        String single = RootCommandBuilder.buildSingleCommand(
                OperationTable.OpCode.DISABLE_USER, "com.example.app", 0);
        assertEquals("'pm' 'disable-user' '--user' '0' 'com.example.app'", single);
        assertFalse(single.contains("\n"));
    }

    @Test
    public void rejectsInjectionAndMalformedPackageNames() {
        String[] bad = {
                "", " ", null, "..", "com..a",
                "com.a;rm -rf /", "com.a$(id)", "com.a`id`", "com.a\nid", "com.a && echo"
        };
        for (String pkg : bad) {
            OperationTable.ValidationResult res = OperationTable.validate(
                    OperationTable.OpCode.DISABLE_USER.code, pkg, 0, 0, null);
            assertFalse("Should reject: " + pkg, res.ok);
            assertEquals(PrivResult.OUTCOME_REJECTED, res.rejectOutcome);
        }
    }

    @Test
    public void rejectsNonZeroUserAndUnknownOpAndExtraPkgOnGrant() {
        assertEquals(PrivResult.OUTCOME_USER_MISMATCH,
                OperationTable.validate(OperationTable.OpCode.DISABLE_USER.code, "com.a", 10, 0, null).rejectOutcome);
        assertEquals(PrivResult.OUTCOME_UNSUPPORTED,
                OperationTable.validate(999, "com.a", 0, 0, null).rejectOutcome);
        assertEquals(PrivResult.OUTCOME_REJECTED,
                OperationTable.validate(OperationTable.OpCode.GRANT_USAGE_ACCESS.code, "com.evil", 0, 0, null).rejectOutcome);
        assertEquals(PrivResult.OUTCOME_REJECTED,
                OperationTable.validate(OperationTable.OpCode.PROBE_ID.code, "com.evil", 0, 0, null).rejectOutcome);
    }

    @Test
    public void staticHardProtectionBlocksOnlyApplyAndForceStopNotReadOrUndo() {
        String protectedPkg = "com.android.systemui";
        assertEquals(PrivResult.OUTCOME_PROTECTED,
                OperationTable.validate(OperationTable.OpCode.DISABLE_USER.code, protectedPkg, 0, 0, null).rejectOutcome);
        assertEquals(PrivResult.OUTCOME_PROTECTED,
                OperationTable.validate(OperationTable.OpCode.FORCE_STOP.code, protectedPkg, 0, 0, null).rejectOutcome);

        // R10: READ & UNDO must NOT be blocked by static hard-protected list
        assertTrue(OperationTable.validate(OperationTable.OpCode.READ_PACKAGE_STATE.code, protectedPkg, 0, 0, null).ok);
        assertTrue(OperationTable.validate(OperationTable.OpCode.ENABLE.code, protectedPkg, 0, 0, null).ok);
        assertTrue(OperationTable.validate(OperationTable.OpCode.UNHIDE.code, protectedPkg, 0, 0, null).ok);
    }

    @Test
    public void aidlHasNoRawStringCommandMethod() {
        for (Method m : IPrivilegedService.class.getDeclaredMethods()) {
            for (Class<?> param : m.getParameterTypes()) {
                assertFalse("AIDL must not accept raw String command", param == String.class);
            }
        }
    }
}
