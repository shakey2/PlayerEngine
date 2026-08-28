package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Server-side, read-only observations needed to compile the initial durable step cohort.
 * Implementations may consult registries and recipes, but never mutate world or inventory state.
 */
public interface RecoveryStepContractEnvironment {

    Optional<ResourceSelector> itemSelector(String resourceToken);

    Optional<HarvestContract> harvest(String blockToken, long maximumTargetUnits);

    Optional<CookingContract> cooking(String inputToken, String requestedKind);

    Optional<ResourceSelector> finiteItems(List<String> resourceTokens);

    Optional<FarmContract> farm(TypedValue.CoordinateValue center);

    String dimensionId();

    record HarvestContract(ResourceSelector observedItems) {
        public HarvestContract {
            Objects.requireNonNull(observedItems, "observedItems").requireBounded();
        }
    }

    record CookingContract(
            String recipeId,
            String recipeTypeId,
            ResourceSelector input,
            long inputUnitsPerBatch,
            ResourceSelector output,
            long outputUnitsPerBatch,
            long cookTicksPerItem,
            long resourceReloadEpoch,
            String semanticFingerprint
    ) {
        public CookingContract {
            recipeId = RecoverySchema.requireNamespacedId(recipeId, "recipeId");
            recipeTypeId = RecoverySchema.requireNamespacedId(recipeTypeId, "recipeTypeId");
            Objects.requireNonNull(input, "input").requireBounded();
            Objects.requireNonNull(output, "output").requireBounded();
            RecoverySchema.requireUnits(inputUnitsPerBatch, "inputUnitsPerBatch");
            RecoverySchema.requireUnits(outputUnitsPerBatch, "outputUnitsPerBatch");
            RecoverySchema.requireUnits(cookTicksPerItem, "cookTicksPerItem");
            if (inputUnitsPerBatch == 0L || outputUnitsPerBatch == 0L) {
                throw new IllegalArgumentException("cooking batch units must be positive");
            }
            if (cookTicksPerItem == 0L) {
                throw new IllegalArgumentException("cooking ticks must be positive");
            }
            if (resourceReloadEpoch < 0L) {
                throw new IllegalArgumentException("resourceReloadEpoch must be non-negative");
            }
            semanticFingerprint = RecoverySchema.requireSha256(
                    semanticFingerprint, "semanticFingerprint");
        }
    }

    record FarmContract(String beforeFingerprint, String afterFingerprint) {
        public FarmContract {
            beforeFingerprint = RecoverySchema.requireSha256(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = RecoverySchema.requireSha256(afterFingerprint, "afterFingerprint");
        }
    }
}
