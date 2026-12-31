package com.hai.helium.exec;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.hai.helium.BuildConfig;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.SettingsStore;

import java.io.File;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 执行通道管理器（T3.6 / A-T11）。
 *
 * <p>所有探测与执行均在专用 {@link HandlerThread} 串行进行，不占用主线程或 Shizuku Binder 线程池；
 * 状态变化回调统一投递到主线程，支持 {@link Subscription#close()} 解绑。
 */
public final class ChannelManager {

    public interface StatusListener {
        void onChannelStatusChanged(ChannelStatus status);
    }

    public interface Subscription extends AutoCloseable {
        @Override
        void close();
    }

    /** 一次性改道确认（A-T11）。 */
    public static final class OneShotConsent {
        public final ChannelId targetChannel;

        public OneShotConsent(ChannelId targetChannel) {
            this.targetChannel = Objects.requireNonNull(targetChannel, "targetChannel");
        }
    }

    public enum UndoRejectionReason {
        PREFERENCE_CONFLICT,
        CHANNEL_UNAVAILABLE
    }

    public record UndoRejection(UndoRejectionReason reason, ChannelId original, ChannelId alternative,
                                SettingsStore.ChannelPreference preference, ChannelAvailability availability) {}

    /** 获取到的通道租约。 */
    public static final class Lease implements AutoCloseable {
        public final boolean acquired;
        public final ChannelId channel;
        public final PrivilegedExecutor executor;
        public final String rejectReason;
        public final ChannelId alternative;
        public final UndoRejection undoRejection;
        private final Runnable onClose;

        private Lease(boolean acquired, ChannelId channel, PrivilegedExecutor executor,
                      String rejectReason, UndoRejection undoRejection, Runnable onClose) {
            this.acquired = acquired;
            this.channel = channel;
            this.executor = executor;
            this.rejectReason = rejectReason;
            this.undoRejection = undoRejection;
            this.alternative = undoRejection == null ? null : undoRejection.alternative();
            this.onClose = onClose;
        }

        public static Lease ok(ChannelId channel, PrivilegedExecutor executor, Runnable onClose) {
            return new Lease(true, channel, executor, null, null, onClose);
        }

        public static Lease rejected(String reason) {
            return rejected(reason, null);
        }

        private static Lease rejected(String reason, UndoRejection rejection) {
            return new Lease(false, null, null, reason, rejection, null);
        }

        @Override
        public void close() {
            if (onClose != null) {
                onClose.run();
            }
        }
    }

    private final RootExecutor rootExecutor;
    private final ShizukuExecutor shizukuExecutor;
    private final SettingsStore settings;
    private final HandlerThread workerThread;
    private final Executor worker;
    private final Handler mainHandler;
    private final List<StatusListener> listeners = new CopyOnWriteArrayList<>();
    private final Object statusLock = new Object();
    private final AtomicLong shizukuProbeEpoch = new AtomicLong(0L);
    // Guarded by statusLock. A Shizuku event never advances the Root probe epoch.
    private long rootProbeEpoch;
    private ChannelAvailability rootAvailability = ChannelAvailability.UNKNOWN_PROBING;
    private long publishedShizukuGeneration = -1L;
    private volatile ChannelStatus currentStatus = ChannelStatus.probing();

    public ChannelManager(Context context, SettingsStore settings) {
        this(new RootExecutor(new File(context.getApplicationContext().getFilesDir(), "root_op_done")),
                new ShizukuExecutor(context),
                settings,
                createWorkerThread(),
                new Handler(Looper.getMainLooper()));
    }

    RootExecutor rootExecutorForTest() {
        return rootExecutor;
    }

    ChannelManager(RootExecutor rootExecutor,
                   ShizukuExecutor shizukuExecutor,
                   SettingsStore settings,
                   HandlerThread workerThread,
                   Handler mainHandler) {
        this(rootExecutor, shizukuExecutor, settings, workerThread, mainHandler,
                workerThread != null ? new Handler(workerThread.getLooper())::post : Runnable::run);
    }

    ChannelManager(RootExecutor rootExecutor,
                   ShizukuExecutor shizukuExecutor,
                   SettingsStore settings,
                   HandlerThread workerThread,
                   Handler mainHandler,
                   Executor worker) {
        this.rootExecutor = Objects.requireNonNull(rootExecutor, "rootExecutor");
        this.shizukuExecutor = Objects.requireNonNull(shizukuExecutor, "shizukuExecutor");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.workerThread = workerThread;
        this.worker = worker;
        this.mainHandler = mainHandler;
        this.shizukuExecutor.registerLifecycleListeners(this::onShizukuLifecycleEvent);
    }

    private static HandlerThread createWorkerThread() {
        HandlerThread t = new HandlerThread("HeliumChannelMgr", Process.THREAD_PRIORITY_BACKGROUND);
        t.start();
        return t;
    }

    public ChannelStatus status() {
        return currentStatus;
    }

    /** 异步刷新通道状态（在专用工作线程探测，主线程回调）。 */
    public void refresh() {
        refresh(false);
    }

    public void refresh(boolean resetNonRootShell) {
        Runnable task = () -> probeNowInternal(resetNonRootShell, "refresh");
        worker.execute(task);
    }

    /** 同步探测（仅在工作线程或测试中调用；不重置已缓存的主 Shell）。 */
    public ChannelStatus probeNow() {
        return probeNow(false);
    }

    /** 用户主动重试/重新检测：若缓存主 Shell 非 root 则先关闭重建再探测。 */
    public ChannelStatus recheckNow() {
        return probeNow(true);
    }

    public ChannelStatus probeNow(boolean resetNonRootShell) {
        return probeNowInternal(resetNonRootShell, "probe");
    }

    private ChannelStatus probeNowInternal(boolean resetNonRootShell, String source) {
        long rootEpoch;
        long shizukuEpoch;
        long shizukuGen;
        synchronized (statusLock) {
            rootEpoch = ++rootProbeEpoch;
            shizukuEpoch = shizukuProbeEpoch.incrementAndGet();
            shizukuGen = shizukuExecutor.currentGeneration();
        }
        probeShizuku(shizukuEpoch, shizukuGen, source + ":early");
        return probeRoot(rootEpoch, resetNonRootShell, source);
    }

    private ChannelStatus probeRoot(long rootEpoch, boolean resetNonRootShell, String source) {
        ExecResult rootProbe = rootExecutor.probeId(resetNonRootShell);
        boolean rootOk = rootProbe.isOk() && rootProbe.uid == 0;
        boolean rootDenied = !rootOk && rootProbe.status == ExecResult.Status.REJECTED && rootProbe.exitCode > 0;
        synchronized (statusLock) {
            if (rootProbeEpoch != rootEpoch) {
                return currentStatus;
            }
            rootAvailability = rootOk ? ChannelAvailability.READY
                    : (rootDenied ? ChannelAvailability.ROOT_DENIED : ChannelAvailability.NO_ROOT);
            // A queued lifecycle callback will supply a new snapshot if the binder changed.
            boolean shizukuCurrent = publishedShizukuGeneration == shizukuExecutor.currentGeneration();
            return publishLocked(
                    shizukuCurrent ? currentStatus.shizukuState : ChannelAvailability.UNKNOWN_PROBING,
                    shizukuCurrent ? currentStatus.shizukuUid : -1,
                    source);
        }
    }

    /** 触发 Root 授权探测（仅执行只读 {@code id -u}；先关闭非 root 缓存主 Shell）。 */
    public void requestRootPermission(Runnable onDoneMainThread) {
        Runnable task = () -> {
            probeNowInternal(true, "requestRoot");
            if (onDoneMainThread != null && mainHandler != null) {
                mainHandler.post(onDoneMainThread);
            } else if (onDoneMainThread != null) {
                onDoneMainThread.run();
            }
        };
        worker.execute(task);
    }

    private void onShizukuLifecycleEvent(long shizukuGen) {
        long epoch;
        synchronized (statusLock) {
            if (shizukuExecutor.currentGeneration() != shizukuGen) {
                return;
            }
            epoch = shizukuProbeEpoch.incrementAndGet();
        }
        worker.execute(() -> {
            probeShizuku(epoch, shizukuGen, "listener:gen=" + shizukuGen);
            if (currentStatus.isReady()) {
                ensureInitialAutoRootProbe();
            }
        });
    }

    public void ensureInitialAutoRootProbe() {
        long epoch;
        synchronized (statusLock) {
            if (rootProbeEpoch != 0 || settings.getChannelPreference() != SettingsStore.ChannelPreference.AUTO) {
                return;
            }
            epoch = ++rootProbeEpoch;
            // 已发布的 Shizuku 不可用状态要退回"探测中"。
            if (!currentStatus.isReady()) {
                publishLocked(currentStatus.shizukuState, currentStatus.shizukuUid, "auto:initial-root-claim");
            }
        }
        worker.execute(() -> {
            synchronized (statusLock) {
                if (rootProbeEpoch != epoch) {
                    return;
                }
            }
            probeRoot(epoch, false, "auto:initial-root");
        });
    }

    private void probeShizuku(long epoch, long generation, String source) {
        if (shizukuProbeEpoch.get() != epoch || shizukuExecutor.currentGeneration() != generation) {
            return;
        }
        ChannelAvailability availability = shizukuExecutor.probeAvailability();
        int uid = availability == ChannelAvailability.READY ? shizukuExecutor.getUid() : -1;
        publishShizukuIfCurrent(epoch, generation, availability, uid, source);
    }

    /** 仅当预期代次仍为最新时发布 Shizuku 状态，丢弃旧代次的晚到结果。 */
    private ChannelStatus publishShizukuIfCurrent(long epoch, long generation,
                                                  ChannelAvailability availability, int uid,
                                                  String source) {
        synchronized (statusLock) {
            if (shizukuProbeEpoch.get() != epoch || shizukuExecutor.currentGeneration() != generation) {
                if (BuildConfig.DEBUG) {
                    Log.d("HeliumChannelDiag", "[ChannelManager] DISCARD stale source=" + source
                            + " expectedEpoch=" + epoch + " currentEpoch=" + shizukuProbeEpoch.get());
                }
                return currentStatus;
            }
            publishedShizukuGeneration = generation;
            return publishLocked(availability, uid, source);
        }
    }

    ChannelStatus publishIfCurrent(long expectedEpoch, ChannelStatus next) {
        return publishShizukuIfCurrent(expectedEpoch, shizukuExecutor.currentGeneration(),
                next.shizukuState, next.shizukuUid, "probe");
    }

    private ChannelStatus publishLocked(ChannelAvailability shizukuAvailability, int shizukuUid,
                                        String source) {
        SettingsStore.ChannelPreference preference = settings.getChannelPreference();
        ChannelStatus next = selectChannel(preference, rootAvailability,
                rootProbeEpoch != 0, shizukuAvailability, shizukuUid);
        currentStatus = next;
        if (BuildConfig.DEBUG) {
            Log.d("HeliumChannelDiag", "[ChannelManager] publish source=" + source
                    + " rootEpoch=" + rootProbeEpoch
                    + " shizukuEpoch=" + shizukuProbeEpoch.get()
                    + " pref=" + preference
                    + " avail=" + next.availability
                    + " active=" + next.activeChannel
                    + " rootOk=" + next.rootAvailable
                    + " shizukuState=" + next.shizukuState
                    + " shizukuUid=" + next.shizukuUid
                    + " caps=" + (next.capabilities != null ? next.capabilities.methods : "[]"));
        }
        notifyListeners(next);
        return next;
    }

    long currentEpoch() {
        return shizukuProbeEpoch.get();
    }

    public void requestShizukuPermission(int requestCode) {
        shizukuExecutor.requestPermission(requestCode);
    }

    /** 订阅状态变化；返回可关闭的 {@link Subscription}，页面销毁时必须关闭。 */
    public Subscription observe(StatusListener listener) {
        if (listener == null) {
            return () -> {};
        }
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    /**
     * 获取执行租约（遵循"不自动改道"原则，A-T11）。
     *
     * @param op               操作意图
     * @param preferredByEntry 条目记录的原通道（{@code entry.appliedBy}），可为 null
     * @param alt              用户一次性确认的改道目标，默认 null
     */
    public Lease acquire(Operation op, ChannelId preferredByEntry, OneShotConsent alt) {
        ChannelStatus st = currentStatus;
        if (st.availability == ChannelAvailability.UNKNOWN_PROBING) {
            st = probeNow();
        }
        SettingsStore.ChannelPreference preference = settings.getChannelPreference();
        ChannelId chosen = resolveTargetChannel(op, st, preferredByEntry, alt, preference);
        if (chosen == null) {
            UndoRejection rejection = isUndo(op)
                    ? undoRejection(st, preferredByEntry, op.method, preference, alt != null) : null;
            return Lease.rejected("CHANNEL_UNAVAILABLE", rejection);
        }
        PrivilegedExecutor exec = executorFor(chosen);
        if (exec == null) {
            return Lease.rejected("Executor unavailable for " + chosen);
        }
        return Lease.ok(chosen, exec, null);
    }

    private PrivilegedExecutor executorFor(ChannelId id) {
        if (id == ChannelId.ROOT) {
            return rootExecutor;
        }
        if (id == ChannelId.SHIZUKU_ROOT || id == ChannelId.SHIZUKU_ADB) {
            return shizukuExecutor;
        }
        return null;
    }

    private void notifyListeners(ChannelStatus status) {
        Runnable dispatch = () -> {
            for (StatusListener l : listeners) {
                try {
                    l.onChannelStatusChanged(status);
                } catch (Throwable ignored) {
                }
            }
        };
        if (mainHandler != null) {
            mainHandler.post(dispatch);
        } else {
            dispatch.run();
        }
    }

    public void shutdown() {
        shizukuExecutor.unregisterLifecycleListeners();
        shizukuExecutor.invalidateBinding();
        rootExecutor.shutdown();
        if (workerThread != null) {
            workerThread.quitSafely();
        }
    }

    /**
     * 纯决策函数：根据偏好与两通道探测状态选择活动通道。
     * AUTO 优先级：ROOT > SHIZUKU_ROOT > SHIZUKU_ADB。
     */
    public static ChannelStatus selectChannel(SettingsStore.ChannelPreference pref,
                                              boolean rootReady,
                                              boolean rootDenied,
                                              ChannelAvailability shizukuAvail,
                                              int shizukuUid) {
        ChannelAvailability root = rootReady ? ChannelAvailability.READY
                : (rootDenied ? ChannelAvailability.ROOT_DENIED : ChannelAvailability.NO_ROOT);
        return selectChannel(pref, root, false, shizukuAvail, shizukuUid);
    }

    static ChannelStatus selectChannel(SettingsStore.ChannelPreference pref,
                                       ChannelAvailability root,
                                       boolean rootProbeInFlight,
                                       ChannelAvailability shizukuAvail,
                                       int shizukuUid) {
        SettingsStore.ChannelPreference p = pref == null ? SettingsStore.ChannelPreference.AUTO : pref;
        ChannelAvailability sAvail = shizukuAvail == null ? ChannelAvailability.SHIZUKU_NOT_INSTALLED : shizukuAvail;
        boolean rootReady = root == ChannelAvailability.READY;
        boolean rootDenied = root == ChannelAvailability.ROOT_DENIED;
        boolean shizukuReady = sAvail == ChannelAvailability.READY && (shizukuUid == 0 || shizukuUid == 2000);
        ChannelId shizukuId = shizukuUid == 0 ? ChannelId.SHIZUKU_ROOT : ChannelId.SHIZUKU_ADB;

        if (p == SettingsStore.ChannelPreference.ROOT) {
            if (rootReady) {
                return new ChannelStatus(ChannelAvailability.READY,
                        Capabilities.fromUid(ChannelId.ROOT, 0), ChannelId.ROOT,
                        true, false, sAvail, shizukuUid, p);
            }
            return new ChannelStatus(root,
                    null, null, false, rootDenied, sAvail, shizukuUid, p);
        }

        if (p == SettingsStore.ChannelPreference.SHIZUKU) {
            if (shizukuReady) {
                return new ChannelStatus(ChannelAvailability.READY,
                        Capabilities.fromUid(shizukuId, shizukuUid), shizukuId,
                        rootReady, rootDenied, sAvail, shizukuUid, p);
            }
            return new ChannelStatus(sAvail, null, null,
                    rootReady, rootDenied, sAvail, shizukuUid, p);
        }

        // AUTO: ROOT > SHIZUKU_ROOT > SHIZUKU_ADB
        if (rootReady) {
            return new ChannelStatus(ChannelAvailability.READY,
                    Capabilities.fromUid(ChannelId.ROOT, 0), ChannelId.ROOT,
                    true, false, sAvail, shizukuUid, p);
        }
        if (shizukuReady) {
            return new ChannelStatus(ChannelAvailability.READY,
                    Capabilities.fromUid(shizukuId, shizukuUid), shizukuId,
                    false, rootDenied, sAvail, shizukuUid, p);
        }
        // 都不可用：按有意义的错误优先返回。Root 正在探测时仍算探测中，Shizuku 的不可用不代表没有通道。
        ChannelAvailability reason = rootProbeInFlight && root == ChannelAvailability.UNKNOWN_PROBING
                ? root
                : rootDenied
                ? ChannelAvailability.ROOT_DENIED
                : (sAvail != ChannelAvailability.READY && sAvail != ChannelAvailability.SHIZUKU_NOT_INSTALLED
                ? sAvail
                : root);
        return new ChannelStatus(reason, null, null, false, rootDenied, sAvail, shizukuUid, p);
    }

    /**
     * 纯决策函数：解析某次操作应使用的通道，遵守"不自动改道"规则。
     */
    public static ChannelId resolveTargetChannel(Operation op,
                                                   ChannelStatus status,
                                                   ChannelId preferredByEntry,
                                                   OneShotConsent alt) {
        return resolveTargetChannel(op, status, preferredByEntry, alt, status == null ? null : status.preference);
    }

    private static ChannelId resolveTargetChannel(Operation op, ChannelStatus status, ChannelId preferredByEntry,
                                                   OneShotConsent alt, SettingsStore.ChannelPreference preference) {
        if (alt != null) {
            FreezeMethod method = op != null ? op.method : null;
            boolean allowed = !isUndo(op) || canUndoVia(preferredByEntry, alt.targetChannel, method);
            return allowed && isChannelReadyFor(status, alt.targetChannel, method) ? alt.targetChannel : null;
        }
        if (status == null || !status.isReady()) {
            return null;
        }
        if (isUndo(op) && isKnownChannel(preferredByEntry)) {
            boolean allowed = preference == SettingsStore.ChannelPreference.AUTO
                    || (preferredByEntry == status.activeChannel
                    && (preference != SettingsStore.ChannelPreference.ROOT || preferredByEntry == ChannelId.ROOT)
                    && (preference != SettingsStore.ChannelPreference.SHIZUKU || preferredByEntry != ChannelId.ROOT));
            return allowed && isChannelReadyFor(status, preferredByEntry, op.method) ? preferredByEntry : null;
        }
        return status.activeChannel;
    }

    private static boolean isUndo(Operation op) {
        return op != null && op.kind == Operation.Kind.UNDO;
    }

    private static boolean isKnownChannel(ChannelId channel) {
        return channel != null && channel != ChannelId.EXTERNAL;
    }

    public static boolean isChannelReadyFor(ChannelStatus status, ChannelId channel, FreezeMethod method) {
        if (status == null || !isKnownChannel(channel)) {
            return false;
        }
        if (status.activeChannel == channel && status.isReady()) {
            return method == null || status.capabilities.supports(method);
        }
        int uid = switch (channel) {
            case ROOT -> status.rootAvailable ? 0 : -1;
            case SHIZUKU_ROOT -> status.shizukuState == ChannelAvailability.READY && status.shizukuUid == 0 ? 0 : -1;
            case SHIZUKU_ADB -> status.shizukuState == ChannelAvailability.READY && status.shizukuUid == 2000 ? 2000 : -1;
            case EXTERNAL -> -1;
        };
        return uid >= 0 && (method == null || Capabilities.fromUid(channel, uid).supports(method));
    }

    public static UndoRejection undoRejection(ChannelStatus status, ChannelId original, FreezeMethod method) {
        return undoRejection(status, original, method, status == null ? null : status.preference, false);
    }

    private static UndoRejection undoRejection(ChannelStatus status, ChannelId original, FreezeMethod method,
                                                SettingsStore.ChannelPreference preference, boolean alreadyConfirmed) {
        ChannelAvailability availability = status == null ? null : status.availability;
        ChannelId alternative = null;
        UndoRejectionReason reason = UndoRejectionReason.CHANNEL_UNAVAILABLE;
        if (!alreadyConfirmed && isKnownChannel(original) && method != null) {
            if (isExplicit(preference)) {
                if (!matchesPreference(preference, original) && isChannelReadyFor(status, original, method)) {
                    reason = UndoRejectionReason.PREFERENCE_CONFLICT;
                    alternative = original;
                } else if (!isChannelReadyFor(status, original, method)) {
                    ChannelId preferred = preferredChannel(status, preference);
                    if (preferred != original && canUndoVia(original, preferred, method)
                            && isChannelReadyFor(status, preferred, method)) {
                        alternative = preferred;
                    }
                }
            } else {
                alternative = undoAlternative(status, original, method);
            }
        }
        return new UndoRejection(reason, original, alternative, preference, availability);
    }

    private static boolean isExplicit(SettingsStore.ChannelPreference preference) {
        return preference == SettingsStore.ChannelPreference.ROOT
                || preference == SettingsStore.ChannelPreference.SHIZUKU;
    }

    private static boolean matchesPreference(SettingsStore.ChannelPreference preference, ChannelId channel) {
        return preference == SettingsStore.ChannelPreference.ROOT ? channel == ChannelId.ROOT
                : channel == ChannelId.SHIZUKU_ROOT || channel == ChannelId.SHIZUKU_ADB;
    }

    private static ChannelId preferredChannel(ChannelStatus status, SettingsStore.ChannelPreference preference) {
        if (preference == SettingsStore.ChannelPreference.ROOT) {
            return ChannelId.ROOT;
        }
        if (status != null && status.shizukuUid == 0) {
            return ChannelId.SHIZUKU_ROOT;
        }
        return ChannelId.SHIZUKU_ADB;
    }

    private static boolean canUndoVia(ChannelId original, ChannelId candidate, FreezeMethod method) {
        // A different suspend owner cannot revoke the original owner's suspension.
        return method != FreezeMethod.SUSPEND || !isKnownChannel(original)
                || (original == ChannelId.SHIZUKU_ADB) == (candidate == ChannelId.SHIZUKU_ADB);
    }

    public static ChannelId undoAlternative(ChannelStatus status, ChannelId original, FreezeMethod method) {
        if (!isKnownChannel(original) || method == null || isChannelReadyFor(status, original, method)) {
            return null;
        }
        for (ChannelId channel : new ChannelId[]{ChannelId.ROOT, ChannelId.SHIZUKU_ROOT, ChannelId.SHIZUKU_ADB}) {
            if (channel != original && canUndoVia(original, channel, method)
                    && isChannelReadyFor(status, channel, method)) {
                return channel;
            }
        }
        return null;
    }
}
