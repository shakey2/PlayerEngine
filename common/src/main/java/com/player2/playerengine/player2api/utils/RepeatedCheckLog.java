package com.player2.playerengine.player2api.utils;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Remembers the last logged state per key, so a check that runs every few seconds writes a line only when
 * something changes. It decides only what is logged, never what a check returns. Thread-safe.
 */
public final class RepeatedCheckLog {
    private final Map<Object, String> lastStates = new ConcurrentHashMap<>();

    /** Records {@code state} for {@code key}; true when it differs from the recorded one (or there was none). */
    public boolean isNews(Object key, String state) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(state, "state");
        return !state.equals(lastStates.put(key, state));
    }

    /** Drops the recorded state of {@code key}, so its next state is news again. */
    public void forget(Object key) {
        lastStates.remove(Objects.requireNonNull(key, "key"));
    }

    public void clear() {
        lastStates.clear();
    }
}
