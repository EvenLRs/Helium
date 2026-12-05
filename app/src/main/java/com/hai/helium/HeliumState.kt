package com.hai.helium

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import com.hai.helium.action.ForceStopAction
import com.hai.helium.action.FreezeEngine
import com.hai.helium.action.OperationCoordinator
import com.hai.helium.action.QuarantineTracker
import com.hai.helium.action.RefreezeAll
import com.hai.helium.action.SwitchFreezeMethod
import com.hai.helium.action.ThawAndOpen
import com.hai.helium.action.TransitionPlanner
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private var remoteUnavailable = false
    private var simulatedUnconfirmed = false
    private val quarantine = QuarantineTracker()
    private var channelSub: ChannelManager.Subscription? = null
    private var launcherApps: LauncherApps? = null
    private var launcherCallback: LauncherApps.Callback? = null
    private var packageRefresh: Job? = null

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
            mutableState.value = state.value.copy(
                channel = effective,
                channelPreference = module.settingsStore().channelPreference,
            )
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
        mutableState.value = state.value.copy(
            channel = effectiveCurrent,
            channelPreference = module.settingsStore().channelPreference,
        )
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
                    val shouldReconcile = packagesChanged.any { state.value.managed[it]?.frozen == true }
                    packagesChanged.clear()
                    refreshApps(application)
                    if (shouldReconcile) refresh(application, latestSimulation, enumerate = false)
                }
            }

            override fun onPackageAdded(packageName: String, user: UserHandle) = schedule(user, packageName)
            override fun onPackageRemoved(packageName: String, user: UserHandle) = schedule(user, packageName)
            override fun onPackageChanged(packageName: String, user: UserHandle) = schedule(user, packageName)
            override fun onPackagesSuspended(packages: Array<out String>, user: UserHandle) =
                schedule(user, *packages)
            override fun onPackagesUnsuspended(packages: Array<out String>, user: UserHandle) =
                schedule(user, *packages)
            override fun onPackagesAvailable(packages: Array<out String>, user: UserHandle, replacing: Boolean) =
                schedule(user, *packages)
            override fun onPackagesUnavailable(packages: Array<out String>, user: UserHandle, replacing: Boolean) =
                schedule(user, *packages)
        }
        runCatching {
            service.registerCallback(callback, Handler(Looper.getMainLooper()))
        }.onSuccess {
            launcherApps = service
            launcherCallback = callback
        }
    }

    private fun enumerateApps(context: Context): List<AppEntry> =
        AppEnumerator.enumerate(context).map { app ->
            val icon = runCatching { context.packageManager.getApplicationIcon(app.packageName) }.getOrNull()
            AppEntry(app, icon)
        }

    fun refreshApps(context: Context) {
        val application = context.applicationContext
        viewModelScope.launch {
            operations.withLock {
                mutableState.update { it.copy(refreshing = true) }
                try {
                    val (apps, protected, protection) = withContext(Dispatchers.IO) {
                        val apps = runCatching { enumerateApps(application) }.getOrDefault(state.value.apps)
                        val protected = AppEnumerator.protectedPackages(application)
                        val protection = ProtectedPackages.loadSnapshot(application, protected, false)
                        Triple(apps, protected, protection)
                    }
                    mutableState.update { it.copy(apps = apps, protected = protected, protection = protection) }
                } finally {
                    mutableState.update { it.copy(refreshing = false) }
                }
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
        super.onCleared()
    }

    fun refresh(context: Context, simulation: UiSimulation, enumerate: Boolean = false) {
        ensureChannelObserved(context, simulation)
        ensureLauncherAppsObserved(context)
        viewModelScope.launch {
            operations.withLock {
                val previous = state.value
                mutableState.value = previous.copy(refreshing = enumerate && !previous.loading)
                val updated = withContext(Dispatchers.IO) {
                    val module = context.applicationContext as ModuleApp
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
                    val realChannel = if (enumerate || cm.status().availability == com.hai.helium.exec.ChannelAvailability.UNKNOWN_PROBING) {
                        runCatching { cm.probeNow(enumerate) }.getOrDefault(cm.status())
                    } else {
                        cm.ensureInitialAutoRootProbe()
                        cm.status()
                    }
                    val channelStatus = simulation.overrideChannelStatus(realChannel)
                    val settings = module.settingsStore()

                    val shouldEnumerate = enumerate || previous.loading
                    val applications = if (shouldEnumerate) {
                        runCatching { enumerateApps(context) }.getOrDefault(previous.apps)
                    } else previous.apps

                    val protSet = if (shouldEnumerate) AppEnumerator.protectedPackages(context) else previous.protected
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
                                runCatching { coord.reconcileOnStartup(stateReader, probeExec) }
                                realStore = module.managedStore().load()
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
                    val storeSnapshot = simulation.overrideStoreSnapshot(realStore)
                    val candidatePkgs = LinkedHashSet<String>()
                    candidatePkgs.addAll(snapshot.hidden.snapshot())
                    candidatePkgs.addAll(storeSnapshot.entries.keys)
                    val missingReal = LinkedHashSet<String>()
                    for (pkg in candidatePkgs) {
                        if (stateReader.exists(pkg, UserResolver.OWNER_USER_ID, null) == PackageState.Exists.MISSING) {
                            missingReal.add(pkg)
                        }
                    }
                    val missing = simulation.overrideMissingPackages(missingReal)
                    val view = ManagedView.build(snapshot.hidden, storeSnapshot, missing)
                    if (storeSnapshotPre === realStore && !realStore.isReadOnly) {
                        val effectiveView = if (snapshot.synced && !snapshot.unconfirmed && !snapshot.degraded) {
                            view
                        } else null
                        runCatching {
                            ShortcutTokenManager.from(context, module.managedStore())
                                .reconcileUnregisteredTokens(
                                    effectiveView,
                                    UserResolver.OWNER_USER_ID,
                                    System.currentTimeMillis(),
                                )
                        }
                    }
                    val zones = HomeZones.partition(view)

                    val mirrorHiddenEmpty = ConfigStore(context, null).load().hidden.isEmpty
                    val shouldOnboard = simulation.forceOnboarding || OnboardingGate.shouldShow(
                        settings.isOnboardingDone,
                        storeSnapshot.state,
                        mirrorHiddenEmpty,
                        storeSnapshot.entries.isEmpty(),
                    )
                    if (!shouldOnboard && !settings.isOnboardingDone && !storeSnapshot.isReadOnly) {
                        // 升级用户静默标记完成
                        settings.isOnboardingDone = true
                    }

                    if (snapshot.synced || enumerate ||
                        remoteUnavailable && runCatching {
                            service?.getRemotePreferences(Config.PREFS_GROUP) != null
                        }.getOrDefault(false)
                    ) remoteUnavailable = false

                    previous.copy(
                        apps = applications,
                        protected = protSet,
                        protection = protSnap,
                        hidden = view.effectiveHiddenSet().snapshot(),
                        managed = view.allEntries(),
                        zones = zones,
                        missingEntries = view.missingEntries(),
                        pendingCount = PendingFreeze.compute(view).size,
                        unknownCount = HomeStateReducer.countUnknown(view),
                        externallyThawedCount = HomeStateReducer.countExternallyThawed(view),
                        cannotThawCount = HomeStateReducer.countCannotThaw(view, channelStatus),
                        mismatchCount = view.activeEntries().count { it.methodMismatch(settings.freezeMethod) },
                        activeSwitchJob = storeSnapshot.switchJobs.firstOrNull(),
                        showOnboarding = shouldOnboard,
                        storeReadOnly = storeSnapshot.isReadOnly,
                        freezeMethod = settings.freezeMethod,
                        defaultIconHidden = settings.isDefaultIconHidden,
                        defaultFrozenUser = settings.isDefaultFrozenUser,
                        defaultFrozenSystem = settings.isDefaultFrozenSystem,
                        forceStopOnFreeze = settings.isForceStopOnFreeze,
                        autoFreeze = settings.isAutoFreeze,
                        autoFreezeTiming = settings.autoFreezeTiming,
                        autoFreezeDegraded = settings.isAutoFreezeDegraded,
                        hasUsageAccess = UsageEventsLeaveDetector.hasUsageStatsAccess(context),
                        hasPostNotifications = Build.VERSION.SDK_INT < 33 ||
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                            PackageManager.PERMISSION_GRANTED,
                        autoFreezeFailedCount = storeSnapshot.pending.count { PendingFreezeLedger.isOverdue(it) },
                        pendingRecords = storeSnapshot.pending,
                        framework = frameworkStatus(service, simulation),
                        channel = channelStatus,
                        channelPreference = settings.channelPreference,
                        synced = snapshot.synced,
                        unconfirmed = snapshot.unconfirmed || simulatedUnconfirmed,
                        loading = false,
                        refreshing = false,
                    )
                }
                mutableState.value = updated.copy(saving = state.value.saving)
            }
        }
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
        if (state.value.switchBusy) return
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
        if (state.value.switchBusy) return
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

    fun reconcileAutoFreezeOnForeground(context: Context, simulation: UiSimulation) {
        val module = context.applicationContext as ModuleApp
        val settings = module.settingsStore()
        if (!settings.isAutoFreeze) return
        val hasUsage = UsageEventsLeaveDetector.hasUsageStatsAccess(context)
        val hasNotif = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val decision = LeavePolicy.resolve(settings.autoFreezeTiming, hasUsage, Build.VERSION.SDK_INT, hasNotif)
        settings.isAutoFreezeDegraded = decision.degraded
        if (PendingFreezeLedger(module.managedStore(), settings).list().isNotEmpty()) {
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
        if (state.value.saving) return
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
                    val after = if (result.isApplied) {
                        simulatedUnconfirmed = false
                        before.copy(
                            hidden = target,
                            framework = frameworkStatus(service, simulation),
                            synced = true,
                            unconfirmed = false,
                        )
                    } else {
                        val snapshot = readConfig(context, service, simulation)
                        before.copy(
                            hidden = snapshot.hidden.snapshot(),
                            framework = frameworkStatus(service, simulation),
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
                mutableState.value = after.copy(saving = false)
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
        if (state.value.saving) return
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
        if (state.value.saving) return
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
        mutableState.value = state.value.copy(thawingPkg = entry.packageName)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val module = context.applicationContext as ModuleApp
                val coord = OperationCoordinator(module.managedStore(), quarantine, System::currentTimeMillis)
                val reader = AppStateReader(context)
                val engine = FreezeEngine(coord, reader, quarantine, System::currentTimeMillis)
                val thaw = ThawAndOpen(
                    engine,
                    reader,
                    { pkg, _ ->
                        state.value.apps.firstOrNull { it.packageName == pkg }?.app?.resolvedComponent()
                    },
                    { _, comp, _ ->
                        val cn = ComponentName.unflattenFromString(comp) ?: return@ThawAndOpen false
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_MAIN)
                                    .addCategory(Intent.CATEGORY_LAUNCHER)
                                    .setComponent(cn)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                            true
                        }.getOrDefault(false)
                    },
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
        return ShortcutPublisher(context).requestPin(entry.packageName, entry.app.label, entry.icon)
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
        if (simulation.isActive || state.value.refreezing) return
        mutableState.value = state.value.copy(refreezing = true)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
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
                val exec = if (lease.acquired) lease.executor else null
                try {
                    refreeze.execute(
                        view, UserResolver.OWNER_USER_ID,
                        state.value.freezeMethod, state.value.forceStopOnFreeze,
                        state.value.protection, exec,
                    )
                } finally {
                    lease.close()
                }
            }
            mutableState.value = state.value.copy(refreezing = false)
            refresh(context, simulation, enumerate = false)
            onDone(outcome)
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

    private fun frameworkStatus(service: XposedService?, simulation: UiSimulation): FrameworkStatus {
        if (remoteUnavailable) return FrameworkStatus()
        if (service == null && !simulation.connected) return FrameworkStatus()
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
