package com.hai.helium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationCacheTest {

    @Test
    fun decodeFinishingAfterSingleOrFullInvalidationIsRejected() {
        val cache = GenerationCache<String>(4)
        val beforeRemove = cache.epoch()
        cache.remove("a")
        assertFalse(cache.putIfCurrent("a", "old", beforeRemove))
        assertNull(cache.get("a"))

        val beforeClear = cache.epoch()
        cache.clear()
        assertTrue(cache.putIfCurrent("a", "new", cache.epoch()))
        assertFalse(cache.putIfCurrent("a", "old", beforeClear))
        assertEquals("new", cache.get("a"))
    }

    @Test
    fun capacityIsBoundedAndEvictedKeysCanBeReloaded() {
        val cache = GenerationCache<Int>(256)
        repeat(300) { cache.putIfCurrent("k$it", it, cache.epoch()) }
        assertEquals(256, cache.size())
        assertNull(cache.get("k0"))
        assertTrue(cache.putIfCurrent("k0", 0, cache.epoch()))
        assertEquals(0, cache.get("k0"))
        assertEquals(299, cache.get("k299"))
    }
}
