package com.hai.helium

import com.hai.helium.exec.ChannelAvailability
import com.hai.helium.exec.ChannelStatus
import com.hai.helium.managed.ChannelId

internal sealed interface ChannelHeadline {
    data class Active(val name: String) : ChannelHeadline
    data class Problem(val availability: ChannelAvailability) : ChannelHeadline
}

internal object ChannelDisplay {
    const val NAME_ROOT = "Root"
    const val NAME_SHIZUKU_ROOT = "Shizuku(Root)"
    const val NAME_SHIZUKU_ADB = "Shizuku(adb)"

    fun activeChannelName(id: ChannelId): String? = when (id) {
        ChannelId.ROOT -> NAME_ROOT
        ChannelId.SHIZUKU_ROOT -> NAME_SHIZUKU_ROOT
        ChannelId.SHIZUKU_ADB -> NAME_SHIZUKU_ADB
        ChannelId.EXTERNAL -> null
    }

    fun headline(status: ChannelStatus): ChannelHeadline {
        if (status.availability != ChannelAvailability.READY) {
            return ChannelHeadline.Problem(status.availability)
        }
        val name = status.activeChannel?.let(::activeChannelName)
            ?: return ChannelHeadline.Problem(ChannelAvailability.UNKNOWN_PROBING)
        return ChannelHeadline.Active(name)
    }
}
