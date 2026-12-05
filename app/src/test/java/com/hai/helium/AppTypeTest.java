package com.hai.helium;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class AppTypeTest {

    @Test
    public void ordinaryAppIsUserApp() {
        assertEquals(AppType.USER, AppType.classify(false, false, false, false));
    }

    @Test
    public void systemFlagsEachIdentifySystemApps() {
        assertEquals(AppType.SYSTEM, AppType.classify(true, false, false, false));
        assertEquals(AppType.SYSTEM, AppType.classify(false, true, false, false));
    }

    @Test
    public void legacyModuleTakesPrecedenceOverSystemFlag() {
        assertEquals(AppType.MODULE, AppType.classify(true, false, true, false));
    }

    @Test
    public void modernModuleTakesPrecedenceOverUpdatedSystemFlag() {
        assertEquals(AppType.MODULE, AppType.classify(false, true, false, true));
    }
}
