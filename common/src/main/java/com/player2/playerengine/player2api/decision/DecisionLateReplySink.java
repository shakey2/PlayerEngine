package com.player2.playerengine.player2api.decision;

/**
 * Financial-only reconciliation, idempotent per attemptId (the ledger owns the CAS).
 * Call only after authenticating the expected relay player. Never resume a turn or change its prompt.
 */
@FunctionalInterface
public interface DecisionLateReplySink {
    void reconcile(String attemptId, LateRelayReply reply);
}
