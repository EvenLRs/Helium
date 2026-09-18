package com.hideappicon;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.libxposed.service.HookedTarget;
import io.github.libxposed.service.XposedService;

/**
 * 模块设置界面。
 *
 * <p>能力：中文搜索、全部/已隐藏筛选、勾选隐藏与取消隐藏、在本模块内打开应用、
 * 独立区域的全部恢复（显示受影响数量）、框架与配置状态。
 *
 * <p><b>诚实性约束</b>：
 * <ul>
 *   <li>框架未连接时，写入一律失败并回滚，界面不会声称"已隐藏"或"已恢复"；</li>
 *   <li>"隐藏设置"（模块保存了什么）与"桌面生效"（框架上报的注入状态）严格分开呈现；</li>
 *   <li>模块收不到桌面进程的 Hook 回调，因此<b>不</b>显示"已生效"；</li>
 *   <li>框架断开时"打开应用"能力保留（它不依赖框架）。</li>
 * </ul>
 */
public class MainActivity extends Activity implements AppListAdapter.Callbacks {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ModuleApp moduleApp;
    private ConfigStore configStore;

    /** 保存同一个监听器实例，避免注销时因 lambda 重新生成而失效。 */
    private final ModuleApp.FrameworkListener frameworkListener = this::onFrameworkChanged;

    private HiddenSet hiddenSet = new HiddenSet();
    /** true 表示 hiddenSet 来自框架读取且状态已确认；false 表示仅为本地镜像 / 未知。 */
    private boolean configSynced;
    private boolean configDegraded;
    /** true 表示上次保存结果未确认（框架侧状态未知），需重新提交意图以确认。 */
    private boolean configUnconfirmed;

    private List<LaunchableApp> allApps = Collections.emptyList();
    private Set<String> protectedPackages = Collections.emptySet();

    private AppListAdapter adapter;
    private ListView appList;
    private EditText searchInput;
    private TextView emptyText;
    private TextView countText;
    private TextView restoreCountText;
    private TextView chipAll;
    private TextView chipHidden;

    private TextView valueFramework;
    private TextView valueScope;
    private TextView valueConfig;
    private TextView valueInject;
    private View dotFramework;
    private View dotScope;
    private View dotConfig;
    private View dotInject;

    /** 筛选模式：false = 全部，true = 只看已隐藏。 */
    private boolean showHiddenOnly;
    private boolean listLoaded;
    private boolean loading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        moduleApp = (ModuleApp) getApplication();
        moduleApp.addFrameworkListener(frameworkListener);

        appList = findViewById(R.id.appList);
        searchInput = findViewById(R.id.searchInput);
        emptyText = findViewById(R.id.emptyText);
        countText = findViewById(R.id.countText);
        restoreCountText = findViewById(R.id.restoreCountText);
        chipAll = findViewById(R.id.chipAll);
        chipHidden = findViewById(R.id.chipHidden);
        valueFramework = findViewById(R.id.valueFramework);
        valueScope = findViewById(R.id.valueScope);
        valueConfig = findViewById(R.id.valueConfig);
        valueInject = findViewById(R.id.valueInject);
        dotFramework = findViewById(R.id.dotFramework);
        dotScope = findViewById(R.id.dotScope);
        dotConfig = findViewById(R.id.dotConfig);
        dotInject = findViewById(R.id.dotInject);

        adapter = new AppListAdapter(this, this);
        appList.setAdapter(adapter);
        appList.setOnItemClickListener((parent, view, position, id) ->
                onLaunch(adapter.getItem(position)));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter();
            }
        });

        chipAll.setOnClickListener(view -> setFilter(false));
        chipHidden.setOnClickListener(view -> setFilter(true));

        Button refreshButton = findViewById(R.id.refreshButton);
        refreshButton.setOnClickListener(view -> loadApps());

        Button restoreAllButton = findViewById(R.id.restoreAllButton);
        restoreAllButton.setOnClickListener(view -> confirmRestoreAll());

        Button supportScopeButton = findViewById(R.id.supportScopeButton);
        supportScopeButton.setOnClickListener(view -> showSupportScope());

        reloadConfig();
        loadApps();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!listLoaded && !loading) {
            loadApps();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        moduleApp.removeFrameworkListener(frameworkListener);
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    /** 从框架（或本地镜像）重新读取配置。 */
    private void reloadConfig() {
        configStore = new ConfigStore(this, moduleApp.service());
        ConfigStore.Snapshot snapshot = configStore.load();
        hiddenSet = snapshot.hidden;
        configSynced = snapshot.synced;
        configDegraded = snapshot.degraded;
        configUnconfirmed = snapshot.unconfirmed;
        adapter.setHiddenSet(hiddenSet);
        updateCounts();
        refreshStatus();
    }

    private void onFrameworkChanged() {
        reloadConfig();
    }

    // ------------------------------------------------------------------
    // 应用列表
    // ------------------------------------------------------------------

    private void loadApps() {
        if (loading) {
            return;
        }
        loading = true;
        listLoaded = false;
        updateEmptyState(true);

        final String selfPackage = getPackageName();
        executor.execute(() -> {
            List<LaunchableApp> loadedApps;
            Set<String> loadedProtected;
            try {
                loadedApps = AppEnumerator.enumerate(this, selfPackage);
                loadedProtected = AppEnumerator.protectedPackages(this, selfPackage);
            } catch (Throwable failure) {
                // 枚举整体失败也要复位 loading 并给出空列表，避免界面永久"加载中"。
                loadedApps = Collections.emptyList();
                loadedProtected = Collections.emptySet();
            }
            final List<LaunchableApp> apps = loadedApps;
            final Set<String> protectedSet = loadedProtected;
            final Map<String, Drawable> icons = new HashMap<>();
            PackageManager packageManager = getPackageManager();
            for (LaunchableApp app : apps) {
                try {
                    icons.put(app.packageName, packageManager.getApplicationIcon(app.packageName));
                } catch (Throwable ignored) {
                    // 单个图标取不到不影响列表。
                }
            }
            mainHandler.post(() -> {
                if (isDestroyed() || isFinishing()) {
                    // 页面已销毁：不得回写视图，保持状态一致即可。
                    return;
                }
                allApps = apps;
                protectedPackages = protectedSet;
                adapter.setIcons(icons);
                adapter.setProtectedPackages(protectedSet);
                adapter.setHiddenSet(hiddenSet);
                listLoaded = true;
                loading = false;
                updateCounts();
                applyFilter();
            });
        });
    }

    private void setFilter(boolean hiddenOnly) {
        if (showHiddenOnly == hiddenOnly) {
            return;
        }
        showHiddenOnly = hiddenOnly;
        updateChips();
        applyFilter();
    }

    private void updateChips() {
        chipAll.setBackgroundResource(showHiddenOnly ? R.drawable.bg_chip : R.drawable.bg_chip_on);
        chipAll.setTextColor(getColor(showHiddenOnly ? R.color.on_surface_variant : R.color.primary));
        chipHidden.setBackgroundResource(showHiddenOnly ? R.drawable.bg_chip_on : R.drawable.bg_chip);
        chipHidden.setTextColor(getColor(showHiddenOnly ? R.color.primary : R.color.on_surface_variant));
    }

    private void applyFilter() {
        String query = searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<LaunchableApp> shown = new ArrayList<>();
        for (LaunchableApp app : allApps) {
            if (showHiddenOnly && !hiddenSet.contains(app.packageName)) {
                continue;
            }
            if (query.isEmpty() || app.searchKey().contains(query)) {
                shown.add(app);
            }
        }
        adapter.submit(shown);
        updateEmptyState(shown.isEmpty());
    }

    private void updateEmptyState(boolean empty) {
        if (!listLoaded) {
            appList.setVisibility(View.GONE);
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText(R.string.list_loading);
            return;
        }
        if (empty) {
            appList.setVisibility(View.GONE);
            emptyText.setVisibility(View.VISIBLE);
            String query = searchInput.getText().toString().trim();
            if (!query.isEmpty()) {
                emptyText.setText(R.string.empty_search);
            } else if (showHiddenOnly) {
                emptyText.setText(R.string.empty_hidden_filter);
            } else {
                emptyText.setText(R.string.empty_list);
            }
        } else {
            appList.setVisibility(View.VISIBLE);
            emptyText.setVisibility(View.GONE);
        }
    }

    private void updateCounts() {
        int hiddenCount = hiddenSet.size();
        countText.setText(getString(R.string.count_total, allApps.size()));
        if (configUnconfirmed) {
            // 未确认状态：镜像计数只是"最后确认值"，不得表述为远端实际隐藏数量。
            restoreCountText.setText(getString(R.string.count_unconfirmed, hiddenCount));
        } else {
            restoreCountText.setText(hiddenCount == 0
                    ? getString(R.string.count_none)
                    : getString(R.string.count_hidden, hiddenCount));
        }
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------

    @Override
    public void onToggleHidden(LaunchableApp app, boolean hide) {
        if (protectedPackages.contains(app.packageName)) {
            toast(getString(R.string.toast_self_protected));
            postBindHiddenSet();
            return;
        }

        HiddenSet next = new HiddenSet(hiddenSet.snapshot());
        if (hide) {
            next.add(app.packageName);
        } else {
            next.remove(app.packageName);
        }

        final ConfigStore.SaveResult result = configStore.save(next);
        mainHandler.post(() -> {
            if (result.isApplied()) {
                hiddenSet = next;
                configSynced = true;
                configDegraded = false;
                configUnconfirmed = false;
            } else {
                // 失败：以框架侧状态重新同步。未确认状态下 load 只返回最后确认值，
                // 并保持"未确认"标记（缓存读取不能解除未知）。
                reloadConfig();
            }
            adapter.setHiddenSet(hiddenSet);
            if (result.isApplied()) {
                updateCounts();
                applyFilter();
                refreshStatus();
                toast(getString(R.string.toast_saved));
            } else {
                toast(result.message);
                updateCounts();
                applyFilter();
                refreshStatus();
            }
        });
    }

    private void postBindHiddenSet() {
        mainHandler.post(() -> adapter.setHiddenSet(hiddenSet));
    }

    @Override
    public void onLaunch(LaunchableApp app) {
        String component = app.resolvedComponent();
        if (component == null) {
            toast(getString(R.string.toast_no_entry));
            return;
        }
        int separator = component.indexOf('/');
        if (separator <= 0 || separator == component.length() - 1) {
            toast(getString(R.string.toast_no_entry));
            return;
        }

        Intent intent = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(new ComponentName(
                        component.substring(0, separator),
                        component.substring(separator + 1)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (Throwable failure) {
            toast(getString(R.string.toast_launch_failed, failure.getClass().getSimpleName()));
        }
    }

    private void confirmRestoreAll() {
        int count = hiddenSet.size();
        // 未确认状态（上次保存结果未知）必须始终允许提交空集：
        // 提交空集是重新提交用户意图、以一次成功的远程 commit 解除未知的途径。
        // 镜像计数为 0 不代表远端实际隐藏 0 个应用，不得据此拦截。
        if (RestoreGate.decide(count, configUnconfirmed)
                == RestoreGate.Decision.NOTHING_TO_RESTORE) {
            toast(getString(R.string.toast_nothing_to_restore));
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_restore_title)
                .setMessage(configUnconfirmed
                        ? getString(R.string.dialog_restore_unconfirmed_message, count)
                        : getString(R.string.dialog_restore_message, count))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_confirm, (dialog, which) -> restoreAll())
                .show();
    }

    private void restoreAll() {
        final ConfigStore.SaveResult result = configStore.save(new HiddenSet());
        mainHandler.post(() -> {
            if (result.isApplied()) {
                hiddenSet = new HiddenSet();
                configSynced = true;
                configDegraded = false;
                configUnconfirmed = false;
                adapter.setHiddenSet(hiddenSet);
                updateCounts();
                applyFilter();
                refreshStatus();
                toast(getString(R.string.toast_restored));
            } else {
                // 失败：以框架侧状态重新同步，不得伪装"已全部恢复"。
                // 未确认状态下 load 保持"未确认"标记与最后确认值。
                reloadConfig();
                adapter.setHiddenSet(hiddenSet);
                toast(result.message);
                updateCounts();
                applyFilter();
                refreshStatus();
            }
        });
    }

    private void showSupportScope() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_support_title)
                .setMessage(R.string.footer_note)
                .setPositiveButton(R.string.dialog_close, null)
                .show();
    }

    // ------------------------------------------------------------------
    // 状态卡
    // ------------------------------------------------------------------

    private void refreshStatus() {
        XposedService service = moduleApp.service();
        boolean connected = service != null;

        // 框架服务
        if (connected) {
            String name = safeText(service.getFrameworkName());
            int apiVersion = 0;
            try {
                apiVersion = service.getApiVersion();
            } catch (Throwable ignored) {
                // 读不到就显示 0，不猜测。
            }
            setDot(dotFramework, R.color.state_ok);
            valueFramework.setText(getString(R.string.framework_detail, name, apiVersion));
        } else {
            setDot(dotFramework, R.color.state_error);
            valueFramework.setText(R.string.value_disconnected);
        }

        // 作用域
        if (connected) {
            List<String> scope = null;
            try {
                scope = service.getScope();
            } catch (Throwable ignored) {
                scope = null;
            }
            if (scope == null) {
                setDot(dotScope, R.color.state_warn);
                valueScope.setText(R.string.scope_unreadable);
            } else if (scope.contains(Config.DEFAULT_TARGET_LAUNCHER)) {
                setDot(dotScope, R.color.state_ok);
                valueScope.setText(getString(R.string.scope_granted, Config.DEFAULT_TARGET_LAUNCHER));
            } else {
                setDot(dotScope, R.color.state_error);
                valueScope.setText(getString(R.string.scope_missing, Config.DEFAULT_TARGET_LAUNCHER));
            }
        } else {
            setDot(dotScope, R.color.state_idle);
            valueScope.setText(R.string.value_unknown);
        }

        // 隐藏设置：模块"保存了什么"（synced=框架读取且已确认；否则只是本地镜像）
        if (!connected) {
            setDot(dotConfig, R.color.state_warn);
            valueConfig.setText(R.string.config_local_only);
        } else if (configUnconfirmed) {
            setDot(dotConfig, R.color.state_error);
            valueConfig.setText(R.string.config_unconfirmed);
        } else if (!configSynced) {
            setDot(dotConfig, R.color.state_error);
            valueConfig.setText(R.string.config_read_failed);
        } else if (configDegraded) {
            setDot(dotConfig, R.color.state_error);
            valueConfig.setText(R.string.config_error);
        } else if (hiddenSet.isEmpty()) {
            setDot(dotConfig, R.color.state_idle);
            valueConfig.setText(R.string.config_empty);
        } else {
            setDot(dotConfig, R.color.state_ok);
            valueConfig.setText(getString(R.string.config_synced, hiddenSet.size()));
        }

        // 桌面生效：框架上报，不等于"已生效"
        if (connected) {
            List<HookedTarget> targets = null;
            try {
                targets = service.getRunningTargets();
            } catch (Throwable ignored) {
                targets = null;
            }
            HookedTarget matched = null;
            if (targets != null) {
                for (HookedTarget target : targets) {
                    String processName = target == null ? null : target.getProcessName();
                    if (processName != null && processName.startsWith(Config.DEFAULT_TARGET_LAUNCHER)) {
                        matched = target;
                        break;
                    }
                }
            }
            if (matched == null) {
                setDot(dotInject, R.color.state_idle);
                valueInject.setText(R.string.inject_none);
            } else {
                // 一律用"警告"色：框架说进程已注入，但模块拿不到 Hook 回执，
                // 无法证明图标真的被隐藏，因此不用"成功"色。
                setDot(dotInject, R.color.state_warn);
                valueInject.setText(getString(R.string.inject_reported,
                        matched.getProcessName() + " · " + matched.getState()));
            }
        } else {
            setDot(dotInject, R.color.state_idle);
            valueInject.setText(R.string.value_unknown);
        }
    }

    private void setDot(View dot, int colorRes) {
        if (dot == null) {
            return;
        }
        dot.setBackgroundTintList(ColorStateList.valueOf(getColor(colorRes)));
    }

    private static String safeText(String value) {
        return value == null || value.isEmpty() ? "未知框架" : value;
    }

    private void toast(String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    /** 供测试/排查使用：当前界面持有的隐藏集合副本。 */
    Set<String> currentHiddenPackages() {
        return new HashSet<>(hiddenSet.snapshot());
    }
}
