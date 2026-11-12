package com.player2.playerengine.gate;

/**
 * Starts the staging-only part of the engine when the build has one (mod backlog M12). Staging builds compile the
 * {@code staging-only/} folder in, which holds {@value #ENTRY}; the public build has no such class, so this does
 * nothing there. Nothing else in the public code knows what the staging part does.
 */
public final class StagingExtensions {
    static final String ENTRY = "com.player2.playerengine.staging.PlayerEngineStaging";
    private static boolean started;

    private StagingExtensions() {
    }

    /** Idempotent. Called from the engine's static start, where lifecycle listeners register first. */
    public static synchronized void initialize() {
        if (started) {
            return;
        }
        started = true;
        Class<?> entry;
        try {
            entry = Class.forName(ENTRY, true, StagingExtensions.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return; // public build: nothing to start
        }
        try {
            entry.getMethod("initialize").invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The staging part of PlayerEngine failed to start", e);
        }
    }
}
