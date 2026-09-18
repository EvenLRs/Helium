package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/**
 * 隐藏集合测试。集合只记录事实，不修改任何应用状态。
 */
public class HiddenSetTest {

    @Test
    public void addRemoveContains() {
        HiddenSet set = new HiddenSet();
        assertTrue(set.isEmpty());

        assertTrue(set.add("com.a"));
        assertFalse("重复添加应返回 false", set.add("com.a"));
        assertTrue(set.contains("com.a"));

        assertTrue(set.remove("com.a"));
        assertFalse("重复移除应返回 false", set.remove("com.a"));
        assertFalse(set.contains("com.a"));
        assertTrue(set.isEmpty());
    }

    @Test
    public void nullAndBlankAreIgnored() {
        HiddenSet set = new HiddenSet();
        assertFalse(set.add(null));
        assertFalse(set.add("   "));
        assertFalse(set.remove(null));
        assertFalse(set.contains(null));
        assertEquals(0, set.size());
    }

    @Test
    public void entriesAreTrimmed() {
        HiddenSet set = new HiddenSet();
        set.add("  com.a  ");
        assertTrue(set.contains("com.a"));
        assertTrue(set.contains("  com.a "));
    }

    @Test
    public void replaceAllCopiesInput() {
        HiddenSet set = new HiddenSet();
        set.replaceAll(Arrays.asList("com.b", "com.a"));
        assertEquals(Arrays.asList("com.a", "com.b"), set.toSortedList());

        set.replaceAll(null);
        assertTrue(set.isEmpty());
    }

    @Test
    public void snapshotIsDefensiveCopy() {
        HiddenSet set = new HiddenSet();
        set.add("com.a");

        set.snapshot().add("com.b");
        assertFalse("快照改动不得影响原集合", set.contains("com.b"));

        set.snapshot().clear();
        assertEquals(1, set.size());
    }

    @Test
    public void clearEmptiesSet() {
        HiddenSet set = new HiddenSet(Collections.singletonList("com.a"));
        set.clear();
        assertTrue(set.isEmpty());
        assertEquals(Collections.emptyList(), set.toSortedList());
    }
}
