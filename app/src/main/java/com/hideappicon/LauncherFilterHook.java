package com.hideappicon;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 最小可执行 Hook 基线（路径 B：launcher 进程内的公共 API 过滤）。
 *
 * <p><b>作用域</b>：仅在目标桌面进程内安装（{@code scope.list} 限定，默认
 * {@link Config#DEFAULT_TARGET_LAUNCHER}）。<b>不做</b> system_server 大范围过滤。
 *
 * <p><b>只读不写</b>：本类只<b>过滤返回列表</b>，绝不修改任何应用状态：
 * <ul>
 *   <li>不禁用第三方包 / 组件；</li>
 *   <li>不注入目标应用进程；</li>
 *   <li>不修改桌面数据库，不清除任何数据。</li>
 * </ul>
 *
 * <p><b>配置来源</b>：使用框架注入的 {@link XposedInterface#getRemotePreferences(String)}，
 * <b>不</b>使用打包进 APK 的 service 侧实现（两者是不同实现，行为不可互相推断）。
 * 框架端的刷新时效属未验证项：这里同时注册强引用监听器并做"按需重读 + 字符串变化才重新解析"，
 * 两条路径都不产生高频磁盘 IO。
 *
 * <p><b>默认安全</b>：非目标调用方、非当前用户、用户身份无法确定、配置缺失、任何异常，
 * 一律返回<b>原始结果对象</b>。
 */
public class LauncherFilterHook extends XposedModule {

    private static final String TAG = "HideAppIcon";
    private static final String TARGET_CLASS = "android.content.pm.LauncherApps";
    private static final String TARGET_METHOD = "getActivityList";
    private static final String USER_HANDLE_CLASS = "android.os.UserHandle";

    /** 缓存的隐藏集合读取策略（见 {@link RemoteHiddenSetReader}）。 */
    private final RemoteHiddenSetReader remoteHiddenSet = new RemoteHiddenSetReader();

    /** 上次读取远程配置是否处于失败状态；用于日志节流（只在状态翻转时记录）。 */
    private boolean configReadFailedLogged;

    /** 目标桌面进程包名（即当前进程）。用于 HOME 自身保护。 */
    private String launcherProcessPackage;

    /** 已安装 Hook 的进程包名（身份冻结：一次安装后不因共享进程的后续包回调而重装）。 */
    private String installedLauncherPackage;

    /** Hook 是否已在本进程安装（幂等：onPackageReady 可能对共享加载包多次回调）。 */
    private boolean hookInstalled;

    /** 模块自身包名，用于自身保护。 */
    private String modulePackage;

    /**
     * 强引用持有的监听器。
     *
     * <p>libxposed 的 App 端实现内部以 {@code WeakHashMap} 存放监听器，
     * 因此<b>必须</b>由调用方保持强引用，否则会被 GC 而静默失效。
     * 框架端是否回调属未验证项，这里注册是为了在支持时获得即时刷新。
     */
    @SuppressWarnings("FieldCanBeLocal")
    private SharedPreferences.OnSharedPreferenceChangeListener preferenceListener;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        try {
            modulePackage = getModuleApplicationInfo().packageName;
        } catch (Throwable failure) {
            log(Log.WARN, TAG, "无法获取模块包名: " + failure);
        }
        log(Log.INFO, TAG, "模块已加载: process=" + param.getProcessName()
                + " systemServer=" + param.isSystemServer());
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        try {
            String packageName = Config.normalize(param.getPackageName());
            if (packageName == null) {
                return;
            }

            if (hookInstalled) {
                // 幂等：同一进程多次回调（共享加载包）不重复安装、不替换身份。
                if (!packageName.equals(installedLauncherPackage)) {
                    log(Log.INFO, TAG, "进程已安装桌面过滤，跳过其他包回调: " + packageName);
                }
                return;
            }

            // 只在目标桌面进程内安装 Hook；其他进程一律不动。
            if (!FilterDecision.isTargetLauncher(packageName, targetLaunchers())) {
                return;
            }

            launcherProcessPackage = packageName;
            registerPreferenceListener();
            installHook(param.getClassLoader());
            // 安装成功才冻结身份；失败时允许后续回调重试一次。
            if (hookInstalled) {
                installedLauncherPackage = packageName;
            }
        } catch (Throwable failure) {
            // 安装失败不得影响桌面本身。
            log(Log.ERROR, TAG, "安装 Hook 失败: " + failure);
        }
    }

    /** 目标桌面包名集合。当前为单一默认值，便于真机确认后调整。 */
    private Set<String> targetLaunchers() {
        Set<String> targets = new HashSet<>();
        targets.add(Config.DEFAULT_TARGET_LAUNCHER);
        return targets;
    }

    /**
     * 注册强引用监听器。框架端若不回调，仍由 {@link #currentHiddenSet()} 的
     * 按需重读兜底（两者都不涉及高频磁盘 IO）。
     */
    private void registerPreferenceListener() {
        try {
            final SharedPreferences preferences = getRemotePreferences(Config.PREFS_GROUP);
            if (preferences == null) {
                return;
            }
            preferenceListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
                    if (Config.KEY_HIDDEN_PACKAGES.equals(key)) {
                        // 使按需重读的字符串缓存失效（RemoteHiddenSetReader 内部自同步）。
                        remoteHiddenSet.current(sharedPreferences);
                    }
                }
            };
            preferences.registerOnSharedPreferenceChangeListener(preferenceListener);
        } catch (Throwable failure) {
            log(Log.WARN, TAG, "注册配置监听器失败: " + failure);
        }
    }

    /**
     * 读取当前隐藏集合。
     *
     * <p><b>异常不隐藏契约</b>：配置源不可用（{@code getRemotePreferences} 返回 null）
     * 或读取/解析抛异常时，返回<b>空集合</b>并丢弃旧缓存（见 {@link RemoteHiddenSetReader}），
     * 绝不沿用"上次隐藏集合"继续过滤——宁可恢复显示，也不出现"断连后图标仍消失"。
     *
     * <p>日志只在"失败 → 恢复"状态翻转时记录一次，不在热路径刷屏。
     */
    private HiddenSet currentHiddenSet() {
        boolean failed;
        HiddenSet result;
        try {
            result = remoteHiddenSet.current(getRemotePreferences(Config.PREFS_GROUP));
            failed = false;
        } catch (Throwable failure) {
            // getRemotePreferences 本身声明 @NonNull，但框架实现异常时仍可能抛出。
            result = remoteHiddenSet.current(null);
            failed = true;
            logConfigFailure(failure);
        }
        if (!failed) {
            logConfigRecovered();
        }
        return result;
    }

    /** 状态翻转时才记录的失败日志（节流）。 */
    private synchronized void logConfigFailure(Throwable failure) {
        if (!configReadFailedLogged) {
            configReadFailedLogged = true;
            log(Log.WARN, TAG, "远程配置不可用，按空配置处理（不隐藏）: " + failure);
        }
    }

    /** 从失败恢复成功时记录一次（节流）。 */
    private synchronized void logConfigRecovered() {
        if (configReadFailedLogged) {
            configReadFailedLogged = false;
            log(Log.INFO, TAG, "远程配置读取已恢复");
        }
    }

    private void installHook(ClassLoader classLoader) throws Exception {
        Class<?> launcherAppsClass = Class.forName(TARGET_CLASS, false, classLoader);
        Method target = findTargetMethod(launcherAppsClass);
        if (target == null) {
            log(Log.WARN, TAG, "未找到 " + TARGET_CLASS + "." + TARGET_METHOD
                    + "(String, UserHandle)；目标桌面可能不走该公共 API，本次不安装过滤。");
            return;
        }

        hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        return filterResult(chain, result);
                    } catch (Throwable failure) {
                        log(Log.WARN, TAG, "过滤异常，回退原始结果: " + failure);
                        return result;
                    }
                });

        hookInstalled = true;
        log(Log.INFO, TAG, "已在 " + launcherProcessPackage + " 安装 getActivityList 过滤基线");
    }

    /**
     * 查找 {@code getActivityList(String, UserHandle)}。
     */
    private static Method findTargetMethod(Class<?> launcherAppsClass) {
        for (Method method : launcherAppsClass.getDeclaredMethods()) {
            if (!TARGET_METHOD.equals(method.getName())) {
                continue;
            }
            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length == 2
                    && parameterTypes[0] == String.class
                    && USER_HANDLE_CLASS.equals(parameterTypes[1].getName())) {
                return method;
            }
        }
        return null;
    }

    /**
     * 过滤逻辑。返回<b>原始列表对象</b>或新的过滤后列表，绝不修改原始列表。
     */
    private Object filterResult(XposedInterface.Chain chain, Object result) {
        if (!(result instanceof List)) {
            return result;
        }
        List<?> original = (List<?>) result;
        if (original.isEmpty()) {
            return result;
        }

        FilterDecision decision = new FilterDecision(currentHiddenSet(), modulePackage, protectedPackages());
        return filterUnchecked(original, chain, decision);
    }

    @SuppressWarnings("unchecked")
    private List<Object> filterUnchecked(List<?> original,
                                         XposedInterface.Chain chain,
                                         FilterDecision decision) {
        // 只读遍历，向上转型是安全的。
        return FilterEngine.filterForCaller(
                (List<Object>) original,
                launcherProcessPackage,
                targetLaunchers(),
                requestedUser(chain),
                currentUser(),
                LauncherFilterHook::packageNameOf,
                decision);
    }

    /**
     * 调用方请求的用户身份。
     *
     * <p>用 {@link UserHandle#equals(Object)} 比较（公开 API），
     * 不使用隐藏的 {@code getIdentifier()}。
     *
     * @return null 表示无法确定（此时不处理，返回原始结果）。
     *         参数为 null 时<b>不</b>映射为"当前用户"：与"未知身份不过滤"契约一致，
     *         没有公开依据把 null UserHandle 解读成任意具体用户。
     */
    private static Object requestedUser(XposedInterface.Chain chain) {
        try {
            Object requested = chain.getArg(1);
            if (!(requested instanceof UserHandle)) {
                // null / 非预期类型：无法确定用户身份，不做过滤。
                return null;
            }
            return requested;
        } catch (Throwable failure) {
            // 无法判定用户时不处理。
            return null;
        }
    }

    /**
     * 当前进程的用户身份。
     *
     * @return null 表示无法确定（此时不处理，返回原始结果）
     */
    private static Object currentUser() {
        try {
            return Process.myUserHandle();
        } catch (Throwable failure) {
            return null;
        }
    }

    /**
     * 受保护包：模块自身 + 当前桌面进程包名（HOME 恢复入口）。
     */
    private Set<String> protectedPackages() {
        Set<String> protectedSet = new HashSet<>();
        String self = Config.normalize(modulePackage);
        if (self != null) {
            protectedSet.add(self);
        }
        String launcher = Config.normalize(launcherProcessPackage);
        if (launcher != null) {
            protectedSet.add(launcher);
        }
        return protectedSet;
    }

    /**
     * 取列表项的包名。
     *
     * @return null 表示无法解析（调用方按"保留"处理）
     */
    private static String packageNameOf(Object item) {
        if (!(item instanceof LauncherActivityInfo)) {
            return null;
        }
        ApplicationInfo appInfo = ((LauncherActivityInfo) item).getApplicationInfo();
        return appInfo == null ? null : appInfo.packageName;
    }

    /** 便于测试/排查：暴露当前解析出的隐藏集合副本。 */
    Set<String> snapshotHiddenPackages() {
        return java.util.Collections.unmodifiableSet(currentHiddenSet().snapshot());
    }
}
