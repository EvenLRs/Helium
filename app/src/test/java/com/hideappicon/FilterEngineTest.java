package com.hideappicon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 列表过滤引擎测试。
 *
 * <p>核心不变量：非目标调用方 / 非当前用户 / 用户身份未知 / 无配置 / 异常，
 * 都必须<b>原样返回同一个列表对象</b>；过滤时不得破坏原始列表。
 */
public class FilterEngineTest {

    private static final String HOME = "com.miui.home";
    private static final String SELF = "com.hideappicon";
    private static final Set<String> TARGETS = new HashSet<>(Collections.singletonList(HOME));

    private static final FilterEngine.PackageNameResolver<String> IDENTITY = new FilterEngine.PackageNameResolver<String>() {
        @Override
        public String packageNameOf(String item) {
            return item;
        }
    };

    private static FilterDecision decision(String... hidden) {
        return new FilterDecision(new HiddenSet(Arrays.asList(hidden)), SELF,
                Collections.singleton(HOME));
    }

    private static List<String> list(String... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    // ---------------- 非目标调用方 ----------------

    @Test
    public void nonTargetCallerIsUntouched() {
        List<String> original = list("com.target", "com.other");
        List<String> result = FilterEngine.filterForCaller(
                original, "com.other.launcher", TARGETS, 0, 0, IDENTITY, decision("com.target"));
        assertSame("非目标调用方必须原样返回", original, result);
        assertEquals(list("com.target", "com.other"), result);
    }

    @Test
    public void unknownCallerIsUntouched() {
        List<String> original = list("com.target");
        assertSame(original, FilterEngine.filterForCaller(
                original, null, TARGETS, 0, 0, IDENTITY, decision("com.target")));
        assertSame(original, FilterEngine.filterForCaller(
                original, "", TARGETS, 0, 0, IDENTITY, decision("com.target")));
    }

    // ---------------- 用户维度 ----------------

    @Test
    public void otherUserIsUntouched() {
        List<String> original = list("com.target");
        assertSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, 10, 0, IDENTITY, decision("com.target")));
    }

    @Test
    public void unknownUserIdIsUntouched() {
        List<String> original = list("com.target");
        assertSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, null, 0, IDENTITY, decision("com.target")));
        assertSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, 0, null, IDENTITY, decision("com.target")));
        assertSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, null, null, IDENTITY, decision("com.target")));
    }

    @Test
    public void currentUserIsFiltered() {
        List<String> original = list("com.target", "com.keep");
        List<String> result = FilterEngine.filterForCaller(
                original, HOME, TARGETS, 0, 0, IDENTITY, decision("com.target"));
        assertNotSame(original, result);
        assertEquals(list("com.keep"), result);
    }

    @Test
    public void userIdentityIsComparedByEqualsNotByType() {
        // 运行时用 UserHandle，测试里用任意实现了 equals 的对象，行为必须一致。
        List<String> original = list("com.target");
        assertNotSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, "user-0", "user-0", IDENTITY, decision("com.target")));
        assertSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, "user-0", "user-10", IDENTITY, decision("com.target")));
    }

    // ---------------- 过滤行为 ----------------

    @Test
    public void noConfigurationReturnsSameObject() {
        List<String> original = list("com.target");
        assertSame(original, FilterEngine.filterForCaller(
                original, HOME, TARGETS, 0, 0, IDENTITY, decision()));
        assertSame(original, FilterEngine.filter(
                original, IDENTITY, decision()));
    }

    @Test
    public void nullDecisionReturnsSameObject() {
        List<String> original = list("com.target");
        assertSame(original, FilterEngine.filter(original, IDENTITY, null));
    }

    @Test
    public void emptyOrNullListReturnsSameObject() {
        List<String> empty = new ArrayList<>();
        assertSame(empty, FilterEngine.filter(empty, IDENTITY, decision("com.target")));
        assertNull(FilterEngine.filter((List<String>) null, IDENTITY, decision("com.target")));
    }

    @Test
    public void originalListIsNeverModified() {
        List<String> original = list("com.target", "com.keep");
        List<String> snapshot = list("com.target", "com.keep");
        List<String> result = FilterEngine.filter(original, IDENTITY, decision("com.target"));
        assertEquals("原始列表必须保持不变", snapshot, original);
        assertEquals(list("com.keep"), result);
    }

    @Test
    public void selfAndHomeAreNeverFiltered() {
        List<String> original = list(SELF, HOME, "com.target");
        List<String> result = FilterEngine.filter(original, IDENTITY, decision(SELF, HOME, "com.target"));
        assertEquals(list(SELF, HOME), result);
    }

    @Test
    public void unchangedResultKeepsIdentity() {
        List<String> original = list("com.keep1", "com.keep2");
        assertSame(original, FilterEngine.filter(original, IDENTITY, decision("com.target")));
    }

    // ---------------- 异常回退 ----------------

    @Test
    public void resolverExceptionKeepsThatItemOnly() {
        List<String> original = list("com.boom", "com.target", "com.keep");
        FilterEngine.PackageNameResolver<String> resolver = new FilterEngine.PackageNameResolver<String>() {
            @Override
            public String packageNameOf(String item) {
                if ("com.boom".equals(item)) {
                    throw new IllegalStateException("模拟解析失败");
                }
                return item;
            }
        };
        List<String> result = FilterEngine.filter(original, resolver, decision("com.target"));
        assertEquals(list("com.boom", "com.keep"), result);
    }

    @Test
    public void nullResolverKeepsEverything() {
        List<String> original = list("com.target");
        assertSame(original, FilterEngine.filter(original, null, decision("com.target")));
    }

    @Test
    public void nullItemsAreKept() {
        List<String> original = new ArrayList<>(Arrays.asList("com.target", null));
        List<String> result = FilterEngine.filter(original, IDENTITY, decision("com.target"));
        assertEquals(1, result.size());
        assertNull(result.get(0));
    }
}
