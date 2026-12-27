package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import java.util.Objects;

/** Exact retained-ticket selector shared by the production manager and restart regression. */
final class PersistedClaimMaintenancePolicy {
    private PersistedClaimMaintenancePolicy() {}

    static boolean requiresMaintenance(ChainTicket ticket, boolean hasLiveSession) {
        Objects.requireNonNull(ticket, "ticket");
        if (hasLiveSession) return false;
        boolean unresolved = ticket.claims().effectIntents().stream()
                .anyMatch(intent -> intent.state() != EffectIntent.State.RECONCILED)
                || ticket.claims().creditIntents().stream()
                .anyMatch(intent -> intent.state() != CreditIntent.State.RECONCILED);
        boolean terminalClaimsRetained = ticket.state().isTerminal()
                && ticket.claims().desiredClaims().stream().anyMatch(claim ->
                claim.lifecycle() != DesiredClaim.DurableLifecycle.RELEASED);
        return unresolved || terminalClaimsRetained;
    }
}
