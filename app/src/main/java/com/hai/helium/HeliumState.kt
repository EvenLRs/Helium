package com.hai.helium

import android.Manifest
import android.content.Context
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hai.helium.action.ActionOrchestrator
import com.hai.helium.action.BatchThaw
import com.hai.helium.action.enrollWithRetry
import com.hai.helium.action.ForceStopAction
import com.hai.helium.action.FreezeProgressTracker
import com.hai.helium.action.FreezeEngine
import com.hai.helium.action.OperationCoordinator
import com.hai.helium.action.QuarantineTracker
import com.hai.helium.action.RefreezeAll
import com.hai.helium.action.SwitchFreezeMethod
import com.hai.helium.action.ThawAndOpen
import com.hai.helium.action.ThawProgressTracker
import com.hai.helium.action.TransitionPlanner
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.exec.ExecResult
import com.hai.helium.exec.Operation
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.exec.UserResolver
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.HomeZones
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ManagedStore
import com.hai.helium.managed.ManagedView
import com.hai.helium.managed.MissingEntryCleaner
import com.hai.helium.managed.OnboardingGate
import com.hai.helium.managed.PendingFreeze
import com.hai.helium.managed.ProtectedPackages
import com.hai.helium.managed.SettingsStore
import com.hai.helium.platform.AppStateReader
import com.hai.helium.platform.LsposedIconHide
import com.hai.helium.platform.PackageState
import com.hai.helium.restore.AutoFreezeScheduler
import com.hai.helium.restore.LeavePolicy
import com.hai.helium.restore.PendingFreezeLedger
import com.hai.helium.restore.RefreezeService
import com.hai.helium.restore.UsageEventsLeaveDetector
import com.hai.helium.shortcut.IconCache
import com.hai.helium.shortcut.ShortcutPublisher
import com.hai.helium.shortcut.ShortcutTokenManager
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AppEntry(val app: LaunchableApp, val icon: Drawable?) {
    val packageName get() = app.packageName
}

internal data class FrameworkStatus(
    val connected: Boolean = false,
    val name: String = "",
    val api: Int = 0,
    val scope: List<String>? = null,
    val injectedProcesses: List<String> = emptyList(),
    val injectedKnown: Boolean = false,
    val endpointsConfirmed: Boolean = false,
    val connecting: Boolean = false,
) {
    val systemMissing get() = scope?.contains("system") == false
}

internal data class HeliumState(
    val apps: List<AppEntry> = emptyList(),
    val protected: Set<String> = emptySet(),
    val hidden: Set<String> = emptySet(),
    val managed: Map<String, ManagedEntry> = emptyMap(),
    val zones: HomeZones = HomeZones.partition(emptyList()),
    val missingEntries: List<ManagedEntry> = emptyList(),
    val pendingCount: Int = 0,
    val unknownCount: Int = 0,
    val externallyThawedCount: Int = 0,
    val cannotThawCount: Int = 0,
    val storeReadOnly: Boolean = false,
    val freezeMethod: FreezeMethod? = null,
    val defaultIconHidden: Boolean = true,
    val defaultFrozenUser: Boolean = true,
    val defaultFrozenSystem: Boolean = false,
    val forceStopOnFreeze: Boolean = true,
    val autoFreeze: Boolean = false,
    val autoFreezeTiming: SettingsStore.AutoFreezeTiming = SettingsStore.AutoFreezeTiming.LEAVE,
    val autoFreezeDegraded: Boolean = false,
    val hasUsageAccess: Boolean = false,
    val hasPostNotifications: Boolean = true,
    val autoFreezeFailedCount: Int = 0,
    val pendingRecords: List<ManagedStore.PendingRecord> = emptyList(),
    val protection: ProtectedPackages.ProtectionSnapshot = ProtectedPackages.ProtectionSnapshot.of(emptySet(), false),
    val framework: FrameworkStatus = FrameworkStatus(),
    val channel: ChannelStatus = ChannelStatus.probing(),
    val channelPreference: SettingsStore.ChannelPreference = SettingsStore.ChannelPreference.AUTO,
    val thawingPkg: String? = null,
    val thawingPkgs: Set<String> = emptySet(),
    val batchThawing: Boolean = false,
    val refreezing: Boolean = false,
    val activeSwitchJob: ManagedStore.SwitchJobRecord? = null,
    val switchBusy: Boolean = false,
    val mismatchCount: Int = 0,
    val showOnboarding: Boolean = false,
    val synced: Boolean = false,
    val unconfirmed: Boolean = false,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val saving: Boolean = false,
    val reconciling: Boolean = false,
    val freezingPkgs: Set<String> = emptySet(),
    val freezeFailedPkgs: Set<String> = emptySet(),
    val unresolvedIntentPkgs: Set<String> = emptySet(),
) {
    val hasAnyFrozenEntry: Boolean
        get() = managed.values.any { it.frozen }
}

internal data class SaveOutcome(
    val result: ConfigStore.SaveResult,
    val restoration: Boolean,
    val liftOff: LiftOff? = null,
    val batch: ActionOrchestrator.BatchResult? = null,
    val blockedBySimulation: Boolean = false,
)

internal object SimulationSaveGuard {
    fun blockedOutcome(restoration: Boolean): SaveOutcome = SaveOutcome(
        result = ConfigStore.SaveResult(ConfigStore.SaveStatus.FAILED_RESTORED, "调试模拟中，不执行保存"),
        restoration = restoration,
        blockedBySimulation = true,
    )

    fun <T> runIfAllowed(simulationActive: Boolean, block: () -> T): T? {
        if (simulationActive) return null
        return block()
    }
}

internal class HeliumModel : ViewModel() {
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(HeliumState())
    val state = mutableState.asStateFlow()
    private val mutableOutcome = MutableStateFlow<SaveOutcome?>(null)
    val outcome = mutableOutcome.asStateFlow()
    @Volatile
    private var remoteUnavailable = false
    private var remoteUnavailableGeneration = 0L
    private var simulatedUnconfirmed = false
    private val quarantine = QuarantineTracker()
    private var channelSub: ChannelManager.Subscription? = null
    private var launcherApps: LauncherApps? = null
    private var launcherCallback: LauncherApps.Callback? = null
    private var packageRefresh: Job? = null

    // 以下字段只在主线程读写。
    private var refreshQueued = false
    private var queuedEnumerate = false
    private var fullAppsEnumerated = false
    private var pendingAppRefreshes = 0
    private var inFlightApply: Set<String> = emptySet()
    private var freezeSub: AutoCloseable? = null
    private var thawSub: AutoCloseable? = null
    private val projections = Mutex()
    private var projectedActive: Set<String> = emptySet()
    private var abandonedIntents: Set<String> = emptySet()
    private val freezeEvents = Channel<FreezeProgressTracker.Event>(Channel.UNLIMITED)
    private val thawEvents = Channel<ThawProgressTracker.Event>(Channel.UNLIMITED)

    // 批量解冻结果保存在 ViewModel 中，Activity 重建后仍可由新界面展示。
    private val mutableBatchThawOutcome = MutableStateFlow<BatchThaw.BatchOutcome?>(null)
    val pendingBatchThawOutcome = mutableBatchThawOutcome.asStateFlow()

    internal fun publishBatchThawOutcome(outcome: BatchThaw.BatchOutcome) {
        mutableBatchThawOutcome.value = outcome
    }

    fun consumeBatchThawOutcome(outcome: BatchThaw.BatchOutcome) {
        mutableBatchThawOutcome.compareAndSet(outcome, null)
    }

    @Volatile
    private var latestSimulation: UiSimulation = UiSimulation.from(null)

    private fun ensureChannelObserved(context: Context, simulation: UiSimulation) {
        latestSimulation = simulation
        if (channelSub != null) return
        val appContext = context.applicationContext
        val module = appContext as ModuleApp
        val cm = module.channelManager()
        channelSub = cm.observe { status ->
            val activeSim = latestSimulation
            val effective = activeSim.overrideChannelStatus(status)
            val prevReady = state.value.channel.isReady()
            if (BuildConfig.DEBUG) {
                android.util.Log.d(
                    "HeliumChannelDiag",
                    "[HeliumModel] observe simActive=${activeSim.isActive} avail=${effective.availability} active=${effective.activeChannel} shizukuUid=${effective.shizukuUid} rootOk=${effective.rootAvailable} caps=${effective.capabilities?.methods}",
                )
            }
            val preference = module.settingsStore().channelPreference
            mutableState.update { it.withChannel(effective).copy(channelPreference = preference) }
            if (!prevReady && effective.isReady() && !activeSim.isActive) {
                viewModelScope.launch {
                    val hasIntents = withContext(Dispatchers.IO) {
                        module.managedStore().load().intents.isNotEmpty()
                    }
                    if (hasIntents) {
                        refresh(appContext, latestSimulation, enumerate = false)
                    }
                }
            }
        }
        val current = cm.status()
        val effectiveCurrent = latestSimulation.overrideChannelStatus(current)
        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "HeliumChannelDiag",
                "[HeliumModel] initSub simActive=${latestSimulation.isActive} avail=${effectiveCurrent.availability} active=${effectiveCurrent.activeChannel} shizukuUid=${effectiveCurrent.shizukuUid} rootOk=${effectiveCurrent.rootAvailable}",
            )
        }
        val preference = module.settingsStore().channelPreference
        mutableState.update { it.withChannel(effectiveCurrent).copy(channelPreference = preference) }
    }

    private fun ensureLauncherAppsObserved(context: Context) {
        if (launcherCallback != null) return
        val application = context.applicationContext
        val service = application.getSystemService(LauncherApps::class.java) ?: return
        val packagesChanged = linkedSetOf<String>()
        val callback = object : LauncherApps.Callback() {
            private fun schedule(user: UserHandle, vararg packages: String) {
                if (user != Process.myUserHandle() || packages.isEmpty()) return
                packagesChanged.addAll(packages)
                packageRefresh?.cancel()
                packageRefresh = viewModelScope.launch {
                    delay(500L)
                    // 本应用正在改动包状态时（如批量冻结/解冻）等它结束，避免中途重扫和对账。
                    state.first {
                        !it.refreezing && !it.batchThawing && !it.saving && !it.switchBusy &&
                            it.thawingPkg == null && it.thawingPkgs.isEmpty()
                    }
                    val shouldReconcile = packagesChanged.any { state.value.managed[it]?.frozen == true }
                    packagesChanged.clear()
                    if (fullAppsEnumerated) refreshApps(application, showIndicator = false)
                    else refreshManagedApps(application)
                    if (shouldReconcile) refresh(application, latestSimulation, enumerate = false)
                }
            }

            // 暂停/恢复不改变图标，只有这些回调需要丢弃缓存。
            private fun iconsChanged(user: UserHandle, vararg packages: String) {
                if (user == Process.myUserHandle()) packages.forEach(AppIconCache::invalidate)
                schedule(user, *packages)
            }

            override fun onPackageAdded(packageName: String, user: UserHandle) = iconsChanged(user, packageName)
            override fun onPackageRemoved(packageName: String, user: UserHandle) = iconsChanged(user, packageName)
            override fun onPackageChanged(packageName: String, user: UserHandle) = iconsChanged(user, packageName)
            override fun onPackagesSuspended(packages: Array<out String>, user: UserHandle) =
                schedule(user, *packages)
            override fun onPackagesUnsuspended(packages: Array<out String>, user: UserHandle) =
                schedule(user, *packages)
            override fun onPackagesAvailable(packages: Array<out String>, user: UserHandle, replacing: Boolean) =
                iconsChanged(user, *packages)
            override fun onPackagesUnavailable(packages: Array<out String>, user: UserHandle, replacing: Boolean) =
                iconsChanged(user, *packages)
        }
        runCatching {
            service.registerCallback(callback, Handler(Looper.getMainLooper()))
        }.onSuccess {
            launcherApps = service
            launcherCallback = callback
        }
    }

    private fun enumerateApps(context: Context): List<AppEntry> =
        AppEnumerator.enumerate(context).map { AppEntry(it, null) }

    private fun enumerateManaged(context: Context, packages: Set<String>): List<AppEntry> =
        AppEnumerator.enumeratePackages(context, packages).map { AppEntry(it, null) }

    /** @param showIndicator 后台包变化触发的重扫不显示顶部刷新指示。 */
    fun refreshApps(context: Context, showIndicator: Boolean = true) {
        val application = context.applicationContext
        if (showIndicator) {
            pendingAppRefreshes++
            mutableState.update { it.copy(refreshing = true) }
        }
        viewModelScope.launch {
            try {
                operations.withLock {
                    val (apps, protected, protection) = withContext(Dispatchers.IO) {
                        val apps = runCatching { enumerateApps(application) }.getOrNull()
                        val protected = AppEnumerator.protectedPackages(application)
                        val protection = ProtectedPackages.loadSnapshot(application, protected, false)
                        Triple(apps, protected, protection)
                    }
                    if (apps != null) fullAppsEnumerated = true
                    mutableState.update {
                        it.copy(apps = apps ?: it.apps, protected = protected, protection = protection)
                    }
                }
            } finally {
                if (showIndicator) {
                    pendingAppRefreshes--
                    mutableState.update { it.copy(refreshing = pendingAppRefreshes > 0) }
                }
            }
        }
    }

    /** 尚未做过全量枚举时，包变化只需重查受管应用。 */
    private fun refreshManagedApps(context: Context) {
        viewModelScope.launch {
            operations.withLock {
                val managed = state.value.managed.keys + state.value.hidden
                val (apps, protected, protection) = withContext(Dispatchers.IO) {
                    val protected = AppEnumerator.protectedPackages(context)
                    Triple(
                        enumerateManaged(context, managed),
                        protected,
                        ProtectedPackages.loadSnapshot(context, protected, false),
                    )
                }
                mutableState.update { it.copy(apps = apps, protected = protected, protection = protection) }
            }
        }
    }

    override fun onCleared() {
        packageRefresh?.cancel()
        launcherCallback?.let { callback -> runCatching { launcherApps?.unregisterCallback(callback) } }
        launcherCallback = null
        launcherApps = null
        channelSub?.close()
        channelSub = null
        freezeSub?.close()
        freezeSub = null
        freezeEvents.close()
        thawSub?.close()
        thawSub = null
        thawEvents.close()
        super.onCleared()
    }

    private fun isBatchThawActive(s: HeliumState = state.value): Boolean =
        s.batchThawing || s.thawingPkgs.isNotEmpty()

    private fun ensureThawObserved(module: ModuleApp) {
        if (thawSub != null) return
        // 单一消费者按事件顺序投影：每解冻完一个应用立即刷新状态与待冻结计数。
        viewModelScope.launch {
            for (event in thawEvents) {
                projections.withLock {
                    val store = if (event.finishedPackage == null) null else withContext(Dispatchers.IO) {
                        latestSimulation.overrideStoreSnapshot(module.managedStore().load())
                    }
                    mutableState.update { it.applyThawEvent(event, store) }
                }
            }
        }
        thawSub = module.thawProgressTracker().observe { thawEvents.trySend(it) }
    }

    private fun ensureFreezeObserved(module: ModuleApp) {
        if (freezeSub != null) return
        // 单一消费者按事件顺序投影：完成的应用立即刷新徽记，不等整批结束。
        viewModelScope.launch {
            for (event in freezeEvents) {
                projections.withLock {
                    val store = if (event.finishedPackage == null) null else withContext(Dispatchers.IO) {
                        latestSimulation.overrideStoreSnapshot(module.managedStore().load())
                    }
                    projectedActive = event.activePackages
                    if (store != null) {
                        inFlightApply = HomeStateReducer.inFlightApplyPkgs(store, abandonedIntents)
                    }
                    mutableState.update { it.applyFreezeEvent(event, store, inFlightApply) }
                }
            }
        }
        freezeSub = module.freezeProgressTracker().observe { freezeEvents.trySend(it) }
    }

    fun onFrameworkChanged(context: Context, simulation: UiSimulation) {
        if ((context.applicationContext as ModuleApp).service() != null) remoteUnavailable = false
        refresh(context, simulation)
    }

    /** 回到前台：先做自动冻结的降级/服务检查，再刷新一次。 */
    fun onForegroundResume(context: Context, simulation: UiSimulation) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { checkAutoFreezeService(context) }
            refresh(context, simulation)
        }
    }

    private fun checkAutoFreezeService(context: Context) {
        val module = context.applicationContext as ModuleApp
        val settings = module.settingsStore()
        if (!settings.isAutoFreeze) return
        val hasUsage = UsageEventsLeaveDetector.hasUsageStatsAccess(context)
        val decision = LeavePolicy.resolve(
            settings.autoFreezeTiming, hasUsage, Build.VERSION.SDK_INT, hasPostNotifications(context))
        settings.isAutoFreezeDegraded = decision.degraded
        if (PendingFreezeLedger(module.managedStore(), settings).list().isNotEmpty()) {
            RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context))
        }
    }

    private fun hasPostNotifications(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

    fun refresh(context: Context, simulation: UiSimulation, enumerate: Boolean = false) {
        ensureChannelObserved(context, simulation)
        ensureLauncherAppsObserved(context)
        val module = context.applicationContext as ModuleApp
        ensureFreezeObserved(module)
        ensureThawObserved(module)
        // 合并排队中的请求：最多一个在执行、一个在等待。
        queuedEnumerate = queuedEnumerate || enumerate
        if (refreshQueued) return
        refreshQueued = true
        viewModelScope.launch {
            withLockOutsideBatchThaw(operations, state) {
                val wantEnumerate = queuedEnumerate
                val activeSimulation = latestSimulation
                refreshQueued = false
                queuedEnumerate = false
                val coldStart = state.value.loading
                if (coldStart) {
                    // Root 探测在通道线程并行进行，首屏不等待，也不会先报"无通道"。
                    module.channelManager().ensureInitialAutoRootProbe()
                    loadHomeFast(context, activeSimulation)
                }
                reconcileInBackground(context, activeSimulation, wantEnumerate, coldStart)
            }
        }
    }

    private class HomeRead(
        val apply: (HeliumState) -> HeliumState,
        val service: XposedService?,
        val config: ConfigStore.Snapshot,
        val store: ManagedStore.Snapshot,
        val storeIsReal: Boolean,
        val view: ManagedView,
        val added: List<AppEntry>,
    )

    /**
     * 读取框架配置与存储并一次性提交。期间持有投影锁，进度事件不会插到读取和提交之间；
     * 框架换代或存储有新写入则整体重读，绝不先提交旧快照。
     */
    private suspend fun publishHome(
        context: Context,
        simulation: UiSimulation,
        enumerate: Boolean,
        baseApps: () -> List<AppEntry>,
        missingOf: (Set<String>, List<AppEntry>) -> Set<String>,
        extra: (HeliumState) -> HeliumState,
    ): HomeRead {
        val module = context.applicationContext as ModuleApp
        return projections.withLock {
            val read = readStable({ module.serviceGeneration() to module.managedStore().currentVersion() }) {
                // 新的 binder 到来后，之前保存时得出的"未连接"作废。
                if (remoteUnavailable && module.serviceGeneration() != remoteUnavailableGeneration) {
                    remoteUnavailable = false
                }
                val known = baseApps()
                withContext(Dispatchers.IO) {
                    val service = module.service()
                    val config = readConfig(context, service, simulation)
                    val real = module.managedStore().load()
                    val store = simulation.overrideStoreSnapshot(real)
                    val candidates = LinkedHashSet<String>()
                    candidates.addAll(config.hidden.snapshot())
                    candidates.addAll(store.entries.keys)
                    // 首屏只含受管应用；新出现的受管包（如框架连上后读到的远端名单）需补充枚举。
                    val present = known.mapTo(HashSet()) { it.packageName }
                    val added = enumerateManaged(context, candidates - present)
                    val missing = simulation.overrideMissingPackages(missingOf(candidates, known + added))
                    val view = ManagedView.build(config.hidden, store, missing)
                    if (config.synced || enumerate || remoteUnavailable && runCatching {
                            service?.getRemotePreferences(Config.PREFS_GROUP) != null
                        }.getOrDefault(false)
                    ) remoteUnavailable = false
                    HomeRead(
                        commonState(context, service, config, view, store, simulation),
                        service, config, store, store === real, view, added,
                    )
                }
            }
            inFlightApply = HomeStateReducer.inFlightApplyPkgs(read.store, abandonedIntents)
            mutableState.update { current ->
                val next = extra(read.apply(current))
                val present = next.apps.mapTo(HashSet()) { it.packageName }
                next.copy(
                    apps = next.apps + read.added.filter { it.packageName !in present },
                    framework = next.framework.guardAgainstStaleDisconnect(
                        !remoteUnavailable && module.service() != null),
                    freezingPkgs = projectedActive + inFlightApply,
                )
            }
            read
        }
    }

    /** 第一阶段：只读本地数据和受管应用，立即出首屏。 */
    private suspend fun loadHomeFast(context: Context, simulation: UiSimulation) {
        val module = context.applicationContext as ModuleApp
        val (protSet, protection, pending) = withContext(Dispatchers.IO) {
            val protSet = AppEnumerator.protectedPackages(context)
            val real = module.managedStore().load()
            Triple(
                protSet,
                ProtectedPackages.loadSnapshot(context, protSet, false),
                simulation.overrideStoreSnapshot(real) === real && hasPendingIntents(real),
            )
        }
        publishHome(
            context, simulation,
            enumerate = false,
            baseApps = { emptyList() },
            missingOf = { candidates, apps -> candidates - apps.mapTo(HashSet()) { it.packageName } },
        ) { next ->
            next.copy(
                apps = emptyList(),
                protected = protSet,
                protection = protection,
                reconciling = pending,
                loading = false,
            )
        }
        viewModelScope.launch {
            AppIconCache.prefetch(
                context.applicationContext,
                state.value.apps.map { it.packageName },
                AppIconCache.sizePx(),
            )
        }
    }

    private fun hasPendingIntents(store: ManagedStore.Snapshot): Boolean = !store.isReadOnly &&
        (store.intents.isNotEmpty() || store.clearIntents.isNotEmpty() || store.saveIntents.isNotEmpty())

    /** 配置、存储视图、设置和框架状态的公共部分；IO 读取在此完成，返回的函数在主线程应用。 */
    private fun commonState(
        context: Context,
        service: XposedService?,
        config: ConfigStore.Snapshot,
        view: ManagedView,
        store: ManagedStore.Snapshot,
        simulation: UiSimulation,
    ): (HeliumState) -> HeliumState {
        val module = context.applicationContext as ModuleApp
        val settings = module.settingsStore()
        val cm = module.channelManager()
        val method = settings.freezeMethod
        val defaultIconHidden = settings.isDefaultIconHidden
        val defaultFrozenUser = settings.isDefaultFrozenUser
        val defaultFrozenSystem = settings.isDefaultFrozenSystem
        val forceStop = settings.isForceStopOnFreeze
        val autoFreeze = settings.isAutoFreeze
        val timing = settings.autoFreezeTiming
        val degraded = settings.isAutoFreezeDegraded
        val preference = settings.channelPreference
        val hasUsage = UsageEventsLeaveDetector.hasUsageStatsAccess(context)
        val hasNotif = hasPostNotifications(context)
        val framework = frameworkStatus(service, module.isFrameworkConnecting(), simulation)
        return { current ->
            val channel = simulation.overrideChannelStatus(cm.status())
            val next = current.withStore(view, store, method, channel)
            next.copy(
                hidden = view.effectiveHiddenSet().snapshot(),
                activeSwitchJob = store.switchJobs.firstOrNull(),
                freezeMethod = method,
                defaultIconHidden = defaultIconHidden,
                defaultFrozenUser = defaultFrozenUser,
                defaultFrozenSystem = defaultFrozenSystem,
                forceStopOnFreeze = forceStop,
                autoFreeze = autoFreeze,
                autoFreezeTiming = timing,
                autoFreezeDegraded = degraded,
                hasUsageAccess = hasUsage,
                hasPostNotifications = hasNotif,
                framework = framework,
                channel = channel,
                channelPreference = preference,
                synced = config.synced,
                unconfirmed = config.unconfirmed || simulatedUnconfirmed,
            )
        }
    }

    /** 第二阶段：通道探测、意图对账、外部解冻、缺失检查等。 */
    private suspend fun reconcileInBackground(
        context: Context,
        simulation: UiSimulation,
        enumerate: Boolean,
        coldStart: Boolean,
    ) {
        val module = context.applicationContext as ModuleApp
        mutableState.update { it.copy(refreshing = pendingAppRefreshes > 0 || (enumerate && !coldStart)) }
        try {
            val needsReconcile = withContext(Dispatchers.IO) {
                val real = module.managedStore().load()
                simulation.overrideStoreSnapshot(real) === real && hasPendingIntents(real)
            }
            mutableState.update { it.copy(reconciling = needsReconcile) }
            if (enumerate) AppIconCache.invalidateAll()
            val previous = state.value
            var abandoned: Set<String>? = null
            val work = withContext(Dispatchers.IO) {
                val service = module.service()
                val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                val storeVerBefore = coord.currentVersion()
                val snapshot = readConfig(context, service, simulation)
                var realStore = module.managedStore().load()
                val storeSnapshotPre = simulation.overrideStoreSnapshot(realStore)
                if (storeSnapshotPre === realStore && !realStore.isReadOnly &&
                    coord.repairIconHiddenMirror(snapshot, storeVerBefore) > 0
                ) {
                    realStore = module.managedStore().load()
                }
                val cm = module.channelManager()
                val realChannel = if (enumerate || cm.status().availability == ChannelAvailability.UNKNOWN_PROBING) {
                    runCatching { cm.probeNow(enumerate) }.getOrDefault(cm.status())
                } else {
                    cm.ensureInitialAutoRootProbe()
                    cm.status()
                }
                val channelStatus = simulation.overrideChannelStatus(realChannel)
                val settings = module.settingsStore()

                val fullApps = if (enumerate) runCatching { enumerateApps(context) }.getOrNull() else null
                val protSet = if (enumerate) AppEnumerator.protectedPackages(context) else previous.protected
                val protSnap = ProtectedPackages.loadSnapshot(context, protSet, false)

                val stateReader = AppStateReader(context)
                if (storeSnapshotPre === realStore && !realStore.isReadOnly) {
                    val lease = if (channelStatus.isReady()) {
                        runCatching {
                            cm.acquire(Operation.readState("android", UserResolver.OWNER_USER_ID), null, null)
                        }.getOrNull()
                    } else null
                    val probeExec = if (lease != null && lease.acquired) lease.executor else null
                    try {
                        if (realStore.intents.isNotEmpty()) {
                            val failed = runCatching { coord.reconcileOnStartup(stateReader, probeExec) }.isFailure
                            realStore = module.managedStore().load()
                            abandoned = if (failed) realStore.intents.mapTo(HashSet()) { it.id } else emptySet()
                        }
                        if (realStore.clearIntents.isNotEmpty()) {
                            val cleaner = MissingEntryCleaner(
                                module.managedStore(),
                                IconCache.inFilesDir(context.filesDir),
                                ShortcutPublisher(context),
                            )
                            runCatching {
                                coord.reconcileClearIntents(
                                    stateReader, probeExec, snapshot, cleaner, UserResolver.OWNER_USER_ID)
                            }
                            realStore = module.managedStore().load()
                        }
                        if (realStore.saveIntents.isNotEmpty()) {
                            val tm = ShortcutTokenManager.from(context, module.managedStore())
                            runCatching {
                                coord.reconcileSaveIntents(
                                    snapshot,
                                    OperationCoordinator.SaveRetirer { pkg, uid, ms ->
                                        tm.retireToken(pkg, uid, ms)
                                    },
                                    UserResolver.OWNER_USER_ID,
                                )
                            }
                            realStore = module.managedStore().load()
                        }
                        // 意图对账结束，恢复冻结区点击。
                        withContext(Dispatchers.Main) { mutableState.update { it.copy(reconciling = false) } }
                        val verBeforeReconcile = coord.currentVersion()
                        if (coord.reconcileExternalThaw(
                                stateReader, probeExec, UserResolver.OWNER_USER_ID, verBeforeReconcile) > 0
                        ) {
                            realStore = module.managedStore().load()
                        }
                        if (settings.isAutoFreeze && !realStore.isReadOnly) {
                            val store = module.managedStore()
                            val added = runCatching {
                                PendingFreezeLedger(store, settings).registerExternallyThawed(
                                    realStore.entries.values,
                                    { pkg ->
                                        stateReader.exists(pkg, UserResolver.OWNER_USER_ID, null) != PackageState.Exists.MISSING
                                    },
                                    System.currentTimeMillis(),
                                )
                            }.getOrDefault(0)
                            if (added > 0) {
                                realStore = store.load()
                                RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context))
                            }
                        }
                    } finally {
                        lease?.close()
                    }
                }
                Triple(fullApps, protSet, protSnap)
            }
            abandoned?.let { abandonedIntents = it }
            val (fullApps, protSet, protSnap) = work
            val stateReader = AppStateReader(context)
            val read = publishHome(
                context, simulation,
                enumerate = enumerate,
                baseApps = { fullApps ?: state.value.apps },
                missingOf = { candidates, _ ->
                    candidates.filterTo(LinkedHashSet()) {
                        stateReader.exists(it, UserResolver.OWNER_USER_ID, null) == PackageState.Exists.MISSING
                    }
                },
            ) { next ->
                if (fullApps != null) fullAppsEnumerated = true
                next.copy(
                    apps = fullApps ?: next.apps,
                    protected = protSet,
                    protection = protSnap,
                    freezeFailedPkgs = if (enumerate) emptySet() else next.freezeFailedPkgs,
                    loading = false,
                    refreshing = pendingAppRefreshes > 0,
                )
            }
            val shouldOnboard = withContext(Dispatchers.IO) { finishReconcile(context, simulation, read) }
            mutableState.update { it.copy(showOnboarding = shouldOnboard) }
        } finally {
            mutableState.update { it.copy(reconciling = false, refreshing = pendingAppRefreshes > 0) }
        }
    }

    /** 依赖已提交视图的收尾：回收未登记的快捷方式凭据、判断是否进入引导。 */
    private fun finishReconcile(context: Context, simulation: UiSimulation, read: HomeRead): Boolean {
        val module = context.applicationContext as ModuleApp
        val settings = module.settingsStore()
        val store = read.store
        if (read.storeIsReal && !store.isReadOnly) {
            val effectiveView = if (read.config.synced && !read.config.unconfirmed && !read.config.degraded) {
                read.view
            } else null
            runCatching {
                ShortcutTokenManager.from(context, module.managedStore())
                    .reconcileUnregisteredTokens(effectiveView, UserResolver.OWNER_USER_ID, System.currentTimeMillis())
            }
        }
        val mirrorHiddenEmpty = ConfigStore(context, null).load().hidden.isEmpty
        val shouldOnboard = simulation.forceOnboarding || OnboardingGate.shouldShow(
            settings.isOnboardingDone,
            store.state,
            mirrorHiddenEmpty,
            store.entries.isEmpty(),
        )
        if (!shouldOnboard && !settings.isOnboardingDone && !store.isReadOnly) {
            // 升级用户静默标记完成
            settings.isOnboardingDone = true
        }
        return shouldOnboard
    }

    fun clearSimulationResult() {
        simulatedUnconfirmed = false
    }

    fun refreshChannel(context: Context, simulation: UiSimulation) {
        ensureChannelObserved(context, simulation)
        val module = context.applicationContext as ModuleApp
        module.channelManager().refresh(true)
    }

    fun setChannelPreference(
        context: Context,
        simulation: UiSimulation,
        pref: SettingsStore.ChannelPreference,
    ) {
        val module = context.applicationContext as ModuleApp
        module.settingsStore().channelPreference = pref
        mutableState.value = state.value.copy(channelPreference = pref)
        refreshChannel(context, simulation)
    }

    fun setFreezeMethod(context: Context, method: FreezeMethod) {
        val module = context.applicationContext as ModuleApp
        module.settingsStore().freezeMethod = method
        mutableState.value = state.value.copy(freezeMethod = method)
    }

    fun planSwitchMethod(context: Context, target: FreezeMethod): SwitchFreezeMethod.Plan {
        val module = context.applicationContext as ModuleApp
        val st = state.value
        val view = ManagedView.build(
            HiddenSet(st.hidden),
            module.managedStore().load(),
            st.missingEntries.map { it.packageName }.toSet(),
        )
        return SwitchFreezeMethod.plan(view, st.freezeMethod, target, st.channel.capabilities)
    }

    fun startSwitchMethod(
        context: Context,
        simulation: UiSimulation,
        plan: SwitchFreezeMethod.Plan,
    ) {
        if (state.value.switchBusy || isBatchThawActive()) return
        mutableState.value = state.value.copy(switchBusy = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                val reader = AppStateReader(context)
                val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                val switcher = SwitchFreezeMethod(coord, module.settingsStore(), engine, reader)
                val lease = module.channelManager().acquire(Operation.probeId(), null, null)
                val exec = if (lease.acquired) simulation.wrapExecutor(lease.executor) else null
                try {
                    switcher.start(
                        plan, UserResolver.OWNER_USER_ID,
                        state.value.forceStopOnFreeze, state.value.protection, exec,
                    )
                } finally {
                    lease.close()
                }
            }
            mutableState.value = state.value.copy(switchBusy = false, activeSwitchJob = result.job)
            refresh(context, simulation, enumerate = false)
        }
    }

    fun submitSwitchDecision(
        context: Context,
        simulation: UiSimulation,
        jobId: String,
        decisionId: String,
        decision: SwitchFreezeMethod.FailureDecision,
    ) {
        if (state.value.switchBusy || isBatchThawActive()) return
        mutableState.value = state.value.copy(switchBusy = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                val reader = AppStateReader(context)
                val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                val switcher = SwitchFreezeMethod(coord, module.settingsStore(), engine, reader)
                val lease = module.channelManager().acquire(Operation.probeId(), null, null)
                val exec = if (lease.acquired) simulation.wrapExecutor(lease.executor) else null
                try {
                    switcher.submitDecision(
                        jobId, decisionId, decision, UserResolver.OWNER_USER_ID,
                        state.value.forceStopOnFreeze, state.value.protection, exec,
                    )
                } finally {
                    lease.close()
                }
            }
            mutableState.value = state.value.copy(switchBusy = false, activeSwitchJob = result.job)
            refresh(context, simulation, enumerate = false)
        }
    }

    fun dismissSwitchJob(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val module = context.applicationContext as ModuleApp
            module.managedStore().update { s ->
                s.toBuilder().replaceSwitchJobs(emptyList()).buildForCommit()
            }
            mutableState.value = state.value.copy(activeSwitchJob = null)
        }
    }

    fun updateDefaults(
        context: Context,
        iconHidden: Boolean? = null,
        frozenUser: Boolean? = null,
        frozenSystem: Boolean? = null,
        forceStop: Boolean? = null,
    ) {
        val s = (context.applicationContext as ModuleApp).settingsStore()
        iconHidden?.let { s.isDefaultIconHidden = it }
        frozenUser?.let { s.isDefaultFrozenUser = it }
        frozenSystem?.let { s.isDefaultFrozenSystem = it }
        forceStop?.let { s.isForceStopOnFreeze = it }
        mutableState.value = state.value.copy(
            defaultIconHidden = s.isDefaultIconHidden,
            defaultFrozenUser = s.isDefaultFrozenUser,
            defaultFrozenSystem = s.isDefaultFrozenSystem,
            forceStopOnFreeze = s.isForceStopOnFreeze,
        )
    }

    fun tryGrantUsageAccess(
        context: Context,
        onResult: (granted: Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            val granted = withContext(Dispatchers.IO) {
                if (UsageEventsLeaveDetector.hasUsageStatsAccess(context)) {
                    return@withContext true
                }
                val module = context.applicationContext as ModuleApp
                val active = module.channelManager().probeNow().activeChannel ?: return@withContext false
                val lease = module.channelManager().acquire(
                    Operation.grantUsage(UserResolver.OWNER_USER_ID),
                    active,
                    null,
                )
                try {
                    if (!lease.acquired || lease.executor == null) {
                        false
                    } else {
                        val res = lease.executor.run(Operation.grantUsage(UserResolver.OWNER_USER_ID))
                        res.status == ExecResult.Status.OK && UsageEventsLeaveDetector.hasUsageStatsAccess(context)
                    }
                } finally {
                    lease.close()
                }
            }
            onResult(granted)
        }
    }

    fun finalizeEnableAutoFreeze(context: Context, simulation: UiSimulation) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val settings = module.settingsStore()
                val store = module.managedStore()
                val hasUsage = UsageEventsLeaveDetector.hasUsageStatsAccess(context)
                val hasNotif = Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                val decision = LeavePolicy.resolve(settings.autoFreezeTiming, hasUsage, Build.VERSION.SDK_INT, hasNotif)
                settings.isAutoFreeze = true
                settings.isAutoFreezeDegraded = decision.degraded
                val ledger = PendingFreezeLedger(store, settings)
                val reader = AppStateReader(context)
                ledger.backfillThawed(
                    store.load().entries.values,
                    { pkg -> reader.read(pkg, UserResolver.OWNER_USER_ID, null).exists != PackageState.Exists.MISSING },
                    System.currentTimeMillis(),
                )
                if (ledger.list().isNotEmpty()) {
                    RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context))
                }
            }
            refresh(context, simulation, enumerate = false)
        }
    }

    fun disableAutoFreeze(context: Context, simulation: UiSimulation) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val settings = module.settingsStore()
                val store = module.managedStore()
                val ledger = PendingFreezeLedger(store, settings)
                AutoFreezeScheduler(store, settings, ledger, System::currentTimeMillis, null).disableAutoFreeze()
                context.stopService(RefreezeService.buildStopIntent(context))
            }
            refresh(context, simulation, enumerate = false)
        }
    }

    fun setAutoFreezeTiming(context: Context, timing: SettingsStore.AutoFreezeTiming, simulation: UiSimulation) {
        val module = context.applicationContext as ModuleApp
        val settings = module.settingsStore()
        settings.autoFreezeTiming = timing
        val hasUsage = UsageEventsLeaveDetector.hasUsageStatsAccess(context)
        val hasNotif = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val decision = LeavePolicy.resolve(timing, hasUsage, Build.VERSION.SDK_INT, hasNotif)
        settings.isAutoFreezeDegraded = decision.degraded
        if (settings.isAutoFreeze && PendingFreezeLedger(module.managedStore(), settings).list().isNotEmpty()) {
            RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context))
        }
        refresh(context, simulation, enumerate = false)
    }

    fun consumeOutcome(outcome: SaveOutcome) {
        mutableOutcome.compareAndSet(outcome, null)
    }

    fun save(
        context: Context,
        simulation: UiSimulation,
        target: Set<String>,
        restoration: Boolean,
    ) {
        if (state.value.saving || isBatchThawActive()) return
        if (simulation.isActive) {
            mutableOutcome.value = SimulationSaveGuard.blockedOutcome(restoration)
            return
        }
        mutableState.value = state.value.copy(saving = true)
        viewModelScope.launch {
            operations.withLock {
                val before = state.value
                val (result, after) = withContext(Dispatchers.IO) {
                    val service = (context.applicationContext as ModuleApp).service()
                    val simulated = simulation.saveResult()
                    val result = if (simulated != null) ConfigStore.SaveResult(simulated, null)
                        else LsposedIconHide(ConfigStore(context, service), service != null).save(HiddenSet(target))
                    if (simulated == ConfigStore.SaveStatus.UNKNOWN_STATE) simulatedUnconfirmed = true
                    remoteUnavailable = result.status == ConfigStore.SaveStatus.NOT_CONNECTED
                    remoteUnavailableGeneration = (context.applicationContext as ModuleApp).serviceGeneration()
                    val after = if (result.isApplied) {
                        simulatedUnconfirmed = false
                        before.copy(
                            hidden = target,
                            framework = frameworkStatus(service, (context.applicationContext as ModuleApp).isFrameworkConnecting(), simulation),
                            synced = true,
                            unconfirmed = false,
                        )
                    } else {
                        val snapshot = readConfig(context, service, simulation)
                        before.copy(
                            hidden = snapshot.hidden.snapshot(),
                            framework = frameworkStatus(service, (context.applicationContext as ModuleApp).isFrameworkConnecting(), simulation),
                            synced = snapshot.synced,
                            unconfirmed = snapshot.unconfirmed || simulatedUnconfirmed,
                        )
                    }
                    result to after
                }
                val liftOff = if (result.isApplied && !restoration) {
                    val self = context.packageName
                    LiftOff(
                        added = target - before.hidden - self,
                        removed = before.apps.filter {
                            it.packageName in before.hidden && it.packageName !in target && it.packageName != self
                        },
                        oldCount = before.apps.count { it.packageName in before.hidden && it.packageName != self },
                    )
                } else null
                mutableState.value = after.copy(
                    saving = false,
                    framework = after.framework.guardAgainstStaleDisconnect(
                        !remoteUnavailable && (context.applicationContext as ModuleApp).service() != null),
                )
                mutableOutcome.value = SaveOutcome(result, restoration, liftOff)
            }
        }
    }

    fun saveManagedChanges(
        context: Context,
        simulation: UiSimulation,
        changes: List<TransitionPlanner.AppChange>,
        restoration: Boolean = false,
    ) {
        if (state.value.saving || isBatchThawActive()) return
        if (simulation.isActive) {
            mutableOutcome.value = SimulationSaveGuard.blockedOutcome(restoration)
            return
        }
        mutableState.value = state.value.copy(saving = true)
        viewModelScope.launch {
            operations.withLock {
                val before = state.value
                val batch = withContext(Dispatchers.IO) {
                    val module = context.applicationContext as ModuleApp
                    val service = module.service()
                    val iconHide = LsposedIconHide(
                        ConfigStore(context, if (simulation.readFailure) null else service),
                        service != null && !simulation.readFailure,
                    )
                    val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                    val reader = AppStateReader(context)
                    val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                    val cleaner = MissingEntryCleaner(module.managedStore(), IconCache.inFilesDir(context.filesDir), ShortcutPublisher(context))
                    val tokenManager = ShortcutTokenManager.from(context, module.managedStore())
                    val tokenRetirer = ActionOrchestrator.TokenRetirer { pkg, u, ts -> tokenManager.retireToken(pkg, u, ts) }
                    val orchestrator = ActionOrchestrator(coord, iconHide, engine, reader, cleaner, tokenRetirer)

                    val plan = TransitionPlanner.plan(changes)
                    val hasPendingIntents = module.managedStore().load().intents.isNotEmpty()
                    val lease = when {
                        plan.hasStep2() -> module.channelManager().acquire(Operation.probeId(), null, null)
                        hasPendingIntents -> module.channelManager().acquire(
                            Operation.readState("android", UserResolver.OWNER_USER_ID), null, null)
                        else -> null
                    }
                    val exec = if (lease != null && lease.acquired) simulation.wrapExecutor(lease.executor) else null
                    try {
                        orchestrator.execute(
                            plan,
                            UserResolver.OWNER_USER_ID,
                            before.freezeMethod,
                            before.forceStopOnFreeze,
                            before.protection,
                            exec,
                            null,
                        )
                    } finally {
                        lease?.close()
                    }
                }
                val saveRes = batch.step3SaveResult ?: batch.step1SaveResult
                    ?: ConfigStore.SaveResult(ConfigStore.SaveStatus.SUCCESS, null)
                mutableState.value = before.copy(saving = false, refreshing = true)
                mutableOutcome.value = SaveOutcome(saveRes, restoration, null, batch)
            }
            refresh(context, simulation, enumerate = false)
        }
    }

    fun removeAllManaged(context: Context, simulation: UiSimulation) {
        if (state.value.saving || isBatchThawActive()) return
        if (simulation.isActive) {
            mutableOutcome.value = SimulationSaveGuard.blockedOutcome(true)
            return
        }
        mutableState.value = state.value.copy(saving = true)
        viewModelScope.launch {
            operations.withLock {
                val before = state.value
                val batch = withContext(Dispatchers.IO) {
                    val module = context.applicationContext as ModuleApp
                    val service = module.service()
                    val iconHide = LsposedIconHide(ConfigStore(context, service), service != null)
                    val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                    val reader = AppStateReader(context)
                    val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                    val cleaner = MissingEntryCleaner(module.managedStore(), IconCache.inFilesDir(context.filesDir), ShortcutPublisher(context))
                    val tokenManager = ShortcutTokenManager.from(context, module.managedStore())
                    val tokenRetirer = ActionOrchestrator.TokenRetirer { pkg, u, ts -> tokenManager.retireToken(pkg, u, ts) }
                    val orchestrator = ActionOrchestrator(coord, iconHide, engine, reader, cleaner, tokenRetirer)
                    val view = ManagedView.build(
                        HiddenSet(before.hidden),
                        module.managedStore().load(),
                        before.missingEntries.map { it.packageName }.toSet(),
                    )
                    val lease = module.channelManager().acquire(Operation.probeId(), null, null)
                    val exec = if (lease.acquired) simulation.wrapExecutor(lease.executor) else null
                    try {
                        orchestrator.removeAll(view, UserResolver.OWNER_USER_ID, exec)
                    } finally {
                        lease.close()
                    }
                }
                val saveRes = batch.step3SaveResult ?: ConfigStore.SaveResult(ConfigStore.SaveStatus.SUCCESS, null)
                mutableState.value = before.copy(saving = false)
                mutableOutcome.value = SaveOutcome(saveRes, true, null, batch)
            }
            refresh(context, simulation, enumerate = false)
        }
    }

    fun thawAndOpen(
        context: Context,
        simulation: UiSimulation,
        entry: ManagedEntry,
        consent: com.hai.helium.exec.ChannelManager.OneShotConsent? = null,
        onOutcome: (ThawAndOpen.Outcome) -> Unit,
    ) {
        if (isBatchThawActive()) return
        mutableState.value = state.value.copy(
            thawingPkg = entry.packageName,
            freezeFailedPkgs = state.value.freezeFailedPkgs - entry.packageName,
        )
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                val reader = AppStateReader(context)
                val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                val thaw = ThawAndOpen(
                    engine,
                    reader,
                    { pkg, _ -> AppLauncher.resolve(context, pkg) },
                    { _, comp, _ -> AppLauncher.start(context, comp) },
                    System::currentTimeMillis,
                    Thread::sleep,
                )
                val externallyThawed = entry.applied == com.hai.helium.managed.AppliedState.EXTERNALLY_THAWED
                    || entry.applied == com.hai.helium.managed.AppliedState.UNKNOWN
                    || (entry.frozen && entry.frozenBy == null && !entry.thawed)
                val lease = if (externallyThawed) null else module.channelManager().acquire(
                    Operation.undo(entry.frozenBy ?: FreezeMethod.DISABLE, entry.packageName, 0, entry.origEnabledRaw),
                    entry.appliedBy,
                    consent,
                )
                val exec = if (lease != null && lease.acquired) lease.executor else null
                try {
                    val res = thaw.execute(entry, UserResolver.OWNER_USER_ID, ThawAndOpen.Origin.HOME, exec) { false }
                    val settings = module.settingsStore()
                    if (settings.isAutoFreeze) {
                        val ledger = PendingFreezeLedger(module.managedStore(), settings)
                        val scheduler = AutoFreezeScheduler(
                            module.managedStore(),
                            settings,
                            ledger,
                            System::currentTimeMillis,
                            object : AutoFreezeScheduler.ServiceBridge {
                                override fun ensureRunning() {
                                    RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context))
                                }

                                override fun scheduleRecheck(pkg: String, delayMs: Long, epoch: Long) {}
                                override fun stopService() {}
                            },
                        )
                        if (res.status == ThawAndOpen.Status.OPENED) {
                            scheduler.register(entry.packageName, "LAUNCH")
                        } else if (res.status == ThawAndOpen.Status.LAUNCH_FAILED) {
                            scheduler.register(entry.packageName, "THAWED_NOT_LAUNCHED")
                        } else if (res.status == ThawAndOpen.Status.TARGET_MISSING) {
                            ledger.remove(entry.packageName)
                        }
                    }
                    if (res.status == ThawAndOpen.Status.CHANNEL_UNAVAILABLE && lease?.undoRejection != null) {
                        ThawAndOpen.Outcome(res.status, res.thawResult, res.launchedComponent, res.message, lease.undoRejection)
                    } else {
                        res
                    }
                } finally {
                    lease?.close()
                }
            }
            mutableState.value = state.value.copy(thawingPkg = null)
            refresh(context, simulation, enumerate = false)
            onOutcome(outcome)
        }
    }

    fun pinShortcut(
        context: Context,
        entry: AppEntry,
    ): ShortcutPublisher.PinResult {
        val icon = entry.icon
            ?: runCatching { context.packageManager.getApplicationIcon(entry.packageName) }.getOrNull()
        return ShortcutPublisher(context).requestPin(entry.packageName, entry.app.label, icon)
    }

    fun forceStopApp(
        context: Context,
        entry: AppEntry,
        onOutcome: (ForceStopAction.Outcome) -> Unit,
    ) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val lease = module.channelManager().acquire(
                    Operation.forceStop(entry.packageName, UserResolver.OWNER_USER_ID),
                    null,
                    null,
                )
                val exec = if (lease.acquired) lease.executor else null
                try {
                    ForceStopAction().run(
                        entry.packageName,
                        UserResolver.OWNER_USER_ID,
                        entry.app.type == AppType.SYSTEM,
                        state.value.protection,
                        exec,
                    )
                } finally {
                    lease.close()
                }
            }
            onOutcome(outcome)
        }
    }

    fun refreezeAll(
        context: Context,
        simulation: UiSimulation,
        onDone: (RefreezeAll.BatchOutcome) -> Unit,
    ) {
        if (simulation.isActive || state.value.refreezing || state.value.reconciling || isBatchThawActive()) return
        ensureFreezeObserved(context.applicationContext as ModuleApp)
        mutableState.value = state.value.copy(refreezing = true)
        viewModelScope.launch {
            guardedBatch(
                run = {
                    withContext(Dispatchers.IO) {
                        val module = context.applicationContext as ModuleApp
                        val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                        val reader = AppStateReader(context)
                        val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                        val refreeze = RefreezeAll(engine)
                        val view = ManagedView.build(
                            HiddenSet(state.value.hidden),
                            module.managedStore().load(),
                            state.value.missingEntries.map { it.packageName }.toSet(),
                        )
                        val lease = module.channelManager().acquire(Operation.probeId(), null, null)
                        refreezeWithLease(
                            module.freezeProgressTracker(),
                            RefreezeLease(if (lease.acquired) lease.executor else null) { lease.close() },
                        ) { executor, progress ->
                            refreeze.execute(
                                view, UserResolver.OWNER_USER_ID,
                                state.value.freezeMethod, state.value.forceStopOnFreeze,
                                state.value.protection, executor, progress,
                            )
                        }
                    }
                },
                onError = { android.util.Log.w("Helium", "一键冻结异常", it) },
                reset = { mutableState.update { it.copy(refreezing = false) } },
                finish = { outcome ->
                    refresh(context, simulation, enumerate = false)
                    onDone(outcome)
                },
            )
        }
    }

    fun batchThaw(
        context: Context,
        simulation: UiSimulation,
        targetPackages: List<String>,
    ) {
        if (targetPackages.isEmpty()) return
        launchBatchThaw(context, simulation, "BATCH_THAW", targetPackages, emptyList())
    }

    /** 目标与跳过项取确认弹窗时的快照，确认后新冻结的应用不会被解冻。 */
    fun thawAll(
        context: Context,
        simulation: UiSimulation,
        targetPackages: List<String>,
        preSkipped: List<BatchThaw.ItemOutcome>,
    ) {
        launchBatchThaw(context, simulation, "THAW_ALL", targetPackages, preSkipped)
    }

    private fun launchBatchThaw(
        context: Context,
        simulation: UiSimulation,
        trigger: String,
        targets: List<String>,
        preSkipped: List<BatchThaw.ItemOutcome>,
    ) {
        val current = state.value
        val busy = current.refreezing || current.batchThawing || current.saving || current.reconciling ||
            current.switchBusy || current.thawingPkg != null || current.thawingPkgs.isNotEmpty()
        if (simulation.isActive || current.storeReadOnly || busy) return
        val userId = UserResolver.resolveCurrentUserId()
        if (!UserResolver.isOwnerUser(userId)) {
            publishBatchThawOutcome(BatchThaw.BatchOutcome(emptyList(), "Unsupported user $userId"))
            return
        }
        val module = context.applicationContext as ModuleApp
        ensureThawObserved(module)
        mutableState.update { it.copy(batchThawing = true) }
        viewModelScope.launch {
            guardedBatchThaw(
                run = {
                    operations.withLock {
                        val locked = state.value
                        check(
                            locked.batchThawing && !locked.refreezing && !locked.saving && !locked.switchBusy &&
                                locked.thawingPkg == null,
                        ) { "Another operation is in progress" }
                        withContext(Dispatchers.IO) {
                            val store = module.managedStore()
                            val coord = OperationCoordinator(store, quarantine, System::currentTimeMillis)
                            val reader = AppStateReader(context)
                            val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                            val batch = BatchThaw(engine, coord, reader)
                            val settings = module.settingsStore()
                            val ledger = PendingFreezeLedger(store, settings)
                            val scheduler = AutoFreezeScheduler(
                                store,
                                settings,
                                ledger,
                                System::currentTimeMillis,
                                object : AutoFreezeScheduler.ServiceBridge {
                                    override fun ensureRunning() {
                                        RefreezeService.tryStart(context, RefreezeService.buildEnsureIntent(context))
                                    }

                                    override fun scheduleRecheck(pkg: String, delayMs: Long, epoch: Long) {}
                                    override fun stopService() {}
                                },
                            )
                            val leaseProvider = BatchThaw.UndoLeaseProvider { pkg, userId, method, appliedBy, origEnabledRaw ->
                                val lease = module.channelManager().acquire(
                                    Operation.undo(method, pkg, userId, origEnabledRaw),
                                    appliedBy,
                                    null,
                                )
                                if (lease.acquired && lease.executor != null) {
                                    BatchThaw.UndoLease.ok(lease.executor) { lease.close() }
                                } else {
                                    BatchThaw.UndoLease.rejected(lease.undoRejection) { lease.close() }
                                }
                            }
                            thawWithTracker(module.thawProgressTracker()) { progress ->
                                batch.execute(
                                    targetPackages = targets,
                                    preSkipped = preSkipped,
                                    userId = userId,
                                    leaseProvider = leaseProvider,
                                    listener = progress,
                                    enrollAutoFreeze = { pkg ->
                                        enrollWithRetry({ settings.isAutoFreeze }) { scheduler.register(pkg, trigger) }
                                    },
                                    probeLeaseProvider = {
                                        val lease = module.channelManager().acquire(Operation.probeId(), null, null)
                                        if (lease.acquired && lease.executor != null) {
                                            BatchThaw.UndoLease.ok(lease.executor) { lease.close() }
                                        } else {
                                            BatchThaw.UndoLease.rejected(null) { lease.close() }
                                        }
                                    },
                                    onPackageMissing = { pkg ->
                                        runCatching { ledger.remove(pkg) }
                                    },
                                )
                            }
                        }
                    }
                },
                onError = { android.util.Log.w("Helium", "批量解冻异常", it) },
                reset = { mutableState.update { it.copy(batchThawing = false) } },
                finish = { outcome ->
                    refresh(context, simulation, enumerate = false)
                    publishBatchThawOutcome(outcome)
                },
            )
        }
    }

    private fun wrapSimExecutor(real: PrivilegedExecutor, simulation: UiSimulation): PrivilegedExecutor {
        if (!simulation.failTestTargetA) return real
        return object : PrivilegedExecutor {
            override fun channelId() = real.channelId()
            override fun capabilities() = real.capabilities()
            override fun run(op: Operation): ExecResult {
                if (op.pkg == "com.hai.helium.testtarget.a" &&
                    (op.kind == Operation.Kind.APPLY || op.kind == Operation.Kind.UNDO)
                ) {
                    return ExecResult.of(ExecResult.Status.REJECTED, "Simulated failure on testtarget.a")
                }
                return real.run(op)
            }
        }
    }

    private fun readConfig(
        context: Context,
        service: XposedService?,
        simulation: UiSimulation,
    ): ConfigStore.Snapshot {
        val snapshot = simulation.overrideSnapshot(context) {
            val activeService = if (simulation.readFailure) null else service
            LsposedIconHide(ConfigStore(context, activeService), activeService != null).load()
        }
        if (!simulation.connected || simulation.readFailure || snapshot.unconfirmed) return snapshot
        if (service != null && !simulation.noInjection) return snapshot
        return ConfigStore.Snapshot(snapshot.hidden, true, false, false)
    }

    private fun frameworkStatus(
        service: XposedService?,
        connecting: Boolean,
        simulation: UiSimulation,
    ): FrameworkStatus {
        if (remoteUnavailable) return FrameworkStatus()
        if (service == null && !simulation.connected) {
            return FrameworkStatus(connecting = connecting && !simulation.readFailure && !simulation.noInjection)
        }
        val targets = if (simulation.noInjection) emptyList() else runCatching {
            service?.runningTargets
        }.getOrNull()
        val injectedKnown = simulation.noInjection || targets != null
        val injected = targets.orEmpty().mapNotNull { target ->
            val name = target?.processName ?: return@mapNotNull null
            if (isSystemProcessName(name)) "$name · ${target.state}" else null
        }
        return FrameworkStatus(
            connected = true,
            name = runCatching { service?.frameworkName }.getOrNull().orEmpty(),
            api = runCatching { service?.apiVersion }.getOrNull() ?: 0,
            scope = if (service == null && simulation.connected || simulation.noInjection) {
                listOf("system")
            } else runCatching { service?.scope }.getOrNull(),
            injectedProcesses = injected,
            injectedKnown = injectedKnown,
            endpointsConfirmed = false,
        )
    }
}

internal fun isSystemProcessName(name: String?): Boolean =
    name == "system_server" || name == "system"
