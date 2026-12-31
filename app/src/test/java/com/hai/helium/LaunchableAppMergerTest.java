package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.List;
import java.util.stream.Collectors;

public class LaunchableAppMergerTest {
    @Test
    public void includesLauncherOnlyPackages() {
        assertEquals(List.of("com.example", "com.termux"), packages(LaunchableAppMerger.merge(
                List.of(entry("com.example", "Main", "Example")),
                List.of(entry("com.termux", "Home", "Termux")))));
    }

    @Test
    public void mergesDuplicateComponentsAcrossSources() {
        var home = entry("com.example", "Main", "Example");
        assertEquals(List.of("com.example/Main"),
                LaunchableAppMerger.merge(List.of(home, home), List.of(home)).get(0).components);
    }

    @Test
    public void preservesComponentOrder() {
        var apps = LaunchableAppMerger.merge(
                List.of(entry("com.example", "Main", "Example"), entry("com.example", "Other", null)),
                List.of(entry("com.example", "Third", null), entry("com.example", "Main", null)));
        assertEquals(List.of("com.example/Main", "com.example/Other", "com.example/Third"),
                apps.get(0).components);
    }

    @Test
    public void usesPmThenLauncherThenPackageForLabels() {
        var apps = LaunchableAppMerger.merge(
                List.of(entry("a", "Main", "Alpha"), entry("b", "Main", ""), entry("c", "Main", null)),
                List.of(entry("a", "Main", "Different"), entry("b", "Main", "Beta")));
        assertEquals(List.of("Alpha", "Beta", "c"),
                apps.stream().map(app -> app.label).collect(Collectors.toList()));
    }

    @Test
    public void acceptsEmptyOrMissingSources() {
        var source = List.of(entry("a", "Main", null));
        assertEquals(List.of("a"), packages(LaunchableAppMerger.merge(null, source)));
        assertEquals(List.of("a"), packages(LaunchableAppMerger.merge(source, null)));
        assertEquals(List.of("a"), packages(LaunchableAppMerger.merge(List.of(), source)));
        assertEquals(List.of(), packages(LaunchableAppMerger.merge(null, null)));
    }

    @Test
    public void sortsByLabelThenPackage() {
        assertEquals(List.of("x", "a", "z"), packages(LaunchableAppMerger.merge(
                List.of(entry("z", "Main", "Zeta"), entry("x", "Main", "Alpha")),
                List.of(entry("a", "Main", "zeta")))));
    }

    @Test
    public void excludesSyntheticDetailsWithoutRemovingRealLauncherEntries() {
        var apps = LaunchableAppMerger.merge(null, List.of(
                entry("com.hidden", "android.app.AppDetailsActivity", "Hidden"),
                entry("com.example", "android.app.AppDetailsActivity", "Synthetic"),
                entry("com.example", "Main", "Example")));
        assertEquals(List.of("com.example"), packages(apps));
        assertEquals(List.of("com.example/Main"), apps.get(0).components);
        assertEquals("Example", apps.get(0).label);
    }

    @Test
    public void selectsEnabledAliasEvenWhenDisabledAliasSortsFirst() {
        var apps = LaunchableAppMerger.merge(
                List.of(new LaunchableAppMerger.Entry("com.example", "AOldAlias", "Example", false),
                        new LaunchableAppMerger.Entry("com.example", "ZCurrentAlias", null, false)),
                List.of(entry("com.example", "ZCurrentAlias", null)));
        assertEquals(List.of("com.example/ZCurrentAlias"), apps.get(0).components);
        assertEquals("com.example/ZCurrentAlias",
                LaunchEntryResolver.choose(apps.get(0).components, null));
    }

    @Test
    public void retainsUnavailablePackagesForManagementWithoutAStartupCandidate() {
        var apps = LaunchableAppMerger.merge(
                List.of(new LaunchableAppMerger.Entry("com.frozen", "Main", "Frozen", false)),
                List.of(entry("com.frozen", "android.app.AppDetailsActivity", "Synthetic")));
        assertEquals(List.of("com.frozen"), packages(apps));
        assertEquals("Frozen", apps.get(0).label);
        assertNull(LaunchEntryResolver.choose(apps.get(0).components, null));
    }

    @Test
    public void usesEnabledPmAliasWhenLauncherAppsIsUnavailable() {
        var apps = LaunchableAppMerger.merge(
                List.of(new LaunchableAppMerger.Entry("com.example", "AOldAlias", "Example", false),
                        entry("com.example", "ZCurrentAlias", null)), null);
        assertEquals("com.example/ZCurrentAlias",
                LaunchEntryResolver.choose(apps.get(0).components, null));
    }

    private static LaunchableAppMerger.Entry entry(String pkg, String activity, String label) {
        return new LaunchableAppMerger.Entry(pkg, activity, label);
    }

    private static List<String> packages(List<LaunchableAppMerger.Merged> apps) {
        return apps.stream().map(app -> app.pkg).collect(Collectors.toList());
    }
}
