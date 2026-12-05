package com.hai.helium.restore;

import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.PendingFreeze;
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
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 待自动冻结台账（读写 {@link ManagedStore.Snapshot#pending}），包含氦临时解冻和外部解冻（005）。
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
        boolean[] accepted = {false};
        updatePending(snap -> {
            if (!settings.isAutoFreeze() || settings.getAutoFreezeEpoch() != epoch || isUnknown(snap, pkg)) {
                return null;
            }
            accepted[0] = true;
            Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
            if (byPkg.containsKey(pkg)) {
                return null;
            }
            byPkg.put(pkg, new ManagedStore.PendingRecord(
                    pkg, nowMs, trigger, 0, null, dueAtMs, 0L, epoch, UUID.randomUUID().toString()));
            return new ArrayList<>(byPkg.values());
        });
        return accepted[0];
    }

    /** N2：开启自动冻结时，补登记仍存在的临时解冻和外部解冻条目。 */
    public synchronized int backfillThawed(Collection<ManagedEntry> entries,
                                           ExistsChecker existsChecker,
                                           long nowMs) throws IOException {
        return addMissing(entries, PendingFreeze::isPending, "ENABLE_BACKFILL", existsChecker, nowMs);
    }

    /** 登记本次或此前检测到的外部解冻条目，保留已有待办及退避状态。 */
    public synchronized int registerExternallyThawed(Collection<ManagedEntry> entries,
                                                      ExistsChecker existsChecker,
                                                      long nowMs) throws IOException {
        Objects.requireNonNull(existsChecker, "existsChecker");
        return addMissing(entries, entry -> entry != null && entry.frozen
                && entry.applied == AppliedState.EXTERNALLY_THAWED, "EXTERNAL_THAW", existsChecker, nowMs);
    }

    private int addMissing(Collection<ManagedEntry> entries,
                           Predicate<ManagedEntry> eligible,
                           String trigger,
                           ExistsChecker existsChecker,
                           long nowMs) throws IOException {
        long epoch = settings.getAutoFreezeEpoch();
        if (!settings.isAutoFreeze() || entries == null || entries.isEmpty()) {
            return 0;
        }
        Map<String, ManagedStore.PendingRecord> original = indexByPkg(store.load().pending);
        List<String> candidates = new ArrayList<>();
        for (ManagedEntry entry : entries) {
            if (eligible.test(entry) && !original.containsKey(entry.packageName)
                    && (existsChecker == null || existsChecker.exists(entry.packageName))) {
                candidates.add(entry.packageName);
            }
        }
        if (candidates.isEmpty()) {
            return 0;
        }
        int[] added = {0};
        updatePending(snapshot -> {
            if (!settings.isAutoFreeze() || settings.getAutoFreezeEpoch() != epoch) {
                return null;
            }
            Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snapshot.pending);
            for (String pkg : candidates) {
                if (!byPkg.containsKey(pkg) && eligible.test(snapshot.entries.get(pkg))) {
                    byPkg.put(pkg, new ManagedStore.PendingRecord(pkg, nowMs, trigger, 0, null,
                            nowMs + LeavePolicy.DEFAULT_TIMER_INTERVAL_MS, 0L, epoch,
                            UUID.randomUUID().toString()));
                    added[0]++;
                }
            }
            return added[0] == 0 ? null : new ArrayList<>(byPkg.values());
        });
        return added[0];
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
        return updatePending(snap -> {
            if (!settings.isAutoFreeze() || settings.getAutoFreezeEpoch() != expectedEpoch
                    || isUnknown(snap, pkg)) {
                return null;
            }
            Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
            ManagedStore.PendingRecord prev = byPkg.get(pkg);
            if (!matches(prev, expectedPendingId, expectedEpoch)) {
                return null;
            }
            long nextDue = prev.dueAtMs > 0 ? Math.min(prev.dueAtMs, nowMs) : nowMs;
            byPkg.put(pkg, new ManagedStore.PendingRecord(
                    pkg, prev.sinceMs, reason != null ? reason : prev.trigger,
                    prev.attempts, prev.deferReason, nextDue, prev.nextRetryAtMs,
                    prev.epoch > 0 ? prev.epoch : expectedEpoch, prev.pendingId));
            return new ArrayList<>(byPkg.values());
        });
    }

    /** 将已有 pending 全部标为指定 trigger（如 BOOT_COMPLETED）。 */
    public synchronized void markAllDue(String reason) throws IOException {
        if (!settings.isAutoFreeze()) {
            return;
        }
        updatePending(snap -> {
            if (!settings.isAutoFreeze() || snap.pending.isEmpty()) {
                return null;
            }
            List<ManagedStore.PendingRecord> next = new ArrayList<>(snap.pending.size());
            for (ManagedStore.PendingRecord r : snap.pending) {
                next.add(new ManagedStore.PendingRecord(
                        r.pkg, r.sinceMs, reason, r.attempts, r.deferReason,
                        r.dueAtMs, r.nextRetryAtMs, r.epoch, r.pendingId));
            }
            return next;
        });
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
        return updatePending(snap -> {
            if (isUnknown(snap, pkg)) {
                return null;
            }
            Map<String, ManagedStore.PendingRecord> byPkg = indexByPkg(snap.pending);
            ManagedStore.PendingRecord prev = byPkg.get(pkg);
            if (!matches(prev, expectedPendingId, expectedEpoch)) {
                return null;
            }
            byPkg.put(pkg, new ManagedStore.PendingRecord(
                    prev.pkg, prev.sinceMs, prev.trigger, attempts, deferReason,
                    prev.dueAtMs, nextRetryAtMs, prev.epoch, prev.pendingId));
            return new ArrayList<>(byPkg.values());
        });
    }

    public synchronized void remove(String pkg) throws IOException {
        removeIfMatches(pkg, null, -1L);
    }

    public synchronized boolean removeIfMatches(String pkg, String expectedPendingId, long expectedEpoch)
            throws IOException {
        if (pkg == null) {
            return false;
        }
        return updatePending(snap -> {
            List<ManagedStore.PendingRecord> next = new ArrayList<>(snap.pending);
            boolean removed = next.removeIf(r -> pkg.equals(r.pkg) && matches(r, expectedPendingId, expectedEpoch));
            return removed ? next : null;
        });
    }

    public synchronized void clearAll() throws IOException {
        updatePending(snap -> snap.pending.isEmpty() ? null : Collections.emptyList());
    }

    private boolean updatePending(Function<ManagedStore.Snapshot, List<ManagedStore.PendingRecord>> edit)
            throws IOException {
        boolean[] changed = {false};
        try {
            store.update(snap -> {
                List<ManagedStore.PendingRecord> next = edit.apply(snap);
                if (next == null) {
                    return null;
                }
                changed[0] = true;
                return snap.toBuilder().replacePending(next).buildForCommit();
            });
        } catch (ManagedStore.ReadOnlyStoreException ignored) {
            return false;
        }
        return changed[0];
    }

    private static boolean isUnknown(ManagedStore.Snapshot snap, String pkg) {
        ManagedEntry entry = snap.entries.get(pkg);
        return entry != null && entry.applied == AppliedState.UNKNOWN;
    }

    private static boolean matches(ManagedStore.PendingRecord record, String pendingId, long epoch) {
        return record != null
                && (pendingId == null || pendingId.equals(record.pendingId))
                && (epoch < 0 || record.epoch <= 0 || record.epoch == epoch);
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
