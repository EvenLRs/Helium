package com.hai.helium;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * LSPosed 模块入口（仅 system_server 作用域）。
 *
 * <p><b>作用域</b>：仅在系统框架（{@code system}，即 {@code system_server} 进程）内安装
 * {@link SystemLauncherFilter}，过滤桌面调用的启动活动查询；不再向桌面应用进程注入 Hook。
 *
 * <p><b>只读不写</b>：本模块在本阶段仅<b>过滤返回列表</b>，不修改任何应用状态、不修改桌面数据库、
 * 不清除任何数据。
 *
 * <p><b>默认安全</b>：非目标调用方、非当前用户、用户身份无法确定、配置缺失、任何异常，
 * 一律返回<b>原始结果对象</b>。
 */
public class LauncherFilterHook extends XposedModule {

    private static final String TAG = "Helium";

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        Log.i(TAG, "模块已加载: process=" + param.getProcessName()
                + " systemServer=" + param.isSystemServer());
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        try {
            new SystemLauncherFilter(this).install(param.getClassLoader());
        } catch (Throwable failure) {
            Log.w(TAG, "system_server filter could not start: " + failure.getClass().getSimpleName());
        }
    }
}
