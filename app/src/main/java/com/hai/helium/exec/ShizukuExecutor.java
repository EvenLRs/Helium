package com.hai.helium.exec;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;

import com.hai.helium.BuildConfig;
import com.hai.helium.managed.ChannelId;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import rikka.shizuku.Shizuku;

/**
 * Shizuku 执行器（UserService + API >= v13 版本检查 + Binder 生命周期分离，T3.5 / A-T11）。
 */
public final class ShizukuExecutor implements PrivilegedExecutor {

    public static final int MIN_SHIZUKU_VERSION = 13;
    private static final String SERVICE_TAG = "helium_priv_svc";
    private static final long BIND_TIMEOUT_MS = 5_000L;

    public interface LifecycleListener {
        void onShizukuChanged(long generation);
    }

    public interface ShizukuBridge {
        boolean isBinderAlive();
        int getVersion();
        int getUid();
        boolean isInstalled(Context context);
        int checkSelfPermission();
        void requestPermission(int requestCode);
        void bindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn);
        void unbindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn, boolean remove);
        void addBinderReceivedListenerSticky(Shizuku.OnBinderReceivedListener listener);
        void removeBinderReceivedListener(Shizuku.OnBinderReceivedListener listener);
        void addBinderDeadListener(Shizuku.OnBinderDeadListener listener);
        void removeBinderDeadListener(Shizuku.OnBinderDeadListener listener);
        void addRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener);
        void removeRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener);
    }

    private static final ShizukuBridge REAL_BRIDGE = new ShizukuBridge() {
        @Override
        public boolean isBinderAlive() {
            IBinder binder = Shizuku.getBinder();
            boolean ping = binder != null && Shizuku.pingBinder();
            diag("REAL_BRIDGE pingBinder=" + ping + " binder=" + (binder != null ? binder.getClass().getSimpleName() : "null"));
            return ping;
        }

        @Override
        public int getVersion() {
            return Shizuku.getVersion();
        }

        @Override
        public int getUid() {
            return Shizuku.getUid();
        }

        @Override
        public boolean isInstalled(Context context) {
            try {
                context.getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0);
                return true;
            } catch (PackageManager.NameNotFoundException e) {
                return false;
            }
        }

        @Override
        public int checkSelfPermission() {
            return Shizuku.checkSelfPermission();
        }

        @Override
        public void requestPermission(int requestCode) {
            Shizuku.requestPermission(requestCode);
        }

        @Override
        public void bindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn) {
            Shizuku.bindUserService(args, conn);
        }

        @Override
        public void unbindUserService(Shizuku.UserServiceArgs args, ServiceConnection conn, boolean remove) {
            Shizuku.unbindUserService(args, conn, remove);
        }

        @Override
        public void addBinderReceivedListenerSticky(Shizuku.OnBinderReceivedListener listener) {
            Shizuku.addBinderReceivedListenerSticky(listener);
        }

        @Override
        public void removeBinderReceivedListener(Shizuku.OnBinderReceivedListener listener) {
            Shizuku.removeBinderReceivedListener(listener);
        }

        @Override
        public void addBinderDeadListener(Shizuku.OnBinderDeadListener listener) {
            Shizuku.addBinderDeadListener(listener);
        }

        @Override
        public void removeBinderDeadListener(Shizuku.OnBinderDeadListener listener) {
            Shizuku.removeBinderDeadListener(listener);
        }

        @Override
        public void addRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener) {
            Shizuku.addRequestPermissionResultListener(listener);
        }

        @Override
        public void removeRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener listener) {
            Shizuku.removeRequestPermissionResultListener(listener);
        }
    };

    private final Context context;
    private final ShizukuBridge bridge;
    private final Object serviceLock = new Object();
    private final AtomicLong generation = new AtomicLong(1L);
    private volatile IPrivilegedService remoteService;
    private volatile long boundGeneration = -1L;
    private volatile int cachedUid = -1;
    private ServiceConnection activeConnection;
    private volatile LifecycleListener lifecycleListener;
    private boolean listenersRegistered;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> {
        long gen = generation.incrementAndGet();
        cachedUid = -1;
        invalidateBinding();
        diag("listener=onBinderReceived gen=" + gen);
        LifecycleListener l = lifecycleListener;
        if (l != null) {
            l.onShizukuChanged(gen);
        }
    };

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> {
        long gen = generation.incrementAndGet();
        cachedUid = -1;
        clearDeadBinding();
        diag("listener=onBinderDead gen=" + gen);
        LifecycleListener l = lifecycleListener;
        if (l != null) {
            l.onShizukuChanged(gen);
        }
    };

    private final Shizuku.OnRequestPermissionResultListener permissionResultListener = (requestCode, grantResult) -> {
        long gen = generation.incrementAndGet();
        cachedUid = -1;
        diag("listener=onRequestPermissionResult gen=" + gen + " grant=" + grantResult);
        LifecycleListener l = lifecycleListener;
        if (l != null) {
            l.onShizukuChanged(gen);
        }
    };

    public ShizukuExecutor(Context context) {
        this(context.getApplicationContext(), REAL_BRIDGE);
    }

    ShizukuExecutor(Context context, ShizukuBridge bridge) {
        this.context = context;
        this.bridge = bridge;
    }

    public long currentGeneration() {
        return generation.get();
    }

    public void registerLifecycleListeners(LifecycleListener listener) {
        this.lifecycleListener = listener;
        synchronized (serviceLock) {
            if (listenersRegistered) {
                return;
            }
            listenersRegistered = true;
            bridge.addBinderReceivedListenerSticky(binderReceivedListener);
            bridge.addBinderDeadListener(binderDeadListener);
            bridge.addRequestPermissionResultListener(permissionResultListener);
        }
    }

    public void unregisterLifecycleListeners() {
        this.lifecycleListener = null;
        synchronized (serviceLock) {
            if (!listenersRegistered) {
                return;
            }
            listenersRegistered = false;
            bridge.removeBinderReceivedListener(binderReceivedListener);
            bridge.removeBinderDeadListener(binderDeadListener);
            bridge.removeRequestPermissionResultListener(permissionResultListener);
        }
    }

    /** 仅查询 Shizuku 可用性与授权状态，不绑定服务、不执行特权命令。 */
    public ChannelAvailability probeAvailability() {
        long gen = generation.get();
        boolean alive = bridge.isBinderAlive();
        if (!alive) {
            cachedUid = -1;
            ChannelAvailability res = context != null && bridge.isInstalled(context)
                    ? ChannelAvailability.SHIZUKU_NOT_RUNNING
                    : ChannelAvailability.SHIZUKU_NOT_INSTALLED;
            diag("probeAvailability gen=" + gen + " alive=false -> " + res);
            return res;
        }
        int version;
        try {
            version = bridge.getVersion();
        } catch (Throwable t) {
            cachedUid = -1;
            diag("probeAvailability gen=" + gen + " getVersion threw -> SHIZUKU_NOT_RUNNING");
            return ChannelAvailability.SHIZUKU_NOT_RUNNING;
        }
        if (version < MIN_SHIZUKU_VERSION) {
            cachedUid = -1;
            diag("probeAvailability gen=" + gen + " version=" + version + " -> SHIZUKU_VERSION_TOO_LOW");
            return ChannelAvailability.SHIZUKU_VERSION_TOO_LOW;
        }
        int perm;
        try {
            perm = bridge.checkSelfPermission();
            if (perm != PackageManager.PERMISSION_GRANTED) {
                cachedUid = -1;
                diag("probeAvailability gen=" + gen + " version=" + version + " perm=" + perm + " -> SHIZUKU_NO_PERMISSION");
                return ChannelAvailability.SHIZUKU_NO_PERMISSION;
            }
        } catch (Throwable t) {
            cachedUid = -1;
            diag("probeAvailability gen=" + gen + " checkSelfPermission threw -> SHIZUKU_NOT_RUNNING");
            return ChannelAvailability.SHIZUKU_NOT_RUNNING;
        }
        try {
            cachedUid = bridge.getUid();
        } catch (Throwable ignored) {
            cachedUid = -1;
        }
        diag("probeAvailability gen=" + gen + " alive=true version=" + version + " perm=" + perm + " uid=" + cachedUid + " -> READY");
        return ChannelAvailability.READY;
    }

    private static void diag(String msg) {
        if (BuildConfig.DEBUG) {
            Log.d("HeliumChannelDiag", "[ShizukuExecutor] " + msg);
        }
    }

    public int getUid() {
        if (cachedUid >= 0) {
            return cachedUid;
        }
        try {
            cachedUid = bridge.getUid();
        } catch (Throwable ignored) {
            cachedUid = -1;
        }
        return cachedUid;
    }

    public void requestPermission(int requestCode) {
        if (bridge.isBinderAlive()) {
            bridge.requestPermission(requestCode);
        }
    }

    @Override
    public ChannelId channelId() {
        return channelIdForUid(getUid());
    }

    private static ChannelId channelIdForUid(int uid) {
        if (uid == 0) {
            return ChannelId.SHIZUKU_ROOT;
        }
        if (uid == 2000) {
            return ChannelId.SHIZUKU_ADB;
        }
        return null;
    }

    private int resolveFreshUid() {
        try {
            int uid = bridge.getUid();
            cachedUid = uid;
            return uid;
        } catch (Throwable ignored) {
            cachedUid = -1;
            return -1;
        }
    }

    @Override
    public Capabilities capabilities() {
        int uid = getUid();
        ChannelId ch = channelIdForUid(uid);
        return Capabilities.fromUid(ch != null ? ch : ChannelId.SHIZUKU_ADB, uid);
    }

    @Override
    public ExecResult run(Operation op) {
        if (op == null) {
            return ExecResult.of(ExecResult.Status.REJECTED, "null operation");
        }
        ChannelAvailability availability = probeAvailability();
        if (availability != ChannelAvailability.READY) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "Shizuku not ready: " + availability);
        }
        IPrivilegedService svc = ensureBoundAndVersionMatched();
        if (svc == null) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "UserService bind failed");
        }
        if (channelIdForUid(resolveFreshUid()) == null) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "Unknown Shizuku UID");
        }
        try {
            OperationTable.OpCode opCode = op.toOpCode();
            PrivResult res = svc.execute(new PrivRequest(opCode.code, op.pkg, op.userId, op.opId));
            return mapPrivResult(res);
        } catch (Throwable t) {
            invalidateBinding();
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, t.getMessage());
        }
    }

    @Override
    public boolean isCommandConfirmedFinished(String opId, ChannelId intentChannel, String dispatchBootId) {
        return isCommandConfirmedFinished(opId, intentChannel, dispatchBootId, 0L);
    }

    @Override
    public boolean isCommandConfirmedFinished(String opId,
                                              ChannelId intentChannel,
                                              String dispatchBootId,
                                              long intentGeneration) {
        if (BootIdReader.hasRebooted(dispatchBootId, currentBootId())) {
            return true;
        }
        if (opId == null || opId.isEmpty()) {
            return false;
        }
        long genBeforeBind = currentGeneration();
        if (intentGeneration > 0 && genBeforeBind != intentGeneration) {
            return false;
        }
        ChannelAvailability availability = probeAvailability();
        if (availability != ChannelAvailability.READY) {
            return false;
        }
        IPrivilegedService svc = ensureBoundAndVersionMatched();
        if (svc == null) {
            return false;
        }
        final long genAtBind;
        synchronized (serviceLock) {
            if (remoteService != svc || !svc.asBinder().isBinderAlive()) {
                return false;
            }
            genAtBind = boundGeneration;
        }
        long genBeforeQuery = currentGeneration();
        if (genBeforeQuery != genAtBind || (intentGeneration > 0 && genBeforeQuery != intentGeneration)) {
            return false;
        }
        ChannelId actualChannel = channelIdForUid(resolveFreshUid());
        if (actualChannel == null || intentChannel != actualChannel) {
            return false;
        }
        try {
            int st = svc.queryOpStatus(new PrivRequest(0, null, 0, opId));
            long genAfterQuery = currentGeneration();
            if (genAfterQuery != genBeforeQuery || (intentGeneration > 0 && genAfterQuery != intentGeneration)) {
                return false;
            }
            synchronized (serviceLock) {
                if (remoteService != svc || boundGeneration != genAtBind || !svc.asBinder().isBinderAlive()) {
                    return false;
                }
            }
            return st == PrivilegedService.OP_FINISHED;
        } catch (Throwable t) {
            invalidateBinding();
            return false;
        }
    }

    /** 测试接缝：注入已绑定的服务与绑定世代，走真实 ShizukuExecutor 路径。 */
    void bindServiceForTest(IPrivilegedService svc, long bindGen) {
        synchronized (serviceLock) {
            this.remoteService = svc;
            this.boundGeneration = bindGen;
        }
    }

    private IPrivilegedService ensureBoundAndVersionMatched() {
        long currentGen = generation.get();
        IPrivilegedService svc = remoteService;
        if (svc != null && boundGeneration == currentGen && svc.asBinder().isBinderAlive()) {
            if (checkServiceVersion(svc)) {
                return svc;
            }
            // 服务端版本不匹配：解绑并重连
            invalidateBinding();
        } else if (svc != null && boundGeneration != currentGen) {
            clearDeadBinding();
        }
        svc = bindSync();
        if (svc != null && checkServiceVersion(svc)) {
            return svc;
        }
        return null;
    }

    private boolean checkServiceVersion(IPrivilegedService svc) {
        try {
            return svc.getVersion() == PrivilegedService.SERVICE_VERSION;
        } catch (Throwable t) {
            return false;
        }
    }

    private IPrivilegedService bindSync() {
        if (context == null) {
            return null;
        }
        synchronized (serviceLock) {
            long bindGen = generation.get();
            if (remoteService != null && boundGeneration == bindGen && remoteService.asBinder().isBinderAlive()) {
                return remoteService;
            }
            CountDownLatch latch = new CountDownLatch(1);
            Shizuku.UserServiceArgs args = buildUserServiceArgs();
            ServiceConnection conn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    if (generation.get() != bindGen) {
                        try {
                            bridge.unbindUserService(args, this, true);
                        } catch (Throwable ignored) {
                        }
                        latch.countDown();
                        return;
                    }
                    remoteService = IPrivilegedService.Stub.asInterface(binder);
                    boundGeneration = bindGen;
                    latch.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    if (boundGeneration == bindGen) {
                        remoteService = null;
                        boundGeneration = -1L;
                    }
                    latch.countDown();
                }
            };
            activeConnection = conn;
            try {
                bridge.bindUserService(args, conn);
                latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                return null;
            }
            return boundGeneration == bindGen ? remoteService : null;
        }
    }

    private void clearDeadBinding() {
        synchronized (serviceLock) {
            remoteService = null;
            boundGeneration = -1L;
            activeConnection = null;
        }
    }

    public void invalidateBinding() {
        synchronized (serviceLock) {
            remoteService = null;
            boundGeneration = -1L;
            if (activeConnection != null && context != null) {
                try {
                    bridge.unbindUserService(buildUserServiceArgs(), activeConnection, true);
                } catch (Throwable ignored) {
                }
                activeConnection = null;
            }
        }
    }

    private Shizuku.UserServiceArgs buildUserServiceArgs() {
        return new Shizuku.UserServiceArgs(new ComponentName(context, PrivilegedService.class))
                .daemon(false)
                .processNameSuffix("priv")
                .debuggable(BuildConfig.DEBUG)
                .version(PrivilegedService.SERVICE_VERSION)
                .tag(SERVICE_TAG);
    }

    private static ExecResult mapPrivResult(PrivResult res) {
        if (res == null) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "Null PrivResult");
        }
        ExecResult.Status status;
        switch (res.outcome) {
            case PrivResult.OUTCOME_OK: status = ExecResult.Status.OK; break;
            case PrivResult.OUTCOME_UNSUPPORTED: status = ExecResult.Status.UNSUPPORTED; break;
            case PrivResult.OUTCOME_TIMEOUT: status = ExecResult.Status.TIMEOUT; break;
            case PrivResult.OUTCOME_CHANNEL_LOST: status = ExecResult.Status.CHANNEL_LOST; break;
            case PrivResult.OUTCOME_PROTECTED: status = ExecResult.Status.PROTECTED; break;
            case PrivResult.OUTCOME_USER_MISMATCH: status = ExecResult.Status.USER_MISMATCH; break;
            default: status = ExecResult.Status.REJECTED; break;
        }
        return new ExecResult(status, res.exitCode, "", res.stderrTail, res.uid, res.state, res.fgsState);
    }
}
