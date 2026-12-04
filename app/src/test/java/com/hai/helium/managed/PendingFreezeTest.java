package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;

import com.hai.helium.HiddenSet;

import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class PendingFreezeTest {

    @Test
    public void includesOnlyThawedFrozenEntriesAndExcludesUnknownExternalAndMissing() {
        Map<String, ManagedEntry> stored = new HashMap<>();
        stored.put("com.thawed", ManagedEntry.builder("com.thawed")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());
        stored.put("com.frozen", ManagedEntry.builder("com.frozen")
                .frozen(true).frozenBy(FreezeMethod.DISABLE).thawed(false).applied(AppliedState.FROZEN).build());
        stored.put("com.unknown", ManagedEntry.builder("com.unknown")
                .frozen(true).thawed(true).applied(AppliedState.UNKNOWN).build());
        stored.put("com.external", ManagedEntry.builder("com.external")
                .frozen(true).thawed(true).applied(AppliedState.EXTERNALLY_THAWED).build());
        stored.put("com.gone", ManagedEntry.builder("com.gone")
                .frozen(true).thawed(true).applied(AppliedState.THAWED).build());

        ManagedStore.Snapshot snap = new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                stored, null, null, null, null, null, null);
        ManagedView view = ManagedView.build(new HiddenSet(), snap, Collections.singleton("com.gone"));

        List<ManagedEntry> pending = PendingFreeze.compute(view);
        assertEquals(1, pending.size());
        assertEquals("com.thawed", pending.get(0).packageName);
    }
}
