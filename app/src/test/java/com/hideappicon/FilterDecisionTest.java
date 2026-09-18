package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * 过滤决策测试：包名维度、用户维度、无配置、异常回退、自身保护。
 */
public class FilterDecisionTest {

    private static final String SELF = "com.hideappicon";
    private static final String HOME = "com.miui.home";

    private static HiddenSet hidden(String... packages) {
        return new HiddenSet(Arrays.asList(packages));
    }

    private static FilterDecision decision(HiddenSet hiddenSet, Set<String> protectedPackages) {
        return new FilterDecision(hiddenSet, SELF, protectedPackages);
    }

    // ---------------- 包名维度 ----------------

    @Test
    public void hidesPackageInSet() {
        FilterDecision subject = decision(hidden("com.target"), Collections.<String>emptySet());
        assertEquals(FilterDecision.Result.HIDE, subject.decide("com.target"));
    }

    @Test
    public void keepsPackageNotInSet() {
        FilterDecision subject = decision(hidden("com.target"), Collections.<String>emptySet());
        assertEquals(FilterDecision.Result.KEEP, subject.decide("com.other"));
    }

    @Test
    public void noConfigurationMeansKeepEverything() {
        FilterDecision subject = decision(new HiddenSet(), Collections.<String>emptySet());
        assertEquals(FilterDecision.Result.KEEP, subject.decide("com.anything"));
    }

    @Test
    public void nullDecisionSetMeansKeepEverything() {
        FilterDecision subject = new FilterDecision(null, SELF, null);
        assertEquals(FilterDecision.Result.KEEP, subject.decide("com.anything"));
    }

    // ---------------- 用户维度 ----------------

    @Test
    public void hidesOnlyForCurrentUser() {
        FilterDecision subject = decision(hidden("com.target"), Collections.<String>emptySet());
        assertEquals(FilterDecision.Result.HIDE, subject.decide("com.target", 0, 0));
        assertEquals(FilterDecision.Result.KEEP, subject.decide("com.target", 10, 0));
        assertEquals(FilterDecision.Result.KEEP, subject.decide("com.target", 0, 10));
    }

    // ---------------- 自身保护 ----------------

    @Test
    public void moduleItselfIsNeverHidden() {
        FilterDecision subject = decision(hidden(SELF), Collections.<String>emptySet());
        assertEquals(FilterDecision.Result.KEEP, subject.decide(SELF));
        assertTrue(subject.isProtected(SELF));
    }

    @Test
    public void currentHomeIsNeverHidden() {
        FilterDecision subject = decision(hidden(HOME), Collections.singleton(HOME));
        assertEquals(FilterDecision.Result.KEEP, subject.decide(HOME));
        assertTrue(subject.isProtected(HOME));
    }

    @Test
    public void protectionBeatsHiddenSetEvenForCurrentUser() {
        FilterDecision subject = decision(hidden(SELF, HOME), Collections.singleton(HOME));
        assertEquals(FilterDecision.Result.KEEP, subject.decide(SELF, 0, 0));
        assertEquals(FilterDecision.Result.KEEP, subject.decide(HOME, 0, 0));
    }

    @Test
    public void nullPackageIsProtected() {
        FilterDecision subject = decision(hidden("com.target"), Collections.<String>emptySet());
        assertTrue(subject.isProtected(null));
        assertEquals(FilterDecision.Result.KEEP, subject.decide((String) null));
    }

    // ---------------- 异常回退 ----------------

    @Test
    public void exceptionInProtectedLookupFallsBackToKeep() {
        Set<String> throwing = new AbstractSet<String>() {
            @Override
            public Iterator<String> iterator() {
                return Collections.<String>emptyList().iterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean contains(Object o) {
                throw new IllegalStateException("模拟受保护集合读取失败");
            }
        };
        FilterDecision subject = decision(hidden("com.target"), throwing);
        // 不抛异常，且回退为"不隐藏"。
        assertEquals(FilterDecision.Result.KEEP, subject.decide("com.target"));
    }

    // ---------------- 调用方判定 ----------------

    @Test
    public void onlyTargetLauncherIsRecognised() {
        Set<String> targets = new HashSet<>(Collections.singletonList(HOME));
        assertTrue(FilterDecision.isTargetLauncher(HOME, targets));
        assertFalse(FilterDecision.isTargetLauncher("com.other.launcher", targets));
        assertFalse(FilterDecision.isTargetLauncher(null, targets));
        assertFalse(FilterDecision.isTargetLauncher("", targets));
        assertFalse(FilterDecision.isTargetLauncher(HOME, null));
        assertFalse(FilterDecision.isTargetLauncher(HOME, Collections.<String>emptySet()));
    }
}
