package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Fixed-furnace, fixed-recipe debit/credit checkpoint for deferred smelting. */
public final class SmeltDeferredRecoveryAdapter {

    public static final int CHECKPOINT_VERSION = 1;

    private SmeltDeferredRecoveryAdapter() {}

    public enum DebitCreditPhase {
        PRE_DEBIT,
        DEBIT_COMMITTED,
        CREDIT_PENDING,
        CREDIT_COMMITTED
    }

    /** Pure durable data; no Item, ItemStack, BlockPos, recipe, block entity, or component object. */
    public record Checkpoint(
            int checkpointVersion,
            UUID operationId,
            TypedValue.CoordinateValue furnace,
            String furnaceTypeId,
            RecoveryRecipeEvidence recipeEvidence,
            String inputItemId,
            String outputItemId,
            String fuelItemId,
            String cookKindToken,
            int cookTicksPerItem,
            int requestedInputUnits,
            int loadedInputUnits,
            int expectedOutputUnits,
            int collectedOutputUnits,
            int fuelUnits,
            long startGameTime,
            int stallPolls,
            int timeoutSeconds,
            DebitCreditPhase phase,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {
        public Checkpoint {
            if (checkpointVersion != CHECKPOINT_VERSION) {
                throw new IllegalArgumentException("unsupported smelt checkpoint version");
            }
            operationId = RecoveryIds.require(operationId, "operationId");
            Objects.requireNonNull(furnace, "furnace");
            furnaceTypeId = RecoverySchema.requireNamespacedId(furnaceTypeId, "furnaceTypeId");
            Objects.requireNonNull(recipeEvidence, "recipeEvidence");
            inputItemId = RecoverySchema.requireNamespacedId(inputItemId, "inputItemId");
            outputItemId = RecoverySchema.requireNamespacedId(outputItemId, "outputItemId");
            if (fuelItemId != null) {
                fuelItemId = RecoverySchema.requireNamespacedId(fuelItemId, "fuelItemId");
            }
            cookKindToken = RecoverySchema.requireToken(cookKindToken, "cookKindToken");
            if (cookTicksPerItem < 1 || cookTicksPerItem > 1_000_000
                    || requestedInputUnits < 1 || requestedInputUnits > RecoverySchema.MAX_RESOURCE_UNITS
                    || loadedInputUnits < 0 || loadedInputUnits > requestedInputUnits
                    || expectedOutputUnits < 0 || expectedOutputUnits > RecoverySchema.MAX_RESOURCE_UNITS
                    || collectedOutputUnits < 0 || collectedOutputUnits > expectedOutputUnits
                    || fuelUnits < 0 || fuelUnits > RecoverySchema.MAX_RESOURCE_UNITS
                    || startGameTime < 0L || stallPolls < 1 || timeoutSeconds < 1) {
                throw new IllegalArgumentException("smelt checkpoint quantity out of bounds");
            }
            Objects.requireNonNull(phase, "phase");
            if (phase != DebitCreditPhase.PRE_DEBIT
                    && (loadedInputUnits == 0 || expectedOutputUnits == 0
                    || fuelItemId == null || fuelUnits == 0)) {
                throw new IllegalArgumentException("committed smelt phase requires debit/credit vectors");
            }
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }
    }

    public record RestartSpec(
            TypedValue.CoordinateValue fixedFurnace,
            String fixedRecipeId,
            String semanticFingerprint,
            String inputItemId,
            String outputItemId,
            String fuelItemId,
            String cookKindToken,
            int loadedInputUnits,
            int expectedOutputUnits,
            int collectedOutputUnits,
            int cookTicksPerItem,
            int fuelUnits,
            long startGameTime,
            DebitCreditPhase phase,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {}

    public record LiveObservation(
            boolean providerAvailable,
            boolean chunkLoaded,
            String furnaceTypeId,
            String semanticRecipeFingerprint,
            String inputItemId,
            long inputUnits,
            String outputItemId,
            long outputUnits,
            long inventoryCreditedOutputUnits
    ) {
        public LiveObservation {
            if (furnaceTypeId != null) {
                furnaceTypeId = RecoverySchema.requireNamespacedId(furnaceTypeId, "live furnaceTypeId");
            }
            if (semanticRecipeFingerprint != null) {
                semanticRecipeFingerprint = RecoverySchema.requireSha256(
                        semanticRecipeFingerprint, "live semanticRecipeFingerprint");
            }
            if (inputItemId != null) {
                inputItemId = RecoverySchema.requireNamespacedId(inputItemId, "live inputItemId");
            }
            if (outputItemId != null) {
                outputItemId = RecoverySchema.requireNamespacedId(outputItemId, "live outputItemId");
            }
            RecoverySchema.requireUnits(inputUnits, "live furnace input units");
            RecoverySchema.requireUnits(outputUnits, "live furnace output units");
            RecoverySchema.requireUnits(
                    inventoryCreditedOutputUnits, "live inventory credited output units");
        }
    }

    public static RestartSpec reconstruct(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        return new RestartSpec(
                checkpoint.furnace(),
                checkpoint.recipeEvidence().recipeId(),
                checkpoint.recipeEvidence().semanticFingerprint(),
                checkpoint.inputItemId(),
                checkpoint.outputItemId(),
                checkpoint.fuelItemId(),
                checkpoint.cookKindToken(),
                checkpoint.loadedInputUnits(),
                checkpoint.expectedOutputUnits(),
                checkpoint.collectedOutputUnits(),
                checkpoint.cookTicksPerItem(),
                checkpoint.fuelUnits(),
                checkpoint.startGameTime(),
                checkpoint.phase(),
                checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget());
    }

    public static RecoveryOverlay.ActionOutcome reconcile(
            Checkpoint checkpoint, LiveObservation live) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(live, "live");
        if (!live.providerAvailable()) {
            return new RecoveryOverlay.AmbiguityTerminal("smelt_provider_missing");
        }
        if (checkpoint.phase() == DebitCreditPhase.PRE_DEBIT) {
            return new RecoveryOverlay.ReplayVerifiedRemainder(0L, checkpoint.requestedInputUnits());
        }
        if (!live.chunkLoaded()) {
            return new RecoveryOverlay.ContinueRemaining(
                    checkpointMap(checkpoint),
                    Math.max(1L, checkpoint.expectedOutputUnits() - checkpoint.collectedOutputUnits()));
        }
        if (!checkpoint.furnaceTypeId().equals(live.furnaceTypeId())) {
            return new RecoveryOverlay.ConvertToDeficit(
                    demandId(checkpoint.operationId()),
                    checkpoint.loadedInputUnits(),
                    "smelt_furnace_missing");
        }
        if (!checkpoint.recipeEvidence().semanticFingerprint()
                .equals(live.semanticRecipeFingerprint())) {
            return new RecoveryOverlay.AmbiguityTerminal("smelt_recipe_drift");
        }
        if (live.inputUnits() > 0L
                && !checkpoint.inputItemId().equals(live.inputItemId())) {
            return new RecoveryOverlay.AmbiguityTerminal("smelt_input_ambiguous");
        }
        if (live.outputUnits() > 0L
                && !checkpoint.outputItemId().equals(live.outputItemId())) {
            return new RecoveryOverlay.AmbiguityTerminal("smelt_output_ambiguous");
        }
        long credited = Math.min(
                checkpoint.expectedOutputUnits(),
                (long) checkpoint.collectedOutputUnits() + live.inventoryCreditedOutputUnits());
        if (credited >= checkpoint.expectedOutputUnits()) {
            return new RecoveryOverlay.ReplayVerifiedRemainder(
                    checkpoint.loadedInputUnits(), 0L);
        }
        long presentOutput = Math.min(
                checkpoint.expectedOutputUnits() - credited, live.outputUnits());
        long remainingOutput = checkpoint.expectedOutputUnits() - credited - presentOutput;
        if (live.inputUnits() > 0L || presentOutput > 0L) {
            return new RecoveryOverlay.ContinueRemaining(
                    checkpointMap(checkpoint),
                    Math.max(1L, checkpoint.expectedOutputUnits() - credited));
        }
        if (remainingOutput > 0L) {
            return new RecoveryOverlay.ConvertToDeficit(
                    demandId(checkpoint.operationId()), remainingOutput, "smelt_output_missing");
        }
        return new RecoveryOverlay.ReplayVerifiedRemainder(checkpoint.loadedInputUnits(), 0L);
    }

    private static Map<String, TypedValue> checkpointMap(Checkpoint checkpoint) {
        Map<String, TypedValue> values = new LinkedHashMap<>();
        values.put("phase", new TypedValue.TokenValue(
                checkpoint.phase().name().toLowerCase(java.util.Locale.ROOT)));
        values.put("furnace", checkpoint.furnace());
        values.put("recipe", new TypedValue.ResourceValue(
                ResourceKey.simple("minecraft:recipe", checkpoint.recipeEvidence().recipeId())));
        values.put("recipe_fingerprint", new TypedValue.DigestValue(
                "sha256", checkpoint.recipeEvidence().semanticFingerprint()));
        return values;
    }

    private static UUID demandId(UUID operationId) {
        return UUID.nameUUIDFromBytes((operationId + ":smelt_deferred")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void requireBudgets(long deadline, long remainingTicks) {
        if (deadline <= 0L) throw new IllegalArgumentException("hard deadline must be positive");
        if (remainingTicks < 0L || remainingTicks > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("remaining active-tick budget out of bounds");
        }
    }
}
