package com.hai.helium;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.hai.helium.action.FreezeProgressTracker;
import com.hai.helium.action.ThawProgressTracker;
import com.hai.helium.exec.ChannelManager;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * 模块设置 App 侧入口。
 *
 * <p>负责与 LSPosed 框架建立服务连接，并把"框架连接状态变化"广播给界面。
 * 这里<b>只</b>关心 App 侧（{@code service:102.0.0}）的连接；
 * 桌面进程内 Hook 侧的配置读取是另一条完全独立的实现，两者行为不可互相推断。
 */
public class ModuleApp extends Application {

    private static final String TAG = "Helium";

    /** 框架连接状态变化回调。回调一律在主线程触发。 */
    public interface FrameworkListener {
        void onFrameworkChanged();
    }

    private final List<FrameworkListener> listeners = new CopyOnWriteArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile SettingsStore settingsStore;
    private volatile ManagedStore managedStore;
    private volatile ChannelManager channelManager;
    private final FrameworkServiceHolder<XposedService> framework =
            new FrameworkServiceHolder<>(SystemClock::elapsedRealtime);
    private final FreezeProgressTracker freezeProgressTracker = new FreezeProgressTracker();
    private final ThawProgressTracker thawProgressTracker = new ThawProgressTracker();

    private final Runnable graceTimeoutTask = () -> {
        framework.onGraceExpired();
        if (framework.service() == null) {
            notifyChanged();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        settingsStore = SettingsStore.from(this);
        managedStore = ManagedStore.inFilesDir(getFilesDir());
        channelManager = new ChannelManager(this, settingsStore);
        try {
            // 官方约定：registerListener 只调用一次。
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService boundService) {
                    framework.onBind(boundService);
                    mainHandler.removeCallbacks(graceTimeoutTask);
                    notifyChanged();
                }

                @Override
                public void onServiceDied(XposedService deadService) {
                    // 已被替换的旧服务死亡不影响当前连接。
                    if (framework.onDied(deadService)) {
                        mainHandler.removeCallbacks(graceTimeoutTask);
                        notifyChanged();
                    }
                }
            });
            mainHandler.postDelayed(graceTimeoutTask, FrameworkConnectionTracker.DEFAULT_GRACE_WINDOW_MS);
        } catch (Throwable failure) {
            // 没有框架（例如普通安装、模拟器）时不得崩溃，界面会显示"未连接"。
            Log.w(TAG, "注册框架服务监听失败: " + failure);
            framework.onGraceExpired();
        }
    }

    /** 当前框架服务；未连接时为 null。 */
    public XposedService service() {
        return framework.service();
    }

    /** 服务每次绑定或当前服务死亡时递增。 */
    public long serviceGeneration() {
        return framework.generation();
    }

    /** 冷启动宽限期内且尚未连接。 */
    public boolean isFrameworkConnecting() {
        return framework.isConnecting(SystemClock.elapsedRealtime());
    }

    public FreezeProgressTracker freezeProgressTracker() {
        return freezeProgressTracker;
    }

    public ThawProgressTracker thawProgressTracker() {
        return thawProgressTracker;
    }

    public SettingsStore settingsStore() {
        return settingsStore;
    }

    public ManagedStore managedStore() {
        return managedStore;
    }

    public ChannelManager channelManager() {
        return channelManager;
    }

    public void addFrameworkListener(FrameworkListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeFrameworkListener(FrameworkListener listener) {
        listeners.remove(listener);
    }

    private void notifyChanged() {
        mainHandler.post(() -> {
            for (FrameworkListener listener : listeners) {
                try {
                    listener.onFrameworkChanged();
                } catch (Throwable failure) {
                    Log.w(TAG, "框架状态回调异常: " + failure);
                }
            }
        });
    }
}
