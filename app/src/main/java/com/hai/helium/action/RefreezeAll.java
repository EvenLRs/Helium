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
 * 一键冻结用例（T4.6 / Q15a）：
 * 仅处理 {@link PendingFreeze#compute(ManagedView)} 返回的已临时解冻应用，
 * 使用当前全局方式，绝不触发 {@code ConfigStore.save}。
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
        List<ManagedEntry> targets = PendingFreeze.compute(view);
        if (targets.isEmpty() || globalMethod == null) {
            return new BatchOutcome(Collections.emptyList());
        }
        List<ActionResult> results = new ArrayList<>(targets.size());
        for (ManagedEntry entry : targets) {
            ActionResult res = engine.apply(
                    entry.packageName,
                    userId,
                    globalMethod,
                    forceStopOnFreeze,
                    false,
                    protection,
                    executor,
                    entry);
            results.add(res);
        }
        return new BatchOutcome(results);
    }
}
