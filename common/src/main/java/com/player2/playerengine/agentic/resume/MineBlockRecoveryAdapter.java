package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Durable harvest/pickup receipts and live reconciliation for {@code mine_block}. */
public final class MineBlockRecoveryAdapter {

    public static final int CHECKPOINT_VERSION = 2;
    public static final int MAX_PATH_MATERIAL_MUTATIONS = 512;
    public static final int MAX_PATH_MATERIAL_EXCURSIONS = 8;
    public static final java.util.Set<String> PATH_MATERIAL_SOURCE_IDS = java.util.Set.of(
            "minecraft:dirt", "minecraft:grass_block", "minecraft:coarse_dirt", "minecraft:rooted_dirt",
            "minecraft:mud", "minecraft:moss_block");

    /** Exact ordinary loot contract; grass drops itself only with Silk Touch, which is not accepted. */
    public static String pathMaterialYield(String sourceId) {
        if (!PATH_MATERIAL_SOURCE_IDS.contains(sourceId)) return null;
        return "minecraft:grass_block".equals(sourceId) ? "minecraft:dirt" : sourceId;
    }

    /** Supplemental effects are never harvested_items or downstream inventory credits. */
    public record SourceReceipt(TypedValue.CoordinateValue position, String blockId,
            String itemId, int inventoryBefore, boolean broken, long deadlineEpochMs) {
        public SourceReceipt {
            Objects.requireNonNull(position);
            blockId = RecoverySchema.requireNamespacedId(blockId, "support source block");
            itemId = RecoverySchema.requireNamespacedId(itemId, "support source item");
            if (!Objects.equals(pathMaterialYield(blockId), itemId)) {
                throw new IllegalArgumentException("unproven support source yield");
            }
            if (inventoryBefore < 0 || deadlineEpochMs <= 0L) {
                throw new IllegalArgumentException("invalid support source receipt");
            }
        }
    }

    public record MaterialAcquisition(int targetStock, int quota, int acquired, int excavated,
            int candidates, long startedEpochMs, boolean returning, SourceReceipt pending) {
        public MaterialAcquisition {
            if (targetStock < 1 || targetStock > 266 || quota < 1 || quota > targetStock
                    || acquired < 0 || acquired > quota || excavated < acquired
                    || excavated > MAX_PATH_MATERIAL_MUTATIONS || candidates < 0
                    || candidates > MAX_PATH_MATERIAL_MUTATIONS || startedEpochMs <= 0L) {
                throw new IllegalArgumentException("invalid support acquisition checkpoint");
            }
            if (returning && pending != null) throw new IllegalArgumentException("pending support on return");
            if (pending != null && acquired >= quota) throw new IllegalArgumentException("support quota already credited");
            if (excavated != acquired + (pending != null && pending.broken() ? 1 : 0)) {
                throw new IllegalArgumentException("support mutation/credit receipt mismatch");
            }
        }
        public MaterialAcquisition recordBroken() {
            if (pending == null || pending.broken()) throw new IllegalStateException("support break already recorded");
            return new MaterialAcquisition(targetStock, quota, acquired, excavated + 1, candidates,
                    startedEpochMs, false, new SourceReceipt(pending.position(), pending.blockId(),
                            pending.itemId(), pending.inventoryBefore(), true, pending.deadlineEpochMs()));
        }

        public MaterialAcquisition credit() {
            if (pending == null || !pending.broken()) throw new IllegalStateException("support output not pending");
            return new MaterialAcquisition(targetStock, quota, acquired + 1, excavated,
                    candidates, startedEpochMs, false, null);
        }
    }

    public record PathCheckpoint(TypedValue.CoordinateValue primary, String primaryBlockId,
            TypedValue.CoordinateValue origin, int generation, int excursions,
            int acquired, int excavated, MaterialAcquisition acquisition) {
        public PathCheckpoint {
            if ((primary == null) != (primaryBlockId == null) || (primary == null) != (origin == null)) {
                throw new IllegalArgumentException("incomplete frozen mine target");
            }
            if (primaryBlockId != null) primaryBlockId = RecoverySchema.requireNamespacedId(primaryBlockId, "frozen mine block");
            if (primary != null && !primary.dimensionId().equals(origin.dimensionId())) {
                throw new IllegalArgumentException("mine origin dimension drift");
            }
            if (generation < 0 || excursions < 0 || excursions > MAX_PATH_MATERIAL_EXCURSIONS
                    || acquired < 0 || excavated < acquired || excavated > MAX_PATH_MATERIAL_MUTATIONS
                    || acquisition != null && (primary == null
                        || excavated + acquisition.excavated() > MAX_PATH_MATERIAL_MUTATIONS)) {
                throw new IllegalArgumentException("invalid mine path checkpoint");
            }
            if (acquisition != null && acquisition.pending() != null
                    && !primary.dimensionId().equals(acquisition.pending().position().dimensionId())) {
                throw new IllegalArgumentException("support source dimension drift");
            }
        }
    }

    private MineBlockRecoveryAdapter() {}

    public enum HarvestStatus {
        BROKEN_PENDING_CREDIT,
        OUTPUT_OBSERVED,
        CREDITED,
        NO_OUTPUT_WRONG_TOOL,
        /** The block broke and no drop of it was seen: destroyed at once, or taken by somebody. No credit. */
        NO_OUTPUT_SEEN,
        LOST_OUTPUT,
        AMBIGUOUS
    }

    public record HarvestReceipt(
            int sequence,
            TypedValue.CoordinateValue position,
            String blockId,
            HarvestStatus status,
            String outputItemId,
            long outputUnits
    ) {
        public HarvestReceipt {
            if (sequence < 0 || sequence >= RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException("harvest receipt sequence out of bounds");
            }
            Objects.requireNonNull(position, "position");
            blockId = RecoverySchema.requireNamespacedId(blockId, "harvest blockId");
            Objects.requireNonNull(status, "status");
            RecoverySchema.requireUnits(outputUnits, "harvest output units");
            boolean outputRequired = status == HarvestStatus.OUTPUT_OBSERVED
                    || status == HarvestStatus.CREDITED || status == HarvestStatus.LOST_OUTPUT;
            if (outputRequired) {
                outputItemId = RecoverySchema.requireNamespacedId(
                        outputItemId, "harvest outputItemId");
                if (outputUnits == 0L) {
                    throw new IllegalArgumentException("observed harvest output must be positive");
                }
            } else if (outputItemId != null || outputUnits != 0L) {
                throw new IllegalArgumentException("status cannot carry an output vector");
            }
        }

        public HarvestReceipt withStatus(
                HarvestStatus nextStatus, String nextOutputItemId, long nextOutputUnits) {
            return new HarvestReceipt(
                    sequence, position, blockId, nextStatus, nextOutputItemId, nextOutputUnits);
        }
    }

    /** Contains stable target/coordinates only; child tasks and drop entity ids are deliberately absent. */
    public record Checkpoint(
            int checkpointVersion,
            UUID operationId,
            String targetBlockToken,
            int maximumBlocks,
            long radiusMilliBlocks,
            long timeoutMillis,
            int toolAcquireMaximumContainers,
            int toolAcquireClimbBudget,
            String phaseToken,
            int priorMutatedBlocks,
            long priorCreditedUnits,
            List<HarvestReceipt> harvestReceipts,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            PathCheckpoint pathMaterials
    ) {
        public Checkpoint(int checkpointVersion, UUID operationId, String targetBlockToken,
                int maximumBlocks, long radiusMilliBlocks, long timeoutMillis,
                int toolAcquireMaximumContainers, int toolAcquireClimbBudget, String phaseToken,
                int priorMutatedBlocks, long priorCreditedUnits, List<HarvestReceipt> harvestReceipts,
                long hardDeadlineEpochMs, long remainingActiveTickBudget) {
            this(checkpointVersion, operationId, targetBlockToken, maximumBlocks, radiusMilliBlocks,
                    timeoutMillis, toolAcquireMaximumContainers, toolAcquireClimbBudget, phaseToken,
                    priorMutatedBlocks, priorCreditedUnits, harvestReceipts, hardDeadlineEpochMs,
                    remainingActiveTickBudget, null);
        }
        public Checkpoint {
            if (checkpointVersion < 1 || checkpointVersion > CHECKPOINT_VERSION
                    || checkpointVersion == 1 && pathMaterials != null) {
                throw new IllegalArgumentException("unsupported mine checkpoint version");
            }
            operationId = RecoveryIds.require(operationId, "operationId");
            targetBlockToken = RecoverySchema.requireAscii(
                    targetBlockToken, 1, 128, "targetBlockToken");
            if (maximumBlocks < 1 || maximumBlocks > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION
                    || radiusMilliBlocks < 0L || radiusMilliBlocks > 1_000_000L
                    || timeoutMillis < 1L || timeoutMillis > 86_400_000L
                    || toolAcquireMaximumContainers < 1 || toolAcquireMaximumContainers > 256
                    || toolAcquireClimbBudget < 1 || toolAcquireClimbBudget > 256) {
                throw new IllegalArgumentException("mine parameter out of bounds");
            }
            phaseToken = RecoverySchema.requireToken(phaseToken, "mine phaseToken");
            if (priorMutatedBlocks < 0 || priorMutatedBlocks > maximumBlocks) {
                throw new IllegalArgumentException("mine prior mutation count out of bounds");
            }
            RecoverySchema.requireUnits(priorCreditedUnits, "mine prior credited units");
            if (priorCreditedUnits > 0L && priorMutatedBlocks == 0) {
                throw new IllegalArgumentException("mine credited units require a prior mutation");
            }
            harvestReceipts = checkedReceipts(harvestReceipts);
            if ((long) priorMutatedBlocks + harvestReceipts.size() > maximumBlocks) {
                throw new IllegalArgumentException("mine receipts exceed maximum blocks");
            }
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }
    }

    public record RestartSpec(
            String targetBlockToken,
            int maximumBlocks,
            int remainingBlocks,
            double radius,
            double timeoutSeconds,
            int toolAcquireMaximumContainers,
            int toolAcquireClimbBudget,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            long priorCreditedUnits,
            HarvestReceipt pendingHarvest,
            PathCheckpoint pathMaterials,
            boolean pathMaterialsAuthorized
    ) {
        public RestartSpec(String targetBlockToken, int maximumBlocks, int remainingBlocks,
                double radius, double timeoutSeconds, int toolAcquireMaximumContainers,
                int toolAcquireClimbBudget, long hardDeadlineEpochMs, long remainingActiveTickBudget,
                long priorCreditedUnits, HarvestReceipt pendingHarvest) {
            this(targetBlockToken, maximumBlocks, remainingBlocks, radius, timeoutSeconds,
                    toolAcquireMaximumContainers, toolAcquireClimbBudget, hardDeadlineEpochMs,
                    remainingActiveTickBudget, priorCreditedUnits, pendingHarvest, null, false);
        }
    }

    /** Observation for the single in-flight receipt, if any. */
    public record LiveObservation(
            boolean providerAvailable,
            String liveDimensionId,
            boolean activeChunkLoaded,
            String blockIdAtActivePosition,
            long matchingInventoryUnits,
            long matchingDropUnits,
            OperationAttribution attribution
    ) {
        public LiveObservation(
                boolean providerAvailable,
                boolean activeChunkLoaded,
                String blockIdAtActivePosition,
                long matchingInventoryUnits,
                long matchingDropUnits) {
            this(providerAvailable, activeChunkLoaded, blockIdAtActivePosition,
                    matchingInventoryUnits, matchingDropUnits, null);
        }

        public LiveObservation(
                boolean providerAvailable,
                boolean activeChunkLoaded,
                String blockIdAtActivePosition,
                long matchingInventoryUnits,
                long matchingDropUnits,
                OperationAttribution attribution) {
            this(providerAvailable, null, activeChunkLoaded, blockIdAtActivePosition,
                    matchingInventoryUnits, matchingDropUnits, attribution);
        }

        public LiveObservation {
            if (liveDimensionId != null) {
                liveDimensionId = RecoverySchema.requireNamespacedId(
                        liveDimensionId, "mine live dimensionId");
            }
            if (blockIdAtActivePosition != null) {
                blockIdAtActivePosition = RecoverySchema.requireNamespacedId(
                        blockIdAtActivePosition, "blockIdAtActivePosition");
            }
            RecoverySchema.requireUnits(matchingInventoryUnits, "mine live inventory units");
            RecoverySchema.requireUnits(matchingDropUnits, "mine live drop units");
        }
    }

    /** Proof emitted by the exact-position harvest verifier when the historical receipt is absent. */
    public record OperationAttribution(
            UUID operationId,
            String verifierId,
            String targetBlockToken,
            int sequence,
            TypedValue.CoordinateValue position,
            String blockId,
            String outputItemId,
            long outputUnits
    ) {
        public OperationAttribution {
            operationId = RecoveryIds.require(operationId, "mine attribution operationId");
            verifierId = RecoverySchema.requireNamespacedId(verifierId, "mine attribution verifierId");
            targetBlockToken = RecoverySchema.requireAscii(
                    targetBlockToken, 1, 128, "mine attribution targetBlockToken");
            if (sequence < 0 || sequence >= RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException("mine attribution sequence out of bounds");
            }
            Objects.requireNonNull(position, "mine attribution position");
            blockId = RecoverySchema.requireNamespacedId(blockId, "mine attribution blockId");
            outputItemId = RecoverySchema.requireNamespacedId(
                    outputItemId, "mine attribution outputItemId");
            RecoverySchema.requireUnits(outputUnits, "mine attribution outputUnits");
            if (outputUnits == 0L) {
                throw new IllegalArgumentException("mine attribution output must be positive");
            }
        }

        /** Compatibility constructor for exact-block selectors. */
        public OperationAttribution(
                UUID operationId,
                String verifierId,
                int sequence,
                TypedValue.CoordinateValue position,
                String blockId,
                String outputItemId,
                long outputUnits) {
            this(operationId, verifierId, blockId, sequence, position, blockId,
                    outputItemId, outputUnits);
        }
    }

    public static RestartSpec reconstruct(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        int mutated = checkpoint.priorMutatedBlocks() + Math.toIntExact(
                checkpoint.harvestReceipts().stream().filter(
                        MineBlockRecoveryAdapter::isSettledMutation).count());
        long credited = checkpoint.priorCreditedUnits();
        for (HarvestReceipt receipt : checkpoint.harvestReceipts()) {
            if (receipt.status() == HarvestStatus.CREDITED) {
                credited = RecoverySchema.checkedAdd(
                        credited, receipt.outputUnits(), "mine reconstructed credited units");
            }
        }
        HarvestReceipt pending = checkpoint.harvestReceipts().stream()
                .filter(MineBlockRecoveryAdapter::isPending).findFirst().orElse(null);
        return new RestartSpec(
                checkpoint.targetBlockToken(),
                checkpoint.maximumBlocks(),
                Math.max(0, checkpoint.maximumBlocks() - mutated),
                checkpoint.radiusMilliBlocks() / 1000.0,
                checkpoint.timeoutMillis() / 1000.0,
                checkpoint.toolAcquireMaximumContainers(),
                checkpoint.toolAcquireClimbBudget(),
                checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget(),
                credited,
                pending, checkpoint.pathMaterials(), checkpoint.checkpointVersion() >= 2);
    }

    public static RecoveryOverlay.ActionOutcome reconcile(
            Checkpoint checkpoint, LiveObservation live) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(live, "live");
        if (!live.providerAvailable()) {
            return new RecoveryOverlay.AmbiguityTerminal("mine_provider_missing");
        }
        if (live.liveDimensionId() == null) {
            return new RecoveryOverlay.AmbiguityTerminal("mine_live_dimension_missing");
        }
        long verified = checkpoint.priorMutatedBlocks();
        long creditedEvidenceUnits = checkpoint.priorCreditedUnits();
        long deficits = 0L;
        HarvestReceipt inFlight = null;
        for (HarvestReceipt receipt : checkpoint.harvestReceipts()) {
            switch (receipt.status()) {
                case CREDITED -> {
                    verified++;
                    creditedEvidenceUnits = RecoverySchema.checkedAdd(
                            creditedEvidenceUnits, receipt.outputUnits(),
                            "mine credited evidence");
                }
                case NO_OUTPUT_WRONG_TOOL, NO_OUTPUT_SEEN, LOST_OUTPUT -> deficits++;
                case AMBIGUOUS -> {
                    return new RecoveryOverlay.AmbiguityTerminal("mine_receipt_ambiguous");
                }
                case BROKEN_PENDING_CREDIT, OUTPUT_OBSERVED -> inFlight = receipt;
            }
        }
        OperationAttribution attribution = live.attribution();
        if (inFlight != null
                && !live.liveDimensionId().equals(inFlight.position().dimensionId())) {
            return new RecoveryOverlay.AmbiguityTerminal("mine_live_dimension_mismatch");
        }
        if (attribution != null
                && !live.liveDimensionId().equals(attribution.position().dimensionId())) {
            return new RecoveryOverlay.AmbiguityTerminal("mine_live_dimension_mismatch");
        }
        if (deficits > 0L) {
            return new RecoveryOverlay.ConvertToDeficit(
                    demandId(checkpoint.operationId()), deficits, "mine_output_missing");
        }
        if (attribution != null) {
            if (!checkpoint.operationId().equals(attribution.operationId())) {
                return new RecoveryOverlay.AmbiguityTerminal("mine_attribution_operation_mismatch");
            }
            if (!checkpoint.targetBlockToken().equals(attribution.targetBlockToken())) {
                return new RecoveryOverlay.AmbiguityTerminal("mine_attribution_target_mismatch");
            }
            if (inFlight != null && (inFlight.sequence() != attribution.sequence()
                    || !inFlight.position().equals(attribution.position())
                    || !inFlight.blockId().equals(attribution.blockId()))) {
                return new RecoveryOverlay.AmbiguityTerminal("mine_attribution_receipt_mismatch");
            }
        }
        if (inFlight != null) {
            if (!live.activeChunkLoaded()) {
                return new RecoveryOverlay.ContinueRemaining(
                        checkpointMap(checkpoint, verified, inFlight), 1L);
            }
            if (inFlight.blockId().equals(live.blockIdAtActivePosition())) {
                return new RecoveryOverlay.ContinueRemaining(
                        checkpointMap(checkpoint, verified, inFlight), 1L);
            }
            if (inFlight.status() == HarvestStatus.BROKEN_PENDING_CREDIT
                    && attribution == null) {
                return new RecoveryOverlay.AmbiguityTerminal("mine_output_identity_unknown");
            }
            long expectedUnits = attribution != null
                    ? attribution.outputUnits() : inFlight.outputUnits();
            if (live.matchingInventoryUnits() >= expectedUnits) {
                verified++;
            } else if (live.matchingDropUnits() >= expectedUnits) {
                return new RecoveryOverlay.ContinueRemaining(
                        checkpointMap(checkpoint, verified, inFlight), expectedUnits);
            } else {
                return new RecoveryOverlay.ConvertToDeficit(
                        demandId(checkpoint.operationId()),
                        expectedUnits,
                        "mine_output_missing");
            }
        } else if (attribution != null) {
            if (!live.activeChunkLoaded()) {
                return new RecoveryOverlay.ContinueRemaining(
                        checkpointMap(checkpoint, verified, attribution), 1L);
            }
            if (attribution.blockId().equals(live.blockIdAtActivePosition())) {
                return new RecoveryOverlay.ContinueRemaining(
                        checkpointMap(checkpoint, verified, attribution), 1L);
            }
            if (live.matchingInventoryUnits() >= attribution.outputUnits()) {
                verified++;
            } else if (live.matchingDropUnits() >= attribution.outputUnits()) {
                return new RecoveryOverlay.ContinueRemaining(
                        checkpointMap(checkpoint, verified, attribution), attribution.outputUnits());
            } else {
                return new RecoveryOverlay.ConvertToDeficit(
                        demandId(checkpoint.operationId()), attribution.outputUnits(),
                        "mine_output_missing");
            }
        } else if (live.matchingInventoryUnits() > creditedEvidenceUnits
                || live.matchingDropUnits()
                > creditedEvidenceUnits - live.matchingInventoryUnits()) {
            return new RecoveryOverlay.AmbiguityTerminal("mine_effect_attribution_unknown");
        }
        long remaining = Math.max(0L, checkpoint.maximumBlocks() - verified);
        return new RecoveryOverlay.ReplayVerifiedRemainder(verified, remaining);
    }

    private static Map<String, TypedValue> checkpointMap(
            Checkpoint checkpoint, long verified, HarvestReceipt inFlight) {
        Map<String, TypedValue> values = new LinkedHashMap<>();
        values.put("phase", new TypedValue.TokenValue(checkpoint.phaseToken()));
        values.put("verified", new TypedValue.CountValue(verified));
        values.put("active_position", inFlight.position());
        values.put("active_block", new TypedValue.ResourceValue(
                ResourceKey.simple("minecraft:block", inFlight.blockId())));
        return values;
    }

    private static Map<String, TypedValue> checkpointMap(
            Checkpoint checkpoint, long verified, OperationAttribution attribution) {
        Map<String, TypedValue> values = new LinkedHashMap<>();
        values.put("phase", new TypedValue.TokenValue(checkpoint.phaseToken()));
        values.put("verified", new TypedValue.CountValue(verified));
        values.put("active_position", attribution.position());
        values.put("active_block", new TypedValue.ResourceValue(
                ResourceKey.simple("minecraft:block", attribution.blockId())));
        return values;
    }

    private static boolean isPending(HarvestReceipt receipt) {
        return receipt.status() == HarvestStatus.BROKEN_PENDING_CREDIT
                || receipt.status() == HarvestStatus.OUTPUT_OBSERVED;
    }

    private static boolean isSettledMutation(HarvestReceipt receipt) {
        return !isPending(receipt) && receipt.status() != HarvestStatus.AMBIGUOUS;
    }

    private static List<HarvestReceipt> checkedReceipts(List<HarvestReceipt> values) {
        Objects.requireNonNull(values, "harvestReceipts");
        if (values.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("harvest receipt count out of bounds");
        }
        List<HarvestReceipt> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, "harvest receipt"));
        sorted.sort(Comparator.comparingInt(HarvestReceipt::sequence));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).sequence() == sorted.get(i).sequence()) {
                throw new IllegalArgumentException("duplicate harvest receipt sequence");
            }
        }
        long inFlight = sorted.stream().filter(receipt ->
                receipt.status() == HarvestStatus.BROKEN_PENDING_CREDIT
                        || receipt.status() == HarvestStatus.OUTPUT_OBSERVED).count();
        if (inFlight > 1L) throw new IllegalArgumentException("multiple in-flight harvest receipts");
        return List.copyOf(sorted);
    }

    private static UUID demandId(UUID operationId) {
        return UUID.nameUUIDFromBytes((operationId + ":mine_block")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void requireBudgets(long deadline, long remainingTicks) {
        if (deadline <= 0L) throw new IllegalArgumentException("hard deadline must be positive");
        if (remainingTicks < 0L || remainingTicks > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("remaining active-tick budget out of bounds");
        }
    }
}
