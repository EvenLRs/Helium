package com.hai.helium

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hai.helium.auth.AuthGate

/**
 * 生物识别锁定屏（T11.6 / M26）：不包含任何受管应用信息。
 */
@Composable
internal fun LockScreen(
    state: AuthGate.State,
    onRetry: () -> Unit,
    onExit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxSize().testTag("lock_screen"),
        color = colors.surface,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Symbol.Lock,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = colors.primary,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.lock_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            val message = when (state) {
                AuthGate.State.AUTHENTICATING, AuthGate.State.LOCKED ->
                    stringResource(R.string.lock_waiting)
                AuthGate.State.FAILED ->
                    stringResource(R.string.lock_failed)
                AuthGate.State.LOCKOUT ->
                    stringResource(R.string.lock_temp_lockout)
                AuthGate.State.LOCKOUT_PERMANENT ->
                    stringResource(R.string.lock_perm_lockout)
                else -> stringResource(R.string.lock_waiting)
            }
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state != AuthGate.State.AUTHENTICATING) {
                    Button(onClick = onRetry) {
                        Text(stringResource(R.string.lock_retry))
                    }
                }
                OutlinedButton(onClick = onExit) {
                    Text(stringResource(R.string.lock_exit))
                }
            }
        }
    }
}
