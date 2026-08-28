package com.player2.playerengine.commands;

import java.util.ArrayList;
import java.util.List;

/** Pure property gate shared by registration and command-surface self-tests. */
public final class RecoveryCommandPolicy {
    public static final String TEST_HOOKS_PROPERTY = "playerengine.recovery.testHooks";

    private RecoveryCommandPolicy() {}

    public static boolean testHooksEnabled(String propertyValue) {
        return Boolean.parseBoolean(propertyValue);
    }

    public static boolean includesRecoveryTestTree(boolean testHooksEnabled) {
        return testHooksEnabled;
    }

    /** Canonical literal-leaf contract; argument placeholders are intentionally omitted. */
    public static List<String> leafPaths(boolean testHooksEnabled) {
        List<String> paths = new ArrayList<>(List.of(
                "tasks tickets list",
                "tasks tickets inspect",
                "tasks tickets cancel",
                "tasks tickets adopt prepare",
                "tasks tickets adopt confirm"));
        if (testHooksEnabled) {
            paths.add("tasks recovery-test prepare");
            paths.add("tasks recovery-test confirm");
        }
        return List.copyOf(paths);
    }
}
