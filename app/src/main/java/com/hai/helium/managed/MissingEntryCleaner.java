package com.hai.helium.managed;

import com.hai.helium.shortcut.IconCache;

import java.io.IOException;
import java.util.Collection;
import java.util.Objects;

/**
 * Q-M 缺失条目清理器（T4.13 / A-T02 / A-R02）。
 *
 * <p>负责清理 {@link ManagedStore} 条目、{@link IconCache} 图标缓存与固定快捷方式禁用；
 * 不直接调用 {@code ConfigStore.save}（该步骤由 P5 编排并入步骤③同一次保存）。
 */
public final class MissingEntryCleaner {

    public interface ShortcutDisabler {
        void disableForMissing(String pkg, int userId) throws IOException;
    }

    private final ManagedStore managedStore;
    private final IconCache iconCache;
    private final ShortcutDisabler shortcutDisabler;

    public MissingEntryCleaner(ManagedStore managedStore, IconCache iconCache, ShortcutDisabler shortcutDisabler) {
        this.managedStore = Objects.requireNonNull(managedStore, "managedStore");
        this.iconCache = iconCache;
        this.shortcutDisabler = shortcutDisabler;
    }

    public void clear(Collection<String> packages, int userId) throws IOException {
        if (packages == null || packages.isEmpty()) {
            return;
        }
        final long now = System.currentTimeMillis();
        managedStore.update(snap -> {
            ManagedStore.Snapshot.Builder b = snap.toBuilder();
            java.util.List<ManagedStore.PendingRetireRecord> nextPendingRetires =
                    new java.util.ArrayList<>(snap.pendingRetires);
            for (String pkg : packages) {
                if (pkg != null) {
                    b.removeEntry(pkg);
                    boolean exists = false;
                    for (ManagedStore.PendingRetireRecord r : nextPendingRetires) {
                        if (pkg.equals(r.pkg) && r.userId == userId) {
                            exists = true;
                            break;
                        }
                    }
                    if (!exists) {
                        nextPendingRetires.add(new ManagedStore.PendingRetireRecord(pkg, userId, now));
                    }
                }
            }
            b.replacePendingRetires(nextPendingRetires);
            return b.buildForCommit();
        });
        for (String pkg : packages) {
            if (pkg == null) {
                continue;
            }
            if (iconCache != null) {
                iconCache.remove(pkg, userId);
            }
            if (shortcutDisabler != null) {
                shortcutDisabler.disableForMissing(pkg, userId);
            }
        }
    }
}
