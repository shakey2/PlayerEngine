package com.player2.playerengine.automaton.api.enchanting;

/**
 * The only PlayerEngine -> companion enchanting authority boundary.
 *
 * <p>The port deliberately contains no persistence, inventory, XP, or seed
 * mutators.  A Player2NPC implementation owns those concerns and may expose
 * this interface through the companion's existing canonical service.</p>
 */
public interface CompanionEnchantingStatePort {
    /**
     * Cheap, in-memory recovery admission used from the controller hot path.
     * Implementations must not discover, read, or recover persistence here.
     * Unknown implementations fail closed until they explicitly provide the
     * trusted readiness signal.
     */
    default boolean recoveryQuarantined() {
        return true;
    }

    CompanionEnchantingSnapshot snapshot();

    CompanionEnchantingCommitResult commit(CompanionEnchantingCommitRequest request);
}
