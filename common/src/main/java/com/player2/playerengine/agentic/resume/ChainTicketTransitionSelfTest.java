package com.player2.playerengine.agentic.resume;

import java.util.Set;

/** Pure exhaustive assertions for the frozen state matrix and startup classifications. */
public final class ChainTicketTransitionSelfTest {
    private ChainTicketTransitionSelfTest() {}

    public static void runAll() {
        for (ChainTicketState source : ChainTicketState.values()) {
            Set<ChainTicketState> targets = ChainTicketState.legalTargets(source);
            for (ChainTicketState target : ChainTicketState.values()) {
                boolean expected = target != source && targets.contains(target);
                require(source.canTransitionTo(target) == expected,
                        "transition mismatch " + source + " -> " + target);
            }
            if (source.isTerminal()) {
                require(targets.isEmpty(), "terminal state has an outgoing transition: " + source);
            } else {
                require(targets.contains(ChainTicketState.FAILED), "nonterminal cannot fail: " + source);
                require(targets.contains(ChainTicketState.CANCELLED), "nonterminal cannot cancel: " + source);
            }
        }

        for (ChainTicketState state : ChainTicketState.values()) {
            require(state.isCashInLeaseable() == (state == ChainTicketState.PENDING_CASH_IN),
                    "cash-in eligibility mismatch: " + state);
            ChainTicketState.StartupDisposition disposition = state.startupDisposition();
            if (state == ChainTicketState.PLAN_ACCEPTING) {
                require(disposition == ChainTicketState.StartupDisposition.FAIL_BEFORE_START,
                        "PLAN_ACCEPTING startup mismatch");
            } else if (state == ChainTicketState.COMPLETING) {
                require(disposition == ChainTicketState.StartupDisposition.FINALIZE_IF_COMPLETE,
                        "COMPLETING startup mismatch");
            } else if (state.isTerminal()) {
                require(disposition == ChainTicketState.StartupDisposition.KEEP_IMMUTABLE,
                        "terminal startup mismatch: " + state);
            } else {
                require(disposition == ChainTicketState.StartupDisposition.ORPHAN,
                        "nonterminal startup mismatch: " + state);
            }
        }

        require(!ChainTicketState.HANDOFF_PREPARED.isCashInLeaseable(), "prepared handoff became cashable");
        require(!ChainTicketState.HANDOFF_OWNED.isCashInLeaseable(), "owned handoff became cashable");
        require(!ChainTicketState.INTERRUPTION_ACTIVE.isCashInLeaseable(),
                "active interruption became cashable");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
