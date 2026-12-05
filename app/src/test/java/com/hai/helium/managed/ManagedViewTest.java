package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.HiddenSet;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class ManagedViewTest {

    @Test
    public void oldUserHiddenSetProducesImplicitIconOnlyEntries() {
        HiddenSet hidden = new HiddenSet(Arrays.asList("com.a", "com.b"));
        ManagedView view = ManagedView.build(hidden,
                ManagedStore.Snapshot.empty(ManagedStore.StoreState.EMPTY),
                Collections.emptySet());

        assertEquals(2, view.activeEntries().size());
        assertTrue(view.missingEntries().isEmpty());
        assertTrue(view.get("com.a").iconHidden);
        assertFalse(view.get("com.a").frozen);
        assertEquals(Zone.ICON_ONLY, view.get("com.a").zone());
    }

    @Test
    public void configStoreWinsOnIconHiddenConflicts() {
        HiddenSet hidden = new HiddenSet(Collections.singletonList("com.only_remote"));
        Map<String, ManagedEntry> stored = new HashMap<>();
        stored.put("com.only_remote", ManagedEntry.builder("com.only_remote")
                .iconHidden(false)
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .build());
        stored.put("com.only_local", ManagedEntry.builder("com.only_local")
                .iconHidden(true)
                .frozen(false)
                .build());

        ManagedStore.Snapshot snap = new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                stored, null, null, null, null, null, null);
        ManagedView view = ManagedView.build(hidden, snap, Collections.emptySet());

        // com.only_remote: ConfigStore has it -> iconHidden=true
        assertTrue(view.get("com.only_remote").iconHidden);
        assertFalse(view.get("com.only_remote").needsVerification);

        // com.only_local: ConfigStore missing it -> iconHidden=false, marked needsVerification
        assertFalse(view.get("com.only_local").iconHidden);
        assertTrue(view.get("com.only_local").needsVerification);
        assertEquals(1, view.needsVerificationEntries().size());
    }

    @Test
    public void missingEntriesAreExcludedFromActiveAndExposedSeparately() {
        HiddenSet hidden = new HiddenSet(Arrays.asList("com.present", "com.gone"));
        ManagedView view = ManagedView.build(hidden,
                ManagedStore.Snapshot.empty(ManagedStore.StoreState.EMPTY),
                Collections.singleton("com.gone"));

        assertEquals(1, view.activeEntries().size());
        assertEquals("com.present", view.activeEntries().get(0).packageName);
        assertEquals(1, view.missingEntries().size());
        assertEquals("com.gone", view.missingEntries().get(0).packageName);
    }
}
