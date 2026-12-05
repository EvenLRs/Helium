package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import com.hai.helium.managed.FreezeMethod;

import org.junit.Test;

public class PmCommandsTest {

    @Test
    public void buildsCommandsForAllMethodsAndUndoVariants() {
        assertEquals(OperationTable.OpCode.DISABLE_USER,
                PmCommands.apply(FreezeMethod.DISABLE, "com.a", 0).toOpCode());
        assertEquals(OperationTable.OpCode.DEFAULT_STATE,
                PmCommands.undo(FreezeMethod.DISABLE, "com.a", 0, 0).toOpCode());
        assertEquals(OperationTable.OpCode.ENABLE,
                PmCommands.undo(FreezeMethod.DISABLE, "com.a", 0, 1).toOpCode());
        assertEquals(OperationTable.OpCode.ENABLE,
                PmCommands.undo(FreezeMethod.DISABLE, "com.a", 0, null).toOpCode());
        assertEquals(OperationTable.OpCode.HIDE,
                PmCommands.apply(FreezeMethod.HIDE, "com.a", 0).toOpCode());
        assertEquals(OperationTable.OpCode.UNHIDE,
                PmCommands.undo(FreezeMethod.HIDE, "com.a", 0, null).toOpCode());
        assertEquals(OperationTable.OpCode.SUSPEND,
                PmCommands.apply(FreezeMethod.SUSPEND, "com.a", 0).toOpCode());
        assertEquals(OperationTable.OpCode.UNSUSPEND,
                PmCommands.undo(FreezeMethod.SUSPEND, "com.a", 0, null).toOpCode());
        assertEquals(OperationTable.OpCode.FORCE_STOP,
                PmCommands.forceStop("com.a", 0).toOpCode());
    }

    @Test
    public void rejectsNonZeroUserAndResolvesUserFromUid() {
        assertEquals(0, UserResolver.resolveUserId(() -> 10234));
        assertEquals(10, UserResolver.resolveUserId(() -> 1010234));
        assertEquals(-1, UserResolver.resolveUserId(() -> -1));
        assertEquals(-1, UserResolver.resolveUserId(null));

        try {
            PmCommands.apply(FreezeMethod.DISABLE, "com.a", 10);
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
