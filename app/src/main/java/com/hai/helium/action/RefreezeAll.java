package com.hai.helium.action;

import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedView;
import com.hai.helium.managed.PendingFreeze;
import com.hai.helium.managed.ProtectedPackages;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 一键冻结纳入氦临时解冻和被外部解冻的应用（005），使用当前全局方式。
 * 冻结前在包锁内重读待办状态。HARD 保护不依赖系统应用分类。
 */
public final class RefreezeAll {

    public static final class BatchOutcome {
        public final List<ActionResult> results;
        public final int succeeded;
        public final int failed;

        public BatchOutcome(List<ActionResult> results) {
            this.results = Collections.unmodifiableList(new ArrayList<>(results));
            int ok = 0;
            int fail = 0;
            for (ActionResult r : results) {
                if (r.isSuccess()) ok++;
                else fail++;
            }
            this.succeeded = ok;
            this.failed = fail;
        }
    }

    /** 逐包进度回调，均在执行线程触发。 */
    public interface ProgressListener {
        default void onBatchStarting(List<String> targetPackages) {}

        default void onPackageStarting(String pkg) {}

        /** result 为 null 表示批次异常中止，该目标未完成。 */
        default void onPackageFinished(String pkg, ActionResult result) {}
    }

    private final FreezeEngine engine;

    public RefreezeAll(FreezeEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    public BatchOutcome execute(ManagedView view,
                                int userId,
                                FreezeMethod globalMethod,
                                boolean forceStopOnFreeze,
                                ProtectedPackages.ProtectionSnapshot protection,
                                PrivilegedExecutor executor) {
        return execute(view, userId, globalMethod, forceStopOnFreeze, protection, executor, null);
    }

    public BatchOutcome execute(ManagedView view,
                                int userId,
                                FreezeMethod globalMethod,
                                boolean forceStopOnFreeze,
                                ProtectedPackages.ProtectionSnapshot protection,
                                PrivilegedExecutor executor,
                                ProgressListener listener) {
        ProgressListener progress = listener != null ? listener : new ProgressListener() {};
        List<ManagedEntry> targets = PendingFreeze.compute(view);
        // 没有执行器时不派发，也不伪造逐包失败。
        if (targets.isEmpty() || globalMethod == null || executor == null) {
            return new BatchOutcome(Collections.emptyList());
        }
        List<String> packages = new ArrayList<>(targets.size());
        for (ManagedEntry entry : targets) {
            packages.add(entry.packageName);
        }
        progress.onBatchStarting(Collections.unmodifiableList(packages));
        List<ActionResult> results = new ArrayList<>(targets.size());
        int finished = 0;
        try {
            for (String pkg : packages) {
                progress.onPackageStarting(pkg);
                ActionResult res = engine.applyPending(
                        pkg,
                        userId,
                        globalMethod,
                        forceStopOnFreeze,
                        protection,
                        executor);
                results.add(res);
                finished++;
                progress.onPackageFinished(pkg, res);
            }
        } finally {
            for (int i = finished; i < packages.size(); i++) {
                progress.onPackageFinished(packages.get(i), null);
            }
        }
        return new BatchOutcome(results);
    }
}
