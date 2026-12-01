@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hai.helium

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun StatusSheet(state: HeliumState, self: String, reload: () -> Unit, close: () -> Unit) {
    val framework = state.framework
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = close, modifier = Modifier.testTag("status_sheet")) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            Text(stringResource(R.string.status_title), Modifier.padding(horizontal = 8.dp),
                style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.status_intro), Modifier.padding(start = 8.dp, top = 4.dp, bottom = 16.dp),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            StatusRow(Symbol.LinkOff, stringResource(R.string.status_framework_label),
                if (framework.connected) stringResource(R.string.framework_detail, framework.name, framework.api)
                else stringResource(R.string.value_disconnected), framework.connected)
            StatusRow(Symbol.Apps, stringResource(R.string.status_scope_desktop),
                scopeValue(framework, Config.DEFAULT_TARGET_LAUNCHER),
                framework.scope?.contains(Config.DEFAULT_TARGET_LAUNCHER) == true)
            StatusRow(Symbol.Apps, stringResource(R.string.status_scope_system),
                scopeValue(framework, "system"), framework.scope?.contains("system") == true)
            StatusRow(Symbol.Checklist, stringResource(R.string.status_config_label),
                when {
                    state.unconfirmed -> stringResource(R.string.config_unconfirmed)
                    !framework.connected -> stringResource(R.string.config_local_only)
                    !state.synced -> stringResource(R.string.config_read_failed)
                    state.hidden.isEmpty() -> stringResource(R.string.config_empty)
                    else -> stringResource(R.string.config_synced, state.hidden.size)
                }, state.synced && !state.unconfirmed)
            StatusRow(Symbol.Bolt, stringResource(R.string.status_inject_label),
                when {
                    !framework.connected -> stringResource(R.string.value_unknown)
                    framework.injectedProcesses.isEmpty() -> stringResource(R.string.inject_none)
                    else -> stringResource(R.string.inject_reported, framework.injectedProcesses.joinToString(", "))
                }, framework.injectedProcesses.isNotEmpty())
            if (self in state.hidden) {
                Text(stringResource(R.string.status_self_hidden), Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(16.dp))
            Surface(color = colors.surfaceContainerHighest, shape = RoundedCornerShape(12.dp)) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Symbol.Info, null, Modifier.size(20.dp), tint = colors.primary)
                    Column {
                        Text(stringResource(R.string.status_effect_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.status_effect_body), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            FilledTonalButton(onClick = reload, modifier = Modifier.align(Alignment.End).padding(top = 12.dp)) {
                Icon(Symbol.Refresh, null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.reload))
            }
        }
    }
}

@Composable
private fun scopeValue(framework: FrameworkStatus, name: String): String = when {
    !framework.connected -> stringResource(R.string.value_unknown)
    framework.scope == null -> stringResource(R.string.scope_unreadable)
    name in framework.scope -> stringResource(R.string.scope_granted, name)
    else -> stringResource(R.string.scope_missing, name)
}

@Composable
private fun StatusRow(icon: ImageVector, label: String, value: String, reported: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(38.dp).background(
                if (reported) colors.primaryContainer else colors.tertiaryContainer, CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(20.dp),
                tint = if (reported) colors.onPrimaryContainer else colors.onTertiaryContainer)
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (reported) Icon(Symbol.Check, null, Modifier.size(20.dp), tint = colors.primary)
    }
}
