@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hai.helium

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import rikka.shizuku.Shizuku

private enum class AuthStep { CHOOSE, ROOT_CHECK, SHIZUKU_CHECK, DONE }

@Composable
internal fun AuthGuideScreen(
    channel: ChannelStatus,
    onRefreshChannel: () -> Unit,
    onRequestRoot: () -> Unit,
    onRequestShizuku: () -> Unit,
    goBack: () -> Unit,
) {
    var step by rememberSaveable { mutableStateOf(AuthStep.CHOOSE) }
    val context = LocalContext.current

    DisposableEffect(Unit) {
        val listener = Shizuku.OnRequestPermissionResultListener { _, _ ->
            onRefreshChannel()
        }
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
        onDispose {
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
        }
    }

    LaunchedEffect(channel.availability, step) {
        if (step == AuthStep.ROOT_CHECK && channel.rootAvailable) {
            step = AuthStep.DONE
        } else if (step == AuthStep.SHIZUKU_CHECK && channel.shizukuState == ChannelAvailability.READY) {
            step = AuthStep.DONE
        }
    }

    Scaffold(
        modifier = Modifier.testTag("auth_guide_screen"),
        topBar = {
            PageBar(stringResource(R.string.auth_guide_title), back = {
                if (step == AuthStep.CHOOSE) goBack() else step = AuthStep.CHOOSE
            })
        },
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom),
    ) { insets ->
        Column(
            Modifier.padding(insets).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (step) {
                AuthStep.CHOOSE -> {
                    Text(stringResource(R.string.auth_choose_title), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.auth_choose_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ChannelOptionCard(
                        title = stringResource(R.string.auth_option_root),
                        subtitle = stringResource(R.string.auth_option_root_sub),
                        onClick = {
                            step = AuthStep.ROOT_CHECK
                            onRequestRoot()
                        },
                    )
                    ChannelOptionCard(
                        title = stringResource(R.string.auth_option_shizuku),
                        subtitle = stringResource(R.string.auth_option_shizuku_sub),
                        onClick = {
                            step = AuthStep.SHIZUKU_CHECK
                            onRefreshChannel()
                        },
                    )
                }

                AuthStep.ROOT_CHECK -> {
                    if (channel.availability == ChannelAvailability.UNKNOWN_PROBING) {
                        Text(stringResource(R.string.auth_root_waiting), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.auth_root_waiting_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        CircularProgressIndicator(Modifier.padding(top = 8.dp))
                    } else {
                        Text(stringResource(R.string.auth_root_denied_title), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.auth_root_denied_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRequestRoot) { Text(stringResource(R.string.auth_retry)) }
                            OutlinedButton(onClick = { step = AuthStep.SHIZUKU_CHECK; onRefreshChannel() }) {
                                Text(stringResource(R.string.auth_option_shizuku))
                            }
                        }
                    }
                }

                AuthStep.SHIZUKU_CHECK -> {
                    Text(stringResource(R.string.auth_shizuku_title), style = MaterialTheme.typography.headlineSmall)
                    val s = channel.shizukuState
                    val installed = s != ChannelAvailability.SHIZUKU_NOT_INSTALLED
                    val running = s == ChannelAvailability.READY || s == ChannelAvailability.SHIZUKU_NO_PERMISSION
                    val permGranted = s == ChannelAvailability.READY
                    ChecklistRow(stringResource(R.string.auth_shizuku_item_installed), installed)
                    ChecklistRow(stringResource(R.string.auth_shizuku_item_running), running)
                    ChecklistRow(stringResource(R.string.auth_shizuku_item_perm), permGranted)
                    if (s == ChannelAvailability.SHIZUKU_VERSION_TOO_LOW) {
                        Text(stringResource(R.string.channel_status_shizuku_low_version),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (s == ChannelAvailability.SHIZUKU_NO_PERMISSION) {
                            Button(onClick = onRequestShizuku) {
                                Text(stringResource(R.string.auth_shizuku_request))
                            }
                        } else if (installed) {
                            Button(onClick = {
                                val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                if (launch != null) {
                                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    runCatching { context.startActivity(launch) }
                                }
                            }) {
                                Text(stringResource(R.string.auth_shizuku_open))
                            }
                        }
                        FilledTonalButton(onClick = onRefreshChannel) {
                            Text(stringResource(R.string.channel_recheck))
                        }
                    }
                }

                AuthStep.DONE -> {
                    Text(stringResource(R.string.auth_done_title), style = MaterialTheme.typography.headlineSmall)
                    Text(channelStatusLabel(channel), style = MaterialTheme.typography.titleMedium)
                    Text(capabilitiesSummary(channel.capabilities),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = goBack) { Text(stringResource(R.string.auth_done_action)) }
                }
            }
        }
    }
}

@Composable
private fun ChannelOptionCard(title: String, subtitle: String, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Symbol.ArrowForward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ChecklistRow(label: String, ok: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(28.dp).background(
                if (ok) colors.primaryContainer else colors.surfaceContainerHigh, CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            if (ok) Icon(Symbol.Check, null, Modifier.size(16.dp), tint = colors.onPrimaryContainer)
        }
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
