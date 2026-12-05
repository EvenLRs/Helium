@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hai.helium

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.FreezeMethod
import com.hai.helium.managed.MethodPolicy
import com.hai.helium.managed.SettingsStore

@Composable
internal fun OnboardingScreen(
    channel: ChannelStatus,
    initialStep: SettingsStore.OnboardingStep?,
    initialDraft: FreezeMethod?,
    existingMethod: FreezeMethod?,
    onSaveDraft: (SettingsStore.OnboardingStep, FreezeMethod?) -> Unit,
    onRefreshChannel: () -> Unit,
    onOpenAuthDetail: () -> Unit,
    onFinish: (FreezeMethod?, skipped: Boolean) -> Unit,
) {
    var step by remember { mutableStateOf(initialStep ?: SettingsStore.OnboardingStep.AUTH) }
    var draftMethod by remember { mutableStateOf(initialDraft ?: existingMethod) }
    var skippedAuth by remember { mutableStateOf(false) }

    LaunchedEffect(step, draftMethod) {
        onSaveDraft(step, draftMethod)
    }

    Scaffold(
        modifier = Modifier.testTag("onboarding_screen"),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.onboarding_title)) },
                actions = {
                    if (step == SettingsStore.OnboardingStep.AUTH) {
                        TextButton(
                            onClick = {
                                skippedAuth = true
                                draftMethod = null
                                step = SettingsStore.OnboardingStep.DONE
                            },
                            modifier = Modifier.testTag("onboarding_skip"),
                        ) {
                            Text(stringResource(R.string.onboarding_skip))
                        }
                    }
                },
                windowInsets = WindowInsets(0),
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom),
    ) { insets ->
        Column(
            Modifier.padding(insets).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (step) {
                SettingsStore.OnboardingStep.AUTH -> {
                    Text(stringResource(R.string.onboarding_step_auth_title),
                        style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.onboarding_step_auth_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)

                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(channelStatusLabel(channel), style = MaterialTheme.typography.titleMedium)
                            Text(capabilitiesSummary(channel.capabilities),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = onOpenAuthDetail) {
                                    Text(stringResource(R.string.channel_auth_guide))
                                }
                                FilledTonalButton(onClick = onRefreshChannel) {
                                    Text(stringResource(R.string.channel_recheck))
                                }
                            }
                        }
                    }

                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = {
                            if (channel.isReady()) {
                                if (draftMethod == null || channel.capabilities?.supports(draftMethod) != true) {
                                    draftMethod = if (channel.capabilities?.supports(FreezeMethod.DISABLE) == true) {
                                        FreezeMethod.DISABLE
                                    } else channel.capabilities?.methods?.firstOrNull()
                                }
                                skippedAuth = false
                                step = SettingsStore.OnboardingStep.METHOD
                            } else {
                                onOpenAuthDetail()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("onboarding_next_auth"),
                    ) {
                        Text(stringResource(if (channel.isReady()) R.string.onboarding_next else R.string.channel_auth_guide))
                    }
                }

                SettingsStore.OnboardingStep.METHOD -> {
                    Text(stringResource(R.string.onboarding_step_method_title),
                        style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.onboarding_step_method_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)

                    FreezeMethod.entries.forEach { method ->
                        val avail = MethodPolicy.evaluateMethodOption(method, channel.capabilities)
                        val enabled = avail == MethodPolicy.Availability.AVAILABLE
                        Surface(
                            modifier = Modifier.fillMaxWidth()
                                .clickable(enabled = enabled) { draftMethod = method },
                            shape = RoundedCornerShape(16.dp),
                            color = if (draftMethod == method) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Row(
                                Modifier.padding(16.dp).alpha(if (enabled) 1f else 0.45f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(
                                    selected = draftMethod == method,
                                    onClick = if (enabled) { { draftMethod = method } } else null,
                                )
                                Column(Modifier.weight(1f)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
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

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { step = SettingsStore.OnboardingStep.AUTH },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.back))
                        }
                        Button(
                            onClick = { step = SettingsStore.OnboardingStep.DONE },
                            enabled = draftMethod != null,
                            modifier = Modifier.weight(1f).testTag("onboarding_next_method"),
                        ) {
                            Text(stringResource(R.string.onboarding_next))
                        }
                    }
                }

                SettingsStore.OnboardingStep.DONE -> {
                    Text(stringResource(R.string.onboarding_step_done_title),
                        style = MaterialTheme.typography.headlineSmall)
                    Text(
                        if (skippedAuth || draftMethod == null) {
                            stringResource(R.string.onboarding_step_done_skipped)
                        } else {
                            stringResource(R.string.onboarding_step_done_ready, freezeMethodLabel(draftMethod))
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { onFinish(draftMethod, skippedAuth) },
                        modifier = Modifier.fillMaxWidth().testTag("onboarding_start"),
                    ) {
                        Text(stringResource(R.string.onboarding_start))
                    }
                }
            }
        }
    }
}
