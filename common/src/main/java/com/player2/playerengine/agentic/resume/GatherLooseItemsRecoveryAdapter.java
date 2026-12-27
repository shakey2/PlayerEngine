package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Durable intent and live cash-in rules for {@code gather_loose_items}. */
public final class GatherLooseItemsRecoveryAdapter {

    public static final int CHECKPOINT_VERSION = 1;

    private GatherLooseItemsRecoveryAdapter() {}

    public record AcquiredReceipt(String itemId, long units) {
        public AcquiredReceipt {
            itemId = RecoverySchema.requireNamespacedId(itemId, "gather receipt itemId");
            RecoverySchema.requireUnits(units, "gather receipt units");
            if (units == 0L) throw new IllegalArgumentException("gather receipt units must be positive");
        }
    }

    /** Intentionally contains no origin, entity id, path, child task, or reachability blacklist. */
    public record Checkpoint(
            int checkpointVersion,
            UUID operationId,
            List<String> itemFilters,
            long radiusMilliBlocks,
            long settleMillis,
            long timeoutMillis,
            int maximumItems,
            int maximumStacks,
            boolean freeInventoryIfFull,
            String phaseToken,
            long priorConfirmedUnits,
            int confirmedStacks,
            List<AcquiredReceipt> acquiredReceipts,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {
        public Checkpoint {
            if (checkpointVersion != CHECKPOINT_VERSION) {
                throw new IllegalArgumentException("unsupported gather checkpoint version");
            }
            operationId = RecoveryIds.require(operationId, "operationId");
            itemFilters = checkedFilters(itemFilters);
            if (radiusMilliBlocks < 0L || radiusMilliBlocks > 1_000_000L
                    || settleMillis < 0L || settleMillis > 3_600_000L
                    || timeoutMillis < 1L || timeoutMillis > 86_400_000L) {
                throw new IllegalArgumentException("gather timing or radius out of bounds");
            }
            if (maximumItems < 1 || maximumItems > RecoverySchema.MAX_RESOURCE_UNITS
                    || maximumStacks < 1 || maximumStacks > RecoverySchema.MAX_RESOURCE_UNITS) {
                throw new IllegalArgumentException("gather maximum out of bounds");
            }
            phaseToken = RecoverySchema.requireToken(phaseToken, "gather phaseToken");
            RecoverySchema.requireUnits(priorConfirmedUnits, "gather prior confirmed units");
            if (confirmedStacks < 0 || confirmedStacks > maximumStacks) {
                throw new IllegalArgumentException("gather confirmed stacks out of bounds");
            }
            acquiredReceipts = checkedReceipts(acquiredReceipts);
            long confirmedUnits = priorConfirmedUnits;
            for (AcquiredReceipt receipt : acquiredReceipts) {
                confirmedUnits = RecoverySchema.checkedAdd(
                        confirmedUnits, receipt.units(), "gather confirmed total");
            }
            if (confirmedUnits > maximumItems) {
                throw new IllegalArgumentException("gather confirmed units exceed maximum");
            }
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }

        public long confirmedAcquiredUnits() {
            long total = priorConfirmedUnits;
            for (AcquiredReceipt receipt : acquiredReceipts) {
                total = RecoverySchema.checkedAdd(total, receipt.units(), "gather acquired total");
            }
            return total;
        }
    }

    public record RestartSpec(
            List<String> itemFilters,
            double radius,
            double settleSeconds,
            double timeoutSeconds,
            int maximumItems,
            int remainingItems,
            int maximumStacks,
            int remainingStacks,
            boolean freeInventoryIfFull,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {}

    /** Live counts are already filtered by the Minecraft-side provider; no entity identity is retained. */
    public record LiveObservation(
            boolean providerAvailable,
            long matchingInventoryUnits,
            long matchingDropUnits,
            OperationAttribution attribution
    ) {
        public LiveObservation(
                boolean providerAvailable,
                long matchingInventoryUnits,
                long matchingDropUnits) {
            this(providerAvailable, matchingInventoryUnits, matchingDropUnits, null);
        }

        public LiveObservation {
            RecoverySchema.requireUnits(matchingInventoryUnits, "matching inventory units");
            RecoverySchema.requireUnits(matchingDropUnits, "matching drop units");
        }
    }

    /** Bounded proof emitted only by the gather verifier that observed this operation's delta. */
    public record OperationAttribution(
            UUID operationId,
            String verifierId,
            long acquiredInventoryUnits
    ) {
        public OperationAttribution {
            operationId = RecoveryIds.require(operationId, "gather attribution operationId");
            verifierId = RecoverySchema.requireNamespacedId(verifierId, "gather attribution verifierId");
            RecoverySchema.requireUnits(acquiredInventoryUnits, "gather attributed units");
            if (acquiredInventoryUnits == 0L) {
                throw new IllegalArgumentException("gather attributed units must be positive");
            }
        }
    }

    public static RestartSpec reconstruct(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        int remaining = Math.max(0,
                checkpoint.maximumItems() - Math.toIntExact(checkpoint.confirmedAcquiredUnits()));
        return new RestartSpec(
                checkpoint.itemFilters(),
                checkpoint.radiusMilliBlocks() / 1000.0,
                checkpoint.settleMillis() / 1000.0,
                checkpoint.timeoutMillis() / 1000.0,
                checkpoint.maximumItems(),
                remaining,
                checkpoint.maximumStacks(),
                Math.max(0, checkpoint.maximumStacks() - checkpoint.confirmedStacks()),
                checkpoint.freeInventoryIfFull(),
                checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget());
    }

    public static RecoveryOverlay.ActionOutcome reconcile(
            Checkpoint checkpoint, LiveObservation live) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(live, "live");
        if (!live.providerAvailable()) {
            return new RecoveryOverlay.AmbiguityTerminal("gather_provider_missing");
        }
        long attributed = checkpoint.confirmedAcquiredUnits();
        if (live.attribution() != null) {
            if (!checkpoint.operationId().equals(live.attribution().operationId())) {
                return new RecoveryOverlay.AmbiguityTerminal("gather_attribution_operation_mismatch");
            }
            attributed = Math.min(checkpoint.maximumItems(), RecoverySchema.checkedAdd(
                    attributed, live.attribution().acquiredInventoryUnits(),
                    "gather attributed total"));
        }
        long verified = Math.min(attributed, live.matchingInventoryUnits());
        long remaining = checkpoint.maximumItems() - verified;
        if (remaining == 0L) {
            return new RecoveryOverlay.ReplayVerifiedRemainder(verified, 0L);
        }
        if (live.matchingInventoryUnits() > verified && live.matchingDropUnits() == 0L) {
            return new RecoveryOverlay.AmbiguityTerminal("gather_output_attribution_unknown");
        }
        if (live.matchingDropUnits() > 0L) {
            return new RecoveryOverlay.ContinueRemaining(
                    checkpointMap(checkpoint, verified), remaining);
        }
        return new RecoveryOverlay.ConvertToDeficit(
                demandId(checkpoint.operationId()), remaining, "gather_provider_empty");
    }

    private static Map<String, TypedValue> checkpointMap(Checkpoint checkpoint, long verified) {
        Map<String, TypedValue> values = new LinkedHashMap<>();
        values.put("phase", new TypedValue.TokenValue(checkpoint.phaseToken()));
        values.put("verified", new TypedValue.CountValue(verified));
        values.put("maximum", new TypedValue.CountValue(checkpoint.maximumItems()));
        return values;
    }

    private static UUID demandId(UUID operationId) {
        return UUID.nameUUIDFromBytes((operationId + ":gather_loose_items")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> checkedFilters(List<String> values) {
        Objects.requireNonNull(values, "itemFilters");
        if (values.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("gather filter count out of bounds");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            unique.add(RecoverySchema.requireAscii(value, 1, 128, "gather item filter"));
        }
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return List.copyOf(sorted);
    }

    private static List<AcquiredReceipt> checkedReceipts(List<AcquiredReceipt> values) {
        Objects.requireNonNull(values, "acquiredReceipts");
        if (values.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("gather receipt count out of bounds");
        }
        List<AcquiredReceipt> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, "gather receipt"));
        sorted.sort(Comparator.comparing(AcquiredReceipt::itemId));
        return List.copyOf(sorted);
    }

    private static void requireBudgets(long deadline, long remainingTicks) {
        if (deadline <= 0L) throw new IllegalArgumentException("hard deadline must be positive");
        if (remainingTicks < 0L || remainingTicks > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("remaining active-tick budget out of bounds");
        }
    }
}
