package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.platform.IconHideStrategy;
import com.hai.helium.platform.LsposedIconHide;

import org.junit.Test;

import java.util.Collections;

public class LsposedIconHideTest {

    @Test
    public void delegatesLoadAndSavePreservingConfigStoreSemantics() {
        FakeRemotePreferences remote = new FakeRemotePreferences();
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore configStore = new ConfigStore(() -> remote, mirror);
        LsposedIconHide strategy = new LsposedIconHide(configStore, true);

        assertEquals(IconHideStrategy.Status.AVAILABLE, strategy.status());
        assertTrue(strategy.dependsOnLsposed());

        ConfigStore.SaveResult res = strategy.save(new HiddenSet(Collections.singletonList("com.a")));
        assertEquals(ConfigStore.SaveStatus.SUCCESS, res.status);

        ConfigStore.Snapshot loaded = strategy.load();
        assertTrue(loaded.synced);
        assertFalse(loaded.unconfirmed);
        assertTrue(loaded.hidden.contains("com.a"));
    }

    @Test
    public void disconnectedReturnsNotConnected() {
        FakeSharedPreferences mirror = new FakeSharedPreferences();
        ConfigStore configStore = new ConfigStore(() -> null, mirror);
        LsposedIconHide strategy = new LsposedIconHide(configStore, false);

        assertEquals(IconHideStrategy.Status.DISCONNECTED, strategy.status());
        ConfigStore.SaveResult res = strategy.save(new HiddenSet(Collections.singletonList("com.a")));
        assertEquals(ConfigStore.SaveStatus.NOT_CONNECTED, res.status);
    }
}
