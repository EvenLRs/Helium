package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 配置序列化往返测试。
 */
public class ConfigTest {

    @Test
    public void serializeIsSortedAndStable() {
        String raw = Config.serialize(Arrays.asList("com.c", "com.a", "com.b"));
        assertEquals("com.a\ncom.b\ncom.c", raw);
        // 输入顺序不同，输出必须一致。
        assertEquals(raw, Config.serialize(Arrays.asList("com.b", "com.c", "com.a")));
    }

    @Test
    public void serializeIgnoresNullBlankAndDuplicates() {
        assertEquals("com.a\ncom.b",
                Config.serialize(Arrays.asList("com.a", null, "  ", "com.b", "com.a", " com.b ")));
    }

    @Test
    public void serializeEmptyInputs() {
        assertEquals("", Config.serialize(null));
        assertEquals("", Config.serialize(new HashSet<String>()));
    }

    @Test
    public void deserializeHandlesNullEmptyAndNoise() {
        assertTrue(Config.deserialize(null).isEmpty());
        assertTrue(Config.deserialize("").isEmpty());
        assertTrue(Config.deserialize("\n\n  \n").isEmpty());
    }

    @Test
    public void deserializeTrimsAndDropsBlanks() {
        Set<String> parsed = Config.deserialize("com.a\n\n  com.b  \n   \ncom.a");
        assertEquals(2, parsed.size());
        assertTrue(parsed.contains("com.a"));
        assertTrue(parsed.contains("com.b"));
    }

    @Test
    public void roundTripIsLossless() {
        List<String> packages = Arrays.asList("com.x.y", "cn.example.app", "a.b.c");
        String raw = Config.serialize(packages);
        Set<String> parsed = Config.deserialize(raw);
        assertEquals(new HashSet<>(packages), parsed);
        // 二次往返必须完全一致。
        assertEquals(raw, Config.serialize(parsed));
    }

    @Test
    public void roundTripOfEmptySet() {
        assertEquals("", Config.serialize(Config.deserialize("")));
    }

    @Test
    public void normalizeRejectsBlank() {
        assertNull(Config.normalize(null));
        assertNull(Config.normalize(""));
        assertNull(Config.normalize("   "));
        assertEquals("com.a", Config.normalize("  com.a  "));
    }

    @Test
    public void keysAndDefaultsAreStable() {
        assertEquals("hide_app_icon", Config.PREFS_GROUP);
        assertEquals("hidden_packages", Config.KEY_HIDDEN_PACKAGES);
        assertEquals("schema_version", Config.KEY_SCHEMA_VERSION);
        assertEquals(1, Config.SCHEMA_VERSION);
        // 默认目标桌面不再作为作用域条目，仅用于识别/保护 HyperOS 桌面与刷新通知目标。
        assertEquals("com.miui.home", Config.DEFAULT_TARGET_LAUNCHER);
        assertFalse(Config.DEFAULT_TARGET_LAUNCHER.isEmpty());
    }
}
