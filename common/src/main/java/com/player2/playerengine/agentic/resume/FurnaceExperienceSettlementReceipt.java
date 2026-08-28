package com.player2.playerengine.agentic.resume;

import java.util.Objects;

/**
 * Bounded durable evidence for one physical furnace-output withdrawal.
 *
 * <p>The receipt intentionally contains no exception, log, or player text.  The prepared intent
 * stores {@link Phase#ARMED} before the output lock can mutate the furnace; all other phases are
 * terminal and may not be replayed.</p>
 */
public record FurnaceExperienceSettlementReceipt(Phase phase, Evidence evidence) {
    public FurnaceExperienceSettlementReceipt {
        Objects.requireNonNull(phase, "settlement phase");
        Objects.requireNonNull(evidence, "settlement evidence");
        if (phase.evidence() != evidence) {
            throw new IllegalArgumentException("settlement evidence does not match phase");
        }
    }

    public static FurnaceExperienceSettlementReceipt notDue() {
        return of(Phase.NOT_DUE, Evidence.NONE);
    }

    public static FurnaceExperienceSettlementReceipt inapplicableNoPort() {
        return of(Phase.INAPPLICABLE_NO_PORT, Evidence.NO_PORT);
    }

    public static FurnaceExperienceSettlementReceipt armed() {
        return of(Phase.ARMED, Evidence.PREPARED_BEFORE_MUTATION);
    }

    public static FurnaceExperienceSettlementReceipt noItemEffect() {
        return of(Phase.NO_ITEM_EFFECT, Evidence.NO_POSITIVE_TRANSFER);
    }

    public static FurnaceExperienceSettlementReceipt ledgerPreserved() {
        return of(Phase.LEDGER_PRESERVED, Evidence.NATIVE_HELPER_FAILED);
    }

    public static FurnaceExperienceSettlementReceipt applied() {
        return of(Phase.APPLIED, Evidence.REWARD_APPLIED);
    }

    public static FurnaceExperienceSettlementReceipt released() {
        return of(Phase.RELEASED, Evidence.REWARD_RELEASED_TO_WORLD);
    }

    public static FurnaceExperienceSettlementReceipt zero() {
        return of(Phase.ZERO, Evidence.ZERO_CAPTURED);
    }

    public static FurnaceExperienceSettlementReceipt ambiguous() {
        return of(Phase.AMBIGUOUS, Evidence.POSSIBLE_MUTATION);
    }

    private static FurnaceExperienceSettlementReceipt of(Phase phase, Evidence evidence) {
        return new FurnaceExperienceSettlementReceipt(phase, evidence);
    }

    public boolean terminal() {
        return phase != Phase.ARMED;
    }

    public boolean canAdvanceTo(FurnaceExperienceSettlementReceipt next) {
        Objects.requireNonNull(next, "next settlement receipt");
        if (equals(next)) return true;
        if (terminal()) return false;
        return switch (next.phase()) {
            case INAPPLICABLE_NO_PORT, NO_ITEM_EFFECT, LEDGER_PRESERVED,
                    APPLIED, RELEASED, ZERO, AMBIGUOUS -> true;
            case NOT_DUE, ARMED -> false;
        };
    }

    public enum Phase {
        NOT_DUE(Evidence.NONE),
        INAPPLICABLE_NO_PORT(Evidence.NO_PORT),
        ARMED(Evidence.PREPARED_BEFORE_MUTATION),
        NO_ITEM_EFFECT(Evidence.NO_POSITIVE_TRANSFER),
        LEDGER_PRESERVED(Evidence.NATIVE_HELPER_FAILED),
        APPLIED(Evidence.REWARD_APPLIED),
        RELEASED(Evidence.REWARD_RELEASED_TO_WORLD),
        ZERO(Evidence.ZERO_CAPTURED),
        AMBIGUOUS(Evidence.POSSIBLE_MUTATION);

        private final Evidence evidence;

        Phase(Evidence evidence) {
            this.evidence = evidence;
        }

        private Evidence evidence() {
            return evidence;
        }
    }

    /** Closed evidence vocabulary; no arbitrary diagnostic text may enter durable state. */
    public enum Evidence {
        NONE,
        NO_PORT,
        PREPARED_BEFORE_MUTATION,
        NO_POSITIVE_TRANSFER,
        NATIVE_HELPER_FAILED,
        REWARD_APPLIED,
        REWARD_RELEASED_TO_WORLD,
        ZERO_CAPTURED,
        POSSIBLE_MUTATION
    }
}
