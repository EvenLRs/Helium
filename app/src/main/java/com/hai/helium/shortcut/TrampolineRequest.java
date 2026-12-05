package com.hai.helium.shortcut;

import com.hai.helium.exec.ChannelManager;
import com.hai.helium.exec.ChannelStatus;
import com.hai.helium.exec.PrivilegedExecutor;
import com.hai.helium.managed.AppliedState;
import com.hai.helium.managed.ManagedEntry;

import java.util.function.Function;
import java.util.function.Supplier;

/** Runs one shortcut request with the same token gate for initial launch and retry. */
final class TrampolineRequest {
    @FunctionalInterface
    interface Launch<T> {
        T execute(ManagedEntry entry, ChannelStatus status, PrivilegedExecutor executor,
                  boolean externallyThawed);
    }

    private TrampolineRequest() {}

    static <T> T run(boolean retry,
                     Supplier<ShortcutTokenManager.VerifyDecision> verify,
                     Supplier<ManagedEntry> readEntry,
                     Function<ShortcutTokenManager.VerifyDecision, T> handleNonActive,
                     Supplier<ChannelStatus> waitForChannel,
                     Supplier<ChannelStatus> recheck,
                     Function<ManagedEntry, ChannelManager.Lease> acquire,
                     Launch<T> launch) {
        ShortcutTokenManager.VerifyDecision decision = verify.get();
        if (decision != ShortcutTokenManager.VerifyDecision.VALID_ACTIVE) {
            return handleNonActive.apply(decision);
        }

        ManagedEntry entry = readEntry.get();
        if (entry == null) {
            return handleNonActive.apply(ShortcutTokenManager.VerifyDecision.REJECTED);
        }

        ChannelStatus status = retry ? recheck.get() : waitForChannel.get();
        boolean externallyThawed = entry.applied == AppliedState.EXTERNALLY_THAWED
                || entry.applied == AppliedState.UNKNOWN
                || (entry.frozen && entry.frozenBy == null && !entry.thawed);
        try (ChannelManager.Lease lease = !externallyThawed && status.isReady() ? acquire.apply(entry) : null) {
            return launch.execute(entry, status, lease != null && lease.acquired ? lease.executor : null, externallyThawed);
        }
    }
}
