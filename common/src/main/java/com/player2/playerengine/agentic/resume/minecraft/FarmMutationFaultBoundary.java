package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import java.util.Objects;
import java.util.UUID;

/** Typed farm mutation crash boundary. It is inert unless an injector is explicitly supplied. */
public final class FarmMutationFaultBoundary {
    private final UUID attemptId;
    private final RecoveryFaultInjector faults;

    public FarmMutationFaultBoundary(UUID attemptId, RecoveryFaultInjector faults) {
        this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    public void before(Kind kind) {
        invoke(Objects.requireNonNull(kind, "kind").beforeHook());
    }

    public void after(Kind kind) {
        invoke(Objects.requireNonNull(kind, "kind").afterHook());
    }

    public UUID attemptId() {
        return attemptId;
    }

    private void invoke(RecoveryFaultInjector.Hook hook) {
        try {
            faults.at(hook, attemptId);
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            throw new InjectedFarmMutationFault(fault.hook(), fault.attemptId());
        }
    }

    public enum Kind {
        CLEAR(RecoveryFaultInjector.Hook.BEFORE_FARM_CLEAR,
                RecoveryFaultInjector.Hook.AFTER_FARM_CLEAR),
        FILL(RecoveryFaultInjector.Hook.BEFORE_FARM_FILL,
                RecoveryFaultInjector.Hook.AFTER_FARM_FILL),
        OPEN_CENTER(RecoveryFaultInjector.Hook.BEFORE_FARM_OPEN_CENTER,
                RecoveryFaultInjector.Hook.AFTER_FARM_OPEN_CENTER),
        REPAIR_BREAK(RecoveryFaultInjector.Hook.BEFORE_FARM_REPAIR_BREAK,
                RecoveryFaultInjector.Hook.AFTER_FARM_REPAIR_BREAK),
        REPAIR_FILL(RecoveryFaultInjector.Hook.BEFORE_FARM_REPAIR_FILL,
                RecoveryFaultInjector.Hook.AFTER_FARM_REPAIR_FILL),
        PLACE_WATER(RecoveryFaultInjector.Hook.BEFORE_FARM_PLACE_WATER,
                RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER),
        TILL(RecoveryFaultInjector.Hook.BEFORE_FARM_TILL,
                RecoveryFaultInjector.Hook.AFTER_FARM_TILL),
        COMMIT(RecoveryFaultInjector.Hook.BEFORE_FARM_COMMIT,
                RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT);

        private final RecoveryFaultInjector.Hook beforeHook;
        private final RecoveryFaultInjector.Hook afterHook;

        Kind(RecoveryFaultInjector.Hook beforeHook, RecoveryFaultInjector.Hook afterHook) {
            this.beforeHook = beforeHook;
            this.afterHook = afterHook;
        }

        public RecoveryFaultInjector.Hook beforeHook() { return beforeHook; }

        public RecoveryFaultInjector.Hook afterHook() { return afterHook; }
    }

    /** Closed typed signal used only when a deterministic injector is armed. */
    public static final class InjectedFarmMutationFault extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final RecoveryFaultInjector.Hook hook;
        private final UUID attemptId;

        private InjectedFarmMutationFault(RecoveryFaultInjector.Hook hook, UUID attemptId) {
            super("injected_" + Objects.requireNonNull(hook, "hook").name().toLowerCase());
            this.hook = hook;
            this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
        }

        public RecoveryFaultInjector.Hook hook() { return hook; }

        public UUID attemptId() { return attemptId; }
    }
}
