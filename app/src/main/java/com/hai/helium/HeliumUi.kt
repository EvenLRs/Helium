@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.hai.helium.action.ActionStatus
import com.hai.helium.action.BatchThaw
import com.hai.helium.action.SwitchFreezeMethod
import com.hai.helium.action.ThawAndOpen
import com.hai.helium.auth.AuthSettings
import com.hai.helium.auth.BiometricAvailability
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.action.ThawChannelMessage
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.MethodPolicy
import com.hai.helium.managed.SettingsStore
import com.hai.helium.shortcut.TrampolineFailure
import com.hai.helium.shortcut.TrampolineFailure.HomeAction
import kotlinx.coroutines.launch

internal const val HomeRoute = "home"
internal const val ManageRoute = "manage"
internal const val SettingsRoute = "settings"
internal const val AuthGuideRoute = "auth_guide"
internal const val OnboardingRoute = "onboarding"

private enum class Overlay { STATUS, STEPS, ABOUT }

private data class ThawFailureDialog(
    val entry: ManagedEntry,
    val feedback: TrampolineFailure.HomeFeedback,
    val rejection: ChannelManager.UndoRejection?,
)

internal data class LiftOff(val added: Set<String>, val removed: List<AppEntry>, val oldCount: Int)

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun HeliumApp(
    model: HeliumModel,
    authModel: AuthViewModel,
    incomingSimulation: UiSimulation,
    launchApp: (AppEntry) -> String?,
) {
    val simulation by rememberUpdatedState(incomingSimulation)
    val context = LocalContext.current
    val application = context.applicationContext
    val state by model.state.collectAsState()
    val outcome by model.outcome.collectAsState()
    val settings = remember(application) {
        application.getSharedPreferences("helium_appearance", android.content.Context.MODE_PRIVATE)
    }
    val systemDark = isSystemInDarkTheme()
    var followSystem by remember { mutableStateOf(settings.getBoolean("follow_system", true)) }
    var manualDark by remember { mutableStateOf(settings.getBoolean("dark_mode", false)) }
    val dark = if (followSystem) systemDark else manualDark
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val coroutine = rememberCoroutineScope()
    var overlay by rememberSaveable { mutableStateOf<Overlay?>(null) }
    var liftOff by remember { mutableStateOf<LiftOff?>(null) }
    val saved = stringResource(R.string.toast_saved)
    var fabTransition by remember { mutableStateOf(false) }
    val notify: (String) -> Unit = { message ->
        coroutine.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message)
        }
    }
    var pendingThawFailure by remember { mutableStateOf<ThawFailureDialog?>(null) }
    val reload = { model.refresh(application, simulation, enumerate = true) }
    // 结果由 ViewModel 持有，展示完（或详情关闭）才消费；旋转后由当前界面的 Snackbar 重新展示。
    val batchOutcome by model.pendingBatchThawOutcome.collectAsState()
    var showBatchThawDetails by rememberSaveable { mutableStateOf(false) }
    val batchSummary = batchOutcome?.let { batch ->
        BatchThawReducers.buildSummary(batch) { pkg ->
            TrampolineFailure.appName(application, pkg, state.managed[pkg]?.label)
        }
    }
    LaunchedEffect(batchOutcome) {
        val batch = batchOutcome ?: return@LaunchedEffect
        val summary = batchSummary ?: return@LaunchedEffect
        if (showBatchThawDetails) return@LaunchedEffect
        val message = when (summary.feedback) {
            BatchThawFeedback.BATCH_ERROR -> application.getString(R.string.batch_thaw_done_error)
            BatchThawFeedback.PARTIAL -> application.getString(
                R.string.batch_thaw_done_partial, summary.succeededCount, summary.issueItems.size)
            BatchThawFeedback.NONE_SUCCEEDED ->
                application.getString(R.string.batch_thaw_done_none_succeeded, summary.issueItems.size)
            BatchThawFeedback.ENROLL_WARNING -> application.getString(
                R.string.batch_thaw_done_enroll_warning, summary.succeededCount, summary.warningItems.size)
            BatchThawFeedback.SUCCESS ->
                application.getString(R.string.batch_thaw_done_success, summary.succeededCount)
            BatchThawFeedback.ALREADY_THAWED -> application.getString(R.string.batch_thaw_done_already_thawed)
            BatchThawFeedback.NONE -> null
        }
        if (message != null) {
            val hasDetails = summary.issueItems.isNotEmpty() || summary.warningItems.isNotEmpty()
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(
                message = message,
                actionLabel = if (hasDetails) application.getString(R.string.batch_thaw_view_details) else null,
                duration = if (hasDetails) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                showBatchThawDetails = true
                return@LaunchedEffect
            }
        }
        model.consumeBatchThawOutcome(batch)
    }
    fun requestThaw(managed: ManagedEntry, consent: ChannelManager.OneShotConsent? = null) {
        model.thawAndOpen(application, simulation, managed, consent) { out ->
            if (out.status == ThawAndOpen.Status.OPENED || out.status == ThawAndOpen.Status.CANCELLED) {
                return@thawAndOpen
            }
            val name = TrampolineFailure.appName(application, managed.packageName, managed.label)
            val feedback = TrampolineFailure.forHome(out.status, out.thawResult?.status, out.channelRejection, name)
            if (feedback.dialog()) {
                pendingThawFailure = ThawFailureDialog(managed, feedback, out.channelRejection)
            } else if (feedback.action() == HomeAction.VIEW_APP) {
                coroutine.launch {
                    snackbar.currentSnackbarData?.dismiss()
                    val result = snackbar.showSnackbar(
                        message = feedback.copy().resolveMessage(application),
                        actionLabel = application.getString(R.string.thaw_view_app),
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        nav.navigate(ManageRoute) { launchSingleTop = true }
                    }
                }
            } else {
                notify(feedback.copy().resolveMessage(application))
            }
        }
    }

    HeliumTheme(dark) {
        batchSummary?.takeIf { showBatchThawDetails }?.let { summary ->
            val dismissDetails = {
                showBatchThawDetails = false
                batchOutcome?.let(model::consumeBatchThawOutcome)
                Unit
            }
            BatchThawDetailsDialog(
                summary = summary,
                onDismiss = dismissDetails,
                onAction = { target ->
                    dismissDetails()
                    when (target) {
                        ChannelActionTarget.SETTINGS -> nav.navigate(SettingsRoute) { launchSingleTop = true }
                        ChannelActionTarget.AUTH_GUIDE -> nav.navigate(AuthGuideRoute) { launchSingleTop = true }
                        ChannelActionTarget.NONE -> Unit
                    }
                },
            )
        }
        pendingThawFailure?.let { (entry, feedback, rejection) ->
            val dismiss = { pendingThawFailure = null }
            val action = feedback.action()
            val alternative = rejection?.alternative()
            val actionLabel = when (action) {
                HomeAction.RETRY -> stringResource(R.string.auth_retry)
                HomeAction.REREAD -> stringResource(R.string.thaw_reread_state)
                HomeAction.SWITCH_CHANNEL -> stringResource(
                    R.string.thaw_failed_switch_action,
                    stringResource(ThawChannelMessage.channelLabel(requireNotNull(alternative))),
                )
                HomeAction.AUTHORIZE -> stringResource(R.string.fab_go_auth)
                HomeAction.OPEN_SHIZUKU -> stringResource(R.string.auth_shizuku_open)
                HomeAction.VIEW_CHANNEL -> stringResource(R.string.thaw_view_channel)
                HomeAction.VIEW_APP, HomeAction.NONE -> stringResource(R.string.close)
            }
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(feedback.copy().resolveTitle(context)) },
                text = { Text(feedback.copy().resolveMessage(context)) },
                confirmButton = {
                    TextButton(onClick = {
                        dismiss()
                        when (action) {
                            HomeAction.RETRY -> requestThaw(entry)
                            HomeAction.REREAD -> reload()
                            HomeAction.SWITCH_CHANNEL ->
                                requestThaw(entry, ChannelManager.OneShotConsent(requireNotNull(alternative)))
                            HomeAction.AUTHORIZE -> nav.navigate(AuthGuideRoute) { launchSingleTop = true }
                            HomeAction.OPEN_SHIZUKU -> {
                                val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                if (launch == null || runCatching { context.startActivity(launch) }.isFailure) {
                                    nav.navigate(AuthGuideRoute) { launchSingleTop = true }
                                }
                            }
                            HomeAction.VIEW_CHANNEL -> overlay = Overlay.STATUS
                            HomeAction.VIEW_APP, HomeAction.NONE -> Unit
                        }
                    }) { Text(actionLabel) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        dismiss()
                        if (action == HomeAction.REREAD) {
                            val target = state.apps.firstOrNull { it.packageName == entry.packageName }
                            if (target == null) {
                                notify(application.getString(R.string.toast_no_entry))
                            } else if (launchApp(target) != null) {
                                notify(application.getString(R.string.trampoline_launch_failed))
                            }
                        }
                    }) {
                        Text(stringResource(if (action == HomeAction.REREAD) R.string.thaw_try_open else R.string.dialog_cancel))
                    }
                },
            )
        }
        LaunchedEffect(state.showOnboarding) {
            if (state.showOnboarding && nav.currentDestination?.route != OnboardingRoute) {
                nav.navigate(OnboardingRoute) { launchSingleTop = true }
            }
        }

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            snackbarHost = {
                SnackbarHost(
                    snackbar,
                    Modifier.imePadding().navigationBarsPadding().semantics { liveRegion = LiveRegionMode.Polite },
                )
            },
        ) { insets ->
            SharedTransitionLayout(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding()) {
                NavHost(
                    navController = nav,
                    startDestination = HomeRoute,
                    enterTransition = { fadeIn(expressiveMotion.defaultEffectsSpec()) },
                    exitTransition = { fadeOut(expressiveMotion.defaultEffectsSpec()) },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    composable(HomeRoute) {
                        val transformFab = Modifier.sharedBounds(
                            rememberSharedContentState("manage-container"), this,
                            boundsTransform = { _, _ -> expressiveMotion.slowSpatialSpec() },
                        )
                        HomeScreen(
                            state = state,
                            self = application.packageName,
                            liftOff = liftOff,
                            onLiftOffFinished = { liftOff = null },
                            modifier = transformFab,
                            manage = { fromFab ->
                                fabTransition = fromFab
                                liftOff = null
                                nav.navigate(ManageRoute) { launchSingleTop = true }
                            },
                            reload = reload,
                            open = { entry -> launchApp(entry)?.let(notify) },
                            onThawAndOpen = { requestThaw(it) },
                            onBatchThaw = { pkgs ->
                                model.batchThaw(application, simulation, pkgs)
                            },
                            onThawAll = { targets, preSkipped ->
                                model.thawAll(application, simulation, targets, preSkipped)
                            },
                            onRefreezeAll = {
                                model.refreezeAll(application, simulation) { batch ->
                                    if (batch.failed > 0) {
                                        notify(application.getString(R.string.refreeze_all_failed, batch.failed))
                                    }
                                }
                            },
                            onPinShortcut = { entry ->
                                val res = model.pinShortcut(application, entry)
                                notify(
                                    when (res) {
                                        com.hai.helium.shortcut.ShortcutPublisher.PinResult.REQUESTED ->
                                            context.getString(R.string.shortcut_requested)
                                        com.hai.helium.shortcut.ShortcutPublisher.PinResult.UPDATED ->
                                            context.getString(R.string.shortcut_updated)
                                        com.hai.helium.shortcut.ShortcutPublisher.PinResult.UNSUPPORTED ->
                                            context.getString(R.string.shortcut_unsupported)
                                        com.hai.helium.shortcut.ShortcutPublisher.PinResult.FAILED ->
                                            context.getString(R.string.shortcut_update_failed)
                                    },
                                )
                            },
                            onForceStop = { entry ->
                                model.forceStopApp(application, entry) { out ->
                                    val msg = when (out.status) {
                                        com.hai.helium.action.ForceStopAction.ResultStatus.SENT ->
                                            context.getString(R.string.force_stop_sent)
                                        com.hai.helium.action.ForceStopAction.ResultStatus.UNCONFIRMED ->
                                            context.getString(R.string.force_stop_unconfirmed)
                                        com.hai.helium.action.ForceStopAction.ResultStatus.REJECTED_PROTECTED ->
                                            context.getString(R.string.force_stop_rejected_protected)
                                        else -> context.getString(R.string.force_stop_failed)
                                    }
                                    notify(msg)
                                }
                            },
                            onAuthorize = { nav.navigate(AuthGuideRoute) { launchSingleTop = true } },
                            onStatus = { overlay = Overlay.STATUS },
                            onSteps = { overlay = Overlay.STEPS },
                            onSettings = { nav.navigate(SettingsRoute) },
                            onAbout = { overlay = Overlay.ABOUT },
                        )
                    }
                    composable(ManageRoute) {
                        val modifier = if (fabTransition) Modifier.sharedBounds(
                            rememberSharedContentState("manage-container"), this,
                            boundsTransform = { _, _ -> expressiveMotion.slowSpatialSpec() },
                        ) else Modifier
                        ManageScreen(
                            state = state,
                            onEnter = { model.refreshApps(application) },
                            modifier = modifier,
                            onSteps = { overlay = Overlay.STEPS },
                            onSettings = { nav.navigate(SettingsRoute) { launchSingleTop = true } },
                            close = { nav.popBackStack() },
                            notify = notify,
                            outcome = outcome,
                            onOutcomeHandled = { completed ->
                                model.consumeOutcome(completed)
                                if (completed.result.isApplied
                                    && !completed.restoration
                                    && ManageDraft.isBatchAllSucceeded(completed)
                                ) {
                                    liftOff = completed.liftOff
                                    nav.popBackStack()
                                    notify(saved)
                                }
                            },
                            onSaveChanges = { changes, restore ->
                                model.saveManagedChanges(application, simulation, changes, restore)
                            },
                            onRemoveAll = {
                                model.removeAllManaged(application, simulation)
                            },
                            onReload = reload,
                        )
                    }
                    composable(SettingsRoute) {
                        val avail = simulation.overrideBiometricAvailability(authModel.checkAvailability())
                        var authEnabled by remember { mutableStateOf(authModel.authSettings.isEnabled) }
                        var graceSeconds by remember { mutableStateOf(authModel.authSettings.graceSeconds) }
                        val promptTitle = stringResource(R.string.biometric_prompt_title)
                        val promptSub = stringResource(R.string.biometric_prompt_setting_sub)
                        val promptCancel = stringResource(R.string.biometric_prompt_cancel)
                        var pendingSwitchPlan by remember { mutableStateOf<SwitchFreezeMethod.Plan?>(null) }
                        val enableSm = remember { AutoFreezeEnableStateMachine() }
                        var enableUiState by remember { mutableStateOf(enableSm.state) }
                        var showDisableAutoFreezeDialog by remember { mutableStateOf(false) }
                        val handleEffect: (AutoFreezeEnableStateMachine.Effect) -> Unit = { eff ->
                            enableUiState = enableSm.state
                            when (eff) {
                                is AutoFreezeEnableStateMachine.Effect.OpenUsageSettings -> {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                }
                                is AutoFreezeEnableStateMachine.Effect.RequestNotifPermission -> {
                                    val capturedAttempt = eff.attemptId
                                    val act = context as? MainActivity
                                    if (act != null) {
                                        act.requestNotificationPermission { _ ->
                                            val next = enableSm.onNotificationPermissionResult(capturedAttempt)
                                            enableUiState = enableSm.state
                                            if (next is AutoFreezeEnableStateMachine.Effect.FinalizeEnable) {
                                                model.finalizeEnableAutoFreeze(application, simulation)
                                            }
                                        }
                                    } else {
                                        val next = enableSm.onNotificationPermissionResult(capturedAttempt)
                                        enableUiState = enableSm.state
                                        if (next is AutoFreezeEnableStateMachine.Effect.FinalizeEnable) {
                                            model.finalizeEnableAutoFreeze(application, simulation)
                                        }
                                    }
                                }
                                is AutoFreezeEnableStateMachine.Effect.FinalizeEnable -> {
                                    model.finalizeEnableAutoFreeze(application, simulation)
                                }
                                AutoFreezeEnableStateMachine.Effect.None -> Unit
                            }
                        }
                        val settingsLifecycleOwner = LocalLifecycleOwner.current
                        DisposableEffect(settingsLifecycleOwner) {
                            val obs = LifecycleEventObserver { _, ev ->
                                if (ev == Lifecycle.Event.ON_RESUME &&
                                    enableSm.state == AutoFreezeEnableStateMachine.State.AWAITING_SETTINGS_RETURN
                                ) {
                                    val hasUsage = com.hai.helium.restore.UsageEventsLeaveDetector.hasUsageStatsAccess(application)
                                    val hasNotif = Build.VERSION.SDK_INT < 33 ||
                                        ContextCompat.checkSelfPermission(application, Manifest.permission.POST_NOTIFICATIONS) ==
                                        PackageManager.PERMISSION_GRANTED
                                    handleEffect(enableSm.onResumeCheckUsage(hasUsage, Build.VERSION.SDK_INT, hasNotif))
                                }
                            }
                            settingsLifecycleOwner.lifecycle.addObserver(obs)
                            onDispose { settingsLifecycleOwner.lifecycle.removeObserver(obs) }
                        }
                        AppearanceScreen(
                            state = state,
                            onSelectFreezeMethod = { m ->
                                if (m == state.freezeMethod && state.mismatchCount == 0) return@AppearanceScreen
                                val plan = model.planSwitchMethod(application, m)
                                if (plan.affected.isEmpty()) {
                                    model.setFreezeMethod(application, m)
                                } else {
                                    pendingSwitchPlan = plan
                                }
                            },
                            onUnifyMismatch = {
                                val target = state.freezeMethod ?: return@AppearanceScreen
                                val plan = model.planSwitchMethod(application, target)
                                if (plan.affected.isNotEmpty() && plan.targetSupported) {
                                    pendingSwitchPlan = plan
                                }
                            },
                            onUpdateDefaults = { icon, user, sys, fs ->
                                model.updateDefaults(application, icon, user, sys, fs)
                            },
                            onToggleAutoFreeze = { enable ->
                                if (enable) {
                                    enableSm.startEnable()
                                    enableUiState = enableSm.state
                                } else {
                                    showDisableAutoFreezeDialog = true
                                }
                            },
                            onSelectAutoFreezeTiming = { timing ->
                                model.setAutoFreezeTiming(application, timing, simulation)
                            },
                            channel = state.channel,
                            channelPreference = state.channelPreference,
                            onChannelPreference = { pref ->
                                model.setChannelPreference(application, simulation, pref)
                            },
                            onRecheckChannel = { model.refreshChannel(application, simulation) },
                            onOpenAuthGuide = {
                                nav.navigate(AuthGuideRoute) { launchSingleTop = true }
                            },
                            onOpenSetupGuide = {
                                nav.navigate(OnboardingRoute) { launchSingleTop = true }
                            },
                            authEnabled = authEnabled,
                            authAvailability = avail,
                            authGraceSeconds = graceSeconds,
                            onToggleAuth = { target ->
                                authModel.verifyForSettingChange(
                                    context as? androidx.fragment.app.FragmentActivity,
                                    target, promptTitle, promptSub, promptCancel,
                                ) { applied ->
                                    if (applied) authEnabled = authModel.authSettings.isEnabled
                                }
                            },
                            onSelectAuthGrace = { sec ->
                                authModel.authSettings.graceSeconds = sec
                                graceSeconds = sec
                            },
                            followSystem = followSystem,
                            isDark = dark,
                            onFollowSystem = { follow ->
                                if (!follow) manualDark = systemDark
                                followSystem = follow
                                settings.edit {
                                    putBoolean("follow_system", follow)
                                    putBoolean("dark_mode", manualDark)
                                }
                            },
                            onDarkMode = { enabled ->
                                manualDark = enabled
                                settings.edit { putBoolean("dark_mode", enabled) }
                            },
                            goBack = { nav.popBackStack() },
                        )
                            pendingSwitchPlan?.let { plan ->
                            SwitchConfirmDialog(
                                plan = plan,
                                onConfirm = {
                                    pendingSwitchPlan = null
                                    model.startSwitchMethod(application, simulation, plan)
                                },
                                onDismiss = { pendingSwitchPlan = null },
                            )
                        }
                        if (enableUiState == AutoFreezeEnableStateMachine.State.CONFIRM_ENABLE) {
                            AlertDialog(
                                onDismissRequest = { enableSm.cancel(); enableUiState = enableSm.state },
                                title = { Text(stringResource(R.string.auto_freeze_enable_title)) },
                                text = { Text(stringResource(R.string.auto_freeze_enable_body)) },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val expectedAttempt = enableSm.attemptId
                                        model.tryGrantUsageAccess(application) { granted ->
                                            if (enableSm.attemptId != expectedAttempt) return@tryGrantUsageAccess
                                            val hasNotif = Build.VERSION.SDK_INT < 33 ||
                                                ContextCompat.checkSelfPermission(application, Manifest.permission.POST_NOTIFICATIONS) ==
                                                PackageManager.PERMISSION_GRANTED
                                            handleEffect(enableSm.afterUsageGrantAttempt(granted, Build.VERSION.SDK_INT, hasNotif))
                                        }
                                    }) { Text(stringResource(R.string.auto_freeze_enable_confirm)) }
                                },
                                dismissButton = {
                                    TextButton(onClick = { enableSm.cancel(); enableUiState = enableSm.state }) {
                                        Text(stringResource(android.R.string.cancel))
                                    }
                                },
                            )
                        }
                        if (enableUiState == AutoFreezeEnableStateMachine.State.AWAITING_MANUAL_USAGE_CHOICE) {
                            AlertDialog(
                                onDismissRequest = { enableSm.cancel(); enableUiState = enableSm.state },
                                title = { Text(stringResource(R.string.auto_freeze_manual_usage_title)) },
                                text = { Text(stringResource(R.string.auto_freeze_manual_usage_body)) },
                                confirmButton = {
                                    TextButton(onClick = {
                                        handleEffect(enableSm.openManualUsageSettings())
                                    }) { Text(stringResource(R.string.auto_freeze_open_usage_settings)) }
                                },
                                dismissButton = {
                                    TextButton(onClick = {
                                        val hasNotif = Build.VERSION.SDK_INT < 33 ||
                                            ContextCompat.checkSelfPermission(application, Manifest.permission.POST_NOTIFICATIONS) ==
                                            PackageManager.PERMISSION_GRANTED
                                        handleEffect(enableSm.skipAndDegrade(Build.VERSION.SDK_INT, hasNotif))
                                    }) { Text(stringResource(R.string.auto_freeze_skip_degrade)) }
                                },
                            )
                        }
                        if (enableUiState == AutoFreezeEnableStateMachine.State.AWAITING_SETTINGS_RETURN_PROMPT) {
                            AlertDialog(
                                onDismissRequest = { enableSm.cancel(); enableUiState = enableSm.state },
                                title = { Text(stringResource(R.string.auto_freeze_manual_usage_title)) },
                                text = { Text(stringResource(R.string.auto_freeze_return_still_denied_body)) },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val hasNotif = Build.VERSION.SDK_INT < 33 ||
                                            ContextCompat.checkSelfPermission(application, Manifest.permission.POST_NOTIFICATIONS) ==
                                            PackageManager.PERMISSION_GRANTED
                                        handleEffect(enableSm.skipAndDegrade(Build.VERSION.SDK_INT, hasNotif))
                                    }) { Text(stringResource(R.string.auto_freeze_continue_degraded)) }
                                },
                                dismissButton = {
                                    TextButton(onClick = { enableSm.cancel(); enableUiState = enableSm.state }) {
                                        Text(stringResource(android.R.string.cancel))
                                    }
                                },
                            )
                        }
                        if (showDisableAutoFreezeDialog) {
                            AlertDialog(
                                onDismissRequest = { showDisableAutoFreezeDialog = false },
                                title = { Text(stringResource(R.string.auto_freeze_disable_title)) },
                                text = { Text(stringResource(R.string.auto_freeze_disable_body)) },
                                confirmButton = {
                                    TextButton(onClick = {
                                        showDisableAutoFreezeDialog = false
                                        model.disableAutoFreeze(application, simulation)
                                    }) { Text(stringResource(R.string.auto_freeze_disable_confirm)) }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showDisableAutoFreezeDialog = false }) {
                                        Text(stringResource(android.R.string.cancel))
                                    }
                                },
                            )
                        }
                    }
                    composable(AuthGuideRoute) {
                        val module = application as ModuleApp
                        AuthGuideScreen(
                            channel = state.channel,
                            onRefreshChannel = { model.refreshChannel(application, simulation) },
                            onRequestRoot = {
                                module.channelManager().requestRootPermission {
                                    model.refreshChannel(application, simulation)
                                }
                            },
                            onRequestShizuku = {
                                module.channelManager().requestShizukuPermission(RequestCodes.SHIZUKU_PERMISSION)
                            },
                            goBack = { nav.popBackStack() },
                        )
                    }
                    composable(OnboardingRoute) {
                        val module = application as ModuleApp
                        val store = module.settingsStore()
                        OnboardingScreen(
                            channel = state.channel,
                            initialStep = store.onboardingStep,
                            initialDraft = store.onboardingDraftMethod,
                            existingMethod = state.freezeMethod,
                            onSaveDraft = { s, m ->
                                if (!simulation.forceOnboarding) {
                                    store.onboardingStep = s
                                    store.onboardingDraftMethod = m
                                }
                            },
                            onRefreshChannel = { model.refreshChannel(application, simulation) },
                            onOpenAuthDetail = { nav.navigate(AuthGuideRoute) { launchSingleTop = true } },
                            onFinish = { chosen, skipped ->
                                if (!simulation.forceOnboarding) {
                                    if (skipped) {
                                        // T12: 重进引导并跳过不得清掉已有 freezeMethod
                                        store.isOnboardingDone = true
                                        store.onboardingStep = null
                                        store.onboardingDraftMethod = null
                                    } else {
                                        store.commitOnboardingCompletion(chosen)
                                    }
                                    model.refresh(application, simulation, enumerate = false)
                                }
                                nav.navigate(HomeRoute) {
                                    popUpTo(OnboardingRoute) { inclusive = true }
                                    launchSingleTop = true
                                }
                            },
                        )
                    }
                }
            }
        }

        when {
            state.switchBusy -> SwitchProgressDialog()
            state.activeSwitchJob?.phase == "AWAITING_DECISION" -> {
                val job = state.activeSwitchJob!!
                FailureAskDialog(
                    job = job,
                    onDecision = { decision ->
                        model.submitSwitchDecision(
                            application, simulation, job.jobId, job.decisionId ?: "", decision,
                        )
                    },
                )
            }
            state.activeSwitchJob?.phase == "DONE" -> {
                SwitchResultDialog(
                    job = state.activeSwitchJob!!,
                    onDismiss = { model.dismissSwitchJob(application) },
                )
            }
        }

        when (overlay) {
            Overlay.STATUS -> StatusSheet(state, application.packageName, reload) { overlay = null }
            Overlay.STEPS -> InfoDialog(
                stringResource(R.string.enable_steps), stringResource(R.string.enable_steps_body),
            ) { overlay = null }
            Overlay.ABOUT -> InfoDialog(
                stringResource(R.string.about),
                stringResource(R.string.about_version, stringResource(R.string.app_name), BuildConfig.VERSION_NAME),
                fontFamily = RobotoFlex,
            ) { overlay = null }
            null -> Unit
        }
    }
}

@Composable
private fun InfoDialog(
    title: String,
    body: String,
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
    dismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(body, fontFamily = fontFamily) },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
internal fun HeliumSearch(
    value: String,
    change: (String) -> Unit,
    hint: String,
    height: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    onDismissSearch: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = change,
        modifier = modifier,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = if (onDismissSearch == null) KeyboardActions.Default
            else KeyboardActions(onSearch = { onDismissSearch() }),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = height)
                    .background(colors.surfaceContainerHigh, CircleShape)
                    .padding(start = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Symbol.Search, null, tint = colors.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(hint, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    field()
                }
                if (value.isNotEmpty()) {
                    IconButton(onClick = {
                        change("")
                        onDismissSearch?.invoke()
                    }) {
                        Icon(Symbol.Close, stringResource(R.string.search_clear))
                    }
                } else Spacer(Modifier.width(16.dp))
            }
        },
    )
}

@Composable
internal fun HeliumMenu(content: @Composable ColumnScope.(() -> Unit) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { opened = true }) {
            Icon(Symbol.More, stringResource(R.string.menu_more))
        }
        DropdownMenu(expanded = opened, onDismissRequest = { opened = false }) {
            content { opened = false }
        }
    }
}

@Composable
internal fun AppIcon(entry: AppEntry, modifier: Modifier = Modifier) {
    val size = AppIconCache.sizePx()
    key(entry.packageName, size) {
        val appContext = LocalContext.current.applicationContext
        val cached = AppIconCache.get(entry.packageName, size)
        val loaded by produceState(cached, entry.icon, AppIconCache.generation) {
            value = AppIconCache.load(appContext, entry.packageName, entry.icon, size)
        }
        val bitmap = cached ?: loaded
        if (bitmap != null) Image(bitmap, null, modifier)
        else Icon(Symbol.Apps, null, modifier, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun AppearanceScreen(
    state: HeliumState,
    onSelectFreezeMethod: (FreezeMethod) -> Unit,
    onUnifyMismatch: () -> Unit,
    onUpdateDefaults: (Boolean?, Boolean?, Boolean?, Boolean?) -> Unit,
    onToggleAutoFreeze: (Boolean) -> Unit,
    onSelectAutoFreezeTiming: (SettingsStore.AutoFreezeTiming) -> Unit,
    channel: ChannelStatus,
    channelPreference: SettingsStore.ChannelPreference,
    onChannelPreference: (SettingsStore.ChannelPreference) -> Unit,
    onRecheckChannel: () -> Unit,
    onOpenAuthGuide: () -> Unit,
    onOpenSetupGuide: () -> Unit,
    authEnabled: Boolean,
    authAvailability: BiometricAvailability,
    authGraceSeconds: Int,
    onToggleAuth: (Boolean) -> Unit,
    onSelectAuthGrace: (Int) -> Unit,
    followSystem: Boolean,
    isDark: Boolean,
    onFollowSystem: (Boolean) -> Unit,
    onDarkMode: (Boolean) -> Unit,
    goBack: () -> Unit,
) {
    Scaffold(
        modifier = Modifier.testTag("settings_screen"),
        topBar = { PageBar(stringResource(R.string.settings), goBack) },
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom),
    ) { insets ->
        Column(
            Modifier.padding(insets).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        ) {
            var showMethodSheet by remember { mutableStateOf(false) }
            Text(
                stringResource(R.string.settings_freeze_group),
                Modifier.padding(start = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
            )
            FreezeSettingsGroup(
                state = state,
                onOpenMethodSelect = { showMethodSheet = true },
                onUnifyMismatch = onUnifyMismatch,
                onUpdateDefaults = onUpdateDefaults,
                onToggleAutoFreeze = onToggleAutoFreeze,
                onSelectAutoFreezeTiming = onSelectAutoFreezeTiming,
            )
            if (showMethodSheet) {
                MethodSelectSheet(
                    current = state.freezeMethod,
                    capabilities = channel.capabilities,
                    onSelect = { m -> onSelectFreezeMethod(m); showMethodSheet = false },
                    onGoAuth = { showMethodSheet = false; onOpenAuthGuide() },
                    onDismiss = { showMethodSheet = false },
                )
            }
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.channel_section_title),
                Modifier.padding(start = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
            )
            ChannelSettingsGroup(
                channel = channel,
                preference = channelPreference,
                onPreference = onChannelPreference,
                onRecheck = onRecheckChannel,
                onOpenGuide = onOpenAuthGuide,
                onOpenSetupGuide = onOpenSetupGuide,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.security_section_title),
                Modifier.padding(start = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
            )
            SecuritySettingsGroup(
                enabled = authEnabled,
                availability = authAvailability,
                graceSeconds = authGraceSeconds,
                onToggle = onToggleAuth,
                onSelectGrace = onSelectAuthGrace,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.appearance), Modifier.padding(start = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall,
            )
            PreferenceRow(
                title = stringResource(R.string.follow_system),
                subtitle = stringResource(R.string.follow_system_subtitle),
                icon = Symbol.Brightness,
                checked = followSystem,
                enabled = true,
                first = true,
                tag = "follow_system",
                change = onFollowSystem,
            )
            Spacer(Modifier.height(2.dp))
            PreferenceRow(
                title = stringResource(R.string.dark_mode),
                subtitle = stringResource(
                    when {
                        followSystem && isDark -> R.string.system_dark
                        followSystem -> R.string.system_light
                        isDark -> R.string.always_dark
                        else -> R.string.always_light
                    },
                ),
                icon = Symbol.DarkMode,
                checked = isDark,
                enabled = !followSystem,
                first = false,
                tag = "dark_mode",
                change = onDarkMode,
            )
        }
    }
}

@Composable
private fun FreezeSettingsGroup(
    state: HeliumState,
    onOpenMethodSelect: () -> Unit,
    onUnifyMismatch: () -> Unit,
    onUpdateDefaults: (Boolean?, Boolean?, Boolean?, Boolean?) -> Unit,
    onToggleAutoFreeze: (Boolean) -> Unit,
    onSelectAutoFreezeTiming: (SettingsStore.AutoFreezeTiming) -> Unit,
) {
    val canChange = !state.storeReadOnly
    val methodUnavailable = HomeStateReducer.isMethodUnavailable(state.freezeMethod, state.channel)
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth()
            .clickable(enabled = canChange, onClick = onOpenMethodSelect)
            .testTag("settings_freeze_method_row"),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 6.dp),
        color = colors.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(16.dp).alpha(if (canChange) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Symbol.Snowflake, null, tint = if (methodUnavailable) colors.error else colors.primary)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_freeze_method), style = MaterialTheme.typography.bodyLarge)
                Text(
                    freezeMethodLabel(state.freezeMethod) +
                        if (methodUnavailable) stringResource(R.string.method_unavailable_suffix) else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (methodUnavailable) colors.error else colors.onSurfaceVariant,
                )
            }
        }
    }
    if (state.mismatchCount > 0 && state.freezeMethod != null) {
        Spacer(Modifier.height(2.dp))
        Surface(
            modifier = Modifier.fillMaxWidth()
                .clickable(enabled = canChange && !methodUnavailable, onClick = onUnifyMismatch)
                .testTag("settings_unify_row"),
            shape = RoundedCornerShape(6.dp),
            color = colors.tertiaryContainer,
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Symbol.SwapHoriz, null, tint = colors.onTertiaryContainer)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.switch_unify_title, state.mismatchCount),
                        style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(R.string.switch_unify_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onTertiaryContainer)
                }
                Text(stringResource(R.string.switch_unify_action),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.primary)
            }
        }
    }
    Spacer(Modifier.height(2.dp))
    PreferenceRow(
        title = stringResource(R.string.settings_force_stop_on_freeze),
        subtitle = stringResource(R.string.settings_force_stop_on_freeze_sub),
        icon = Symbol.Bolt,
        checked = state.forceStopOnFreeze,
        enabled = true,
        first = false,
        tag = "force_stop_on_freeze",
        change = { onUpdateDefaults(null, null, null, it) },
    )
    Spacer(Modifier.height(2.dp))
    PreferenceRow(
        title = stringResource(R.string.settings_auto_freeze),
        subtitle = if (state.autoFreeze && state.autoFreezeDegraded) {
            stringResource(R.string.settings_auto_freeze_degraded)
        } else {
            stringResource(R.string.settings_auto_freeze_sub)
        },
        icon = Symbol.Schedule,
        checked = state.autoFreeze,
        enabled = true,
        first = false,
        tag = "auto_freeze",
        change = onToggleAutoFreeze,
    )
    if (state.autoFreeze) {
        var showTimingDialog by remember { mutableStateOf(false) }
        val timingLabel = when (state.autoFreezeTiming) {
            SettingsStore.AutoFreezeTiming.LEAVE -> stringResource(R.string.auto_freeze_timing_leave)
            SettingsStore.AutoFreezeTiming.SCREEN_OFF -> stringResource(R.string.auto_freeze_timing_screen_off)
            SettingsStore.AutoFreezeTiming.TIMER -> stringResource(R.string.auto_freeze_timing_timer)
        }
        Spacer(Modifier.height(2.dp))
        Surface(
            modifier = Modifier.fillMaxWidth()
                .clickable { showTimingDialog = true }
                .testTag("settings_auto_freeze_timing"),
            shape = RoundedCornerShape(6.dp),
            color = colors.surfaceContainerLow,
        ) {
            Row(
                Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Symbol.Schedule, null, tint = colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_auto_freeze_timing), style = MaterialTheme.typography.bodyLarge)
                    Text(timingLabel, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (showTimingDialog) {
            AlertDialog(
                onDismissRequest = { showTimingDialog = false },
                title = { Text(stringResource(R.string.settings_auto_freeze_timing)) },
                text = {
                    Column {
                        listOf(
                            SettingsStore.AutoFreezeTiming.LEAVE to R.string.auto_freeze_timing_leave,
                            SettingsStore.AutoFreezeTiming.SCREEN_OFF to R.string.auto_freeze_timing_screen_off,
                            SettingsStore.AutoFreezeTiming.TIMER to R.string.auto_freeze_timing_timer,
                        ).forEach { (option, labelRes) ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        onSelectAutoFreezeTiming(option)
                                        showTimingDialog = false
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = state.autoFreezeTiming == option,
                                    onClick = {
                                        onSelectAutoFreezeTiming(option)
                                        showTimingDialog = false
                                    },
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(labelRes), style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showTimingDialog = false }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }
    }
    Spacer(Modifier.height(16.dp))
    Text(
        stringResource(R.string.settings_defaults_group),
        Modifier.padding(start = 12.dp, bottom = 8.dp),
        color = colors.primary,
        style = MaterialTheme.typography.titleSmall,
    )
    PreferenceRow(
        title = stringResource(R.string.settings_default_stash),
        subtitle = stringResource(R.string.app_settings_stash_sub),
        icon = Symbol.EyeOff,
        checked = state.defaultIconHidden,
        enabled = true,
        first = true,
        tag = "default_stash",
        change = { onUpdateDefaults(it, null, null, null) },
    )
    Spacer(Modifier.height(2.dp))
    PreferenceRow(
        title = stringResource(R.string.settings_default_freeze_user),
        subtitle = freezeMethodLabel(state.freezeMethod),
        icon = Symbol.Snowflake,
        checked = state.defaultFrozenUser,
        enabled = true,
        first = false,
        tag = "default_freeze_user",
        change = { onUpdateDefaults(null, it, null, null) },
    )
    Spacer(Modifier.height(2.dp))
    PreferenceRow(
        title = stringResource(R.string.settings_default_freeze_system),
        subtitle = stringResource(R.string.app_settings_system_note),
        icon = Symbol.Apps,
        checked = state.defaultFrozenSystem,
        enabled = true,
        first = false,
        tag = "default_freeze_system",
        change = { onUpdateDefaults(null, null, it, null) },
    )
}

@Composable
private fun MethodSelectSheet(
    current: FreezeMethod?,
    capabilities: com.hai.helium.exec.Capabilities?,
    onSelect: (FreezeMethod) -> Unit,
    onGoAuth: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.settings_freeze_method), style = MaterialTheme.typography.headlineSmall)
            if (capabilities == null || capabilities.methods.isEmpty()) {
                Text(stringResource(R.string.fab_no_channel_body), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onGoAuth) { Text(stringResource(R.string.fab_go_auth)) }
            }
            FreezeMethod.entries.forEach { method ->
                val avail = MethodPolicy.evaluateMethodOption(method, capabilities)
                val enabled = avail == MethodPolicy.Availability.AVAILABLE
                Surface(
                    modifier = Modifier.fillMaxWidth()
                        .clickable(enabled = enabled) { onSelect(method) },
                    shape = RoundedCornerShape(16.dp),
                    color = if (current == method) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Row(
                        Modifier.padding(16.dp).alpha(if (enabled) 1f else 0.45f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = current == method, onClick = if (enabled) { { onSelect(method) } } else null)
                        Column(Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(freezeMethodLabel(method), style = MaterialTheme.typography.titleMedium)
                                if (method == FreezeMethod.DISABLE) {
                                    Text(stringResource(R.string.settings_freeze_method_recommended),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            if (!enabled) {
                                Text(stringResource(R.string.channel_cap_adb_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SecuritySettingsGroup(
    enabled: Boolean,
    availability: BiometricAvailability,
    graceSeconds: Int,
    onToggle: (Boolean) -> Unit,
    onSelectGrace: (Int) -> Unit,
) {
    val canEnable = availability == BiometricAvailability.AVAILABLE
    val switchEnabled = enabled || canEnable
    val subtitle = when {
        enabled -> stringResource(R.string.biometric_lock_sub_on)
        availability == BiometricAvailability.NO_HARDWARE -> stringResource(R.string.biometric_unavail_no_hw)
        availability == BiometricAvailability.NONE_ENROLLED -> stringResource(R.string.biometric_unavail_none_enrolled)
        availability == BiometricAvailability.WEAK_ONLY -> stringResource(R.string.biometric_unavail_weak_only)
        availability != BiometricAvailability.AVAILABLE -> stringResource(R.string.biometric_unavail_temp)
        else -> stringResource(R.string.biometric_lock_sub_off)
    }
    PreferenceRow(
        title = stringResource(R.string.biometric_lock_title),
        subtitle = subtitle,
        icon = Symbol.Lock,
        checked = enabled,
        enabled = switchEnabled,
        first = true,
        tag = "biometric_lock",
        change = onToggle,
    )
    if (enabled) {
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.biometric_grace_label),
            Modifier.padding(start = 12.dp, bottom = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            val options = listOf(
                AuthSettings.GRACE_IMMEDIATE to R.string.biometric_grace_immediate,
                AuthSettings.GRACE_30_SECONDS to R.string.biometric_grace_30s,
                AuthSettings.GRACE_5_MINUTES to R.string.biometric_grace_5m,
                AuthSettings.GRACE_COLD_START_ONLY to R.string.biometric_grace_cold,
            )
            options.forEachIndexed { index, (sec, labelRes) ->
                SegmentedButton(
                    selected = graceSeconds == sec,
                    onClick = { onSelectGrace(sec) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                ) {
                    Text(stringResource(labelRes), maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ChannelSettingsGroup(
    channel: ChannelStatus,
    preference: SettingsStore.ChannelPreference,
    onPreference: (SettingsStore.ChannelPreference) -> Unit,
    onRecheck: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenSetupGuide: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(channel, preference) {
        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "HeliumChannelDiag",
                "[SettingsUI] render pref=$preference avail=${channel.availability} active=${channel.activeChannel} shizukuUid=${channel.shizukuUid} rootOk=${channel.rootAvailable} caps=${channel.capabilities?.methods}",
            )
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    if (channel.isReady()) Symbol.Check else Symbol.Alert,
                    null,
                    tint = if (channel.isReady()) colors.primary else colors.tertiary,
                )
                Column(Modifier.weight(1f)) {
                    Text(channelStatusLabel(channel), style = MaterialTheme.typography.titleMedium)
                    Text(
                        capabilitiesSummary(channel.capabilities),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            Text(stringResource(R.string.channel_pref_label), style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val options = listOf(
                    SettingsStore.ChannelPreference.AUTO to R.string.channel_pref_auto,
                    SettingsStore.ChannelPreference.ROOT to R.string.channel_pref_root,
                    SettingsStore.ChannelPreference.SHIZUKU to R.string.channel_pref_shizuku,
                )
                options.forEachIndexed { index, (pref, labelRes) ->
                    SegmentedButton(
                        selected = preference == pref,
                        onClick = { onPreference(pref) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    ) {
                        Text(stringResource(labelRes), maxLines = 1)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onRecheck) {
                    Icon(Symbol.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.channel_recheck))
                }
                OutlinedButton(onClick = onOpenGuide) {
                    Text(stringResource(R.string.channel_auth_guide))
                }
                TextButton(onClick = onOpenSetupGuide) {
                    Text(stringResource(R.string.settings_setup_guide))
                }
            }
        }
    }
}

@Composable
internal fun PreferenceRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    checked: Boolean,
    enabled: Boolean,
    first: Boolean,
    tag: String,
    change: (Boolean) -> Unit,
) {
    val shape = if (first) RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 6.dp)
    else RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp).alpha(if (enabled) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = change, enabled = enabled)
        }
    }
}

@Composable
internal fun PageBar(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = { IconButton(onClick = back) { Icon(Symbol.Back, stringResource(R.string.back)) } },
        actions = actions,
        windowInsets = WindowInsets(0),
    )
}

internal object Symbol {
    val RuntimeStatus = symbol("Runtime status", "M3 3h18v15h-8v2h4v2H7v-2h4v-2H3zM5 5v11h14V5zM6 11h2l2-4 3 6 1-2h4v1.5h-3l-2 3-3-5.5-1 2.5H6z")
    val Settings = symbol("Settings", "M19.43 12.98c.04-.32.07-.64.07-.98s-.03-.66-.08-.98l2.11-1.65-2-3.46-2.49 1a7.4 7.4 0 0 0-1.69-.98L15 3H9l-.35 2.93c-.61.25-1.17.58-1.69.98l-2.49-1-2 3.46 2.11 1.65a7.13 7.13 0 0 0 0 1.96l-2.11 1.65 2 3.46 2.49-1c.52.4 1.08.73 1.69.98L9 21h6l.35-2.93c.61-.25 1.17-.58 1.69-.98l2.49 1 2-3.46zM12 15.25a3.25 3.25 0 1 1 0-6.5 3.25 3.25 0 0 1 0 6.5")
    val Search = symbol("Search", "M15.5 14h-.79l-.28-.27A6.47 6.47 0 0 0 16 9.5 6.5 6.5 0 1 0 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 5L20.5 19zM9.5 14a4.5 4.5 0 1 1 0-9 4.5 4.5 0 0 1 0 9")
    val More = symbol("More options", "M10 5a2 2 0 1 0 4 0 2 2 0 0 0-4 0M10 12a2 2 0 1 0 4 0 2 2 0 0 0-4 0M10 19a2 2 0 1 0 4 0 2 2 0 0 0-4 0")
    val Back = symbol("Back", "M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.42-1.41L7.83 13H20z", autoMirror = true)
    val Edit = symbol("Edit", "M3 17.25V21h3.75l11.06-11.06-3.75-3.75L3 17.25M20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34a1 1 0 0 0-1.41 0l-1.83 1.83 3.75 3.75z")
    val Close = symbol("Close", "M18.3 5.71 12 12l6.3 6.29-1.41 1.42L10.59 13.41 4.29 19.71 2.88 18.29 9.17 12 2.88 5.71 4.29 4.29 10.59 10.59 16.89 4.29z")
    val Add = symbol("Add", "M11 5h2v6h6v2h-6v6h-2v-6H5v-2h6z")
    val Apps = symbol("Apps", "M4 4h7v7H4zM13 4h7v7h-7zM4 13h7v7H4zM13 13h7v7h-7z")
    val Check = symbol("Check", "M9 16.17 4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z")
    val Lock = symbol("Lock", "M17 8h-1V6a4 4 0 0 0-8 0v2H7a2 2 0 0 0-2 2v10a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V10a2 2 0 0 0-2-2M10 6a2 2 0 0 1 4 0v2h-4z")
    val Refresh = symbol("Refresh", "M17.65 6.35A7.95 7.95 0 0 0 12 4a8 8 0 1 0 7.93 9h-2.02A6 6 0 1 1 12 6c1.66 0 3.14.69 4.22 1.78L13 11h7V4z")
    val Save = symbol("Save", "M17 3H5c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V7zM12 19a3 3 0 1 1 0-6 3 3 0 0 1 0 6M6 5h9v4H6z")
    val DarkMode = symbol("Dark mode", "M9.37 5.51A8 8 0 0 0 12 21a8.99 8.99 0 0 0 8.98-8.45 7.5 7.5 0 0 1-11.61-7.04z")
    val Brightness = symbol("Auto brightness", "m12 1 2.8 3H19v4.2l3 3.8-3 3.8V20h-4.2L12 23l-2.8-3H5v-4.2L2 12l3-3.8V4h4.2zM11 7l-3 10h2l.6-2h2.8l.6 2h2L13 7zm1 2.8 1 3.2h-2z")
    val Info = symbol("Information", "M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20m-1 5h2v2h-2zm0 4h2v6h-2z")
    val Bolt = symbol("Bolt", "M13 2 4 14h7l-1 8 10-12h-7z")
    val Alert = symbol("Attention", "M11 5h2v9h-2zM11 16h2v2h-2z")
    val Help = symbol("Help", "M12 3c-2.5 0-4.1 1.6-4.1 4h2c0-1.1.8-2 2.1-2 1.2 0 2 .8 2 1.9 0 1.5-3 2.1-3 5.1v2h2v-2c0-1.8 3-2.4 3-5.1C16 4.6 14.4 3 12 3M11 17h2v2h-2z")
    val SyncProblem = symbol("Sync problem", "M3 12c0 2.21.91 4.2 2.36 5.64L3 20h6v-6l-2.24 2.24A6.01 6.01 0 0 1 5 12c0-2.61 1.67-4.83 4-5.65V4.26C5.55 5.15 3 8.27 3 12m8 5h2v-2h-2zM21 4h-6v6l2.24-2.24A6.01 6.01 0 0 1 19 12c0 2.61-1.67 4.83-4 5.65v2.09c3.45-.89 6-4.01 6-7.74 0-2.21-.91-4.2-2.36-5.64zm-10 9h2V7h-2z")
    val ArrowForward = symbol("Forward", "M4 11h12.17l-5.59-5.59L12 4l8 8-8 8-1.42-1.41L16.17 13H4z", autoMirror = true)
    val Checklist = symbol("Checklist", "M3 6l1.4-1.4L6 6.2l3.6-3.6L11 4 6 9zm0 10 1.4-1.4L6 16.2l3.6-3.6L11 14l-5 5zm10-8h8v2h-8zm0 9h8v2h-8z")
    val LinkOff = symbol("Disconnected", "M3 2 2 3l5 5H7a5 5 0 1 0 0 10h4v-2H7a3 3 0 0 1 0-6h2l2 2H8v2h5l7 7 1-1zM13 8v2h4a3 3 0 0 1 2 5l1.4 1.4A5 5 0 0 0 17 8z")
    val Snowflake = symbol("Freeze", "M11 2h2v4.17l2.59-2.58L17 5l-4 4v2h2l4-4 1.41 1.41L17.83 11H22v2h-4.17l2.58 2.59L19 17l-4-4h-2v2l4 4-1.41 1.41L13 17.83V22h-2v-4.17l-2.59 2.58L7 19l4-4v-2H9l-4 4-1.41-1.41L6.17 13H2v-2h4.17L3.59 8.41 5 7l4 4h2V9L7 5l1.41-1.41L11 6.17z")
    val EyeOff = symbol("Stash", "M12 7c2.76 0 5 2.24 5 5 0 .65-.13 1.26-.36 1.83l2.92 2.92c1.51-1.26 2.7-2.89 3.43-4.75-1.73-4.39-6-7.5-11-7.5-1.4 0-2.74.25-3.98.7l2.16 2.16C10.74 7.13 11.35 7 12 7M2 4.27l2.28 2.28.46.46A11.8 11.8 0 0 0 1 12c1.73 4.39 6 7.5 11 7.5 1.55 0 3.03-.3 4.38-.84l.42.42L19.73 22 21 20.73 3.27 3zM7.53 9.8l1.55 1.55c-.05.21-.08.43-.08.65 0 1.66 1.34 3 3 3 .22 0 .44-.03.65-.08l1.55 1.55c-.67.33-1.41.53-2.2.53-2.76 0-5-2.24-5-5 0-.79.2-1.53.53-2.2m4.31-.78 3.15 3.15.02-.16c0-1.66-1.34-3-3-3z")
    val SwapHoriz = symbol("Mismatch", "M6.99 11 3 15l3.99 4v-3H14v-2H6.99zM21 9l-3.99-4v3H10v2h7.01v3z")
    val Schedule = symbol("Schedule", "M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2M12 20c-4.42 0-8-3.58-8-8s3.58-8 8-8 8 3.58 8 8-3.58 8-8 8m.5-13H11v6l5.25 3.15.75-1.23-4.5-2.67z")
    val LockOpen = symbol("Thaw", "M12 17c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2m6-9h-1V6c0-2.76-2.24-5-5-5S7 3.24 7 6h1.9c0-1.71 1.39-3.1 3.1-3.1 1.71 0 3.1 1.39 3.1 3.1v2H6c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V10c0-1.1-.9-2-2-2m0 12H6V10h12z")
}

@Composable
private fun BatchThawDetailsDialog(
    summary: BatchThawSummary,
    onDismiss: () -> Unit,
    onAction: (ChannelActionTarget) -> Unit,
) {
    val context = LocalContext.current
    val confirmLabel = when (summary.channelActionTarget) {
        ChannelActionTarget.SETTINGS -> stringResource(R.string.batch_thaw_go_settings)
        ChannelActionTarget.AUTH_GUIDE -> stringResource(R.string.fab_go_auth)
        ChannelActionTarget.NONE -> stringResource(R.string.close)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.batch_thaw_details_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(R.string.batch_thaw_details_summary, summary.succeededCount, summary.issueItems.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                summary.warningItems.forEach { item ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(R.string.batch_thaw_reason_enroll_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                summary.issueItems.forEach { item ->
                    val reason = resolveBatchThawIssueReason(context, item)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAction(summary.channelActionTarget) }) {
                Text(confirmLabel)
            }
        },
        dismissButton = if (summary.channelActionTarget != ChannelActionTarget.NONE) {
            {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.close))
                }
            }
        } else null,
    )
}

private fun resolveBatchThawIssueReason(
    context: android.content.Context,
    item: BatchThawSummaryItem,
): String {
    item.undoRejection?.let { return ThawChannelMessage.forRejection(it).resolve(context) }
    return when (item.skipReason) {
        BatchThaw.SkipReason.CHANNEL_UNSUPPORTED -> context.getString(R.string.batch_thaw_reason_channel_unsupported)
        BatchThaw.SkipReason.CHANNEL_UNAVAILABLE -> context.getString(R.string.batch_thaw_reason_channel_unavailable)
        BatchThaw.SkipReason.STATE_UNKNOWN -> context.getString(R.string.batch_thaw_reason_state_unknown)
        BatchThaw.SkipReason.IN_FLIGHT_INTENT -> context.getString(R.string.batch_thaw_reason_in_flight)
        BatchThaw.SkipReason.TARGET_MISSING -> context.getString(R.string.batch_thaw_reason_missing)
        BatchThaw.SkipReason.ALREADY_THAWED -> context.getString(R.string.batch_thaw_reason_already_thawed)
        BatchThaw.SkipReason.NO_LONGER_MANAGED -> context.getString(R.string.batch_thaw_reason_missing)
        null -> when (item.actionStatus) {
            ActionStatus.READ_ONLY_STORE -> context.getString(R.string.batch_thaw_reason_read_only)
            ActionStatus.TIMEOUT -> context.getString(R.string.batch_thaw_reason_timeout)
            ActionStatus.CHANNEL_LOST -> context.getString(R.string.batch_thaw_reason_channel_lost)
            ActionStatus.UNKNOWN -> context.getString(R.string.batch_thaw_reason_state_unknown)
            ActionStatus.UNSUPPORTED -> context.getString(R.string.batch_thaw_reason_channel_unsupported)
            ActionStatus.TARGET_MISSING -> context.getString(R.string.batch_thaw_reason_missing)
            else -> context.getString(R.string.batch_thaw_reason_failed)
        }
    }
}

private fun symbol(name: String, commands: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror)
        .addPath(
            pathData = PathParser().parsePathString(commands).toNodes(),
            fill = SolidColor(androidx.compose.ui.graphics.Color.Black),
            pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
        ).build()
