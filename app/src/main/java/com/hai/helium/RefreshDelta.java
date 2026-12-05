package com.hai.helium;

import java.util.LinkedHashSet;
import java.util.Set;

final class RefreshDelta {
    private RefreshDelta() {}

    static Set<String> between(Set<String> previous, Set<String> current) {
        Set<String> changed = new LinkedHashSet<>(previous);
        for (String pkg : current) {
            if (!changed.add(pkg)) {
                changed.remove(pkg);
            }
        }
        return changed;
    }
}
