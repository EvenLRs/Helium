@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hai.helium.action.TransitionPlanner
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.managed.MethodPolicy
import com.hai.helium.managed.ProtectedPackages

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
) {
    var query by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(AppType.USER) }
    var draftOverrides by remember { mutableStateOf<Map<String, AppToggleState?>>(emptyMap()) }
    var clearMissing by rememberSaveable { mutableStateOf<Set<String>>(emptySet()) }
    var explicitRefreeze by rememberSaveable { mutableStateOf<Set<String>>(emptySet()) }
    var editingApp by remember { mutableStateOf<AppEntry?>(null) }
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

    Surface(modifier.fillMaxSize().testTag("manage_screen"), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 840.dp
            val medium = maxWidth >= 600.dp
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
                        val addedCount = changes.count { !it.oldIconHidden && !it.oldFrozen && (it.newIconHidden || it.newFrozen) }
                        val removedCount = changes.count { (it.oldIconHidden || it.oldFrozen) && !it.newIconHidden && !it.newFrozen && !it.isMissing }
                        val clearCount = changes.count { it.clearMissing }
                        val summary = buildList {
                            if (addedCount > 0) add("+${addedCount}")
                            if (removedCount > 0) add("−${removedCount}")
                            if (clearCount > 0) add(stringResource(R.string.changes_summary_clear, clearCount))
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
                    if (state.storeReadOnly) {
                        Surface(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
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
                    if (!state.framework.connected) {
                        Surface(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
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
                    if (state.mismatchCount > 0) {
                        Surface(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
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

                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HeliumSearch(
                            query, { query = it },
                            stringResource(R.string.search_hint), 48.dp,
                            Modifier.weight(1f).testTag("manage_search"),
                        )
                    }

                    if (query.isBlank()) {
                        SingleChoiceSegmentedButtonRow(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            val types = listOf(
                                AppType.USER to R.string.type_user_apps,
                                AppType.SYSTEM to R.string.type_system_apps,
                                AppType.MODULE to R.string.type_modules,
                            )
                            types.forEachIndexed { index, (appType, labelRes) ->
                                SegmentedButton(
                                    selected = type == appType,
                                    onClick = { type = appType },
                                    shape = SegmentedButtonDefaults.itemShape(index = index, count = types.size),
                                ) {
                                    Text(stringResource(labelRes), maxLines = 1)
                                }
                            }
                        }
                    }

                    if (state.saving) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }

                    LazyVerticalGrid(
                        columns = GridCells.Fixed(if (wide) 2 else 1),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // Q-M: 应用已不存在分组（置顶）
                        if (state.missingEntries.isNotEmpty() && query.isBlank()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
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
                            itemsIndexed(state.missingEntries, key = { _, e -> "missing_${e.packageName}" }) { _, entry ->
                                MissingAppRow(
                                    entry = entry,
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
                                Text(
                                    stringResource(R.string.manage_apps_title),
                                    Modifier.padding(vertical = 8.dp),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            itemsIndexed(inListApps, key = { _, a -> "in_${a.packageName}" }) { _, app ->
                                val orig = state.managed[app.packageName]
                                val currentToggle = if (draftOverrides.containsKey(app.packageName)) {
                                    draftOverrides[app.packageName]
                                } else orig?.let { AppToggleState(it.iconHidden, it.frozen) }
                                ManageAppRow(
                                    app = app,
                                    toggle = currentToggle,
                                    freezeMethod = state.freezeMethod,
                                    isExternallyThawed = state.managed[app.packageName]?.applied == AppliedState.EXTERNALLY_THAWED,
                                    markedForRefreeze = app.packageName in explicitRefreeze,
                                    refreezeAvailability = refreezeAvailability,
                                    onToggleRefreeze = {
                                        explicitRefreeze = if (app.packageName in explicitRefreeze) {
                                            explicitRefreeze - app.packageName
                                        } else {
                                            explicitRefreeze + app.packageName
                                        }
                                    },
                                    isProtectedHard = ProtectedPackages.classify(
                                        app.packageName, app.app.type == AppType.SYSTEM, state.protection,
                                    ) == ProtectedPackages.ProtectionLevel.HARD,
                                    enabled = canEdit,
                                    onTapRow = {
                                        val stashAvail = ManageDraft.evaluateStash(state.framework)
                                        val prefill = ManageDraft.computeDefaultPrefill(
                                            pkg = app.packageName,
                                            isSystemApp = app.app.type == AppType.SYSTEM,
                                            lsposedConnected = stashAvail == StashAvailability.AVAILABLE,
                                            defaultIconHidden = state.defaultIconHidden,
                                            defaultFrozenUser = state.defaultFrozenUser,
                                            defaultFrozenSystem = state.defaultFrozenSystem,
                                            globalMethod = state.freezeMethod,
                                            capabilities = state.channel.capabilities,
                                            protection = state.protection,
                                        )
                                        val res = ManageDraft.tapRow(app.packageName, currentToggle, prefill) { next ->
                                            draftOverrides = draftOverrides + (app.packageName to next)
                                        }
                                        if (res == AddDraftResult.REMOVED) {
                                            explicitRefreeze = explicitRefreeze - app.packageName
                                        }
                                        if (res == AddDraftResult.BOTH_OFF_BLOCKED) {
                                            notify(lsposedNeeded)
                                        }
                                    },
                                    onOpenSheet = { editingApp = app },
                                )
                            }
                        }

                        if (otherApps.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Text(
                                    stringResource(R.string.other_apps),
                                    Modifier.padding(vertical = 8.dp),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            itemsIndexed(otherApps, key = { _, a -> "out_${a.packageName}" }) { _, app ->
                                val currentToggle = draftOverrides[app.packageName]
                                ManageAppRow(
                                    app = app,
                                    toggle = currentToggle,
                                    freezeMethod = state.freezeMethod,
                                    isExternallyThawed = state.managed[app.packageName]?.applied == AppliedState.EXTERNALLY_THAWED,
                                    markedForRefreeze = app.packageName in explicitRefreeze,
                                    refreezeAvailability = refreezeAvailability,
                                    onToggleRefreeze = {
                                        explicitRefreeze = if (app.packageName in explicitRefreeze) {
                                            explicitRefreeze - app.packageName
                                        } else {
                                            explicitRefreeze + app.packageName
                                        }
                                    },
                                    isProtectedHard = ProtectedPackages.classify(
                                        app.packageName, app.app.type == AppType.SYSTEM, state.protection,
                                    ) == ProtectedPackages.ProtectionLevel.HARD,
                                    enabled = canEdit,
                                    onTapRow = {
                                        val stashAvail = ManageDraft.evaluateStash(state.framework)
                                        val prefill = ManageDraft.computeDefaultPrefill(
                                            pkg = app.packageName,
                                            isSystemApp = app.app.type == AppType.SYSTEM,
                                            lsposedConnected = stashAvail == StashAvailability.AVAILABLE,
                                            defaultIconHidden = state.defaultIconHidden,
                                            defaultFrozenUser = state.defaultFrozenUser,
                                            defaultFrozenSystem = state.defaultFrozenSystem,
                                            globalMethod = state.freezeMethod,
                                            capabilities = state.channel.capabilities,
                                            protection = state.protection,
                                        )
                                        val res = ManageDraft.tapRow(app.packageName, currentToggle, prefill) { next ->
                                            draftOverrides = draftOverrides + (app.packageName to next)
                                        }
                                        if (res == AddDraftResult.REMOVED) {
                                            explicitRefreeze = explicitRefreeze - app.packageName
                                        }
                                        if (res == AddDraftResult.BOTH_OFF_BLOCKED) {
                                            notify(lsposedNeeded)
                                        }
                                    },
                                    onOpenSheet = { editingApp = app },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    editingApp?.let { app ->
        val orig = state.managed[app.packageName]
        val currentToggle = if (draftOverrides.containsKey(app.packageName)) {
            draftOverrides[app.packageName]
        } else orig?.let { AppToggleState(it.iconHidden, it.frozen) }
        AppSettingsSheet(
            app = app,
            current = currentToggle ?: AppToggleState(false, false),
            state = state,
            onUpdate = { next ->
                val normalized = if (!next.iconHidden && !next.frozen) null else next
                draftOverrides = draftOverrides + (app.packageName to normalized)
                if (!next.frozen) {
                    explicitRefreeze = explicitRefreeze - app.packageName
                }
            },
            onGoSettings = { editingApp = null; onSettings() },
            onDismiss = { editingApp = null },
        )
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
private fun ManageAppRow(
    app: AppEntry,
    toggle: AppToggleState?,
    freezeMethod: com.hai.helium.managed.FreezeMethod?,
    isExternallyThawed: Boolean = false,
    markedForRefreeze: Boolean = false,
    refreezeAvailability: RefreezeAvailability = RefreezeAvailability.AVAILABLE,
    onToggleRefreeze: () -> Unit = {},
    isProtectedHard: Boolean,
    enabled: Boolean,
    onTapRow: () -> Unit,
    onOpenSheet: () -> Unit,
) {
    val inDraft = toggle != null && (toggle.iconHidden || toggle.frozen)
    Surface(
        modifier = Modifier.fillMaxWidth()
            .clickable(enabled = enabled && !isProtectedHard, onClick = onTapRow)
            .testTag("manage_row_${app.packageName}"),
        shape = RoundedCornerShape(16.dp),
        color = if (inDraft) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Checkbox(
                checked = inDraft,
                onCheckedChange = if (enabled && !isProtectedHard) { _ -> onTapRow() } else null,
                enabled = enabled && !isProtectedHard,
            )
            AppIcon(app, Modifier.size(40.dp).alpha(if (isProtectedHard) 0.5f else 1f))
            Column(Modifier.weight(1f)) {
                Text(app.app.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (isProtectedHard) stringResource(R.string.app_settings_protected) else app.packageName,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (inDraft) {
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = toggle!!.iconHidden,
                            onClick = onOpenSheet,
                            label = { Text(stringResource(R.string.chip_stash)) },
                            leadingIcon = { Icon(Symbol.EyeOff, null, Modifier.size(16.dp)) },
                        )
                        val freezeLabel = if (freezeMethod != null) {
                            stringResource(R.string.chip_freeze_with_method, freezeMethodLabel(freezeMethod))
                        } else stringResource(R.string.chip_freeze)
                        FilterChip(
                            selected = toggle.frozen,
                            onClick = onOpenSheet,
                            label = { Text(freezeLabel) },
                            leadingIcon = { Icon(Symbol.Snowflake, null, Modifier.size(16.dp)) },
                        )
                        if (isExternallyThawed) {
                            AssistChip(
                                onClick = onOpenSheet,
                                label = {
                                    Text(
                                        stringResource(
                                            if (markedForRefreeze) R.string.badge_will_refreeze
                                            else R.string.badge_externally_thawed,
                                        ),
                                    )
                                },
                                leadingIcon = { Icon(Symbol.SyncProblem, null, Modifier.size(16.dp)) },
                            )
                        }
                    }
                    if (isExternallyThawed && toggle.frozen) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = onToggleRefreeze,
                                enabled = enabled && (markedForRefreeze || refreezeAvailability == RefreezeAvailability.AVAILABLE),
                                modifier = Modifier.testTag("manage_refreeze_${app.packageName}"),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    stringResource(
                                        if (markedForRefreeze) R.string.action_undo_refreeze
                                        else R.string.action_refreeze,
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            if (refreezeAvailability != RefreezeAvailability.AVAILABLE) {
                                val reasonRes = when (refreezeAvailability) {
                                    RefreezeAvailability.NO_METHOD -> R.string.refreeze_no_method
                                    RefreezeAvailability.NO_CHANNEL -> R.string.refreeze_no_channel
                                    RefreezeAvailability.METHOD_UNSUPPORTED -> R.string.refreeze_method_unsupported
                                    RefreezeAvailability.AVAILABLE -> R.string.refreeze_no_channel
                                }
                                Text(
                                    stringResource(reasonRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MissingAppRow(
    entry: ManagedEntry,
    markedForClear: Boolean,
    enabled: Boolean,
    onToggleClear: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("missing_row_${entry.packageName}"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(40.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Symbol.Alert, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
            }
            Column(Modifier.weight(1f)) {
                Text(entry.label ?: entry.packageName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (markedForClear) stringResource(R.string.missing_will_clear)
                    else "${entry.packageName} · ${stringResource(R.string.missing_badge)}",
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onToggleClear, enabled = enabled) {
                Text(stringResource(if (markedForClear) R.string.missing_undo_clear else R.string.missing_clear))
            }
        }
    }
}

@Composable
private fun AppSettingsSheet(
    app: AppEntry,
    current: AppToggleState,
    state: HeliumState,
    onUpdate: (AppToggleState) -> Unit,
    onGoSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isSystem = app.app.type == AppType.SYSTEM
    val level = ProtectedPackages.classify(app.packageName, isSystem, state.protection)
    val freezeAvail = MethodPolicy.evaluateForApp(
        state.freezeMethod, state.channel.capabilities, level, state.protection.queryFailed,
    )
    val freezeEnabled = freezeAvail == MethodPolicy.Availability.AVAILABLE || current.frozen
    val stashAvail = ManageDraft.evaluateStash(state.framework)
    val stashEnabled = stashAvail == StashAvailability.AVAILABLE || current.iconHidden

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon(app, Modifier.size(40.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.app.label, style = MaterialTheme.typography.titleMedium)
                    Text(app.packageName, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val stashSub = when (stashAvail) {
                StashAvailability.AVAILABLE -> stringResource(R.string.app_settings_stash_sub)
                StashAvailability.DISCONNECTED -> stringResource(R.string.app_settings_lsposed_needed)
                StashAvailability.SCOPE_MISSING -> stringResource(R.string.app_settings_stash_scope_missing)
                StashAvailability.NOT_INJECTED -> stringResource(R.string.app_settings_stash_not_injected)
            }
            PreferenceRow(
                title = stringResource(R.string.chip_stash),
                subtitle = stashSub,
                icon = Symbol.EyeOff,
                checked = current.iconHidden,
                enabled = stashEnabled,
                first = true,
                tag = "sheet_stash",
                change = { onUpdate(current.copy(iconHidden = it)) },
            )
            val freezeSub = when (freezeAvail) {
                MethodPolicy.Availability.AVAILABLE ->
                    stringResource(R.string.app_settings_freeze_sub, freezeMethodLabel(state.freezeMethod))
                MethodPolicy.Availability.NO_GLOBAL_METHOD ->
                    stringResource(R.string.app_settings_freeze_unselected)
                MethodPolicy.Availability.HARD_PROTECTED ->
                    stringResource(R.string.app_settings_protected)
                MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL ->
                    stringResource(R.string.channel_cap_adb_note)
                else -> stringResource(R.string.fab_no_channel_body)
            }
            PreferenceRow(
                title = stringResource(R.string.chip_freeze),
                subtitle = freezeSub,
                icon = Symbol.Snowflake,
                checked = current.frozen,
                enabled = freezeEnabled,
                first = false,
                tag = "sheet_freeze",
                change = { onUpdate(current.copy(frozen = it)) },
            )
            if (isSystem) {
                Text(stringResource(R.string.app_settings_system_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (freezeAvail == MethodPolicy.Availability.NO_GLOBAL_METHOD ||
                freezeAvail == MethodPolicy.Availability.UNSUPPORTED_BY_CHANNEL
            ) {
                TextButton(onClick = onGoSettings) {
                    Text(stringResource(R.string.zone_go_settings))
                }
            }
            Text(stringResource(R.string.app_settings_both_off_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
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
