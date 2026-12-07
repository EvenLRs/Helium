package com.hai.helium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.ActivityNotFoundException;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class AppLauncherTest {
    private static final String OLD = "com.example/.OldAlias";
    private static final String CURRENT = "com.example/.CurrentAlias";

    @Test
    public void successfulCachedLaunchDoesNotQueryAgain() {
        List<String> attempted = new ArrayList<>();
        assertTrue(AppLauncher.open(CURRENT, () -> {
            throw new AssertionError("The cached entry opened successfully");
        }, attempted::add));
        assertEquals(List.of(CURRENT), attempted);
    }

    @Test
    public void staleCachedAliasRequeriesAndOpensCurrentAlias() {
        List<String> attempted = new ArrayList<>();
        assertTrue(AppLauncher.open(OLD, () -> CURRENT, component -> {
            attempted.add(component);
            if (OLD.equals(component)) {
                throw new ActivityNotFoundException();
            }
            return true;
        }));
        assertEquals(List.of(OLD, CURRENT), attempted);
    }

    @Test
    public void noCachedEntryQueriesCurrentEntryBeforeLaunching() {
        List<String> attempted = new ArrayList<>();
        assertTrue(AppLauncher.open(null, () -> CURRENT, attempted::add));
        assertEquals(List.of(CURRENT), attempted);
    }

    @Test
    public void freshShortcutEntryCanAlsoBecomeUnavailableBeforeLaunch() {
        AtomicInteger queries = new AtomicInteger();
        List<String> attempted = new ArrayList<>();
        assertTrue(AppLauncher.open(null, () -> queries.getAndIncrement() == 0 ? OLD : CURRENT, component -> {
            attempted.add(component);
            if (OLD.equals(component)) {
                throw new SecurityException();
            }
            return true;
        }));
        assertEquals(List.of(OLD, CURRENT), attempted);
        assertEquals(2, queries.get());
    }

    @Test
    public void vanishedAliasWithNoReplacementReportsNoEntry() {
        List<String> attempted = new ArrayList<>();
        assertFalse(AppLauncher.open(OLD, () -> null, component -> {
            attempted.add(component);
            throw new ActivityNotFoundException();
        }));
        assertEquals(List.of(OLD), attempted);
    }

    @Test
    public void noEligibleEntryNeverAttemptsToStartAnActivity() {
        assertFalse(AppLauncher.open(null, () -> null, component -> {
            throw new AssertionError("Unexpected startup attempt");
        }));
    }

    @Test
    public void failureAfterRefreshPropagatesToTheCaller() {
        List<String> attempted = new ArrayList<>();
        assertThrows(ActivityNotFoundException.class, () -> AppLauncher.open(OLD, () -> CURRENT, component -> {
            attempted.add(component);
            throw new ActivityNotFoundException();
        }));
        assertEquals(List.of(OLD, CURRENT), attempted);
    }
}
