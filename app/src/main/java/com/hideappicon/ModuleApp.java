package com.hideappicon;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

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

    private static final String TAG = "HideAppIcon";

    /** 框架连接状态变化回调。回调一律在主线程触发。 */
    public interface FrameworkListener {
        void onFrameworkChanged();
    }

    private final List<FrameworkListener> listeners = new CopyOnWriteArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile XposedService service;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            // 官方约定：registerListener 只调用一次。
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService boundService) {
                    service = boundService;
                    notifyChanged();
                }

                @Override
                public void onServiceDied(XposedService deadService) {
                    if (service == deadService) {
                        service = null;
                    }
                    notifyChanged();
                }
            });
        } catch (Throwable failure) {
            // 没有框架（例如普通安装、模拟器）时不得崩溃，界面会显示"未连接"。
            Log.w(TAG, "注册框架服务监听失败: " + failure);
        }
    }

    /** 当前框架服务；未连接时为 null。 */
    public XposedService service() {
        return service;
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
