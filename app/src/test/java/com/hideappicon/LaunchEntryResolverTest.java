package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

/**
 * 启动入口选择测试：同一应用每次解析结果必须一致。
 */
public class LaunchEntryResolverTest {

    @Test
    public void picksLexicographicallySmallestLauncherEntry() {
        // 字典序：'A' < 'Z'，与"哪个更常用"无关，只求确定性。
        assertEquals("com.a/.AActivity",
                LaunchEntryResolver.pickSmallest(Arrays.asList("com.a/.ZActivity", "com.a/.AActivity")));
    }

    @Test
    public void ignoresNullAndBlankCandidates() {
        assertEquals("com.a/.Main",
                LaunchEntryResolver.pickSmallest(Arrays.asList(null, "  ", "com.a/.Main")));
        assertNull(LaunchEntryResolver.pickSmallest(Arrays.asList(null, "   ")));
        assertNull(LaunchEntryResolver.pickSmallest(null));
        assertNull(LaunchEntryResolver.pickSmallest(new ArrayList<String>()));
    }

    @Test
    public void launcherEntryWinsOverFallback() {
        assertEquals("com.a/.Main",
                LaunchEntryResolver.choose(Collections.singletonList("com.a/.Main"), "com.a/.Fallback"));
    }

    @Test
    public void fallsBackWhenNoLauncherEntry() {
        assertEquals("com.a/.Fallback",
                LaunchEntryResolver.choose(null, "com.a/.Fallback"));
        assertEquals("com.a/.Fallback",
                LaunchEntryResolver.choose(new ArrayList<String>(), "com.a/.Fallback"));
    }

    @Test
    public void returnsNullWhenNothingUsable() {
        assertNull(LaunchEntryResolver.choose(null, null));
        assertNull(LaunchEntryResolver.choose(new ArrayList<String>(), "   "));
    }

    @Test
    public void choiceIsDeterministicRegardlessOfInputOrder() {
        String first = LaunchEntryResolver.pickSmallest(
                Arrays.asList("com.a/.B", "com.a/.A", "com.a/.C"));
        String second = LaunchEntryResolver.pickSmallest(
                Arrays.asList("com.a/.C", "com.a/.B", "com.a/.A"));
        assertEquals(first, second);
        assertEquals("com.a/.A", first);
    }
}
