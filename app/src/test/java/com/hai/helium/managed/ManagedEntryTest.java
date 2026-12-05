package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ManagedEntryTest {

    @Test
    public void inListAndZoneRules() {
        ManagedEntry neither = ManagedEntry.builder("com.a").build();
        assertFalse(neither.inList());
        assertNull(neither.zone());

        ManagedEntry iconOnly = ManagedEntry.implicitHidden("com.b");
        assertTrue(iconOnly.inList());
        assertEquals(Zone.ICON_ONLY, iconOnly.zone());

        ManagedEntry frozenOnly = ManagedEntry.builder("com.c")
                .iconHidden(false)
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .build();
        assertTrue(frozenOnly.inList());
        assertEquals(Zone.FROZEN, frozenOnly.zone());

        ManagedEntry both = ManagedEntry.builder("com.d")
                .iconHidden(true)
                .frozen(true)
                .frozenBy(FreezeMethod.SUSPEND)
                .build();
        assertTrue(both.inList());
        assertEquals(Zone.FROZEN, both.zone());
    }

    @Test
    public void methodMismatchRules() {
        ManagedEntry disabled = ManagedEntry.builder("com.a")
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .applied(AppliedState.FROZEN)
                .build();
        assertFalse(disabled.methodMismatch(FreezeMethod.DISABLE));
        assertTrue(disabled.methodMismatch(FreezeMethod.SUSPEND));
        assertFalse(disabled.methodMismatch(null));

        ManagedEntry thawed = disabled.toBuilder()
                .frozenBy(null)
                .thawed(true)
                .applied(AppliedState.THAWED)
                .build();
        assertFalse(thawed.methodMismatch(FreezeMethod.SUSPEND));
    }

    @Test
    public void toBuilderPreservesOrigEnabledRaw() {
        ManagedEntry e = ManagedEntry.builder("com.a")
                .frozen(true)
                .frozenBy(FreezeMethod.DISABLE)
                .origEnabledRaw(0)
                .build();
        ManagedEntry copy = e.toBuilder().label("App A").build();
        assertEquals(Integer.valueOf(0), copy.origEnabledRaw);
        assertEquals("App A", copy.label);
    }
}
