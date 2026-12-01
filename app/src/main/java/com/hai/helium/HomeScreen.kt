@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.animation.*
import androidx.compose.animation.AnimatedVisibility as VisibilityTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private enum class HomeAlert { UNCONFIRMED, DISCONNECTED, READ_FAILURE, SCOPE, INJECTION }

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
    onStatus: () -> Unit,
    onSteps: () -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val orderedApps = rememberAppOrder(state.apps)
    val allHidden = remember(orderedApps, state.hidden, self) {
        orderedApps.filter { it.packageName in state.hidden && it.packageName != self }
    }
    val visible = remember(orderedApps, allHidden, query, liftOff) {
        val hiddenByPackage = (allHidden + liftOff?.removed.orEmpty()).associateBy { it.packageName }
        orderedApps.filter {
            it.packageName in hiddenByPackage && it.app.searchKey().contains(query.trim(), ignoreCase = true)
        }
    }
    val alert = when {
        state.loading -> null
        state.unconfirmed -> HomeAlert.UNCONFIRMED
        !state.framework.connected -> HomeAlert.DISCONNECTED
        !state.synced -> HomeAlert.READ_FAILURE
        state.framework.missingScopeCount > 0 -> HomeAlert.SCOPE
        state.framework.injectedProcesses.isEmpty() -> HomeAlert.INJECTION
        else -> null
    }
    val reducedMotion = coroutineMotionDisabled()
    var settled by remember(liftOff) { mutableStateOf(emptySet<String>()) }
    val performLiftOff = liftOff != null && liftOff.added.isNotEmpty() && !reducedMotion
    val displayedCount = if (performLiftOff) {
        (liftOff.oldCount + settled.size).coerceAtMost(allHidden.size)
    } else allHidden.size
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
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = margin, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeliumSearch(query, { query = it }, stringResource(R.string.search_hidden), 56.dp,
                    Modifier.weight(1f).testTag("search_hidden"))
                HeliumMenu { dismiss ->
                    HomeMenuItem(R.string.status_title, Symbol.RuntimeStatus) { dismiss(); onStatus() }
                    HomeMenuItem(R.string.reload, Symbol.Refresh) { dismiss(); reload() }
                    HomeMenuItem(R.string.settings, Symbol.Settings) { dismiss(); onSettings() }
                    HomeMenuItem(R.string.about, Symbol.Info) { dismiss(); onAbout() }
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
                        HomeAlertSlot(alert, state.framework, { manage(false) }, reload, onSteps)
                    }
                    when {
                        state.loading -> item {
                            Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) {
                                val loadingLabel = stringResource(R.string.list_loading)
                                LoadingIndicator(Modifier.semantics { contentDescription = loadingLabel })
                            }
                        }
                        allHidden.isEmpty() && liftOff?.removed.isNullOrEmpty() ->
                            item { HomeEmpty { manage(false) } }
                        visible.isEmpty() -> item {
                            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.home_no_results), textAlign = TextAlign.Center)
                                TextButton(onClick = { manage(false) }) { Text(stringResource(R.string.manage_title)) }
                            }
                        }
                        else -> {
                            item {
                                GridHeader(displayedCount, performLiftOff, state.unconfirmed, !state.synced)
                            }
                            val rows = visible.chunked(columns)
                            items(rows, key = { it.first().packageName }) { row ->
                                val last = row === rows.last()
                                val shape = if (last) RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)
                                    else RoundedCornerShape(0.dp)
                                Row(
                                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, shape)
                                        .padding(bottom = if (last) 18.dp else 14.dp),
                                ) {
                                    row.forEach { entry ->
                                        key(entry.packageName) {
                                            Box(Modifier.weight(1f)) {
                                                GridApp(
                                                    entry,
                                                    newIndex = addedOrder[entry.packageName],
                                                    departing = entry.packageName !in state.hidden,
                                                    showTwoLines = fontScale >= 1.5f,
                                                    reduceMotion = reducedMotion,
                                                    onSettled = { settled = settled + entry.packageName },
                                                    open = { open(entry) },
                                                )
                                            }
                                        }
                                    }
                                    if (row.size < columns) Spacer(Modifier.weight((columns - row.size).toFloat()))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (allHidden.isNotEmpty()) {
            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                ManageFab(onClick = { manage(true) }, modifier = modifier)
            }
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
    framework: FrameworkStatus,
    manage: () -> Unit,
    reload: () -> Unit,
    steps: () -> Unit,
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
        displayedAlert?.let { HomeAlertCard(it, alert == null, framework, manage, reload, steps) }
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
private fun GridHeader(count: Int, highlight: Boolean, unconfirmed: Boolean, local: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainerLow, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.home_group), style = MaterialTheme.typography.titleMediumEmphasized)
        Spacer(Modifier.width(8.dp))
        val countText = java.text.NumberFormat.getIntegerInstance().format(count.toLong())
        Row(Modifier.semantics { contentDescription = countText }.clip(RoundedCornerShape(0.dp))) {
            countText.forEachIndexed { index, digit ->
                key(index) {
                    AnimatedContent(
                        targetState = digit,
                        transitionSpec = {
                            if (highlight) {
                                slideInVertically(expressiveMotion.defaultSpatialSpec()) { it } togetherWith
                                    slideOutVertically(expressiveMotion.defaultSpatialSpec()) { -it }
                            } else EnterTransition.None togetherWith ExitTransition.None
                        },
                        label = "Hidden count digit",
                    ) {
                        Text("$it", color = if (highlight) colors.primary else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = RobotoFlex))
                    }
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        if (unconfirmed || local) {
            Text(
                stringResource(if (unconfirmed) R.string.home_last_confirmed else R.string.home_local),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.home_tap), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun GridApp(
    entry: AppEntry,
    newIndex: Int?,
    departing: Boolean,
    showTwoLines: Boolean,
    reduceMotion: Boolean,
    onSettled: () -> Unit,
    open: () -> Unit,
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
    val canOpen = !departing && (newIndex == null || reduceMotion || travel.value == 0f)
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag("open_${entry.packageName}")
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                if (canOpen) onClick { open(); true } else disabled()
            }
            .combinedClickable(
                enabled = canOpen,
                role = Role.Button,
                // Consume a long press so its release does not launch the app.
                onLongClick = {},
                hapticFeedbackEnabled = false,
                onClick = open,
            )
            .graphicsLayer { alpha = opacity.value },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(56.dp).onGloballyPositioned { destination = it.positionInRoot().y }
                .graphicsLayer {
                    translationY = (windowHeight - destination) * travel.value
                    alpha = if (drawing) 1f else 0f
                },
        ) {
            val color = MaterialTheme.colorScheme.tertiary
            if (morph.value < 1f) {
                val morphFraction = morph.value.coerceIn(0f, 1f)
                val ballShape = iconMorph?.let { morphShape(it, morphFraction) }
                    ?: RoundedCornerShape((28 * (1f - morphFraction)).dp)
                Box(Modifier.matchParentSize().graphicsLayer { alpha = 1f - morph.value.coerceIn(0f, 1f) }) {
                    Box(Modifier.matchParentSize().background(color, ballShape))
                    androidx.compose.foundation.Canvas(Modifier.matchParentSize()) {
                        val center = size.width / 2
                        drawLine(color, Offset(center, size.height * .9f), Offset(center - 3, size.height + 10), 2.dp.toPx())
                    }
                }
                AppIcon(entry, Modifier.matchParentSize().clip(ballShape).graphicsLayer { alpha = morph.value.coerceIn(0f, 1f) })
            } else {
                AppIcon(entry, Modifier.matchParentSize())
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            entry.app.label,
            Modifier.padding(horizontal = 2.dp).graphicsLayer { alpha = morph.value.coerceIn(0f, 1f) }
                .clearAndSetSemantics { },
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
            maxLines = if (showTwoLines) 2 else 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun iconMaskMorph(entry: AppEntry): Morph? = runCatching {
    val icon = entry.icon?.constantState?.newDrawable() as? AdaptiveIconDrawable
        ?: return null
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
private fun ManageFab(onClick: () -> Unit, modifier: Modifier) {
    val tooltipState = rememberTooltipState()
    val scope = rememberCoroutineScope()
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val radius by animateDpAsState(
        if (pressed) 12.dp else 16.dp, expressiveMotion.fastSpatialSpec(), label = "Manage button corner",
    )
    val label = stringResource(R.string.manage_title)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = tooltipState,
    ) {
        FloatingActionButton(
            onClick = onClick, interactionSource = interactions,
            shape = RoundedCornerShape(radius),
            modifier = modifier.size(56.dp).testTag("manage_fab")
                .onFocusChanged {
                    if (it.isFocused) scope.launch { tooltipState.show() }
                    else tooltipState.dismiss()
                },
        ) {
            Icon(Symbol.Edit, label, Modifier.size(24.dp))
        }
    }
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
    framework: FrameworkStatus,
    manage: () -> Unit,
    reload: () -> Unit,
    steps: () -> Unit,
) {
    val (title, body, action) = when (alert) {
        HomeAlert.UNCONFIRMED -> Triple(R.string.alert_unconfirmed, R.string.alert_unconfirmed_body, R.string.alert_unconfirmed_action)
        HomeAlert.DISCONNECTED -> Triple(R.string.alert_disconnected, R.string.alert_disconnected_body, R.string.see_enable_steps)
        HomeAlert.READ_FAILURE -> Triple(R.string.alert_read_failed, R.string.alert_read_failed_body, R.string.reload)
        HomeAlert.SCOPE -> Triple(R.string.alert_scope, when {
            framework.missingScopeCount == 2 -> R.string.alert_scope_both
            framework.systemMissing -> R.string.alert_scope_system
            else -> R.string.alert_scope_desktop
        }, R.string.see_steps)
        HomeAlert.INJECTION -> Triple(R.string.alert_injection, R.string.alert_injection_body, R.string.see_steps)
    }
    val error = alert == HomeAlert.UNCONFIRMED
    val colors = MaterialTheme.colorScheme
    val glyph = when (alert) {
        HomeAlert.UNCONFIRMED -> Symbol.Help
        HomeAlert.DISCONNECTED -> Symbol.LinkOff
        HomeAlert.READ_FAILURE -> Symbol.Refresh
        HomeAlert.SCOPE -> Symbol.Alert
        HomeAlert.INJECTION -> Symbol.Bolt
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
    val shape = if (badge.value <= 1f) morphShape(incoming, badge.value) else {
        morphShape(critical, badge.value - 1f)
    }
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
                    Text(
                        if (alert == HomeAlert.SCOPE) stringResource(title, framework.missingScopeCount) else stringResource(title),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                    Text(stringResource(body), style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.padding(start = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = when (alert) { HomeAlert.UNCONFIRMED -> manage; HomeAlert.READ_FAILURE -> reload; else -> steps },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (error) colors.error else colors.tertiary,
                        contentColor = if (error) colors.onError else colors.onTertiary,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(if (error) Symbol.ArrowForward else if (alert == HomeAlert.READ_FAILURE) Symbol.Refresh else Symbol.Checklist,
                        null, Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(action))
                }
                if (error) {
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.alert_unconfirmed_followup), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
