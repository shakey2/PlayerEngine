package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import java.util.Objects;
import java.util.UUID;

/** Typed, one-shot pilot boundary offered only after a real gather scan or verified pickup. */
public final class GatherRecoveryPilotBoundary {
    private final UUID attemptId;
    private final RecoveryFaultInjector faults;
    private boolean emitted;

    public GatherRecoveryPilotBoundary(UUID attemptId, RecoveryFaultInjector faults) {
        this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    /** Offers the typed boundary at most once for this physical task/attempt. */
    public void afterScanOrVerifiedPickup() {
        if (emitted) return;
        emitted = true;
        try {
            faults.at(RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP, attemptId);
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            throw new InjectedGatherBoundaryFault(fault.hook(), fault.attemptId());
        }
    }

    public UUID attemptId() {
        return attemptId;
    }

    /** Closed typed signal used only when a deterministic injector is armed. */
    public static final class InjectedGatherBoundaryFault extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final RecoveryFaultInjector.Hook hook;
        private final UUID attemptId;

        private InjectedGatherBoundaryFault(RecoveryFaultInjector.Hook hook, UUID attemptId) {
            super("injected_" + Objects.requireNonNull(hook, "hook").name().toLowerCase());
            this.hook = hook;
            this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
        }

        public RecoveryFaultInjector.Hook hook() { return hook; }

        public UUID attemptId() { return attemptId; }
    }
}
