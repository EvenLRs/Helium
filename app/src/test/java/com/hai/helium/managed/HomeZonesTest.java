package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.hai.helium.HiddenSet;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class HomeZonesTest {

    @Test
    public void partitionsIntoIconOnlyAndFrozenExcludingMissing() {
        HiddenSet hidden = new HiddenSet(Arrays.asList("com.icon", "com.both", "com.gone"));
        Map<String, ManagedEntry> stored = new HashMap<>();
        stored.put("com.both", ManagedEntry.builder("com.both")
                .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE).build());
        stored.put("com.frozen_only", ManagedEntry.builder("com.frozen_only")
                .iconHidden(false).frozen(true).frozenBy(FreezeMethod.SUSPEND).build());
        stored.put("com.gone", ManagedEntry.builder("com.gone")
                .iconHidden(true).frozen(true).frozenBy(FreezeMethod.DISABLE).build());

        ManagedStore.Snapshot snap = new ManagedStore.Snapshot(1, ManagedStore.StoreState.LOADED,
                stored, null, null, null, null, null, null);
        ManagedView view = ManagedView.build(hidden, snap, Collections.singleton("com.gone"));

        HomeZones zones = HomeZones.partition(view);
        assertFalse(zones.isEmpty());
        assertEquals(1, zones.iconOnly.size());
        assertEquals("com.icon", zones.iconOnly.get(0).packageName);
        assertEquals(2, zones.frozen.size());
    }
}
