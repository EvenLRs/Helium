@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import android.graphics.drawable.AdaptiveIconDrawable
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import com.hai.helium.action.BatchThaw
import com.hai.helium.action.ThawChannelMessage
import com.hai.helium.exec.UserResolver
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.ThawableTargets
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HomeScreen(
    state: HeliumState,
    self: String,
    liftOff: LiftOff?,
    onLiftOffFinished: () -> Unit,
    modifier: Modifier,
    manage: (Boolean) -> Unit,
    reload: () -> Unit,
    open: (AppEntry) -> Unit,
    onThawAndOpen: (ManagedEntry) -> Unit = {},
    onBatchThaw: (List<String>) -> Unit = {},
    onThawAll: (List<String>, List<BatchThaw.ItemOutcome>) -> Unit = { _, _ -> },
    onRefreezeAll: () -> Unit = {},
    onPinShortcut: (AppEntry) -> Unit = {},
    onForceStop: (AppEntry) -> Unit = {},
    onAuthorize: () -> Unit = {},
    onStatus: () -> Unit,
    onSteps: () -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var showNoChannelDialog by rememberSaveable { mutableStateOf(false) }
    var showThawAllConfirm by rememberSaveable { mutableStateOf(false) }
    var forceStopTarget by remember { mutableStateOf<AppEntry?>(null) }
    var selection by remember { mutableStateOf(BatchThawSelectionState()) }
    val orderedApps = rememberAppOrder(state.apps)
    val appByPkg = remember(orderedApps) { orderedApps.associateBy { it.packageName } }

    val stashEntries = remember(state.zones, appByPkg, query, self) {
        state.zones.iconOnly
            .filter { it.packageName != self }
            .mapNotNull { m -> appByPkg[m.packageName]?.let { it to m } }
            .filter { (app, _) -> app.app.searchKey().contains(query.trim(), ignoreCase = true) }
    }
    val frozenEntries = remember(state.zones, appByPkg, query, self) {
        state.zones.frozen
            .filter { it.packageName != self }
            .mapNotNull { m -> appByPkg[m.packageName]?.let { it to m } }
            .filter { (app, _) -> app.app.searchKey().contains(query.trim(), ignoreCase = true) }
    }
    val hasAnyApp = !state.zones.isEmpty()

    val missingPkgSet = remember(state.missingEntries) {
        state.missingEntries.mapTo(HashSet()) { it.packageName }
    }
    val thawPlan = remember(state.zones, missingPkgSet, state.channel, state.unresolvedIntentPkgs) {
        ThawableTargets.classifyEntries(
            entries = state.zones.frozen,
            missingPkgs = missingPkgSet,
            channel = state.channel,
            unresolvedIntentPkgs = state.unresolvedIntentPkgs,
            userId = UserResolver.resolveCurrentUserId(),
        )
    }
    val selectablePkgs = remember(thawPlan) { thawPlan.selectablePackages }
    val visibleSelectablePkgs = remember(frozenEntries, selectablePkgs) {
        frozenEntries.mapNotNullTo(LinkedHashSet()) { (app, _) ->
            app.packageName.takeIf { it in selectablePkgs }
        }
    }

    val methodUnavailable = remember(state.freezeMethod, state.channel) {
        HomeStateReducer.isMethodUnavailable(state.freezeMethod, state.channel)
    }
    val alert = HomeStateReducer.selectHighestAlert(
        loading = state.loading,
        unconfirmed = state.unconfirmed,
        unknownCount = state.unknownCount,
        cannotThawCount = state.cannotThawCount,
        methodUnavailable = methodUnavailable,
        frameworkConnected = state.framework.connected,
        synced = state.synced,
        systemScopeMissing = state.framework.systemMissing,
        injectedEmpty = state.framework.injectedProcesses.isEmpty(),
        autoFreezeFailedCount = state.autoFreezeFailedCount,
        frameworkConnecting = state.framework.connecting,
    )
    val channelProbing = state.channel.availability == ChannelAvailability.UNKNOWN_PROBING
    val batchBusy = state.batchThawing || state.thawingPkgs.isNotEmpty()
    val anyBusy = state.refreezing || batchBusy || state.saving || state.reconciling ||
        state.switchBusy || state.thawingPkg != null || channelProbing

    val thawEntryState = remember(state.zones, thawPlan, anyBusy, state.storeReadOnly, state.channel) {
        BatchThawReducers.computeThawEntryState(
            zones = state.zones,
            plan = thawPlan,
            busy = anyBusy,
            storeReadOnly = state.storeReadOnly,
            channel = state.channel,
        )
    }
    val thawDisabledReasonText = (thawEntryState as? ThawEntryState.Disabled)?.reason?.let {
        thawDisabledReasonLabel(it)
    }

    LaunchedEffect(selectablePkgs, anyBusy, state.storeReadOnly) {
        if (selection.active) {
            selection = if (anyBusy || state.storeReadOnly || selectablePkgs.isEmpty()) {
                selection.exit()
            } else {
                selection.reconcile(selectablePkgs)
            }
        }
    }
    BackHandler(enabled = selection.active) {
        selection = selection.exit()
    }

    val fabState = remember(
        state.zones, state.pendingCount, state.refreezing, batchBusy,
        state.saving, state.reconciling, state.channel, state.freezeMethod,
    ) {
        HomeStateReducer.computeFabState(
            zones = state.zones,
            pendingCount = state.pendingCount,
            busy = state.refreezing || batchBusy || state.saving || state.reconciling || channelProbing,
            channel = state.channel,
            globalMethod = state.freezeMethod,
        )
    }

    val reducedMotion = coroutineMotionDisabled()
    val addedOrder = remember(liftOff, orderedApps) {
        orderedApps.filter { it.packageName in liftOff?.added.orEmpty() }
            .mapIndexed { index, entry -> entry.packageName to index }.toMap()
    }
    LaunchedEffect(liftOff, reducedMotion) {
        if (liftOff != null) {
            delay(if (reducedMotion) 250L else (addedOrder.size * 60L + 2200L))
            onLiftOffFinished()
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().testTag("home_screen")) {
        val fontScale = LocalDensity.current.fontScale
        val columns = when {
            fontScale >= 1.5f -> 3
            maxWidth >= 840.dp -> 8
            maxWidth >= 600.dp -> 6
            else -> 4
        }
        val margin = if (maxWidth >= 600.dp) 24.dp else 16.dp
        Column(Modifier.fillMaxSize()) {
            if (selection.active) {
                val allVisibleSelected = selection.isAllVisibleSelected(visibleSelectablePkgs)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp)
                        .padding(horizontal = margin)
                        .testTag("batch_thaw_selection_bar"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { selection = selection.exit() },
                        modifier = Modifier.testTag("batch_thaw_exit_btn"),
                    ) {
                        Icon(Symbol.Close, stringResource(R.string.batch_thaw_exit_desc))
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.batch_thaw_selected_count, selection.selected.size),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = { selection = selection.toggleSelectAll(visibleSelectablePkgs) },
                        enabled = visibleSelectablePkgs.isNotEmpty(),
                        modifier = Modifier.testTag("batch_thaw_select_all_btn"),
                    ) {
                        Text(
                            stringResource(
                                if (allVisibleSelected) R.string.batch_thaw_deselect_all
                                else R.string.batch_thaw_select_all,
                            ),
                        )
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = margin, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HeliumSearch(query, { query = it }, stringResource(R.string.search_hidden), 56.dp,
                        Modifier.weight(1f).testTag("search_hidden"))
                    Spacer(Modifier.width(8.dp))
                    FilledTonalIconButton(
                        onClick = { manage(false) },
                        enabled = !batchBusy,
                        modifier = modifier.testTag("manage_btn"),
                    ) {
                        Icon(Symbol.Checklist, stringResource(R.string.manage_apps_title))
                    }
                    HeliumMenu { dismiss ->
                        val thawAllEnabled = thawEntryState is ThawEntryState.Enabled ||
                            thawEntryState is ThawEntryState.ClickableNoChannel
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(stringResource(R.string.menu_thaw_all))
                                    if (thawDisabledReasonText != null) {
                                        Text(
                                            thawDisabledReasonText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            leadingIcon = { Icon(Symbol.LockOpen, null, Modifier.size(20.dp)) },
                            enabled = thawAllEnabled,
                            onClick = {
                                dismiss()
                                when (thawEntryState) {
                                    is ThawEntryState.Enabled -> showThawAllConfirm = true
                                    is ThawEntryState.ClickableNoChannel -> showNoChannelDialog = true
                                    is ThawEntryState.Disabled -> Unit
                                }
                            },
                        )
                        HomeMenuItem(R.string.status_title, Symbol.RuntimeStatus) { dismiss(); onStatus() }
                        HomeMenuItem(R.string.reload, Symbol.Refresh) { dismiss(); reload() }
                        HomeMenuItem(R.string.settings, Symbol.Settings) { dismiss(); onSettings() }
                        HomeMenuItem(R.string.about, Symbol.Info) { dismiss(); onAbout() }
                    }
                }
            }
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = reload,
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = margin, end = margin, top = 4.dp, bottom = 88.dp),
                ) {
                    item {
                        HomeAlertSlot(alert, state, { manage(false) }, reload, onSteps, onSettings)
                    }
                    when {
                        state.loading -> item {
                            Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) {
                                val loadingLabel = stringResource(R.string.list_loading)
                                LoadingIndicator(Modifier.semantics { contentDescription = loadingLabel })
                            }
                        }
                        !hasAnyApp -> item { HomeEmpty { manage(false) } }
                        stashEntries.isEmpty() && frozenEntries.isEmpty() && query.isNotBlank() -> item {
                            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.home_no_results), textAlign = TextAlign.Center)
                                TextButton(onClick = { manage(false) }) { Text(stringResource(R.string.manage_apps_title)) }
                            }
                        }
                        else -> {
                            // 1. 收纳区（在上）
                            item {
                                ZoneHeader(
                                    title = stringResource(R.string.zone_stash_title),
                                    count = stashEntries.size,
                                    methodBadge = null,
                                    subtitle = stringResource(R.string.zone_stash_sub),
                                    empty = stashEntries.isEmpty(),
                                )
                            }
                            if (stashEntries.isEmpty()) {
                                item {
                                    CollapsedZoneNote(stringResource(R.string.zone_stash_empty))
                                }
                            } else {
                                val stashRows = stashEntries.chunked(columns)
                                items(stashRows, key = { "stash_" + it.first().first.packageName }) { row ->
                                    val last = row === stashRows.last()
                                    ZoneGridRow(
                                        row = row,
                                        columns = columns,
                                        last = last,
                                        showTwoLines = fontScale >= 1.5f,
                                        reduceMotion = reducedMotion,
                                        addedOrder = addedOrder,
                                        state = state,
                                        tapBlocked = false,
                                        inFrozenZone = false,
                                        selection = selection,
                                        thawPlan = thawPlan,
                                        thawEntryState = thawEntryState,
                                        thawDisabledReason = thawDisabledReasonText,
                                        onTap = { app, _ -> open(app) },
                                        onToggleSelect = {},
                                        onEnterBatchThaw = {},
                                        onPinShortcut = onPinShortcut,
                                        onForceStopRequest = { forceStopTarget = it },
                                    )
                                }
                            }

                            item { Spacer(Modifier.height(14.dp)) }

                            // 2. 冻结区（在下）
                            item {
                                ZoneHeader(
                                    title = stringResource(R.string.zone_freeze_title),
                                    count = frozenEntries.size,
                                    methodBadge = state.freezeMethod?.let { freezeMethodLabel(it) },
                                    subtitle = stringResource(R.string.zone_freeze_sub),
                                    empty = frozenEntries.isEmpty(),
                                )
                            }
                            if (frozenEntries.isEmpty()) {
                                item {
                                    if (state.freezeMethod == null) {
                                        CollapsedUnconfiguredFreezeNote(onSettings)
                                    } else {
                                        CollapsedZoneNote(stringResource(R.string.zone_freeze_empty))
                                    }
                                }
                            } else {
                                val frozenRows = frozenEntries.chunked(columns)
                                items(frozenRows, key = { "frozen_" + it.first().first.packageName }) { row ->
                                    val last = row === frozenRows.last()
                                    ZoneGridRow(
                                        row = row,
                                        columns = columns,
                                        last = last,
                                        showTwoLines = fontScale >= 1.5f,
                                        reduceMotion = reducedMotion,
                                        addedOrder = addedOrder,
                                        state = state,
                                        tapBlocked = state.reconciling || batchBusy,
                                        inFrozenZone = true,
                                        selection = selection,
                                        thawPlan = thawPlan,
                                        thawEntryState = thawEntryState,
                                        thawDisabledReason = thawDisabledReasonText,
                                        onTap = { _, managed -> onThawAndOpen(managed) },
                                        onToggleSelect = { pkg -> selection = selection.toggle(pkg, selectablePkgs) },
                                        onEnterBatchThaw = { pkg ->
                                            when (thawEntryState) {
                                                is ThawEntryState.Enabled ->
                                                    selection = selection.enter(pkg, selectablePkgs)
                                                is ThawEntryState.ClickableNoChannel ->
                                                    showNoChannelDialog = true
                                                is ThawEntryState.Disabled -> Unit
                                            }
                                        },
                                        onPinShortcut = onPinShortcut,
                                        onForceStopRequest = { forceStopTarget = it },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (selection.active) {
            val selectedCount = selection.selected.size
            val confirmEnabled = selectedCount > 0 && !anyBusy
            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                Button(
                    onClick = {
                        val orderedTargets = thawPlan.selectable
                            .map { it.packageName }
                            .filter { it in selection.selected }
                        selection = selection.exit()
                        if (orderedTargets.isNotEmpty()) {
                            onBatchThaw(orderedTargets)
                        }
                    },
                    enabled = confirmEnabled,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                    modifier = Modifier.testTag("batch_thaw_confirm_btn"),
                ) {
                    Icon(Symbol.LockOpen, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.batch_thaw_confirm_action, selectedCount))
                }
            }
        } else if (fabState !is FabState.Hidden) {
            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                OneClickFab(
                    fabState = fabState,
                    onClick = {
                        when (fabState) {
                            is FabState.Enabled -> onRefreezeAll()
                            is FabState.ClickableNoChannel -> showNoChannelDialog = true
                            else -> Unit
                        }
                    },
                )
            }
        }

        if (showThawAllConfirm) {
            val enabledState = thawEntryState as? ThawEntryState.Enabled
            if (enabledState == null) {
                showThawAllConfirm = false
            } else {
                val body = if (enabledState.skippedCount > 0) {
                    stringResource(
                        R.string.thaw_all_confirm_body_with_skipped,
                        enabledState.thawableCount,
                        enabledState.skippedCount,
                    )
                } else {
                    stringResource(R.string.thaw_all_confirm_body, enabledState.thawableCount)
                }
                AlertDialog(
                    onDismissRequest = { showThawAllConfirm = false },
                    title = { Text(stringResource(R.string.thaw_all_confirm_title)) },
                    text = { Text(body) },
                    confirmButton = {
                        Button(onClick = {
                            showThawAllConfirm = false
                            onThawAll(
                                thawPlan.selectable.map { it.packageName },
                                thawPlan.restrictedForThawAll.map { BatchThaw.ItemOutcome.fromIneligible(it) },
                            )
                        }) {
                            Text(stringResource(R.string.thaw_all_confirm_action))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showThawAllConfirm = false }) {
                            Text(stringResource(R.string.dialog_cancel))
                        }
                    },
                )
            }
        }

        if (showNoChannelDialog) {
            AlertDialog(
                onDismissRequest = { showNoChannelDialog = false },
                title = { Text(stringResource(R.string.fab_no_channel_title)) },
                text = { Text(stringResource(R.string.fab_no_channel_body)) },
                confirmButton = {
                    Button(onClick = { showNoChannelDialog = false; onAuthorize() }) {
                        Text(stringResource(R.string.fab_go_auth))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showNoChannelDialog = false }) {
                        Text(stringResource(R.string.close))
                    }
                },
            )
        }
        forceStopTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { forceStopTarget = null },
                title = { Text(stringResource(R.string.force_stop_confirm_title, target.app.label)) },
                text = { Text(stringResource(R.string.force_stop_confirm_body)) },
                confirmButton = {
                    TextButton(onClick = {
                        forceStopTarget = null
                        onForceStop(target)
                    }) { Text(stringResource(R.string.force_stop_confirm_action)) }
                },
                dismissButton = {
                    TextButton(onClick = { forceStopTarget = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun ZoneGridRow(
    row: List<Pair<AppEntry, ManagedEntry>>,
    columns: Int,
    last: Boolean,
    showTwoLines: Boolean,
    reduceMotion: Boolean,
    addedOrder: Map<String, Int>,
    state: HeliumState,
    tapBlocked: Boolean,
    inFrozenZone: Boolean,
    selection: BatchThawSelectionState,
    thawPlan: ThawableTargets.Plan,
    thawEntryState: ThawEntryState,
    thawDisabledReason: String?,
    onTap: (AppEntry, ManagedEntry) -> Unit,
    onToggleSelect: (String) -> Unit,
    onEnterBatchThaw: (String) -> Unit,
    onPinShortcut: (AppEntry) -> Unit,
    onForceStopRequest: (AppEntry) -> Unit,
) {
    val shape = if (last) RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp) else RoundedCornerShape(0.dp)
    val selectablePkgs = remember(thawPlan) { thawPlan.selectablePackages }
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, shape)
            .padding(bottom = if (last) 18.dp else 18.dp),
    ) {
        row.forEach { (app, managed) ->
            key(app.packageName) {
                val badge = HomeStateReducer.selectCellBadge(
                    entry = managed,
                    globalMethod = state.freezeMethod,
                    thawingPkg = state.thawingPkg,
                    channelReady = state.channel.isReady() ||
                        state.channel.availability == ChannelAvailability.UNKNOWN_PROBING,
                    autoFreeze = state.autoFreeze,
                    freezingPkgs = state.freezingPkgs,
                    freezeFailedPkgs = state.freezeFailedPkgs,
                    thawingPkgs = state.thawingPkgs,
                )
                val desaturated = managed.frozen && managed.frozenBy == FreezeMethod.SUSPEND && !managed.thawed
                val isSelectable = inFrozenZone && app.packageName in selectablePkgs
                val isSelected = selection.active && isSelectable && app.packageName in selection.selected
                val ineligible = if (inFrozenZone && !isSelectable) thawPlan.ineligible[app.packageName] else null
                Box(Modifier.weight(1f)) {
                    GridApp(
                        entry = app,
                        managed = managed,
                        badge = badge,
                        desaturated = desaturated,
                        newIndex = addedOrder[app.packageName],
                        departing = false,
                        showTwoLines = showTwoLines,
                        reduceMotion = reduceMotion,
                        tapBlocked = tapBlocked,
                        inFrozenZone = inFrozenZone,
                        selectionActive = selection.active,
                        isSelectable = isSelectable,
                        isSelected = isSelected,
                        ineligible = ineligible,
                        thawEntryState = thawEntryState,
                        thawDisabledReason = thawDisabledReason,
                        onSettled = {},
                        open = { onTap(app, managed) },
                        onToggleSelect = { onToggleSelect(app.packageName) },
                        onEnterBatchThaw = { onEnterBatchThaw(app.packageName) },
                        protection = state.protection,
                        onPinShortcut = { onPinShortcut(app) },
                        onForceStopRequest = { onForceStopRequest(app) },
                    )
                }
            }
        }
        if (row.size < columns) Spacer(Modifier.weight((columns - row.size).toFloat()))
    }
}

@Composable
private fun ZoneHeader(
    title: String,
    count: Int,
    methodBadge: String?,
    subtitle: String,
    empty: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (empty) RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    Row(
        Modifier.fillMaxWidth().height(40.dp)
            .background(colors.surfaceContainerLow, shape)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.height(24.dp).weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
            Text(
                count.toString(),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge.copy(fontFamily = RobotoFlex),
            )
            if (methodBadge != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.secondaryContainer,
                ) {
                    Text(
                        methodBadge,
                        Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSecondaryContainer,
                    )
                }
            }
        }
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun CollapsedZoneNote(text: String) {
    Box(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow,
                RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun CollapsedUnconfiguredFreezeNote(onSettings: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow,
                RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.zone_freeze_unconfigured),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onSettings) {
            Text(stringResource(R.string.zone_go_settings))
        }
    }
}

@Composable
private fun HomeMenuItem(label: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, click: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        onClick = click,
        leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) },
    )
}

@Composable
private fun HomeAlertSlot(
    alert: HomeAlert?,
    state: HeliumState,
    manage: () -> Unit,
    reload: () -> Unit,
    steps: () -> Unit,
    settings: () -> Unit,
) {
    VisibilityTransition(
        alert != null,
        enter = fadeIn(expressiveMotion.defaultEffectsSpec()) +
            expandVertically(expressiveMotion.defaultSpatialSpec()),
        exit = fadeOut(expressiveMotion.defaultEffectsSpec()) +
            shrinkVertically(expressiveMotion.defaultSpatialSpec()),
    ) {
        var displayedAlert by remember { mutableStateOf(alert) }
        SideEffect { if (alert != null) displayedAlert = alert }
        displayedAlert?.let { HomeAlertCard(it, alert == null, state, manage, reload, steps, settings) }
    }
}

private object DirectFadeMotion : androidx.compose.ui.MotionDurationScale {
    override val scaleFactor = 1f
}

@Composable
private fun coroutineMotionDisabled(): Boolean {
    var disabled by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val scale = coroutineContext[androidx.compose.ui.MotionDurationScale]
        snapshotFlow { scale?.scaleFactor == 0f }.collect { disabled = it }
    }
    return disabled
}

@Composable
private fun GridApp(
    entry: AppEntry,
    managed: ManagedEntry,
    badge: CellBadge,
    desaturated: Boolean,
    newIndex: Int?,
    departing: Boolean,
    showTwoLines: Boolean,
    reduceMotion: Boolean,
    tapBlocked: Boolean,
    inFrozenZone: Boolean,
    selectionActive: Boolean,
    isSelectable: Boolean,
    isSelected: Boolean,
    ineligible: ThawableTargets.Eligibility.Ineligible?,
    thawEntryState: ThawEntryState,
    thawDisabledReason: String?,
    onSettled: () -> Unit,
    open: () -> Unit,
    onToggleSelect: () -> Unit,
    onEnterBatchThaw: () -> Unit,
    protection: com.hai.helium.managed.ProtectedPackages.ProtectionSnapshot,
    onPinShortcut: () -> Unit,
    onForceStopRequest: () -> Unit,
) {
    val travel = remember(newIndex) { Animatable(if (newIndex != null && !reduceMotion) 1f else 0f) }
    val morph = remember(newIndex) { Animatable(if (newIndex != null && !reduceMotion) 0f else 1f) }
    var drawing by remember(newIndex) { mutableStateOf(newIndex == null || reduceMotion) }
    var destination by remember { mutableFloatStateOf(0f) }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val opacity = remember(newIndex, departing) { Animatable(if (newIndex != null && reduceMotion) 0f else 1f) }
    val iconMorph = remember(entry.icon, newIndex, reduceMotion) {
        if (newIndex == null || reduceMotion) null else iconMaskMorph(entry)
    }
    LaunchedEffect(newIndex, departing, reduceMotion) {
        when {
            departing -> opacity.animateTo(0f, expressiveMotion.defaultEffectsSpec())
            newIndex == null -> Unit
            reduceMotion -> withContext(DirectFadeMotion) {
                opacity.animateTo(1f, expressiveMotion.defaultEffectsSpec())
            }
            else -> {
                delay(newIndex * 60L)
                drawing = true
                travel.animateTo(0f, expressiveMotion.slowSpatialSpec())
                onSettled()
                morph.animateTo(1f, expressiveMotion.defaultSpatialSpec())
            }
        }
    }
    val label = stringResource(R.string.home_open_app, entry.app.label)
    val pinLabel = stringResource(R.string.long_press_add_shortcut)
    val forceStopLabel = stringResource(R.string.long_press_force_stop)
    val batchThawLabel = stringResource(R.string.long_press_batch_thaw)
    val protectedReason = stringResource(R.string.long_press_force_stop_protected)
    val menuState = remember(
        entry.packageName, entry.app.type, protection, protectedReason,
        inFrozenZone, thawEntryState, thawDisabledReason,
    ) {
        LongPressActions.menuState(
            pkg = entry.packageName,
            isSystemApp = entry.app.type == AppType.SYSTEM,
            protection = protection,
            disabledReason = protectedReason,
            inFrozenZone = inFrozenZone,
            thawEntryState = thawEntryState,
            thawDisabledReason = thawDisabledReason,
        )
    }
    var menuOpen by remember { mutableStateOf(false) }
    val badgeDescription = when (badge) {
        CellBadge.THAWING -> stringResource(R.string.badge_thawing_desc)
        CellBadge.FREEZING -> stringResource(R.string.badge_freezing_desc)
        CellBadge.FREEZE_FAILED -> stringResource(R.string.badge_freeze_failed_desc)
        else -> null
    }
    val ineligibleReasonText = if (selectionActive && inFrozenZone && !isSelectable && ineligible != null) {
        ineligibleReasonLabel(ineligible)
    } else null
    val canOpen = !selectionActive && !departing && !tapBlocked &&
        badge != CellBadge.THAWING && badge != CellBadge.FREEZING &&
        (newIndex == null || reduceMotion || travel.value == 0f)
    val cellAlpha = when {
        !selectionActive -> opacity.value
        !inFrozenZone -> opacity.value * 0.38f
        !isSelectable -> opacity.value * 0.45f
        else -> opacity.value
    }
    val cellModifier = if (selectionActive) {
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag("select_${entry.packageName}")
            .clearAndSetSemantics {
                contentDescription = entry.app.label
                if (inFrozenZone && isSelectable) {
                    role = Role.Checkbox
                    selected = isSelected
                    onClick { onToggleSelect(); true }
                } else {
                    if (ineligibleReasonText != null) stateDescription = ineligibleReasonText
                    disabled()
                }
            }
            .then(
                if (inFrozenZone && isSelectable) {
                    Modifier.clickable(role = Role.Checkbox, onClick = onToggleSelect)
                } else {
                    Modifier
                },
            )
            .graphicsLayer { alpha = cellAlpha }
    } else {
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag("open_${entry.packageName}")
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                if (badgeDescription != null) stateDescription = badgeDescription
                if (canOpen) {
                    onClick { open(); true }
                    onLongClick { menuOpen = true; true }
                } else {
                    disabled()
                }
                customActions = buildList {
                    add(CustomAccessibilityAction(pinLabel) { onPinShortcut(); true })
                    if (menuState.showBatchThaw && menuState.canBatchThaw) {
                        add(CustomAccessibilityAction(batchThawLabel) { onEnterBatchThaw(); true })
                    }
                    if (menuState.canForceStop) {
                        add(CustomAccessibilityAction(forceStopLabel) { onForceStopRequest(); true })
                    }
                }
            }
            .combinedClickable(
                enabled = canOpen,
                role = Role.Button,
                onLongClick = { menuOpen = true },
                hapticFeedbackEnabled = true,
                onClick = open,
            )
            .graphicsLayer { alpha = cellAlpha }
    }
    Box {
    Column(
        cellModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(56.dp).onGloballyPositioned { destination = it.positionInRoot().y }
                .graphicsLayer {
                    translationY = (windowHeight - destination) * travel.value
                    alpha = if (drawing) 1f else 0f
                },
        ) {
            val grayFilter = remember { ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) }
            val iconMod = if (desaturated) Modifier.matchParentSize().alpha(0.7f) else Modifier.matchParentSize()
            AppIcon(entry, iconMod)
            if (desaturated) {
                Box(Modifier.matchParentSize()) {
                    // Desaturation overlay indicator via alpha above; full bitmap filter handled if needed
                }
            }
            // 右上 16dp 收纳标记（在图标范围内）
            if (managed.iconHidden && managed.frozen) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(16.dp)
                        .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Symbol.EyeOff,
                        null,
                        Modifier.size(10.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            // 右下 18dp 状态徽记或选择勾选标记（在图标范围内）
            if (selectionActive && inFrozenZone && isSelectable) {
                val colors = MaterialTheme.colorScheme
                Box(
                    Modifier.align(Alignment.BottomEnd).size(20.dp)
                        .background(
                            if (isSelected) colors.primary else colors.surfaceContainerHigh,
                            CircleShape,
                        )
                        .border(
                            width = 1.5.dp,
                            color = if (isSelected) colors.primary else colors.outline,
                            shape = CircleShape,
                        )
                        .testTag("select_mark_${entry.packageName}"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Icon(
                            Symbol.Check,
                            null,
                            Modifier.size(13.dp),
                            tint = colors.onPrimary,
                        )
                    }
                }
            } else if (badge != CellBadge.NONE) {
                CellStatusBadge(
                    badge,
                    reduceMotion,
                    Modifier.align(Alignment.BottomEnd)
                        .testTag("badge_${badge.name.lowercase()}_${entry.packageName}"),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            entry.app.label,
            Modifier.widthIn(max = 84.dp).padding(horizontal = 2.dp)
                .graphicsLayer { alpha = morph.value.coerceIn(0f, 1f) }
                .clearAndSetSemantics { },
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
            maxLines = if (showTwoLines) 2 else 1, overflow = TextOverflow.Ellipsis,
        )
        if (ineligibleReasonText != null) {
            Text(
                ineligibleReasonText,
                Modifier.widthIn(max = 84.dp).padding(horizontal = 2.dp)
                    .clearAndSetSemantics { },
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    DropdownMenu(
        expanded = menuOpen,
        onDismissRequest = { menuOpen = false },
    ) {
        DropdownMenuItem(
            text = { Text(pinLabel) },
            onClick = {
                menuOpen = false
                onPinShortcut()
            },
        )
        if (menuState.showBatchThaw) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(batchThawLabel)
                        menuState.batchThawDisabledReason?.let { reason ->
                            Text(
                                reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                enabled = menuState.canBatchThaw,
                onClick = {
                    menuOpen = false
                    onEnterBatchThaw()
                },
            )
        }
        DropdownMenuItem(
            text = {
                Column {
                    Text(forceStopLabel)
                    menuState.forceStopDisabledReason?.let { reason ->
                        Text(
                            reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            enabled = menuState.canForceStop,
            onClick = {
                menuOpen = false
                onForceStopRequest()
            },
        )
    }
    }
}

@Composable
private fun CellStatusBadge(badge: CellBadge, reduceMotion: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    when (badge) {
        CellBadge.THAWING -> {
            Box(
                modifier.size(18.dp).background(colors.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
            }
        }
        CellBadge.FREEZING -> {
            val angle = if (reduceMotion) null else rememberInfiniteTransition(label = "freeze_badge_spin").animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart),
                label = "freeze_badge_angle",
            )
            Box(
                modifier.size(18.dp).background(colors.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Symbol.Snowflake,
                    null,
                    Modifier.size(11.dp).graphicsLayer { rotationZ = angle?.value ?: 0f },
                    tint = colors.onPrimaryContainer,
                )
            }
        }
        else -> {
            val (bg, fg, icon) = when (badge) {
                CellBadge.FROZEN -> Triple(colors.primaryContainer, colors.onPrimaryContainer, Symbol.Snowflake)
                CellBadge.MISMATCH -> Triple(colors.tertiaryContainer, colors.onTertiaryContainer, Symbol.SwapHoriz)
                CellBadge.THAWED -> Triple(colors.surfaceContainerHighest, colors.onSurfaceVariant, Symbol.Lock)
                CellBadge.AUTO_FREEZE_PENDING -> Triple(colors.secondaryContainer, colors.onSecondaryContainer, Symbol.Schedule)
                CellBadge.UNKNOWN, CellBadge.CHANNEL_UNAVAILABLE, CellBadge.FREEZE_FAILED -> Triple(colors.errorContainer, colors.onErrorContainer, Symbol.Alert)
                CellBadge.EXTERNALLY_THAWED -> Triple(colors.tertiaryContainer, colors.onTertiaryContainer, Symbol.SyncProblem)
                else -> Triple(colors.surfaceContainerHighest, colors.onSurfaceVariant, Symbol.Info)
            }
            Box(
                modifier.size(18.dp).background(bg, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(11.dp), tint = fg)
            }
        }
    }
}

@Composable
private fun OneClickFab(
    fabState: FabState,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.fab_freeze_all)
    val enabled = fabState is FabState.Enabled || fabState is FabState.ClickableNoChannel
    val badgeCount = (fabState as? FabState.Enabled)?.count ?: 0
    val colors = MaterialTheme.colorScheme
    val tooltipState = rememberTooltipState()
    val scope = rememberCoroutineScope()

    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = tooltipState,
    ) {
        Box(Modifier.testTag("one_click_fab")) {
            FloatingActionButton(
                onClick = { if (enabled) onClick() },
                containerColor = if (enabled) colors.primaryContainer else colors.surfaceContainerHighest,
                contentColor = if (enabled) colors.onPrimaryContainer else colors.onSurfaceVariant,
                elevation = if (enabled) FloatingActionButtonDefaults.elevation() else FloatingActionButtonDefaults.loweredElevation(0.dp),
                modifier = Modifier.size(56.dp)
                    .semantics {
                        contentDescription = label
                        if (!enabled) disabled()
                    }
                    .onFocusChanged {
                        if (it.isFocused) scope.launch { tooltipState.show() } else tooltipState.dismiss()
                    },
            ) {
                if (fabState is FabState.DisabledBusy) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Symbol.Snowflake, label, Modifier.size(24.dp))
                }
            }
            if (badgeCount > 0) {
                Badge(
                    modifier = Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-6).dp),
                    containerColor = colors.error,
                    contentColor = colors.onError,
                ) {
                    Text(badgeCount.toString())
                }
            }
        }
    }
}

private fun iconMaskMorph(entry: AppEntry): Morph? = runCatching {
    val icon = entry.icon?.constantState?.newDrawable() as? AdaptiveIconDrawable ?: return null
    val bounds = 1000
    icon.setBounds(0, 0, bounds, bounds)
    val samples = icon.iconMask.approximate(2f)
    val vertices = samples.toList().chunked(3).dropLast(1).flatMap {
        listOf(it[1] / bounds, it[2] / bounds)
    }.toFloatArray()
    Morph(MaterialShapes.Circle, RoundedPolygon(vertices, centerX = .5f, centerY = .5f))
}.getOrNull()

private fun morphShape(morph: Morph, progress: Float): Shape = GenericShape { size, _ ->
    val path = morph.toPath(progress.coerceIn(0f, 1f))
    path.transform(android.graphics.Matrix().apply { setScale(size.width, size.height) })
    val outline = path.asComposePath()
    outline.translate(size.center - outline.getBounds().center)
    addPath(outline)
}

@Composable
private fun HomeEmpty(manage: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(top = 110.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(148.dp).background(colors.primaryContainer, MaterialShapes.Sunny.toShape()),
            contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(88.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.home_empty_title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.home_empty_message), style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(28.dp))
        Button(onClick = manage, modifier = Modifier.heightIn(min = 56.dp).testTag("choose_apps")) {
            Icon(Symbol.Add, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.home_choose_apps))
        }
    }
}

@Composable
private fun HomeAlertCard(
    alert: HomeAlert,
    resolving: Boolean,
    state: HeliumState,
    manage: () -> Unit,
    reload: () -> Unit,
    steps: () -> Unit,
    settings: () -> Unit,
) {
    val titleText: String
    val bodyText: String
    val actionText: String
    val onAction: () -> Unit
    when (alert) {
        HomeAlert.UNCONFIRMED -> {
            titleText = stringResource(R.string.alert_unconfirmed)
            bodyText = stringResource(R.string.alert_unconfirmed_body)
            actionText = stringResource(R.string.alert_unconfirmed_action)
            onAction = manage
        }
        HomeAlert.APP_STATE_UNKNOWN -> {
            titleText = stringResource(R.string.alert_app_unknown)
            bodyText = stringResource(R.string.alert_app_unknown_body, state.unknownCount)
            actionText = stringResource(R.string.reload)
            onAction = reload
        }
        HomeAlert.CANNOT_THAW -> {
            titleText = stringResource(R.string.alert_cannot_thaw, state.cannotThawCount)
            bodyText = stringResource(R.string.alert_cannot_thaw_body, state.cannotThawCount)
            actionText = stringResource(R.string.zone_go_settings)
            onAction = settings
        }
        HomeAlert.METHOD_UNAVAILABLE -> {
            titleText = stringResource(R.string.settings_freeze_method)
            bodyText = stringResource(R.string.channel_cap_adb_note)
            actionText = stringResource(R.string.zone_go_settings)
            onAction = settings
        }
        HomeAlert.DISCONNECTED -> {
            titleText = stringResource(R.string.alert_disconnected)
            bodyText = stringResource(R.string.alert_disconnected_body)
            actionText = stringResource(R.string.see_enable_steps)
            onAction = steps
        }
        HomeAlert.READ_FAILURE -> {
            titleText = stringResource(R.string.alert_read_failed)
            bodyText = stringResource(R.string.alert_read_failed_body)
            actionText = stringResource(R.string.reload)
            onAction = reload
        }
        HomeAlert.SCOPE -> {
            titleText = stringResource(R.string.alert_scope, 1)
            bodyText = stringResource(R.string.alert_scope_system)
            actionText = stringResource(R.string.see_steps)
            onAction = steps
        }
        HomeAlert.AUTO_FREEZE_FAILED -> {
            titleText = stringResource(R.string.alert_auto_freeze_failed)
            bodyText = stringResource(R.string.alert_auto_freeze_failed_body, state.autoFreezeFailedCount)
            actionText = stringResource(R.string.zone_go_settings)
            onAction = settings
        }
        else -> {
            titleText = stringResource(R.string.alert_injection)
            bodyText = stringResource(R.string.alert_injection_body)
            actionText = stringResource(R.string.see_steps)
            onAction = steps
        }
    }
    val error = alert == HomeAlert.UNCONFIRMED || alert == HomeAlert.APP_STATE_UNKNOWN || alert == HomeAlert.CANNOT_THAW
    val colors = MaterialTheme.colorScheme
    val glyph = when (alert) {
        HomeAlert.UNCONFIRMED -> Symbol.Help
        HomeAlert.DISCONNECTED -> Symbol.LinkOff
        HomeAlert.READ_FAILURE -> Symbol.Refresh
        HomeAlert.INJECTION -> Symbol.Bolt
        else -> Symbol.Alert
    }
    val badge = remember { Animatable(0f) }
    LaunchedEffect(error, resolving) {
        badge.animateTo(when {
            resolving -> 0f
            error -> 2f
            else -> 1f
        }, expressiveMotion.slowSpatialSpec())
    }
    val incoming = remember { Morph(MaterialShapes.Cookie9Sided, MaterialShapes.Clover4Leaf) }
    val critical = remember { Morph(MaterialShapes.Clover4Leaf, MaterialShapes.SoftBurst) }
    val shape = if (badge.value <= 1f) morphShape(incoming, badge.value) else morphShape(critical, badge.value - 1f)
    Surface(
        modifier = Modifier.padding(bottom = 12.dp).fillMaxWidth().testTag("home_alert")
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(20.dp),
        color = if (error) colors.errorContainer else colors.tertiaryContainer,
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(40.dp).background(if (error) colors.error else colors.tertiary, shape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(glyph, null, Modifier.size(20.dp), tint = if (error) colors.onError else colors.onTertiary)
                }
                Column(Modifier.weight(1f)) {
                    Text(titleText, style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(bodyText, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.padding(start = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onAction,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (error) colors.error else colors.tertiary,
                        contentColor = if (error) colors.onError else colors.onTertiary,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(Symbol.ArrowForward, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(actionText)
                }
            }
        }
    }
}

@Composable
private fun VisibilityTransition(
    visible: Boolean,
    enter: EnterTransition,
    exit: ExitTransition,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(visible = visible, enter = enter, exit = exit) { content() }
}

@Composable
private fun thawDisabledReasonLabel(reason: ThawDisabledReason): String = when (reason) {
    ThawDisabledReason.BUSY -> stringResource(R.string.thaw_disabled_busy)
    ThawDisabledReason.READ_ONLY -> stringResource(R.string.thaw_disabled_read_only)
    ThawDisabledReason.NO_FROZEN_APPS -> stringResource(R.string.thaw_disabled_no_frozen)
    ThawDisabledReason.ALL_ALREADY_THAWED -> stringResource(R.string.thaw_disabled_all_thawed)
    ThawDisabledReason.CHANNEL_RESTRICTED_OR_UNKNOWN -> stringResource(R.string.thaw_disabled_restricted)
}

@Composable
private fun ineligibleReasonLabel(ineligible: ThawableTargets.Eligibility.Ineligible): String {
    val context = LocalContext.current
    ineligible.undoRejection?.let { return ThawChannelMessage.forRejection(it).resolve(context) }
    return when (ineligible.reason) {
        ThawableTargets.IneligibleReason.ALREADY_THAWED -> stringResource(R.string.batch_thaw_reason_already_thawed)
        ThawableTargets.IneligibleReason.EXTERNALLY_THAWED -> stringResource(R.string.batch_thaw_reason_externally_thawed)
        ThawableTargets.IneligibleReason.STATE_UNKNOWN -> stringResource(R.string.batch_thaw_reason_state_unknown)
        ThawableTargets.IneligibleReason.IN_FLIGHT_INTENT -> stringResource(R.string.batch_thaw_reason_in_flight)
        ThawableTargets.IneligibleReason.CHANNEL_UNSUPPORTED -> stringResource(R.string.batch_thaw_reason_channel_unsupported)
        ThawableTargets.IneligibleReason.CHANNEL_UNAVAILABLE -> stringResource(R.string.batch_thaw_reason_channel_unavailable)
        ThawableTargets.IneligibleReason.TARGET_MISSING -> stringResource(R.string.batch_thaw_reason_missing)
    }
}
