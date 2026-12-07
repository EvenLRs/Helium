package com.hai.helium.action;

import android.content.ActivityNotFoundException;

import com.hai.helium.exec.ChannelManager;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.platform.AppStateReader;
import com.hai.helium.platform.PackageState;

import java.util.Objects;

/**
 * 解冻并打开用例（T4.5 / A-T06 / A-T08 / N-R02）。
 */
public final class ThawAndOpen {

    public enum Origin {
        HOME,
        SHORTCUT
    }

    public enum Status {
        OPENED,
        THAW_FAILED,
        NO_ENTRY_AFTER_THAW,
        LAUNCH_FAILED,
        TARGET_MISSING,
        CHANNEL_UNAVAILABLE,
        CANCELLED
    }

    public interface EntryResolver {
        /** 解析显式启动入口；未就绪返回 null。 */
        String resolveComponent(String pkg, int userId);
    }

    public interface AppLauncher {
        /** 启动目标组件；成功返回 true。 */
        boolean launch(String pkg, String component, int userId);
    }

    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    public static final class Outcome {
        public final Status status;
        public final ActionResult thawResult;
        public final String launchedComponent;
        public final String message;
        public final ChannelManager.UndoRejection channelRejection;

        public Outcome(Status status, ActionResult thawResult, String launchedComponent, String message) {
            this(status, thawResult, launchedComponent, message, null);
        }

        public Outcome(Status status, ActionResult thawResult, String launchedComponent, String message,
                       ChannelManager.UndoRejection channelRejection) {
            this.status = status;
            this.thawResult = thawResult;
            this.launchedComponent = launchedComponent;
            this.message = message;
            this.channelRejection = channelRejection;
        }
    }

    public static final long TOTAL_TIMEOUT_MS = 8_000L;
    public static final int RESOLVE_RETRIES = 3;
    public static final long RETRY_DELAY_MS = 150L;

    private final FreezeEngine engine;
    private final AppStateReader stateReader;
    private final EntryResolver entryResolver;
    private final AppLauncher launcher;
    private final OperationCoordinator.Clock clock;
    private final Sleeper sleeper;

    public ThawAndOpen(FreezeEngine engine,
                       AppStateReader stateReader,
                       EntryResolver entryResolver,
                       AppLauncher launcher,
                       OperationCoordinator.Clock clock,
                       Sleeper sleeper) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.stateReader = Objects.requireNonNull(stateReader, "stateReader");
        this.entryResolver = Objects.requireNonNull(entryResolver, "entryResolver");
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
    }

    public Outcome execute(ManagedEntry entry,
                           int userId,
                           Origin origin,
                           PrivilegedExecutor executor,
                           java.util.function.BooleanSupplier cancelled) {
        if (entry == null) {
            return new Outcome(Status.TARGET_MISSING, null, null, "Entry is null");
        }
        long deadlineMs = clock.nowMs() + TOTAL_TIMEOUT_MS;
        String pkg = entry.packageName;

        boolean skipPrivilegedThaw = entry.applied == AppliedState.EXTERNALLY_THAWED
                || entry.applied == AppliedState.UNKNOWN;

        FreezeMethod method = entry.frozenBy;
        if (!skipPrivilegedThaw && entry.frozen && method == null && !entry.thawed) {
            PackageState real = stateReader.read(pkg, userId, executor);
            if (real.exists == PackageState.Exists.MISSING) {
                return new Outcome(Status.TARGET_MISSING, null, null, "Package missing");
            }
            if (!real.activeFreezeKinds.isEmpty()) {
                method = real.activeFreezeKinds.iterator().next();
            }
        }
        ActionResult thawResult = null;
        if (!skipPrivilegedThaw && entry.frozen && method != null) {
            if (executor == null) {
                return new Outcome(Status.CHANNEL_UNAVAILABLE, null, null, "No executor");
            }
            if (cancelled != null && cancelled.getAsBoolean()) {
                return new Outcome(Status.CANCELLED, null, null, "Cancelled");
            }
            thawResult = engine.undo(pkg, userId, method, entry, executor, true);
            if (!thawResult.isSuccess()) {
                Status st = thawResult.status == ActionStatus.TARGET_MISSING
                        ? Status.TARGET_MISSING
                        : Status.THAW_FAILED;
                return new Outcome(st, thawResult, null, thawResult.message);
            }
        }

        // Recheck while the thaw becomes visible, including when an alias changes during launch.
        String rejectedComponent = null;
        for (int attempt = 0; attempt < RESOLVE_RETRIES; attempt++) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                return new Outcome(Status.CANCELLED, thawResult, null, "Cancelled");
            }
            if (clock.nowMs() >= deadlineMs) {
                break;
            }
            String component = entryResolver.resolveComponent(pkg, userId);
            if (component != null) {
                try {
                    if (launcher.launch(pkg, component, userId)) {
                        return new Outcome(Status.OPENED, thawResult, component, null);
                    }
                    return new Outcome(Status.LAUNCH_FAILED, thawResult, component, "Launch failed");
                } catch (ActivityNotFoundException | SecurityException e) {
                    rejectedComponent = component;
                } catch (RuntimeException e) {
                    return new Outcome(Status.LAUNCH_FAILED, thawResult, component, "Launch failed");
                }
            }
            if (attempt + 1 < RESOLVE_RETRIES) {
                try {
                    sleeper.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new Outcome(Status.CANCELLED, thawResult, null, "Interrupted");
                }
            }
        }

        if (rejectedComponent != null) {
            return new Outcome(Status.LAUNCH_FAILED, thawResult, rejectedComponent, "Launch failed");
        }
        if (entry.applied == AppliedState.UNKNOWN) {
            return new Outcome(Status.THAW_FAILED, null, null, "State unconfirmed");
        }
        return new Outcome(Status.NO_ENTRY_AFTER_THAW, thawResult, null, "No launch entry");
    }
}
