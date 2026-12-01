package com.hai.helium;

import org.junit.Test;

import static org.junit.Assert.*;

public class HomeCallerTest {
    @Test
    public void resolvesOnlyTheCurrentHomeWithAnUnambiguousUid() {
        assertEquals("com.example.home",
                HomeCaller.resolve(new String[]{"com.example.home"}, "com.example.home"));
        assertNull(HomeCaller.resolve(new String[]{"com.miui.home"}, null));
        assertNull(HomeCaller.resolve(new String[]{"com.miui.home"}, "com.example.home"));
        assertNull(HomeCaller.resolve(new String[]{"com.miui.home", "com.other"}, "com.miui.home"));
        assertNull(HomeCaller.resolve(null, "com.miui.home"));
    }

    @Test
    public void acceptsOnlyTheVerifiedUidAndConfigurationUser() {
        assertTrue(HomeCaller.matches(10152, 10152, 0, 0));
        assertFalse(HomeCaller.matches(10153, 10152, 0, 0));
        assertFalse(HomeCaller.matches(10152, 10152, 0, 10));
        assertFalse(HomeCaller.matches(10152, 10152, 0, null));
    }
}
