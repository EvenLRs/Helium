@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hai.helium.action.TransitionPlanner
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.MethodPolicy
import com.hai.helium.managed.ProtectedPackages

internal object ManageRowMetrics {
    val RowMinHeight = 64.dp
    val StartPadding = 16.dp
    val IconSize = 40.dp
    val IconGap = 12.dp
    val ToggleSlot = 48.dp
    val EndPadding = 4.dp
    val ContentStart = StartPadding + IconSize + IconGap
}

internal fun groupedItemShape(index: Int, size: Int, columns: Int): RoundedCornerShape {
    val top = if (index < columns) 20.dp else 4.dp
    val bottom = if (index + columns >= size) 20.dp else 4.dp
    return RoundedCornerShape(top, top, bottom, bottom)
}

internal fun manageGlobalBlockedReasons(
    freeze: MethodPolicy.Availability,
    stash: StashAvailability,
): List<Int> = listOfNotNull(
    when (freeze) {
        MethodPolicy.Availability.NO_GLOBAL_METHOD -> R.string.app_settings_freeze_unselected
        MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL -> R.string.channel_cap_adb_note
        MethodPolicy.Availability.NO_CHANNEL,
        MethodPolicy.Availability.PROTECTION_QUERY_FAILED -> R.string.fab_no_channel_body
        MethodPolicy.Availability.AVAILABLE, MethodPolicy.Availability.HARD_PROTECTED -> null
    },
    when (stash) {
        StashAvailability.DISCONNECTED -> R.string.app_settings_lsposed_needed
        StashAvailability.SCOPE_MISSING -> R.string.app_settings_stash_scope_missing
        StashAvailability.NOT_INJECTED -> R.string.app_settings_stash_not_injected
        StashAvailability.AVAILABLE -> null
    },
)

internal fun manageRowDraftMark(
    saved: AppToggleState?,
    draft: AppToggleState?,
    markedRefreeze: Boolean = false,
    markedClear: Boolean = false,
): Int? {
    val before = saved ?: AppToggleState(false, false)
    val after = draft ?: AppToggleState(false, false)
    return when {
        markedClear -> R.string.manage_mark_clear
        markedRefreeze -> R.string.badge_will_refreeze
        before == after -> null
        !before.iconHidden && !before.frozen -> R.string.manage_mark_add
        !after.iconHidden && !after.frozen -> R.string.manage_mark_remove
        else -> R.string.manage_mark_modify
    }
}

internal fun manageControlsCanCollapse(query: String, searchFocused: Boolean, canScroll: Boolean): Boolean =
    query.isBlank() && !searchFocused && canScroll

private enum class ManageDialog { SAVE, RESTORE, DISCARD, DISCARD_AND_BACK, BATCH_RESULT }

@Composable
internal fun ManageScreen(
    state: HeliumState,
    modifier: Modifier,
    onSteps: () -> Unit,
    onSettings: () -> Unit,
    close: () -> Unit,
    notify: (String) -> Unit,
    outcome: SaveOutcome?,
    onOutcomeHandled: (SaveOutcome) -> Unit,
    onSaveChanges: (List<TransitionPlanner.AppChange>, Boolean) -> Unit,
    onRemoveAll: () -> Unit,
    onReload: () -> Unit = {},
    onEnter: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reloadOnResume by rememberUpdatedState(onEnter)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reloadOnResume()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    var query by rememberSaveable { mutableStateOf("") }
    var searchFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible by rememberUpdatedState(WindowInsets.isImeVisible)
    val dismissSearch: () -> Unit = {
        focusManager.clearFocus()
        keyboard?.hide()
    }
    LaunchedEffect(focusManager) {
        var wasVisible = false
        snapshotFlow { imeVisible }.collect { visible ->
            if (wasVisible && !visible && searchFocused) focusManager.clearFocus()
            wasVisible = visible
        }
    }
    var type by rememberSaveable { mutableStateOf(AppType.USER) }
    var draftOverrides by remember { mutableStateOf<Map<String, AppToggleState?>>(emptyMap()) }
    var clearMissing by rememberSaveable { mutableStateOf<Set<String>>(emptySet()) }
    var explicitRefreeze by rememberSaveable { mutableStateOf<Set<String>>(emptySet()) }
    var dialog by rememberSaveable { mutableStateOf<ManageDialog?>(null) }
    var batchResultSummary by remember { mutableStateOf<BatchResultSummary?>(null) }

    val nothingToRestore = stringResource(R.string.toast_nothing_to_restore)
    val restored = stringResource(R.string.toast_restored)
    val failedRestored = stringResource(R.string.save_failed_restored)
    val disconnected = stringResource(R.string.save_disconnected)
    val serviceError = stringResource(R.string.save_service_error)
    val lsposedNeeded = stringResource(R.string.app_settings_lsposed_needed)
    val blockedSimulation = stringResource(R.string.save_blocked_simulation)

    val orderedApps = rememberAppOrder(state.apps)
    val systemPkgs = remember(orderedApps) {
        orderedApps.filter { it.app.type == AppType.SYSTEM }.map { it.packageName }.toSet()
    }
    val changes = remember(state.managed, state.missingEntries, draftOverrides, clearMissing, explicitRefreeze, systemPkgs) {
        ManageDraft.buildChanges(
            originalEntries = state.managed,
            missingPackages = state.missingEntries.map { it.packageName }.toSet(),
            draftOverrides = draftOverrides,
            clearMissing = clearMissing,
            systemPackages = systemPkgs,
            explicitRefreezePkgs = explicitRefreeze,
        )
    }
    val hasEdits = changes.isNotEmpty()
    val canEdit = !state.loading && !state.saving && !state.refreshing && !state.storeReadOnly
    val refreezeAvailability = ManageDraft.evaluateRefreezeExternal(state.freezeMethod, state.channel)
    val stashAvailability = ManageDraft.evaluateStash(state.framework)
    val globalFreezeAvailability = MethodPolicy.evaluateForApp(
        state.freezeMethod, state.channel.capabilities, ProtectedPackages.ProtectionLevel.NONE,
        state.protection.queryFailed,
    )
    val globalReasons = manageGlobalBlockedReasons(globalFreezeAvailability, stashAvailability)
    val systemFreezeNote = stringResource(R.string.app_settings_system_note)

    val filtered = remember(type, query, orderedApps) {
        if (query.isBlank()) orderedApps.filter { it.app.type == type }
        else orderedApps.filter { it.app.searchKey().contains(query.trim(), ignoreCase = true) }
    }
    val missingPkgSet = remember(state.missingEntries) {
        state.missingEntries.map { it.packageName }.toSet()
    }
    val (inListApps, otherApps) = remember(filtered, state.managed, missingPkgSet) {
        filtered.filter { it.packageName !in missingPkgSet }
            .partition { state.managed[it.packageName]?.inList() == true }
    }

    val goBack = {
        if (!state.saving) {
            if (hasEdits) dialog = ManageDialog.DISCARD_AND_BACK else close()
        }
    }
    BackHandler(enabled = state.saving || hasEdits, onBack = goBack)

    fun discard() {
        draftOverrides = emptyMap()
        clearMissing = emptySet()
        explicitRefreeze = emptySet()
    }

    fun requestRestore() {
        if (!canEdit) return
        if (state.managed.isEmpty() && state.missingEntries.isEmpty() &&
            RestoreGate.decide(state.hidden.size, state.unconfirmed) == RestoreGate.Decision.NOTHING_TO_RESTORE
        ) {
            notify(nothingToRestore)
        } else {
            dialog = ManageDialog.RESTORE
        }
    }

    LaunchedEffect(outcome) {
        if (outcome != null) {
            if (outcome.blockedBySimulation) {
                notify(blockedSimulation)
                onOutcomeHandled(outcome)
                return@LaunchedEffect
            }
            val labelsByPkg = state.apps.associate { it.packageName to it.app.label }
            val summary = ManageDraft.summarizeBatchOutcome(outcome, state.managed, labelsByPkg)
            val result = outcome.result
            if (result.isApplied && summary.allSucceeded) {
                discard()
                if (outcome.restoration) notify(restored)
            } else if (outcome.batch != null && !summary.allSucceeded) {
                val keep = summary.failedOrUnconfirmedPackages
                draftOverrides = draftOverrides.filterKeys { it in keep }
                clearMissing = clearMissing.intersect(keep)
                explicitRefreeze = explicitRefreeze.intersect(keep)
                batchResultSummary = summary
                dialog = ManageDialog.BATCH_RESULT
            } else {
                when (result.status) {
                    ConfigStore.SaveStatus.SUCCESS -> {
                        discard()
                        if (outcome.restoration) notify(restored)
                    }
                    ConfigStore.SaveStatus.FAILED_RESTORED -> notify(failedRestored)
                    ConfigStore.SaveStatus.NOT_CONNECTED -> notify(
                        if (result.message?.startsWith("框架未连接") == true) disconnected else serviceError,
                    )
                    ConfigStore.SaveStatus.UNKNOWN_STATE -> Unit
                }
            }
            onOutcomeHandled(outcome)
        }
    }

    @Composable
    fun DraftAppRow(app: AppEntry, shape: RoundedCornerShape) {
        val pkg = app.packageName
        val original = state.managed[pkg]
        val currentToggle = if (draftOverrides.containsKey(pkg)) {
            draftOverrides[pkg]
        } else {
            original?.let { AppToggleState(it.iconHidden, it.frozen) }
        }
        val isSystem = app.app.type == AppType.SYSTEM
        val level = ProtectedPackages.classify(pkg, isSystem, state.protection)
        val freezeAvailability = MethodPolicy.evaluateForApp(
            state.freezeMethod, state.channel.capabilities, level, state.protection.queryFailed,
        )
        val actions = ManageDraft.rowActions(currentToggle, stashAvailability, freezeAvailability, canEdit)
        val isExternallyThawed = original?.applied == AppliedState.EXTERNALLY_THAWED
        val markedForRefreeze = isExternallyThawed && actions.freezeOn && pkg in explicitRefreeze

        fun updateDraft(next: AppToggleState?) {
            draftOverrides = draftOverrides + (pkg to next)
            explicitRefreeze = ManageDraft.refreezeAfterToggle(pkg, next, explicitRefreeze)
        }

        ManageAppRow(
            app = app,
            actions = actions,
            freezeMethod = state.freezeMethod,
            shape = shape,
            inManagedGroup = original?.inList() == true,
            draftMark = manageRowDraftMark(
                original?.let { AppToggleState(it.iconHidden, it.frozen) },
                currentToggle,
                markedRefreeze = markedForRefreeze,
            ),
            isExternallyThawed = isExternallyThawed,
            markedForRefreeze = markedForRefreeze,
            refreezeAvailability = refreezeAvailability,
            onToggleRefreeze = {
                explicitRefreeze = if (pkg in explicitRefreeze) explicitRefreeze - pkg else explicitRefreeze + pkg
            },
            isProtectedHard = level == ProtectedPackages.ProtectionLevel.HARD,
            enabled = canEdit,
            onTapRow = {
                val prefill = ManageDraft.computeDefaultPrefill(
                    pkg = pkg,
                    isSystemApp = isSystem,
                    lsposedConnected = stashAvailability == StashAvailability.AVAILABLE,
                    defaultIconHidden = state.defaultIconHidden,
                    defaultFrozenUser = state.defaultFrozenUser,
                    defaultFrozenSystem = state.defaultFrozenSystem,
                    globalMethod = state.freezeMethod,
                    capabilities = state.channel.capabilities,
                    protection = state.protection,
                )
                val result = ManageDraft.tapRow(pkg, currentToggle, prefill, ::updateDraft)
                if (result == AddDraftResult.BOTH_OFF_BLOCKED) notify(lsposedNeeded)
            },
            onToggleStash = { updateDraft(ManageDraft.toggleStash(currentToggle, actions)) },
            onToggleFreeze = {
                val next = ManageDraft.toggleFreeze(currentToggle, actions)
                updateDraft(next)
                if (isSystem && !actions.freezeOn && next?.frozen == true) notify(systemFreezeNote)
            },
        )
    }

    Surface(modifier.fillMaxSize().testTag("manage_screen"), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 840.dp
            val columns = if (wide) 2 else 1
            val gridState = rememberLazyGridState()
            val latestDismissSearch by rememberUpdatedState(dismissSearch)
            LaunchedEffect(gridState) {
                gridState.interactionSource.interactions.collect { interaction ->
                    if (interaction is DragInteraction.Start && query.isBlank() && searchFocused) {
                        latestDismissSearch()
                    }
                }
            }
            val controlsState = rememberTopAppBarState()
            val canCollapse by remember(gridState, controlsState) {
                derivedStateOf {
                    val info = gridState.layoutInfo
                    val last = info.visibleItemsInfo.lastOrNull()
                    gridState.canScrollForward || gridState.canScrollBackward ||
                        (last != null && last.index == info.totalItemsCount - 1 &&
                            last.offset.y + last.size.height + info.afterContentPadding >
                            info.viewportEndOffset + controlsState.heightOffset)
                }
            }
            val collapseEnabled = manageControlsCanCollapse(query, searchFocused, canCollapse)
            val controlsScroll = TopAppBarDefaults.enterAlwaysScrollBehavior(controlsState, canScroll = { collapseEnabled })
            LaunchedEffect(type) {
                controlsState.heightOffset = 0f
                controlsState.contentOffset = 0f
            }
            LaunchedEffect(collapseEnabled) {
                if (!collapseEnabled) {
                    controlsState.heightOffset = 0f
                    controlsState.contentOffset = 0f
                }
            }
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom),
                topBar = {
                    PageBar(stringResource(R.string.manage_apps_title), goBack) {
                        HeliumMenu { dismiss ->
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.remove_all_list)) },
                                onClick = { dismiss(); requestRestore() },
                                enabled = canEdit,
                                modifier = Modifier.testTag("restore_all_menu"),
                            )
                        }
                    }
                },
                bottomBar = {
                    if (hasEdits) {
                        val counts = ManageDraft.summarizeCounts(changes)
                        val summary = buildList {
                            if (counts.added > 0) add(stringResource(R.string.changes_summary_add, counts.added))
                            if (counts.removed > 0) add(stringResource(R.string.changes_summary_remove, counts.removed))
                            if (counts.modified > 0) add(stringResource(R.string.changes_summary_modify, counts.modified))
                            if (counts.cleared > 0) add(stringResource(R.string.changes_summary_clear, counts.cleared))
                        }.joinToString(" · ")
                        ManageBottomBar(
                            summary = summary,
                            enabled = canEdit,
                            discard = { dialog = ManageDialog.DISCARD },
                            save = { dialog = ManageDialog.SAVE },
                        )
                    }
                },
            ) { insets ->
                Column(Modifier.padding(insets).fillMaxSize()) {
                    val controlsModifier = Modifier.fillMaxWidth().clipToBounds().layout { measurable, constraints ->
                        val content = measurable.measure(constraints.copy(minHeight = 0))
                        controlsState.heightOffsetLimit = -content.height.toFloat()
                        val offset = if (collapseEnabled) controlsState.heightOffset.roundToInt() else 0
                        layout(content.width, (content.height + offset).coerceAtLeast(0)) {
                            content.placeRelative(0, offset)
                        }
                    }
                    ManageFilters(
                        query = query,
                        onQueryChange = { query = it },
                        type = type,
                        onTypeChange = { type = it },
                        onSearchFocus = { searchFocused = it },
                        onDismissSearch = dismissSearch,
                        wide = wide,
                        modifier = controlsModifier,
                    )

                    if (state.saving) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }

                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        state = gridState,
                        modifier = Modifier.fillMaxSize().nestedScroll(controlsScroll.nestedScrollConnection),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (globalReasons.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                ManageGlobalBlockedBanner(globalReasons, onSettings)
                            }
                        }
                        if (state.storeReadOnly) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Surface(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.errorContainer,
                                ) {
                                    Text(
                                        stringResource(R.string.banner_readonly_store),
                                        Modifier.padding(12.dp),
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                        if (!state.framework.connected) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Surface(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                ) {
                                    Row(
                                        Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.manage_disconnected),
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        TextButton(onClick = onSteps) { Text(stringResource(R.string.see_steps)) }
                                    }
                                }
                            }
                        }
                        if (state.mismatchCount > 0) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Surface(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                ) {
                                    Row(
                                        Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.switch_unify_banner, state.mismatchCount),
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        TextButton(onClick = onSettings) { Text(stringResource(R.string.switch_unify_action)) }
                                    }
                                }
                            }
                        }

                        if (query.isNotBlank() && inListApps.isEmpty() && otherApps.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                ManageSearchEmpty(query.trim(), state.refreshing, onEnter)
                            }
                        }

                        // Q-M: 应用已不存在分组（置顶）
                        if (state.missingEntries.isNotEmpty() && query.isBlank()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 40.dp).testTag("manage_group_header_missing"),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        stringResource(R.string.missing_group_title, state.missingEntries.size),
                                        Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                    TextButton(
                                        onClick = {
                                            clearMissing = state.missingEntries.map { it.packageName }.toSet()
                                        },
                                        enabled = canEdit,
                                    ) {
                                        Text(stringResource(R.string.missing_clear_all))
                                    }
                                }
                            }
                            itemsIndexed(state.missingEntries, key = { _, e -> "missing_${e.packageName}" }) { index, entry ->
                                MissingAppRow(
                                    entry = entry,
                                    shape = groupedItemShape(index, state.missingEntries.size, columns),
                                    markedForClear = entry.packageName in clearMissing,
                                    enabled = canEdit,
                                    onToggleClear = {
                                        clearMissing = if (entry.packageName in clearMissing) {
                                            clearMissing - entry.packageName
                                        } else {
                                            clearMissing + entry.packageName
                                        }
                                    },
                                )
                            }
                        }

                        if (inListApps.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                ManageGroupHeader(
                                    title = stringResource(R.string.manage_apps_title),
                                    count = inListApps.size,
                                    methodLabel = stringResource(R.string.manage_header_method, freezeMethodLabel(state.freezeMethod)),
                                    showLegend = true,
                                    columns = columns,
                                    stashAvailable = stashAvailability == StashAvailability.AVAILABLE,
                                    freezeAvailable = globalFreezeAvailability == MethodPolicy.Availability.AVAILABLE,
                                    group = "managed",
                                )
                            }
                            itemsIndexed(inListApps, key = { _, app -> "managed_${app.packageName}" }) { index, app ->
                                DraftAppRow(app, groupedItemShape(index, inListApps.size, columns))
                            }
                        }

                        if (otherApps.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                ManageGroupHeader(
                                    title = stringResource(R.string.other_apps),
                                    count = otherApps.size,
                                    methodLabel = null,
                                    showLegend = inListApps.isEmpty(),
                                    columns = columns,
                                    stashAvailable = stashAvailability == StashAvailability.AVAILABLE,
                                    freezeAvailable = globalFreezeAvailability == MethodPolicy.Availability.AVAILABLE,
                                    group = "other",
                                )
                            }
                            itemsIndexed(otherApps, key = { _, app -> "other_${app.packageName}" }) { index, app ->
                                DraftAppRow(app, groupedItemShape(index, otherApps.size, columns))
                            }
                        }
                    }
                }
            }
        }
    }

    when (dialog) {
        ManageDialog.SAVE -> {
            val clearNames = remember(state.missingEntries, changes) {
                ManageDraft.resolveClearMissingDisplayNames(state.missingEntries, changes)
            }
            val labelsByPkg = remember(state.apps) {
                state.apps.associate { it.packageName to it.app.label }
            }
            val refreezeNames = remember(state.managed, labelsByPkg, changes) {
                ManageDraft.resolveExplicitRefreezeDisplayNames(state.managed, labelsByPkg, changes)
            }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.save_confirm_title, changes.size)) },
                text = {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(stringResource(R.string.save_dock_warning), style = MaterialTheme.typography.bodySmall)
                        if (refreezeNames.isNotEmpty()) {
                            Text(
                                pluralStringResource(R.plurals.save_group_refreeze_external, refreezeNames.size, refreezeNames.size),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            refreezeNames.forEach { displayName ->
                                Text(
                                    "• $displayName",
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        if (clearNames.isNotEmpty()) {
                            Text(
                                pluralStringResource(R.plurals.save_group_clear_missing, clearNames.size, clearNames.size),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            clearNames.forEach { displayName ->
                                Text(
                                    "• $displayName",
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { dialog = null; onSaveChanges(changes, false) },
                        enabled = canEdit,
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.save_return_edit)) }
                },
            )
        }
        ManageDialog.RESTORE -> {
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.remove_all_list)) },
                text = {
                    Text(
                        if (state.unconfirmed) stringResource(R.string.dialog_restore_unconfirmed_message, state.hidden.size)
                        else stringResource(R.string.dialog_restore_message, state.managed.size),
                    )
                },
                confirmButton = {
                    Button(onClick = { dialog = null; onRemoveAll() }) {
                        Text(stringResource(R.string.dialog_confirm))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.dialog_cancel)) }
                },
            )
        }
        ManageDialog.DISCARD, ManageDialog.DISCARD_AND_BACK -> {
            val exitAfter = dialog == ManageDialog.DISCARD_AND_BACK
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.discard_title)) },
                confirmButton = {
                    Button(onClick = {
                        dialog = null
                        discard()
                        if (exitAfter) close()
                    }) { Text(stringResource(R.string.discard)) }
                },
                dismissButton = {
                    TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.continue_editing)) }
                },
            )
        }
        ManageDialog.BATCH_RESULT -> {
            val summary = batchResultSummary
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.batch_result_title)) },
                text = {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        summary?.items?.forEach { item ->
                            val statusText = when (item.status) {
                                BatchItemStatus.SUCCESS -> stringResource(R.string.batch_item_success)
                                BatchItemStatus.FAILED -> stringResource(R.string.batch_item_failed)
                                BatchItemStatus.UNCONFIRMED_NOT_EXECUTED -> stringResource(R.string.batch_item_not_executed)
                                BatchItemStatus.UNCONFIRMED_ISSUED -> stringResource(R.string.batch_item_unconfirmed)
                                BatchItemStatus.KEPT_REINSTALLED_OR_AMBIGUOUS -> stringResource(R.string.batch_item_kept)
                            }
                            val statusColor = when (item.status) {
                                BatchItemStatus.SUCCESS -> MaterialTheme.colorScheme.primary
                                BatchItemStatus.FAILED -> MaterialTheme.colorScheme.error
                                BatchItemStatus.UNCONFIRMED_NOT_EXECUTED,
                                BatchItemStatus.UNCONFIRMED_ISSUED,
                                BatchItemStatus.KEPT_REINSTALLED_OR_AMBIGUOUS -> MaterialTheme.colorScheme.tertiary
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    item.displayName,
                                    Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    statusText,
                                    color = statusColor,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = { dialog = null; onReload() }) {
                        Text(stringResource(R.string.reload))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { dialog = null }) {
                        Text(stringResource(R.string.close))
                    }
                },
            )
        }
        null -> Unit
    }
}

@Composable
private fun ManageFilters(
    query: String,
    onQueryChange: (String) -> Unit,
    type: AppType,
    onTypeChange: (AppType) -> Unit,
    onSearchFocus: (Boolean) -> Unit,
    onDismissSearch: () -> Unit,
    wide: Boolean,
    modifier: Modifier,
) {
    val search: @Composable (Modifier) -> Unit = { fieldModifier ->
        HeliumSearch(
            query, onQueryChange, stringResource(R.string.search_hint), 48.dp,
            fieldModifier.onFocusChanged { onSearchFocus(it.hasFocus) }.testTag("manage_search"),
            onDismissSearch = onDismissSearch,
        )
    }
    val segments: @Composable (Modifier) -> Unit = { segmentModifier ->
        SingleChoiceSegmentedButtonRow(segmentModifier.height(40.dp)) {
            val types = listOf(
                AppType.USER to R.string.type_user_apps,
                AppType.SYSTEM to R.string.type_system_apps,
                AppType.MODULE to R.string.type_modules,
            )
            types.forEachIndexed { index, (appType, resource) ->
                SegmentedButton(
                    selected = type == appType,
                    onClick = { onTypeChange(appType) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = types.size),
                ) {
                    Text(stringResource(resource), maxLines = 1)
                }
            }
        }
    }
    if (wide) {
        Row(
            modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            search(Modifier.weight(2f))
            if (query.isBlank()) segments(Modifier.weight(1f))
        }
    } else {
        Column(modifier.padding(horizontal = 16.dp)) {
            search(Modifier.fillMaxWidth().padding(vertical = 4.dp))
            if (query.isBlank()) {
                segments(Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

@Composable
private fun ManageGroupHeader(
    title: String,
    count: Int,
    methodLabel: String?,
    showLegend: Boolean,
    columns: Int,
    stashAvailable: Boolean,
    freezeAvailable: Boolean,
    group: String,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(40.dp).testTag("manage_group_header_$group"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        repeat(if (showLegend) columns else 1) { index ->
            Row(
                Modifier.weight(1f).fillMaxHeight().padding(start = 4.dp, end = ManageRowMetrics.EndPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (index == 0) {
                    val label = buildAnnotatedString {
                        withStyle(SpanStyle(color = if (group == "managed") colors.primary else colors.onSurfaceVariant)) {
                            append("$title · $count")
                        }
                        if (methodLabel != null) {
                            append("  ")
                            withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append(methodLabel) }
                        }
                    }
                    Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall)
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (showLegend) {
                    ManageLegend(Symbol.EyeOff, stringResource(R.string.chip_stash), stashAvailable)
                    ManageLegend(Symbol.Snowflake, stringResource(R.string.chip_freeze), freezeAvailable)
                }
            }
        }
    }
}

@Composable
private fun ManageLegend(icon: ImageVector, label: String, available: Boolean) {
    val iconSize = 12.dp
    val gap = 1.dp
    val style = MaterialTheme.typography.labelSmall
    val measuredWidth = rememberTextMeasurer().measure(label, style, maxLines = 1, softWrap = false).size.width
    val availableWidth = with(LocalDensity.current) { (ManageRowMetrics.ToggleSlot - iconSize - gap).toPx() }
    // Reserve one pixel for text layout rounding without allowing adjacent legends to overlap.
    val scale = ((availableWidth - 1f) / measuredWidth.coerceAtLeast(1)).coerceAtMost(1f)
    Row(
        Modifier.width(ManageRowMetrics.ToggleSlot).alpha(if (available) 1f else 0.38f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
    ) {
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        Icon(icon, null, Modifier.size(iconSize), tint = color)
        Text(
            label, maxLines = 1, softWrap = false,
            style = style.copy(fontSize = style.fontSize * scale, letterSpacing = style.letterSpacing * scale),
            color = color,
        )
    }
}

@Composable
private fun ManageGlobalBlockedBanner(reasons: List<Int>, onSettings: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("manage_global_blocked"),
        shape = RoundedCornerShape(16.dp),
        color = colors.tertiaryContainer,
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Symbol.Alert, null, Modifier.size(16.dp), tint = colors.onTertiaryContainer)
            Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (reason in reasons) {
                    Text(stringResource(reason), style = MaterialTheme.typography.bodySmall,
                        color = colors.onTertiaryContainer)
                }
            }
            TextButton(onClick = onSettings) {
                Text(stringResource(R.string.zone_go_settings))
            }
        }
    }
}

@Composable
private fun ManageSearchEmpty(query: String, refreshing: Boolean, reload: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().testTag("manage_search_empty").padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(stringResource(R.string.manage_search_empty, query), style = MaterialTheme.typography.titleSmall)
        for (hint in listOf(
            R.string.manage_search_empty_permission,
            R.string.manage_search_empty_hma,
            R.string.manage_search_empty_reload_hint,
        )) {
            Text(
                "• ${stringResource(hint)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = reload, enabled = !refreshing) {
            Text(stringResource(R.string.manage_reload_apps))
        }
    }
}

@Composable
private fun ManageAppRow(
    app: AppEntry,
    actions: RowActions,
    freezeMethod: FreezeMethod?,
    shape: RoundedCornerShape,
    inManagedGroup: Boolean,
    draftMark: Int?,
    isExternallyThawed: Boolean,
    markedForRefreeze: Boolean,
    refreezeAvailability: RefreezeAvailability,
    onToggleRefreeze: () -> Unit,
    isProtectedHard: Boolean,
    enabled: Boolean,
    onTapRow: () -> Unit,
    onToggleStash: () -> Unit,
    onToggleFreeze: () -> Unit,
) {
    val inDraft = actions.stashOn || actions.freezeOn
    val showExternal = isExternallyThawed && actions.freezeOn
    val name = app.app.label
    val colors = MaterialTheme.colorScheme
    val rowState = stringResource(if (inDraft) R.string.manage_row_state_in else R.string.manage_row_state_out)
    val secondLine = when {
        isProtectedHard -> stringResource(R.string.app_settings_protected)
        showExternal -> stringResource(
            if (markedForRefreeze) R.string.badge_will_refreeze else R.string.badge_externally_thawed,
        )
        else -> app.packageName
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("manage_row_${app.packageName}"),
        shape = shape,
        color = if (inManagedGroup) colors.secondaryContainer.copy(alpha = 0.45f) else colors.surfaceContainerLow,
    ) {
        Column(Modifier.draftEdge(draftMark != null, colors.primary)) {
            Row(
                Modifier.fillMaxWidth().padding(end = ManageRowMetrics.EndPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).heightIn(min = ManageRowMetrics.RowMinHeight)
                        .toggleable(
                            value = inDraft,
                            enabled = enabled && !isProtectedHard,
                            role = Role.Checkbox,
                            onValueChange = { onTapRow() },
                        )
                        .semantics { stateDescription = rowState }
                        .padding(start = ManageRowMetrics.StartPadding, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ManageRowMetrics.IconGap),
                ) {
                    AppIcon(app, Modifier.size(ManageRowMetrics.IconSize).alpha(if (isProtectedHard) 0.5f else 1f))
                    Column(Modifier.weight(1f)) {
                        Text(
                            name, Modifier.alpha(if (isProtectedHard) 0.5f else 1f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        val stateIcon = when {
                            isProtectedHard -> Symbol.Lock
                            showExternal -> Symbol.SyncProblem
                            else -> null
                        }
                        ManageRowSubtitle(
                            text = secondLine,
                            mark = draftMark.takeUnless { markedForRefreeze && showExternal && !isProtectedHard },
                            icon = stateIcon,
                            color = if (showExternal && !isProtectedHard) colors.tertiary else colors.onSurfaceVariant,
                        )
                    }
                }
                ManageIconToggle(
                    actions.stashOn, actions.stashEnabled, Symbol.EyeOff,
                    stringResource(R.string.chip_stash), name, "manage_stash_${app.packageName}", onToggleStash,
                )
                val freezeLabel = stringResource(R.string.chip_freeze)
                val freezeTooltip = if (freezeMethod == null) freezeLabel else {
                    stringResource(R.string.chip_freeze_with_method, freezeMethodLabel(freezeMethod))
                }
                ManageIconToggle(
                    actions.freezeOn, actions.freezeEnabled, Symbol.Snowflake,
                    freezeLabel, name, "manage_freeze_${app.packageName}", onToggleFreeze, freezeTooltip,
                )
            }
            if (showExternal) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = ManageRowMetrics.ToggleSlot)
                        .padding(start = ManageRowMetrics.ContentStart, end = ManageRowMetrics.EndPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onToggleRefreeze,
                        enabled = enabled && (markedForRefreeze || refreezeAvailability == RefreezeAvailability.AVAILABLE),
                        modifier = Modifier.testTag("manage_refreeze_${app.packageName}")
                            .minimumInteractiveComponentSize().heightIn(min = ButtonDefaults.ExtraSmallContainerHeight),
                        contentPadding = ButtonDefaults.ExtraSmallContentPadding,
                    ) {
                        Text(
                            stringResource(if (markedForRefreeze) R.string.action_undo_refreeze else R.string.action_refreeze),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    val reason = when (refreezeAvailability) {
                        RefreezeAvailability.NO_METHOD -> R.string.refreeze_no_method
                        RefreezeAvailability.NO_CHANNEL -> R.string.refreeze_no_channel
                        RefreezeAvailability.METHOD_UNSUPPORTED -> R.string.refreeze_method_unsupported
                        RefreezeAvailability.AVAILABLE -> null
                    }
                    if (reason != null) {
                        Text(
                            stringResource(reason), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ManageRowSubtitle(text: String, mark: Int?, icon: ImageVector?, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (mark != null) {
            Text(
                "${stringResource(mark)} · ",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        }
        if (icon != null) {
            Icon(icon, null, Modifier.size(14.dp), tint = color)
            Spacer(Modifier.width(4.dp))
        }
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

private fun Modifier.draftEdge(marked: Boolean, color: Color): Modifier = if (!marked) this else drawWithContent {
    drawContent()
    val width = 3.dp.toPx()
    val x = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width
    drawRect(color, topLeft = Offset(x, 0f), size = Size(width, size.height))
}

@Composable
private fun ManageIconToggle(
    checked: Boolean,
    enabled: Boolean,
    icon: ImageVector,
    label: String,
    appName: String,
    tag: String,
    onClick: () -> Unit,
    tooltip: String = label,
) {
    val colors = MaterialTheme.colorScheme
    val corner by animateDpAsState(if (checked) 12.dp else 20.dp, label = "manage toggle shape")
    val shape = RoundedCornerShape(corner)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(tooltip) } },
        state = rememberTooltipState(),
    ) {
        Box(
            Modifier.size(ManageRowMetrics.ToggleSlot).testTag(tag)
                .clip(CircleShape)
                .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = { onClick() })
                .semantics { contentDescription = "$label · $appName" },
            contentAlignment = Alignment.Center,
        ) {
            val container = if (checked) Modifier.background(colors.primary, shape)
                else Modifier.border(1.dp, colors.outlineVariant, shape)
            Box(
                Modifier.size(40.dp).alpha(if (enabled) 1f else 0.38f).then(container),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(20.dp), tint = if (checked) colors.onPrimary else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun MissingAppRow(
    entry: ManagedEntry,
    markedForClear: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    onToggleClear: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("missing_row_${entry.packageName}"),
        shape = shape,
        color = colors.errorContainer,
    ) {
        Row(
            Modifier.draftEdge(markedForClear, colors.primary)
                .heightIn(min = ManageRowMetrics.RowMinHeight)
                .padding(start = ManageRowMetrics.StartPadding, end = ManageRowMetrics.EndPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ManageRowMetrics.IconGap),
        ) {
            Box(
                Modifier.size(ManageRowMetrics.IconSize).background(colors.surfaceContainerHighest, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Symbol.Alert, null, Modifier.size(20.dp), tint = colors.error)
            }
            Column(Modifier.weight(1f)) {
                Text(entry.label ?: entry.packageName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge)
                val subtitle = if (markedForClear) entry.packageName
                    else "${entry.packageName} · ${stringResource(R.string.missing_badge)}"
                ManageRowSubtitle(
                    subtitle,
                    manageRowDraftMark(null, null, markedClear = markedForClear),
                    icon = null, color = colors.onErrorContainer,
                )
            }
            TextButton(onClick = onToggleClear, enabled = enabled) {
                Text(stringResource(if (markedForClear) R.string.missing_undo_clear else R.string.missing_clear))
            }
        }
    }
}

@Composable
private fun ManageBottomBar(
    summary: String,
    enabled: Boolean,
    discard: () -> Unit,
    save: () -> Unit,
) {
    Surface(tonalElevation = 3.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = discard, enabled = enabled) { Text(stringResource(R.string.discard)) }
            Spacer(Modifier.width(8.dp))
            Button(onClick = save, enabled = enabled, modifier = Modifier.testTag("manage_save")) {
                Text(stringResource(R.string.save))
            }
        }
    }
}
