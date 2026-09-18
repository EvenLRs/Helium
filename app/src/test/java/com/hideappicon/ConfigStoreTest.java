package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link ConfigStore} 的结构化保存 / 加载状态机测试。
 *
 * <p>使用 {@link FakeRemotePreferences} 模拟真实 service 语义：
 * 本地缓存先更新、远程 commit 可失败、失败后 getString 仍能读到未确认值。
 *
 * <p>重点覆盖 Leader 审计要求的序列：
 * 保存 commit 失败 + 补偿失败 → load / 重建 ConfigStore 后<b>仍</b>为未确认，
 * 镜像不被污染；只有一次<b>已确认成功的远程 commit</b>才解除未知。
 */
public class ConfigStoreTest {

    private static HiddenSet setOf(String... packages) {
        HiddenSet set = new HiddenSet();
        for (String pkg : packages) {
            set.add(pkg);
        }
        return set;
    }

    private static ConfigStore storeFor(FakeRemotePreferences remote, FakeSharedPreferences mirror) {
        return new ConfigStore(() -> remote, mirror);
    }

    private static String mirrorRaw(FakeSharedPreferences mirror) {
        Object value = mirror.data.get(Config.KEY_HIDDEN_PACKAGES);
        return value == null ? "" : (String) value;
    }

    private static String mirrorState(FakeSharedPreferences mirror) {
        Object value = mirror.data.get(ConfigStore.KEY_CONFIG_STATE);
        return value == null ? ConfigStore.STATE_CONFIRMED : (String) value;
    }

    // ------------------------------------------------------------------
    // save：成功
    // ------------------------------------------------------------------

    @Test
    public void successfulCommitUpdatesRemoteMirrorAndState() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        ConfigStore.SaveResult result = store.save(setOf("com.a", "com.b"));

        assertNull(result.message);
        assertTrue(result.isApplied());
        assertEquals("com.a\ncom.b", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
        assertEquals("com.a\ncom.b", mirrorRaw(mirror));
        assertEquals(ConfigStore.STATE_CONFIRMED, mirrorState(mirror));
    }

    // ------------------------------------------------------------------
    // save：写入失败 + 补偿成功
    // ------------------------------------------------------------------

    @Test
    public void commitFalseWithWorkingRestoreIsConfirmedRestore() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.remote.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);
        remote.failOnlyFirstCommit = true; // 首次（保存）失败，补偿 commit 成功

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.FAILED_RESTORED, result.status);
        assertFalse(result.isApplied());
        // 远程与本地都已恢复为修改前的值。
        assertEquals("com.old", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
        assertEquals("com.old", remote.local.get(Config.KEY_HIDDEN_PACKAGES));
        // 镜像保持最后确认值，状态回到已确认。
        assertEquals("com.old", mirrorRaw(mirror));
        assertEquals(ConfigStore.STATE_CONFIRMED, mirrorState(mirror));
        // 文案：确认恢复 + 桌面刷新效果未知；不承诺"桌面不会因此发生变化"。
        assertTrue(result.message.contains("已确认恢复"));
        assertTrue(result.message.contains("刷新效果未知"));
        assertFalse(result.message.contains("不会因此发生变化"));
        assertFalse(result.message.contains("桌面不会发生变化"));
    }

    @Test
    public void commitThrowWithWorkingRestoreIsConfirmedRestore() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.remote.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);
        remote.throwOnlyFirstCommit = true;

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.FAILED_RESTORED, result.status);
        assertEquals("com.old", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
        assertEquals(ConfigStore.STATE_CONFIRMED, mirrorState(mirror));
    }

    // ------------------------------------------------------------------
    // save：写入失败 + 补偿失败 → UNKNOWN，且跨重建保持
    // ------------------------------------------------------------------

    @Test
    public void unknownStateIsNotWashedOutByCacheReadOrRebuild() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.remote.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        // 第一步：建立已确认基线。
        assertTrue(store.save(setOf("com.a")).isApplied());
        assertEquals("com.a", mirrorRaw(mirror));

        // 第二步：保存失败且补偿也失败（commit false + 恢复 false）→ UNKNOWN。
        remote.failCommit = true;
        ConfigStore.SaveResult failed = store.save(setOf("com.b"));
        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, failed.status);
        assertTrue(failed.message.contains("未知"));
        assertFalse(failed.message.contains("不会因此发生变化"));
        // 镜像未被未确认缓存污染：仍是最后确认值。
        assertEquals("com.a", mirrorRaw(mirror));
        assertEquals(ConfigStore.STATE_UNCONFIRMED, mirrorState(mirror));

        // 第三步（关键）：补偿的 doUpdate 已把本地视图恢复为 com.a（真实语义下本地"看起来正常"），
        // getString 可正常读取——但 load() 不得把未知洗成 synced，也不得把任何缓存内容当权威写镜像。
        assertEquals("com.a", remote.local.get(Config.KEY_HIDDEN_PACKAGES));
        ConfigStore.Snapshot afterFailure = store.load();
        assertFalse(afterFailure.synced);
        assertTrue(afterFailure.degraded);
        assertTrue(afterFailure.unconfirmed);
        assertFalse(afterFailure.hidden.contains("com.b"));
        assertTrue(afterFailure.hidden.contains("com.a"));
        assertEquals("com.a", mirrorRaw(mirror));

        // 第四步：重建 ConfigStore / 新界面会话 —— 同一缓存对象，未知必须保持。
        ConfigStore rebuilt = storeFor(remote, mirror);
        ConfigStore.Snapshot afterRebuild = rebuilt.load();
        assertFalse(afterRebuild.synced);
        assertTrue(afterRebuild.unconfirmed);
        assertEquals(ConfigStore.STATE_UNCONFIRMED, mirrorState(mirror));
        assertEquals("com.a", mirrorRaw(mirror));

        // 第五步：恢复途径——一次已确认成功的远程 commit（重新提交用户意图）解除未知。
        remote.failCommit = false;
        assertTrue(rebuilt.save(setOf("com.a")).isApplied());
        ConfigStore.Snapshot confirmed = storeFor(remote, mirror).load();
        assertTrue(confirmed.synced);
        assertFalse(confirmed.unconfirmed);
        assertFalse(confirmed.degraded);
        assertTrue(confirmed.hidden.contains("com.a"));
    }

    @Test
    public void compensationFailureKeepsMirrorUnpollutedAcrossSaveLoadRebuild() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.remote.put(Config.KEY_HIDDEN_PACKAGES, "com.base");
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.base");
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore first = storeFor(remote, mirror);
        assertTrue(first.save(setOf("com.base")).isApplied());

        // 保存 + 补偿都失败 → UNKNOWN。
        remote.failCommit = true;
        ConfigStore.SaveResult result = first.save(setOf("com.new"));
        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, result.status);
        assertFalse(result.message.contains("不会因此发生变化"));
        assertFalse(result.message.contains("桌面不会发生任何变化"));
        assertEquals("com.base", mirrorRaw(mirror));

        // load + 重建后仍为未确认，镜像未被污染。
        ConfigStore second = storeFor(remote, mirror);
        ConfigStore.Snapshot snapshot = second.load();
        assertFalse(snapshot.synced);
        assertTrue(snapshot.unconfirmed);
        assertFalse(snapshot.hidden.contains("com.new"));
        assertEquals("com.base", mirrorRaw(mirror));
    }

    @Test
    public void unconfirmedCacheNeverUsedAsConfirmedPreviousRaw() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        // 基线确认。
        assertTrue(store.save(setOf("com.base")).isApplied());

        // 进入未知状态。
        remote.failCommit = true;
        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, store.save(setOf("com.new")).status);
        assertEquals("com.base", mirrorRaw(mirror));

        // 恢复框架可用：再保存另一个值；保存前缓存读回是污染值 com.new（本地 doUpdate 已写入），
        // 但 save 应正常工作并在成功后以新值为确认状态。
        remote.failCommit = false;
        assertTrue(store.save(setOf("com.next")).isApplied());
        assertEquals("com.next", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
        assertEquals("com.next", mirrorRaw(mirror));
        assertEquals(ConfigStore.STATE_CONFIRMED, mirrorState(mirror));
    }

    // ------------------------------------------------------------------
    // save：未连接（不写入、不改状态）
    // ------------------------------------------------------------------

    @Test
    public void unavailableRemoteYieldsNotConnectedAndKeepsState() {
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = new ConfigStore(() -> null, mirror);
        mirror.data.put(ConfigStore.KEY_CONFIG_STATE, ConfigStore.STATE_UNCONFIRMED);
        mirror.data.put(Config.KEY_HIDDEN_PACKAGES, "com.keep");

        ConfigStore.SaveResult result = store.save(setOf("com.a"));

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, result.status);
        assertTrue(result.message.contains("未保存"));
        assertFalse(result.isApplied());
        // 状态与镜像都不变。
        assertEquals(ConfigStore.STATE_UNCONFIRMED, mirrorState(mirror));
        assertEquals("com.keep", mirrorRaw(mirror));
    }

    @Test
    public void openThrowYieldsNotConnected() {
        ConfigStore store = new ConfigStore(() -> {
            throw new IllegalStateException("framework gone");
        }, new FakeSharedPreferences());

        ConfigStore.SaveResult result = store.save(setOf("com.a"));

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, result.status);
        assertTrue(result.message.contains("未保存"));
    }

    @Test
    public void getStringFailureBeforeWriteYieldsNotConnectedAndKeepsRemote() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.remote.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.failGetString = true;
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, result.status);
        assertEquals("com.old", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
    }

    // ------------------------------------------------------------------
    // load：确认状态下的正常与异常
    // ------------------------------------------------------------------

    @Test
    public void confirmedLoadFromFrameworkIsSyncedAndRefreshesMirror() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.a");
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        ConfigStore.Snapshot snapshot = store.load();

        assertTrue(snapshot.synced);
        assertFalse(snapshot.degraded);
        assertFalse(snapshot.unconfirmed);
        assertEquals(1, snapshot.hidden.size());
        assertEquals("com.a", mirrorRaw(mirror));
    }

    @Test
    public void frameworkNullPrefsIsMirrorWithoutDegraded() {
        ConfigStore store = new ConfigStore(() -> null, new FakeSharedPreferences());

        ConfigStore.Snapshot snapshot = store.load();

        assertFalse(snapshot.synced);
        assertFalse(snapshot.degraded);
    }

    @Test
    public void frameworkReadFailureIsMirrorSyncedFalseDegradedTrue() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.failGetString = true;
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        mirror.data.put(Config.KEY_HIDDEN_PACKAGES, "com.mirror");
        ConfigStore store = storeFor(remote, mirror);

        ConfigStore.Snapshot snapshot = store.load();

        assertEquals(1, snapshot.hidden.size());
        assertFalse(snapshot.synced);
        assertTrue(snapshot.degraded);
    }

    @Test
    public void reconnectWithSuccessfulCommitRecoversConfirmed() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.a");
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        // 读取失败 → 镜像 + 未知。
        remote.failGetString = true;
        assertFalse(store.load().synced);

        // 恢复：一次成功保存（远程 commit 成功）→ 确认状态解除。
        remote.failGetString = false;
        assertTrue(store.save(setOf("com.b")).isApplied());
        ConfigStore.Snapshot recovered = store.load();
        assertTrue(recovered.synced);
        assertFalse(recovered.unconfirmed);
        assertFalse(recovered.degraded);
        assertEquals(1, recovered.hidden.size());
        assertEquals("com.b", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
    }

    // ------------------------------------------------------------------
    // 端到端恢复路径：未确认 + 空镜像 → 重新提交空集
    // ------------------------------------------------------------------

    @Test
    public void unconfirmedEmptyMirrorSequenceClearsOnConfirmedCommitAndKeepsOnFailure() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore store = storeFor(remote, mirror);

        // 场景：最后确认为空集 → 发起隐藏 → 保存失败 + 补偿失败 → 未确认且镜像为空。
        assertTrue(store.save(setOf()).isApplied()); // 已确认空集基线
        remote.failCommit = true;
        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, store.save(setOf("com.x")).status);

        // 镜像为空 + 未确认（RestoreGate 决策此时允许提交空集——见 RestoreGateTest）。
        assertEquals(ConfigStore.STATE_UNCONFIRMED, mirrorState(mirror));
        assertEquals("", mirrorRaw(mirror));

        // 全部恢复提交失败：未知必须保留，镜像仍为空且不被污染。
        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, store.save(setOf()).status);
        assertEquals(ConfigStore.STATE_UNCONFIRMED, mirrorState(mirror));
        assertEquals("", mirrorRaw(mirror));
        assertFalse(store.load().synced);

        // 恢复途径：提交成功 → 清除未确认。
        remote.failCommit = false;
        assertTrue(store.save(setOf()).isApplied());
        assertEquals(ConfigStore.STATE_CONFIRMED, mirrorState(mirror));
        ConfigStore.Snapshot confirmed = store.load();
        assertTrue(confirmed.synced);
        assertFalse(confirmed.unconfirmed);
        assertTrue(confirmed.hidden.isEmpty());
        assertEquals("", remote.remote.get(Config.KEY_HIDDEN_PACKAGES));
    }

    // ------------------------------------------------------------------
    // 文案诚实性
    // ------------------------------------------------------------------

    @Test
    public void unknownStateNeverClaimsDesktopUnchanged() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        remote.remote.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.local.put(Config.KEY_HIDDEN_PACKAGES, "com.old");
        remote.failCommit = true;
        ConfigStore store = storeFor(remote, new FakeSharedPreferences());

        ConfigStore.SaveResult result = store.save(setOf("com.new"));

        assertEquals(ConfigStore.SaveStatus.UNKNOWN_STATE, result.status);
        assertTrue(result.message.contains("未知"));
        assertFalse(result.message.contains("不会因此发生变化"));
        assertFalse(result.message.contains("桌面不会发生任何变化"));
    }
}
