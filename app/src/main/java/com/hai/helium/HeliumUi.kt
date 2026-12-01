@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.hai.helium

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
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
import androidx.core.graphics.drawable.toBitmap
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.launch

internal const val HomeRoute = "home"
internal const val ManageRoute = "manage"
internal const val SettingsRoute = "settings"

private enum class Overlay { STATUS, STEPS, ABOUT }

internal data class LiftOff(val added: Set<String>, val removed: List<AppEntry>, val oldCount: Int)

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun HeliumApp(
    model: HeliumModel,
    simulation: UiSimulation,
    launchApp: (AppEntry) -> String?,
) {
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
    val reload = { model.refresh(application, simulation, enumerate = true) }

    HeliumTheme(dark) {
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
                            modifier = modifier,
                            onSteps = { overlay = Overlay.STEPS },
                            close = { nav.popBackStack() },
                            notify = notify,
                            outcome = outcome,
                            onOutcomeHandled = { completed ->
                                model.consumeOutcome(completed)
                                if (completed.result.isApplied && !completed.restoration) {
                                    liftOff = completed.liftOff
                                    nav.popBackStack()
                                    notify(saved)
                                }
                            },
                            onSave = { target, restore ->
                                model.save(application, simulation, target, restore)
                            },
                        )
                    }
                    composable(SettingsRoute) {
                        AppearanceScreen(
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
                    }
                }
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
) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = change,
        modifier = modifier,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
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
                    IconButton(onClick = { change("") }) {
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
    val size = if (Build.VERSION.SDK_INT >= 31) 144 else 112
    val bitmap = remember(entry.icon, size) {
        runCatching {
            entry.icon?.constantState?.newDrawable()?.mutate()
                ?.toBitmap(size, size, Bitmap.Config.ARGB_8888)?.asImageBitmap()
        }.getOrNull()
    }
    if (bitmap != null) Image(bitmap, null, modifier)
    else Icon(Symbol.Apps, null, modifier, tint = MaterialTheme.colorScheme.primary)
}

@Composable
private fun AppearanceScreen(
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
    val ArrowForward = symbol("Forward", "M4 11h12.17l-5.59-5.59L12 4l8 8-8 8-1.42-1.41L16.17 13H4z", autoMirror = true)
    val Checklist = symbol("Checklist", "M3 6l1.4-1.4L6 6.2l3.6-3.6L11 4 6 9zm0 10 1.4-1.4L6 16.2l3.6-3.6L11 14l-5 5zm10-8h8v2h-8zm0 9h8v2h-8z")
    val LinkOff = symbol("Disconnected", "M3 2 2 3l5 5H7a5 5 0 1 0 0 10h4v-2H7a3 3 0 0 1 0-6h2l2 2H8v2h5l7 7 1-1zM13 8v2h4a3 3 0 0 1 2 5l1.4 1.4A5 5 0 0 0 17 8z")
}

private fun symbol(name: String, commands: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror)
        .addPath(
            pathData = PathParser().parsePathString(commands).toNodes(),
            fill = SolidColor(androidx.compose.ui.graphics.Color.Black),
            pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
        ).build()
