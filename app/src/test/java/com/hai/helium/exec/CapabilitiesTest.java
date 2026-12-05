package com.hai.helium.exec;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;

import org.junit.Test;

public class CapabilitiesTest {

    @Test
    public void uidZeroSupportsAllMethods() {
        Capabilities cap = Capabilities.fromUid(ChannelId.ROOT, 0);
        assertTrue(cap.supports(FreezeMethod.DISABLE));
        assertTrue(cap.supports(FreezeMethod.HIDE));
        assertTrue(cap.supports(FreezeMethod.SUSPEND));
        assertTrue(cap.forceStop);
    }

    @Test
    public void uid2000DoesNotSupportHide() {
        Capabilities cap = Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000);
        assertTrue(cap.supports(FreezeMethod.DISABLE));
        assertFalse(cap.supports(FreezeMethod.HIDE));
        assertTrue(cap.supports(FreezeMethod.SUSPEND));
        assertTrue(cap.forceStop);
    }

    @Test
    public void unknownUidSupportsNothing() {
        Capabilities cap = Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 10123);
        assertTrue(cap.methods.isEmpty());
        assertFalse(cap.forceStop);
    }
}
