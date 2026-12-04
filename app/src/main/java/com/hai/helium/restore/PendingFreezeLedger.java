package com.hai.helium.restore;

import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 待自动冻结台账（读写 {@link ManagedStore.Snapshot#pending}）。
 *
 * <p>所有写操作与 {@link SettingsStore#isAutoFreeze()} 对齐：关闭状态下 {@link #register} 永不写入。
 */
public final class PendingFreezeLedger {

    public static final String OVERDUE_PREFIX = "OVERDUE:";

    public interface ExistsChecker {
        boolean exists(String pkg);
    }

    private final ManagedStore store;
    private final SettingsStore settings;

    public PendingFreezeLedger(ManagedStore store, SettingsStore settings) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** 若 autoFreeze=true，幂等登记待冻结包；autoFreeze=false 返回 false 且零写入。 */
    public synchronized boolean register(String pkg, String trigger, long nowMs) throws IOException {
        return register(pkg, trigger, nowMs, nowMs, settings.getAutoFreezeEpoch());
    }

    public synchronized boolean register(String pkg,
                                         String trigger,
                                         long nowMs,
                                         long dueAtMs,
                                         long epoch) throws IOException {
        if (!settings.isAutoFreeze() || pkg == null || pkg.isEmpty()) {
            return false;
        }
        ManagedStore.Snapshot snap = store.load();
        ManagedEntry entry = snap.entries.get(pkg);
        if (entry != null && (entry.applied == AppliedState.EXTERNALLY_THAWED
                || entry.applied == AppliedState.UNKNOWN)) {
            return false;
        }
        Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
        if (byPkg.containsKey(pkg)) {
            return true;
        }
        byPkg.put(pkg, new ManagedStore.PendingRecord(
                pkg, nowMs, trigger, 0, null, dueAtMs, 0L, epoch, UUID.randomUUID().toString()));
        store.commit(snap.toBuilder().replacePending(new ArrayList<>(byPkg.values())).buildForCommit());
        return true;
    }

    /** N2：开启自动冻结时，把已处于 thawed 且仍存在的条目补登记进 pending[]。 */
    public synchronized int backfillThawed(Collection<ManagedEntry> entries,
                                         ExistsChecker existsChecker,
                                         long nowMs) throws IOException {
        if (!settings.isAutoFreeze() || entries == null || entries.isEmpty()) {
            return 0;
        }
        ManagedStore.Snapshot snap = store.load();
        Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
        int added = 0;
        for (ManagedEntry entry : entries) {
            if (entry == null || !entry.frozen || !entry.thawed
                    || entry.applied == AppliedState.EXTERNALLY_THAWED
                    || entry.applied == AppliedState.UNKNOWN) {
                continue;
            }
            if (existsChecker != null && !existsChecker.exists(entry.packageName)) {
                continue;
            }
            if (!byPkg.containsKey(entry.packageName)) {
                long dueAt = nowMs + LeavePolicy.DEFAULT_TIMER_INTERVAL_MS;
                byPkg.put(entry.packageName, new ManagedStore.PendingRecord(
                        entry.packageName, nowMs, "ENABLE_BACKFILL", 0, null,
                        dueAt, 0L, settings.getAutoFreezeEpoch(), UUID.randomUUID().toString()));
                added++;
            }
        }
        if (added > 0) {
            store.commit(snap.toBuilder().replacePending(new ArrayList<>(byPkg.values())).buildForCommit());
        }
        return added;
    }

    /** 幂等标记已有待办到期（离开 / 息屏），绝不为未登记或旧 epoch 的包新建条目。 */
    public synchronized boolean markDue(String pkg, String reason, long nowMs) throws IOException {
        return markDue(pkg, reason, nowMs, settings.getAutoFreezeEpoch());
    }

    public synchronized boolean markDue(String pkg, String reason, long nowMs, long expectedEpoch)
            throws IOException {
        return markDue(pkg, reason, nowMs, expectedEpoch, null);
    }

    public synchronized boolean markDue(String pkg, String reason, long nowMs,
                                        long expectedEpoch, String expectedPendingId)
            throws IOException {
        if (!settings.isAutoFreeze() || pkg == null || pkg.isEmpty()) {
            return false;
        }
        long currentEpoch = settings.getAutoFreezeEpoch();
        if (currentEpoch != expectedEpoch) {
            return false;
        }
        ManagedStore.Snapshot snap = store.load();
        ManagedEntry entry = snap.entries.get(pkg);
        if (entry != null && (entry.applied == AppliedState.EXTERNALLY_THAWED
                || entry.applied == AppliedState.UNKNOWN)) {
            return false;
        }
        Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
        ManagedStore.PendingRecord prev = byPkg.get(pkg);
        if (prev == null) {
            return false;
        }
        if (prev.epoch > 0 && prev.epoch != expectedEpoch) {
            return false;
        }
        if (expectedPendingId != null && !expectedPendingId.equals(prev.pendingId)) {
            return false;
        }
        long nextDue = prev.dueAtMs > 0 ? Math.min(prev.dueAtMs, nowMs) : nowMs;
        byPkg.put(pkg, new ManagedStore.PendingRecord(
                pkg, prev.sinceMs, reason != null ? reason : prev.trigger,
                prev.attempts, prev.deferReason, nextDue, prev.nextRetryAtMs,
                prev.epoch > 0 ? prev.epoch : expectedEpoch, prev.pendingId));
        store.commit(snap.toBuilder().replacePending(new ArrayList<>(byPkg.values())).buildForCommit());
        return true;
    }

    /** 将已有 pending 全部标为指定 trigger（如 BOOT_COMPLETED）。 */
    public synchronized void markAllDue(String reason) throws IOException {
        if (!settings.isAutoFreeze()) {
            return;
        }
        ManagedStore.Snapshot snap = store.load();
        if (snap.pending.isEmpty()) {
            return;
        }
        List<ManagedStore.PendingRecord> next = new ArrayList<>(snap.pending.size());
        for (ManagedStore.PendingRecord r : snap.pending) {
            next.add(new ManagedStore.PendingRecord(
                    r.pkg, r.sinceMs, reason, r.attempts, r.deferReason,
                    r.dueAtMs, r.nextRetryAtMs, r.epoch, r.pendingId));
        }
        store.commit(snap.toBuilder().replacePending(next).buildForCommit());
    }

    public synchronized void recordDefer(String pkg, String deferReason, int attempts) throws IOException {
        recordDefer(pkg, deferReason, attempts, 0L);
    }

    public synchronized void recordDefer(String pkg, String deferReason, int attempts, long nextRetryAtMs)
            throws IOException {
        recordDeferIfMatches(pkg, null, -1L, deferReason, attempts, nextRetryAtMs);
    }

    public synchronized boolean recordDeferIfMatches(String pkg,
                                                     String expectedPendingId,
                                                     long expectedEpoch,
                                                     String deferReason,
                                                     int attempts,
                                                     long nextRetryAtMs) throws IOException {
        ManagedStore.Snapshot snap = store.load();
        ManagedEntry entry = snap.entries.get(pkg);
        if (entry != null && (entry.applied == AppliedState.EXTERNALLY_THAWED
                || entry.applied == AppliedState.UNKNOWN)) {
            return false;
        }
        Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
        ManagedStore.PendingRecord prev = byPkg.get(pkg);
        if (prev == null) {
            return false;
        }
        if (expectedEpoch >= 0 && prev.epoch > 0 && prev.epoch != expectedEpoch) {
            return false;
        }
        if (expectedPendingId != null && !expectedPendingId.equals(prev.pendingId)) {
            return false;
        }
        byPkg.put(pkg, new ManagedStore.PendingRecord(
                prev.pkg, prev.sinceMs, prev.trigger, attempts, deferReason,
                prev.dueAtMs, nextRetryAtMs, prev.epoch, prev.pendingId));
        store.commit(snap.toBuilder().replacePending(new ArrayList<>(byPkg.values())).buildForCommit());
        return true;
    }

    public synchronized void remove(String pkg) throws IOException {
        removeIfMatches(pkg, null, -1L);
    }

    public synchronized boolean removeIfMatches(String pkg, String expectedPendingId, long expectedEpoch)
            throws IOException {
        if (pkg == null) {
            return false;
        }
        ManagedStore.Snapshot snap = store.load();
        List<ManagedStore.PendingRecord> next = new ArrayList<>();
        boolean removed = false;
        for (ManagedStore.PendingRecord r : snap.pending) {
            if (pkg.equals(r.pkg)
                    && (expectedPendingId == null || expectedPendingId.equals(r.pendingId))
                    && (expectedEpoch < 0 || r.epoch <= 0 || r.epoch == expectedEpoch)) {
                removed = true;
            } else {
                next.add(r);
            }
        }
        if (removed) {
            store.commit(snap.toBuilder().replacePending(next).buildForCommit());
        }
        return removed;
    }

    public synchronized void clearAll() throws IOException {
        ManagedStore.Snapshot snap = store.load();
        if (!snap.pending.isEmpty()) {
            store.commit(snap.toBuilder().replacePending(Collections.emptyList()).buildForCommit());
        }
    }

    public List<ManagedStore.PendingRecord> list() {
        return store.load().pending;
    }

    public static boolean isOverdue(ManagedStore.PendingRecord record) {
        return record != null && record.deferReason != null
                && record.deferReason.startsWith(OVERDUE_PREFIX);
    }

    private static Map<String, ManagedStore.PendingRecord> indexByPkg(List<ManagedStore.PendingRecord> list) {
        Map<String, ManagedStore.PendingRecord> map = new LinkedHashMap<>();
        for (ManagedStore.PendingRecord r : list) {
            if (r != null && r.pkg != null) {
                map.put(r.pkg, r);
            }
        }
        return map;
    }
}
