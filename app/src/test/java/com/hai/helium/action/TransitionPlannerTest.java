package com.hai.helium.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.HiddenSet;
import com.hai.helium.managed.FreezeMethod;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class TransitionPlannerTest {

    @Test
    public void iconNeverExposedBeforeFreezeInThreeStepPlan() {
        // Adding stash + freeze -> Step 1 adds stash, Step 2 applies freeze, Step 3 empty
        TransitionPlanner.AppChange addBoth = new TransitionPlanner.AppChange(
                "com.add", false, false, null, true, true, false, false, false, null);
        // Removing stash + unfreeze -> Step 2 undoes freeze, Step 3 removes stash
        TransitionPlanner.AppChange removeBoth = new TransitionPlanner.AppChange(
                "com.remove", true, true, FreezeMethod.DISABLE, false, false, false, false, false, null);
        // Clearing missing -> no Step 2, joins Step 3
        TransitionPlanner.AppChange clearMissing = new TransitionPlanner.AppChange(
                "com.gone", true, true, FreezeMethod.DISABLE, false, false, false, true, true, null);

        TransitionPlanner.Plan plan = TransitionPlanner.plan(Arrays.asList(addBoth, removeBoth, clearMissing));
        assertEquals(1, plan.step1AddStash.size());
        assertEquals("com.add", plan.step1AddStash.get(0).packageName);
        assertEquals(1, plan.step2ApplyFreeze.size());
        assertEquals(1, plan.step2UndoFreeze.size());
        assertEquals(2, plan.step3RemoveStash.size());
        assertEquals(1, plan.clearMissingEntries.size());

        // Step 3 target keeps com.remove if Step 2 failed for com.remove
        HiddenSet baseline = new HiddenSet(Arrays.asList("com.add", "com.remove", "com.gone"));
        HiddenSet step3 = TransitionPlanner.buildStep3Target(
                baseline, plan,
                Collections.singleton("com.remove"),
                Collections.emptySet());
        assertTrue(step3.contains("com.add"));
        assertTrue(step3.contains("com.remove"));
        assertFalse(step3.contains("com.gone"));
    }
}
