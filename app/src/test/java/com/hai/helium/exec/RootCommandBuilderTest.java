package com.hai.helium.exec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.List;

public class RootCommandBuilderTest {

    @Test
    public void buildsSingleSafelyQuotedCommandEquivalentToArgv() {
        for (OperationTable.OpCode op : OperationTable.OpCode.values()) {
            String pkg = op.requiresPackage ? "com.hai.helium.testtarget.a" : null;
            List<String> argv = OperationTable.buildArgv(op, pkg, 0);
            String cmd = RootCommandBuilder.buildSingleCommand(op, pkg, 0);

            assertFalse("Command must be single line", cmd.contains("\n"));
            assertFalse("Command must not contain unquoted semicolon", cmd.contains(";"));
            for (String token : argv) {
                assertTrue("Token must be single-quoted in command: " + token,
                        cmd.contains("'" + token + "'"));
            }
        }
    }

    @Test
    public void singleQuoteEscapesEmbeddedSingleQuotes() {
        assertEquals("'a'\\''b'", RootCommandBuilder.singleQuote("a'b"));
    }

    @Test
    public void rejectsShellMetacharactersInPackageName() {
        String[] bad = {"com.a;id", "com.a$(id)", "com.a`id`", "com.a\nid", "com.a|cat", "com.a b"};
        for (String pkg : bad) {
            try {
                RootCommandBuilder.buildSingleCommand(OperationTable.OpCode.DISABLE_USER, pkg, 0);
                fail("Expected IllegalArgumentException for " + pkg);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }
}
