package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Deterministic, dependency-free assertions for recipe and pilot task recovery adapters. */
public final class RecoveryPilotAdapterSelfTest {

    private static final UUID OPERATION = UUID.fromString("00000000-0000-0000-0000-000000000401");
    private static final long DEADLINE = 4_000_000L;

    private RecoveryPilotAdapterSelfTest() {}

    public static void main(String[] args) {
        runAll();
    }

    public static void runAll() {
        recipeFingerprintIsCanonicalAndBounded();
        gatherCheckpointContainsNoEphemeralIdentity();
        mineReconcilesHarvestAndPickupSeparately();
        mineSupplementalReceiptsStaySeparate();
        mineTagAttributionPreservesSelectorAndConcreteTarget();
        smeltFreezesStationRecipeAndDebitCreditPhase();
        farmFreezesCenterAndVerifiesTypedReceipts();
        farmSequentialSameCoordinateReceiptsUseFinalState();
        farmReceiptDimensionsAreMandatory();
        missingReceiptsRequireOperationSpecificAttribution();
    }

    private static void mineSupplementalReceiptsStaySeparate() {
        UUID operation = UUID.fromString("00000000-0000-0000-0000-000000000812");
        var primary = new TypedValue.CoordinateValue("minecraft:overworld", 4, 70, 8);
        var origin = new TypedValue.CoordinateValue("minecraft:overworld", 4, 64, 8);
        var source = new MineBlockRecoveryAdapter.SourceReceipt(
                new TypedValue.CoordinateValue("minecraft:overworld", 5, 63, 8),
                "minecraft:dirt", "minecraft:dirt", 2, false, 50_000L);
        var material = new MineBlockRecoveryAdapter.MaterialAcquisition(
                17, 15, 0, 0, 1, 1_000L, false, source).recordBroken().credit();
        var path = new MineBlockRecoveryAdapter.PathCheckpoint(
                primary, "minecraft:iron_ore", origin, 1, 1, 0, 0, material);
        var checkpoint = new MineBlockRecoveryAdapter.Checkpoint(
                MineBlockRecoveryAdapter.CHECKPOINT_VERSION, operation, "minecraft:iron_ore",
                3, 32_000L, 120_000L, 8, 6, "acquiring_path_material",
                0, 0L, List.of(), 100_000L, 500L, path);
        var reconstructed = MineBlockRecoveryAdapter.reconstruct(checkpoint);
        require(reconstructed.remainingBlocks() == 3 && reconstructed.priorCreditedUnits() == 0L
                        && checkpoint.harvestReceipts().isEmpty()
                        && reconstructed.pathMaterials().acquisition().acquired() == 1,
                "supplemental dirt must never count as primary mining or promised output");
        require(reconstructed.hardDeadlineEpochMs() == 100_000L
                        && reconstructed.remainingActiveTickBudget() == 500L,
                "supplemental resume must retain the original operation budgets");
    }

    private static void recipeFingerprintIsCanonicalAndBounded() {
        RecoveryRecipeEvidence first = recipeEvidence(List.of("minecraft:raw_iron", "minecraft:iron_ore"));
        RecoveryRecipeEvidence second = recipeEvidence(List.of("minecraft:iron_ore", "minecraft:raw_iron"));
        require(first.semanticFingerprint().equals(second.semanticFingerprint()),
                "recipe alternatives must canonicalize before hashing");
        require(first.matchesReenumeratedLiveEvidence(second),
                "sentinel epoch still accepts identical freshly re-enumerated semantics");

        RecoveryRecipeEvidence changedVector = recipeEvidence(List.of("minecraft:deepslate_iron_ore"));
        require(!first.matchesReenumeratedLiveEvidence(changedVector),
                "sentinel epoch must not authorize changed recipe vectors");
        RecoveryRecipeEvidence changedParameter = RecoveryRecipeEvidence.create(
                "minecraft:iron_ingot_from_smelting_raw_iron",
                "minecraft:smelting",
                first.ingredients(),
                first.outputs(),
                RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE,
                Map.of("cook_kind", "smelting", "cook_ticks", "100"));
        require(!first.matchesReenumeratedLiveEvidence(changedParameter),
                "sentinel epoch must not authorize changed recipe parameters");
        expectFailure(() -> new RecoveryRecipeEvidence.IngredientVector(
                "input", 0,
                List.of("minecraft:a", "minecraft:b", "minecraft:c", "minecraft:d",
                        "minecraft:e", "minecraft:f", "minecraft:g", "minecraft:h", "minecraft:i"),
                1L));
    }

    private static void gatherCheckpointContainsNoEphemeralIdentity() {
        GatherLooseItemsRecoveryAdapter.Checkpoint checkpoint =
                new GatherLooseItemsRecoveryAdapter.Checkpoint(
                        1, OPERATION, List.of("minecraft:iron_ingot"),
                        8_000L, 500L, 30_000L, 4, 4, true, "scanning", 0L, 1,
                        List.of(new GatherLooseItemsRecoveryAdapter.AcquiredReceipt(
                                "minecraft:iron_ingot", 1L)),
                        DEADLINE, 400L);
        for (var component : checkpoint.getClass().getRecordComponents()) {
            String name = component.getName().toLowerCase(java.util.Locale.ROOT);
            require(!name.contains("entity") && !name.contains("path") && !name.contains("child")
                            && !name.contains("blacklist") && !name.contains("origin"),
                    "gather checkpoint leaked ephemeral identity: " + name);
        }
        require(GatherLooseItemsRecoveryAdapter.reconcile(
                        checkpoint,
                        new GatherLooseItemsRecoveryAdapter.LiveObservation(true, 1L, 3L))
                        instanceof RecoveryOverlay.ContinueRemaining,
                "live matching drops must continue the same gather operation");
        require(GatherLooseItemsRecoveryAdapter.reconcile(
                        checkpoint,
                        new GatherLooseItemsRecoveryAdapter.LiveObservation(false, 1L, 0L))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "missing gather provider must fail closed");
    }

    private static void mineReconcilesHarvestAndPickupSeparately() {
        TypedValue.CoordinateValue position =
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2);
        MineBlockRecoveryAdapter.HarvestReceipt receipt =
                new MineBlockRecoveryAdapter.HarvestReceipt(
                        0, position, "minecraft:iron_ore",
                        MineBlockRecoveryAdapter.HarvestStatus.OUTPUT_OBSERVED,
                        "minecraft:raw_iron", 1L);
        MineBlockRecoveryAdapter.Checkpoint checkpoint = new MineBlockRecoveryAdapter.Checkpoint(
                1, OPERATION, "minecraft:iron_ore", 2,
                32_000L, 120_000L, 8, 8, "collecting", 0, 0L,
                List.of(receipt), DEADLINE, 500L);
        RecoveryOverlay.ActionOutcome credited = MineBlockRecoveryAdapter.reconcile(
                checkpoint,
                new MineBlockRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld", true, "minecraft:air", 1L, 0L, null));
        require(credited instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 1L && replay.remainingUnits() == 1L,
                "mine inventory receipt must verify only the credited harvest");
        MineBlockRecoveryAdapter.Checkpoint foldedCredit = new MineBlockRecoveryAdapter.Checkpoint(
                1, OPERATION, "minecraft:iron_ore", 2,
                32_000L, 120_000L, 8, 8, "collecting", 1, 1L,
                List.of(), DEADLINE, 500L);
        require(MineBlockRecoveryAdapter.reconcile(
                        foldedCredit,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 1L, 0L, null))
                        instanceof RecoveryOverlay.ReplayVerifiedRemainder folded
                        && folded.verifiedUnits() == 1L && folded.remainingUnits() == 1L,
                "folded mine credit lost its durable unit evidence");
        require(MineBlockRecoveryAdapter.reconcile(
                        foldedCredit,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 2L, 0L, null))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "mine accepted live units beyond its folded credit evidence");
        require(MineBlockRecoveryAdapter.reconcile(
                        checkpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, true, "minecraft:air", 1L, 0L))
                        instanceof RecoveryOverlay.AmbiguityTerminal missingDimension
                        && "mine_live_dimension_missing".equals(missingDimension.reasonToken()),
                "mine live evidence without a dimension did not fail closed");
        require(MineBlockRecoveryAdapter.reconcile(
                        checkpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:the_nether", true,
                                "minecraft:air", 1L, 0L, null))
                        instanceof RecoveryOverlay.AmbiguityTerminal wrongDimension
                        && "mine_live_dimension_mismatch".equals(wrongDimension.reasonToken()),
                "mine live evidence from another dimension was accepted");

        MineBlockRecoveryAdapter.Checkpoint lost = new MineBlockRecoveryAdapter.Checkpoint(
                1, OPERATION, "minecraft:iron_ore", 1,
                32_000L, 120_000L, 8, 8, "collecting", 0, 0L,
                List.of(receipt.withStatus(
                        MineBlockRecoveryAdapter.HarvestStatus.LOST_OUTPUT,
                        "minecraft:raw_iron", 1L)),
                DEADLINE, 500L);
        require(MineBlockRecoveryAdapter.reconcile(
                        lost,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 0L, 0L, null))
                        instanceof RecoveryOverlay.ConvertToDeficit,
                "lost mine output must become a typed deficit");
    }

    private static void mineTagAttributionPreservesSelectorAndConcreteTarget() {
        TypedValue.CoordinateValue position =
                new TypedValue.CoordinateValue("minecraft:overworld", 2, 64, 3);
        MineBlockRecoveryAdapter.HarvestReceipt receipt =
                new MineBlockRecoveryAdapter.HarvestReceipt(
                        0, position, "minecraft:oak_log",
                        MineBlockRecoveryAdapter.HarvestStatus.OUTPUT_OBSERVED,
                        "minecraft:oak_log", 1L);
        MineBlockRecoveryAdapter.Checkpoint checkpoint = new MineBlockRecoveryAdapter.Checkpoint(
                1, OPERATION, "#minecraft:logs", 1,
                16_000L, 30_000L, 8, 8, "collecting", 0, 0L,
                List.of(receipt), DEADLINE, 100L);
        RecoveryOverlay.ActionOutcome outcome = MineBlockRecoveryAdapter.reconcile(
                checkpoint,
                new MineBlockRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld", true, "minecraft:air", 1L, 0L,
                        new MineBlockRecoveryAdapter.OperationAttribution(
                                OPERATION, "playerengine:mine_exact_position_verifier",
                                "#minecraft:logs", 0, position, "minecraft:oak_log",
                                "minecraft:oak_log", 1L)));
        require(outcome instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 1L && replay.remainingUnits() == 0L,
                "tag selector did not attribute its concrete harvested member");
        require(MineBlockRecoveryAdapter.reconcile(
                        checkpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true, "minecraft:air", 1L, 0L,
                                new MineBlockRecoveryAdapter.OperationAttribution(
                                        OPERATION, "playerengine:mine_exact_position_verifier",
                                        "#minecraft:planks", 0, position, "minecraft:oak_log",
                                        "minecraft:oak_log", 1L)))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "mine tag attribution accepted a different frozen selector");
    }

    private static void smeltFreezesStationRecipeAndDebitCreditPhase() {
        RecoveryRecipeEvidence evidence = recipeEvidence(List.of("minecraft:raw_iron"));
        SmeltDeferredRecoveryAdapter.Checkpoint checkpoint =
                new SmeltDeferredRecoveryAdapter.Checkpoint(
                        1, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 4, 65, 8),
                        "minecraft:furnace", evidence,
                        "minecraft:raw_iron", "minecraft:iron_ingot", "minecraft:coal",
                        "smelting", 200, 2, 2, 2, 0, 1, 100L, 200, 600,
                        SmeltDeferredRecoveryAdapter.DebitCreditPhase.DEBIT_COMMITTED,
                        DEADLINE, 600L);
        RecoveryOverlay.ActionOutcome cooking = SmeltDeferredRecoveryAdapter.reconcile(
                checkpoint,
                new SmeltDeferredRecoveryAdapter.LiveObservation(
                        true, true, "minecraft:furnace", evidence.semanticFingerprint(),
                        "minecraft:raw_iron", 1L, null, 0L, 0L));
        require(cooking instanceof RecoveryOverlay.ContinueRemaining,
                "live fixed-furnace input must continue without a second debit");
        require(SmeltDeferredRecoveryAdapter.reconcile(
                        checkpoint,
                        new SmeltDeferredRecoveryAdapter.LiveObservation(
                                true, true, "minecraft:furnace", "f".repeat(64),
                                "minecraft:raw_iron", 1L, null, 0L, 0L))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "recipe drift must fail closed");
    }

    private static void farmFreezesCenterAndVerifiesTypedReceipts() {
        String fingerprint = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:farmland|farmland");
        SetupFarmRecoveryAdapter.MutationReceipt receipt =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        0, RecoveryIds.semanticId("playerengine:test_farm_effect", "settled"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL,
                        new TypedValue.CoordinateValue("minecraft:overworld", 9, 64, 9),
                        SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:dirt|"),
                        fingerprint);
        SetupFarmRecoveryAdapter.Checkpoint checkpoint =
                new SetupFarmRecoveryAdapter.Checkpoint(
                        1, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                        new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                        "farm-1", "till", false, 2, List.of(receipt), null,
                        DEADLINE, 700L);
        RecoveryOverlay.ActionOutcome verified = SetupFarmRecoveryAdapter.reconcile(
                checkpoint,
                new SetupFarmRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld",
                        List.of(new SetupFarmRecoveryAdapter.LiveMutationObservation(
                                0, true, fingerprint))));
        require(verified instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 1L && replay.remainingUnits() == 1L,
                "farm must skip the verified mutation and retain the same center remainder");
        require(SetupFarmRecoveryAdapter.reconstruct(checkpoint).exactCenter()
                        .equals(checkpoint.frozenCenter()),
                "farm reconstruction must never select a second center");
    }

    private static void farmSequentialSameCoordinateReceiptsUseFinalState() {
        TypedValue.CoordinateValue target =
                new TypedValue.CoordinateValue("minecraft:overworld", 9, 64, 9);
        String stone = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:stone|");
        String air = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:air|");
        String dirt = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:dirt|");
        String farmland = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:farmland|");
        List<SetupFarmRecoveryAdapter.MutationReceipt> chain = List.of(
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        0, RecoveryIds.semanticId("playerengine:test_farm_chain", "clear"),
                        SetupFarmRecoveryAdapter.MutationKind.CLEAR, target, stone, air),
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        1, RecoveryIds.semanticId("playerengine:test_farm_chain", "fill"),
                        SetupFarmRecoveryAdapter.MutationKind.FILL_DIRT, target, air, dirt),
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        2, RecoveryIds.semanticId("playerengine:test_farm_chain", "till"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL, target, dirt, farmland));
        SetupFarmRecoveryAdapter.Checkpoint checkpoint = new SetupFarmRecoveryAdapter.Checkpoint(
                1, OPERATION,
                new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                "farm-1", "till", false, 3, chain, null, DEADLINE, 100L);
        List<SetupFarmRecoveryAdapter.LiveMutationObservation> finalObservations = List.of(
                new SetupFarmRecoveryAdapter.LiveMutationObservation(0, true, farmland),
                new SetupFarmRecoveryAdapter.LiveMutationObservation(1, true, farmland),
                new SetupFarmRecoveryAdapter.LiveMutationObservation(2, true, farmland));
        RecoveryOverlay.ActionOutcome complete = SetupFarmRecoveryAdapter.reconcile(
                checkpoint, new SetupFarmRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld", finalObservations));
        require(complete instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 3L && replay.remainingUnits() == 0L,
                "same-coordinate farm chain required historical post-states to remain current");

        List<SetupFarmRecoveryAdapter.LiveMutationObservation> dirtObservations = List.of(
                new SetupFarmRecoveryAdapter.LiveMutationObservation(0, true, dirt),
                new SetupFarmRecoveryAdapter.LiveMutationObservation(1, true, dirt),
                new SetupFarmRecoveryAdapter.LiveMutationObservation(2, true, dirt));
        RecoveryOverlay.ActionOutcome partial = SetupFarmRecoveryAdapter.reconcile(
                checkpoint, new SetupFarmRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld", dirtObservations));
        require(partial instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 2L && replay.remainingUnits() == 1L,
                "same-coordinate farm chain did not preserve an observed prefix");
    }

    private static void farmReceiptDimensionsAreMandatory() {
        expectFailure(() -> new SetupFarmRecoveryAdapter.Checkpoint(
                1, OPERATION,
                new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                "farm-1", "till", false, 1,
                List.of(new SetupFarmRecoveryAdapter.MutationReceipt(
                        0, RecoveryIds.semanticId("playerengine:test_farm_dimension", "effect"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL,
                        new TypedValue.CoordinateValue("minecraft:the_nether", 9, 64, 9),
                        "a".repeat(64), "b".repeat(64))), null, DEADLINE, 100L));
    }

    private static void missingReceiptsRequireOperationSpecificAttribution() {
        GatherLooseItemsRecoveryAdapter.Checkpoint gather =
                new GatherLooseItemsRecoveryAdapter.Checkpoint(
                        1, OPERATION, List.of("minecraft:oak_log"), 8_000L, 500L,
                        30_000L, 1, 1, true, "scanning", 0L, 0, List.of(),
                        DEADLINE, 100L);
        require(GatherLooseItemsRecoveryAdapter.reconcile(gather,
                        new GatherLooseItemsRecoveryAdapter.LiveObservation(true, 1L, 0L))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "generic gather inventory presence was accepted without attribution");
        require(GatherLooseItemsRecoveryAdapter.reconcile(gather,
                        new GatherLooseItemsRecoveryAdapter.LiveObservation(
                                true, 1L, 0L,
                                new GatherLooseItemsRecoveryAdapter.OperationAttribution(
                                        OPERATION, "playerengine:gather_delta_verifier", 1L)))
                        instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 1L && replay.remainingUnits() == 0L,
                "operation-specific gather delta did not replace the missing receipt");

        TypedValue.CoordinateValue minePosition =
                new TypedValue.CoordinateValue("minecraft:overworld", 3, 64, 4);
        MineBlockRecoveryAdapter.Checkpoint mine = new MineBlockRecoveryAdapter.Checkpoint(
                1, OPERATION, "minecraft:stone", 1, 16_000L, 30_000L, 8, 8,
                "collecting", 0, 0L, List.of(), DEADLINE, 100L);
        require(MineBlockRecoveryAdapter.reconcile(mine,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 1L, 0L, null))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "generic mine output presence was accepted without attribution");
        require(MineBlockRecoveryAdapter.reconcile(mine,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true, "minecraft:air", 1L, 0L,
                                new MineBlockRecoveryAdapter.OperationAttribution(
                                        OPERATION, "playerengine:mine_exact_position_verifier", 0,
                                        minePosition, "minecraft:stone",
                                        "minecraft:cobblestone", 1L)))
                        instanceof RecoveryOverlay.ReplayVerifiedRemainder mineReplay
                        && mineReplay.verifiedUnits() == 1L
                        && mineReplay.remainingUnits() == 0L,
                "operation-specific mine proof did not replace the missing receipt");

        TypedValue.CoordinateValue farmCenter =
                new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8);
        TypedValue.CoordinateValue farmTarget =
                new TypedValue.CoordinateValue("minecraft:overworld", 9, 64, 9);
        String farmPost = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:farmland|");
        UUID farmEffect = RecoveryIds.semanticId("playerengine:test_farm_effect", "missing");
        SetupFarmRecoveryAdapter.Checkpoint farm = new SetupFarmRecoveryAdapter.Checkpoint(
                1, OPERATION,
                new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                farmCenter, "farm-1", "till", false, 1, List.of(), null,
                DEADLINE, 100L);
        require(SetupFarmRecoveryAdapter.reconcile(farm,
                        new SetupFarmRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", List.of(
                                new SetupFarmRecoveryAdapter.LiveMutationObservation(
                                        0, true, farmPost))))
                        instanceof RecoveryOverlay.AmbiguityTerminal,
                "generic farm world state was accepted without attribution");
        require(SetupFarmRecoveryAdapter.reconcile(farm,
                        new SetupFarmRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", List.of(
                                new SetupFarmRecoveryAdapter.LiveMutationObservation(
                                        0, OPERATION, farmEffect, farmTarget, true, farmPost))))
                        instanceof RecoveryOverlay.ReplayVerifiedRemainder farmReplay
                        && farmReplay.verifiedUnits() == 1L
                        && farmReplay.remainingUnits() == 0L,
                "operation-specific farm proof did not replace the missing receipt");
    }

    private static RecoveryRecipeEvidence recipeEvidence(List<String> inputs) {
        return RecoveryRecipeEvidence.create(
                "minecraft:iron_ingot_from_smelting_raw_iron",
                "minecraft:smelting",
                List.of(new RecoveryRecipeEvidence.IngredientVector("input", 0, inputs, 1L)),
                List.of(new RecoveryRecipeEvidence.OutputVector("minecraft:iron_ingot", 1L)),
                RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE,
                Map.of("cook_kind", "smelting", "cook_ticks", "200"));
    }

    private static void expectFailure(Runnable runnable) {
        try {
            runnable.run();
            throw new AssertionError("expected validation failure");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
