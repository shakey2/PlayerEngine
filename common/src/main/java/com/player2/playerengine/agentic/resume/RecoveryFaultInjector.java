package com.player2.playerengine.agentic.resume;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Deterministic, typed fault boundary. Production uses {@link #NONE}; no exception text is persisted. */
@FunctionalInterface
public interface RecoveryFaultInjector {
    RecoveryFaultInjector NONE = (hook, attemptId) -> {};

    void at(Hook hook, UUID attemptId) throws InjectedFault;

    enum Hook {
        BEFORE_TICKET_WRITE,
        AFTER_TICKET_FSYNC,
        AFTER_TICKET_REPLACE,
        BEFORE_TICKET_ACK,
        AFTER_TICKET_ACK,
        BEFORE_CALLBACK_CAS,
        AFTER_CALLBACK_CAS,
        BEFORE_LEASE_ACQUIRE,
        AFTER_LEASE_ACQUIRE,
        BEFORE_LEASE_RELEASE,
        AFTER_LEASE_RELEASE,
        BEFORE_LIVE_OWNER_ACQUIRE,
        AFTER_LIVE_OWNER_ACQUIRE,
        BEFORE_LIVE_OWNER_RELEASE,
        AFTER_LIVE_OWNER_RELEASE,
        BEFORE_GATED_ROOT_INSTALL,
        AFTER_GATED_ROOT_INSTALL,
        BEFORE_GATED_ROOT_DETACH,
        AFTER_GATED_ROOT_DETACH,
        BEFORE_REACTION_INSTALL,
        AFTER_REACTION_INSTALL,
        BEFORE_REACTION_TERMINAL,
        AFTER_REACTION_TERMINAL,
        BEFORE_RECOVERED_TASK_INSTALL,
        AFTER_RECOVERED_TASK_INSTALL,
        BEFORE_MUTATION_GATE_OPEN,
        AFTER_MUTATION_GATE_OPEN,
        BEFORE_INVENTORY_DEBIT,
        AFTER_INVENTORY_DEBIT,
        BEFORE_INVENTORY_CREDIT,
        AFTER_INVENTORY_CREDIT,
        AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP,
        BEFORE_HISTORY_RECEIPT_APPEND,
        AFTER_HISTORY_RECEIPT_APPEND,
        BEFORE_OUTBOX_ACK,
        AFTER_OUTBOX_ACK,
        BEFORE_TERMINAL_CLAIM_CAS,
        AFTER_TERMINAL_CLAIM_CAS,
        BEFORE_STEP_ACTIVATION_INSTALL,
        AFTER_STEP_ACTIVATION_INSTALL,
        BEFORE_FARM_CLEAR,
        AFTER_FARM_CLEAR,
        BEFORE_FARM_FILL,
        AFTER_FARM_FILL,
        BEFORE_FARM_OPEN_CENTER,
        AFTER_FARM_OPEN_CENTER,
        BEFORE_FARM_REPAIR_BREAK,
        AFTER_FARM_REPAIR_BREAK,
        BEFORE_FARM_REPAIR_FILL,
        AFTER_FARM_REPAIR_FILL,
        BEFORE_FARM_PLACE_WATER,
        AFTER_FARM_PLACE_WATER,
        BEFORE_FARM_TILL,
        AFTER_FARM_TILL,
        BEFORE_FARM_COMMIT,
        AFTER_FARM_COMMIT
    }

    /** Exception exposes only the controlled hook token and stable attempt id. */
    final class InjectedFault extends Exception {
        private static final long serialVersionUID = 1L;
        private final Hook hook;
        private final UUID attemptId;

        public InjectedFault(Hook hook, UUID attemptId) {
            super("injected_" + Objects.requireNonNull(hook, "hook").name().toLowerCase());
            this.hook = hook;
            this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
        }

        public Hook hook() {
            return hook;
        }

        public UUID attemptId() {
            return attemptId;
        }
    }

    /** One-shot injector used only by deterministic self-tests/runtime test hooks. */
    final class OneShot implements RecoveryFaultInjector {
        private final Set<Hook> armed;
        private final Set<Hook> observed = ConcurrentHashMap.newKeySet();

        public OneShot(Set<Hook> armed) {
            Objects.requireNonNull(armed, "armed");
            this.armed = armed.isEmpty() ? EnumSet.noneOf(Hook.class) : EnumSet.copyOf(armed);
        }

        @Override
        public void at(Hook hook, UUID attemptId) throws InjectedFault {
            Objects.requireNonNull(hook, "hook");
            Objects.requireNonNull(attemptId, "attemptId");
            observed.add(hook);
            if (armed.remove(hook)) throw new InjectedFault(hook, attemptId);
        }

        public boolean observed(Hook hook) {
            return observed.contains(hook);
        }
    }
}
