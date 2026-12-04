package com.hai.helium.shortcut;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hai.helium.managed.ManagedEntry;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.MissingEntryCleaner;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class IconCacheAndCleanerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void iconCachePutGetRemoveAndSweepOrphans() {
        IconCache cache = new IconCache(new File(tmp.getRoot(), "icons"));
        byte[] data = new byte[]{1, 2, 3, 4};
        assertTrue(cache.putBytes("com.a", 0, data));
        assertTrue(cache.putBytes("com.orphan", 0, data));
        assertArrayEquals(data, cache.getBytes("com.a", 0));

        int swept = cache.sweepOrphans(Collections.singleton(IconCache.keyFor("com.a", 0)));
        assertEquals(1, swept);
        assertNull(cache.getBytes("com.orphan", 0));

        cache.remove("com.a", 0);
        assertNull(cache.getBytes("com.a", 0));
    }

    @Test
    public void missingEntryCleanerRemovesStoreIconAndDisablesShortcut() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.gone"))
                .buildForCommit());
        IconCache cache = new IconCache(new File(tmp.getRoot(), "icons"));
        cache.putBytes("com.gone", 0, new byte[]{9, 8});
        List<String> disabled = new ArrayList<>();

        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, cache, (pkg, u) -> disabled.add(pkg));
        cleaner.clear(Collections.singletonList("com.gone"), 0);

        assertFalse(store.load().entries.containsKey("com.gone"));
        assertNull(cache.getBytes("com.gone", 0));
        assertEquals(Collections.singletonList("com.gone"), disabled);

        // Idempotent second call
        cleaner.clear(Collections.singletonList("com.gone"), 0);
    }
}
