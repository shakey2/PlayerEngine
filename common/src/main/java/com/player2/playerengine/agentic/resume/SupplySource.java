package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Closed source provenance; arbitrary/model-authored dependency metadata has no representation. */
public sealed interface SupplySource permits SupplySource.StepOutput, SupplySource.InitialStock,
        SupplySource.RecoveryProvider, SupplySource.ReusablePresence {

    record StepOutput(String producerStepId, UUID producerEffectId) implements SupplySource {
        public StepOutput {
            producerStepId = RecoverySchema.requireStepId(producerStepId, "producerStepId");
            producerEffectId = RecoveryIds.require(producerEffectId, "producerEffectId");
        }
    }

    record InitialStock(
            String sourceToken,
            CustodyContract custody,
            String recoveryProviderId
    ) implements SupplySource {
        public InitialStock {
            sourceToken = RecoverySchema.requireToken(sourceToken, "sourceToken");
            Objects.requireNonNull(custody, "custody");
            if (custody.scope() != CustodyContract.Scope.EXTERNAL_INITIAL_STOCK) {
                throw new IllegalArgumentException("initial stock must use external/initial custody");
            }
            recoveryProviderId = RecoverySchema.requireNamespacedId(
                    recoveryProviderId, "recoveryProviderId");
        }
    }

    record RecoveryProvider(String providerId) implements SupplySource {
        public RecoveryProvider {
            providerId = RecoverySchema.requireNamespacedId(providerId, "providerId");
        }
    }

    record ReusablePresence(String sourceToken, CustodyContract custody) implements SupplySource {
        public ReusablePresence {
            sourceToken = RecoverySchema.requireToken(sourceToken, "sourceToken");
            Objects.requireNonNull(custody, "custody");
            if (custody.ownership() == CustodyContract.Ownership.CONSUMED) {
                throw new IllegalArgumentException("reusable presence cannot use consumptive custody");
            }
        }
    }
}
