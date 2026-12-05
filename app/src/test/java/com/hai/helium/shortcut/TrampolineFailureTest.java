package com.hai.helium.shortcut;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.hai.helium.R;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.action.FreezeEngine;
import com.hai.helium.action.OperationCoordinator;
import com.hai.helium.action.QuarantineTracker;
import com.hai.helium.action.ThawAndOpen;
import com.hai.helium.action.ThawChannelMessage;
import com.hai.helium.exec.Capabilities;
import com.hai.helium.exec.ChannelAvailability;
import com.hai.helium.exec.ChannelManager;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.exec.FakeExecutor;
import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;
import com.hai.helium.platform.AppStateReader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class TrampolineFailureTest {
    private static final String PKG = "com.example.app";
    private static final String NAME = "TestTarget A";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void everyAvailabilityUsesLocalizedCopyAndTheSameThreeButtons() {
        for (ChannelAvailability availability : ChannelAvailability.values()) {
            int reason = switch (availability) {
                case READY -> R.string.thaw_channel_insufficient;
                case NO_ROOT -> R.string.channel_status_no_root;
                case ROOT_DENIED -> R.string.channel_status_root_denied;
                case SHIZUKU_NOT_INSTALLED -> R.string.channel_status_shizuku_not_installed;
                case SHIZUKU_NOT_RUNNING -> R.string.channel_status_shizuku_not_running;
                case SHIZUKU_NO_PERMISSION -> R.string.channel_status_shizuku_no_perm;
                case SHIZUKU_VERSION_TOO_LOW -> R.string.channel_status_shizuku_low_version;
                case UNKNOWN_PROBING -> R.string.channel_status_probing;
            };
            ChannelStatus channel = availability == ChannelAvailability.READY
                    ? channel(availability, ChannelId.SHIZUKU_ADB, false, availability, 2000)
                    : channel(availability, null, false, availability, -1);
            assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, channel,
                    ChannelId.ROOT, FreezeMethod.HIDE, reason);
        }
    }

    @Test
    public void alternativeIsOfferedInCopyOnlyWhenItSupportsTheFreezeMethod() {
        ChannelStatus sui = channel(ChannelAvailability.NO_ROOT, null, false, ChannelAvailability.READY, 0);
        var copy = assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, sui,
                ChannelId.ROOT, FreezeMethod.HIDE, R.string.thaw_channel_alternative);
        assertEquals(R.string.thaw_channel_root, copy.originalChannelLabel());
        assertEquals(R.string.thaw_channel_shizuku_root, copy.alternativeChannelLabel());

        ChannelStatus root = channel(ChannelAvailability.READY, ChannelId.ROOT, true,
                ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, root,
                ChannelId.SHIZUKU_ROOT, FreezeMethod.HIDE, R.string.thaw_channel_alternative);
        ChannelStatus adb = channel(ChannelAvailability.NO_ROOT, null, false, ChannelAvailability.READY, 2000);
        assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, adb,
                ChannelId.ROOT, FreezeMethod.HIDE, R.string.channel_status_no_root);
    }

    @Test
    public void availableOriginalChannelIsNeverDescribedAsAnUnavailableAlternative() {
        ChannelStatus root = channel(ChannelAvailability.READY, ChannelId.ROOT, true,
                ChannelAvailability.READY, 0);
        var copy = assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, root,
                ChannelId.SHIZUKU_ROOT, FreezeMethod.HIDE, R.string.thaw_channel_preference);
        assertEquals(R.string.thaw_channel_shizuku_root, copy.originalChannelLabel());
        assertEquals(0, copy.alternativeChannelLabel());
    }

    @Test
    public void explicitPreferenceConflictUsesSameSpecificCopyOnHomeAndShortcut() {
        for (SettingsStore.ChannelPreference preference : List.of(SettingsStore.ChannelPreference.ROOT,
                SettingsStore.ChannelPreference.SHIZUKU)) {
            ChannelId original = preference == SettingsStore.ChannelPreference.ROOT
                    ? ChannelId.SHIZUKU_ROOT : ChannelId.ROOT;
            ChannelStatus bothReady = ChannelManager.selectChannel(preference, true, false,
                    ChannelAvailability.READY, 0);
            var rejection = ChannelManager.undoRejection(bothReady, original, FreezeMethod.DISABLE);
            var home = ThawChannelMessage.forRejection(rejection);
            var shortcut = assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, bothReady,
                    original, FreezeMethod.DISABLE, R.string.thaw_channel_preference_conflict);
            assertEquals(home, shortcut.channelMessage());
            assertEquals(R.string.thaw_channel_preference_conflict, home.resource());
            assertEquals(preference == SettingsStore.ChannelPreference.ROOT
                            ? List.of(R.string.channel_pref_root, R.string.thaw_channel_shizuku_root)
                            : List.of(R.string.channel_pref_shizuku, R.string.thaw_channel_root),
                    home.arguments());
        }
    }

    @Test
    public void unavailableOriginalAndPreferredChannelsShowActualDenial() {
        ChannelStatus neitherReady = ChannelManager.selectChannel(SettingsStore.ChannelPreference.ROOT,
                false, true, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        var rejection = ChannelManager.undoRejection(neitherReady, ChannelId.SHIZUKU_ROOT, FreezeMethod.DISABLE);
        assertEquals(ChannelManager.UndoRejectionReason.CHANNEL_UNAVAILABLE, rejection.reason());
        assertNull(rejection.alternative());
        assertEquals(R.string.channel_status_root_denied, ThawChannelMessage.forRejection(rejection).resource());
        assertCopy(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, neitherReady, ChannelId.SHIZUKU_ROOT,
                FreezeMethod.DISABLE, R.string.channel_status_root_denied);
    }

    @Test
    public void allFailureOutcomesUseFixedResourcesWithoutDiagnosticInput() {
        for (ActionStatus action : ActionStatus.values()) {
            int reason = switch (action) {
                case UNKNOWN, TIMEOUT, CHANNEL_LOST, QUARANTINED, TARGET_UNCERTAIN ->
                        R.string.thaw_state_unconfirmed_app;
                case UNSUPPORTED -> R.string.thaw_channel_insufficient;
                default -> R.string.thaw_unchanged;
            };
            assertCopy(ThawAndOpen.Status.THAW_FAILED, action, null, null, null, reason);
        }
        assertCopy(ThawAndOpen.Status.THAW_FAILED, null, null, null, null,
                R.string.thaw_state_unconfirmed_app);
        assertCopy(ThawAndOpen.Status.TARGET_MISSING, null, null, null, null,
                R.string.trampoline_missing_app);
        assertCopy(ThawAndOpen.Status.LAUNCH_FAILED, null, null, null, null,
                R.string.trampoline_launch_failed);
        assertCopy(ThawAndOpen.Status.NO_ENTRY_AFTER_THAW, null, null, null, null,
                R.string.thaw_no_launch_entry);
    }

    @Test
    public void homeFailureFeedbackUsesDesignResourcesForEveryFailure() {
        var failed = TrampolineFailure.forHome(ThawAndOpen.Status.THAW_FAILED,
                ActionStatus.FAILED_UNCHANGED, null, NAME);
        assertEquals(R.string.thaw_unchanged_title, failed.copy().title());
        assertEquals(R.string.thaw_unchanged, failed.copy().message());
        assertEquals(TrampolineFailure.HomeAction.RETRY, failed.action());

        for (ActionStatus action : ActionStatus.values()) {
            var shared = TrampolineFailure.forOutcome(ThawAndOpen.Status.THAW_FAILED, action,
                    null, null, null, NAME);
            var home = TrampolineFailure.forHome(ThawAndOpen.Status.THAW_FAILED, action, null, NAME);
            if (shared.message() == R.string.thaw_state_unconfirmed_app) {
                assertEquals(shared.message(), home.copy().title());
                assertEquals(R.string.state_unconfirmed_message, home.copy().message());
            } else {
                assertEquals(shared.message(), home.copy().message());
            }
            assertTrue(home.dialog());
        }
        var unconfirmed = TrampolineFailure.forHome(ThawAndOpen.Status.THAW_FAILED,
                ActionStatus.UNKNOWN, null, NAME);
        assertEquals(R.string.thaw_state_unconfirmed_app, unconfirmed.copy().title());
        assertEquals(TrampolineFailure.HomeAction.REREAD, unconfirmed.action());

        ChannelStatus denied = ChannelManager.selectChannel(SettingsStore.ChannelPreference.ROOT,
                false, true, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        var noChannel = TrampolineFailure.forHome(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null,
                ChannelManager.undoRejection(denied, ChannelId.ROOT, FreezeMethod.DISABLE), NAME);
        assertEquals(R.string.channel_status_root_denied, noChannel.copy().message());
        assertEquals(TrampolineFailure.HomeAction.AUTHORIZE, noChannel.action());

        ChannelStatus stopped = ChannelManager.selectChannel(SettingsStore.ChannelPreference.SHIZUKU,
                false, false, ChannelAvailability.SHIZUKU_NOT_RUNNING, -1);
        var shizukuStopped = TrampolineFailure.forHome(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null,
                ChannelManager.undoRejection(stopped, ChannelId.SHIZUKU_ROOT, FreezeMethod.DISABLE), NAME);
        assertEquals(R.string.channel_status_shizuku_not_running, shizukuStopped.copy().message());
        assertEquals(TrampolineFailure.HomeAction.OPEN_SHIZUKU, shizukuStopped.action());

        var noEntry = TrampolineFailure.forHome(ThawAndOpen.Status.NO_ENTRY_AFTER_THAW, null, null, NAME);
        assertEquals(R.string.thaw_no_launch_entry, noEntry.copy().message());
        assertFalse(noEntry.dialog());
        assertEquals(TrampolineFailure.HomeAction.VIEW_APP, noEntry.action());
        assertEquals(R.string.thaw_failed_missing, TrampolineFailure.forHome(
                ThawAndOpen.Status.TARGET_MISSING, null, null, NAME).copy().message());
        assertEquals(R.string.trampoline_launch_failed, TrampolineFailure.forHome(
                ThawAndOpen.Status.LAUNCH_FAILED, null, null, NAME).copy().message());
    }

    @Test
    public void homeOneShotDialogUsesSharedLabelFallbackInItsTitle() {
        ChannelStatus bothReady = ChannelManager.selectChannel(SettingsStore.ChannelPreference.ROOT,
                true, false, ChannelAvailability.READY, 0);
        var conflict = ChannelManager.undoRejection(bothReady, ChannelId.SHIZUKU_ROOT, FreezeMethod.DISABLE);
        String[][] labels = {{NAME, "Installed app", NAME}, {null, "Installed app", "Installed app"},
                {null, null, PKG}};
        for (String[] row : labels) {
            String name = TrampolineFailure.appName(PKG, row[0], () -> row[1]);
            var feedback = TrampolineFailure.forHome(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, null, conflict, name);
            assertEquals(R.string.thaw_failed_title, feedback.copy().title());
            assertEquals(row[2], feedback.copy().appName());
            assertEquals(TrampolineFailure.HomeAction.SWITCH_CHANNEL, feedback.action());
            assertEquals(ThawChannelMessage.forRejection(conflict), feedback.copy().channelMessage());
        }
    }

    @Test
    public void cachedLabelWinsThenPackageManagerThenPackageName() {
        assertEquals(NAME, TrampolineFailure.appName(PKG, NAME, () -> {
            throw new AssertionError("Cached label should avoid lookup");
        }));
        assertEquals("Installed app", TrampolineFailure.appName(PKG, " ", () -> "Installed app"));
        assertEquals(PKG, TrampolineFailure.appName(PKG, null, () -> null));
    }

    @Test
    public void retryValidatesAgainRechecksOnceAndCannotUndoWithoutAChannel() {
        List<String> calls = new ArrayList<>();
        ManagedEntry entry = ManagedEntry.builder(PKG).frozen(true).frozenBy(FreezeMethod.DISABLE).build();
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        QuarantineTracker quarantine = new QuarantineTracker();
        OperationCoordinator coordinator = new OperationCoordinator(store, quarantine, () -> 1L);
        AppStateReader reader = new AppStateReader(pkg -> {
            throw new AssertionError("Unavailable channel must stop before undo pre-read");
        }, true);
        FreezeEngine engine = new FreezeEngine(coordinator, reader, quarantine, () -> 1L);
        ThawAndOpen thaw = new ThawAndOpen(engine, reader, (pkg, user) -> {
            throw new AssertionError("Frozen app must not reach launch resolution");
        }, (pkg, component, user) -> false, () -> 1L, delay -> {});

        ThawAndOpen.Outcome result = TrampolineRequest.run(true,
                () -> { calls.add("verify"); return ShortcutTokenManager.VerifyDecision.VALID_ACTIVE; },
                () -> { calls.add("entry"); return entry; },
                decision -> { throw new AssertionError(decision); },
                () -> { throw new AssertionError("Retry must not cold-start poll"); },
                () -> { calls.add("recheck"); return ChannelStatus.probing(); },
                target -> { throw new AssertionError("Unavailable channel must not acquire a lease"); },
                (target, status, executor, externallyThawed) -> {
                    calls.add("thaw");
                    assertNull(executor);
                    return thaw.execute(target, 0, ThawAndOpen.Origin.SHORTCUT, executor, () -> false);
                });
        assertEquals(ThawAndOpen.Status.CHANNEL_UNAVAILABLE, result.status);
        assertEquals("No executor", result.message);
        var copy = assertCopy(result.status, null, ChannelStatus.probing(), null, entry.frozenBy,
                R.string.channel_status_probing);
        assertEquals(0, copy.originalChannelLabel());
        assertEquals(List.of("verify", "entry", "recheck", "thaw"), calls);

        calls.clear();
        TrampolineRequest.run(true,
                () -> { calls.add("verify"); return ShortcutTokenManager.VerifyDecision.REJECTED; },
                () -> { throw new AssertionError("Rejected token must not read the entry"); },
                decision -> calls.add(decision.name()),
                () -> { throw new AssertionError("Rejected token must not wait for a channel"); },
                () -> { throw new AssertionError("Rejected token must not recheck"); },
                target -> { throw new AssertionError("Rejected token must not acquire"); },
                (target, status, executor, externallyThawed) -> { throw new AssertionError("Rejected token"); });
        assertEquals(List.of("verify", "REJECTED"), calls);
    }

    @Test
    public void retryWithReadyChannelAcquiresOnceAndClosesLeaseAfterThaw() {
        List<String> calls = new ArrayList<>();
        ManagedEntry entry = ManagedEntry.builder(PKG).frozen(true).frozenBy(FreezeMethod.DISABLE).build();
        ChannelStatus ready = channel(ChannelAvailability.READY, ChannelId.ROOT, true,
                ChannelAvailability.SHIZUKU_NOT_RUNNING, 0);
        FakeExecutor root = FakeExecutor.root();
        TrampolineRequest.run(true,
                () -> { calls.add("verify"); return ShortcutTokenManager.VerifyDecision.VALID_ACTIVE; },
                () -> { calls.add("entry"); return entry; },
                decision -> { throw new AssertionError(decision); },
                () -> { throw new AssertionError("Retry must not cold-start poll"); },
                () -> { calls.add("recheck"); return ready; },
                target -> {
                    assertSame(entry, target);
                    calls.add("acquire");
                    return ChannelManager.Lease.ok(ChannelId.ROOT, root, () -> calls.add("close"));
                },
                (target, status, executor, externallyThawed) -> {
                    assertSame(ready, status);
                    assertSame(root, executor);
                    return calls.add("thaw");
                });
        assertEquals(List.of("verify", "entry", "recheck", "acquire", "thaw", "close"), calls);
    }

    private static TrampolineFailure.Copy assertCopy(
            ThawAndOpen.Status status, ActionStatus action, ChannelStatus channel, ChannelId appliedBy,
            FreezeMethod method, int message) {
        // The presenter receives only typed statuses and the display name, never a diagnostic string.
        var copy = TrampolineFailure.forOutcome(status, action, channel, appliedBy, method, NAME);
        assertEquals(R.string.thaw_failed_title, copy.title());
        assertEquals(NAME, copy.appName());
        assertEquals(message, copy.message());
        assertEquals(List.of(TrampolineFailure.Button.RETRY, TrampolineFailure.Button.VIEW_IN_HELIUM,
                TrampolineFailure.Button.CANCEL), copy.buttons());
        return copy;
    }

    private static ChannelStatus channel(ChannelAvailability availability, ChannelId active,
                                         boolean root, ChannelAvailability shizuku, int uid) {
        return new ChannelStatus(availability, active == null ? null : Capabilities.fromUid(active, active == ChannelId.ROOT ? 0 : uid),
                active, root, false, shizuku, uid);
    }
}
