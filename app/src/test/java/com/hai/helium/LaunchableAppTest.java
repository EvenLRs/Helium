package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

/**
 * 可启动应用模型测试。
 */
public class LaunchableAppTest {

    @Test
    public void resolvesLauncherComponent() {
        LaunchableApp app = new LaunchableApp("com.a", "示例", Arrays.asList("com.a/.Main"), null, AppType.USER);
        assertEquals("com.a/.Main", app.resolvedComponent());
        assertTrue(app.isLaunchable());
    }

    @Test
    public void fallsBackToProvidedComponent() {
        LaunchableApp app = new LaunchableApp("com.a", "示例", null, "com.a/.Fallback", AppType.SYSTEM);
        assertEquals("com.a/.Fallback", app.resolvedComponent());
        assertTrue(app.isLaunchable());
    }

    @Test
    public void noEntryMeansNotLaunchable() {
        LaunchableApp app = new LaunchableApp("com.a", "示例", null, null, AppType.USER);
        assertNull(app.resolvedComponent());
        assertFalse(app.isLaunchable());
    }

    @Test
    public void nullLabelBecomesEmpty() {
        LaunchableApp app = new LaunchableApp("com.a", null, null, null, AppType.USER);
        assertEquals("", app.label);
        assertEquals(Collections.emptyList(), app.launcherComponents);
    }

    @Test
    public void searchKeyIsLowercaseAndContainsBothFields() {
        LaunchableApp app = new LaunchableApp("com.Example.App", "微信", null, null, AppType.USER);
        String key = app.searchKey();
        assertEquals(key.toLowerCase(Locale.ROOT), key);
        assertTrue(key.contains("com.example.app"));
        assertTrue(key.contains("微信"));
    }
}
