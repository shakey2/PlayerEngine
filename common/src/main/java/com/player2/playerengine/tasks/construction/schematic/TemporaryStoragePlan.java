package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.containeraccess.StorageItemArgs;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Immutable, bounded values shared by the temporary-storage planner and runtime.
 *
 * <p>This file deliberately contains no world or inventory access.  A selected position is only
 * a candidate until a successor task reports a normal paid placement, at which point the exact
 * container, custody protocol, and inventory waypoint identity are frozen in a {@link
 * PlacementProof}.</p>
 */
public final class TemporaryStoragePlan {

    public static final String CHECKPOINT_SCHEMA = "temporary-storage-state-v1";
    public static final int MAX_CANDIDATES = 512;
    public static final int MAX_CONTAINERS = 8;
    public static final int MAX_TRANSFER_ENTRIES = 64;
    public static final int MAX_PART_SEQUENCE = MAX_TRANSFER_ENTRIES - 1;
    public static final int MAX_ID_CHARS = 256;
    public static final int MAX_TOKEN_CHARS = 128;

    private TemporaryStoragePlan() {
    }

    /** Runtime state is intentionally small and monotonic except for interruption resume. */
    public enum State {
        PLACEMENT_PENDING,
        REGISTRATION_PENDING,
        REGISTERED,
        TRANSFERRING,
        REMOVAL_PENDING,
        RESIDUE,
        DELETED,
        INTERRUPTED
    }

    /** Machine-readable outcomes.  Callers localize these for a player/model separately. */
    public enum ResultCode {
        PLACEMENT_ACCEPTED,
        REGISTERED,
        TRANSFER_CHILD_CREATED,
        TRANSFER_SETTLED,
        TRANSFER_PARTIAL,
        REMOVAL_CHILD_READY,
        DELETED,
        INTERRUPTED,
        RESUMED,
        RESIDUE,
        REJECTED
    }

    /** Bounded degradation tokens; no live detail or exception text crosses this seam. */
    public enum DegradationToken {
        NONE,
        CAPACITY_UNAVAILABLE,
        WAITING_CONTEXT,
        CONTAINER_STOLEN,
        CONTAINER_REPLACED,
        CONTAINER_NONEMPTY,
        UNSAFE_REMOVAL,
        WAYPOINT_REGISTRATION_FAILED,
        WAYPOINT_DELETE_FAILED,
        WAYPOINT_INDEX_DEGRADED,
        TRANSFER_PENDING,
        TRANSFER_RECEIPT_MISMATCH,
        INVALID_STATE,
        INTERRUPTION_REJECTED
    }

    /** One exact stack species in a capacity request. Different fingerprints never share a slot. */
    public record StackDemand(
            ResourceKey exactKey,
            long requiredUnits,
            long availableUnits,
            int maxStackSize
    ) {
        public StackDemand {
            exactKey = Objects.requireNonNull(exactKey, "exactKey");
            if (requiredUnits < 0L || availableUnits < 0L) {
                throw new IllegalArgumentException("stack demand units must be non-negative");
            }
            if (maxStackSize < 1 || maxStackSize > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("stack demand max stack out of bounds");
            }
            RecoverySchema.requireUnits(requiredUnits, "stack demand requiredUnits");
            RecoverySchema.requireUnits(availableUnits, "stack demand availableUnits");
        }

        public long shortfallUnits() {
            return Math.max(0L, requiredUnits - availableUnits);
        }

        public long slotsRequired() {
            long shortfall = shortfallUnits();
            return (shortfall + maxStackSize - 1L) / maxStackSize;
        }
    }

    /** Pure capacity request. Units are the caller's bounded item-unit accounting. */
    public record StorageNeed(
            long requiredUnits,
            long availableUnits,
            int capacityUnitsPerChest,
            int maxContainers,
            List<StackDemand> exactDemands
    ) {
        public StorageNeed(
                long requiredUnits,
                long availableUnits,
                int capacityUnitsPerChest,
                int maxContainers) {
            this(requiredUnits, availableUnits, capacityUnitsPerChest, maxContainers, List.of());
        }

        public StorageNeed {
            if (requiredUnits < 0L || availableUnits < 0L) {
                throw new IllegalArgumentException("storage units must be non-negative");
            }
            if (capacityUnitsPerChest < 1 || capacityUnitsPerChest > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("storage chest capacity out of bounds");
            }
            if (maxContainers < 1 || maxContainers > MAX_CONTAINERS) {
                throw new IllegalArgumentException("storage container count out of bounds");
            }
            RecoverySchema.requireUnits(requiredUnits, "requiredUnits");
            RecoverySchema.requireUnits(availableUnits, "availableUnits");
            exactDemands = List.copyOf(Objects.requireNonNull(exactDemands, "exactDemands"));
            if (exactDemands.size() > MAX_TRANSFER_ENTRIES) {
                throw new IllegalArgumentException("exact demand list exceeds bound");
            }
            long exactRequired = 0L;
            long exactAvailable = 0L;
            for (StackDemand demand : exactDemands) {
                exactRequired = Math.addExact(exactRequired, demand.requiredUnits());
                exactAvailable = Math.addExact(exactAvailable, demand.availableUnits());
            }
            if (!exactDemands.isEmpty()
                    && (exactRequired != requiredUnits || exactAvailable != availableUnits)) {
                throw new IllegalArgumentException("aggregate storage need disagrees with exact demands");
            }
        }

        public boolean needsStorage() {
            return requiredUnits > availableUnits;
        }

        public long shortfallUnits() {
            return needsStorage() ? requiredUnits - availableUnits : 0L;
        }

        public int containersRequired() {
            if (!needsStorage()) return 0;
            if (!exactDemands.isEmpty()) {
                long slots = slotsRequired();
                long count = (slots + capacityUnitsPerChest - 1L) / capacityUnitsPerChest;
                return count > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) count;
            }
            long shortfall = shortfallUnits();
            long count = (shortfall + capacityUnitsPerChest - 1L) / capacityUnitsPerChest;
            return count > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) count;
        }

        /** Exact packing demand measured in physical slots, not aggregate item units. */
        public long slotsRequired() {
            long slots = 0L;
            for (StackDemand demand : exactDemands) {
                slots = Math.addExact(slots, demand.slotsRequired());
            }
            return exactDemands.isEmpty()
                    ? (shortfallUnits() + capacityUnitsPerChest - 1L) / capacityUnitsPerChest
                    : slots;
        }
    }

    /** The only world probe used by planning; implementations must be non-loading and read-only. */
    public interface CandidatePredicates {
        boolean isLoaded(BlockPos position);

        boolean hasSupport(BlockPos position);

        boolean protectionAllows(BlockPos position);

        boolean targetAirOrReplaceable(BlockPos position);

        boolean withinBuildHeight(BlockPos position);

        boolean withinWorldBorder(BlockPos position);

        /** The owner must explicitly validate spacing or a connected double-chest pair. */
        boolean pairCompatible(
                BlockPos candidate,
                List<BlockPos> selected,
                boolean plannedDoubleChest);
    }

    /**
     * Frozen build exclusions and candidate set.  Lists are copied and positions are immutable;
     * the planner never asks a predicate for a forbidden position.
     */
    public record SelectionInput(
            String dimensionId,
            List<BlockPos> candidates,
            List<BlockPos> frozenFootprint,
            List<BlockPos> clearance,
            List<BlockPos> finalCells,
            List<BlockPos> requiredAir,
            CandidatePredicates predicates,
            StorageNeed need,
            boolean plannedDoubleChest
    ) {
        public SelectionInput {
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "dimensionId");
            candidates = copyPositions(candidates, MAX_CANDIDATES, "candidates");
            frozenFootprint = copyPositions(frozenFootprint, MAX_CANDIDATES, "frozenFootprint");
            clearance = copyPositions(clearance, MAX_CANDIDATES, "clearance");
            finalCells = copyPositions(finalCells, MAX_CANDIDATES, "finalCells");
            requiredAir = copyPositions(requiredAir, MAX_CANDIDATES, "requiredAir");
            predicates = Objects.requireNonNull(predicates, "predicates");
            need = Objects.requireNonNull(need, "need");
        }
    }

    /** Exact inventory waypoint identity supplied only after successful placement/registration. */
    public record WaypointIdentity(String id, String revision, String semanticFingerprint) {
        public WaypointIdentity {
            id = bounded(id, MAX_ID_CHARS, "waypoint id");
            revision = bounded(revision, MAX_TOKEN_CHARS, "waypoint revision");
            semanticFingerprint = bounded(semanticFingerprint, MAX_TOKEN_CHARS, "waypoint fingerprint");
        }
    }

    /** Exact canonical/secondary container and custody identity. */
    public record ContainerIdentity(
            String dimensionId,
            BlockPos canonicalPos,
            BlockPos secondaryPos,
            String kindToken,
            String custodyProtocolId,
            String custodyIdentityToken,
            WaypointIdentity waypoint
    ) {
        public ContainerIdentity {
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "container.dimensionId");
            canonicalPos = Objects.requireNonNull(canonicalPos, "canonicalPos").immutable();
            secondaryPos = secondaryPos == null ? null : secondaryPos.immutable();
            if (secondaryPos != null && secondaryPos.equals(canonicalPos)) {
                throw new IllegalArgumentException("secondary position must differ from canonical position");
            }
            kindToken = bounded(kindToken, MAX_TOKEN_CHARS, "container kind");
            custodyProtocolId = RecoverySchema.requireNamespacedId(
                    custodyProtocolId, "custodyProtocolId");
            custodyIdentityToken = bounded(
                    custodyIdentityToken, MAX_ID_CHARS, "custodyIdentityToken");
            waypoint = Objects.requireNonNull(waypoint, "waypoint");
        }
    }

    /**
     * Opaque proof emitted by a settled paid chest child.  The constructor is private so a root
     * cannot claim world application or an item debit with caller-supplied booleans/UUIDs.  The
     * package-private factory is used only after {@code SettledPlacement} has validated the
     * keyed normal placement receipt and the complete live pair.
     */
    public static final class PlacementProof {
        private final UUID paidPlacementReceiptId;
        private final ContainerIdentity container;

        private PlacementProof(UUID paidPlacementReceiptId, ContainerIdentity container) {
            this.paidPlacementReceiptId = RecoveryIds.require(
                    paidPlacementReceiptId, "paidPlacementReceiptId");
            this.container = Objects.requireNonNull(container, "container");
        }

        static PlacementProof fromSettledReceipt(
                UUID paidPlacementReceiptId,
                ContainerIdentity container) {
            return new PlacementProof(paidPlacementReceiptId, container);
        }

        public UUID paidPlacementReceiptId() {
            return paidPlacementReceiptId;
        }

        public ContainerIdentity container() {
            return container;
        }

        /** Compatibility predicates are invariant facts, not caller-controlled proof fields. */
        public boolean worldApplied() {
            return true;
        }

        public boolean itemDebited() {
            return true;
        }
    }

    /**
     * Exact stack request carried beside the existing item+count transfer child.  The child
     * primitive still performs movement; this value prevents a successor from treating a
     * differently tagged stack as equivalent.
     */
    public record ExactStackTransfer(
            Item item,
            String displayId,
            ResourceKey exactKey,
            ItemStack template,
            int units
    ) {
        public ExactStackTransfer(
                Item item,
                String displayId,
                ResourceKey exactKey,
                int units) {
            this(item, displayId, exactKey,
                    Objects.requireNonNull(item, "item").getDefaultInstance(), units);
        }

        public ExactStackTransfer {
            item = Objects.requireNonNull(item, "item");
            displayId = bounded(displayId, MAX_TOKEN_CHARS, "displayId");
            exactKey = Objects.requireNonNull(exactKey, "exactKey");
            template = Objects.requireNonNull(template, "template").copyWithCount(1);
            if (template.isEmpty() || template.getItem() != item) {
                throw new IllegalArgumentException("exact stack template does not match item argument");
            }
            if (!displayId.equals(StorageItemArgs.displayIdFor(item))) {
                throw new IllegalArgumentException("display id does not match item argument");
            }
            if ("minecraft:item".equals(exactKey.registryId())
                    && !exactKey.resourceId().equals(
                    String.valueOf(BuiltInRegistries.ITEM.getKey(item)))) {
                throw new IllegalArgumentException("exact stack key item does not match item argument");
            }
            if (units < 1 || units > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("transfer units out of bounds");
            }
        }
    }

    /**
     * Append-only terminal evidence for one exact transfer part.  The identity tuple is repeated
     * on every row deliberately: a journal row is independently auditable after a crash and cannot
     * be confused with a later remainder intent.
     */
    /** Exact pre-effect custody counts frozen before a transfer acknowledgement/effect. */
    public record TransferBaseline(
            String sourceCustodyProtocolId,
            String destinationCustodyProtocolId,
            long sourceUnits,
            long destinationUnits
    ) {
        public TransferBaseline {
            sourceCustodyProtocolId = RecoverySchema.requireNamespacedId(
                    sourceCustodyProtocolId, "baseline source custody");
            destinationCustodyProtocolId = RecoverySchema.requireNamespacedId(
                    destinationCustodyProtocolId, "baseline destination custody");
            RecoverySchema.requireUnits(sourceUnits, "baseline source units");
            RecoverySchema.requireUnits(destinationUnits, "baseline destination units");
        }
    }

    public record SettledTransfer(
            UUID operationId,
            UUID siteId,
            int partSequence,
            UUID intentId,
            String stepId,
            UUID attemptId,
            UUID outerReceiptId,
            long recoverySequence,
            UUID demandId,
            ScanDirection direction,
            String displayId,
            ResourceKey exactKey,
            long movedUnits,
            long cumulativeMovedUnits,
            long remainingUnits,
            ContainerIdentity container
    ) {
        public SettledTransfer {
            operationId = RecoveryIds.require(operationId, "settled operationId");
            siteId = RecoveryIds.require(siteId, "settled siteId");
            if (partSequence < 0 || partSequence > MAX_PART_SEQUENCE) {
                throw new IllegalArgumentException("settled part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "settled intentId");
            stepId = bounded(stepId, MAX_TOKEN_CHARS, "settled stepId");
            attemptId = RecoveryIds.require(attemptId, "settled attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "settled outerReceiptId");
            RecoveryIds.requireDistinct("settled transfer", operationId, siteId, intentId,
                    attemptId, outerReceiptId);
            if (recoverySequence < 1L) {
                throw new IllegalArgumentException("settled recovery sequence out of bounds");
            }
            demandId = RecoveryIds.require(demandId, "settled demandId");
            direction = Objects.requireNonNull(direction, "settled direction");
            displayId = bounded(displayId, MAX_TOKEN_CHARS, "settled displayId");
            exactKey = Objects.requireNonNull(exactKey, "settled exactKey");
            if (movedUnits < 1L || cumulativeMovedUnits < movedUnits || remainingUnits < 0L
                    || cumulativeMovedUnits > StorageItemArgs.MAX_COUNT
                    || movedUnits > StorageItemArgs.MAX_COUNT - remainingUnits) {
                throw new IllegalArgumentException("settled transfer quantities out of bounds");
            }
            container = Objects.requireNonNull(container, "settled container");
        }

        /** Compatibility alias for child-attempt correlation; the durable field is attemptId. */
        public UUID receiptId() {
            return attemptId;
        }
    }

    public enum ScanDirection {
        DEPOSIT,
        WITHDRAW
    }

    /**
     * Durable proposal for the currently enabled-or-resumable transfer part.  It is written before
     * the root may acknowledge/enable a child.  A partial settle replaces this row with a new,
     * deterministic remainder row; the old row survives in the settled append-only ledger.
     */
    public record PendingTransfer(
            UUID operationId,
            UUID siteId,
            int partSequence,
            UUID intentId,
            String stepId,
            UUID attemptId,
            UUID outerReceiptId,
            long recoverySequence,
            UUID demandId,
            ScanDirection direction,
            String displayId,
            ResourceKey exactKey,
            int units,
            long movedUnits,
            TransferBaseline baseline,
            ContainerIdentity container
    ) {
        public PendingTransfer {
            operationId = RecoveryIds.require(operationId, "pending operationId");
            siteId = RecoveryIds.require(siteId, "pending siteId");
            if (partSequence < 0 || partSequence > MAX_PART_SEQUENCE) {
                throw new IllegalArgumentException("pending part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "pending intentId");
            stepId = bounded(stepId, MAX_TOKEN_CHARS, "pending stepId");
            attemptId = RecoveryIds.require(attemptId, "pending attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "pending outerReceiptId");
            RecoveryIds.requireDistinct("pending transfer", operationId, siteId, intentId,
                    attemptId, outerReceiptId);
            if (recoverySequence < 1L) {
                throw new IllegalArgumentException("pending recovery sequence out of bounds");
            }
            demandId = RecoveryIds.require(demandId, "pending demandId");
            direction = Objects.requireNonNull(direction, "pending direction");
            displayId = bounded(displayId, MAX_TOKEN_CHARS, "pending displayId");
            exactKey = Objects.requireNonNull(exactKey, "pending exactKey");
            if (units < 1 || units > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("pending transfer units out of bounds");
            }
            if (movedUnits < 0L || movedUnits > StorageItemArgs.MAX_COUNT
                    || movedUnits > StorageItemArgs.MAX_COUNT - units) {
                throw new IllegalArgumentException("pending moved units out of bounds");
            }
            baseline = Objects.requireNonNull(baseline, "pending transfer baseline");
            container = Objects.requireNonNull(container, "pending container");
        }

        /** Compatibility alias retained for bounded child correlation. */
        public UUID receiptId() {
            return attemptId;
        }
    }

    static String bounded(String value, int maxChars, String field) {
        Objects.requireNonNull(value, field);
        if (value.isEmpty() || value.length() > maxChars) {
            throw new IllegalArgumentException(field + " length out of bounds");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new IllegalArgumentException(field + " contains a control/non-ASCII character");
            }
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > maxChars * 4) {
            throw new IllegalArgumentException(field + " encoded size out of bounds");
        }
        return value;
    }

    private static List<BlockPos> copyPositions(List<BlockPos> positions, int max, String field) {
        Objects.requireNonNull(positions, field);
        if (positions.size() > max) throw new IllegalArgumentException(field + " exceeds bound");
        return positions.stream()
                .map(pos -> Objects.requireNonNull(pos, field).immutable())
                .toList();
    }
}
