package com.player2.playerengine.tasks.construction.schematic;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ComponentFingerprint;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.containeraccess.StorageItemArgs;
import java.util.HashMap;
import java.util.HashSet;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * The narrow integration surface for one temporary storage operation.
 *
 * <p>{@link TemporaryStorageRuntime} remains the primary one-site state machine; this adapter owns
 * the bounded per-site journal/acknowledgement fence needed to coordinate up to two selected sites.
 * It turns frozen candidates into paid child intents and exposes bounded checkpoint/resume calls.
 * World, inventory, and waypoint effects are always performed by the supplied {@link Backend}.</p>
 */
public final class MinecraftTemporaryStorageAdapter {

    public static final String CHECKPOINT_SCHEMA = "minecraft-temporary-storage-adapter-v1";
    private static final int MAX_CHILD_INTENTS = 8;
    private static final int MAX_PLANNED_CONTAINERS = 2;
    private static final int MAX_TRANSFER_JOURNAL = TemporaryStoragePlan.MAX_TRANSFER_ENTRIES;

    /** Placement is an intent for the normal paid placement child, never a world mutation. */
    public enum PlacementKind {
        DIRT_SUPPORT,
        CHEST
    }

    /** Bounded, deterministic placement request handed to the root task. */
    public record PlacementChildIntent(
            UUID childId,
            UUID operationId,
            PlacementKind kind,
            BlockPos target,
            Item material,
            Block expectedBlock,
            int count,
            boolean paidRequired
    ) {
        public PlacementChildIntent {
            childId = RecoveryIds.require(childId, "placement childId");
            operationId = RecoveryIds.require(operationId, "placement operationId");
            kind = Objects.requireNonNull(kind, "placement kind");
            target = Objects.requireNonNull(target, "placement target").immutable();
            material = Objects.requireNonNull(material, "placement material");
            expectedBlock = Objects.requireNonNull(expectedBlock, "placement expectedBlock");
            if (count != 1 || !paidRequired) {
                throw new IllegalArgumentException("temporary storage placement must be one paid item");
            }
            if (kind == PlacementKind.CHEST
                    && (material != Items.CHEST || expectedBlock != Blocks.CHEST)) {
                throw new IllegalArgumentException("chest intent must use the vanilla chest item/block");
            }
            if (kind == PlacementKind.DIRT_SUPPORT
                    && (material != Items.DIRT || expectedBlock != Blocks.DIRT)) {
                throw new IllegalArgumentException("support intent must use the vanilla dirt item/block");
            }
        }
    }

    /** A frozen request for one chest site; the optional pair is an actual second chest child. */
    public record ContainerRequest(
            BlockPos canonical,
            BlockPos secondary,
            BlockPos canonicalSupport,
            BlockPos secondarySupport
    ) {
        public ContainerRequest {
            canonical = Objects.requireNonNull(canonical, "canonical").immutable();
            secondary = secondary == null ? null : secondary.immutable();
            canonicalSupport = canonicalSupport == null ? null : canonicalSupport.immutable();
            secondarySupport = secondarySupport == null ? null : secondarySupport.immutable();
            if (canonicalSupport != null && !canonicalSupport.equals(canonical.below())) {
                throw new IllegalArgumentException("canonical support must be directly below chest");
            }
            if (secondary == null && secondarySupport != null) {
                throw new IllegalArgumentException("secondary support without secondary chest");
            }
            if (secondary != null) {
                if (secondary.equals(canonical)
                        || secondary.getY() != canonical.getY()
                        || Math.abs(secondary.getX() - canonical.getX())
                        + Math.abs(secondary.getZ() - canonical.getZ()) != 1) {
                    throw new IllegalArgumentException("secondary chest must be horizontally adjacent");
                }
                if (secondarySupport != null && !secondarySupport.equals(secondary.below())) {
                    throw new IllegalArgumentException("secondary support must be directly below chest");
                }
            }
        }

        public ContainerRequest(BlockPos canonical, BlockPos canonicalSupport) {
            this(canonical, null, canonicalSupport, null);
        }
    }

    /** Frozen site metadata retained beside the one-container runtime. */
    public record PlannedContainer(
            UUID siteId,
            BlockPos canonical,
            BlockPos secondary,
            BlockPos canonicalSupport,
            BlockPos secondarySupport,
            List<PlacementChildIntent> children
    ) {
        public PlannedContainer {
            siteId = RecoveryIds.require(siteId, "siteId");
            canonical = Objects.requireNonNull(canonical, "canonical").immutable();
            secondary = secondary == null ? null : secondary.immutable();
            canonicalSupport = canonicalSupport == null ? null : canonicalSupport.immutable();
            secondarySupport = secondarySupport == null ? null : secondarySupport.immutable();
            children = List.copyOf(Objects.requireNonNull(children, "children"));
            if (children.isEmpty() || children.size() > 4) {
                throw new IllegalArgumentException("planned container child count out of bounds");
            }
        }

        public boolean contains(BlockPos position) {
            return canonical.equals(position) || (secondary != null && secondary.equals(position));
        }
    }

    /** Planner output containing zero, one, or two normal child intents. */
    public record PlacementPlan(
            boolean accepted,
            TemporaryStoragePlan.DegradationToken degradation,
            List<PlacementChildIntent> children,
            List<PlannedContainer> containers
    ) {
        public PlacementPlan {
            degradation = Objects.requireNonNull(degradation, "placement degradation");
            children = List.copyOf(Objects.requireNonNull(children, "placement children"));
            containers = List.copyOf(Objects.requireNonNull(containers, "placement containers"));
            if (children.size() > MAX_CHILD_INTENTS) {
                throw new IllegalArgumentException("temporary storage placement plan is too large");
            }
            if (containers.size() > MAX_PLANNED_CONTAINERS) {
                throw new IllegalArgumentException("temporary storage container plan is too large");
            }
            if (accepted != (degradation == TemporaryStoragePlan.DegradationToken.NONE)) {
                throw new IllegalArgumentException("placement acceptance/token mismatch");
            }
        }

        public PlacementPlan(
                boolean accepted,
                TemporaryStoragePlan.DegradationToken degradation,
                List<PlacementChildIntent> children) {
            this(accepted, degradation, children, List.of());
        }

        public static PlacementPlan rejected(TemporaryStoragePlan.DegradationToken token) {
            return new PlacementPlan(false, Objects.requireNonNull(token, "token"), List.of(), List.of());
        }
    }

    public enum PlacementSettlementCode {
        CHILD_SETTLED,
        CONTAINER_ACCEPTED,
        REJECTED
    }

    /** Result for a support/pair child that cannot yet advance the one-container runtime. */
    public record PlacementSettlementResult(
            PlacementSettlementCode code,
            TemporaryStoragePlan.DegradationToken degradation,
            TemporaryStorageRuntime.RuntimeResult runtimeResult
    ) {
        public PlacementSettlementResult {
            code = Objects.requireNonNull(code, "placement settlement code");
            degradation = Objects.requireNonNull(degradation, "placement settlement degradation");
        }
    }

    /** A durable placement proposal.  It contains no effect claim and cannot settle by itself. */
    public record PlacementIntentProposal(
            UUID siteId,
            int partSequence,
            UUID intentId,
            String stepId,
            UUID attemptId,
            UUID outerReceiptId,
            long recoverySequence,
            PlacementChildIntent child,
            TemporaryStoragePlan.ContainerIdentity container
    ) {
        public PlacementIntentProposal {
            siteId = RecoveryIds.require(siteId, "placement journal siteId");
            if (partSequence < 1 || partSequence > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
                throw new IllegalArgumentException("placement journal part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "placement journal intentId");
            stepId = TemporaryStoragePlan.bounded(stepId, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "placement journal stepId");
            attemptId = RecoveryIds.require(attemptId, "placement journal attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "placement journal outerReceiptId");
            if (outerReceiptId.equals(intentId) || outerReceiptId.equals(attemptId)) {
                throw new IllegalArgumentException("placement journal outer receipt must be unique");
            }
            if (recoverySequence < 1L) {
                throw new IllegalArgumentException("placement journal recovery sequence out of bounds");
            }
            child = Objects.requireNonNull(child, "placement journal child");
            if (!intentId.equals(child.childId()) || !attemptId.equals(child.childId())) {
                throw new IllegalArgumentException("placement journal child binding mismatch");
            }
        }
    }

    /** Root acknowledgement fence.  A child may be enabled only with this immutable value. */
    public record PlacementIntentAck(PlacementIntentProposal proposal) {
        public PlacementIntentAck {
            proposal = Objects.requireNonNull(proposal, "placement intent acknowledgement");
        }
    }

    /** Transfer proposal whose mapped bounded child is held until the root acknowledgement. */
    public record TransferIntentProposal(
            UUID operationId,
            UUID siteId,
            int partSequence,
            UUID intentId,
            String stepId,
            UUID attemptId,
            UUID outerReceiptId,
            long recoverySequence,
            UUID demandId,
            TemporaryStoragePlan.ScanDirection direction,
            String displayId,
            ResourceKey exactKey,
            int requestedUnits,
            TemporaryStoragePlan.ContainerIdentity container
    ) {
        public TransferIntentProposal {
            operationId = RecoveryIds.require(operationId, "transfer journal operationId");
            siteId = RecoveryIds.require(siteId, "transfer journal siteId");
            if (partSequence < 0 || partSequence > TemporaryStoragePlan.MAX_PART_SEQUENCE) {
                throw new IllegalArgumentException("transfer journal part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "transfer journal intentId");
            stepId = TemporaryStoragePlan.bounded(stepId, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "transfer journal stepId");
            attemptId = RecoveryIds.require(attemptId, "transfer journal attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "transfer journal outerReceiptId");
            if (outerReceiptId.equals(intentId) || outerReceiptId.equals(attemptId)
                    || attemptId.equals(intentId) || recoverySequence < 1L) {
                throw new IllegalArgumentException("transfer journal identity is invalid");
            }
            demandId = RecoveryIds.require(demandId, "transfer journal demandId");
            direction = Objects.requireNonNull(direction, "transfer journal direction");
            displayId = TemporaryStoragePlan.bounded(displayId, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "transfer journal displayId");
            exactKey = Objects.requireNonNull(exactKey, "transfer journal exactKey");
            if (requestedUnits < 1 || requestedUnits > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("transfer journal units invalid");
            }
            container = Objects.requireNonNull(container, "transfer journal container");
        }
    }

    public record TransferIntentAck(TransferIntentProposal proposal) {
        public TransferIntentAck {
            proposal = Objects.requireNonNull(proposal, "transfer intent acknowledgement");
        }
    }

    /** Durable cumulative evidence for one transfer intent; a later partial row never overwrites it. */
    public record TransferJournalSettlement(
            UUID operationId,
            UUID siteId,
            int partSequence,
            UUID intentId,
            String stepId,
            UUID attemptId,
            UUID outerReceiptId,
            long recoverySequence,
            UUID demandId,
            TemporaryStoragePlan.ScanDirection direction,
            ResourceKey exactKey,
            long movedUnits,
            long cumulativeMovedUnits,
            long remainingUnits,
            TemporaryStoragePlan.ContainerIdentity container
    ) {
        public TransferJournalSettlement {
            operationId = RecoveryIds.require(operationId, "settled transfer operationId");
            siteId = RecoveryIds.require(siteId, "settled transfer siteId");
            if (partSequence < 0 || partSequence > TemporaryStoragePlan.MAX_PART_SEQUENCE) {
                throw new IllegalArgumentException("settled transfer part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "settled transfer intentId");
            stepId = TemporaryStoragePlan.bounded(stepId, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "settled transfer stepId");
            attemptId = RecoveryIds.require(attemptId, "settled transfer attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "settled transfer outerReceiptId");
            if (outerReceiptId.equals(intentId) || outerReceiptId.equals(attemptId)
                    || attemptId.equals(intentId) || recoverySequence < 1L
                    || movedUnits < 1L || cumulativeMovedUnits < movedUnits
                    || cumulativeMovedUnits > StorageItemArgs.MAX_COUNT || remainingUnits < 0L
                    || movedUnits > StorageItemArgs.MAX_COUNT - remainingUnits) {
                throw new IllegalArgumentException("settled transfer evidence is invalid");
            }
            demandId = RecoveryIds.require(demandId, "settled transfer demandId");
            direction = Objects.requireNonNull(direction, "settled transfer direction");
            exactKey = Objects.requireNonNull(exactKey, "settled transfer exactKey");
            container = Objects.requireNonNull(container, "settled transfer container");
        }
    }

    /** Historical placement evidence persisted separately from mutable runtime state. */
    public record JournalSettlement(
            UUID operationId,
            UUID siteId,
            int partSequence,
            UUID intentId,
            String stepId,
            UUID attemptId,
            UUID outerReceiptId,
            long recoverySequence,
            PlacementKind kind,
            BlockPos target,
            TemporaryStoragePlan.ContainerIdentity container,
            String beforeFingerprint,
            String afterFingerprint,
            int itemsBefore,
            int itemsAfter
    ) {
        public JournalSettlement {
            operationId = RecoveryIds.require(operationId, "settled journal operationId");
            siteId = RecoveryIds.require(siteId, "settled journal siteId");
            if (partSequence < 1 || partSequence > 4) {
                throw new IllegalArgumentException("settled journal part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "settled journal intentId");
            stepId = TemporaryStoragePlan.bounded(stepId, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "settled journal stepId");
            attemptId = RecoveryIds.require(attemptId, "settled journal attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "settled journal outerReceiptId");
            if (outerReceiptId.equals(intentId) || outerReceiptId.equals(attemptId)
                    || recoverySequence < 1L) {
                throw new IllegalArgumentException("settled journal identity is invalid");
            }
            kind = Objects.requireNonNull(kind, "settled journal kind");
            target = Objects.requireNonNull(target, "settled journal target").immutable();
            beforeFingerprint = RecoverySchema.requireSha256(
                    beforeFingerprint, "settled journal before fingerprint");
            afterFingerprint = RecoverySchema.requireSha256(
                    afterFingerprint, "settled journal after fingerprint");
            if (itemsBefore < 0 || itemsAfter < 0
                    || itemsBefore > StorageItemArgs.MAX_COUNT
                    || itemsAfter > StorageItemArgs.MAX_COUNT
                    || (long) itemsBefore - itemsAfter < 0L) {
                throw new IllegalArgumentException("settled journal item counts are invalid");
            }
        }
    }

    /** Read-only lifecycle view for each independently selected site (at most two). */
    public record SiteLifecycleSnapshot(
            UUID siteId,
            BlockPos canonical,
            BlockPos secondary,
            TemporaryStoragePlan.ContainerIdentity identity,
            List<UUID> settledPartIds,
            boolean waypointRegistered,
            boolean removalSettled
    ) {
        public SiteLifecycleSnapshot {
            siteId = RecoveryIds.require(siteId, "site lifecycle siteId");
            canonical = Objects.requireNonNull(canonical, "site lifecycle canonical").immutable();
            secondary = secondary == null ? null : secondary.immutable();
            settledPartIds = List.copyOf(Objects.requireNonNull(settledPartIds,
                    "site lifecycle settled parts"));
        }
    }

    /** Typed result for the adapter-owned non-primary site removal path. */
    public record SiteRemovalResult(
            TemporaryStoragePlan.ResultCode code,
            TemporaryStoragePlan.DegradationToken degradation
    ) {
        public SiteRemovalResult {
            code = Objects.requireNonNull(code, "site removal code");
            degradation = Objects.requireNonNull(degradation, "site removal degradation");
        }
    }

    /** Top-down, operation-owned removal intent returned after exact empty proof. */
    public record RemovalChildIntent(
            UUID operationId,
            TemporaryStorageRuntime.RemovalChild child,
            List<BlockPos> breakOrder,
            List<BlockPos> cleanupSupport,
            List<UUID> breakReceiptKeys,
            String frozenWaypointRevision,
            String frozenWaypointFingerprint
    ) {
        public RemovalChildIntent {
            operationId = RecoveryIds.require(operationId, "removal operationId");
            child = Objects.requireNonNull(child, "removal child");
            breakOrder = breakOrder.stream()
                    .map(position -> Objects.requireNonNull(position, "break position").immutable())
                    .toList();
            cleanupSupport = cleanupSupport == null ? List.of() : cleanupSupport.stream()
                    .map(position -> Objects.requireNonNull(position, "support cleanup position").immutable())
                    .toList();
            breakReceiptKeys = List.copyOf(Objects.requireNonNull(breakReceiptKeys, "break receipt keys"));
            frozenWaypointRevision = TemporaryStoragePlan.bounded(
                    frozenWaypointRevision, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "frozen waypoint revision");
            frozenWaypointFingerprint = TemporaryStoragePlan.bounded(
                    frozenWaypointFingerprint, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "frozen waypoint fingerprint");
            if (breakOrder.isEmpty() || breakOrder.size() > 4
                    || breakReceiptKeys.size() != breakOrder.size()
                    || !breakOrder.contains(child.expected().canonicalPos())
                    || (child.expected().secondaryPos() != null
                    && !breakOrder.contains(child.expected().secondaryPos()))) {
                throw new IllegalArgumentException("removal order does not cover the frozen container");
            }
            if (!breakOrder.containsAll(cleanupSupport)) {
                throw new IllegalArgumentException("removal order omits declared support cleanup");
            }
            if (!frozenWaypointRevision.equals(child.expected().waypoint().revision())
                    || !frozenWaypointFingerprint.equals(child.expected().waypoint().semanticFingerprint())) {
                throw new IllegalArgumentException("removal intent does not match frozen waypoint projection");
            }
            for (UUID key : breakReceiptKeys) RecoveryIds.require(key, "break receipt key");
        }

        public RemovalChildIntent(
                UUID operationId,
                TemporaryStorageRuntime.RemovalChild child,
                List<BlockPos> breakOrder) {
            this(operationId, child, breakOrder, List.of(),
                    breakOrder.stream().map(position -> breakReceiptKey(
                            child.childId(), child.expected().waypoint().id(), position)).toList(),
                    child.expected().waypoint().revision(),
                    child.expected().waypoint().semanticFingerprint());
        }

        public RemovalChildIntent(
                UUID operationId,
                TemporaryStorageRuntime.RemovalChild child,
                List<BlockPos> breakOrder,
                List<BlockPos> cleanupSupport) {
            this(operationId, child, breakOrder, cleanupSupport,
                    breakOrder.stream().map(position -> breakReceiptKey(
                            child.childId(), child.expected().waypoint().id(), position)).toList(),
                    child.expected().waypoint().revision(),
                    child.expected().waypoint().semanticFingerprint());
        }
    }

    /** Opaque evidence minted only from a terminal keyed placement task receipt. */
    public static final class SettledPlacement {
        private final UUID childId;
        private final UUID operationId;
        private final PlacementKind kind;
        private final BlockPos target;
        private final PlaceSchematicUnitTask.Receipt receipt;
        private final TemporaryStoragePlan.ContainerIdentity container;

        private SettledPlacement(
                UUID childId,
                UUID operationId,
                PlacementKind kind,
                BlockPos target,
                PlaceSchematicUnitTask.Receipt receipt,
                TemporaryStoragePlan.ContainerIdentity container) {
            this.childId = childId;
            this.operationId = operationId;
            this.kind = kind;
            this.target = target.immutable();
            this.receipt = receipt;
            this.container = container;
        }

        static SettledPlacement fromTask(
                PlacementChildIntent intent,
                PlaceSchematicUnitTask task) {
            if (intent == null || task == null) return null;
            try {
                if (task.settlePendingTransition() != PlaceSchematicUnitTask.ReceiptDisposition.SETTLED
                        || !task.isTerminal() || !task.isSuccessful()
                        || !intent.operationId().equals(task.operationId())
                        || !intent.target().equals(task.target())
                        || task.item() != intent.material()
                        || task.itemUnits() != intent.count()
                        || task.desired().getBlock() != intent.expectedBlock()) {
                    return null;
                }
                PlaceSchematicUnitTask.Receipt receipt = task.receipt().orElse(null);
                if (receipt == null
                        || !intent.childId().equals(receipt.attemptId())
                        || !intent.operationId().equals(receipt.operationId())
                        || !intent.target().equals(receipt.target())
                        || !receipt.worldApplied() || !receipt.itemDebited()
                        || (long) receipt.itemsBefore() - receipt.itemsAfter() != intent.count()
                        || !new MinecraftResourceKeyAdapter().stateFingerprint(task.desired())
                        .equals(receipt.afterFingerprint())) {
                    return null;
                }
                return new SettledPlacement(intent.childId(), intent.operationId(), intent.kind(),
                        intent.target(), receipt, null);
            } catch (RuntimeException invalidTaskEvidence) {
                return null;
            }
        }

        static SettledPlacement fromJournal(
                PlacementChildIntent intent,
                JournalSettlement row) {
            if (intent == null || row == null
                    || !intent.childId().equals(row.intentId())
                    || !intent.operationId().equals(row.operationId())
                    || intent.kind() != row.kind()
                    || !intent.target().equals(row.target())) {
                return null;
            }
            PlaceSchematicUnitTask.Receipt receipt = new PlaceSchematicUnitTask.Receipt(
                    intent.operationId(), row.attemptId(), row.target(), row.beforeFingerprint(),
                    row.afterFingerprint(), row.itemsBefore(), row.itemsAfter(), true, true);
            return new SettledPlacement(intent.childId(), intent.operationId(), intent.kind(),
                    intent.target(), receipt, row.container());
        }

        SettledPlacement withContainer(TemporaryStoragePlan.ContainerIdentity identity) {
            if (kind != PlacementKind.CHEST || identity == null) return null;
            return new SettledPlacement(childId, operationId, kind, target, receipt, identity);
        }

        TemporaryStoragePlan.PlacementProof placementProof() {
            return container == null ? null
                    : TemporaryStoragePlan.PlacementProof.fromSettledReceipt(
                            receipt.attemptId(), container);
        }

        boolean matches(PlacementChildIntent intent) {
            return intent != null && intent.childId().equals(childId)
                    && intent.operationId().equals(operationId)
                    && intent.kind() == kind && intent.target().equals(target);
        }

        PlaceSchematicUnitTask.Receipt receipt() { return receipt; }

        public UUID childId() { return childId; }
        public PlacementKind kind() { return kind; }
        public BlockPos target() { return target; }
        public TemporaryStoragePlan.ContainerIdentity container() { return container; }
    }

    /** Opaque evidence minted only from terminal keyed break task receipts. */
    public static final class SettledRemoval {
        private final UUID childId;
        private final TemporaryStoragePlan.ContainerIdentity identity;
        private final List<BlockPos> breakOrder;
        private final List<UUID> receiptKeys;

        private SettledRemoval(
                UUID childId,
                TemporaryStoragePlan.ContainerIdentity identity,
                List<BlockPos> breakOrder,
                List<UUID> receiptKeys) {
            this.childId = childId;
            this.identity = identity;
            this.breakOrder = List.copyOf(breakOrder);
            this.receiptKeys = List.copyOf(receiptKeys);
        }

        static SettledRemoval fromTasks(
                RemovalChildIntent intent,
                List<BreakSchematicBlockTask> tasks) {
            if (intent == null || tasks == null || tasks.size() != intent.breakOrder().size()) return null;
            try {
                List<UUID> keys = new ArrayList<>(tasks.size());
                for (int i = 0; i < tasks.size(); i++) {
                    BreakSchematicBlockTask task = tasks.get(i);
                    if (task == null || !intent.breakOrder().get(i).equals(task.target())
                            || !intent.operationId().equals(task.operationId())
                            || task.settlePendingTransition()
                            != BreakSchematicBlockTask.ReceiptDisposition.SETTLED
                            || !task.isTerminal() || !task.isSuccessful()) {
                        return null;
                    }
                    BreakSchematicBlockTask.Receipt receipt = task.receipt().orElse(null);
                    UUID expectedKey = intent.breakReceiptKeys().get(i);
                    if (receipt == null || !expectedKey.equals(receipt.attemptId())
                            || !intent.operationId().equals(receipt.operationId())
                            || !intent.breakOrder().get(i).equals(receipt.target())
                            || !receipt.worldApplied()
                            || !new MinecraftResourceKeyAdapter().stateFingerprint(
                            Blocks.AIR.defaultBlockState()).equals(receipt.afterFingerprint())) {
                        return null;
                    }
                    keys.add(receipt.attemptId());
                }
                return new SettledRemoval(intent.child().childId(), intent.child().expected(),
                        intent.breakOrder(), keys);
            } catch (RuntimeException invalidTaskEvidence) {
                return null;
            }
        }

        static SettledRemoval fromCheckpoint(
                UUID childId,
                TemporaryStoragePlan.ContainerIdentity identity,
                List<BlockPos> breakOrder,
                List<UUID> receiptKeys) {
            if (childId == null || identity == null || breakOrder == null || receiptKeys == null
                    || breakOrder.isEmpty() || breakOrder.size() > 4
                    || breakOrder.size() != receiptKeys.size()) return null;
            for (BlockPos cell : breakOrder) if (cell == null) return null;
            for (UUID key : receiptKeys) if (key == null) return null;
            return new SettledRemoval(childId, identity, breakOrder, receiptKeys);
        }

        boolean matches(RemovalChildIntent intent) {
            return intent != null && childId.equals(intent.child().childId())
                    && identity.equals(intent.child().expected())
                    && breakOrder.equals(intent.breakOrder())
                    && receiptKeys.equals(intent.breakReceiptKeys());
        }

        public UUID childId() { return childId; }
        public TemporaryStoragePlan.ContainerIdentity identity() { return identity; }
        public List<BlockPos> breakOrder() { return breakOrder; }
        public List<UUID> receiptKeys() { return receiptKeys; }
    }

    /**
     * The only external seam required by the adapter.  Production uses the nested factory's
     * Minecraft implementation; framework-free tests use a deterministic fake.  Implementations
     * must fail closed and must not synchronously load chunks.
     */
    public interface Backend extends TemporaryStorageRuntime.Seam {
        String dimensionId();

        TemporaryStoragePlan.CandidatePredicates candidatePredicates();

        /**
         * Consumes the terminal receipt owned by a normal paid placement child.  Implementations
         * must not accept caller booleans, caller receipt ids, or a task that has not settled.
         */
        default SettledPlacement settlePlacement(
                PlacementChildIntent intent,
                PlaceSchematicUnitTask task) {
            return SettledPlacement.fromTask(intent, task);
        }

        /** Records the complete bounded site plan, including pair/support cells. */
        default void declarePlacementPlan(List<PlannedContainer> containers) {
        }

        /** Revalidates every settled part and returns the exact live site identity. */
        default TemporaryStoragePlan.ContainerIdentity verifyPlannedSite(
                PlannedContainer site,
                List<SettledPlacement> parts) {
            if (site == null || parts == null || parts.size() != site.children().size()) return null;
            for (SettledPlacement part : parts) {
                if (part == null) return null;
            }
            for (SettledPlacement part : parts) {
                if (part.kind() == PlacementKind.CHEST
                        && site.canonical().equals(part.target())) {
                    return part.container();
                }
            }
            return null;
        }

        /** Restores a durable child receipt only after the backend revalidates its live fence. */
        default boolean restorePlacementSettlement(SettledPlacement settlement) {
            return settlement != null;
        }

        /** Revalidates checkpoint journal evidence against the current live site before restore. */
        default boolean restoreJournalSettlement(
                JournalSettlement settlement,
                PlacementChildIntent intent) {
            return false;
        }

        /**
         * Revalidates only historical placement evidence after the site has been removed.  This
         * path is deliberately world-read-free: a deleted site must be checked from its exact
         * placement receipt plus the runtime's settled-removal/AIR journal, never by requiring
         * the old chest or support block to exist again.
         */
        default boolean restoreHistoricalPlacementSettlement(
                JournalSettlement settlement,
                PlacementChildIntent intent) {
            return settlement != null && intent != null
                    && settlement.operationId().equals(intent.operationId())
                    && settlement.intentId().equals(intent.childId())
                    && settlement.target().equals(intent.target())
                    && settlement.kind() == intent.kind()
                    && settlement.itemsBefore() - settlement.itemsAfter() == intent.count();
        }

        /** Revalidates a durable transfer settlement against the live exact custody fence. */
        default boolean restoreTransferSettlement(TransferJournalSettlement settlement) {
            return false;
        }

        /** Revalidates an acknowledged transfer intent during checkpoint restore. */
        default boolean restoreTransferIntent(TransferIntentProposal proposal) {
            return false;
        }

        /** Revalidates opaque settled placement evidence before the runtime freezes it. */
        default boolean verifySettledPlacement(SettledPlacement settlement) {
            TemporaryStoragePlan.PlacementProof proof =
                    settlement == null ? null : settlement.placementProof();
            return proof != null && proof.worldApplied() && proof.itemDebited()
                    && dimensionId().equals(proof.container().dimensionId());
        }

        /** Captures exact source/container baselines before the child is handed to the root. */
        @Override
        default TemporaryStoragePlan.TransferBaseline captureTransferBaseline(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResourceKey exactKey,
                String displayId,
                int units,
                TemporaryStoragePlan.ScanDirection direction) {
            return null;
        }

        @Override
        default TemporaryStorageRuntime.TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStorageRuntime.TransferChild child,
                TemporaryStoragePlan.TransferBaseline baseline) {
            return TemporaryStorageRuntime.Seam.super.reconcileTransfer(expected, child, baseline);
        }

        /** Compatibility hook retained for older integrations; it is no longer settlement evidence. */
        default void beforeTransfer(TemporaryStorageRuntime.TransferChild child) {
            throw new IllegalStateException("temporary storage transfer baseline unavailable");
        }

        /** Reinstalls the frozen identity index after a checkpoint restore. */
        default void restoreIdentity(TemporaryStoragePlan.ContainerIdentity identity) {
            // Production records the identity; a fake may keep it in its fixture state.
        }

        /** Refreshes the typed INVENTORY snapshot without changing the runtime lifecycle state. */
        default TemporaryStorageRuntime.SeamResult updateWaypoint(
                TemporaryStoragePlan.ContainerIdentity identity) {
            return registerWaypoint(identity);
        }

        /** Consumes terminal keyed break receipts in the frozen top-down order. */
        default SettledRemoval settleRemoval(
                RemovalChildIntent intent,
                List<BreakSchematicBlockTask> tasks) {
            return SettledRemoval.fromTasks(intent, tasks);
        }

        /** Stores the validated removal evidence until the deletion callback runs. */
        default boolean restoreRemovalSettlement(SettledRemoval settlement) {
            return settlement != null;
        }

        /** The removal intent must include an operation-owned hard/declared mutation fence. */
        default boolean operationOwnsRemoval(TemporaryStoragePlan.ContainerIdentity expected) {
            return false;
        }

        /** Captures the exact waypoint generation/fence and per-cell break receipts before effects. */
        default TemporaryStorageRuntime.RemovalProposal captureRemovalProposal(
                UUID operationId,
                UUID siteId,
                RemovalChildIntent intent) {
            return null;
        }

        /** Restores the pre-effect removal baseline/fence on a fresh backend instance. */
        default boolean restoreRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            return proposal != null;
        }

        /** Post-break fence: every declared cell is loaded AIR and the frozen waypoint still matches. */
        default boolean verifyRemovalPostcondition(
                RemovalChildIntent intent,
                SettledRemoval settlement) {
            return settlement != null && settlement.matches(intent);
        }

        /** Revalidates a non-primary registered site during checkpoint restore. */
        default boolean restoreSiteRegistration(
                PlannedContainer site,
                TemporaryStoragePlan.ContainerIdentity identity) {
            return identity != null;
        }
    }

    /** Serializable adapter envelope; the runtime JSON remains the canonical state payload. */
    public record Checkpoint(
            String schema,
            UUID operationId,
            String dimensionId,
            long deadlineEpochMs,
            JsonObject runtime,
            JsonObject adapterState
    ) {
        public Checkpoint {
            schema = TemporaryStoragePlan.bounded(schema, TemporaryStoragePlan.MAX_TOKEN_CHARS, "schema");
            if (!CHECKPOINT_SCHEMA.equals(schema)) {
                throw new IllegalArgumentException("unsupported temporary storage adapter schema");
            }
            operationId = RecoveryIds.require(operationId, "checkpoint operationId");
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "checkpoint dimensionId");
            if (deadlineEpochMs < 0L) throw new IllegalArgumentException("checkpoint deadline out of bounds");
            runtime = Objects.requireNonNull(runtime, "checkpoint runtime").deepCopy();
            adapterState = Objects.requireNonNull(adapterState, "checkpoint adapterState").deepCopy();
        }

        public Checkpoint(
                String schema,
                UUID operationId,
                String dimensionId,
                JsonObject runtime) {
            this(schema, operationId, dimensionId,
                    requiredDeadline(runtime), runtime, new JsonObject());
        }

        private static long requiredDeadline(JsonObject runtime) {
            if (runtime == null || !runtime.has("deadlineEpochMs")) {
                throw new IllegalArgumentException("checkpoint deadline is missing");
            }
            long deadline = runtime.get("deadlineEpochMs").getAsLong();
            if (deadline < 0L) throw new IllegalArgumentException("checkpoint deadline out of bounds");
            return deadline;
        }

        public JsonObject toJson() {
            JsonObject result = new JsonObject();
            result.addProperty("schema", schema);
            result.addProperty("operationId", operationId.toString());
            result.addProperty("dimension", dimensionId);
            result.addProperty("deadlineEpochMs", deadlineEpochMs);
            result.add("runtime", runtime.deepCopy());
            result.add("adapterState", adapterState.deepCopy());
            return result;
        }

        public static Checkpoint fromJson(JsonElement element) {
            if (element == null || !element.isJsonObject()) {
                throw new IllegalArgumentException("temporary storage adapter checkpoint must be an object");
            }
            JsonObject object = element.getAsJsonObject();
            String schema = requiredString(object, "schema");
            UUID operationId;
            try {
                operationId = UUID.fromString(requiredString(object, "operationId"));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("invalid checkpoint operationId", invalid);
            }
            String dimension = requiredString(object, "dimension");
            JsonElement deadline = object.get("deadlineEpochMs");
            JsonElement runtime = object.get("runtime");
            if (runtime == null || !runtime.isJsonObject()) {
                throw new IllegalArgumentException("checkpoint runtime is missing");
            }
            long deadlineValue = deadline == null
                    ? requiredDeadline(runtime.getAsJsonObject()) : deadline.getAsLong();
            JsonElement adapterState = object.get("adapterState");
            return new Checkpoint(schema, operationId, dimension, deadlineValue,
                    runtime.getAsJsonObject(),
                    adapterState == null || !adapterState.isJsonObject()
                            ? new JsonObject() : adapterState.getAsJsonObject());
        }

        private static String requiredString(JsonObject object, String field) {
            JsonElement value = object.get(field);
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("checkpoint field is missing: " + field);
            }
            return value.getAsString();
        }
    }

    private final UUID operationId;
    private final String dimensionId;
    private final Backend backend;
    private final TemporaryStorageRuntime runtime;
    private final Map<UUID, PlacementChildIntent> plannedIntents = new HashMap<>();
    private final Map<UUID, SettledPlacement> settledPlacements = new HashMap<>();
    private final Map<BlockPos, PlannedContainer> plannedContainers = new HashMap<>();
    private final Map<UUID, SiteLifecycle> siteLifecycles = new HashMap<>();
    private final Map<UUID, PlacementIntentProposal> placementProposals = new HashMap<>();
    private final Map<UUID, PlacementIntentAck> placementAcks = new HashMap<>();
    private final Map<UUID, JournalSettlement> placementSettlements = new HashMap<>();
    private final Map<UUID, TransferIntentProposal> transferProposals = new HashMap<>();
    private final Map<UUID, TransferIntentAck> transferAcks = new HashMap<>();
    private final Map<UUID, TemporaryStorageRuntime.RuntimeResult> transferChildren = new HashMap<>();
    private final Map<UUID, TransferJournalSettlement> transferSettlements = new HashMap<>();
    private long recoverySequence = 1L;
    private RemovalChildIntent pendingRemovalIntent;
    private SettledRemoval settledRemoval;
    private final Map<UUID, SettledRemoval> removalSettlements = new HashMap<>();
    private final Map<UUID, TemporaryStorageRuntime.RemovalProposal> removalProposals = new HashMap<>();
    private final Set<UUID> removalAcknowledgements = new HashSet<>();
    private final Map<UUID, TemporaryStorageRuntime.RemovalPhase> removalPhases = new HashMap<>();
    private final Map<UUID, TemporaryStorageRuntime.RemovalDeleteObservation>
            removalDeleteObservations = new HashMap<>();

    private static final class SiteLifecycle {
        private final PlannedContainer site;
        private final Map<UUID, SettledPlacement> parts = new HashMap<>();
        private TemporaryStoragePlan.ContainerIdentity identity;
        private boolean waypointRegistered;
        private boolean deleted;
        private SettledRemoval removal;

        private SiteLifecycle(PlannedContainer site) {
            this.site = site;
        }
    }

    private MinecraftTemporaryStorageAdapter(
            UUID operationId,
            String dimensionId,
            Backend backend,
            TemporaryStorageRuntime runtime) {
        this.operationId = RecoveryIds.require(operationId, "operationId");
        this.dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "dimensionId");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (!this.dimensionId.equals(backend.dimensionId())
                || !this.operationId.equals(runtime.operationId())) {
            throw new IllegalArgumentException("temporary storage adapter identity mismatch");
        }
        if (runtime.deadlineEpochMs() < 0L) {
            throw new IllegalArgumentException("temporary storage deadline is invalid");
        }
    }

    /** Creates a fresh operation at the already-selected planner position. */
    public static MinecraftTemporaryStorageAdapter create(
            UUID operationId,
            String dimensionId,
            BlockPos selectedPosition,
            long deadlineEpochMs,
            Backend backend) {
        Objects.requireNonNull(backend, "backend");
        return new MinecraftTemporaryStorageAdapter(
                operationId,
                dimensionId,
                backend,
                TemporaryStorageRuntime.start(
                        operationId, dimensionId, selectedPosition, deadlineEpochMs));
    }

    /**
     * Legacy restore entry point intentionally refuses to treat checkpoint JSON as deadline
     * authority.  Callers must supply the deadline from the durable operation record.
     */
    public static MinecraftTemporaryStorageAdapter resume(Checkpoint checkpoint, Backend backend) {
        throw new IllegalArgumentException("temporary storage restore requires authoritative deadline");
    }

    /** Restores exact runtime identity using the server-owned deadline and checkpoint authority. */
    public static MinecraftTemporaryStorageAdapter resume(
            Checkpoint checkpoint,
            Backend backend,
            long authoritativeDeadlineEpochMs) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(backend, "backend");
        if (authoritativeDeadlineEpochMs < 0L
                || checkpoint.deadlineEpochMs() != authoritativeDeadlineEpochMs) {
            throw new IllegalArgumentException("checkpoint deadline does not match authority");
        }
        TemporaryStorageRuntime.CheckpointAuthority authority = backend.checkpointAuthority();
        if (authority == null) {
            throw new IllegalArgumentException("temporary storage checkpoint authority is unavailable");
        }
        TemporaryStorageRuntime restored = TemporaryStorageRuntime.fromCheckpointJson(
                checkpoint.runtime(), authoritativeDeadlineEpochMs, authority);
        if (!checkpoint.operationId().equals(restored.operationId())
                || !checkpoint.dimensionId().equals(restored.selectedDimensionId())
                || authoritativeDeadlineEpochMs != restored.deadlineEpochMs()
                || !checkpoint.dimensionId().equals(backend.dimensionId())) {
            throw new IllegalArgumentException("checkpoint/backend identity mismatch");
        }
        MinecraftTemporaryStorageAdapter adapter = new MinecraftTemporaryStorageAdapter(
                checkpoint.operationId(), checkpoint.dimensionId(), backend, restored);
        if (restored.container() != null) backend.restoreIdentity(restored.container());
        adapter.restoreAdapterState(checkpoint.adapterState());
        // The supplied checkpoint is already the durable root authority.  Terminal removal rows
        // may therefore release their bounded delete-replay receipt now.  A crash after release is
        // safe because restoreAdapterState authenticates DELETION_ACK without requiring that
        // already-pruned receipt on the next replay.
        adapter.acknowledgeDurableCheckpoint(checkpoint);
        return adapter;
    }

    public UUID operationId() {
        return operationId;
    }

    public String dimensionId() {
        return dimensionId;
    }

    public BlockPos selectedPosition() {
        return runtime.selectedPosition();
    }

    /** Read-only lifecycle state used by the owning schematic root after checkpoint restore. */
    public TemporaryStoragePlan.State state() {
        return runtime.state();
    }

    /** Rebuilds the immutable placement projection already carried by this adapter. */
    public PlacementPlan frozenPlacementPlan() {
        Map<UUID, PlannedContainer> unique = new java.util.LinkedHashMap<>();
        plannedContainers.values().stream()
                .sorted(Comparator.comparing(value -> value.siteId().toString()))
                .forEach(value -> unique.putIfAbsent(value.siteId(), value));
        List<PlannedContainer> containers = List.copyOf(unique.values());
        List<PlacementChildIntent> children = containers.stream()
                .flatMap(value -> value.children().stream())
                .toList();
        return containers.isEmpty()
                ? PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.INVALID_STATE)
                : new PlacementPlan(true, TemporaryStoragePlan.DegradationToken.NONE,
                children, containers);
    }

    public List<TemporaryStoragePlan.PendingTransfer> pendingTransfers() {
        return runtime.pendingTransfers();
    }

    public List<TemporaryStoragePlan.SettledTransfer> settledTransfers() {
        return runtime.settledTransfers();
    }

    TemporaryStorageRuntime runtime() {
        return runtime;
    }

    /** Supplies the production non-loading predicates to the pure planner. */
    public TemporaryStoragePlan.SelectionInput selectionInput(
            List<BlockPos> candidates,
            List<BlockPos> frozenFootprint,
            List<BlockPos> clearance,
            List<BlockPos> finalCells,
            List<BlockPos> requiredAir,
            TemporaryStoragePlan.StorageNeed need,
            boolean plannedDoubleChest) {
        return new TemporaryStoragePlan.SelectionInput(
                dimensionId,
                candidates,
                frozenFootprint,
                clearance,
                finalCells,
                requiredAir,
                backend.candidatePredicates(),
                need,
                plannedDoubleChest);
    }

    public TemporaryStoragePlanner.SelectionResult plan(TemporaryStoragePlan.SelectionInput input) {
        Objects.requireNonNull(input, "selection input");
        if (!dimensionId.equals(input.dimensionId())) {
            return new TemporaryStoragePlanner.SelectionResult(
                    TemporaryStoragePlanner.SelectionCode.CONTEXT_UNAVAILABLE,
                    List.of(),
                    input.need().shortfallUnits(),
                    input.need().containersRequired(),
                    TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
        }
        return TemporaryStoragePlanner.select(input);
    }

    /** Creates one bounded site plan while retaining the legacy single-site convenience call. */
    public PlacementPlan placementPlan(BlockPos chestPosition, BlockPos optionalDirtSupport) {
        if (chestPosition == null) {
            return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        return placementPlan(List.of(new ContainerRequest(chestPosition, optionalDirtSupport)));
    }

    /** Creates up to two frozen sites, including optional pair halves and exact support dirt. */
    public PlacementPlan placementPlan(List<ContainerRequest> requests) {
        if (runtime.state() != TemporaryStoragePlan.State.PLACEMENT_PENDING
                || requests == null || requests.isEmpty() || requests.size() > MAX_PLANNED_CONTAINERS
                || !runtime.selectedPosition().equals(requests.get(0).canonical())) {
            return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        List<PlacementChildIntent> children = new ArrayList<>(MAX_CHILD_INTENTS);
        List<PlannedContainer> containers = new ArrayList<>(requests.size());
        List<BlockPos> selected = new ArrayList<>(requests.size());
        try {
            for (ContainerRequest request : requests) {
                if (!candidateLegal(request.canonical(), request.canonicalSupport() == null,
                        selected, false)) {
                    return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
                }
                if (request.canonicalSupport() != null
                        && !candidateLegal(request.canonicalSupport(), true, List.of(), false)) {
                    return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
                }
                if (request.secondary() != null
                        && !candidateLegal(request.secondary(), request.secondarySupport() == null,
                        List.of(request.canonical()), true)) {
                    return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
                }
                if (request.secondarySupport() != null
                        && !candidateLegal(request.secondarySupport(), true, List.of(), false)) {
                    return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
                }
                List<PlacementChildIntent> siteChildren = new ArrayList<>(4);
                if (request.canonicalSupport() != null) {
                    siteChildren.add(new PlacementChildIntent(
                            childId("dirt", request.canonicalSupport()), operationId,
                            PlacementKind.DIRT_SUPPORT, request.canonicalSupport(),
                            Items.DIRT, Blocks.DIRT, 1, true));
                }
                if (request.secondarySupport() != null) {
                    siteChildren.add(new PlacementChildIntent(
                            childId("dirt", request.secondarySupport()), operationId,
                            PlacementKind.DIRT_SUPPORT, request.secondarySupport(),
                            Items.DIRT, Blocks.DIRT, 1, true));
                }
                siteChildren.add(new PlacementChildIntent(
                        childId("chest", request.canonical()), operationId,
                        PlacementKind.CHEST, request.canonical(),
                        Items.CHEST, Blocks.CHEST, 1, true));
                if (request.secondary() != null) {
                    siteChildren.add(new PlacementChildIntent(
                            childId("chest", request.secondary()), operationId,
                            PlacementKind.CHEST, request.secondary(),
                            Items.CHEST, Blocks.CHEST, 1, true));
                }
                UUID siteId = childId("site", request.canonical());
                PlannedContainer site = new PlannedContainer(siteId, request.canonical(),
                        request.secondary(), request.canonicalSupport(), request.secondarySupport(), siteChildren);
                containers.add(site);
                children.addAll(siteChildren);
                selected.add(request.canonical());
            }
            if (children.size() > MAX_CHILD_INTENTS) {
                return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.CAPACITY_UNAVAILABLE);
            }
            plannedIntents.clear();
            plannedContainers.clear();
            siteLifecycles.clear();
            placementProposals.clear();
            placementAcks.clear();
            placementSettlements.clear();
            transferProposals.clear();
            transferAcks.clear();
            transferChildren.clear();
            transferSettlements.clear();
            recoverySequence = 1L;
            for (PlannedContainer site : containers) {
                plannedContainers.put(site.canonical(), site);
                if (site.secondary() != null) plannedContainers.put(site.secondary(), site);
                if (!runtime.bindSite(site.siteId(), site.canonical(), site.secondary())) {
                    return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.INVALID_STATE);
                }
                siteLifecycles.put(site.siteId(), new SiteLifecycle(site));
                for (PlacementChildIntent intent : site.children()) {
                    plannedIntents.put(intent.childId(), intent);
                }
            }
            backend.declarePlacementPlan(containers);
            return new PlacementPlan(true, TemporaryStoragePlan.DegradationToken.NONE,
                    children, containers);
        } catch (RuntimeException unavailable) {
            return PlacementPlan.rejected(TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
        }
    }

    /**
     * Proposes one immutable placement part.  The root must durably checkpoint this proposal and
     * acknowledge it before enabling the mapped placement child.
     */
    public Optional<PlacementIntentProposal> proposePlacementIntent(
            PlacementChildIntent intent) {
        PlannedContainer site = plannedSiteFor(intent);
        if (intent == null || site == null || !operationId.equals(intent.operationId())
                || !intent.equals(plannedIntents.get(intent.childId()))) {
            return Optional.empty();
        }
        PlacementIntentProposal existing = findProposal(intent.childId());
        if (existing != null) return Optional.of(existing);
        SiteLifecycle lifecycle = siteLifecycles.get(site.siteId());
        if (lifecycle == null) return Optional.empty();
        int partSequence = site.children().indexOf(intent) + 1;
        if (partSequence < 1) return Optional.empty();
        UUID outerReceiptId = UUID.nameUUIDFromBytes((operationId + "|temporary-storage|outer|"
                + site.siteId() + "|" + partSequence + "|" + intent.childId())
                .getBytes(StandardCharsets.UTF_8));
        try {
            long sequence = nextRecoverySequence();
            PlacementIntentProposal proposal = proposalFor(
                    site, intent, partSequence, outerReceiptId, sequence, lifecycle.identity);
            placementProposals.put(outerReceiptId, proposal);
            return Optional.of(proposal);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    /** Durable root acknowledgement.  Repeated acknowledgement is idempotent only byte-for-byte. */
    public Optional<PlacementIntentAck> acknowledgePlacementIntent(
            PlacementIntentProposal proposal) {
        if (proposal == null || !operationId.equals(proposal.child().operationId())) {
            return Optional.empty();
        }
        PlacementIntentProposal frozen = placementProposals.get(proposal.outerReceiptId());
        if (frozen == null || !frozen.equals(proposal)) return Optional.empty();
        PlacementIntentAck existing = placementAcks.get(proposal.outerReceiptId());
        if (existing != null) return Optional.of(existing);
        PlacementIntentAck ack = new PlacementIntentAck(frozen);
        placementAcks.put(proposal.outerReceiptId(), ack);
        return Optional.of(ack);
    }

    /**
     * Enables the exact mapped child after the root acknowledgement fence and consumes only its
     * terminal task receipt.  No caller-provided UUID/effect booleans are accepted.
     */
    public PlacementSettlementResult enablePlacementChild(
            PlacementIntentAck acknowledgement,
            PlaceSchematicUnitTask task) {
        if (acknowledgement == null || task == null) return placementRejected();
        PlacementIntentProposal proposal = acknowledgement.proposal();
        PlacementIntentAck frozenAck = placementAcks.get(proposal.outerReceiptId());
        if (frozenAck == null || !frozenAck.equals(acknowledgement)) return placementRejected();
        return settlePlacement(proposal.child(), task, proposal);
    }

    /** Compatibility entry point; it is fenced and rejects callers that skipped proposal/ack. */
    public PlacementSettlementResult onSettledPlacement(
            PlacementChildIntent intent,
            PlaceSchematicUnitTask task) {
        PlacementIntentProposal proposal = findProposal(intent == null ? null : intent.childId());
        PlacementIntentAck acknowledgement = proposal == null
                ? null : placementAcks.get(proposal.outerReceiptId());
        return enablePlacementChild(acknowledgement, task);
    }

    private PlacementSettlementResult settlePlacement(
            PlacementChildIntent intent,
            PlaceSchematicUnitTask task,
            PlacementIntentProposal proposal) {
        PlannedContainer site = plannedSiteFor(intent);
        if (intent == null || !operationId.equals(intent.operationId())
                || site == null
                || !intent.equals(plannedIntents.get(intent.childId()))) {
            return placementRejected();
        }
        if (proposal == null || !proposal.child().equals(intent)) return placementRejected();
        SiteLifecycle lifecycle = siteLifecycles.get(site.siteId());
        if (lifecycle == null) return placementRejected();
        if (placementSettlements.containsKey(proposal.outerReceiptId())) {
            SettledPlacement already = settledPlacements.get(intent.childId());
            return already == null ? placementRejected()
                    : new PlacementSettlementResult(
                    intent.kind() == PlacementKind.CHEST && site.canonical().equals(intent.target())
                            ? PlacementSettlementCode.CONTAINER_ACCEPTED
                            : PlacementSettlementCode.CHILD_SETTLED,
                    TemporaryStoragePlan.DegradationToken.NONE, null);
        }
        if (intent.kind() == PlacementKind.CHEST && site.canonical().equals(intent.target())) {
            for (PlacementChildIntent required : site.children()) {
                if (!required.equals(intent) && !settledPlacements.containsKey(required.childId())) {
                    return new PlacementSettlementResult(PlacementSettlementCode.REJECTED,
                            TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT, null);
                }
            }
        }
        SettledPlacement settlement;
        try {
            settlement = backend.settlePlacement(intent, task);
        } catch (RuntimeException invalidTask) {
            settlement = null;
        }
        if (settlement == null || !settlement.matches(intent)
                || !backend.restorePlacementSettlement(settlement)) return placementRejected();
        if (intent.kind() == PlacementKind.CHEST) {
            boolean advancesRuntime = runtime.selectedPosition().equals(site.canonical())
                    && site.canonical().equals(intent.target());
            if (!advancesRuntime) {
                if (!recordPlacementSettlement(proposal, settlement)) return placementRejected();
                lifecycle.parts.putIfAbsent(intent.childId(), settlement);
                if (site.secondary() == null || site.canonical().equals(intent.target())) {
                    if (!runtime.acceptSettledSitePlacement(site.siteId(), settlement.container())) {
                        return placementRejected();
                    }
                    lifecycle.identity = settlement.container();
                }
                return new PlacementSettlementResult(PlacementSettlementCode.CHILD_SETTLED,
                        TemporaryStoragePlan.DegradationToken.NONE, null);
            }
            if (settlement.container() == null) return placementRejected();
            try {
                Map<UUID, SettledPlacement> parts = new HashMap<>(lifecycle.parts);
                parts.put(intent.childId(), settlement);
                if (site.canonical().equals(intent.target())
                        && backend.verifyPlannedSite(site, new ArrayList<>(parts.values())) == null) {
                    return placementRejected();
                }
                if (!backend.verifySettledPlacement(settlement)) return placementRejected();
            } catch (RuntimeException unavailable) {
                return placementRejected();
            }
            TemporaryStoragePlan.PlacementProof proof = settlement.placementProof();
            TemporaryStorageRuntime.RuntimeResult result = acceptPaidPlacementInternal(proof);
            if (result.code() != TemporaryStoragePlan.ResultCode.PLACEMENT_ACCEPTED) {
                return new PlacementSettlementResult(PlacementSettlementCode.REJECTED,
                        result.degradation(), result);
            }
            if (!recordPlacementSettlement(proposal, settlement)) return placementRejected();
            lifecycle.parts.putIfAbsent(intent.childId(), settlement);
            lifecycle.identity = settlement.container();
            return new PlacementSettlementResult(PlacementSettlementCode.CONTAINER_ACCEPTED,
                    TemporaryStoragePlan.DegradationToken.NONE, result);
        }
        if (!recordPlacementSettlement(proposal, settlement)) return placementRejected();
        lifecycle.parts.putIfAbsent(intent.childId(), settlement);
        return new PlacementSettlementResult(PlacementSettlementCode.CHILD_SETTLED,
                TemporaryStoragePlan.DegradationToken.NONE, null);
    }

    private TemporaryStorageRuntime.RuntimeResult acceptPaidPlacementInternal(
            TemporaryStoragePlan.PlacementProof proof) {
        try {
            TemporaryStorageRuntime.RuntimeResult result = runtime.onPaidPlacement(proof);
            if (result.code() == TemporaryStoragePlan.ResultCode.PLACEMENT_ACCEPTED) {
                backend.restoreIdentity(proof.container());
            }
            return result;
        } catch (RuntimeException invalidProof) {
            return rejected(TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
    }

    private PlannedContainer plannedSiteFor(PlacementChildIntent intent) {
        if (intent == null) return null;
        PlannedContainer direct = plannedContainers.get(intent.target());
        if (direct != null && direct.children().contains(intent)) return direct;
        for (PlannedContainer site : plannedContainers.values()) {
            if (site.children().contains(intent)) return site;
        }
        return null;
    }

    private PlacementIntentProposal findProposal(UUID intentId) {
        if (intentId == null) return null;
        for (PlacementIntentProposal proposal : placementProposals.values()) {
            if (intentId.equals(proposal.intentId())) return proposal;
        }
        return null;
    }

    private PlacementIntentProposal proposalForOuter(UUID outerReceiptId) {
        if (outerReceiptId == null) return null;
        for (PlacementIntentProposal proposal : placementProposals.values()) {
            if (outerReceiptId.equals(proposal.outerReceiptId())) return proposal;
        }
        return null;
    }

    private PlacementIntentProposal proposalFor(
            PlannedContainer site,
            PlacementChildIntent intent,
            int partSequence,
            UUID outerReceiptId,
            long sequence,
            TemporaryStoragePlan.ContainerIdentity identity) {
        return new PlacementIntentProposal(
                site.siteId(), partSequence, intent.childId(),
                "temporary-storage/" + site.siteId() + "/part-" + partSequence,
                intent.childId(), outerReceiptId, sequence, intent, identity);
    }

    private long nextRecoverySequence() {
        if (recoverySequence < 1L || recoverySequence == Long.MAX_VALUE) {
            throw new IllegalStateException("temporary storage recovery sequence exhausted");
        }
        return recoverySequence++;
    }

    private boolean recordPlacementSettlement(
            PlacementIntentProposal proposal,
            SettledPlacement settlement) {
        if (proposal == null || settlement == null || !settlement.matches(proposal.child())) {
            return false;
        }
        JournalSettlement row = new JournalSettlement(
                operationId,
                proposal.siteId(),
                proposal.partSequence(),
                proposal.intentId(),
                proposal.stepId(),
                settlement.receipt().attemptId(),
                proposal.outerReceiptId(),
                proposal.recoverySequence(),
                settlement.kind(),
                settlement.target(),
                settlement.container(),
                settlement.receipt().beforeFingerprint(),
                settlement.receipt().afterFingerprint(),
                settlement.receipt().itemsBefore(),
                settlement.receipt().itemsAfter());
        JournalSettlement existing = placementSettlements.get(proposal.outerReceiptId());
        if (existing != null) return existing.equals(row);
        if (placementSettlements.values().stream().anyMatch(value ->
                value.intentId().equals(row.intentId())
                        || value.attemptId().equals(row.attemptId()))) {
            return false;
        }
        placementSettlements.put(proposal.outerReceiptId(), row);
        settledPlacements.putIfAbsent(settlement.childId(), settlement);
        return true;
    }

    private static PlacementSettlementResult placementRejected() {
        return new PlacementSettlementResult(PlacementSettlementCode.REJECTED,
                TemporaryStoragePlan.DegradationToken.INVALID_STATE, null);
    }

    public TemporaryStorageRuntime.RuntimeResult registerWaypoint() {
        SiteLifecycle lifecycle = primaryLifecycle();
        if (lifecycle == null || lifecycle.deleted || !siteReady(lifecycle)) {
            return rejected(TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        TemporaryStoragePlan.ContainerIdentity identity = backend.verifyPlannedSite(
                lifecycle.site, new ArrayList<>(lifecycle.parts.values()));
        if (identity == null || runtime.container() == null || !identity.equals(runtime.container())) {
            return rejected(TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
        }
        TemporaryStorageRuntime.RuntimeResult result = runtime.registerWaypoint(backend);
        if (result.code() == TemporaryStoragePlan.ResultCode.REGISTERED) {
            lifecycle.identity = identity;
            lifecycle.waypointRegistered = true;
        }
        return result;
    }

    /** Returns every selected site in deterministic site-id order. */
    public List<SiteLifecycleSnapshot> siteLifecycles() {
        return siteLifecycles.values().stream()
                .sorted(Comparator.comparing(value -> value.site.siteId().toString()))
                .map(value -> new SiteLifecycleSnapshot(
                        value.site.siteId(), value.site.canonical(), value.site.secondary(), value.identity,
                        value.parts.keySet().stream().sorted(Comparator.comparing(UUID::toString)).toList(),
                        value.waypointRegistered, value.removal != null))
                .toList();
    }

    public Optional<TemporaryStoragePlan.ContainerIdentity> siteIdentity(UUID siteId) {
        SiteLifecycle lifecycle = siteId == null ? null : siteLifecycles.get(siteId);
        return lifecycle == null ? Optional.empty() : Optional.ofNullable(lifecycle.identity);
    }

    /** Selects an already-registered site for the next bounded transfer/removal chain. */
    public boolean selectSite(UUID siteId) {
        SiteLifecycle lifecycle = siteId == null ? null : siteLifecycles.get(siteId);
        return lifecycle != null && !lifecycle.deleted && lifecycle.waypointRegistered
                && lifecycle.identity != null && runtime.selectSite(siteId);
    }

    /** Registers an independently selected non-primary site after its complete site fence settles. */
    public TemporaryStorageRuntime.SeamResult registerSiteWaypoint(UUID siteId) {
        SiteLifecycle lifecycle = siteId == null ? null : siteLifecycles.get(siteId);
        if (lifecycle == null || !siteReady(lifecycle)) {
            return TemporaryStorageRuntime.SeamResult.rejected(
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        TemporaryStoragePlan.ContainerIdentity identity = backend.verifyPlannedSite(
                lifecycle.site, new ArrayList<>(lifecycle.parts.values()));
        if (identity == null) {
            return TemporaryStorageRuntime.SeamResult.rejected(
                    TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
        }
        if (runtime.selectedPosition().equals(lifecycle.site.canonical())) {
            TemporaryStorageRuntime.RuntimeResult result = registerWaypoint();
            return result.code() == TemporaryStoragePlan.ResultCode.REGISTERED
                    ? TemporaryStorageRuntime.SeamResult.success(result.degradation())
                    : TemporaryStorageRuntime.SeamResult.rejected(result.degradation());
        }
        try {
            backend.restoreIdentity(identity);
            TemporaryStorageRuntime.SeamResult result = backend.registerWaypoint(identity);
            if (result != null && result.accepted()
                    && runtime.acceptSettledSiteRegistration(siteId)) {
                lifecycle.identity = identity;
                lifecycle.waypointRegistered = true;
                return result;
            }
        } catch (RuntimeException unavailable) {
            // Typed failure below; no exception detail crosses the seam.
        }
        return TemporaryStorageRuntime.SeamResult.rejected(
                TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
    }

    /** Creates an independent removal intent for a non-primary registered site. */
    public Optional<RemovalChildIntent> removalIntent(UUID siteId) {
        SiteLifecycle lifecycle = siteId == null ? null : siteLifecycles.get(siteId);
        if (lifecycle == null || lifecycle.deleted || !lifecycle.waypointRegistered
                || lifecycle.identity == null
                || runtime.selectedPosition().equals(lifecycle.site.canonical())) {
            return Optional.empty();
        }
        try {
            TemporaryStorageRuntime.RemovalPhase phase = removalPhases.get(siteId);
            if (phase != null) {
                TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(siteId);
                SettledRemoval settlement = removalSettlements.get(siteId);
                if (proposal == null || settlement == null
                        || !removalAcknowledgements.contains(siteId)) {
                    return Optional.empty();
                }
                RemovalChildIntent restored = buildRemovalIntent(proposal.child(), lifecycle);
                if (!operationId.equals(proposal.operationId())
                        || !siteId.equals(proposal.siteId())
                        || !proposal.cells().equals(restored.breakOrder())
                        || !proposal.receiptKeys().equals(restored.breakReceiptKeys())
                        || !settlement.matches(restored)) {
                    return Optional.empty();
                }
                return Optional.of(restored);
            }
            TemporaryStorageRuntime.Inspection inspection = backend.inspect(lifecycle.identity);
            if (inspection == null || inspection.code() != TemporaryStorageRuntime.InspectionCode.LOADED_EXACT
                    || !inspection.empty() || !inspection.removalSafe()
                    || !lifecycle.identity.equals(inspection.liveIdentity())) {
                return Optional.empty();
            }
            TemporaryStorageRuntime.RemovalChild child = backend.createRemovalChild(lifecycle.identity);
            if (child == null || !lifecycle.identity.equals(child.expected())) return Optional.empty();
            RemovalChildIntent intent = buildRemovalIntent(child, lifecycle);
            return persistRemovalFence(intent) ? Optional.of(intent) : Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** Settles and deletes one non-primary site without borrowing the primary runtime state. */
    public SiteRemovalResult settleSiteRemoval(
            UUID siteId,
            RemovalChildIntent intent,
            List<BreakSchematicBlockTask> tasks) {
        SiteLifecycle lifecycle = siteId == null ? null : siteLifecycles.get(siteId);
        if (lifecycle == null || intent == null || lifecycle.identity == null
                || !intent.child().expected().equals(lifecycle.identity)) {
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                    TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(siteId);
        if (proposal == null || !removalAcknowledgements.contains(siteId)) {
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                    TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        try {
            SettledRemoval settlement = removalSettlements.get(siteId);
            if (settlement == null) {
                settlement = backend.settleRemoval(intent, tasks);
                if (settlement == null || !settlement.matches(intent)
                        || !backend.verifyRemovalPostcondition(intent, settlement)
                        || !backend.restoreRemovalSettlement(settlement)) {
                    return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                            TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
                }
            }
            TemporaryStorageRuntime.RemovalDeleteObservation observation =
                    advanceRemovalPhases(siteId, proposal, settlement);
            if (observation == null) {
                return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.REJECTED,
                        TemporaryStoragePlan.DegradationToken.WAYPOINT_DELETE_FAILED);
            }
            if (!runtime.acceptSettledSiteRemoval(siteId, observation)) {
                return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                        TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
            }
            lifecycle.deleted = true;
            lifecycle.waypointRegistered = false;
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.DELETED,
                    observation.degradation());
        } catch (RuntimeException unavailable) {
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                    TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
    }

    private SiteLifecycle primaryLifecycle() {
        return siteLifecycles.values().stream()
                .filter(value -> runtime.selectedPosition().equals(value.site.canonical()))
                .findFirst().orElse(null);
    }

    private static boolean siteReady(SiteLifecycle lifecycle) {
        return lifecycle != null && lifecycle.parts.size() == lifecycle.site.children().size()
                && lifecycle.site.children().stream()
                .allMatch(child -> lifecycle.parts.containsKey(child.childId()));
    }

    /** Refreshes the registered INVENTORY snapshot under the same frozen custody identity. */
    public TemporaryStorageRuntime.SeamResult updateWaypoint() {
        TemporaryStoragePlan.ContainerIdentity identity = runtime.container();
        if (identity == null) {
            return TemporaryStorageRuntime.SeamResult.rejected(
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        try {
            return backend.updateWaypoint(identity);
        } catch (RuntimeException unavailable) {
            return TemporaryStorageRuntime.SeamResult.rejected(
                    TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
        }
    }

    public TemporaryStorageRuntime.RuntimeResult createDepositChild(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
    }

    public TemporaryStorageRuntime.RuntimeResult createWithdrawChild(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
    }

    public TemporaryStorageRuntime.RuntimeResult recreateTransferChild(
            TemporaryStoragePlan.PendingTransfer pending,
            TemporaryStoragePlan.ExactStackTransfer exact) {
        return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
    }

    private void captureBeforeTransfer(TemporaryStorageRuntime.RuntimeResult result) {
        // The runtime captures and durably binds the baseline before proposal persistence.  This
        // compatibility method deliberately does not recapture after a child exists.
    }

    public TemporaryStorageRuntime.RuntimeResult settleTransfer(
            TemporaryStorageRuntime.TransferChild child) {
        if (child == null || transferProposals.values().stream()
                .noneMatch(proposal -> proposal.attemptId().equals(child.receiptId())
                        && transferAcks.containsKey(proposal.outerReceiptId()))) {
            return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        TemporaryStorageRuntime.RuntimeResult result = runtime.settleTransfer(backend, child);
        recordTransferSettlement(child, result);
        return result;
    }

    /** Prepares exact terminal transfer evidence without appending or exposing a remainder. */
    public TemporaryStorageRuntime.StorageSettlementSnapshot prepareSettlementSnapshot(
            TemporaryStorageRuntime.TransferChild child) {
        if (child == null || transferProposals.values().stream()
                .noneMatch(proposal -> proposal.attemptId().equals(child.receiptId())
                        && transferAcks.containsKey(proposal.outerReceiptId()))) return null;
        return runtime.prepareSettlementSnapshot(backend, child);
    }

    /** Binds the content-addressed snapshot only after the root's exact checkpoint CAS. */
    public boolean commitPreparedStorageSnapshot(
            TemporaryStorageRuntime.StorageSettlementSnapshot snapshot,
            SchematicTemporaryStorageCheckpointStore.TicketReference reference) {
        return runtime.commitPreparedStorageSnapshot(snapshot, reference);
    }

    public Optional<TemporaryStorageRuntime.StorageSettlementSnapshot> preparedSettlementSnapshot() {
        return runtime.preparedSettlementSnapshot();
    }

    public Optional<TemporaryStorageRuntime.StorageSettlementTicket> preparedSettlementTicket() {
        return runtime.preparedSettlementTicket();
    }

    /** Appends the receipt/settled/remainder tuple only after its root ticket reference is durable. */
    public TemporaryStorageRuntime.RuntimeResult acknowledgePreparedStorageSettlement(
            TemporaryStorageRuntime.StorageSettlementTicket ticket) {
        TemporaryStorageRuntime.RuntimeResult result =
                runtime.acknowledgePreparedStorageSettlement(backend, ticket);
        recordTransferSettlement(null, result);
        return result;
    }

    /** Reconciles a process-lost keyed child from the durable custody baseline. */
    public TemporaryStorageRuntime.RuntimeResult reconcileInterruptedTransfer(
            TemporaryStorageRuntime.TransferChild child) {
        if (child == null || transferProposals.values().stream()
                .noneMatch(proposal -> proposal.attemptId().equals(child.receiptId())
                        && transferAcks.containsKey(proposal.outerReceiptId()))) {
            return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        TemporaryStorageRuntime.RuntimeResult result =
                runtime.reconcileInterruptedTransfer(backend, child);
        recordTransferSettlement(child, result);
        return result;
    }

    /** Retries a checkpointed terminal settlement without recreating or re-running its child. */
    public TemporaryStorageRuntime.RuntimeResult retryPendingSettlement() {
        TemporaryStorageRuntime.RuntimeResult result = runtime.retryPendingSettlement(backend);
        recordTransferSettlement(null, result);
        return result;
    }

    public Optional<TransferIntentProposal> proposeDepositTransfer(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return proposeTransfer(demandId, transfer, TemporaryStoragePlan.ScanDirection.DEPOSIT);
    }

    public Optional<TransferIntentProposal> proposeWithdrawTransfer(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return proposeTransfer(demandId, transfer, TemporaryStoragePlan.ScanDirection.WITHDRAW);
    }

    /** Recreates an interrupted transfer as a new mapped child proposal with the same receipt id. */
    public Optional<TransferIntentProposal> proposeTransferResume(
            TemporaryStoragePlan.PendingTransfer pending,
            TemporaryStoragePlan.ExactStackTransfer exact) {
        if (pending == null || exact == null) return Optional.empty();
        TemporaryStorageRuntime.RuntimeResult result = runtime.recreateTransferChild(
                backend, pending, exact);
        captureBeforeTransfer(result);
        return proposeTransferResult(result, pending.demandId(), exact, pending.direction());
    }

    public Optional<TransferIntentAck> acknowledgeTransferIntent(
            TransferIntentProposal proposal) {
        if (proposal == null) return Optional.empty();
        TransferIntentProposal frozen = transferProposals.get(proposal.outerReceiptId());
        if (frozen == null || !frozen.equals(proposal)) return Optional.empty();
        TransferIntentAck existing = transferAcks.get(proposal.outerReceiptId());
        if (existing != null) return Optional.of(existing);
        TransferIntentAck ack = new TransferIntentAck(frozen);
        transferAcks.put(proposal.outerReceiptId(), ack);
        return Optional.of(ack);
    }

    /** Returns the exact bounded child only after the root acknowledgement. */
    public TemporaryStorageRuntime.RuntimeResult enableTransferChild(
            TransferIntentAck acknowledgement) {
        if (acknowledgement == null) {
            return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        TransferIntentProposal proposal = acknowledgement.proposal();
        if (!acknowledgement.equals(transferAcks.get(proposal.outerReceiptId()))) {
            return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        TemporaryStorageRuntime.RuntimeResult proposed = transferChildren.get(proposal.outerReceiptId());
        if (proposed == null || proposed.transferChild() == null) {
            return rejected(TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        TemporaryStorageRuntime.RuntimeResult enabled = runtime.enableTransferChild(
                backend, proposed.transferChild());
        if (enabled.transferChild() == null) return enabled;
        transferChildren.put(proposal.outerReceiptId(), enabled);
        return enabled;
    }

    public List<TransferIntentProposal> pendingTransferProposals() {
        return transferProposals.values().stream()
                .filter(proposal -> !transferAcks.containsKey(proposal.outerReceiptId()))
                .sorted(Comparator.comparing(value -> value.outerReceiptId().toString()))
                .toList();
    }

    private Optional<TransferIntentProposal> proposeTransfer(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer,
            TemporaryStoragePlan.ScanDirection direction) {
        TemporaryStorageRuntime.RuntimeResult result;
        try {
            result = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? runtime.createDepositChild(backend, demandId, transfer)
                    : runtime.createWithdrawChild(backend, demandId, transfer);
            captureBeforeTransfer(result);
            return proposeTransferResult(result, demandId, transfer, direction);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private Optional<TransferIntentProposal> proposeTransferResult(
            TemporaryStorageRuntime.RuntimeResult result,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer,
            TemporaryStoragePlan.ScanDirection direction) {
        TemporaryStorageRuntime.TransferChild child = result == null ? null : result.transferChild();
        if (child == null || demandId == null || transfer == null || direction == null) return Optional.empty();
        TemporaryStoragePlan.ContainerIdentity identity = child.intent().container();
        SiteLifecycle lifecycle = siteForIdentity(identity);
        if (lifecycle == null || !lifecycle.waypointRegistered) return Optional.empty();
        TemporaryStoragePlan.PendingTransfer pending = runtime.pendingTransfers().stream()
                .filter(value -> value.attemptId().equals(child.receiptId()))
                .findFirst().orElse(null);
        if (pending == null || !pending.container().equals(identity)
                || !pending.demandId().equals(demandId)
                || pending.direction() != direction
                || pending.units() != transfer.units()
                || !pending.exactKey().equals(transfer.exactKey())
                || !pending.displayId().equals(transfer.displayId())) {
            return Optional.empty();
        }
        if (pending.recoverySequence() >= recoverySequence) {
            recoverySequence = pending.recoverySequence() == Long.MAX_VALUE
                    ? Long.MAX_VALUE : pending.recoverySequence() + 1L;
        }
        TransferIntentProposal proposal = new TransferIntentProposal(
                pending.operationId(), pending.siteId(), pending.partSequence(), pending.intentId(),
                pending.stepId(), pending.attemptId(), pending.outerReceiptId(), pending.recoverySequence(),
                pending.demandId(), pending.direction(), pending.displayId(), pending.exactKey(),
                pending.units(), pending.container());
        TransferIntentProposal existing = transferProposals.get(proposal.outerReceiptId());
        if (existing != null && !existing.equals(proposal)) return Optional.empty();
        transferProposals.putIfAbsent(proposal.outerReceiptId(), proposal);
        transferChildren.putIfAbsent(proposal.outerReceiptId(), result);
        return Optional.of(proposal);
    }

    private void recordTransferSettlement(
            TemporaryStorageRuntime.TransferChild child,
            TemporaryStorageRuntime.RuntimeResult result) {
        if (result == null || result.settledTransfer() == null) return;
        TemporaryStoragePlan.SettledTransfer transfer = result.settledTransfer();
        UUID attemptId = child == null ? transfer.attemptId() : child.receiptId();
        TransferIntentProposal proposal = transferProposals.values().stream()
                .filter(value -> value.attemptId().equals(attemptId)
                        && transferAcks.containsKey(value.outerReceiptId())
                        && !transferSettlements.containsKey(value.outerReceiptId()))
                .max(Comparator.comparingLong(TransferIntentProposal::recoverySequence))
                .orElse(null);
        if (proposal == null) return;
        TransferJournalSettlement row = new TransferJournalSettlement(
                operationId, proposal.siteId(), proposal.partSequence(), proposal.intentId(), proposal.stepId(),
                transfer.attemptId(), proposal.outerReceiptId(), proposal.recoverySequence(),
                transfer.demandId(), transfer.direction(), transfer.exactKey(),
                transfer.movedUnits(), transfer.cumulativeMovedUnits(),
                transfer.remainingUnits(), transfer.container());
        TransferJournalSettlement existing = transferSettlements.get(proposal.outerReceiptId());
        if (existing == null) transferSettlements.put(proposal.outerReceiptId(), row);
        else if (!existing.equals(row)) {
            throw new IllegalStateException("transfer settlement receipt would be overwritten");
        }
    }

    public TemporaryStorageRuntime.RuntimeResult requestRemoval() {
        TemporaryStorageRuntime.RuntimeResult result = runtime.requestRemoval(backend);
        if (result != null && result.removalChild() != null) {
            Optional<RemovalChildIntent> intent = removalIntent(result);
            if (intent.isPresent()) {
                pendingRemovalIntent = intent.get();
            } else {
                return runtime.rejectPreparedRemoval(backend);
            }
        }
        return result;
    }

    public Optional<RemovalChildIntent> removalIntent(
            TemporaryStorageRuntime.RuntimeResult result) {
        if (result == null || result.removalChild() == null
                || !backend.operationOwnsRemoval(result.removalChild().expected())) {
            return Optional.empty();
        }
        try {
            SiteLifecycle lifecycle = siteForIdentity(result.removalChild().expected());
            if (lifecycle == null || !siteReady(lifecycle)) return Optional.empty();
            RemovalChildIntent intent = buildRemovalIntent(result.removalChild(), lifecycle);
            return persistRemovalFence(intent) ? Optional.of(intent) : Optional.empty();
        } catch (RuntimeException invalidPlan) {
            return Optional.empty();
        }
    }

    /** Returns the frozen removal intent after a checkpoint restore, if one is still pending. */
    public Optional<RemovalChildIntent> pendingRemovalIntent() {
        return Optional.ofNullable(pendingRemovalIntent);
    }

    private boolean persistRemovalFence(RemovalChildIntent intent) {
        if (intent == null) return false;
        SiteLifecycle lifecycle = siteForIdentity(intent.child().expected());
        TemporaryStorageRuntime.CheckpointAuthority authority = backend.checkpointAuthority();
        if (lifecycle == null || authority == null) return false;
        TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(lifecycle.site.siteId());
        if (proposal == null) {
            proposal = backend.captureRemovalProposal(operationId, lifecycle.site.siteId(), intent);
            if (proposal == null) return false;
            TemporaryStorageRuntime.RemovalProposal existing = removalProposals.putIfAbsent(
                    lifecycle.site.siteId(), proposal);
            if (existing != null && !existing.equals(proposal)) return false;
        }
        if (!authority.persistRemovalProposal(proposal)) return false;
        if (!removalAcknowledgements.contains(lifecycle.site.siteId())
                && !authority.acknowledgeRemoval(proposal)) return false;
        removalAcknowledgements.add(lifecycle.site.siteId());
        return true;
    }

    private RemovalChildIntent buildRemovalIntent(
            TemporaryStorageRuntime.RemovalChild child,
            SiteLifecycle lifecycle) {
        TemporaryStoragePlan.ContainerIdentity expected = child.expected();
        List<BlockPos> order = new ArrayList<>();
        if (expected.secondaryPos() != null) order.add(expected.secondaryPos());
        order.add(expected.canonicalPos());
        PlannedContainer site = lifecycle.site;
        List<BlockPos> supportCleanup = new ArrayList<>();
        if (site != null) {
            if (site.secondarySupport() != null) {
                requireSettledSupport(site, site.secondarySupport(), lifecycle);
                order.add(site.secondarySupport());
                supportCleanup.add(site.secondarySupport());
            }
            if (site.canonicalSupport() != null) {
                requireSettledSupport(site, site.canonicalSupport(), lifecycle);
                order.add(site.canonicalSupport());
                supportCleanup.add(site.canonicalSupport());
            }
        }
        order.sort(Comparator.comparingInt((BlockPos position) -> position.getY()).reversed()
                .thenComparingInt(position -> position.getX())
                .thenComparingInt(position -> position.getZ()));
        return new RemovalChildIntent(operationId, child, order, supportCleanup);
    }

    private SiteLifecycle siteForIdentity(TemporaryStoragePlan.ContainerIdentity identity) {
        if (identity == null) return null;
        for (SiteLifecycle lifecycle : siteLifecycles.values()) {
            if (lifecycle.identity != null && lifecycle.identity.equals(identity)) return lifecycle;
            if (lifecycle.site.canonical().equals(identity.canonicalPos())) return lifecycle;
        }
        return null;
    }

    private static void requireSettledSupport(
            PlannedContainer site,
            BlockPos support,
            SiteLifecycle lifecycle) {
        PlacementChildIntent supportIntent = site.children().stream()
                .filter(child -> child.kind() == PlacementKind.DIRT_SUPPORT
                        && child.target().equals(support))
                .findFirst().orElse(null);
        if (supportIntent == null || !lifecycle.parts.containsKey(supportIntent.childId())) {
            throw new IllegalStateException("support cleanup lacks acknowledged placement receipt");
        }
    }

    /** Settles every top-down break child, then lets the runtime fence waypoint deletion. */
    public TemporaryStorageRuntime.RuntimeResult settleRemoval(
            RemovalChildIntent intent,
            List<BreakSchematicBlockTask> tasks) {
        if (intent == null || pendingRemovalIntent == null
                || !pendingRemovalIntent.equals(intent)) {
            return rejected(TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        SiteLifecycle lifecycle = siteForIdentity(intent.child().expected());
        TemporaryStorageRuntime.RemovalProposal proposal = lifecycle == null
                ? null : removalProposals.get(lifecycle.site.siteId());
        if (lifecycle == null || proposal == null
                || !removalAcknowledgements.contains(lifecycle.site.siteId())) {
            return runtime.rejectPreparedRemoval(backend);
        }
        TemporaryStorageRuntime.RemovalProof proof =
                TemporaryStorageRuntime.RemovalProof.fromSettledBreak(
                        intent.child().childId(), intent.child().expected());
        if (!runtime.verifyRemovalProof(proof)) {
            return runtime.rejectPreparedRemoval(backend);
        }
        SettledRemoval settlement = removalSettlements.get(lifecycle.site.siteId());
        if (settlement == null) {
            try {
                settlement = backend.settleRemoval(intent, tasks);
            } catch (RuntimeException invalidTask) {
                settlement = null;
            }
            if (settlement == null || !settlement.matches(intent)
                    || !backend.verifyRemovalPostcondition(intent, settlement)
                    || !backend.restoreRemovalSettlement(settlement)) {
                return runtime.rejectPreparedRemoval(backend);
            }
        }
        settledRemoval = settlement;
        lifecycle = siteForIdentity(settlement.identity());
        if (lifecycle != null) {
            lifecycle.removal = settlement;
            removalSettlements.put(lifecycle.site.siteId(), settlement);
        }
        TemporaryStorageRuntime.RemovalDeleteObservation observation =
                advanceRemovalPhases(lifecycle.site.siteId(), proposal, settlement);
        if (observation == null) {
            return runtime.removalPending(
                    TemporaryStoragePlan.DegradationToken.WAYPOINT_DELETE_FAILED);
        }
        TemporaryStorageRuntime.RuntimeResult result =
                runtime.completeRemovalAfterDeletionAck(observation);
        if (result.code() == TemporaryStoragePlan.ResultCode.DELETED) {
            pendingRemovalIntent = null;
            lifecycle.deleted = true;
            lifecycle.waypointRegistered = false;
        }
        return result;
    }

    /**
     * Completes a checkpointed removal after process loss from its acknowledged receipt keys and
     * the backend's bounded all-AIR postcondition. No new break effect is authorized here.
     */
    public TemporaryStorageRuntime.RuntimeResult settleRemovalFromLive(
            RemovalChildIntent intent) {
        if (intent == null || pendingRemovalIntent == null
                || !pendingRemovalIntent.equals(intent)) {
            return rejected(TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        SiteLifecycle lifecycle = siteForIdentity(intent.child().expected());
        TemporaryStorageRuntime.RemovalProposal proposal = lifecycle == null
                ? null : removalProposals.get(lifecycle.site.siteId());
        if (lifecycle == null || proposal == null
                || !removalAcknowledgements.contains(lifecycle.site.siteId())) {
            return runtime.rejectPreparedRemoval(backend);
        }
        TemporaryStorageRuntime.RemovalProof proof =
                TemporaryStorageRuntime.RemovalProof.fromSettledBreak(
                        intent.child().childId(), intent.child().expected());
        if (!runtime.verifyRemovalProof(proof)) return runtime.rejectPreparedRemoval(backend);
        SettledRemoval settlement = liveRemovalSettlement(intent, lifecycle.site.siteId());
        if (settlement == null) return runtime.rejectPreparedRemoval(backend);
        settledRemoval = settlement;
        lifecycle.removal = settlement;
        removalSettlements.put(lifecycle.site.siteId(), settlement);
        TemporaryStorageRuntime.RemovalDeleteObservation observation =
                advanceRemovalPhases(lifecycle.site.siteId(), proposal, settlement);
        if (observation == null) {
            return runtime.removalPending(
                    TemporaryStoragePlan.DegradationToken.WAYPOINT_DELETE_FAILED);
        }
        TemporaryStorageRuntime.RuntimeResult result =
                runtime.completeRemovalAfterDeletionAck(observation);
        if (result.code() == TemporaryStoragePlan.ResultCode.DELETED) {
            pendingRemovalIntent = null;
            lifecycle.deleted = true;
            lifecycle.waypointRegistered = false;
        }
        return result;
    }

    /** Non-primary counterpart to {@link #settleRemovalFromLive(RemovalChildIntent)}. */
    public SiteRemovalResult settleSiteRemovalFromLive(
            UUID siteId,
            RemovalChildIntent intent) {
        SiteLifecycle lifecycle = siteId == null ? null : siteLifecycles.get(siteId);
        TemporaryStorageRuntime.RemovalProposal proposal = siteId == null
                ? null : removalProposals.get(siteId);
        if (lifecycle == null || intent == null || lifecycle.identity == null
                || !intent.child().expected().equals(lifecycle.identity)
                || proposal == null || !removalAcknowledgements.contains(siteId)) {
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                    TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        try {
            SettledRemoval settlement = liveRemovalSettlement(intent, siteId);
            if (settlement == null) {
                return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                        TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
            }
            TemporaryStorageRuntime.RemovalDeleteObservation observation =
                    advanceRemovalPhases(siteId, proposal, settlement);
            if (observation == null) {
                return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.REJECTED,
                        TemporaryStoragePlan.DegradationToken.WAYPOINT_DELETE_FAILED);
            }
            if (!runtime.acceptSettledSiteRemoval(siteId, observation)) {
                return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                        TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
            }
            lifecycle.removal = settlement;
            removalSettlements.put(siteId, settlement);
            lifecycle.deleted = true;
            lifecycle.waypointRegistered = false;
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.DELETED,
                    observation.degradation());
        } catch (RuntimeException unavailable) {
            return new SiteRemovalResult(TemporaryStoragePlan.ResultCode.RESIDUE,
                    TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
    }

    private SettledRemoval liveRemovalSettlement(RemovalChildIntent intent, UUID siteId) {
        SettledRemoval existing = removalSettlements.get(siteId);
        if (existing != null) return existing.matches(intent) ? existing : null;
        SettledRemoval settlement = SettledRemoval.fromCheckpoint(
                intent.child().childId(), intent.child().expected(),
                intent.breakOrder(), intent.breakReceiptKeys());
        return settlement != null && settlement.matches(intent)
                && backend.verifyRemovalPostcondition(intent, settlement)
                && backend.restoreRemovalSettlement(settlement) ? settlement : null;
    }

    private TemporaryStorageRuntime.RemovalDeleteObservation advanceRemovalPhases(
            UUID siteId,
            TemporaryStorageRuntime.RemovalProposal proposal,
            SettledRemoval settlement) {
        TemporaryStorageRuntime.CheckpointAuthority authority = backend.checkpointAuthority();
        if (siteId == null || proposal == null || settlement == null || authority == null
                || !proposal.siteId().equals(siteId)
                || !proposal.child().childId().equals(settlement.childId())
                || !proposal.child().expected().equals(settlement.identity())
                || !proposal.cells().equals(settlement.breakOrder())
                || !proposal.receiptKeys().equals(settlement.receiptKeys())) return null;
        TemporaryStorageRuntime.RemovalPhase phase = removalPhases.get(siteId);
        if (phase == null) {
            if (!authority.appendRemovalSettlement(proposal, settlement.receiptKeys())) return null;
            removalSettlements.put(siteId, settlement);
            SiteLifecycle lifecycle = siteLifecycles.get(siteId);
            if (lifecycle != null) lifecycle.removal = settlement;
            removalPhases.put(siteId, TemporaryStorageRuntime.RemovalPhase.BREAK_SETTLED);
            phase = TemporaryStorageRuntime.RemovalPhase.BREAK_SETTLED;
        }
        TemporaryStorageRuntime.RemovalDeleteObservation observation =
                removalDeleteObservations.get(siteId);
        if (phase == TemporaryStorageRuntime.RemovalPhase.BREAK_SETTLED) {
            observation = backend.observeOrDeleteWaypoint(proposal);
            if (observation == null || !observation.proposal().equals(proposal)
                    || !authority.appendRemovalDeleteEffect(observation)) return null;
            removalDeleteObservations.put(siteId, observation);
            removalPhases.put(siteId, TemporaryStorageRuntime.RemovalPhase.DELETE_EFFECT_OBSERVED);
            phase = TemporaryStorageRuntime.RemovalPhase.DELETE_EFFECT_OBSERVED;
        }
        if (phase == TemporaryStorageRuntime.RemovalPhase.DELETE_EFFECT_OBSERVED) {
            if (observation == null || !authority.acknowledgeRemovalDeletion(observation)) return null;
            removalPhases.put(siteId, TemporaryStorageRuntime.RemovalPhase.DELETION_ACK);
            phase = TemporaryStorageRuntime.RemovalPhase.DELETION_ACK;
        }
        return phase == TemporaryStorageRuntime.RemovalPhase.DELETION_ACK
                ? observation : null;
    }

    public TemporaryStorageRuntime.RuntimeResult interrupt() {
        return runtime.interrupt();
    }

    public TemporaryStorageRuntime.RuntimeResult resumeInterrupted() {
        return runtime.resume();
    }

    public Checkpoint checkpoint() {
        JsonObject adapterState = new JsonObject();
        JsonArray planned = new JsonArray();
        Set<UUID> emittedSites = new HashSet<>();
        plannedContainers.values().stream()
                .sorted(Comparator.comparing(value -> value.siteId().toString()))
                .forEach(site -> {
            if (!emittedSites.add(site.siteId())) return;
            JsonObject value = new JsonObject();
            value.add("canonical", positionJson(site.canonical()));
            if (site.secondary() != null) value.add("secondary", positionJson(site.secondary()));
            if (site.canonicalSupport() != null) {
                value.add("canonicalSupport", positionJson(site.canonicalSupport()));
            }
            if (site.secondarySupport() != null) {
                value.add("secondarySupport", positionJson(site.secondarySupport()));
            }
            planned.add(value);
        });
        adapterState.add("plannedContainers", planned);
        JsonArray settled = new JsonArray();
        settledPlacements.keySet().stream().sorted(Comparator.comparing(UUID::toString))
                .forEach(childId -> settled.add(childId.toString()));
        adapterState.add("settledPlacementIds", settled);
        JsonArray acknowledged = new JsonArray();
        placementAcks.values().stream()
                .sorted(Comparator.comparing(value -> value.proposal().outerReceiptId().toString()))
                .forEach(value -> acknowledged.add(proposalJson(value.proposal())));
        adapterState.add("acknowledgedPlacementIds", acknowledged);
        JsonArray journal = new JsonArray();
        placementSettlements.values().stream()
                .sorted(Comparator.comparing(value -> value.outerReceiptId().toString()))
                .forEach(value -> journal.add(journalJson(value)));
        adapterState.add("placementJournal", journal);
        JsonArray registeredSites = new JsonArray();
        JsonArray deletedSites = new JsonArray();
        siteLifecycles.values().stream()
                .filter(value -> value.waypointRegistered)
                .sorted(Comparator.comparing(value -> value.site.siteId().toString()))
                .forEach(value -> registeredSites.add(value.site.siteId().toString()));
        siteLifecycles.values().stream()
                .filter(value -> value.deleted)
                .sorted(Comparator.comparing(value -> value.site.siteId().toString()))
                .forEach(value -> deletedSites.add(value.site.siteId().toString()));
        adapterState.add("registeredSiteIds", registeredSites);
        adapterState.add("deletedSiteIds", deletedSites);
        JsonArray transfers = new JsonArray();
        transferSettlements.values().stream()
                .sorted(Comparator.comparing(value -> value.outerReceiptId().toString()))
                .forEach(value -> transfers.add(transferJournalJson(value)));
        adapterState.add("transferJournal", transfers);
        JsonArray transferIntents = new JsonArray();
        transferAcks.values().stream()
                .sorted(Comparator.comparing(value -> value.proposal().outerReceiptId().toString()))
                .forEach(value -> transferIntents.add(transferProposalJson(value.proposal())));
        adapterState.add("transferIntents", transferIntents);
        adapterState.addProperty("recoverySequence", recoverySequence);
        if (pendingRemovalIntent != null) {
            adapterState.addProperty("pendingRemovalChildId",
                    pendingRemovalIntent.child().childId().toString());
            adapterState.addProperty("pendingRemovalRevision",
                    pendingRemovalIntent.frozenWaypointRevision());
            adapterState.addProperty("pendingRemovalFingerprint",
                    pendingRemovalIntent.frozenWaypointFingerprint());
            SiteLifecycle removalSite = siteForIdentity(pendingRemovalIntent.child().expected());
            TemporaryStorageRuntime.RemovalProposal proposal = removalSite == null ? null
                    : removalProposals.get(removalSite.site.siteId());
            if (proposal != null) {
                adapterState.add("removalProposal", removalProposalJson(proposal));
                adapterState.addProperty("removalAcknowledged",
                        removalAcknowledgements.contains(removalSite.site.siteId()));
            }
        }
        JsonArray removalProposalsJson = new JsonArray();
        removalProposals.entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().toString()))
                .forEach(entry -> removalProposalsJson.add(removalProposalJson(entry.getValue())));
        adapterState.add("removalProposals", removalProposalsJson);
        JsonArray removalAcknowledged = new JsonArray();
        removalAcknowledgements.stream().sorted(Comparator.comparing(UUID::toString))
                .forEach(siteId -> removalAcknowledged.add(siteId.toString()));
        adapterState.add("removalAcknowledgedSites", removalAcknowledged);
        if (settledRemoval != null) {
            adapterState.addProperty("settledRemovalChildId", settledRemoval.childId().toString());
        }
        JsonArray removalJournal = new JsonArray();
        removalSettlements.entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().toString()))
                .forEach(entry -> removalJournal.add(removalJournalJson(entry.getKey(), entry.getValue())));
        adapterState.add("removalJournal", removalJournal);
        JsonArray removalPhaseJournal = new JsonArray();
        removalPhases.entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().toString()))
                .forEach(entry -> {
                    JsonObject value = new JsonObject();
                    value.addProperty("siteId", entry.getKey().toString());
                    value.addProperty("phase", entry.getValue().name());
                    TemporaryStorageRuntime.RemovalDeleteObservation observation =
                            removalDeleteObservations.get(entry.getKey());
                    if (observation != null) {
                        value.addProperty("deletedNow", observation.deletedNow());
                        value.addProperty("degradation", observation.degradation().name());
                    }
                    removalPhaseJournal.add(value);
                });
        adapterState.add("removalPhaseJournal", removalPhaseJournal);
        JsonObject runtimeJson = runtime.toCheckpointJson();
        return new Checkpoint(CHECKPOINT_SCHEMA, operationId, dimensionId,
                runtime.deadlineEpochMs(), runtimeJson, adapterState);
    }

    /**
     * Releases deletion replay receipts only after the caller has durably persisted this exact
     * terminal checkpoint.  Returning normally from the root checkpoint store is the durability
     * acknowledgement; merely reaching DELETION_ACK in memory is not.
     */
    public boolean acknowledgeDurableCheckpoint(Checkpoint durableCheckpoint) {
        if (durableCheckpoint == null
                || !operationId.equals(durableCheckpoint.operationId())
                || !dimensionId.equals(durableCheckpoint.dimensionId())
                || !durableCheckpoint.toJson().equals(checkpoint().toJson())) {
            return false;
        }
        boolean released = true;
        List<UUID> terminalSites = removalPhases.entrySet().stream()
                .filter(entry -> entry.getValue() == TemporaryStorageRuntime.RemovalPhase.DELETION_ACK)
                .map(Map.Entry::getKey)
                .filter(siteId -> {
                    SiteLifecycle lifecycle = siteLifecycles.get(siteId);
                    return lifecycle != null && lifecycle.deleted;
                })
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        for (UUID siteId : terminalSites) {
            TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(siteId);
            TemporaryStorageRuntime.RemovalDeleteObservation observation =
                    removalDeleteObservations.get(siteId);
            if (proposal == null || observation == null
                    || !observation.proposal().equals(proposal)
                    || !backend.releaseRemovalFence(proposal)) {
                released = false;
                continue;
            }
            removalProposals.remove(siteId);
            removalAcknowledgements.remove(siteId);
            removalPhases.remove(siteId);
            removalDeleteObservations.remove(siteId);
            removalSettlements.remove(siteId);
            if (settledRemoval != null && settledRemoval.childId().equals(
                    proposal.child().childId())) {
                settledRemoval = null;
            }
        }
        return released;
    }

    private void restoreAdapterState(JsonObject adapterState) {
        if (adapterState == null) return;
        JsonElement removalPhasesElement = adapterState.get("removalPhaseJournal");
        Map<UUID, TemporaryStorageRuntime.RemovalPhase> checkpointRemovalPhases =
                parseRemovalPhaseTokens(removalPhasesElement);
        JsonElement planned = adapterState.get("plannedContainers");
        if (planned != null) {
            if (!planned.isJsonArray() || planned.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
                throw new IllegalArgumentException("temporary storage planned sites are out of bounds");
            }
            List<PlannedContainer> sites = new ArrayList<>();
            for (JsonElement value : planned.getAsJsonArray()) {
                if (value == null || !value.isJsonObject()) {
                    throw new IllegalArgumentException("invalid temporary storage planned site");
                }
                JsonObject object = value.getAsJsonObject();
                ContainerRequest request = new ContainerRequest(
                        parsePosition(object.get("canonical")),
                        object.has("secondary") ? parsePosition(object.get("secondary")) : null,
                        object.has("canonicalSupport")
                                ? parsePosition(object.get("canonicalSupport")) : null,
                        object.has("secondarySupport")
                                ? parsePosition(object.get("secondarySupport")) : null);
                sites.add(siteFor(request));
            }
            plannedIntents.clear();
            plannedContainers.clear();
            siteLifecycles.clear();
            for (PlannedContainer site : sites) {
                plannedContainers.put(site.canonical(), site);
                if (site.secondary() != null) plannedContainers.put(site.secondary(), site);
                if (!runtime.bindSite(site.siteId(), site.canonical(), site.secondary())) {
                    throw new IllegalArgumentException("checkpoint site does not match runtime lifecycle");
                }
                siteLifecycles.put(site.siteId(), new SiteLifecycle(site));
                for (PlacementChildIntent intent : site.children()) {
                    plannedIntents.put(intent.childId(), intent);
                }
            }
            backend.declarePlacementPlan(sites);
        }
        JsonElement sequence = adapterState.get("recoverySequence");
        if (sequence == null || !sequence.isJsonPrimitive() || !sequence.getAsJsonPrimitive().isNumber()
                || sequence.getAsLong() < 1L) {
            throw new IllegalArgumentException("temporary storage recovery sequence is missing");
        }
        recoverySequence = sequence.getAsLong();
        JsonElement acknowledged = adapterState.get("acknowledgedPlacementIds");
        if (acknowledged == null || !acknowledged.isJsonArray()
                || acknowledged.getAsJsonArray().size() > MAX_CHILD_INTENTS) {
            throw new IllegalArgumentException("placement acknowledgement journal is missing");
        }
        long largestSequence = 0L;
        Map<Long, UUID> sequenceOwners = new HashMap<>();
        for (JsonElement value : acknowledged.getAsJsonArray()) {
            if (value == null || !value.isJsonObject()) {
                throw new IllegalArgumentException("invalid placement acknowledgement");
            }
            JsonObject object = value.getAsJsonObject();
            UUID outer = parseUuidValue(object.get("outerReceiptId"), "placement acknowledgement");
            UUID childId = parseUuidValue(object.get("intentId"), "placement acknowledgement intent");
            PlacementChildIntent intent = plannedIntents.get(childId);
            PlannedContainer site = plannedSiteFor(intent);
            if (site == null) throw new IllegalArgumentException("unknown placement acknowledgement intent");
            int partSequence = requiredInt(object, "partSequence");
            long rowSequence = requiredLong(object, "recoverySequence");
            UUID sequenceOwner = sequenceOwners.putIfAbsent(rowSequence, outer);
            if (sequenceOwner != null && !sequenceOwner.equals(outer)) {
                throw new IllegalArgumentException("placement recovery sequence is reused");
            }
            largestSequence = Math.max(largestSequence, rowSequence);
            PlacementIntentProposal proposal = proposalFor(site, intent, partSequence, outer,
                    rowSequence, siteLifecycles.get(site.siteId()).identity);
            UUID expectedOuter = UUID.nameUUIDFromBytes((operationId + "|temporary-storage|outer|"
                    + site.siteId() + "|" + partSequence + "|" + intent.childId())
                    .getBytes(StandardCharsets.UTF_8));
            if (!site.siteId().equals(parseUuidValue(object.get("siteId"), "placement acknowledgement site"))
                    || !expectedOuter.equals(outer)
                    || !proposal.stepId().equals(requiredString(object, "stepId"))
                    || !proposal.attemptId().equals(parseUuidValue(object.get("attemptId"),
                    "placement acknowledgement attempt"))
                    || placementProposals.putIfAbsent(outer, proposal) != null
                    || placementAcks.putIfAbsent(outer, new PlacementIntentAck(proposal)) != null) {
                throw new IllegalArgumentException("invalid or duplicate placement acknowledgement");
            }
        }
        JsonElement journal = adapterState.get("placementJournal");
        if (journal == null || !journal.isJsonArray()
                || journal.getAsJsonArray().size() > MAX_CHILD_INTENTS) {
            throw new IllegalArgumentException("placement settlement journal is missing");
        }
        Set<UUID> seenOuter = new HashSet<>();
        Set<UUID> seenIntent = new HashSet<>();
        for (JsonElement value : journal.getAsJsonArray()) {
            JournalSettlement row = parseJournal(value);
            if (!seenOuter.add(row.outerReceiptId()) || !seenIntent.add(row.intentId())) {
                throw new IllegalArgumentException("duplicate placement settlement journal row");
            }
            UUID sequenceOwner = sequenceOwners.putIfAbsent(row.recoverySequence(), row.outerReceiptId());
            if (sequenceOwner != null && !sequenceOwner.equals(row.outerReceiptId())) {
                throw new IllegalArgumentException("placement recovery sequence is reused");
            }
            largestSequence = Math.max(largestSequence, row.recoverySequence());
            PlacementIntentProposal proposal = proposalForOuter(row.outerReceiptId());
            if (proposal == null || !operationId.equals(row.operationId())
                    || !placementAcks.containsKey(row.outerReceiptId())
                    || !proposal.siteId().equals(row.siteId())
                    || proposal.partSequence() != row.partSequence()
                    || !proposal.stepId().equals(row.stepId())
                    || !proposal.attemptId().equals(row.attemptId())
                    || proposal.recoverySequence() != row.recoverySequence()) {
                throw new IllegalArgumentException("placement settlement journal binding mismatch");
            }
            PlacementChildIntent intent = proposal.child();
            SiteLifecycle lifecycle = siteLifecycles.get(row.siteId());
            if (lifecycle == null) throw new IllegalArgumentException("unknown placement settlement site");
            boolean removedFootprint = isHistoricallyRemoved(row.siteId())
                    || checkpointRemovalPhases.containsKey(row.siteId());
            boolean journalValid = removedFootprint
                    ? backend.restoreHistoricalPlacementSettlement(row, intent)
                    : backend.restoreJournalSettlement(row, intent);
            if (!journalValid) {
                throw new IllegalArgumentException(removedFootprint
                        ? "historical placement settlement revalidation failed"
                        : "live placement settlement revalidation failed");
            }
            SettledPlacement settlement = SettledPlacement.fromJournal(intent, row);
            if (settlement == null || (!removedFootprint
                    && !backend.restorePlacementSettlement(settlement))) {
                throw new IllegalArgumentException("invalid placement settlement evidence");
            }
            placementSettlements.put(row.outerReceiptId(), row);
            settledPlacements.put(intent.childId(), settlement);
            lifecycle.parts.put(intent.childId(), settlement);
            if (settlement.container() != null && intent.kind() == PlacementKind.CHEST
                    && lifecycle.site.canonical().equals(intent.target())) {
                lifecycle.identity = settlement.container();
            }
        }
        if (largestSequence >= recoverySequence) {
            throw new IllegalArgumentException("placement journal recovery sequence regressed");
        }
        SiteLifecycle primary = primaryLifecycle();
        if (primary != null && runtime.container() != null
                && runtime.container().equals(primary.identity)
                && runtime.state() != TemporaryStoragePlan.State.PLACEMENT_PENDING
                && runtime.state() != TemporaryStoragePlan.State.REGISTRATION_PENDING) {
            primary.waypointRegistered = true;
        }
        JsonElement registeredSites = adapterState.get("registeredSiteIds");
        if (registeredSites == null || !registeredSites.isJsonArray()
                || registeredSites.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
            throw new IllegalArgumentException("registered site lifecycle journal is missing");
        }
        Set<UUID> registeredSiteIds = new HashSet<>();
        for (JsonElement value : registeredSites.getAsJsonArray()) {
            UUID siteId = parseUuidValue(value, "registered site");
            if (!registeredSiteIds.add(siteId)) {
                throw new IllegalArgumentException("duplicate registered site lifecycle");
            }
            SiteLifecycle lifecycle = siteLifecycles.get(siteId);
            if (lifecycle == null || lifecycle.identity == null
                    || isHistoricallyRemoved(siteId)) {
                throw new IllegalArgumentException("registered site lifecycle revalidation failed");
            }
            backend.restoreIdentity(lifecycle.identity);
            if (!checkpointRemovalPhases.containsKey(siteId)
                    && !backend.restoreSiteRegistration(lifecycle.site, lifecycle.identity)) {
                throw new IllegalArgumentException("registered site custody revalidation failed");
            }
            lifecycle.waypointRegistered = true;
        }
        JsonElement deletedSites = adapterState.get("deletedSiteIds");
        if (deletedSites == null || !deletedSites.isJsonArray()
                || deletedSites.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
            throw new IllegalArgumentException("deleted site lifecycle journal is missing");
        }
        Set<UUID> deletedSiteIds = new HashSet<>();
        for (JsonElement value : deletedSites.getAsJsonArray()) {
            UUID siteId = parseUuidValue(value, "deleted site");
            SiteLifecycle lifecycle = siteLifecycles.get(siteId);
            if (!deletedSiteIds.add(siteId) || registeredSiteIds.contains(siteId)
                    || lifecycle == null || lifecycle.identity == null
                    || !isHistoricallyRemoved(siteId)) {
                throw new IllegalArgumentException("unknown deleted site lifecycle");
            }
            lifecycle.deleted = true;
            lifecycle.waypointRegistered = false;
        }
        JsonElement removalJournal = adapterState.get("removalJournal");
        if (removalJournal == null) removalJournal = new JsonArray();
        if (!removalJournal.isJsonArray()
                || removalJournal.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
            throw new IllegalArgumentException("removal journal is missing");
        }
        Set<UUID> removalSiteIds = new HashSet<>();
        for (JsonElement value : removalJournal.getAsJsonArray()) {
            if (value == null || !value.isJsonObject()) {
                throw new IllegalArgumentException("invalid removal journal");
            }
            UUID siteId = parseUuidValue(value.getAsJsonObject().get("siteId"), "removal journal site");
            SettledRemoval settlement = parseRemovalJournal(value);
            SiteLifecycle lifecycle = siteLifecycles.get(siteId);
            if (!removalSiteIds.add(siteId) || lifecycle == null || lifecycle.identity == null
                    || !lifecycle.identity.equals(settlement.identity())) {
                throw new IllegalArgumentException("removal journal lifecycle binding mismatch");
            }
            lifecycle.removal = settlement;
            removalSettlements.put(siteId, settlement);
            if (runtime.selectedPosition().equals(lifecycle.site.canonical())) {
                settledRemoval = settlement;
            }
        }
        JsonElement transferIntents = adapterState.get("transferIntents");
        if (transferIntents == null || !transferIntents.isJsonArray()
                || transferIntents.getAsJsonArray().size() > MAX_TRANSFER_JOURNAL) {
            throw new IllegalArgumentException("transfer intent journal is missing");
        }
        Set<UUID> transferIntentIds = new HashSet<>();
        Map<Long, UUID> transferSequenceOwners = new HashMap<>();
        for (JsonElement value : transferIntents.getAsJsonArray()) {
            TransferIntentProposal proposal = parseTransferProposal(value);
            SiteLifecycle transferSite = siteLifecycles.get(proposal.siteId());
            boolean removedFootprint = isHistoricallyRemoved(proposal.siteId())
                    || checkpointRemovalPhases.containsKey(proposal.siteId());
            TemporaryStoragePlan.PendingTransfer pendingTransfer = runtime.pendingTransfers().stream()
                    .filter(pending -> pending.intentId().equals(proposal.intentId()))
                    .findFirst().orElse(null);
            boolean matchesPending = pendingTransfer != null
                    && pendingTransfer.operationId().equals(proposal.operationId())
                    && pendingTransfer.siteId().equals(proposal.siteId())
                    && pendingTransfer.partSequence() == proposal.partSequence()
                    && pendingTransfer.stepId().equals(proposal.stepId())
                    && pendingTransfer.attemptId().equals(proposal.attemptId())
                    && pendingTransfer.outerReceiptId().equals(proposal.outerReceiptId())
                    && pendingTransfer.recoverySequence() == proposal.recoverySequence()
                    && pendingTransfer.direction() == proposal.direction()
                    && pendingTransfer.units() == proposal.requestedUnits()
                    && pendingTransfer.displayId().equals(proposal.displayId())
                    && pendingTransfer.exactKey().equals(proposal.exactKey());
            boolean matchesSettled = runtime.settledTransfers().stream().anyMatch(settled ->
                    settled.intentId().equals(proposal.intentId())
                            && settled.operationId().equals(proposal.operationId())
                            && settled.siteId().equals(proposal.siteId())
                            && settled.partSequence() == proposal.partSequence()
                            && settled.stepId().equals(proposal.stepId())
                            && settled.attemptId().equals(proposal.attemptId())
                            && settled.outerReceiptId().equals(proposal.outerReceiptId())
                            && settled.recoverySequence() == proposal.recoverySequence()
                            && settled.direction() == proposal.direction()
                            && settled.displayId().equals(proposal.displayId())
                            && settled.exactKey().equals(proposal.exactKey())
                            && settled.movedUnits() + settled.remainingUnits()
                            == proposal.requestedUnits()
                            && settled.cumulativeMovedUnits() >= settled.movedUnits());
            if (!transferIntentIds.add(proposal.outerReceiptId())
                    || proposal.recoverySequence() >= recoverySequence
                    || !operationId.equals(proposal.operationId())
                    || transferSite == null || transferSite.identity == null
                    || !transferSite.identity.equals(proposal.container())
                    || !(matchesPending || matchesSettled)) {
                throw new IllegalArgumentException("transfer intent journal binding mismatch");
            }
            UUID sequenceOwner = transferSequenceOwners.putIfAbsent(proposal.recoverySequence(),
                    proposal.outerReceiptId());
            if (sequenceOwner != null && !sequenceOwner.equals(proposal.outerReceiptId())) {
                throw new IllegalArgumentException("transfer recovery sequence is reused");
            }
            if (!removedFootprint && !backend.restoreTransferIntent(proposal)) {
                throw new IllegalArgumentException("live transfer intent revalidation failed");
            }
            transferProposals.put(proposal.outerReceiptId(), proposal);
            transferAcks.put(proposal.outerReceiptId(), new TransferIntentAck(proposal));
            largestSequence = Math.max(largestSequence, proposal.recoverySequence());
        }
        JsonElement transfers = adapterState.get("transferJournal");
        if (transfers == null || !transfers.isJsonArray()
                || transfers.getAsJsonArray().size() > MAX_TRANSFER_JOURNAL) {
            throw new IllegalArgumentException("transfer settlement journal is missing");
        }
        Set<UUID> transferOuter = new HashSet<>();
        for (JsonElement value : transfers.getAsJsonArray()) {
            TransferJournalSettlement row = parseTransferJournal(value);
            SiteLifecycle transferSite = siteLifecycles.get(row.siteId());
            boolean removedFootprint = isHistoricallyRemoved(row.siteId())
                    || checkpointRemovalPhases.containsKey(row.siteId());
            if (!transferOuter.add(row.outerReceiptId())
                    || row.recoverySequence() >= recoverySequence
                    || !operationId.equals(row.operationId())
                    || transferSite == null || transferSite.identity == null
                    || !transferSite.identity.equals(row.container())
                    || !runtime.operationId().equals(operationId)
                    || runtime.settledTransfers().stream().noneMatch(settled ->
                    settled.intentId().equals(row.intentId())
                            && settled.operationId().equals(row.operationId())
                            && settled.siteId().equals(row.siteId())
                            && settled.partSequence() == row.partSequence()
                            && settled.stepId().equals(row.stepId())
                            && settled.attemptId().equals(row.attemptId())
                            && settled.outerReceiptId().equals(row.outerReceiptId())
                            && settled.recoverySequence() == row.recoverySequence()
                            && settled.demandId().equals(row.demandId())
                            && settled.direction() == row.direction()
                            && settled.exactKey().equals(row.exactKey())
                            && settled.movedUnits() == row.movedUnits()
                            && settled.cumulativeMovedUnits() == row.cumulativeMovedUnits()
                            && settled.remainingUnits() == row.remainingUnits())
                    || (!removedFootprint && !backend.restoreTransferSettlement(row))) {
                throw new IllegalArgumentException("transfer settlement journal revalidation failed");
            }
            UUID sequenceOwner = transferSequenceOwners.putIfAbsent(
                    row.recoverySequence(), row.outerReceiptId());
            if (sequenceOwner != null && !sequenceOwner.equals(row.outerReceiptId())) {
                throw new IllegalArgumentException("transfer recovery sequence is reused");
            }
            transferSettlements.put(row.outerReceiptId(), row);
            largestSequence = Math.max(largestSequence, row.recoverySequence());
        }
        JsonElement settled = adapterState.get("settledPlacementIds");
        if (settled == null || !settled.isJsonArray() || settled.getAsJsonArray().size() > MAX_CHILD_INTENTS) {
            throw new IllegalArgumentException("placement settlement state is missing");
        }
        Set<UUID> settledIds = new HashSet<>();
        for (JsonElement value : settled.getAsJsonArray()) {
            UUID childId = parseUuidValue(value, "placement settlement");
            if (!settledIds.add(childId) || !settledPlacements.containsKey(childId)) {
                throw new IllegalArgumentException("placement settlement id is not journal-authenticated");
            }
        }
        JsonElement pending = adapterState.get("pendingRemovalChildId");
        if (pending != null) {
            if (!pending.isJsonPrimitive() || runtime.state() != TemporaryStoragePlan.State.REMOVAL_PENDING
                    || runtime.container() == null) {
                throw new IllegalArgumentException("invalid pending removal checkpoint");
            }
            try {
                TemporaryStorageRuntime.RemovalChild child = new TemporaryStorageRuntime.RemovalChild(
                        UUID.fromString(pending.getAsString()), runtime.container());
                SiteLifecycle lifecycle = siteForIdentity(runtime.container());
                if (lifecycle == null || !siteReady(lifecycle)) {
                    throw new IllegalArgumentException("pending removal site is not settled");
                }
                pendingRemovalIntent = buildRemovalIntent(child, lifecycle);
                JsonElement proposalElement = adapterState.get("removalProposal");
                if (proposalElement == null || !proposalElement.isJsonObject()) {
                    throw new IllegalArgumentException("removal checkpoint lacks durable fence");
                }
                TemporaryStorageRuntime.RemovalProposal proposal = parseRemovalProposal(
                        proposalElement, pendingRemovalIntent, lifecycle.site.siteId());
                TemporaryStorageRuntime.CheckpointAuthority authority = backend.checkpointAuthority();
                if (authority == null || !backend.restoreRemovalProposal(proposal)
                        || !authority.restoreRemovalProposal(proposal)
                        || !requiredBoolean(adapterState, "removalAcknowledged")
                        || !authority.restoreRemovalAcknowledgement(proposal)) {
                    throw new IllegalArgumentException("removal fence is not journal-authenticated");
                }
                removalProposals.put(lifecycle.site.siteId(), proposal);
                removalAcknowledgements.add(lifecycle.site.siteId());
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("invalid pending removal child", invalid);
            }
        }
        JsonElement removalProposalsElement = adapterState.get("removalProposals");
        if (removalProposalsElement == null) removalProposalsElement = new JsonArray();
        if (!removalProposalsElement.isJsonArray()
                || removalProposalsElement.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
            throw new IllegalArgumentException("removal proposal journal is out of bounds");
        }
        TemporaryStorageRuntime.CheckpointAuthority removalAuthority = backend.checkpointAuthority();
        for (JsonElement value : removalProposalsElement.getAsJsonArray()) {
            if (value == null || !value.isJsonObject()) {
                throw new IllegalArgumentException("invalid removal proposal journal row");
            }
            JsonObject object = value.getAsJsonObject();
            UUID siteId = parseUuidValue(object.get("siteId"), "removal proposal site");
            SiteLifecycle lifecycle = siteLifecycles.get(siteId);
            if (lifecycle == null || lifecycle.identity == null) {
                throw new IllegalArgumentException("removal proposal site is unknown");
            }
            TemporaryStorageRuntime.RemovalChild child = new TemporaryStorageRuntime.RemovalChild(
                    parseUuidValue(object.get("childId"), "removal proposal childId"), lifecycle.identity);
            RemovalChildIntent intent = buildRemovalIntent(child, lifecycle);
            TemporaryStorageRuntime.RemovalProposal proposal = parseRemovalProposal(value, intent, siteId);
            TemporaryStorageRuntime.RemovalProposal prior = removalProposals.putIfAbsent(siteId, proposal);
            if (prior != null && !prior.equals(proposal)) {
                throw new IllegalArgumentException("duplicate removal proposal journal row");
            }
            boolean durableTerminal = deletedSiteIds.contains(siteId)
                    && checkpointRemovalPhases.get(siteId)
                    == TemporaryStorageRuntime.RemovalPhase.DELETION_ACK;
            if (removalAuthority == null
                    || (!durableTerminal && !backend.restoreRemovalProposal(proposal))
                    || !removalAuthority.restoreRemovalProposal(proposal)) {
                throw new IllegalArgumentException("removal proposal restore failed");
            }
        }
        JsonElement removalAcknowledgedElement = adapterState.get("removalAcknowledgedSites");
        if (removalAcknowledgedElement == null) removalAcknowledgedElement = new JsonArray();
        if (!removalAcknowledgedElement.isJsonArray()
                || removalAcknowledgedElement.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
            throw new IllegalArgumentException("removal acknowledgement journal is out of bounds");
        }
        for (JsonElement value : removalAcknowledgedElement.getAsJsonArray()) {
            UUID siteId = parseUuidValue(value, "removal acknowledgement site");
            TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(siteId);
            if (proposal == null || removalAuthority == null
                    || !removalAuthority.restoreRemovalAcknowledgement(proposal)) {
                throw new IllegalArgumentException("removal acknowledgement is not journal-authenticated");
            }
            removalAcknowledgements.add(siteId);
        }
        Set<UUID> phaseSiteIds = new HashSet<>();
        for (JsonElement value : removalPhasesElement.getAsJsonArray()) {
            if (value == null || !value.isJsonObject()) {
                throw new IllegalArgumentException("invalid removal phase row");
            }
            JsonObject object = value.getAsJsonObject();
            UUID siteId = parseUuidValue(object.get("siteId"), "removal phase site");
            TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(siteId);
            SettledRemoval settlement = removalSettlements.get(siteId);
            TemporaryStorageRuntime.RemovalPhase phase = checkpointRemovalPhases.get(siteId);
            if (!phaseSiteIds.add(siteId) || proposal == null || settlement == null
                    || removalAuthority == null
                    || !proposal.receiptKeys().equals(settlement.receiptKeys())
                    || (!(deletedSiteIds.contains(siteId)
                    && phase == TemporaryStorageRuntime.RemovalPhase.DELETION_ACK)
                    && !backend.restoreRemovalSettlement(settlement))
                    || !removalAuthority.restoreRemovalSettlement(
                    proposal, settlement.receiptKeys())) {
                throw new IllegalArgumentException("removal settlement phase restore failed");
            }
            removalPhases.put(siteId, TemporaryStorageRuntime.RemovalPhase.BREAK_SETTLED);
            if (phase == TemporaryStorageRuntime.RemovalPhase.BREAK_SETTLED) continue;
            TemporaryStorageRuntime.RemovalDeleteObservation observation;
            try {
                observation = new TemporaryStorageRuntime.RemovalDeleteObservation(
                        proposal,
                        requiredBoolean(object, "deletedNow"),
                        TemporaryStoragePlan.DegradationToken.valueOf(
                                requiredString(object, "degradation")));
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("invalid removal delete observation", invalid);
            }
            if (!removalAuthority.restoreRemovalDeleteEffect(observation)) {
                throw new IllegalArgumentException("removal delete observation restore failed");
            }
            removalDeleteObservations.put(siteId, observation);
            removalPhases.put(siteId,
                    TemporaryStorageRuntime.RemovalPhase.DELETE_EFFECT_OBSERVED);
            if (phase == TemporaryStorageRuntime.RemovalPhase.DELETION_ACK) {
                if (!removalAuthority.restoreRemovalDeletionAcknowledgement(observation)) {
                    throw new IllegalArgumentException("removal deletion acknowledgement restore failed");
                }
                removalPhases.put(siteId, TemporaryStorageRuntime.RemovalPhase.DELETION_ACK);
            }
        }
        if (!phaseSiteIds.equals(removalSettlements.keySet())) {
            throw new IllegalArgumentException("removal settlement lacks a phase journal row");
        }
        for (UUID siteId : phaseSiteIds) {
            TemporaryStorageRuntime.RemovalProposal proposal = removalProposals.get(siteId);
            SettledRemoval settlement = removalSettlements.get(siteId);
            TemporaryStorageRuntime.RemovalPhase phase = removalPhases.get(siteId);
            if (proposal == null || settlement == null || phase == null
                    || !proposal.child().childId().equals(settlement.childId())
                    || !proposal.child().expected().equals(settlement.identity())
                    || !proposal.cells().equals(settlement.breakOrder())
                    || !proposal.receiptKeys().equals(settlement.receiptKeys())
                    || (deletedSiteIds.contains(siteId)
                    && phase != TemporaryStorageRuntime.RemovalPhase.DELETION_ACK)) {
                throw new IllegalArgumentException("removal phase is not bound to its exact site");
            }
        }
    }

    private static Map<UUID, TemporaryStorageRuntime.RemovalPhase> parseRemovalPhaseTokens(
            JsonElement element) {
        if (element == null || !element.isJsonArray()
                || element.getAsJsonArray().size() > MAX_PLANNED_CONTAINERS) {
            throw new IllegalArgumentException("removal phase journal is out of bounds");
        }
        Map<UUID, TemporaryStorageRuntime.RemovalPhase> phases = new HashMap<>();
        for (JsonElement value : element.getAsJsonArray()) {
            if (value == null || !value.isJsonObject()) {
                throw new IllegalArgumentException("invalid removal phase row");
            }
            JsonObject object = value.getAsJsonObject();
            UUID siteId = parseUuidValue(object.get("siteId"), "removal phase site");
            TemporaryStorageRuntime.RemovalPhase phase;
            try {
                phase = TemporaryStorageRuntime.RemovalPhase.valueOf(
                        requiredString(object, "phase"));
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("invalid removal phase", invalid);
            }
            if (phases.putIfAbsent(siteId, phase) != null) {
                throw new IllegalArgumentException("duplicate removal phase site");
            }
        }
        return Map.copyOf(phases);
    }

    private boolean candidateLegal(BlockPos position, boolean requireSupport,
                                   List<BlockPos> selected, boolean plannedDoubleChest) {
        try {
            TemporaryStoragePlan.CandidatePredicates predicates = backend.candidatePredicates();
            // Keep this order: predicates must be able to short-circuit before any state read.
            return predicates.isLoaded(position)
                    && (!requireSupport || predicates.hasSupport(position))
                    && predicates.protectionAllows(position)
                    && predicates.targetAirOrReplaceable(position)
                    && predicates.withinBuildHeight(position)
                    && predicates.withinWorldBorder(position)
                    && predicates.pairCompatible(position, selected, plannedDoubleChest);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean isHistoricallyRemoved(UUID siteId) {
        return runtime.siteLifecycles().stream()
                .anyMatch(site -> site.siteId().equals(siteId)
                        && site.state() == TemporaryStoragePlan.State.DELETED
                        && site.removalSettled()
                        && !site.waypointRegistered());
    }

    private PlannedContainer siteFor(ContainerRequest request) {
        List<PlacementChildIntent> children = new ArrayList<>(4);
        if (request.canonicalSupport() != null) {
            children.add(new PlacementChildIntent(
                    childId("dirt", request.canonicalSupport()), operationId,
                    PlacementKind.DIRT_SUPPORT, request.canonicalSupport(),
                    Items.DIRT, Blocks.DIRT, 1, true));
        }
        if (request.secondarySupport() != null) {
            children.add(new PlacementChildIntent(
                    childId("dirt", request.secondarySupport()), operationId,
                    PlacementKind.DIRT_SUPPORT, request.secondarySupport(),
                    Items.DIRT, Blocks.DIRT, 1, true));
        }
        children.add(new PlacementChildIntent(
                childId("chest", request.canonical()), operationId,
                PlacementKind.CHEST, request.canonical(), Items.CHEST, Blocks.CHEST, 1, true));
        if (request.secondary() != null) {
            children.add(new PlacementChildIntent(
                    childId("chest", request.secondary()), operationId,
                    PlacementKind.CHEST, request.secondary(), Items.CHEST, Blocks.CHEST, 1, true));
        }
        return new PlannedContainer(childId("site", request.canonical()), request.canonical(),
                request.secondary(), request.canonicalSupport(), request.secondarySupport(), children);
    }

    private static JsonObject positionJson(BlockPos position) {
        JsonObject object = new JsonObject();
        object.addProperty("x", position.getX());
        object.addProperty("y", position.getY());
        object.addProperty("z", position.getZ());
        return object;
    }

    private static JsonObject removalProposalJson(TemporaryStorageRuntime.RemovalProposal proposal) {
        JsonObject object = new JsonObject();
        object.addProperty("operationId", proposal.operationId().toString());
        object.addProperty("siteId", proposal.siteId().toString());
        object.addProperty("childId", proposal.child().childId().toString());
        JsonArray cells = new JsonArray();
        for (BlockPos cell : proposal.cells()) cells.add(positionJson(cell));
        object.add("cells", cells);
        JsonArray receiptKeys = new JsonArray();
        for (UUID key : proposal.receiptKeys()) receiptKeys.add(key.toString());
        object.add("receiptKeys", receiptKeys);
        object.addProperty("waypointGeneration", proposal.waypointGeneration());
        object.addProperty("waypointRevision", proposal.waypointRevision());
        object.addProperty("waypointFingerprint", proposal.waypointFingerprint());
        object.addProperty("waypointRecordDigest", proposal.waypointRecordDigest());
        return object;
    }

    private static JsonObject removalJournalJson(UUID siteId,
                                                 SettledRemoval settlement) {
        JsonObject object = new JsonObject();
        object.addProperty("siteId", siteId.toString());
        object.addProperty("childId", settlement.childId().toString());
        object.add("identity", containerJson(settlement.identity()));
        JsonArray cells = new JsonArray();
        for (BlockPos cell : settlement.breakOrder()) cells.add(positionJson(cell));
        object.add("cells", cells);
        JsonArray receiptKeys = new JsonArray();
        for (UUID key : settlement.receiptKeys()) receiptKeys.add(key.toString());
        object.add("receiptKeys", receiptKeys);
        return object;
    }

    private static SettledRemoval parseRemovalJournal(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid removal journal row");
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement cellsElement = object.get("cells");
        JsonElement keysElement = object.get("receiptKeys");
        if (cellsElement == null || !cellsElement.isJsonArray()
                || keysElement == null || !keysElement.isJsonArray()) {
            throw new IllegalArgumentException("removal journal cells are missing");
        }
        List<BlockPos> cells = new ArrayList<>();
        for (JsonElement value : cellsElement.getAsJsonArray()) cells.add(parsePosition(value));
        List<UUID> keys = new ArrayList<>();
        for (JsonElement value : keysElement.getAsJsonArray()) {
            keys.add(parseUuidValue(value, "removal journal receipt key"));
        }
        return SettledRemoval.fromCheckpoint(
                parseUuidValue(object.get("childId"), "removal journal childId"),
                parseContainer(object.get("identity")), cells, keys);
    }

    private static TemporaryStorageRuntime.RemovalProposal parseRemovalProposal(
            JsonElement element,
            RemovalChildIntent intent,
            UUID siteId) {
        JsonObject object = element.getAsJsonObject();
        UUID operationId = parseUuidValue(object.get("operationId"), "removal proposal operationId");
        UUID storedSiteId = parseUuidValue(object.get("siteId"), "removal proposal siteId");
        if (!intent.operationId().equals(operationId) || !siteId.equals(storedSiteId)) {
            throw new IllegalArgumentException("removal proposal identity mismatch");
        }
        JsonElement cellsElement = object.get("cells");
        JsonElement keysElement = object.get("receiptKeys");
        if (cellsElement == null || !cellsElement.isJsonArray()
                || keysElement == null || !keysElement.isJsonArray()
                || cellsElement.getAsJsonArray().size() != intent.breakOrder().size()
                || keysElement.getAsJsonArray().size() != intent.breakReceiptKeys().size()) {
            throw new IllegalArgumentException("removal proposal cells are invalid");
        }
        List<BlockPos> cells = new ArrayList<>();
        for (JsonElement value : cellsElement.getAsJsonArray()) cells.add(parsePosition(value));
        List<UUID> keys = new ArrayList<>();
        for (JsonElement value : keysElement.getAsJsonArray()) {
            keys.add(parseUuidValue(value, "removal proposal receipt key"));
        }
        if (!cells.equals(intent.breakOrder()) || !keys.equals(intent.breakReceiptKeys())) {
            throw new IllegalArgumentException("removal proposal break fence drifted");
        }
        UUID childId = parseUuidValue(object.get("childId"), "removal proposal childId");
        if (!childId.equals(intent.child().childId())) {
            throw new IllegalArgumentException("removal proposal child identity drifted");
        }
        TemporaryStorageRuntime.RemovalChild child = new TemporaryStorageRuntime.RemovalChild(
                childId, intent.child().expected());
        return new TemporaryStorageRuntime.RemovalProposal(
                operationId, storedSiteId, child, cells, keys,
                requiredLong(object, "waypointGeneration"),
                requiredString(object, "waypointRevision"),
                requiredString(object, "waypointFingerprint"),
                requiredString(object, "waypointRecordDigest"));
    }

    private static boolean requiredBoolean(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("checkpoint boolean is missing: " + field);
        }
        return value.getAsBoolean();
    }

    private static JsonObject proposalJson(PlacementIntentProposal proposal) {
        JsonObject object = new JsonObject();
        object.addProperty("outerReceiptId", proposal.outerReceiptId().toString());
        object.addProperty("siteId", proposal.siteId().toString());
        object.addProperty("partSequence", proposal.partSequence());
        object.addProperty("intentId", proposal.intentId().toString());
        object.addProperty("stepId", proposal.stepId());
        object.addProperty("attemptId", proposal.attemptId().toString());
        object.addProperty("recoverySequence", proposal.recoverySequence());
        return object;
    }

    private static JsonObject journalJson(JournalSettlement row) {
        JsonObject object = new JsonObject();
        object.addProperty("operationId", row.operationId().toString());
        object.addProperty("siteId", row.siteId().toString());
        object.addProperty("partSequence", row.partSequence());
        object.addProperty("intentId", row.intentId().toString());
        object.addProperty("stepId", row.stepId());
        object.addProperty("attemptId", row.attemptId().toString());
        object.addProperty("outerReceiptId", row.outerReceiptId().toString());
        object.addProperty("recoverySequence", row.recoverySequence());
        object.addProperty("kind", row.kind().name());
        object.add("target", positionJson(row.target()));
        if (row.container() != null) object.add("container", containerJson(row.container()));
        object.addProperty("beforeFingerprint", row.beforeFingerprint());
        object.addProperty("afterFingerprint", row.afterFingerprint());
        object.addProperty("itemsBefore", row.itemsBefore());
        object.addProperty("itemsAfter", row.itemsAfter());
        return object;
    }

    private static JsonObject transferJournalJson(TransferJournalSettlement row) {
        JsonObject object = new JsonObject();
        object.addProperty("operationId", row.operationId().toString());
        object.addProperty("siteId", row.siteId().toString());
        object.addProperty("partSequence", row.partSequence());
        object.addProperty("intentId", row.intentId().toString());
        object.addProperty("stepId", row.stepId());
        object.addProperty("attemptId", row.attemptId().toString());
        object.addProperty("outerReceiptId", row.outerReceiptId().toString());
        object.addProperty("recoverySequence", row.recoverySequence());
        object.addProperty("demandId", row.demandId().toString());
        object.addProperty("direction", row.direction().name());
        JsonObject exactKey = new JsonObject();
        exactKey.addProperty("registryId", row.exactKey().registryId());
        exactKey.addProperty("resourceId", row.exactKey().resourceId());
        JsonArray components = new JsonArray();
        for (ComponentFingerprint.Entry entry : row.exactKey().componentFingerprint().entries()) {
            JsonObject component = new JsonObject();
            component.addProperty("id", entry.componentId());
            component.addProperty("digest", entry.valueDigest());
            components.add(component);
        }
        exactKey.add("components", components);
        object.add("exactKey", exactKey);
        object.addProperty("movedUnits", row.movedUnits());
        object.addProperty("cumulativeMovedUnits", row.cumulativeMovedUnits());
        object.addProperty("remainingUnits", row.remainingUnits());
        object.add("container", containerJson(row.container()));
        return object;
    }

    private static JsonObject transferProposalJson(TransferIntentProposal proposal) {
        JsonObject object = new JsonObject();
        object.addProperty("operationId", proposal.operationId().toString());
        object.addProperty("siteId", proposal.siteId().toString());
        object.addProperty("partSequence", proposal.partSequence());
        object.addProperty("intentId", proposal.intentId().toString());
        object.addProperty("stepId", proposal.stepId());
        object.addProperty("attemptId", proposal.attemptId().toString());
        object.addProperty("outerReceiptId", proposal.outerReceiptId().toString());
        object.addProperty("recoverySequence", proposal.recoverySequence());
        object.addProperty("demandId", proposal.demandId().toString());
        object.addProperty("direction", proposal.direction().name());
        object.addProperty("displayId", proposal.displayId());
        object.addProperty("requestedUnits", proposal.requestedUnits());
        object.add("container", containerJson(proposal.container()));
        JsonObject exact = new JsonObject();
        exact.addProperty("registryId", proposal.exactKey().registryId());
        exact.addProperty("resourceId", proposal.exactKey().resourceId());
        JsonArray components = new JsonArray();
        for (ComponentFingerprint.Entry entry : proposal.exactKey().componentFingerprint().entries()) {
            JsonObject component = new JsonObject();
            component.addProperty("id", entry.componentId());
            component.addProperty("digest", entry.valueDigest());
            components.add(component);
        }
        exact.add("components", components);
        object.add("exactKey", exact);
        return object;
    }

    private static JsonObject containerJson(TemporaryStoragePlan.ContainerIdentity identity) {
        JsonObject object = new JsonObject();
        object.addProperty("dimensionId", identity.dimensionId());
        object.add("canonical", positionJson(identity.canonicalPos()));
        if (identity.secondaryPos() != null) object.add("secondary", positionJson(identity.secondaryPos()));
        object.addProperty("kind", identity.kindToken());
        object.addProperty("custodyProtocol", identity.custodyProtocolId());
        object.addProperty("custodyIdentity", identity.custodyIdentityToken());
        JsonObject waypoint = new JsonObject();
        waypoint.addProperty("id", identity.waypoint().id());
        waypoint.addProperty("revision", identity.waypoint().revision());
        waypoint.addProperty("fingerprint", identity.waypoint().semanticFingerprint());
        object.add("waypoint", waypoint);
        return object;
    }

    private static JournalSettlement parseJournal(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid placement settlement journal row");
        }
        JsonObject object = element.getAsJsonObject();
        PlacementKind kind;
        try {
            kind = PlacementKind.valueOf(requiredString(object, "kind"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid placement settlement kind", invalid);
        }
        JsonElement container = object.get("container");
        return new JournalSettlement(
                parseUuidValue(object.get("operationId"), "journal operationId"),
                parseUuidValue(object.get("siteId"), "journal siteId"),
                requiredInt(object, "partSequence"),
                parseUuidValue(object.get("intentId"), "journal intentId"),
                requiredString(object, "stepId"),
                parseUuidValue(object.get("attemptId"), "journal attemptId"),
                parseUuidValue(object.get("outerReceiptId"), "journal outerReceiptId"),
                requiredLong(object, "recoverySequence"),
                kind,
                parsePosition(object.get("target")),
                container == null ? null : parseContainer(container),
                requiredString(object, "beforeFingerprint"),
                requiredString(object, "afterFingerprint"),
                requiredInt(object, "itemsBefore"),
                requiredInt(object, "itemsAfter"));
    }

    private static TransferJournalSettlement parseTransferJournal(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid transfer settlement journal row");
        }
        JsonObject object = element.getAsJsonObject();
        TemporaryStoragePlan.ScanDirection direction;
        try {
            direction = TemporaryStoragePlan.ScanDirection.valueOf(requiredString(object, "direction"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid transfer settlement direction", invalid);
        }
        JsonElement exactElement = object.get("exactKey");
        if (exactElement == null || !exactElement.isJsonObject()) {
            throw new IllegalArgumentException("transfer journal exact key is missing");
        }
        JsonObject exactObject = exactElement.getAsJsonObject();
        JsonElement componentsElement = exactObject.get("components");
        if (componentsElement == null || !componentsElement.isJsonArray()
                || componentsElement.getAsJsonArray().size() > 16) {
            throw new IllegalArgumentException("transfer journal components are invalid");
        }
        List<ComponentFingerprint.Entry> entries = new ArrayList<>();
        for (JsonElement componentElement : componentsElement.getAsJsonArray()) {
            if (componentElement == null || !componentElement.isJsonObject()) {
                throw new IllegalArgumentException("transfer journal component is invalid");
            }
            JsonObject component = componentElement.getAsJsonObject();
            entries.add(new ComponentFingerprint.Entry(
                    requiredString(component, "id"), requiredString(component, "digest")));
        }
        ResourceKey exactKey = new ResourceKey(
                requiredString(exactObject, "registryId"),
                requiredString(exactObject, "resourceId"),
                new ComponentFingerprint(entries));
        return new TransferJournalSettlement(
                parseUuidValue(object.get("operationId"), "transfer journal operationId"),
                parseUuidValue(object.get("siteId"), "transfer journal siteId"),
                requiredInt(object, "partSequence"),
                parseUuidValue(object.get("intentId"), "transfer journal intentId"),
                requiredString(object, "stepId"),
                parseUuidValue(object.get("attemptId"), "transfer journal attemptId"),
                parseUuidValue(object.get("outerReceiptId"), "transfer journal outerReceiptId"),
                requiredLong(object, "recoverySequence"),
                parseUuidValue(object.get("demandId"), "transfer journal demandId"),
                direction,
                exactKey,
                requiredLong(object, "movedUnits"),
                requiredLong(object, "cumulativeMovedUnits"),
                requiredLong(object, "remainingUnits"),
                parseContainer(object.get("container")));
    }

    private static TransferIntentProposal parseTransferProposal(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid transfer intent journal row");
        }
        JsonObject object = element.getAsJsonObject();
        TemporaryStoragePlan.ScanDirection direction;
        try {
            direction = TemporaryStoragePlan.ScanDirection.valueOf(requiredString(object, "direction"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid transfer intent direction", invalid);
        }
        ResourceKey exactKey = parseExactKey(object.get("exactKey"));
        return new TransferIntentProposal(
                parseUuidValue(object.get("operationId"), "transfer intent operationId"),
                parseUuidValue(object.get("siteId"), "transfer intent siteId"),
                requiredInt(object, "partSequence"),
                parseUuidValue(object.get("intentId"), "transfer intent intentId"),
                requiredString(object, "stepId"),
                parseUuidValue(object.get("attemptId"), "transfer intent attemptId"),
                parseUuidValue(object.get("outerReceiptId"), "transfer intent outerReceiptId"),
                requiredLong(object, "recoverySequence"),
                parseUuidValue(object.get("demandId"), "transfer intent demandId"),
                direction,
                requiredString(object, "displayId"),
                exactKey,
                requiredInt(object, "requestedUnits"),
                parseContainer(object.get("container")));
    }

    private static ResourceKey parseExactKey(JsonElement exactElement) {
        if (exactElement == null || !exactElement.isJsonObject()) {
            throw new IllegalArgumentException("transfer journal exact key is missing");
        }
        JsonObject exactObject = exactElement.getAsJsonObject();
        JsonElement componentsElement = exactObject.get("components");
        if (componentsElement == null || !componentsElement.isJsonArray()
                || componentsElement.getAsJsonArray().size() > 16) {
            throw new IllegalArgumentException("transfer journal components are invalid");
        }
        List<ComponentFingerprint.Entry> entries = new ArrayList<>();
        for (JsonElement componentElement : componentsElement.getAsJsonArray()) {
            if (componentElement == null || !componentElement.isJsonObject()) {
                throw new IllegalArgumentException("transfer journal component is invalid");
            }
            JsonObject component = componentElement.getAsJsonObject();
            entries.add(new ComponentFingerprint.Entry(
                    requiredString(component, "id"), requiredString(component, "digest")));
        }
        return new ResourceKey(
                requiredString(exactObject, "registryId"),
                requiredString(exactObject, "resourceId"),
                new ComponentFingerprint(entries));
    }

    private static TemporaryStoragePlan.ContainerIdentity parseContainer(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid placement journal container");
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement waypointElement = object.get("waypoint");
        if (waypointElement == null || !waypointElement.isJsonObject()) {
            throw new IllegalArgumentException("placement journal waypoint is missing");
        }
        JsonObject waypoint = waypointElement.getAsJsonObject();
        return new TemporaryStoragePlan.ContainerIdentity(
                requiredString(object, "dimensionId"),
                parsePosition(object.get("canonical")),
                object.has("secondary") ? parsePosition(object.get("secondary")) : null,
                requiredString(object, "kind"),
                requiredString(object, "custodyProtocol"),
                requiredString(object, "custodyIdentity"),
                new TemporaryStoragePlan.WaypointIdentity(
                        requiredString(waypoint, "id"),
                        requiredString(waypoint, "revision"),
                        requiredString(waypoint, "fingerprint")));
    }

    private static UUID parseUuidValue(JsonElement element, String field) {
        String value = requiredString(element, field);
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid " + field, invalid);
        }
    }

    private static String requiredString(JsonObject object, String field) {
        return requiredString(object == null ? null : object.get(field), field);
    }

    private static String requiredString(JsonElement element, String field) {
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("missing " + field);
        }
        return element.getAsString();
    }

    private static int requiredInt(JsonObject object, String field) {
        JsonElement element = object == null ? null : object.get(field);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("missing " + field);
        }
        return element.getAsInt();
    }

    private static long requiredLong(JsonObject object, String field) {
        JsonElement element = object == null ? null : object.get(field);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("missing " + field);
        }
        return element.getAsLong();
    }

    private static BlockPos parsePosition(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("temporary storage position is missing");
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement x = object.get("x");
        JsonElement y = object.get("y");
        JsonElement z = object.get("z");
        if (x == null || y == null || z == null
                || !x.isJsonPrimitive() || !y.isJsonPrimitive() || !z.isJsonPrimitive()) {
            throw new IllegalArgumentException("temporary storage position is invalid");
        }
        return new BlockPos(x.getAsInt(), y.getAsInt(), z.getAsInt());
    }

    private UUID childId(String kind, BlockPos position) {
        return UUID.nameUUIDFromBytes((operationId + "|temporary-storage|" + kind + "|"
                + position.getX() + "," + position.getY() + "," + position.getZ())
                .getBytes(StandardCharsets.UTF_8));
    }

    private static UUID breakReceiptKey(UUID childId, String waypointId, BlockPos position) {
        return UUID.nameUUIDFromBytes((childId + "|temporary-storage|break|" + waypointId + "|"
                + position.getX() + "," + position.getY() + "," + position.getZ())
                .getBytes(StandardCharsets.UTF_8));
    }

    private static TemporaryStorageRuntime.RuntimeResult rejected(
            TemporaryStoragePlan.DegradationToken token) {
        return new TemporaryStorageRuntime.RuntimeResult(
                TemporaryStoragePlan.ResultCode.REJECTED, token, null, null);
    }
}
