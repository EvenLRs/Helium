package com.hai.helium.managed;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FreezeMethodTest {

    @Test
    public void capabilitiesMatchSpec() {
        assertFalse(FreezeMethod.DISABLE.needsRootClass());
        assertTrue(FreezeMethod.HIDE.needsRootClass());
        assertFalse(FreezeMethod.SUSPEND.needsRootClass());

        assertTrue(FreezeMethod.DISABLE.blocksBackground());
        assertTrue(FreezeMethod.HIDE.blocksBackground());
        assertFalse(FreezeMethod.SUSPEND.blocksBackground());

        for (FreezeMethod m : FreezeMethod.values()) {
            assertTrue(m.blocksNotifications());
        }
    }
}
