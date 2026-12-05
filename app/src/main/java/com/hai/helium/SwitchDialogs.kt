@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hai.helium

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.hai.helium.action.SwitchFreezeMethod
import com.hai.helium.managed.ManagedStore

@Composable
internal fun SwitchConfirmDialog(
    plan: SwitchFreezeMethod.Plan,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val targetLabel = freezeMethodLabel(plan.toMethod)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.switch_confirm_title, targetLabel)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.switch_confirm_body, plan.affected.size, targetLabel))
                plan.affected.forEach { e ->
                    Text("• ${e.label ?: e.packageName} (${e.packageName})",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (plan.skippedThawedCount > 0) {
                    Text(stringResource(R.string.switch_confirm_thawed_note, plan.skippedThawedCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (plan.skippedMissingCount > 0) {
                    Text(stringResource(R.string.switch_confirm_missing_note, plan.skippedMissingCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(stringResource(R.string.switch_confirm_flash_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary)
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text(stringResource(R.string.switch_confirm_action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
        },
    )
}

@Composable
internal fun SwitchProgressDialog() {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.switch_progress_title)) },
        text = {
            Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        },
        confirmButton = {},
    )
}

@Composable
internal fun FailureAskDialog(
    job: ManagedStore.SwitchJobRecord,
    onDecision: (SwitchFreezeMethod.FailureDecision) -> Unit,
) {
    var noMoreAsking by remember(job.decisionId) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.switch_ask_title, job.awaitingPkg ?: "")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.switch_ask_body, job.awaitingReason ?: "UNKNOWN"),
                    style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = noMoreAsking, onCheckedChange = { noMoreAsking = it })
                    Text(stringResource(R.string.switch_ask_no_more),
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = {
                        onDecision(
                            if (noMoreAsking) SwitchFreezeMethod.FailureDecision.CONTINUE_NO_MORE_ASKING
                            else SwitchFreezeMethod.FailureDecision.CONTINUE,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.switch_ask_continue))
                }
                FilledTonalButton(
                    onClick = { onDecision(SwitchFreezeMethod.FailureDecision.STOP_KEEP_NEW) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.switch_ask_keep_new))
                }
                OutlinedButton(
                    onClick = { onDecision(SwitchFreezeMethod.FailureDecision.STOP_ROLLBACK) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.switch_ask_rollback))
                }
            }
        },
        confirmButton = {},
    )
}

@Composable
internal fun SwitchResultDialog(
    job: ManagedStore.SwitchJobRecord,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.switch_result_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                job.items.forEach { item ->
                    val status = buildString {
                        append(item.pkg)
                        append(" → ")
                        append(item.itemState)
                        if (item.failureReason != null) {
                            append(" (").append(item.failureReason).append(")")
                        }
                    }
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
