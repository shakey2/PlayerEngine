package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Same-process terminal callback ownership with exact CAS and fire-at-most-once semantics. */
public final class CompletionOwnerRegistry {
    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final RecoveryFaultInjector faults;

    public CompletionOwnerRegistry(RecoveryFaultInjector faults) {
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    public boolean registerInactive(UUID ownerKey, Consumer<ChainTicket.TerminalOutcome> callback) {
        Objects.requireNonNull(ownerKey, "ownerKey");
        Objects.requireNonNull(callback, "callback");
        return entries.putIfAbsent(ownerKey, new Entry(callback)) == null;
    }

    public CasResult compareAndSet(UUID ownerKey, OwnerState expected, OwnerState target, UUID attemptId) {
        Objects.requireNonNull(ownerKey, "ownerKey");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(attemptId, "attemptId");
        if (!legal(expected, target)) return CasResult.ILLEGAL;
        Entry entry = entries.get(ownerKey);
        if (entry == null) return CasResult.NOT_FOUND;
        synchronized (entry) {
            if (entry.state != expected) return CasResult.STALE;
            try {
                faults.at(RecoveryFaultInjector.Hook.BEFORE_CALLBACK_CAS, attemptId);
                entry.state = target;
                faults.at(RecoveryFaultInjector.Hook.AFTER_CALLBACK_CAS, attemptId);
                return CasResult.CHANGED;
            } catch (RecoveryFaultInjector.InjectedFault fault) {
                entry.state = expected;
                return CasResult.FAULTED;
            }
        }
    }

    public FireResult fire(
            UUID ownerKey,
            OwnerState expectedOwner,
            ChainTicket.TerminalOutcome outcome,
            UUID attemptId
    ) {
        Objects.requireNonNull(outcome, "outcome");
        Entry entry = entries.get(Objects.requireNonNull(ownerKey, "ownerKey"));
        if (entry == null) return FireResult.NOT_FOUND;
        synchronized (entry) {
            if (entry.state == OwnerState.FIRED) return FireResult.ALREADY_FIRED;
            if (entry.state != expectedOwner) return FireResult.STALE_OWNER;
            try {
                faults.at(RecoveryFaultInjector.Hook.BEFORE_CALLBACK_CAS, attemptId);
                entry.state = OwnerState.FIRED;
                entry.fireCount.incrementAndGet();
                faults.at(RecoveryFaultInjector.Hook.AFTER_CALLBACK_CAS, attemptId);
            } catch (RecoveryFaultInjector.InjectedFault fault) {
                entry.state = expectedOwner;
                return FireResult.FAULTED;
            }
        }
        try {
            entry.callback.accept(outcome);
            return FireResult.FIRED;
        } catch (RuntimeException callbackFailure) {
            return FireResult.FIRED_CALLBACK_FAILED;
        }
    }

    public OwnerState state(UUID ownerKey) {
        Entry entry = entries.get(ownerKey);
        return entry == null ? null : entry.state;
    }

    public int fireCount(UUID ownerKey) {
        Entry entry = entries.get(ownerKey);
        return entry == null ? 0 : entry.fireCount.get();
    }

    public boolean removeInactive(UUID ownerKey) {
        Entry entry = entries.get(ownerKey);
        return entry != null && entry.state == OwnerState.INACTIVE && entries.remove(ownerKey, entry);
    }

    private static boolean legal(OwnerState source, OwnerState target) {
        return switch (source) {
            case INACTIVE -> target == OwnerState.RUNNER_OWNED || target == OwnerState.ABANDONED;
            case RUNNER_OWNED -> target == OwnerState.INACTIVE || target == OwnerState.TICKET_OWNED
                    || target == OwnerState.ABANDONED;
            case TICKET_OWNED -> target == OwnerState.RUNNER_OWNED || target == OwnerState.ABANDONED;
            case FIRED, ABANDONED -> false;
        };
    }

    public enum OwnerState { INACTIVE, RUNNER_OWNED, TICKET_OWNED, FIRED, ABANDONED }
    public enum CasResult { CHANGED, NOT_FOUND, STALE, ILLEGAL, FAULTED }
    public enum FireResult {
        FIRED,
        FIRED_CALLBACK_FAILED,
        ALREADY_FIRED,
        NOT_FOUND,
        STALE_OWNER,
        FAULTED
    }

    private static final class Entry {
        private final Consumer<ChainTicket.TerminalOutcome> callback;
        private final AtomicInteger fireCount = new AtomicInteger();
        private volatile OwnerState state = OwnerState.INACTIVE;

        private Entry(Consumer<ChainTicket.TerminalOutcome> callback) {
            this.callback = callback;
        }
    }
}
