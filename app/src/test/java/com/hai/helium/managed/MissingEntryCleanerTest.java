package com.hai.helium.managed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import com.hai.helium.shortcut.IconCache;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MissingEntryCleanerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void clearsStoreIconCacheAndShortcutsIdempotently() throws IOException {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        store.commit(store.load().toBuilder()
                .putEntry(ManagedEntry.implicitHidden("com.gone"))
                .buildForCommit());
        IconCache cache = new IconCache(new File(tmp.getRoot(), "icons"));
        cache.putBytes("com.gone", 0, new byte[]{1, 2, 3});
        List<String> disabled = new ArrayList<>();

        MissingEntryCleaner cleaner = new MissingEntryCleaner(store, cache, (pkg, u) -> disabled.add(pkg));
        cleaner.clear(Collections.singletonList("com.gone"), 0);

        assertFalse(store.load().entries.containsKey("com.gone"));
        assertNull(cache.getBytes("com.gone", 0));
        assertEquals(Collections.singletonList("com.gone"), disabled);

        // Missing icon cache & second call do not fail
        cleaner.clear(Collections.singletonList("com.gone"), 0);
    }
}
