package com.hai.helium;

import org.junit.Test;
import java.util.Set;

import static org.junit.Assert.assertEquals;

public class RefreshDeltaTest {
    @Test
    public void includesBothNewAndRestoredPackages() {
        assertEquals(Set.of("com.hide", "com.restore"),
                RefreshDelta.between(Set.of("com.restore", "com.same"),
                        Set.of("com.hide", "com.same")));
    }

    @Test
    public void rapidToggleBackToBaselineNeedsNoNotification() {
        assertEquals(Set.of(), RefreshDelta.between(Set.of("com.same"), Set.of("com.same")));
    }
}
