package com.hai.helium

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.hai.helium.exec.Capabilities
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.FreezeMethod

@Composable
internal fun channelStatusLabel(status: ChannelStatus): String = when (status.availability) {
    ChannelAvailability.READY -> when (status.activeChannel) {
        ChannelId.ROOT -> stringResource(R.string.channel_status_ready_root)
        ChannelId.SHIZUKU_ROOT -> stringResource(R.string.channel_status_ready_shizuku_root)
        ChannelId.SHIZUKU_ADB -> stringResource(R.string.channel_status_ready_shizuku_adb)
        else -> stringResource(R.string.channel_status_ready_root)
    }
    ChannelAvailability.NO_ROOT -> stringResource(R.string.channel_status_no_root)
    ChannelAvailability.ROOT_DENIED -> stringResource(R.string.channel_status_root_denied)
    ChannelAvailability.SHIZUKU_NOT_INSTALLED -> stringResource(R.string.channel_status_shizuku_not_installed)
    ChannelAvailability.SHIZUKU_NOT_RUNNING -> stringResource(R.string.channel_status_shizuku_not_running)
    ChannelAvailability.SHIZUKU_NO_PERMISSION -> stringResource(R.string.channel_status_shizuku_no_perm)
    ChannelAvailability.SHIZUKU_VERSION_TOO_LOW -> stringResource(R.string.channel_status_shizuku_low_version)
    ChannelAvailability.UNKNOWN_PROBING -> stringResource(R.string.channel_status_probing)
}

@Composable
internal fun capabilitiesSummary(cap: Capabilities?): String {
    if (cap == null || cap.methods.isEmpty()) {
        return stringResource(R.string.channel_cap_none)
    }
    val names = buildList {
        if (cap.supports(FreezeMethod.DISABLE)) add(stringResource(R.string.channel_cap_disable))
        if (cap.supports(FreezeMethod.HIDE)) add(stringResource(R.string.channel_cap_hide))
        if (cap.supports(FreezeMethod.SUSPEND)) add(stringResource(R.string.channel_cap_suspend))
    }
    val base = names.joinToString(" · ")
    return if (cap.uid == 2000) "$base (${stringResource(R.string.channel_cap_adb_note)})" else base
}

@Composable
internal fun freezeMethodLabel(method: FreezeMethod?): String = when (method) {
    FreezeMethod.DISABLE -> stringResource(R.string.channel_cap_disable)
    FreezeMethod.HIDE -> stringResource(R.string.channel_cap_hide)
    FreezeMethod.SUSPEND -> stringResource(R.string.channel_cap_suspend)
    null -> stringResource(R.string.settings_freeze_method_unselected)
}
