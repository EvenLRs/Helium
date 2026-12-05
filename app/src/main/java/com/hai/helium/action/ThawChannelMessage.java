package com.hai.helium.action;

import android.content.Context;

import com.hai.helium.R;
import com.hai.helium.exec.ChannelManager.UndoRejection;
import com.hai.helium.exec.ChannelManager.UndoRejectionReason;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.SettingsStore.ChannelPreference;

import java.util.List;

/** Localized channel rejection text shared by the home and shortcut dialogs. */
public record ThawChannelMessage(int resource, List<Integer> arguments) {

    public static ThawChannelMessage forRejection(UndoRejection rejection) {
        if (rejection.reason() == UndoRejectionReason.PREFERENCE_CONFLICT) {
            int preference = rejection.preference() == ChannelPreference.ROOT
                    ? R.string.channel_pref_root : R.string.channel_pref_shizuku;
            return new ThawChannelMessage(R.string.thaw_channel_preference_conflict,
                    List.of(preference, channelLabel(rejection.original())));
        }
        if (rejection.alternative() != null) {
            return new ThawChannelMessage(R.string.thaw_failed_switch_message,
                    List.of(channelLabel(rejection.alternative())));
        }
        int reason = rejection.availability() == null ? R.string.thaw_failed_no_channel
                : switch (rejection.availability()) {
                    case READY -> R.string.thaw_channel_insufficient;
                    case NO_ROOT -> R.string.channel_status_no_root;
                    case ROOT_DENIED -> R.string.channel_status_root_denied;
                    case SHIZUKU_NOT_INSTALLED -> R.string.channel_status_shizuku_not_installed;
                    case SHIZUKU_NOT_RUNNING -> R.string.channel_status_shizuku_not_running;
                    case SHIZUKU_NO_PERMISSION -> R.string.channel_status_shizuku_no_perm;
                    case SHIZUKU_VERSION_TOO_LOW -> R.string.channel_status_shizuku_low_version;
                    case UNKNOWN_PROBING -> R.string.channel_status_probing;
                };
        return new ThawChannelMessage(reason, List.of());
    }

    public static int channelLabel(ChannelId channel) {
        return switch (channel) {
            case ROOT -> R.string.thaw_channel_root;
            case SHIZUKU_ROOT -> R.string.thaw_channel_shizuku_root;
            case SHIZUKU_ADB -> R.string.thaw_channel_shizuku_adb;
            case EXTERNAL -> R.string.value_unknown;
        };
    }

    public String resolve(Context context) {
        Object[] labels = new Object[arguments.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = context.getString(arguments.get(i));
        }
        return context.getString(resource, labels);
    }
}
