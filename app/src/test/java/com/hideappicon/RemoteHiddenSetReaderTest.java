package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link RemoteHiddenSetReader} 的异常不隐藏契约测试。
 *
 * <p>覆盖 Leader 审计要求的完整序列：
 * 先成功非空 → prefs 为 null / 读取异常 → 缓存清除、返回空集合 → 恢复读取。
 */
public class RemoteHiddenSetReaderTest {

    @Test
    public void successfulReadParsesAndCaches() {
        RemoteHiddenSetReader reader = new RemoteHiddenSetReader();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a\ncom.b");

        assertEquals(2, reader.current(prefs).size());
        assertEquals("com.a\ncom.b", reader.cachedRaw());
        assertEquals(2, reader.cachedSnapshot().size());
    }

    @Test
    public void repeatedReadReusesCacheWithoutReparsing() {
        RemoteHiddenSetReader reader = new RemoteHiddenSetReader();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a");

        reader.current(prefs);
        // 修改对象内容但保持原始串不变：不应重新解析（缓存命中）。
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a");
        assertEquals(1, reader.current(prefs).size());
    }

    @Test
    public void nullPrefsReturnsEmptyAndClearsPreviousCache() {
        RemoteHiddenSetReader reader = new RemoteHiddenSetReader();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a\ncom.b");
        assertEquals(2, reader.current(prefs).size());

        // 框架断连：prefs 为 null —— 必须不隐藏，并清除旧缓存。
        assertEquals(0, reader.current(null).size());
        assertTrue(reader.cachedSnapshot().isEmpty());
        assertEquals(null, reader.cachedRaw());
    }

    @Test
    public void readExceptionReturnsEmptyAndClearsPreviousCache() {
        RemoteHiddenSetReader reader = new RemoteHiddenSetReader();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a\ncom.b");
        assertEquals(2, reader.current(prefs).size());

        prefs.failGetString = true;
        assertEquals(0, reader.current(prefs).size());
        assertTrue(reader.cachedSnapshot().isEmpty());

        // 恢复读取：失败解除后应重新解析并回到非空。
        prefs.failGetString = false;
        assertEquals(2, reader.current(prefs).size());
        assertEquals("com.a\ncom.b", reader.cachedRaw());
    }

    @Test
    public void rawValueChangeTriggersReparse() {
        RemoteHiddenSetReader reader = new RemoteHiddenSetReader();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a");
        assertEquals(1, reader.current(prefs).size());

        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, "");
        assertEquals(0, reader.current(prefs).size());
        assertEquals("", reader.cachedRaw());
    }

    @Test
    public void nullRawTreatedAsEmpty() {
        RemoteHiddenSetReader reader = new RemoteHiddenSetReader();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        // getString 实现：值缺失时返回默认值；模拟实现返回 null 的分支用 fail 触发不到，
        // 这里用显式 null 值覆盖（假实现 putString(null) 后读回 null）。
        prefs.data.put(Config.KEY_HIDDEN_PACKAGES, null);
        assertEquals(0, reader.current(prefs).size());
    }
}
