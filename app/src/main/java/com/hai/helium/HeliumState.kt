package com.hai.helium

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
) {
    val desktopMissing get() = scope?.contains(Config.DEFAULT_TARGET_LAUNCHER) == false
    val systemMissing get() = scope?.contains("system") == false
    val missingScopeCount get() = listOf(desktopMissing, systemMissing).count { it }
}

internal data class HeliumState(
    val apps: List<AppEntry> = emptyList(),
    val protected: Set<String> = emptySet(),
    val hidden: Set<String> = emptySet(),
    val framework: FrameworkStatus = FrameworkStatus(),
    val synced: Boolean = false,
    val unconfirmed: Boolean = false,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val saving: Boolean = false,
)

internal data class SaveOutcome(
    val result: ConfigStore.SaveResult,
    val restoration: Boolean,
    val liftOff: LiftOff? = null,
)

internal class HeliumModel : ViewModel() {
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(HeliumState())
    val state = mutableState.asStateFlow()
    private val mutableOutcome = MutableStateFlow<SaveOutcome?>(null)
    val outcome = mutableOutcome.asStateFlow()
    private var remoteUnavailable = false
    private var simulatedUnconfirmed = false

    fun refresh(context: Context, simulation: UiSimulation, enumerate: Boolean = false) {
        viewModelScope.launch {
            operations.withLock {
                val previous = state.value
                mutableState.value = previous.copy(refreshing = enumerate && !previous.loading)
                val updated = withContext(Dispatchers.IO) {
                    val module = context.applicationContext as ModuleApp
                    val service = module.service()
                    val snapshot = readConfig(context, service, simulation)
                    val shouldEnumerate = enumerate || previous.loading
                    val applications = if (shouldEnumerate) {
                        runCatching { AppEnumerator.enumerate(context) }.getOrDefault(emptyList())
                            .map { app ->
                                val icon = runCatching {
                                    context.packageManager.getApplicationIcon(app.packageName)
                                }.getOrNull()
                                AppEntry(app, icon)
                            }
                    } else previous.apps
                    if (snapshot.synced || enumerate ||
                        remoteUnavailable && runCatching {
                            service?.getRemotePreferences(Config.PREFS_GROUP) != null
                        }.getOrDefault(false)
                    ) remoteUnavailable = false
                    previous.copy(
                        apps = applications,
                        protected = if (shouldEnumerate) AppEnumerator.protectedPackages(context)
                            else previous.protected,
                        hidden = snapshot.hidden.snapshot(),
                        framework = frameworkStatus(service, simulation),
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
        mutableState.value = state.value.copy(saving = true)
        viewModelScope.launch {
            operations.withLock {
                val before = state.value
                val (result, after) = withContext(Dispatchers.IO) {
                    val service = (context.applicationContext as ModuleApp).service()
                    val simulated = simulation.saveResult()
                    val result = if (simulated != null) ConfigStore.SaveResult(simulated, null)
                        else ConfigStore(context, service).save(HiddenSet(target))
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

    private fun readConfig(
        context: Context,
        service: XposedService?,
        simulation: UiSimulation,
    ): ConfigStore.Snapshot {
        val snapshot = simulation.overrideSnapshot(context) {
            ConfigStore(context, if (simulation.readFailure) null else service).load()
        }
        if (!simulation.connected || simulation.readFailure || snapshot.unconfirmed) return snapshot
        if (service != null && !simulation.noInjection) return snapshot
        return ConfigStore.Snapshot(snapshot.hidden, true, false, false)
    }

    private fun frameworkStatus(service: XposedService?, simulation: UiSimulation): FrameworkStatus {
        if (remoteUnavailable) return FrameworkStatus()
        if (service == null && !simulation.connected) return FrameworkStatus()
        val injected = if (simulation.noInjection) emptyList() else runCatching {
            service?.runningTargets.orEmpty().mapNotNull { target ->
                val name = target?.processName ?: return@mapNotNull null
                val launcher = Config.DEFAULT_TARGET_LAUNCHER
                if (name == "system_server" || name == "system" || name == launcher ||
                    name.startsWith("$launcher:")
                ) "$name · ${target.state}" else null
            }
        }.getOrDefault(emptyList())
        return FrameworkStatus(
            connected = true,
            name = runCatching { service?.frameworkName }.getOrNull().orEmpty(),
            api = runCatching { service?.apiVersion }.getOrNull() ?: 0,
            scope = if (service == null && simulation.connected || simulation.noInjection) {
                listOf(Config.DEFAULT_TARGET_LAUNCHER, "system")
            } else runCatching { service?.scope }.getOrNull(),
            injectedProcesses = injected,
        )
    }
}
