package com.player2.playerengine.agentic.resume.minecraft;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** Identity-scoped server runtime owner which permanently seals a stopped server key. */
final class RecoveryServerRuntimeRegistry<S, R> {
    private final Map<S, R> active = new IdentityHashMap<>();
    private final ReferenceQueue<S> stoppedQueue = new ReferenceQueue<>();
    private final Set<IdentityWeakReference<S>> stopped = new HashSet<>();

    synchronized R establish(S server, Function<? super S, ? extends R> factory) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(factory, "factory");
        drainStaleStoppedEntries();
        if (stopped.contains(IdentityWeakReference.lookup(server))) return null;
        R existing = active.get(server);
        if (existing != null) return existing;
        R created = Objects.requireNonNull(factory.apply(server), "server recovery runtime");
        active.put(server, created);
        return created;
    }

    synchronized R get(S server) {
        return server == null ? null : active.get(server);
    }

    synchronized List<R> snapshot() {
        return List.copyOf(active.values());
    }

    synchronized void stop(S server, R expected) {
        Objects.requireNonNull(server, "server");
        drainStaleStoppedEntries();
        stopped.add(IdentityWeakReference.queued(server, stoppedQueue));
        if (expected == null) active.remove(server);
        else active.remove(server, expected);
    }

    synchronized int stoppedEntryCountForTest() {
        drainStaleStoppedEntries();
        return stopped.size();
    }

    synchronized boolean clearAndEnqueueStoppedEntryForTest(S server) {
        for (IdentityWeakReference<S> reference : stopped) {
            if (reference.get() != server) continue;
            reference.clear();
            return reference.enqueue();
        }
        return false;
    }

    synchronized int drainStoppedEntriesForTest() {
        return drainStaleStoppedEntries();
    }

    private int drainStaleStoppedEntries() {
        int removed = 0;
        java.lang.ref.Reference<? extends S> stale;
        while ((stale = stoppedQueue.poll()) != null) {
            if (stopped.remove(stale)) removed++;
        }
        return removed;
    }

    private static final class IdentityWeakReference<T> extends WeakReference<T> {
        private final int identityHash;

        private IdentityWeakReference(T referent, ReferenceQueue<T> queue) {
            super(Objects.requireNonNull(referent, "referent"), queue);
            identityHash = System.identityHashCode(referent);
        }

        private static <T> IdentityWeakReference<T> queued(T referent, ReferenceQueue<T> queue) {
            return new IdentityWeakReference<>(referent, Objects.requireNonNull(queue, "queue"));
        }

        private static <T> IdentityWeakReference<T> lookup(T referent) {
            return new IdentityWeakReference<>(referent, null);
        }

        @Override public int hashCode() {
            return identityHash;
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof IdentityWeakReference<?> reference)) return false;
            Object referent = get();
            return referent != null && referent == reference.get();
        }
    }
}
