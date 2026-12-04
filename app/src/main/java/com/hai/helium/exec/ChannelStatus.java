package com.hai.helium.exec;

import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.SettingsStore;

/**
 * 当前执行通道的综合状态快照。
 */
public final class ChannelStatus {

    public final ChannelAvailability availability;
    /** 仅当 availability == READY 时非空。 */
    public final Capabilities capabilities;
    /** 当前选中的通道（未就绪时为 null）。 */
    public final ChannelId activeChannel;
    public final boolean rootAvailable;
    public final boolean rootDenied;
    public final ChannelAvailability shizukuState;
    public final int shizukuUid;
    public final SettingsStore.ChannelPreference preference;

    public ChannelStatus(ChannelAvailability availability,
                         Capabilities capabilities,
                         ChannelId activeChannel,
                         boolean rootAvailable,
                         boolean rootDenied,
                         ChannelAvailability shizukuState,
                         int shizukuUid) {
        this(availability, capabilities, activeChannel, rootAvailable, rootDenied, shizukuState, shizukuUid, null);
    }

    ChannelStatus(ChannelAvailability availability, Capabilities capabilities, ChannelId activeChannel,
                  boolean rootAvailable, boolean rootDenied, ChannelAvailability shizukuState, int shizukuUid,
                  SettingsStore.ChannelPreference preference) {
        this.availability = availability;
        this.capabilities = capabilities;
        this.activeChannel = activeChannel;
        this.rootAvailable = rootAvailable;
        this.rootDenied = rootDenied;
        this.shizukuState = shizukuState;
        this.shizukuUid = shizukuUid;
        this.preference = preference;
    }

    public static ChannelStatus probing() {
        return new ChannelStatus(ChannelAvailability.UNKNOWN_PROBING, null, null,
                false, false, ChannelAvailability.UNKNOWN_PROBING, -1);
    }

    public boolean isReady() {
        return availability == ChannelAvailability.READY && capabilities != null;
    }
}
