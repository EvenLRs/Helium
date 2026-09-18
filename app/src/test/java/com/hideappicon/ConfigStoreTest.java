package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link ConfigStore} 的结构化保存 / 加载状态机测试。
 *
 * <p>覆盖 Leader 审计要求：commit=false、写入异常、补偿 commit=false / 异常、
 * 重连恢复；镜像回读不作为远程确认；失败后 load 不得伪装 synced=true。
 */
public class ConfigStoreTest {

    private interface RemoteSetup {
        void apply(FakeSharedPreferences remote);
    }

    private static FakeSharedPreferences remoteWith(RemoteSetup setup) {
        FakeSharedPreferences remote = new FakeSharedPreferences();
        if (setup != null) {
            setup.apply(remote);
        }
        return remote;
    }

    private static ConfigStore storeFor(FakeSharedPreferences remote, FakeSharedPreferences mirror) {
        return new ConfigStore(() -> remote, mirror);
    }

    private static HiddenSet setOf(String... packages) {
        HiddenSet set = new HiddenSet();
        for (String pkg : packages) {
            set.add(pkg);
        }
        return set;
    }

    // ------------------------------------------------------------------
    // save
    // ------------------------------------------------------------------

    @Test
    public void unavailableRemoteYieldsNotConnectedAndWritesNothing() {
        ConfigStore store = new ConfigStore(() -> null, new FakeSharedPreferences());
        ConfigStore.SaveResult result = store.save(setOf("com.a"));

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, result.status);
        assertTrue(result.message.contains("未保存"));
        assertFalse(result.isApplied());
    }

    @Test
    public void openThrowsYieldsNotConnectedAndWritesNothing() {
        ConfigStore store = new ConfigStore(() -> {
            throw new IllegalStateException("framework gone");
        }, new FakeSharedPreferences());
        ConfigStore.SaveResult result = store.save(setOf("com.a"));

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, result.status);
        assertTrue(result.message.contains("未保存"));
    }

    @Test
    public void successfulCommitReturnsSuccessAndUpdatesMirror() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, ""));
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        ConfigStore.SaveResult result = store.save(setOf("com.a", "com.b"));

        assertNull(result.message);
        assertTrue(result.isApplied());
        assertEquals("com.a\ncom.b", remote.data.get(Config.KEY_HIDDEN_PACKAGES));
        assertEquals(Config.SCHEMA_VERSION, remote.data.get(Config.KEY_SCHEMA_VERSION));
        assertEquals("com.a\ncom.b", mirror.data.get(Config.KEY_HIDDEN_PACKAGES));
    }

    @Test
    public void commitFalseIsCompensatedWithRemoteRestored() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.old"));
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);
        // 首次 commit 失败；补偿 commit 可用。
        remote.failOnlyFirstCommit = true;

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.FAILED_COMPENSATED, result.status);
        assertFalse(result.isApplied());
        // 远程必须已恢复为修改前的值。
        assertEquals("com.old", remote.data.get(Config.KEY_HIDDEN_PACKAGES));
        // 失败不得写镜像。
        assertTrue(mirror.data.isEmpty());
        assertTrue(result.message.contains("恢复为修改前的值"));
    }

    @Test
    public void rollbackCommitFalseIsUnknownState() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.old"));
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());
        // 保存 commit 与补偿 commit 都失败 → 状态未知。
        remote.failCommit = true;

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, result.status);
        assertTrue(result.message.contains("未知"));
        assertFalse(result.message.contains("不会发生变化"));
    }

    @Test
    public void commitThrowTriggersCompensation() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.old"));
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());
        remote.throwOnlyFirstCommit = true;

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.FAILED_COMPENSATED, result.status);
        // 远程已恢复。
        assertEquals("com.old", remote.data.get(Config.KEY_HIDDEN_PACKAGES));
    }

    @Test
    public void rollbackThrowIsUnknownState() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.old"));
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());
        remote.throwCommit = true;

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, result.status);
        assertTrue(result.message.contains("未知"));
    }

    @Test
    public void getStringFailureBeforeWriteYieldsNotConnected() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.old"));
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());
        remote.failGetString = true;

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, result.status);
        // 未发生写入：数据保持原状。
        assertEquals("com.old", remote.data.get(Config.KEY_HIDDEN_PACKAGES));
    }

    // ------------------------------------------------------------------
    // load
    // ------------------------------------------------------------------

    @Test
    public void loadFromFrameworkIsSyncedAndRefreshesMirror() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a"));
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        ConfigStore.Snapshot snapshot = store.load();

        assertTrue(snapshot.synced);
        assertFalse(snapshot.degraded);
        assertEquals(1, snapshot.hidden.size());
        assertEquals("com.a", mirror.data.get(Config.KEY_HIDDEN_PACKAGES));
    }

    @Test
    public void frameworkNullPrefsIsMirrorWithoutDegraded() {
        // null prefs == 框架声明不可用（等价未连接）：镜像 + 未同步，但不是读取异常。
        ConfigStore store = new ConfigStore(() -> null, new FakeSharedPreferences());

        ConfigStore.Snapshot snapshot = store.load();

        assertFalse(snapshot.synced);
        assertFalse(snapshot.degraded);
    }

    @Test
    public void sourceThrowIsMirrorSyncedFalseDegradedTrue() {
        ConfigStore store = new ConfigStore(() -> {
            throw new IllegalStateException("service broken");
        }, new FakeSharedPreferences());

        ConfigStore.Snapshot snapshot = store.load();

        assertFalse(snapshot.synced);
        assertTrue(snapshot.degraded);
    }

    @Test
    public void frameworkReadFailureIsMirrorSyncedFalseDegradedTrue() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a"));
        remote.failGetString = true;
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        mirror.data.put(Config.KEY_HIDDEN_PACKAGES, "com.mirror");
        ConfigStore store = storeFor(remote, mirror);

        ConfigStore.Snapshot snapshot = store.load();

        // 镜像内容被展示，但绝不能标记为已同步。
        assertEquals(1, snapshot.hidden.size());
        assertFalse(snapshot.synced);
        assertTrue(snapshot.degraded);
    }

    @Test
    public void reconnectRecoversSyncedAndClearsDegraded() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.a"));
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());

        // 第一次：框架读取失败 → 镜像 + 未知。
        remote.failGetString = true;
        ConfigStore.Snapshot degradedSnapshot = store.load();
        assertFalse(degradedSnapshot.synced);
        assertTrue(degradedSnapshot.degraded);

        // 重连恢复：一次成功读取即恢复同步并清除 degraded。
        remote.failGetString = false;
        ConfigStore.Snapshot recovered = store.load();
        assertTrue(recovered.synced);
        assertFalse(recovered.degraded);
        assertEquals(1, recovered.hidden.size());
    }

    // ------------------------------------------------------------------
    // 断连后保存语义
    // ------------------------------------------------------------------

    @Test
    public void unknownStateNeverClaimsDesktopUnchanged() {
        FakeSharedPreferences remote = remoteWith(r -> r.data.put(Config.KEY_HIDDEN_PACKAGES, "com.old"));
        remote.failCommit = true;
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        // 状态未知时文案必须诚实：不得出现任何"已回滚 / 桌面不会变化"的确定表述，
        // 只允许"无法确认 / 未知"这类条件句。
        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, result.status);
        assertTrue(result.message.contains("未知"));
        assertFalse(result.message.contains("不会因此发生变化"));
        assertFalse(result.message.contains("桌面不会发生任何变化"));
    }
}
