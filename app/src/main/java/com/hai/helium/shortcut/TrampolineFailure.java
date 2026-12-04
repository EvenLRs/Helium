package com.hai.helium.shortcut;

import android.content.Context;
import android.content.pm.PackageManager;

import com.hai.helium.R;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.action.ThawAndOpen;
import com.hai.helium.action.ThawChannelMessage;
import com.hai.helium.exec.ChannelManager;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;

import java.util.List;
import java.util.function.Supplier;

/** Maps typed failures to localized resources without accepting internal diagnostics. */
public final class TrampolineFailure {
    enum Button { RETRY, VIEW_IN_HELIUM, CANCEL }

    public record Copy(int title, String appName, int message, int originalChannelLabel,
                int alternativeChannelLabel, ThawChannelMessage channelMessage) {
        Copy(int title, String appName, int message, int originalChannelLabel, int alternativeChannelLabel) {
            this(title, appName, message, originalChannelLabel, alternativeChannelLabel, null);
        }

        public String resolveTitle(Context context) {
            return context.getString(title, appName);
        }

        public String resolveMessage(Context context) {
            if (channelMessage != null) {
                return channelMessage.resolve(context);
            }
            if (originalChannelLabel != 0) {
                String original = context.getString(originalChannelLabel);
                return alternativeChannelLabel == 0 ? context.getString(message, original)
                        : context.getString(message, original, context.getString(alternativeChannelLabel));
            }
            if (message == R.string.thaw_state_unconfirmed_app || message == R.string.thaw_no_launch_entry) {
                return context.getString(message, appName);
            }
            return context.getString(message);
        }

        List<Button> buttons() {
            return List.of(Button.RETRY, Button.VIEW_IN_HELIUM, Button.CANCEL);
        }
    }

    public enum HomeAction {
        RETRY, REREAD, SWITCH_CHANNEL, AUTHORIZE, OPEN_SHIZUKU, VIEW_CHANNEL, VIEW_APP, NONE
    }

    public record HomeFeedback(Copy copy, HomeAction action, boolean dialog) {}

    private TrampolineFailure() {}

    public static String appName(Context context, String pkg, String cachedLabel) {
        return appName(pkg, cachedLabel, () -> {
            PackageManager pm = context.getPackageManager();
            try {
                CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                return label == null ? null : label.toString();
            } catch (PackageManager.NameNotFoundException e) {
                return null;
            }
        });
    }

    static String appName(String pkg, String cachedLabel, Supplier<String> installedLabel) {
        if (cachedLabel != null && !cachedLabel.trim().isEmpty()) {
            return cachedLabel;
        }
        String label = installedLabel.get();
        return label != null && !label.trim().isEmpty() ? label : pkg;
    }

    static Copy forOutcome(ThawAndOpen.Status status, ActionStatus action, ChannelStatus channel,
                           ChannelId appliedBy, FreezeMethod method, String name) {
        return switch (status) {
            case CHANNEL_UNAVAILABLE -> unavailable(channel, appliedBy, method, name);
            case THAW_FAILED -> fixed(name, thawFailureMessage(action));
            case TARGET_MISSING -> fixed(name, R.string.trampoline_missing_app);
            case NO_ENTRY_AFTER_THAW -> fixed(name, R.string.thaw_no_launch_entry);
            case LAUNCH_FAILED -> fixed(name, action == ActionStatus.OK || action == ActionStatus.ALREADY_IN_STATE
                    ? R.string.thaw_launch_failed : R.string.trampoline_launch_failed);
            case OPENED, CANCELLED -> throw new IllegalArgumentException("Expected a failure status");
        };
    }

    public static HomeFeedback forHome(ThawAndOpen.Status status, ActionStatus action,
                                       ChannelManager.UndoRejection rejection, String name) {
        if (status == ThawAndOpen.Status.CHANNEL_UNAVAILABLE) {
            if (rejection == null) {
                return new HomeFeedback(fixed(name, R.string.thaw_failed_no_channel), HomeAction.VIEW_CHANNEL, true);
            }
            Copy copy = rejectedChannel(rejection, name);
            HomeAction next = rejection.alternative() != null ? HomeAction.SWITCH_CHANNEL
                    : actionForAvailability(rejection);
            return new HomeFeedback(copy, next, true);
        }
        if (status == ThawAndOpen.Status.THAW_FAILED) {
            int message = thawFailureMessage(action);
            if (message == R.string.thaw_state_unconfirmed_app) {
                return new HomeFeedback(
                        new Copy(message, name, R.string.state_unconfirmed_message, 0, 0), HomeAction.REREAD, true);
            }
            if (message == R.string.thaw_channel_insufficient) {
                return new HomeFeedback(fixed(name, message), HomeAction.VIEW_CHANNEL, true);
            }
            return new HomeFeedback(new Copy(R.string.thaw_unchanged_title, name, message, 0, 0),
                    HomeAction.RETRY, true);
        }
        Copy copy = status == ThawAndOpen.Status.TARGET_MISSING ? fixed(name, R.string.thaw_failed_missing)
                : forOutcome(status, action, null, null, null, name);
        HomeAction next = status == ThawAndOpen.Status.NO_ENTRY_AFTER_THAW ? HomeAction.VIEW_APP : HomeAction.NONE;
        return new HomeFeedback(copy, next, false);
    }

    private static HomeAction actionForAvailability(ChannelManager.UndoRejection rejection) {
        if (rejection.availability() == null) {
            return HomeAction.VIEW_CHANNEL;
        }
        return switch (rejection.availability()) {
            case NO_ROOT, ROOT_DENIED, SHIZUKU_NO_PERMISSION -> HomeAction.AUTHORIZE;
            case SHIZUKU_NOT_RUNNING -> HomeAction.OPEN_SHIZUKU;
            default -> HomeAction.VIEW_CHANNEL;
        };
    }

    private static int thawFailureMessage(ActionStatus action) {
        if (action == null) {
            return R.string.thaw_state_unconfirmed_app;
        }
        return switch (action) {
            case UNKNOWN, TIMEOUT, CHANNEL_LOST, QUARANTINED, TARGET_UNCERTAIN ->
                    R.string.thaw_state_unconfirmed_app;
            case UNSUPPORTED -> R.string.thaw_channel_insufficient;
            default -> R.string.thaw_unchanged;
        };
    }

    private static Copy fixed(String name, int message) {
        return new Copy(R.string.thaw_failed_title, name, message, 0, 0);
    }

    private static Copy unavailable(ChannelStatus channel, ChannelId appliedBy,
                                    FreezeMethod method, String name) {
        if (channel == null) {
            return fixed(name, R.string.thaw_failed_no_channel);
        }

        ChannelManager.UndoRejection rejection = ChannelManager.undoRejection(channel, appliedBy, method);
        int original = channelLabel(appliedBy);
        if (rejection.reason() == ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT
                || rejection.alternative() != null) {
            return rejectedChannel(rejection, name);
        }
        if (original != 0 && appliedBy != channel.activeChannel
                && ChannelManager.isChannelReadyFor(channel, appliedBy, method)) {
            return new Copy(R.string.thaw_failed_title, name, R.string.thaw_channel_preference,
                    original, 0);
        }
        return rejectedChannel(rejection, name);
    }

    private static Copy rejectedChannel(ChannelManager.UndoRejection rejection, String name) {
        int original = channelLabel(rejection.original());
        if (rejection.alternative() != null && rejection.reason() != ChannelManager.UndoRejectionReason.PREFERENCE_CONFLICT
                && original != 0) {
            return new Copy(R.string.thaw_failed_title, name, R.string.thaw_channel_alternative,
                    original, channelLabel(rejection.alternative()));
        }
        ThawChannelMessage message = ThawChannelMessage.forRejection(rejection);
        return new Copy(R.string.thaw_failed_title, name, message.resource(), original, 0, message);
    }

    private static int channelLabel(ChannelId id) {
        if (id == null) {
            return 0;
        }
        return switch (id) {
            case ROOT -> R.string.thaw_channel_root;
            case SHIZUKU_ROOT -> R.string.thaw_channel_shizuku_root;
            case SHIZUKU_ADB -> R.string.thaw_channel_shizuku_adb;
            case EXTERNAL -> 0;
        };
    }
}
