package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.HiddenSet;

import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class PendingFreezeTest {

    @Test
    public void includesThawedAndExternallyThawedButExcludesUnknownAndMissing() {
        Map<String, ManagedEntry> stored = new HashMap<>();
        stored.put("com.thawed", ManagedEntry.builder("com.thawed")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());
        stored.put("com.frozen", ManagedEntry.builder("com.frozen")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).thawed(false).applied(AppliedState.FROZEN).build());
        stored.put("com.unknown", ManagedEntry.builder("com.unknown")
                .frozen(true).thawed(true).applied(AppliedState.UNKNOWN).build());
        stored.put("com.external", ManagedEntry.builder("com.external")
                .frozen(true).thawed(false).applied(AppliedState.EXTERNALLY_THAWED).build());
        stored.put("com.gone", ManagedEntry.builder("com.gone")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());

        ManagedStore.Snapshot snap = new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                stored, null, null, null, null, null, null);
        ManagedView view = ManagedView.build(new HiddenSet(), snap, Collections.singleton("com.gone"));

        List<ManagedEntry> pending = PendingFreeze.compute(view);
        assertEquals(java.util.Set.of("com.thawed", "com.external"),
                pending.stream().map(entry -> entry.packageName)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    public void externalThawDoesNotRequireTheTemporaryThawFlag() {
        assertTrue(PendingFreeze.isPending(ManagedEntry.builder("com.ext")
                .frozen(true).applied(AppliedState.EXTERNALLY_THAWED).build()));
    }

    @Test
    public void unmanagedExternalThawIsNotPending() {
        assertFalse(PendingFreeze.isPending(ManagedEntry.builder("com.ext")
                .frozen(false).applied(AppliedState.EXTERNALLY_THAWED).build()));
    }

    @Test
    public void unknownStateIsNotPendingEvenWhenThawedFlagIsSet() {
        assertFalse(PendingFreeze.isPending(ManagedEntry.builder("com.ext")
                .frozen(true).thawed(true).applied(AppliedState.UNKNOWN).build()));
    }

    @Test
    public void alreadyFrozenAppIsNotPending() {
        assertFalse(PendingFreeze.isPending(ManagedEntry.builder("com.ext")
                .frozen(true).applied(AppliedState.FROZEN).build()));
    }

    @Test
    public void missingExternalThawIsExcludedFromManagedView() {
        ManagedEntry external = ManagedEntry.builder("com.gone")
                .frozen(true).applied(AppliedState.EXTERNALLY_THAWED).build();
        ManagedStore.Snapshot snapshot = new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                Collections.singletonMap(external.packageName, external), null, null, null, null, null, null);
        ManagedView view = ManagedView.build(new HiddenSet(), snapshot, Collections.singleton(external.packageName));
        assertTrue(PendingFreeze.compute(view).isEmpty());
    }
}
