package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.DurableClaimSnapshotAdapter;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import java.util.Objects;

/** Resolves owner-inventory and exact loaded-container custody identities for Minecraft claims. */
public final class MinecraftClaimCustodyIdentityResolver
        implements DurableClaimSnapshotAdapter.CustodyIdentityResolver {

    private final MinecraftLiveCustodyObserver observer;

    public MinecraftClaimCustodyIdentityResolver(MinecraftLiveCustodyObserver observer) {
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    @Override
    public CustodyIdentity resolve(StepRecoveryContract step, ResourceClaim claim) {
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(claim, "claim");
        CustodyContract custody = claim.custody();
        if (custody.scope() == CustodyContract.Scope.OWNER_INVENTORY) {
            if (!observer.ownerInventoryIdentity().protocolId().equals(custody.protocolId())) {
                throw new IllegalArgumentException("owner custody protocol is unsupported by the Minecraft adapter");
            }
            return observer.ownerInventoryIdentity();
        }
        if (custody.scope() == CustodyContract.Scope.VANILLA_CONTAINER) {
            return observer.containerObserver().identityFromStep(step, custody.protocolId());
        }
        throw new IllegalArgumentException("claim custody scope is unsupported by the Minecraft adapter");
    }
}
