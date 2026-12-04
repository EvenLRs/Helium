package com.hai.helium

import com.hai.helium.managed.SettingsStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsDefaultsTest {

    @Test
    fun defaultsMatchQ5Q16() {
        val store = SettingsStore(FakeSharedPreferences())
        assertNull(store.freezeMethod)
        assertTrue(store.isDefaultIconHidden)
        assertTrue(store.isDefaultFrozenUser)
        assertFalse(store.isDefaultFrozenSystem)
        assertTrue(store.isForceStopOnFreeze)
        assertFalse(store.isAutoFreeze)
    }
}
