@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class ManageDialog { SAVE, RESTORE, DISCARD, DISCARD_AND_BACK }

private val rowMotion = object : MotionScheme by expressiveMotion {
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = expressiveMotion.defaultSpatialSpec()
}

private val checkboxMotion = object : MotionScheme by expressiveMotion {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = expressiveMotion.fastSpatialSpec()
}

@Composable
internal fun ManageScreen(
    state: HeliumState,
    modifier: Modifier,
    onSteps: () -> Unit,
    close: () -> Unit,
    notify: (String) -> Unit,
    outcome: SaveOutcome?,
    onOutcomeHandled: (SaveOutcome) -> Unit,
    onSave: (Set<String>, Boolean) -> Unit,
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(AppType.USER) }
    var added by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var removed by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var originalGroups by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var dialog by rememberSaveable { mutableStateOf<ManageDialog?>(null) }
    val nothingToRestore = stringResource(R.string.toast_nothing_to_restore)
    val restored = stringResource(R.string.toast_restored)
    val failedRestored = stringResource(R.string.save_failed_restored)
    val disconnected = stringResource(R.string.save_disconnected)
    val serviceError = stringResource(R.string.save_service_error)
    val hasEdits = added.isNotEmpty() || removed.isNotEmpty()
    val canEdit = state.framework.connected && !state.loading && !state.saving
    val orderedApps = rememberAppOrder(state.apps)
    val filtered = remember(type, query, orderedApps) {
        if (query.isBlank()) orderedApps.filter { it.app.type == type }
        else orderedApps.filter { it.app.searchKey().contains(query.trim(), ignoreCase = true) }
    }
    val baseGroups = originalGroups ?: state.hidden
    val (hidden, others) = remember(filtered, baseGroups) {
        val base = baseGroups.toSet()
        filtered.partition { it.packageName in base }
    }
    LaunchedEffect(state.loading) {
        if (!state.loading && originalGroups == null) originalGroups = ArrayList(state.hidden)
    }
    val goBack = {
        if (!state.saving) {
            if (hasEdits) dialog = ManageDialog.DISCARD_AND_BACK else close()
        }
    }
    BackHandler(enabled = state.saving || hasEdits, onBack = goBack)

    fun discard() {
        added = arrayListOf()
        removed = arrayListOf()
    }

    fun requestRestore() {
        if (!canEdit) return
        if (RestoreGate.decide(state.hidden.size, state.unconfirmed) == RestoreGate.Decision.NOTHING_TO_RESTORE) {
            notify(nothingToRestore)
        } else dialog = ManageDialog.RESTORE
    }

    fun submit(restore: Boolean) {
        dialog = null
        if (!canEdit) return
        val target = if (restore) emptySet() else state.hidden + (added - state.protected) - (removed - state.protected)
        onSave(target, restore)
    }

    LaunchedEffect(outcome) {
        if (outcome != null) {
            val result = outcome.result
            when (result.status) {
                ConfigStore.SaveStatus.SUCCESS -> if (outcome.restoration) {
                    discard()
                    notify(restored)
                }
                ConfigStore.SaveStatus.FAILED_RESTORED ->
                    notify(failedRestored)
                ConfigStore.SaveStatus.NOT_CONNECTED -> notify(
                    if (result.message?.startsWith("框架未连接") == true) disconnected else serviceError,
                )
                ConfigStore.SaveStatus.UNKNOWN_STATE -> Unit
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
                    PageBar(stringResource(R.string.manage_title), goBack) {
                        HeliumMenu { dismiss ->
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_restore_all)) },
                                onClick = { dismiss(); requestRestore() },
                                enabled = canEdit,
                                modifier = Modifier.testTag("restore_all_menu"),
                            )
                        }
                    }
                },
                bottomBar = {
                    if (hasEdits && state.framework.connected) {
                        DraftToolbar(
                            added.size, removed.size, state.unconfirmed, canEdit, medium,
                            discard = { dialog = ManageDialog.DISCARD },
                            save = { dialog = ManageDialog.SAVE },
                        )
                    }
                },
            ) { inner ->
                val filters = @Composable {
                    HeliumSearch(query, { query = it }, stringResource(R.string.search_hint), 48.dp,
                        Modifier.fillMaxWidth().testTag("search_all_apps"))
                    Spacer(Modifier.height(12.dp))
                    TypeButtons(type, state.apps) {
                        if (type != it) {
                            originalGroups = ArrayList(state.hidden)
                            type = it
                        }
                    }
                }
                Row(
                    Modifier.fillMaxSize().padding(inner).padding(horizontal = if (medium) 24.dp else 16.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (wide) {
                        Column(
                            Modifier.width(360.dp).fillMaxHeight().padding(end = 24.dp)
                                .verticalScroll(rememberScrollState()),
                        ) { filters() }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(if (wide) 2 else 1),
                        modifier = if (wide) Modifier.weight(1f).fillMaxHeight()
                            else Modifier.widthIn(max = 720.dp).fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        contentPadding = PaddingValues(bottom = 12.dp),
                    ) {
                        if (!state.framework.connected && !state.loading) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                ManageBanner(
                                    false, stringResource(R.string.manage_disconnected),
                                    stringResource(R.string.enable_steps_body),
                                    stringResource(R.string.see_enable_steps), onSteps,
                                )
                            }
                        }
                        if (state.unconfirmed) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                ManageBanner(
                                    true, stringResource(R.string.alert_unconfirmed),
                                    stringResource(R.string.manage_unconfirmed_body),
                                    stringResource(R.string.action_restore_all), ::requestRestore, canEdit,
                                )
                            }
                        }
                        if (!wide) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Column(Modifier.padding(bottom = 8.dp)) { filters() }
                            }
                        }
                        if (state.loading) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                                    val loadingLabel = stringResource(R.string.list_loading)
                                    LoadingIndicator(Modifier.semantics { contentDescription = loadingLabel })
                                }
                            }
                        } else if (filtered.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Text(stringResource(if (query.isBlank()) R.string.empty_list else R.string.empty_search),
                                    Modifier.padding(16.dp))
                            }
                        }
                        listOf(R.string.home_group to hidden, R.string.other_apps to others).forEach { (title, group) ->
                            if (group.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) { GroupHeading(title, group.size) }
                                itemsIndexed(group, key = { _, entry -> entry.packageName }) { index, entry ->
                                    val pkg = entry.packageName
                                    val locked = pkg in state.protected
                                    val pending = when (pkg) {
                                        in added -> R.string.pending_hide
                                        in removed -> R.string.pending_show
                                        else -> null
                                    }
                                    val checked = pkg in added || (pkg in state.hidden && pkg !in removed)
                                    val first = if (wide) index < 2 else index == 0
                                    val last = if (wide) index / 2 == group.lastIndex / 2 else index == group.lastIndex
                                    MaterialExpressiveTheme(motionScheme = rowMotion) {
                                        ManageRow(
                                            entry, first, last, checked, canEdit && !locked,
                                            !state.framework.connected, locked, pending,
                                        ) { next ->
                                            if (next == (pkg in state.hidden)) {
                                                added = ArrayList(added - pkg)
                                                removed = ArrayList(removed - pkg)
                                            } else if (next) {
                                                added = ArrayList(added + pkg)
                                                removed = ArrayList(removed - pkg)
                                            } else {
                                                added = ArrayList(added - pkg)
                                                removed = ArrayList(removed + pkg)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    when (dialog) {
        ManageDialog.SAVE -> SaveDialog(
            toHide = orderedApps.filter { it.packageName in added },
            toShow = orderedApps.filter { it.packageName in removed },
            self = context.packageName,
            canSave = canEdit,
            dismiss = { dialog = null },
            save = { submit(false) },
        )
        ManageDialog.RESTORE -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.dialog_restore_title)) },
            text = { Text(stringResource(
                if (state.unconfirmed) R.string.dialog_restore_unconfirmed_message else R.string.dialog_restore_message,
                state.hidden.size,
            )) },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.dialog_cancel)) } },
            confirmButton = {
                TextButton(onClick = { submit(true) }, enabled = canEdit) { Text(stringResource(R.string.dialog_confirm)) }
            },
        )
        ManageDialog.DISCARD, ManageDialog.DISCARD_AND_BACK -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.discard_title)) },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.continue_editing)) } },
            confirmButton = {
                TextButton(onClick = {
                    val navigate = dialog == ManageDialog.DISCARD_AND_BACK
                    dialog = null
                    discard()
                    if (navigate) close()
                }) { Text(stringResource(R.string.discard)) }
            },
        )
        null -> Unit
    }
}

@Composable
private fun TypeButtons(type: AppType, apps: List<AppEntry>, select: (AppType) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val counts = remember(apps) { apps.groupingBy { it.app.type }.eachCount() }
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        AppType.entries.forEachIndexed { index, option ->
            val checked = type == option
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                AppType.entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            val label = stringResource(when (option) {
                AppType.USER -> R.string.type_user_apps
                AppType.SYSTEM -> R.string.type_system_apps
                AppType.MODULE -> R.string.type_modules
            })
            ToggleButton(
                checked, { select(option) },
                modifier = Modifier.weight(1f).testTag("type_${option.name.lowercase()}"),
                shapes = shapes,
                colors = ToggleButtonDefaults.toggleButtonColors(
                    containerColor = colors.surfaceContainerHigh,
                    contentColor = colors.onSurface,
                    checkedContainerColor = colors.primary,
                    checkedContentColor = colors.onPrimary,
                ),
                elevation = null,
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                if (checked) {
                    Icon(Symbol.Check, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(3.dp))
                }
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(4.dp))
                NumberLabel(counts[option] ?: 0)
            }
        }
    }
}

@Composable
private fun NumberLabel(value: Int) {
    Text(java.text.NumberFormat.getIntegerInstance().format(value.toLong()),
        style = MaterialTheme.typography.labelMedium.copy(fontFamily = RobotoFlex))
}

@Composable
private fun GroupHeading(title: Int, count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, top = 14.dp, bottom = 6.dp)
            .semantics { heading() },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
        NumberLabel(count)
    }
}

@Composable
private fun ManageRow(
    entry: AppEntry, first: Boolean, last: Boolean,
    checked: Boolean, enabled: Boolean, dimmed: Boolean, locked: Boolean,
    pending: Int?, toggle: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val label = if (locked) stringResource(R.string.a11y_hide_switch_protected, entry.app.label)
        else stringResource(R.string.app_and_package, entry.app.label, entry.packageName)
    val current = stringResource(if (checked) R.string.state_selected else R.string.state_unselected)
    val narration = if (pending != null) stringResource(R.string.pending_state, current, stringResource(pending))
        else current
    SegmentedListItem(
        checked = checked,
        onCheckedChange = toggle,
        shapes = ListItemDefaults.shapes(
            shape = RoundedCornerShape(
                topStart = if (first) 16.dp else 4.dp, topEnd = if (first) 16.dp else 4.dp,
                bottomStart = if (last) 16.dp else 4.dp, bottomEnd = if (last) 16.dp else 4.dp,
            ),
            selectedShape = RoundedCornerShape(16.dp),
        ),
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .alpha(if (dimmed) .38f else 1f)
            .testTag("toggle_${entry.packageName}").semantics {
                contentDescription = label
                stateDescription = narration
            },
        enabled = enabled,
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { AppIcon(entry, Modifier.size(40.dp)) },
        trailingContent = {
            Box(Modifier.size(40.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                MaterialExpressiveTheme(motionScheme = checkboxMotion) {
                    Checkbox(
                        checked = checked, enabled = enabled, onCheckedChange = null,
                        colors = CheckboxDefaults.colors(checkedColor = colors.primary),
                    )
                }
            }
        },
        supportingContent = {
            if (locked) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Symbol.Lock, null, Modifier.size(16.dp))
                    Text(stringResource(R.string.protected_home), Modifier.clearAndSetSemantics {},
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (pending != null) {
                        Surface(shape = RoundedCornerShape(4.dp), color = colors.tertiaryContainer) {
                            Text(
                                stringResource(pending),
                                Modifier.padding(horizontal = 5.dp, vertical = 1.dp).clearAndSetSemantics {},
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                            )
                        }
                    }
                    Text(entry.packageName, Modifier.weight(1f).clearAndSetSemantics {},
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        colors = ListItemDefaults.segmentedColors(
            containerColor = colors.surfaceContainerLow,
            selectedContainerColor = colors.primaryContainer,
            selectedContentColor = colors.onPrimaryContainer,
            selectedSupportingContentColor = colors.onPrimaryContainer,
            disabledContainerColor = if (checked) colors.primaryContainer else colors.surfaceContainerLow,
            disabledContentColor = if (locked && !dimmed) colors.onSurfaceVariant else colors.onSurface,
            disabledSupportingContentColor = colors.onSurfaceVariant,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(entry.app.label, Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun PreferenceRow(
    title: String, subtitle: String, icon: ImageVector, checked: Boolean,
    enabled: Boolean, first: Boolean, tag: String, change: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    SegmentedListItem(
        checked = checked,
        onCheckedChange = change,
        shapes = ListItemDefaults.shapes(shape = RoundedCornerShape(
            topStart = if (first) 16.dp else 4.dp, topEnd = if (first) 16.dp else 4.dp,
            bottomStart = if (first) 4.dp else 16.dp, bottomEnd = if (first) 4.dp else 16.dp,
        )),
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .alpha(if (enabled) 1f else .38f).testTag(tag).semantics { role = Role.Switch },
        enabled = enabled,
        leadingContent = { Icon(icon, null, tint = colors.primary) },
        trailingContent = {
            Switch(checked, onCheckedChange = null, enabled = enabled,
                thumbContent = if (checked) {
                    { Icon(Symbol.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
                } else null,
                modifier = Modifier.clearAndSetSemantics {})
        },
        supportingContent = { Text(subtitle) },
        colors = ListItemDefaults.segmentedColors(
            containerColor = colors.surfaceContainerLow,
            selectedContainerColor = colors.surfaceContainerLow,
            selectedSupportingContentColor = colors.onSurfaceVariant,
            disabledContainerColor = colors.surfaceContainerLow,
            disabledContentColor = colors.onSurface,
            disabledSupportingContentColor = colors.onSurfaceVariant,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) { Text(title) }
}

@Composable
private fun DraftToolbar(
    hideCount: Int, showCount: Int, retry: Boolean, enabled: Boolean, center: Boolean,
    discard: () -> Unit, save: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag("draft_toolbar")) {
        Box(Modifier.fillMaxWidth().navigationBarsPadding(), contentAlignment = Alignment.Center) {
            Row(
                (if (center) Modifier.widthIn(max = 720.dp) else Modifier).fillMaxWidth()
                    .heightIn(min = 64.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(onClick = discard, enabled = enabled, modifier = Modifier.testTag("discard_draft")) {
                    Text(stringResource(R.string.discard))
                }
                val summary = when {
                    showCount == 0 -> stringResource(R.string.changes_summary_hide, hideCount)
                    hideCount == 0 -> stringResource(R.string.changes_summary_show, showCount)
                    else -> stringResource(R.string.changes_summary, hideCount, showCount)
                }
                Text(summary,
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.copy(fontFamily = RobotoFlex),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Button(onClick = save, enabled = enabled, modifier = Modifier.testTag("save_draft"),
                    contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Icon(if (retry) Symbol.Refresh else Symbol.Save, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (retry) R.string.save_again else R.string.save))
                }
            }
        }
    }
}

@Composable
private fun ManageBanner(
    error: Boolean, title: String, body: String, action: String,
    click: () -> Unit, enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
            .testTag(if (error) "manage_unconfirmed" else "manage_disconnected")
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(20.dp),
        color = if (error) colors.errorContainer else colors.tertiaryContainer,
    ) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(if (error) Symbol.Help else Symbol.LinkOff, null, Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(body, style = MaterialTheme.typography.bodySmall)
                if (error) {
                    OutlinedButton(onClick = click, enabled = enabled,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onErrorContainer)) {
                        Icon(Symbol.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(action)
                    }
                } else {
                    Button(onClick = click, colors = ButtonDefaults.buttonColors(
                        containerColor = colors.tertiary, contentColor = colors.onTertiary,
                    )) { Text(action) }
                }
            }
        }
    }
}

@Composable
private fun SaveDialog(
    toHide: List<AppEntry>, toShow: List<AppEntry>, self: String, canSave: Boolean,
    dismiss: () -> Unit, save: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        modifier = Modifier.testTag("save_confirmation"),
        icon = { Icon(Symbol.Checklist, null, Modifier.size(28.dp)) },
        title = { Text(stringResource(R.string.save_confirm_title, toHide.size + toShow.size)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SaveGroup(R.string.save_group_hide, toHide)
                SaveGroup(R.string.save_group_show, toShow)
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Symbol.Info, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
                        Text(stringResource(R.string.save_dock_warning), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if ((toHide + toShow).any { it.packageName == self }) {
                    Text(stringResource(R.string.save_self_recovery), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.save_return_edit)) } },
        confirmButton = {
            TextButton(onClick = save, enabled = canSave, modifier = Modifier.testTag("confirm_save")) {
                Text(stringResource(R.string.save))
            }
        },
    )
}

@Composable
private fun SaveGroup(title: Int, entries: List<AppEntry>) {
    if (entries.isEmpty()) return
    Text(stringResource(title, entries.size), style = MaterialTheme.typography.labelLarge,
        color = if (title == R.string.save_group_hide) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.forEach { entry ->
            Column(Modifier.width(68.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AppIcon(entry, Modifier.size(42.dp))
                Spacer(Modifier.height(4.dp))
                Text(entry.app.label, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
