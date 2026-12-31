package com.hai.helium.action

import android.content.Context
import com.hai.helium.R
import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelManager.UndoRejection
import com.hai.helium.exec.ChannelManager.UndoRejectionReason
import com.hai.helium.managed.ChannelId
import com.hai.helium.managed.SettingsStore.ChannelPreference

/** Localized channel rejection text shared by the home, batch thaw, and shortcut dialogs. */
@JvmRecord
data class ThawChannelMessage(val resource: Int, val arguments: List<Int>) {

    fun resolve(context: Context): String {
        val labels = Array<Any>(arguments.size) { index -> context.getString(arguments[index]) }
        return context.getString(resource, *labels)
    }

    companion object {
        @JvmStatic
        fun forRejection(rejection: UndoRejection): ThawChannelMessage {
            if (rejection.reason() == UndoRejectionReason.PREFERENCE_CONFLICT) {
                val preference = if (rejection.preference() == ChannelPreference.ROOT) {
                    R.string.channel_pref_root
                } else {
                    R.string.channel_pref_shizuku
                }
                return ThawChannelMessage(
                    R.string.thaw_channel_preference_conflict,
                    listOf(preference, channelLabel(rejection.original())),
                )
            }
            if (rejection.alternative() != null) {
                return ThawChannelMessage(
                    R.string.thaw_failed_switch_message,
                    listOf(channelLabel(rejection.alternative())),
                )
            }
            val reason = when (rejection.availability()) {
                null -> R.string.thaw_failed_no_channel
                ChannelAvailability.READY -> R.string.thaw_channel_insufficient
                ChannelAvailability.NO_ROOT -> R.string.channel_status_no_root
                ChannelAvailability.ROOT_DENIED -> R.string.channel_status_root_denied
                ChannelAvailability.SHIZUKU_NOT_INSTALLED -> R.string.channel_status_shizuku_not_installed
                ChannelAvailability.SHIZUKU_NOT_RUNNING -> R.string.channel_status_shizuku_not_running
                ChannelAvailability.SHIZUKU_NO_PERMISSION -> R.string.channel_status_shizuku_no_perm
                ChannelAvailability.SHIZUKU_VERSION_TOO_LOW -> R.string.channel_status_shizuku_low_version
                ChannelAvailability.UNKNOWN_PROBING -> R.string.channel_status_probing
            }
            return ThawChannelMessage(reason, emptyList())
        }

        @JvmStatic
        fun channelLabel(channel: ChannelId): Int = when (channel) {
            ChannelId.ROOT -> R.string.thaw_channel_root
            ChannelId.SHIZUKU_ROOT -> R.string.thaw_channel_shizuku_root
            ChannelId.SHIZUKU_ADB -> R.string.thaw_channel_shizuku_adb
            ChannelId.EXTERNAL -> R.string.value_unknown
        }
    }
}
