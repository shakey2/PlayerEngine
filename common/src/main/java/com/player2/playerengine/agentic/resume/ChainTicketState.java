package com.player2.playerengine.agentic.resume;

import java.util.EnumSet;
import java.util.Set;

/** Frozen, exhaustive persisted lifecycle for a version-1 chain ticket. */
public enum ChainTicketState {
    PLAN_ACCEPTING(false, false),
    RUNNING(true, false),
    QUIESCING(false, false),
    HANDOFF_PREPARED(false, false),
    HANDOFF_OWNED(false, false),
    INTERRUPTION_ACTIVE(false, false),
    PENDING_CASH_IN(false, false),
    VALIDATING(false, false),
    WAITING_CONTEXT(false, false),
    RESUME_READY(false, false),
    RECOVERY_PLANNED(false, false),
    REACQUIRING(true, false),
    REPLAYING(true, false),
    COMPLETING(false, false),
    SUCCEEDED(false, true),
    FAILED(false, true),
    CANCELLED(false, true),
    ORPHANED(false, true),
    QUARANTINED(false, true);

    private final boolean mutating;
    private final boolean terminal;

    ChainTicketState(boolean mutating, boolean terminal) {
        this.mutating = mutating;
        this.terminal = terminal;
    }

    public boolean isMutating() {
        return mutating;
    }

    public boolean isTerminal() {
        return terminal;
    }

    /** Only this state may be offered to a cash-in coordinator or acquire a new persisted lease. */
    public boolean isCashInLeaseable() {
        return this == PENDING_CASH_IN;
    }

    /** State updates that do not change the enum are journal revisions, not state transitions. */
    public boolean canTransitionTo(ChainTicketState target) {
        return target != this && legalTargets(this).contains(target);
    }

    public StartupDisposition startupDisposition() {
        return switch (this) {
            case PLAN_ACCEPTING -> StartupDisposition.FAIL_BEFORE_START;
            case RUNNING, QUIESCING, HANDOFF_PREPARED, HANDOFF_OWNED, INTERRUPTION_ACTIVE,
                    PENDING_CASH_IN, VALIDATING, WAITING_CONTEXT, RESUME_READY,
                    RECOVERY_PLANNED, REACQUIRING, REPLAYING -> StartupDisposition.ORPHAN;
            case COMPLETING -> StartupDisposition.FINALIZE_IF_COMPLETE;
            case SUCCEEDED, FAILED, CANCELLED, ORPHANED, QUARANTINED -> StartupDisposition.KEEP_IMMUTABLE;
        };
    }

    /** Explicit table: there is intentionally no catch-all transition in executable code. */
    public static Set<ChainTicketState> legalTargets(ChainTicketState source) {
        return switch (source) {
            case PLAN_ACCEPTING -> EnumSet.of(RUNNING, FAILED, CANCELLED);
            case RUNNING -> EnumSet.of(QUIESCING, COMPLETING, FAILED, CANCELLED);
            case QUIESCING -> EnumSet.of(HANDOFF_PREPARED, FAILED, CANCELLED);
            case HANDOFF_PREPARED -> EnumSet.of(HANDOFF_OWNED, FAILED, CANCELLED);
            case HANDOFF_OWNED -> EnumSet.of(INTERRUPTION_ACTIVE, FAILED, CANCELLED);
            case INTERRUPTION_ACTIVE -> EnumSet.of(PENDING_CASH_IN, FAILED, CANCELLED);
            case PENDING_CASH_IN -> EnumSet.of(VALIDATING, FAILED, CANCELLED, ORPHANED);
            case VALIDATING -> EnumSet.of(WAITING_CONTEXT, RESUME_READY, RECOVERY_PLANNED, FAILED, CANCELLED);
            case WAITING_CONTEXT -> EnumSet.of(VALIDATING, FAILED, CANCELLED);
            case RESUME_READY -> EnumSet.of(WAITING_CONTEXT, RUNNING, FAILED, CANCELLED);
            case RECOVERY_PLANNED -> EnumSet.of(
                    WAITING_CONTEXT, REACQUIRING, REPLAYING, FAILED, CANCELLED);
            case REACQUIRING -> EnumSet.of(VALIDATING, QUIESCING, FAILED, CANCELLED);
            case REPLAYING -> EnumSet.of(VALIDATING, QUIESCING, FAILED, CANCELLED);
            case COMPLETING -> EnumSet.of(SUCCEEDED, FAILED, CANCELLED);
            case SUCCEEDED, FAILED, CANCELLED, ORPHANED, QUARANTINED -> EnumSet.noneOf(ChainTicketState.class);
        };
    }

    public enum StartupDisposition {
        FAIL_BEFORE_START,
        ORPHAN,
        FINALIZE_IF_COMPLETE,
        KEEP_IMMUTABLE
    }
}
