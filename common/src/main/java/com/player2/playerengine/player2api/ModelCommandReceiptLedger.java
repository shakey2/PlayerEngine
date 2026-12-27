package com.player2.playerengine.player2api;

/**
 * Per-conversation ownership ledger for model-emitted command dispatches.
 *
 * <p>The ledger deliberately stores the exact trimmed/prefixed command text and an identity token
 * for the tracked work created by that dispatch.  It does not normalize case, quoted text, or
 * internal whitespace: a different command remains an explicit replacement.</p>
 */
public final class ModelCommandReceiptLedger {

    public enum Phase {
        DISPATCHING,
        RUNNING
    }

    /**
     * Opaque ownership token captured by the callback closures for one accepted dispatch. {@code ownChoice}: the
     * companion chose the command itself in autonomous mode (nobody asked for it).
     */
    public record Claim(long token, String command, Phase phase, Object workIdentity, boolean ownChoice) {
        private Claim running(Object identity) {
            return new Claim(token, command, Phase.RUNNING, identity, ownChoice);
        }
    }

    private long nextToken;
    private Claim current;

    /**
     * Claims a model command, or returns {@code null} when the same receipt still owns the exact
     * currently-running tracked work.  A receipt without a live tracked identity is stale and is
     * therefore replaceable, even when the foreground scheduler has unrelated work.
     */
    public synchronized Claim tryClaim(String command, Object activeTrackedWork, boolean foregroundOwned) {
        // Conservative: neither the companion's own choice nor a player's line, so every exact repeat is suppressed.
        return tryClaim(command, false, false, activeTrackedWork, foregroundOwned);
    }

    /**
     * As above. One exception: a command that a player's turn asked for ({@code playerRequested}: the turn has a
     * player requester) is never a repeat of the same text the companion chose itself in autonomous mode, so "follow
     * me" after its own {@code follow} is the player's order, not a duplicate (playtest 3, fixes D and E). Every other
     * exact repeat is still suppressed, among them a line of a turn without a player requester (an ordinary peer
     * line) after the companion's own command.
     */
    public synchronized Claim tryClaim(String command, boolean ownChoice, boolean playerRequested,
            Object activeTrackedWork, boolean foregroundOwned) {
        if (command == null || command.isBlank()) {
            return null;
        }
        if (current != null
                && current.phase() == Phase.RUNNING
                && current.command().equals(command)
                && current.workIdentity() != null
                && current.workIdentity() == activeTrackedWork
                && foregroundOwned
                && !(playerRequested && !ownChoice && current.ownChoice())) {
            return null;
        }
        Claim accepted = new Claim(++nextToken, command, Phase.DISPATCHING, null, ownChoice);
        current = accepted;
        return accepted;
    }

    /** Binds a dispatch to the exact RUNNING tracked work created by it. */
    public synchronized boolean bindRunning(Claim claim, Object workIdentity, boolean foregroundOwned) {
        if (claim == null || current == null || current.token() != claim.token()) {
            return false;
        }
        if (workIdentity == null || !foregroundOwned) {
            current = null;
            return false;
        }
        current = claim.running(workIdentity);
        return true;
    }

    /**
     * Binds only work newly produced by this dispatch. An untracked overlay may leave an older
     * StepExecution RUNNING before and after it; that identity must never be borrowed by this receipt.
     */
    public boolean bindNewRunning(
            Claim claim, Object workBeforeDispatch, Object workAfterDispatch, boolean foregroundOwned) {
        Object newlyProducedWork =
                workAfterDispatch != null && workAfterDispatch != workBeforeDispatch ? workAfterDispatch : null;
        return bindRunning(claim, newlyProducedWork, foregroundOwned);
    }

    /** Releases only the receipt that issued the callback; stale callbacks cannot clear a newer claim. */
    public synchronized boolean release(Claim claim) {
        if (claim == null || current == null || current.token() != claim.token()) {
            return false;
        }
        current = null;
        return true;
    }

    /** Clears ownership during conversation teardown/reset. */
    public synchronized void clear() {
        current = null;
    }

    /** Safety bypass used by the model route so an operator stop is never suppressed. */
    public static boolean isStopCommand(String normalizedCommand, String commandPrefix) {
        if (normalizedCommand == null || commandPrefix == null) {
            return false;
        }
        return normalizedCommand.equals(commandPrefix + "stop");
    }

    /** Package-visible deterministic probe for the self-test; production code needs no snapshot. */
    synchronized Claim currentForSelfTest() {
        return current;
    }
}
