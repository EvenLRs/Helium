package com.hai.helium.action;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 进程内"正在冻结"的包跟踪。按包计数，多个来源重叠时不会提前清除。
 * 回调在内部锁内按发生顺序触发，监听方只应入队，不得阻塞。
 */
public final class FreezeProgressTracker {

    /** 某一时刻的不可变快照。 */
    public static final class Event {
        public final long seq;
        public final Set<String> activePackages;
        /** 非空表示该包刚结束一次冻结。 */
        public final String finishedPackage;
        public final ActionResult finishedResult;

        public Event(long seq, Set<String> activePackages, String finishedPackage, ActionResult finishedResult) {
            this.seq = seq;
            this.activePackages = activePackages;
            this.finishedPackage = finishedPackage;
            this.finishedResult = finishedResult;
        }
    }

    public interface Listener {
        void onFreezeProgress(Event event);
    }

    private final Map<String, Integer> activeCounts = new LinkedHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private long seq;

    /** 是否属于需要显示"冻结失败"徽记的明确终态失败。 */
    public static boolean isExplicitFreezeFailure(ActionResult result) {
        return result != null && !result.isSuccess()
                && result.status != ActionStatus.UNKNOWN
                && result.status != ActionStatus.TIMEOUT
                && result.status != ActionStatus.CHANNEL_LOST
                && result.status != ActionStatus.TARGET_MISSING;
    }

    public void markStarting(Collection<String> packages) {
        if (packages == null || packages.isEmpty()) return;
        synchronized (activeCounts) {
            for (String pkg : packages) activeCounts.merge(pkg, 1, Integer::sum);
            publish(null, null);
        }
    }

    public void markStarting(String pkg) {
        markStarting(Collections.singletonList(pkg));
    }

    public void markFinished(String pkg, ActionResult result) {
        synchronized (activeCounts) {
            decrement(pkg);
            publish(pkg, result);
        }
    }

    /** 批次提前中止时，为尚未完成的目标各撤销一次计数。 */
    public void clearPackages(Collection<String> packages) {
        if (packages == null || packages.isEmpty()) return;
        synchronized (activeCounts) {
            for (String pkg : packages) decrement(pkg);
            publish(null, null);
        }
    }

    public Set<String> activePackages() {
        synchronized (activeCounts) {
            return snapshot();
        }
    }

    /** 订阅时立即收到一次当前状态。 */
    public AutoCloseable observe(Listener listener) {
        synchronized (activeCounts) {
            listeners.add(listener);
            listener.onFreezeProgress(new Event(seq, snapshot(), null, null));
        }
        return () -> listeners.remove(listener);
    }

    private Set<String> snapshot() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(activeCounts.keySet()));
    }

    private void decrement(String pkg) {
        activeCounts.computeIfPresent(pkg, (key, count) -> count > 1 ? count - 1 : null);
    }

    private void publish(String finishedPackage, ActionResult result) {
        Event event = new Event(++seq, snapshot(), finishedPackage, result);
        for (Listener listener : listeners) {
            listener.onFreezeProgress(event);
        }
    }
}
