package com.player2.playerengine.player2api;

/**
 * Self-test helper: a synthetic {@link JoulesCache.JoulesSnapshot} that never touches the live cache. Lives in
 * the test source set so production code keeps no public snapshot factory.
 */
public final class JoulesSnapshotFixtures {
    private JoulesSnapshotFixtures() {
    }

    /** A snapshot refreshed now with the given balance and patron tier ({@code ""} or null = not a patron). */
    public static JoulesCache.JoulesSnapshot snapshot(long joulesDisplay, String patronTier) {
        return new JoulesCache.JoulesSnapshot(joulesDisplay, patronTier != null ? patronTier : "", "selftest");
    }
}
