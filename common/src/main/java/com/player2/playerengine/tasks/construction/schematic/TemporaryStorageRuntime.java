package com.player2.playerengine.tasks.construction.schematic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.resume.ComponentFingerprint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.containeraccess.ScanReportFormatter;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.containeraccess.StorageItemArgs;
import com.player2.playerengine.tasks.container.BoundedContainerTransferTask;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Callback-only lifecycle for one temporary chest.  It never probes a world, opens a container,
 * places/breaks a block, mutates a waypoint, or changes inventory directly.  A successor supplies
 * the non-loading {@link Seam}; this class only fences identity and produces typed child intents.
 */
public final class TemporaryStorageRuntime {

    /** Custody protocol used by the existing player inventory lane. */
    public static final String BOT_CUSTODY_PROTOCOL = "playerengine:inventory_custody";
    /** The single root checkpoint overlay reserved for an immutable storage snapshot ticket. */
    public static final String STORAGE_SNAPSHOT_OVERLAY_KEY = "schematic_storage_snapshot";
    private static final int MAX_CHECKPOINT_BYTES = 128 * 1024;

    public enum InspectionCode {
        LOADED_EXACT,
        WAITING_CONTEXT,
        STOLEN,
        REPLACED,
        NONEMPTY,
        UNSAFE_REMOVAL
    }

    /** Read-only, non-loading observation supplied by the owner of ContainerResolver. */
    public record Inspection(
            InspectionCode code,
            TemporaryStoragePlan.ContainerIdentity liveIdentity,
            boolean empty,
            boolean removalSafe
    ) {
        public Inspection {
            code = Objects.requireNonNull(code, "code");
            liveIdentity = liveIdentity == null ? null : liveIdentity;
            if (code == InspectionCode.LOADED_EXACT && liveIdentity == null) {
                throw new IllegalArgumentException("loaded exact inspection requires identity");
            }
        }

        public static Inspection waitingContext() {
            return new Inspection(InspectionCode.WAITING_CONTEXT, null, false, false);
        }

        public static Inspection stolen() {
            return new Inspection(InspectionCode.STOLEN, null, false, false);
        }

        public static Inspection replaced(TemporaryStoragePlan.ContainerIdentity liveIdentity) {
            return new Inspection(InspectionCode.REPLACED, liveIdentity, false, false);
        }

        public static Inspection nonEmpty(TemporaryStoragePlan.ContainerIdentity identity) {
            return new Inspection(InspectionCode.NONEMPTY, identity, false, false);
        }

        public static Inspection unsafe(TemporaryStoragePlan.ContainerIdentity identity) {
            return new Inspection(InspectionCode.UNSAFE_REMOVAL, identity, false, false);
        }

        public static Inspection exactEmpty(TemporaryStoragePlan.ContainerIdentity identity) {
            return new Inspection(InspectionCode.LOADED_EXACT, identity, true, true);
        }
    }

    /** Every external effect is an explicit callback result, never an in-class mutation. */
    public record SeamResult(boolean accepted, TemporaryStoragePlan.DegradationToken token) {
        public SeamResult {
            token = Objects.requireNonNull(token, "token");
        }

        public static SeamResult success() {
            return new SeamResult(true, TemporaryStoragePlan.DegradationToken.NONE);
        }

        public static SeamResult success(TemporaryStoragePlan.DegradationToken token) {
            if (token != TemporaryStoragePlan.DegradationToken.NONE
                    && token != TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED) {
                throw new IllegalArgumentException("accepted seam result has a failure token");
            }
            return new SeamResult(true, token);
        }

        public static SeamResult rejected(TemporaryStoragePlan.DegradationToken token) {
            return new SeamResult(false, Objects.requireNonNull(token, "token"));
        }
    }

    /** Exact live before/after reconciliation supplied only by the custody owner. */
    public record TransferReconciliation(
            boolean accepted,
            boolean identityPreserved,
            boolean exactIdentityPreserved,
            long movedUnits
    ) {
        public TransferReconciliation {
            if (movedUnits < 0L || movedUnits > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("reconciled movement out of bounds");
            }
        }

        public static TransferReconciliation success(long movedUnits) {
            return new TransferReconciliation(true, true, true, movedUnits);
        }
    }

    /**
     * World/container/waypoint seam.  {@link #inspect} must check loaded state before any block,
     * paired-chest, block-entity, or inventory access.  The other methods return commands/results;
     * the runtime never calls a Minecraft mutator itself.
     */
    public interface Seam {
        Inspection inspect(TemporaryStoragePlan.ContainerIdentity expected);

        SeamResult registerWaypoint(TemporaryStoragePlan.ContainerIdentity expected);

        SeamResult retainResidue(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStoragePlan.DegradationToken reason);

        RemovalChild createRemovalChild(TemporaryStoragePlan.ContainerIdentity expected);

        /** Executes or observes the exact proposal-bound waypoint delete after break settlement. */
        RemovalDeleteObservation observeOrDeleteWaypoint(RemovalProposal proposal);

        /** Releases the proposal fence and prunes its durable delete receipt after deletion ack. */
        default boolean releaseRemovalFence(RemovalProposal proposal) {
            return false;
        }

        /** Re-checks canonical/secondary/kind/custody identity at the live resolved boundary. */
        default boolean verifyTransferIdentity(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResolvedContainer live) {
            // Custody identity is owner-specific and cannot be inferred from a vanilla resolved
            // view. An old seam that has not adopted this callback therefore fails closed.
            return false;
        }

        /** The server-owned durable checkpoint/CAS authority for proposal and settlement rows. */
        default CheckpointAuthority checkpointAuthority() {
            return null;
        }

        /** Captures exact source/destination counts before the child can be acknowledged/enabled. */
        default TemporaryStoragePlan.TransferBaseline captureTransferBaseline(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResourceKey exactKey,
                String displayId,
                int units,
                TemporaryStoragePlan.ScanDirection direction) {
            return null;
        }

        /** Reconciles exact source/destination custody after the child has terminally finished. */
        default TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TransferChild child) {
            return null;
        }

        /** Reconciles against the durable pre-effect baseline, never a post-effect recapture. */
        default TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TransferChild child,
                TemporaryStoragePlan.TransferBaseline baseline) {
            return reconcileTransfer(expected, child);
        }
    }

    /** Explicit break-child hook; verification is a separate event and fences deletion. */
    public record RemovalChild(UUID childId, TemporaryStoragePlan.ContainerIdentity expected) {
        public RemovalChild {
            childId = RecoveryIds.require(childId, "childId");
            expected = Objects.requireNonNull(expected, "expected");
        }
    }

    /** Durable pre-effect removal fence and exact per-cell break intent. */
    public record RemovalProposal(
            UUID operationId,
            UUID siteId,
            RemovalChild child,
            List<BlockPos> cells,
            List<UUID> receiptKeys,
            long waypointGeneration,
            String waypointRevision,
            String waypointFingerprint,
            String waypointRecordDigest
    ) {
        public RemovalProposal {
            operationId = RecoveryIds.require(operationId, "removal proposal operationId");
            siteId = RecoveryIds.require(siteId, "removal proposal siteId");
            child = Objects.requireNonNull(child, "removal proposal child");
            cells = cells == null ? List.of() : cells.stream()
                    .map(value -> Objects.requireNonNull(value, "removal proposal cell").immutable())
                    .toList();
            receiptKeys = List.copyOf(Objects.requireNonNull(receiptKeys,
                    "removal proposal receipt keys"));
            if (cells.isEmpty() || cells.size() > 4 || receiptKeys.size() != cells.size()) {
                throw new IllegalArgumentException("removal proposal cells out of bounds");
            }
            for (UUID key : receiptKeys) RecoveryIds.require(key, "removal proposal receipt key");
            if (waypointGeneration < 0L) {
                throw new IllegalArgumentException("removal proposal generation out of bounds");
            }
            waypointRevision = TemporaryStoragePlan.bounded(
                    waypointRevision, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "removal proposal waypoint revision");
            waypointFingerprint = TemporaryStoragePlan.bounded(
                    waypointFingerprint, TemporaryStoragePlan.MAX_TOKEN_CHARS,
                    "removal proposal waypoint fingerprint");
            waypointRecordDigest = TemporaryStoragePlan.bounded(
                    waypointRecordDigest, 64, "removal proposal waypoint record digest");
            if (!waypointRecordDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("removal proposal waypoint record digest is invalid");
            }
            if (!child.expected().waypoint().revision().equals(waypointRevision)
                    || !child.expected().waypoint().semanticFingerprint().equals(waypointFingerprint)) {
                throw new IllegalArgumentException("removal proposal waypoint fence mismatch");
            }
        }
    }

    /** Durable removal phases; each transition is append-only and exact-proposal-bound. */
    public enum RemovalPhase {
        BREAK_SETTLED,
        DELETE_EFFECT_OBSERVED,
        DELETION_ACK
    }

    /** Bounded proof that the proposal's waypoint is durably absent. */
    public record RemovalDeleteObservation(
            RemovalProposal proposal,
            boolean deletedNow,
            TemporaryStoragePlan.DegradationToken degradation
    ) {
        public RemovalDeleteObservation {
            proposal = Objects.requireNonNull(proposal, "removal delete proposal");
            degradation = Objects.requireNonNull(degradation, "removal delete degradation");
            if (degradation != TemporaryStoragePlan.DegradationToken.NONE
                    && degradation != TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED) {
                throw new IllegalArgumentException("removal delete observation has a failure token");
            }
        }
    }

    /**
     * Opaque proof from the keyed break receipt and live reconciliation.  Callers cannot forge
     * identity/empty booleans or inject a receipt UUID; the package-private factory is reached
     * only after the adapter has validated the complete top-down break chain.
     */
    public static final class RemovalProof {
        private final UUID breakReceiptId;
        private final TemporaryStoragePlan.ContainerIdentity identity;

        private RemovalProof(
                UUID breakReceiptId,
                TemporaryStoragePlan.ContainerIdentity identity) {
            this.breakReceiptId = RecoveryIds.require(breakReceiptId, "breakReceiptId");
            this.identity = Objects.requireNonNull(identity, "identity");
        }

        static RemovalProof fromSettledBreak(
                UUID breakReceiptId,
                TemporaryStoragePlan.ContainerIdentity identity) {
            return new RemovalProof(breakReceiptId, identity);
        }

        public UUID breakReceiptId() {
            return breakReceiptId;
        }

        public TemporaryStoragePlan.ContainerIdentity identity() {
            return identity;
        }

        /** These are invariant facts of the opaque constructor, never caller assertions. */
        public boolean identityPreserved() {
            return true;
        }

        public boolean emptyVerified() {
            return true;
        }
    }

    /** Pre-effect transfer intent. This is not historical evidence and never claims movement. */
    public record TransferIntent(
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
            long requestedUnits,
            String fromCustodyProtocolId,
            String toCustodyProtocolId,
            TemporaryStoragePlan.ContainerIdentity container
    ) {
        public TransferIntent {
            operationId = RecoveryIds.require(operationId, "intent operationId");
            siteId = RecoveryIds.require(siteId, "intent siteId");
            if (partSequence < 0 || partSequence > TemporaryStoragePlan.MAX_PART_SEQUENCE) {
                throw new IllegalArgumentException("intent part sequence out of bounds");
            }
            intentId = RecoveryIds.require(intentId, "intent intentId");
            stepId = TemporaryStoragePlan.bounded(
                    stepId, TemporaryStoragePlan.MAX_TOKEN_CHARS, "intent stepId");
            attemptId = RecoveryIds.require(attemptId, "intent attemptId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "intent outerReceiptId");
            RecoveryIds.requireDistinct("intent transfer", operationId, siteId, intentId,
                    attemptId, outerReceiptId);
            if (recoverySequence < 1L) {
                throw new IllegalArgumentException("intent recovery sequence out of bounds");
            }
            demandId = RecoveryIds.require(demandId, "intent demandId");
            direction = Objects.requireNonNull(direction, "intent direction");
            displayId = TemporaryStoragePlan.bounded(
                    displayId, TemporaryStoragePlan.MAX_TOKEN_CHARS, "intent displayId");
            exactKey = Objects.requireNonNull(exactKey, "intent exactKey");
            RecoverySchema.requireUnits(requestedUnits, "intent requestedUnits");
            if (requestedUnits < 1L || requestedUnits > StorageItemArgs.MAX_COUNT) {
                throw new IllegalArgumentException("intent requestedUnits must be positive");
            }
            fromCustodyProtocolId = RecoverySchema.requireNamespacedId(
                    fromCustodyProtocolId, "intent fromCustodyProtocolId");
            toCustodyProtocolId = RecoverySchema.requireNamespacedId(
                    toCustodyProtocolId, "intent toCustodyProtocolId");
            container = Objects.requireNonNull(container, "intent container");
            String expectedFrom = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? BOT_CUSTODY_PROTOCOL : container.custodyProtocolId();
            String expectedTo = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? container.custodyProtocolId() : BOT_CUSTODY_PROTOCOL;
            if (!expectedFrom.equals(fromCustodyProtocolId)
                    || !expectedTo.equals(toCustodyProtocolId)) {
                throw new IllegalArgumentException("intent custody direction mismatch");
            }
        }

        /** Compatibility alias for bounded child correlation; the durable field is attemptId. */
        public UUID receiptId() {
            return attemptId;
        }
    }

    /** Existing bounded transfer primitive plus an exact-key transfer intent. */
    public record TransferChild(
            BoundedContainerTransferTask task,
            TransferIntent intent,
            TemporaryStoragePlan.ExactStackTransfer exactTransfer
    ) {
        public TransferChild {
            task = Objects.requireNonNull(task, "task");
            intent = Objects.requireNonNull(intent, "intent");
            exactTransfer = Objects.requireNonNull(exactTransfer, "exactTransfer");
            if (!intent.exactKey().equals(exactTransfer.exactKey())
                    || !intent.displayId().equals(exactTransfer.displayId())
                    || intent.requestedUnits() != exactTransfer.units()) {
                throw new IllegalArgumentException("transfer intent and exact request disagree");
            }
        }

        /** Correlation ergonomics without exposing a pre-effect receipt. */
        public UUID receiptId() {
            return intent.receiptId();
        }

        public TemporaryStoragePlan.ScanDirection direction() {
            return intent.direction();
        }
    }

    /** Immutable revision/digest fence owned by the server checkpoint authority. */
    public record CheckpointRevision(
            UUID operationId,
            long revision,
            String digest
    ) {
        public CheckpointRevision {
            operationId = RecoveryIds.require(operationId, "checkpoint operationId");
            if (revision < 1L) throw new IllegalArgumentException("checkpoint revision must be positive");
            digest = RecoverySchema.requireSha256(digest, "checkpoint digest");
        }
    }

    /** Proposal persisted before a root may acknowledge or enable the mapped child. */
    public record TransferProposal(
            TemporaryStoragePlan.PendingTransfer pending,
            CheckpointRevision checkpoint
    ) {
        public TransferProposal {
            pending = Objects.requireNonNull(pending, "transfer proposal pending");
            checkpoint = Objects.requireNonNull(checkpoint, "transfer proposal checkpoint");
            if (!pending.operationId().equals(checkpoint.operationId())) {
                throw new IllegalArgumentException("transfer proposal operation mismatch");
            }
            if (!baselineMatches(pending)) {
                throw new IllegalArgumentException("transfer proposal baseline custody mismatch");
            }
        }
    }

    /** Server-owned acknowledgement; this is the only fence that enables one child. */
    public record TransferAcknowledgement(TransferProposal proposal) {
        public TransferAcknowledgement {
            proposal = Objects.requireNonNull(proposal, "transfer acknowledgement proposal");
        }
    }

    /** Atomic terminal append: actual receipt, old row, and deterministic remainder/next row. */
    public record SettlementProposal(
            TransferProposal proposal,
            TemporaryStoragePlan.SettledTransfer settled,
            ResourceReceipt receipt,
            TemporaryStoragePlan.PendingTransfer next
    ) {
        public SettlementProposal {
            proposal = Objects.requireNonNull(proposal, "settlement proposal");
            settled = Objects.requireNonNull(settled, "settled transfer");
            receipt = Objects.requireNonNull(receipt, "settled receipt");
            if (next != null && !next.operationId().equals(settled.operationId())) {
                throw new IllegalArgumentException("settlement remainder operation mismatch");
            }
            if (!settled.operationId().equals(proposal.pending().operationId())
                    || !settled.siteId().equals(proposal.pending().siteId())
                    || settled.partSequence() != proposal.pending().partSequence()
                    || !settled.container().equals(proposal.pending().container())
                    || !settled.demandId().equals(proposal.pending().demandId())
                    || settled.direction() != proposal.pending().direction()
                    || !settled.exactKey().equals(proposal.pending().exactKey())
                    || settled.movedUnits() + settled.remainingUnits()
                    != proposal.pending().units()
                    || settled.cumulativeMovedUnits()
                    != proposal.pending().movedUnits() + settled.movedUnits()
                    || !receipt.receiptId().equals(settled.outerReceiptId())
                    || !receipt.attemptId().equals(settled.attemptId())
                    || receipt.sequence() != settled.recoverySequence()) {
                throw new IllegalArgumentException("settlement proposal custody mismatch");
            }
            if (!(receipt.payload() instanceof ResourceReceipt.Transfer transfer)
                    || !transfer.demandId().equals(settled.demandId())
                    || !transfer.resource().equals(settled.exactKey())
                    || transfer.units() != settled.movedUnits()
                    || !expectedFromCustody(settled).equals(transfer.fromCustodyProtocolId())
                    || !expectedToCustody(settled).equals(transfer.toCustodyProtocolId())) {
                throw new IllegalArgumentException("settlement receipt payload mismatch");
            }
            if (next != null && (!next.siteId().equals(settled.siteId())
                    || next.partSequence() != settled.partSequence() + 1
                    || !next.demandId().equals(settled.demandId())
                    || next.direction() != settled.direction()
                    || !next.displayId().equals(settled.displayId())
                    || !next.exactKey().equals(settled.exactKey())
                    || !next.container().equals(settled.container())
                    || next.units() != settled.remainingUnits()
                    || next.movedUnits() != settled.cumulativeMovedUnits()
                     || !baselineMatches(next)
                    || next.intentId().equals(settled.intentId())
                    || next.outerReceiptId().equals(settled.outerReceiptId()))) {
                throw new IllegalArgumentException("settlement remainder mismatch");
            }
        }
    }

    /**
     * Immutable storage evidence that must be persisted before the root acknowledges settlement.
     * The wrapper is intentionally one value: receipt, settled movement, and the exact remainder
     * cannot be persisted or acknowledged as independent fields.
     */
    public record StorageSettlementSnapshot(SettlementProposal settlement) {
        public StorageSettlementSnapshot {
            settlement = Objects.requireNonNull(settlement, "storage settlement snapshot");
        }

        public UUID operationId() {
            return settlement.proposal().pending().operationId();
        }

        public UUID siteId() {
            return settlement.settled().siteId();
        }

        public UUID demandId() {
            return settlement.settled().demandId();
        }

        public int partSequence() {
            return settlement.settled().partSequence();
        }

        public UUID outerReceiptId() {
            return settlement.settled().outerReceiptId();
        }

        public TemporaryStoragePlan.SettledTransfer settledTransfer() {
            return settlement.settled();
        }

        public ResourceReceipt outerReceipt() {
            return settlement.receipt();
        }

        public TemporaryStoragePlan.PendingTransfer nextRemainder() {
            return settlement.next();
        }

        public boolean isFinal() {
            return settlement.settled().remainingUnits() == 0L
                    && settlement.next() == null;
        }
    }

    /**
     * Bounded in-memory binding between one prepared settlement and its content-addressed store
     * ticket.  Only {@link #token()} crosses the root checkpoint boundary.
     */
    public record StorageSettlementTicket(
            UUID operationId,
            UUID siteId,
            UUID demandId,
            int partSequence,
            UUID outerReceiptId,
            SchematicTemporaryStorageCheckpointStore.TicketReference reference
    ) {
        public StorageSettlementTicket {
            operationId = RecoveryIds.require(operationId, "storage ticket operationId");
            siteId = RecoveryIds.require(siteId, "storage ticket siteId");
            demandId = RecoveryIds.require(demandId, "storage ticket demandId");
            outerReceiptId = RecoveryIds.require(outerReceiptId, "storage ticket receiptId");
            if (partSequence < 0 || partSequence > TemporaryStoragePlan.MAX_PART_SEQUENCE) {
                throw new IllegalArgumentException("storage ticket part sequence is out of bounds");
            }
            reference = Objects.requireNonNull(reference, "storage ticket reference");
            if (!operationId.equals(reference.operationId())) {
                throw new IllegalArgumentException("storage ticket operation mismatch");
            }
        }

        public StorageSettlementTicket(
                StorageSettlementSnapshot snapshot,
                SchematicTemporaryStorageCheckpointStore.TicketReference reference) {
            this(snapshot.operationId(), snapshot.siteId(), snapshot.demandId(),
                    snapshot.partSequence(), snapshot.outerReceiptId(), reference);
        }

        public String token() {
            return reference.token();
        }

        public static StorageSettlementTicket forSnapshot(
                StorageSettlementSnapshot snapshot,
                SchematicTemporaryStorageCheckpointStore.TicketReference reference) {
            return new StorageSettlementTicket(snapshot, reference);
        }
    }

    /** Durable authority supplied by the server/root; the runtime never substitutes a caller map. */
    public interface CheckpointAuthority {
        /** Allocates the durable receipt sequence; the runtime never invents this sequence. */
        default long allocateRecoverySequence(
                UUID operationId,
                UUID siteId,
                int partSequence,
                UUID demandId,
                TemporaryStoragePlan.ScanDirection direction) {
            return -1L;
        }

        boolean persistProposal(TransferProposal proposal);

        boolean acknowledge(TransferProposal proposal);

        boolean appendSettlementAndNext(SettlementProposal proposal);

        default boolean persistRemovalProposal(RemovalProposal proposal) {
            return false;
        }

        default boolean acknowledgeRemoval(RemovalProposal proposal) {
            return false;
        }

        /** Appends terminal keyed break receipts before the waypoint CAS-delete transition. */
        default boolean appendRemovalSettlement(RemovalProposal proposal, List<UUID> receiptKeys) {
            return false;
        }

        /** Appends exact durable proof that the proposal-bound waypoint delete took effect. */
        default boolean appendRemovalDeleteEffect(RemovalDeleteObservation observation) {
            return false;
        }

        /** Acknowledges the exact post-break AIR + waypoint CAS-delete transition. */
        default boolean acknowledgeRemovalDeletion(RemovalDeleteObservation observation) {
            return false;
        }

        default boolean restoreProposal(TransferProposal proposal) {
            return false;
        }

        default boolean restoreAcknowledgement(TransferProposal proposal) {
            return false;
        }

        default boolean restoreSettlement(SettlementProposal proposal) {
            return false;
        }

        default boolean restoreRemovalProposal(RemovalProposal proposal) {
            return false;
        }

        default boolean restoreRemovalAcknowledgement(RemovalProposal proposal) {
            return false;
        }

        default boolean restoreRemovalSettlement(
                RemovalProposal proposal, List<UUID> receiptKeys) {
            return false;
        }

        default boolean restoreRemovalDeleteEffect(RemovalDeleteObservation observation) {
            return false;
        }

        default boolean restoreRemovalDeletionAcknowledgement(RemovalDeleteObservation observation) {
            return false;
        }

        default boolean restoreSettledTransfer(
                TemporaryStoragePlan.SettledTransfer settled,
                ResourceReceipt receipt) {
            return false;
        }
    }

    public record RuntimeResult(
            TemporaryStoragePlan.ResultCode code,
            TemporaryStoragePlan.DegradationToken degradation,
            TransferChild transferChild,
            RemovalChild removalChild,
            TemporaryStoragePlan.SettledTransfer settledTransfer,
            ResourceReceipt settledReceipt
    ) {
        public RuntimeResult(
                TemporaryStoragePlan.ResultCode code,
                TemporaryStoragePlan.DegradationToken degradation,
                TransferChild transferChild,
                RemovalChild removalChild) {
            this(code, degradation, transferChild, removalChild, null, null);
        }

        public RuntimeResult(
                TemporaryStoragePlan.ResultCode code,
                TemporaryStoragePlan.DegradationToken degradation,
                TransferChild transferChild,
                RemovalChild removalChild,
                TemporaryStoragePlan.SettledTransfer settledTransfer) {
            this(code, degradation, transferChild, removalChild, settledTransfer, null);
        }

        public RuntimeResult {
            code = Objects.requireNonNull(code, "code");
            degradation = Objects.requireNonNull(degradation, "degradation");
        }

        private static RuntimeResult plain(TemporaryStoragePlan.ResultCode code) {
            return new RuntimeResult(code, TemporaryStoragePlan.DegradationToken.NONE, null, null);
        }

        private static RuntimeResult degraded(
                TemporaryStoragePlan.ResultCode code,
                TemporaryStoragePlan.DegradationToken token) {
            return new RuntimeResult(code, token, null, null);
        }
    }

    /** Bounded per-site lifecycle projection used by secondary sites and crash recovery. */
    public record SiteLifecycleSnapshot(
            UUID siteId,
            BlockPos canonical,
            BlockPos secondary,
            TemporaryStoragePlan.ContainerIdentity identity,
            TemporaryStoragePlan.State state,
            boolean waypointRegistered,
            boolean removalSettled,
            TemporaryStoragePlan.DegradationToken residue
    ) {
        public SiteLifecycleSnapshot {
            siteId = RecoveryIds.require(siteId, "site snapshot siteId");
            canonical = Objects.requireNonNull(canonical, "site snapshot canonical").immutable();
            secondary = secondary == null ? null : secondary.immutable();
            state = Objects.requireNonNull(state, "site snapshot state");
            residue = Objects.requireNonNull(residue, "site snapshot residue");
        }
    }

    private static final class SiteState {
        private final UUID siteId;
        private final BlockPos canonical;
        private final BlockPos secondary;
        private TemporaryStoragePlan.ContainerIdentity identity;
        private TemporaryStoragePlan.State state = TemporaryStoragePlan.State.PLACEMENT_PENDING;
        private boolean waypointRegistered;
        private boolean removalSettled;
        private TemporaryStoragePlan.DegradationToken residue =
                TemporaryStoragePlan.DegradationToken.NONE;

        private SiteState(UUID siteId, BlockPos canonical, BlockPos secondary) {
            this.siteId = RecoveryIds.require(siteId, "siteId");
            this.canonical = Objects.requireNonNull(canonical, "canonical").immutable();
            this.secondary = secondary == null ? null : secondary.immutable();
        }

        private SiteLifecycleSnapshot snapshot() {
            return new SiteLifecycleSnapshot(
                    siteId, canonical, secondary, identity, state,
                    waypointRegistered, removalSettled, residue);
        }
    }

    private final UUID operationId;
    private final String selectedDimensionId;
    private final BlockPos selectedPosition;
    private final long deadlineEpochMs;
    private final List<TemporaryStoragePlan.PendingTransfer> pendingTransfers = new ArrayList<>();
    private TemporaryStoragePlan.State state;
    private TemporaryStoragePlan.State interruptedState;
    private TemporaryStoragePlan.ContainerIdentity container;
    private RemovalChild pendingRemoval;
    private TemporaryStoragePlan.SettledTransfer settledTransfer;
    private final List<TemporaryStoragePlan.SettledTransfer> settledTransfers = new ArrayList<>();
    /** Terminal effect evidence awaiting one atomic durable settlement acknowledgement. */
    private SettlementProposal pendingSettlementProposal;
    /** Ticket is set only after the root CASes STORAGE_SNAPSHOT_OVERLAY_KEY. */
    private StorageSettlementTicket pendingStorageSettlementTicket;
    private final Map<UUID, TransferChild> pendingChildren = new HashMap<>();
    private final Set<UUID> acknowledgedAttempts = new HashSet<>();
    private final Map<UUID, ResourceReceipt> settledReceipts = new LinkedHashMap<>();
    private final Map<UUID, SiteState> sites = new LinkedHashMap<>();
    private UUID activeSiteId;
    private CheckpointAuthority checkpointAuthority;
    private long checkpointRevision;
    private long recoverySequence;
    private TemporaryStoragePlan.DegradationToken degradation =
            TemporaryStoragePlan.DegradationToken.NONE;

    private TemporaryStorageRuntime(
            UUID operationId,
            String selectedDimensionId,
            BlockPos selectedPosition,
            long deadlineEpochMs) {
        this.operationId = RecoveryIds.require(operationId, "operationId");
        this.selectedDimensionId = selectedDimensionId == null
                ? null
                : RecoverySchema.requireNamespacedId(selectedDimensionId, "selectedDimensionId");
        this.selectedPosition = Objects.requireNonNull(selectedPosition, "selectedPosition").immutable();
        if (deadlineEpochMs < 0L) throw new IllegalArgumentException("deadline must be non-negative");
        this.deadlineEpochMs = deadlineEpochMs;
        this.state = TemporaryStoragePlan.State.PLACEMENT_PENDING;
        UUID defaultSite = RecoveryIds.semanticId(
                "playerengine:temporary_storage_site",
                operationId.toString(),
                this.selectedDimensionId == null ? "unknown" : this.selectedDimensionId,
                this.selectedPosition.toShortString());
        SiteState site = new SiteState(defaultSite, this.selectedPosition, null);
        this.sites.put(defaultSite, site);
        this.activeSiteId = defaultSite;
    }

    /** Starts one frozen candidate; create one runtime per selected planner position. */
    public static TemporaryStorageRuntime start(
            UUID operationId,
            BlockPos selectedPosition,
            long deadlineEpochMs) {
        return start(operationId, null, selectedPosition, deadlineEpochMs);
    }

    /** Dimension-aware overload for integrations that already froze the planner dimension. */
    public static TemporaryStorageRuntime start(
            UUID operationId,
            String selectedDimensionId,
            BlockPos selectedPosition,
            long deadlineEpochMs) {
        return new TemporaryStorageRuntime(
                operationId, selectedDimensionId, selectedPosition, deadlineEpochMs);
    }

    public UUID operationId() {
        return operationId;
    }

    public BlockPos selectedPosition() {
        return selectedPosition;
    }

    public String selectedDimensionId() {
        return selectedDimensionId;
    }

    public long deadlineEpochMs() {
        return deadlineEpochMs;
    }

    public TemporaryStoragePlan.State state() {
        return state;
    }

    public TemporaryStoragePlan.ContainerIdentity container() {
        return container;
    }

    /** Bounded site registry populated by the placement planner before any side effect starts. */
    public boolean bindSite(
            UUID siteId,
            BlockPos canonical,
            BlockPos secondary) {
        if (siteId == null || canonical == null
                || (sites.size() >= 2 && !sites.containsKey(siteId))) {
            return false;
        }
        boolean primaryBound = sites.values().stream()
                .anyMatch(site -> site.canonical.equals(selectedPosition));
        if (selectedDimensionId != null && !canonical.equals(selectedPosition) && !primaryBound) {
            // The first site is the frozen primary candidate; later sites are independent.
            return false;
        }
        SiteState existing = sites.get(siteId);
        if (existing != null) {
            return existing.canonical.equals(canonical)
                    && Objects.equals(existing.secondary, secondary);
        }
        SiteState placeholder = sites.values().stream()
                .filter(site -> site.canonical.equals(canonical) && site.identity == null
                        && site.state == TemporaryStoragePlan.State.PLACEMENT_PENDING)
                .findFirst().orElse(null);
        if (placeholder != null && sites.size() == 1) {
            sites.remove(placeholder.siteId);
        } else if (sites.values().stream().anyMatch(site -> site.canonical.equals(canonical))) {
            return false;
        }
        SiteState site = new SiteState(siteId, canonical, secondary);
        sites.put(siteId, site);
        return true;
    }

    /** Selects a frozen site for a transfer/removal chain; it never reselects a position. */
    public boolean selectSite(UUID siteId) {
        SiteState site = siteId == null ? null : sites.get(siteId);
        if (site == null || site.identity == null) return false;
        activeSiteId = siteId;
        container = site.identity;
        state = site.state;
        return true;
    }

    private boolean siteIdentityMatches(
            SiteState site,
            TemporaryStoragePlan.ContainerIdentity identity) {
        if (site == null || identity == null) return false;
        String expectedKind = site.secondary == null ? "chest" : "double_chest";
        return site.canonical.equals(identity.canonicalPos())
                && Objects.equals(site.secondary, identity.secondaryPos())
                && expectedKind.equals(identity.kindToken())
                && (selectedDimensionId == null
                || selectedDimensionId.equals(identity.dimensionId()));
    }

    /**
     * Accepts the exact identity produced by a settled placement part.  The adapter may call this
     * only after it has consumed the keyed placement receipt and re-read the complete live pair;
     * this method never accepts caller-supplied effect booleans or a replacement identity.
     */
    boolean acceptSettledSitePlacement(
            UUID siteId,
            TemporaryStoragePlan.ContainerIdentity identity) {
        SiteState site = siteId == null ? null : sites.get(siteId);
        if (!siteIdentityMatches(site, identity)) return false;
        if (site.identity != null && !site.identity.equals(identity)) return false;
        site.identity = identity;
        if (site.state == TemporaryStoragePlan.State.PLACEMENT_PENDING) {
            site.state = TemporaryStoragePlan.State.REGISTRATION_PENDING;
        }
        if (site.canonical.equals(selectedPosition)) {
            activeSiteId = site.siteId;
            container = identity;
            if (state == TemporaryStoragePlan.State.PLACEMENT_PENDING) {
                state = TemporaryStoragePlan.State.REGISTRATION_PENDING;
            }
        }
        return true;
    }

    /** Records the owner-confirmed waypoint registration for a non-primary site. */
    boolean acceptSettledSiteRegistration(UUID siteId) {
        SiteState site = siteId == null ? null : sites.get(siteId);
        if (site == null || site.identity == null
                || (site.state != TemporaryStoragePlan.State.REGISTRATION_PENDING
                && site.state != TemporaryStoragePlan.State.REGISTERED)) {
            return false;
        }
        site.state = TemporaryStoragePlan.State.REGISTERED;
        site.waypointRegistered = true;
        if (site.canonical.equals(selectedPosition)) {
            activeSiteId = site.siteId;
            container = site.identity;
            state = TemporaryStoragePlan.State.REGISTERED;
        }
        return true;
    }

    /** Records a fully acknowledged break chain and proposal-bound waypoint deletion. */
    boolean acceptSettledSiteRemoval(UUID siteId, RemovalDeleteObservation observation) {
        SiteState site = siteId == null ? null : sites.get(siteId);
        if (site == null || site.identity == null || observation == null
                || !observation.proposal().siteId().equals(siteId)
                || !observation.proposal().child().expected().equals(site.identity)
                || !site.waypointRegistered
                || (site.state != TemporaryStoragePlan.State.REGISTERED
                && site.state != TemporaryStoragePlan.State.REMOVAL_PENDING)) {
            return false;
        }
        site.state = TemporaryStoragePlan.State.DELETED;
        site.waypointRegistered = false;
        site.removalSettled = true;
        if (site.canonical.equals(selectedPosition)
                && (state == TemporaryStoragePlan.State.REGISTERED
                || state == TemporaryStoragePlan.State.REMOVAL_PENDING)) {
            state = TemporaryStoragePlan.State.DELETED;
            degradation = observation.degradation();
        }
        return true;
    }

    public List<SiteLifecycleSnapshot> siteLifecycles() {
        return sites.values().stream()
                .sorted(java.util.Comparator.comparing(site -> site.siteId.toString()))
                .map(SiteState::snapshot)
                .toList();
    }

    public List<TemporaryStoragePlan.SettledTransfer> settledTransfers() {
        return List.copyOf(settledTransfers);
    }

    public long checkpointRevision() {
        return checkpointRevision;
    }

    public TemporaryStoragePlan.DegradationToken degradation() {
        return degradation;
    }

    public List<TemporaryStoragePlan.PendingTransfer> pendingTransfers() {
        return List.copyOf(pendingTransfers);
    }

    public TemporaryStoragePlan.SettledTransfer settledTransfer() {
        return settledTransfer;
    }

    /** Freezes identity only after the paid placement child reports its exact receipt. */
    RuntimeResult onPaidPlacement(TemporaryStoragePlan.PlacementProof proof) {
        SiteState site = proof == null || proof.container() == null ? null
                : sites.values().stream()
                .filter(candidate -> candidate.canonical.equals(proof.container().canonicalPos()))
                .findFirst().orElse(null);
        if (state != TemporaryStoragePlan.State.PLACEMENT_PENDING
                || site == null
                || !proof.worldApplied()
                || !proof.itemDebited()
                || !siteIdentityMatches(site, proof.container())
                || !selectedPosition.equals(proof.container().canonicalPos())) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        container = proof.container();
        activeSiteId = site.siteId;
        site.identity = proof.container();
        site.state = TemporaryStoragePlan.State.REGISTRATION_PENDING;
        state = TemporaryStoragePlan.State.REGISTRATION_PENDING;
        degradation = TemporaryStoragePlan.DegradationToken.NONE;
        return RuntimeResult.plain(TemporaryStoragePlan.ResultCode.PLACEMENT_ACCEPTED);
    }

    /** Registration is an owner callback; failure retains a typed residue rather than guessing. */
    public RuntimeResult registerWaypoint(Seam seam) {
        SiteState site = activeSiteId == null ? null : sites.get(activeSiteId);
        if (state != TemporaryStoragePlan.State.REGISTRATION_PENDING || site == null
                || container == null || seam == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        try {
            SeamResult result = seam.registerWaypoint(container);
            if (result != null && result.accepted()) {
                state = TemporaryStoragePlan.State.REGISTERED;
                site.state = TemporaryStoragePlan.State.REGISTERED;
                site.waypointRegistered = true;
                degradation = result.token();
                return new RuntimeResult(
                        TemporaryStoragePlan.ResultCode.REGISTERED,
                        result.token(), null, null);
            }
        } catch (RuntimeException ignored) {
            // The typed residue below is the only error surface crossing the task seam.
        }
        return markResidue(seam, TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
    }

    public RuntimeResult createDepositChild(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return createTransferChild(demandId, transfer, TemporaryStoragePlan.ScanDirection.DEPOSIT);
    }

    public RuntimeResult createDepositChild(
            Seam seam,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return createTransferChild(seam, demandId, transfer, TemporaryStoragePlan.ScanDirection.DEPOSIT);
    }

    public RuntimeResult createWithdrawChild(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return createTransferChild(demandId, transfer, TemporaryStoragePlan.ScanDirection.WITHDRAW);
    }

    public RuntimeResult createWithdrawChild(
            Seam seam,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer) {
        return createTransferChild(seam, demandId, transfer, TemporaryStoragePlan.ScanDirection.WITHDRAW);
    }

    /**
     * Recreates a previously-issued child after a transient interruption.  The original receipt
     * and exact key are reused; the caller resolves the registry item without touching a world.
     */
    public RuntimeResult recreateTransferChild(
            TemporaryStoragePlan.PendingTransfer pending,
            Item item) {
        if (pending == null || item == null || container == null
                || state != TemporaryStoragePlan.State.TRANSFERRING) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        if (!pendingTransfers.contains(pending)) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        if (!pending.exactKey().componentFingerprint().entries().isEmpty()) {
            // A checkpoint carries the digest but not an unbounded ItemStack payload. The
            // template-bearing overload is required to resume tagged/capability-bearing stock;
            // never guess with a pristine instance.
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        try {
            // A restored child must be revalidated through the live seam; the legacy no-seam
            // overload cannot prove custody and therefore never enables movement.
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        } catch (RuntimeException ignored) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
    }

    /** Resume overload retaining the original exact template and live identity fence. */
    public RuntimeResult recreateTransferChild(
            Seam seam,
            TemporaryStoragePlan.PendingTransfer pending,
            TemporaryStoragePlan.ExactStackTransfer exact) {
        if (pending == null || exact == null || !pending.exactKey().equals(exact.exactKey())
                || !pending.displayId().equals(exact.displayId())
                || pending.units() != exact.units()
                || pending.direction() == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        if (pendingSettlementProposal != null || !pendingTransfers.contains(pending) || container == null
                || state != TemporaryStoragePlan.State.TRANSFERRING) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        return transferChild(
                seam, pending.attemptId(), pending.demandId(), exact, pending.direction(), pending);
    }

    /** Compatibility overload: caller-supplied movement is never trusted and cannot settle. */
    public RuntimeResult settleTransfer(TransferChild child, long ignoredMovedUnits) {
        return rejectedSettlement();
    }

    /** Compatibility overload: movement is derived from terminal child + live reconciliation. */
    public RuntimeResult settleTransfer(Seam seam, TransferChild child, long ignoredMovedUnits) {
        return settleTransfer(seam, child);
    }

    /** Settles only a terminal exact child after the custody owner reconciles live before/after. */
    public RuntimeResult settleTransfer(Seam seam, TransferChild child) {
        StorageSettlementTicket ticket = pendingStorageSettlementTicket;
        return ticket == null ? rejectedSettlement()
                : acknowledgePreparedStorageSettlement(seam, ticket);
    }

    /**
     * Builds the complete receipt/settled/remainder snapshot after exact reconciliation, but does
     * not append settlement, acknowledge a child, or authorize a next child.  The root persists
     * this value and CASes its {@link #STORAGE_SNAPSHOT_OVERLAY_KEY} ticket before acknowledgement.
     */
    public StorageSettlementSnapshot prepareSettlementSnapshot(Seam seam, TransferChild child) {
        if (pendingSettlementProposal != null) {
            TemporaryStoragePlan.PendingTransfer pending =
                    pendingSettlementProposal.proposal().pending();
            return child != null && pending.attemptId().equals(child.intent().receiptId())
                    ? new StorageSettlementSnapshot(pendingSettlementProposal)
                    : null;
        }
        if (seam == null || child == null || container == null
                || state != TemporaryStoragePlan.State.TRANSFERRING
                || !acknowledgedAttempts.contains(child.intent().receiptId())
                || !child.task().isFinished()
                || child.task().outcome() == null
                || child.task().outcome() == BoundedContainerTransferTask.Outcome.FAILED
                || child.task().outcome() == BoundedContainerTransferTask.Outcome.NOTHING
                || child.task().entryOutcomes().size() != 1) {
            return null;
        }
        TemporaryStoragePlan.PendingTransfer matching = pendingTransfers.stream()
                .filter(pending -> pending.receiptId().equals(child.intent().receiptId()))
                .findFirst()
                .orElse(null);
        TransferIntent intent = child.intent();
        CheckpointAuthority authority = checkpointAuthority == null
                ? seam.checkpointAuthority() : checkpointAuthority;
        if (checkpointAuthority != null && authority != seam.checkpointAuthority()) return null;
        if (matching == null
                || !matching.operationId().equals(intent.operationId())
                || !matching.siteId().equals(intent.siteId())
                || matching.partSequence() != intent.partSequence()
                || !matching.intentId().equals(intent.intentId())
                || !matching.stepId().equals(intent.stepId())
                || !matching.exactKey().equals(child.exactTransfer().exactKey())
                || matching.direction() != child.direction()
                || !matching.displayId().equals(child.exactTransfer().displayId())
                || matching.units() != child.exactTransfer().units()
                || !matching.receiptId().equals(intent.receiptId())
                || !matching.demandId().equals(intent.demandId())
                || matching.direction() != intent.direction()
                || !matching.displayId().equals(intent.displayId())
                || !matching.exactKey().equals(intent.exactKey())
                || matching.units() != intent.requestedUnits()
                || !matching.outerReceiptId().equals(intent.outerReceiptId())
                || matching.recoverySequence() != intent.recoverySequence()
                || !intent.container().equals(container)
                || child.task().strictTransferSpec() == null) {
            return null;
        }
        ScanReportFormatter.EntryOutcome outcome = child.task().entryOutcomes().get(0);
        long taskMoved = outcome.moved();
        if (taskMoved < 1L || taskMoved > matching.units()) return null;
        if (child.task().resolvedContainer() == null
                || !verifyLiveIdentity(seam, child.task().resolvedContainer())) return null;
        TransferReconciliation reconciliation;
        try {
            reconciliation = seam.reconcileTransfer(container, child, matching.baseline());
        } catch (RuntimeException ignored) {
            reconciliation = null;
        }
        if (reconciliation == null
                || !reconciliation.accepted()
                || !reconciliation.identityPreserved()
                || !reconciliation.exactIdentityPreserved()
                || reconciliation.movedUnits() != taskMoved
                || reconciliation.movedUnits() > matching.units()) return null;
        return prepareReconciledTransfer(
                seam, matching, intent, reconciliation.movedUnits(), authority);
    }

    /** The prepared tuple, if a prior append fault left terminal effect evidence pending. */
    public Optional<StorageSettlementSnapshot> preparedSettlementSnapshot() {
        return pendingSettlementProposal == null
                ? Optional.empty()
                : Optional.of(new StorageSettlementSnapshot(pendingSettlementProposal));
    }

    /** The root-overlay ticket currently bound in memory after the root CAS, if any. */
    public Optional<StorageSettlementTicket> preparedSettlementTicket() {
        return Optional.ofNullable(pendingStorageSettlementTicket);
    }

    /**
     * Commits the root's exact ticket binding after its checkpoint CAS.  This method has no world
     * side effect and never creates a next row; it only fences the subsequent acknowledgement.
     */
    public boolean commitPreparedStorageSnapshot(
            StorageSettlementSnapshot snapshot,
            SchematicTemporaryStorageCheckpointStore.TicketReference reference) {
        if (snapshot == null || reference == null || pendingSettlementProposal == null
                || !pendingSettlementProposal.equals(snapshot.settlement())) return false;
        StorageSettlementTicket ticket = StorageSettlementTicket.forSnapshot(snapshot, reference);
        if (pendingStorageSettlementTicket != null
                && !pendingStorageSettlementTicket.equals(ticket)) return false;
        pendingStorageSettlementTicket = ticket;
        return true;
    }

    /**
     * Acknowledges one ticket-bound snapshot.  A failed append leaves the same proposal, ticket,
     * receipt IDs, and exact remainder in place for retry; only a successful append calls the
     * in-memory commit that exposes the next child.
     */
    public RuntimeResult acknowledgePreparedStorageSettlement(
            Seam seam,
            StorageSettlementTicket ticket) {
        if (ticket == null || pendingStorageSettlementTicket == null
                || !pendingStorageSettlementTicket.equals(ticket)) return rejectedSettlement();
        StorageSettlementSnapshot snapshot = preparedSettlementSnapshot().orElse(null);
        if (snapshot == null || !ticket.operationId().equals(snapshot.operationId())
                || !ticket.outerReceiptId().equals(snapshot.outerReceiptId())) {
            return rejectedSettlement();
        }
        return acknowledgePreparedStorageSettlement(seam, snapshot);
    }

    private RuntimeResult acknowledgePreparedStorageSettlement(
            Seam seam,
            StorageSettlementSnapshot snapshot) {
        if (seam == null || snapshot == null || pendingSettlementProposal == null
                || !pendingSettlementProposal.equals(snapshot.settlement())
                || checkpointAuthority == null
                || checkpointAuthority != seam.checkpointAuthority()) return rejectedSettlement();
        SiteState site = sites.get(snapshot.siteId());
        if (site == null || site.identity == null || !site.identity.equals(container)) {
            return rejectedSettlement();
        }
        if (!checkpointAuthority.appendSettlementAndNext(snapshot.settlement())) {
            return rejectedSettlement();
        }
        return commitSettlement(snapshot.settlement());
    }

    /**
     * Reconciles an acknowledged part after process loss, when the physical task counter no longer
     * exists. The frozen custody baseline remains authority: zero exact movement reauthorizes the
     * same child, while a positive exact delta is committed under its reserved outer receipt.
     */
    public RuntimeResult reconcileInterruptedTransfer(Seam seam, TransferChild child) {
        if (seam == null || child == null || container == null
                || state != TemporaryStoragePlan.State.TRANSFERRING
                || !acknowledgedAttempts.contains(child.intent().receiptId())) {
            return rejectedSettlement();
        }
        if (pendingSettlementProposal != null) return retryPendingSettlement(seam);
        TemporaryStoragePlan.PendingTransfer matching = pendingTransfers.stream()
                .filter(pending -> pending.receiptId().equals(child.intent().receiptId()))
                .findFirst().orElse(null);
        TransferIntent intent = child.intent();
        CheckpointAuthority authority = checkpointAuthority == null
                ? seam.checkpointAuthority() : checkpointAuthority;
        if (checkpointAuthority != null && authority != seam.checkpointAuthority()) {
            return rejectedSettlement();
        }
        if (matching == null
                || !matching.operationId().equals(intent.operationId())
                || !matching.siteId().equals(intent.siteId())
                || matching.partSequence() != intent.partSequence()
                || !matching.intentId().equals(intent.intentId())
                || !matching.stepId().equals(intent.stepId())
                || !matching.exactKey().equals(child.exactTransfer().exactKey())
                || matching.direction() != child.direction()
                || !matching.displayId().equals(child.exactTransfer().displayId())
                || matching.units() != child.exactTransfer().units()
                || !matching.receiptId().equals(intent.receiptId())
                || !matching.demandId().equals(intent.demandId())
                || matching.direction() != intent.direction()
                || !matching.displayId().equals(intent.displayId())
                || !matching.exactKey().equals(intent.exactKey())
                || matching.units() != intent.requestedUnits()
                || !matching.outerReceiptId().equals(intent.outerReceiptId())
                || matching.recoverySequence() != intent.recoverySequence()
                || !intent.container().equals(container)
                || child.task().strictTransferSpec() == null) {
            return rejectedSettlement();
        }
        TransferReconciliation reconciliation;
        try {
            reconciliation = seam.reconcileTransfer(container, child, matching.baseline());
        } catch (RuntimeException unavailable) {
            reconciliation = null;
        }
        if (reconciliation == null || !reconciliation.identityPreserved()
                || !reconciliation.exactIdentityPreserved()
                || reconciliation.movedUnits() < 0L
                || reconciliation.movedUnits() > matching.units()) {
            return rejectedSettlement();
        }
        if (reconciliation.movedUnits() == 0L) {
            return RuntimeResult.degraded(TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
        }
        if (!reconciliation.accepted()) return rejectedSettlement();
        return commitReconciledTransfer(seam, matching, intent,
                reconciliation.movedUnits(), authority);
    }

    private RuntimeResult commitReconciledTransfer(
            Seam seam,
            TemporaryStoragePlan.PendingTransfer matching,
            TransferIntent intent,
            long movedUnits,
            CheckpointAuthority authority) {
        StorageSettlementSnapshot snapshot = prepareReconciledTransfer(
                seam, matching, intent, movedUnits, authority);
        return snapshot == null ? rejectedSettlement()
                : RuntimeResult.degraded(TemporaryStoragePlan.ResultCode.REJECTED,
                TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
    }

    private StorageSettlementSnapshot prepareReconciledTransfer(
            Seam seam,
            TemporaryStoragePlan.PendingTransfer matching,
            TransferIntent intent,
            long movedUnits,
            CheckpointAuthority authority) {
        if (authority == null || (checkpointAuthority != null && checkpointAuthority != authority)) {
            return null;
        }
        if (checkpointAuthority == null) checkpointAuthority = authority;
        long remainingUnits = matching.units() - movedUnits;
        if (movedUnits < 1L || movedUnits > matching.units()) return null;
        long cumulativeMoved;
        try {
            cumulativeMoved = Math.addExact(matching.movedUnits(), movedUnits);
        } catch (ArithmeticException overflow) {
            return null;
        }
        if (cumulativeMoved > StorageItemArgs.MAX_COUNT) return null;
        SiteState site = sites.get(matching.siteId());
        if (site == null || site.identity == null || !site.identity.equals(container)) {
            return null;
        }
        ResourceReceipt durable = new ResourceReceipt(
                matching.outerReceiptId(), matching.attemptId(), matching.stepId(),
                matching.recoverySequence(),
                new ResourceReceipt.Transfer(
                        intent.demandId(), intent.exactKey(), movedUnits,
                        intent.fromCustodyProtocolId(), intent.toCustodyProtocolId()));
        TemporaryStoragePlan.SettledTransfer settled = new TemporaryStoragePlan.SettledTransfer(
                matching.operationId(), matching.siteId(), matching.partSequence(),
                matching.intentId(), matching.stepId(), matching.attemptId(),
                matching.outerReceiptId(), matching.recoverySequence(), matching.demandId(),
                 matching.direction(), matching.displayId(), matching.exactKey(),
                 movedUnits, cumulativeMoved, remainingUnits, container);
        TemporaryStoragePlan.PendingTransfer next = null;
        if (remainingUnits > 0L) {
            try {
                next = remainingIntent(seam, matching, movedUnits);
            } catch (RuntimeException invalidRemainder) {
                return null;
            }
        }
        CheckpointRevision revision = new CheckpointRevision(
                operationId, checkpointRevision, digest(matching));
        SettlementProposal settlement = new SettlementProposal(
                new TransferProposal(matching, revision), settled, durable, next);
        pendingSettlementProposal = settlement;
        return new StorageSettlementSnapshot(settlement);
    }

    /**
     * Retries only the already reconciled terminal append after a crash/fault.  It never creates,
     * enables, or re-runs a child, so a durable effect cannot be duplicated on resume.
     */
    public RuntimeResult retryPendingSettlement(Seam seam) {
        SettlementProposal retry = pendingSettlementProposal;
        if (retry == null || seam == null || checkpointAuthority == null
                || checkpointAuthority != seam.checkpointAuthority()
                || pendingStorageSettlementTicket == null) {
            return rejectedSettlement();
        }
        return acknowledgePreparedStorageSettlement(seam, pendingStorageSettlementTicket);
    }

    private RuntimeResult commitSettlement(SettlementProposal settlement) {
        TemporaryStoragePlan.SettledTransfer settled = settlement.settled();
        ResourceReceipt durable = settlement.receipt();
        TemporaryStoragePlan.PendingTransfer matching = settlement.proposal().pending();
        SiteState site = sites.get(matching.siteId());
        if (site == null || site.identity == null || !site.identity.equals(matching.container())) {
            return rejectedSettlement();
        }
        pendingSettlementProposal = null;
        pendingStorageSettlementTicket = null;
        settledTransfers.add(settled);
        settledTransfer = settled;
        settledReceipts.put(durable.receiptId(), durable);
        pendingTransfers.remove(matching);
        pendingChildren.remove(matching.attemptId());
        acknowledgedAttempts.remove(matching.attemptId());
        TemporaryStoragePlan.PendingTransfer next = settlement.next();
        if (next != null) {
            pendingTransfers.add(next);
            recoverySequence = Math.max(recoverySequence, next.recoverySequence());
            checkpointRevision++;
            return new RuntimeResult(
                    TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING,
                    null, null, settled, durable);
        }
        state = TemporaryStoragePlan.State.REGISTERED;
        site.state = TemporaryStoragePlan.State.REGISTERED;
        checkpointRevision++;
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED,
                TemporaryStoragePlan.DegradationToken.NONE,
                null, null, settled, durable);
    }

    private static RuntimeResult rejectedSettlement() {
        return RuntimeResult.degraded(
                TemporaryStoragePlan.ResultCode.REJECTED,
                TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
    }

    /** Returns the already-committed terminal receipt for an exact replay of one demand lineage. */
    private RuntimeResult replaySettledLineage(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer,
            TemporaryStoragePlan.ScanDirection direction) {
        TemporaryStoragePlan.SettledTransfer tail = null;
        for (TemporaryStoragePlan.SettledTransfer settled : settledTransfers) {
            if (settled.demandId().equals(demandId)) tail = settled;
        }
        if (tail == null) return null;
        ResourceReceipt receipt = settledReceipts.get(tail.outerReceiptId());
        if (!tail.operationId().equals(operationId)
                || activeSiteId == null
                || !tail.siteId().equals(activeSiteId)
                || tail.direction() != direction
                || !tail.displayId().equals(transfer.displayId())
                || !tail.exactKey().equals(transfer.exactKey())
                || !tail.container().equals(container)
                || tail.remainingUnits() != 0L
                || tail.cumulativeMovedUnits() != transfer.units()
                || state != TemporaryStoragePlan.State.REGISTERED
                || receipt == null) {
            return rejectedSettlement();
        }
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED,
                TemporaryStoragePlan.DegradationToken.NONE,
                null, null, tail, receipt);
    }

    private boolean verifyLiveIdentity(Seam seam, ResolvedContainer live) {
        try {
            return seam.verifyTransferIdentity(container, live);
        } catch (RuntimeException invalidIdentity) {
            return false;
        }
    }

    private int nextTransferPartSequence(UUID siteId, UUID demandId,
                                         TemporaryStoragePlan.ScanDirection direction,
                                         ResourceKey exactKey) {
        if (pendingTransfers.size() + settledTransfers.size()
                >= TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
            throw new IllegalStateException("temporary-storage transfer ledger bound exhausted");
        }
        for (TemporaryStoragePlan.SettledTransfer settled : settledTransfers) {
            if (settled.siteId().equals(siteId) && settled.demandId().equals(demandId)
                    && settled.direction() == direction && settled.exactKey().equals(exactKey)) {
                throw new IllegalStateException(
                        "existing transfer lineage can continue only from its persisted remainder");
            }
        }
        for (TemporaryStoragePlan.PendingTransfer pending : pendingTransfers) {
            if (pending.siteId().equals(siteId) && pending.demandId().equals(demandId)
                    && pending.direction() == direction && pending.exactKey().equals(exactKey)) {
                throw new IllegalStateException(
                        "existing transfer lineage can continue only from its persisted remainder");
            }
        }
        return 0;
    }

    private static boolean baselineMatches(TemporaryStoragePlan.PendingTransfer pending) {
        TemporaryStoragePlan.TransferBaseline baseline = pending.baseline();
        String expectedSource = pending.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? BOT_CUSTODY_PROTOCOL : pending.container().custodyProtocolId();
        String expectedDestination = pending.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? pending.container().custodyProtocolId() : BOT_CUSTODY_PROTOCOL;
        return baseline != null
                && expectedSource.equals(baseline.sourceCustodyProtocolId())
                && expectedDestination.equals(baseline.destinationCustodyProtocolId());
    }

    private static String transferStepId(
            UUID operationId,
            UUID siteId,
            UUID demandId,
            TemporaryStoragePlan.ScanDirection direction,
            ResourceKey exactKey,
            int partSequence) {
        return RecoveryIds.semanticId(
                "playerengine:temporary_storage_step",
                operationId.toString(), siteId.toString(), demandId.toString(),
                direction.name().toLowerCase(java.util.Locale.ROOT),
                exactKey.toString(), Integer.toString(partSequence)).toString();
    }

    private static UUID transferIntentId(
            UUID operationId,
            UUID siteId,
            UUID demandId,
            TemporaryStoragePlan.ScanDirection direction,
            ResourceKey exactKey,
            int partSequence) {
        return RecoveryIds.semanticId(
                "playerengine:temporary_storage_intent",
                operationId.toString(),
                transferStepId(operationId, siteId, demandId, direction, exactKey, partSequence),
                demandId.toString(), Integer.toString(partSequence), exactKey.toString());
    }

    private static UUID transferAttemptId(
            UUID operationId,
            UUID siteId,
            UUID demandId,
            TemporaryStoragePlan.ScanDirection direction,
            ResourceKey exactKey,
            int partSequence) {
        return RecoveryIds.semanticId(
                "playerengine:temporary_storage_attempt",
                operationId.toString(),
                transferStepId(operationId, siteId, demandId, direction, exactKey, partSequence),
                demandId.toString(), Integer.toString(partSequence), exactKey.toString());
    }

    private static UUID transferOuterReceiptId(
            UUID operationId,
            UUID siteId,
            UUID demandId,
            TemporaryStoragePlan.ScanDirection direction,
            ResourceKey exactKey,
            int partSequence) {
        return RecoveryIds.semanticId(
                "playerengine:temporary_storage_outer_receipt",
                operationId.toString(),
                transferStepId(operationId, siteId, demandId, direction, exactKey, partSequence),
                demandId.toString(), Integer.toString(partSequence), exactKey.toString());
    }

    private static String expectedFromCustody(TemporaryStoragePlan.SettledTransfer settled) {
        return settled.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? BOT_CUSTODY_PROTOCOL : settled.container().custodyProtocolId();
    }

    private static String expectedToCustody(TemporaryStoragePlan.SettledTransfer settled) {
        return settled.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? settled.container().custodyProtocolId() : BOT_CUSTODY_PROTOCOL;
    }

    /** Internal post-reconciliation transition: creates only the exact remaining intent. */
    private TemporaryStoragePlan.PendingTransfer remainingIntent(
            Seam seam,
            TemporaryStoragePlan.PendingTransfer matching,
            long movedUnits) {
        Objects.requireNonNull(matching, "matching");
        Objects.requireNonNull(seam, "seam");
        if (movedUnits < 1L || movedUnits >= matching.units()) {
            throw new IllegalArgumentException("remaining intent requires a strict partial movement");
        }
        int nextPart = Math.addExact(matching.partSequence(), 1);
        if (nextPart > TemporaryStoragePlan.MAX_PART_SEQUENCE) {
            throw new IllegalArgumentException("temporary-storage transfer part bound exhausted");
        }
        long remaining = matching.units() - movedUnits;
        CheckpointAuthority authority = seam.checkpointAuthority();
        if (authority == null) throw new IllegalArgumentException("transfer authority is unavailable");
        long nextSequence = authority.allocateRecoverySequence(
                matching.operationId(), matching.siteId(), nextPart,
                matching.demandId(), matching.direction());
        if (nextSequence < 1L) throw new IllegalArgumentException("transfer authority did not allocate sequence");
        TemporaryStoragePlan.TransferBaseline baseline = seam.captureTransferBaseline(
                matching.container(), matching.exactKey(), matching.displayId(),
                Math.toIntExact(remaining), matching.direction());
        if (baseline == null) throw new IllegalArgumentException("transfer baseline unavailable");
        String step = transferStepId(matching.operationId(), matching.siteId(), matching.demandId(),
                matching.direction(), matching.exactKey(), nextPart);
        UUID nextIntent = transferIntentId(matching.operationId(), matching.siteId(), matching.demandId(),
                matching.direction(), matching.exactKey(), nextPart);
        UUID nextAttempt = transferAttemptId(matching.operationId(), matching.siteId(), matching.demandId(),
                matching.direction(), matching.exactKey(), nextPart);
        UUID nextOuter = transferOuterReceiptId(matching.operationId(), matching.siteId(), matching.demandId(),
                matching.direction(), matching.exactKey(), nextPart);
        return new TemporaryStoragePlan.PendingTransfer(
                matching.operationId(), matching.siteId(), nextPart, nextIntent,
                step, nextAttempt, nextOuter, nextSequence,
                matching.demandId(), matching.direction(), matching.displayId(), matching.exactKey(),
                Math.toIntExact(remaining), matching.movedUnits() + movedUnits, baseline, matching.container());
    }

    /** Projection helper retained for package fixtures; production uses the live baseline overload. */
    static TemporaryStoragePlan.PendingTransfer remainingIntent(
            TemporaryStoragePlan.PendingTransfer matching,
            long movedUnits,
            long nextSequence) {
        Objects.requireNonNull(matching, "matching");
        if (movedUnits < 1L || movedUnits >= matching.units()) {
            throw new IllegalArgumentException("remaining intent requires a strict partial movement");
        }
        int nextPart = Math.addExact(matching.partSequence(), 1);
        if (nextPart > TemporaryStoragePlan.MAX_PART_SEQUENCE || nextSequence < 1L) {
            throw new IllegalArgumentException("temporary-storage transfer part/sequence bound exhausted");
        }
        UUID nextIntent = transferIntentId(matching.operationId(), matching.siteId(),
                matching.demandId(), matching.direction(), matching.exactKey(), nextPart);
        UUID nextAttempt = transferAttemptId(matching.operationId(), matching.siteId(),
                matching.demandId(), matching.direction(), matching.exactKey(), nextPart);
        UUID nextOuter = transferOuterReceiptId(matching.operationId(), matching.siteId(),
                matching.demandId(), matching.direction(), matching.exactKey(), nextPart);
        return new TemporaryStoragePlan.PendingTransfer(
                matching.operationId(), matching.siteId(), nextPart, nextIntent,
                transferStepId(matching.operationId(), matching.siteId(), matching.demandId(),
                        matching.direction(), matching.exactKey(), nextPart),
                nextAttempt, nextOuter, nextSequence,
                matching.demandId(), matching.direction(), matching.displayId(), matching.exactKey(),
                Math.toIntExact(matching.units() - movedUnits),
                matching.movedUnits() + movedUnits, matching.baseline(), matching.container());
    }

    static TemporaryStoragePlan.PendingTransfer remainingIntent(
            TemporaryStoragePlan.PendingTransfer matching,
            long movedUnits) {
        return remainingIntent(matching, movedUnits, matching.recoverySequence() + 1L);
    }

    private static String digest(TemporaryStoragePlan.PendingTransfer pending) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = pending.toString().getBytes(StandardCharsets.UTF_8);
            byte[] hash = digest.digest(bytes);
            StringBuilder result = new StringBuilder(hash.length * 2);
            for (byte value : hash) result.append(String.format("%02x", value & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /**
     * Classifies cleanup from a non-loading observation.  Every non-exact observation leaves the
     * registered waypoint as residue; only an exact, loaded, empty, safe identity can issue a
     * removal child.
     */
    public RuntimeResult requestRemoval(Seam seam) {
        if (container == null || seam == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        if (state != TemporaryStoragePlan.State.REGISTERED) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    pendingTransfers.isEmpty()
                            ? TemporaryStoragePlan.DegradationToken.INVALID_STATE
                            : TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
        }
        Inspection inspection;
        try {
            inspection = seam.inspect(container);
        } catch (RuntimeException ignored) {
            return markResidue(seam, TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
        }
        if (inspection == null) {
            return markResidue(seam, TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
        }
        TemporaryStoragePlan.DegradationToken reason = classifyRemovalFailure(inspection);
        if (reason != TemporaryStoragePlan.DegradationToken.NONE) {
            return markResidue(seam, reason);
        }
        RemovalChild child;
        try {
            child = seam.createRemovalChild(container);
        } catch (RuntimeException ignored) {
            child = null;
        }
        if (child == null || !container.equals(child.expected())) {
            return markResidue(seam, TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        state = TemporaryStoragePlan.State.REMOVAL_PENDING;
        SiteState site = activeSiteId == null ? null : sites.get(activeSiteId);
        if (site != null) site.state = TemporaryStoragePlan.State.REMOVAL_PENDING;
        pendingRemoval = child;
        degradation = TemporaryStoragePlan.DegradationToken.NONE;
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.REMOVAL_CHILD_READY,
                TemporaryStoragePlan.DegradationToken.NONE,
                null,
                child);
    }

    /** Called when the owner cannot durably fence a prepared removal before exposing break work. */
    RuntimeResult rejectPreparedRemoval(Seam seam) {
        return markResidue(seam, TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
    }

    /** Verifies the opaque settled-break proof without performing or acknowledging deletion. */
    boolean verifyRemovalProof(RemovalProof proof) {
        return state == TemporaryStoragePlan.State.REMOVAL_PENDING
                && proof != null
                && pendingRemoval != null
                && pendingRemoval.childId().equals(proof.breakReceiptId())
                && container.equals(proof.identity())
                && proof.identityPreserved()
                && proof.emptyVerified();
    }

    /** Keeps a retryable removal pending when a durable phase append or acknowledgement faults. */
    RuntimeResult removalPending(TemporaryStoragePlan.DegradationToken reason) {
        degradation = Objects.requireNonNull(reason, "removal pending reason");
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.REJECTED, degradation, null, pendingRemoval);
    }

    /** Completes deletion only after the exact delete observation has been durably acknowledged. */
    RuntimeResult completeRemovalAfterDeletionAck(RemovalDeleteObservation observation) {
        SiteState site = activeSiteId == null ? null : sites.get(activeSiteId);
        if (observation == null || site == null
                || !operationId.equals(observation.proposal().operationId())
                || !site.siteId.equals(observation.proposal().siteId())
                || !verifyRemovalProof(RemovalProof.fromSettledBreak(
                observation.proposal().child().childId(), observation.proposal().child().expected()))) {
            return removalPending(TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
        }
        state = TemporaryStoragePlan.State.DELETED;
        site.state = TemporaryStoragePlan.State.DELETED;
        site.removalSettled = true;
        site.waypointRegistered = false;
        pendingRemoval = null;
        degradation = observation.degradation();
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.DELETED,
                observation.degradation(), null, null);
    }

    /** Captures the exact state and pending receipt identities before a transient interruption. */
    public RuntimeResult interrupt() {
        if (state == TemporaryStoragePlan.State.INTERRUPTED
                || state == TemporaryStoragePlan.State.DELETED
                || state == TemporaryStoragePlan.State.RESIDUE) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INTERRUPTION_REJECTED);
        }
        interruptedState = state;
        state = TemporaryStoragePlan.State.INTERRUPTED;
        return RuntimeResult.plain(TemporaryStoragePlan.ResultCode.INTERRUPTED);
    }

    public RuntimeResult resume() {
        if (state != TemporaryStoragePlan.State.INTERRUPTED || interruptedState == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INTERRUPTION_REJECTED);
        }
        state = interruptedState;
        interruptedState = null;
        return RuntimeResult.plain(TemporaryStoragePlan.ResultCode.RESUMED);
    }

    /** Bounded Gson envelope suitable for the task's durable checkpoint. */
    public JsonObject toCheckpointJson() {
        validateCheckpointShape(this);
        JsonObject root = new JsonObject();
        root.addProperty("schema", TemporaryStoragePlan.CHECKPOINT_SCHEMA);
        root.addProperty("operationId", operationId.toString());
        if (selectedDimensionId != null) root.addProperty("selectedDimension", selectedDimensionId);
        root.add("selected", positionJson(selectedPosition).get("pos"));
        root.addProperty("deadlineEpochMs", deadlineEpochMs);
        root.addProperty("state", state.name());
        if (interruptedState != null) root.addProperty("interruptedState", interruptedState.name());
        root.addProperty("degradation", degradation.name());
        if (container != null) root.add("container", containerJson(container));
        if (pendingRemoval != null) root.addProperty("removalChildId", pendingRemoval.childId().toString());
        JsonArray pending = new JsonArray();
        for (TemporaryStoragePlan.PendingTransfer transfer : pendingTransfers) {
            pending.add(pendingJson(transfer));
        }
        root.add("pending", pending);
        if (settledTransfer != null) {
            root.add("settled", settledJson(
                    settledTransfer, settledReceipts.get(settledTransfer.outerReceiptId())));
        }
        JsonArray settlements = new JsonArray();
        for (TemporaryStoragePlan.SettledTransfer transfer : settledTransfers) {
            settlements.add(settledJson(transfer, settledReceipts.get(transfer.outerReceiptId())));
        }
        root.add("settlements", settlements);
        if (pendingSettlementProposal != null) {
            root.add("pendingSettlement", settlementProposalJson(pendingSettlementProposal));
        }
        JsonArray acknowledged = new JsonArray();
        acknowledgedAttempts.stream().sorted().forEach(value -> acknowledged.add(value.toString()));
        root.add("acknowledgedAttempts", acknowledged);
        root.addProperty("checkpointRevision", checkpointRevision);
        root.addProperty("recoverySequence", recoverySequence);
        JsonArray siteJson = new JsonArray();
        for (SiteState site : sites.values()) {
            JsonObject value = new JsonObject();
            value.addProperty("siteId", site.siteId.toString());
            value.add("canonical", positionJson(site.canonical).get("pos"));
            if (site.secondary != null) value.add("secondary", positionJson(site.secondary).get("pos"));
            value.addProperty("state", site.state.name());
            value.addProperty("waypointRegistered", site.waypointRegistered);
            value.addProperty("removalSettled", site.removalSettled);
            value.addProperty("residue", site.residue.name());
            if (site.identity != null) value.add("identity", containerJson(site.identity));
            siteJson.add(value);
        }
        root.add("sites", siteJson);
        ensureCheckpointSize(root);
        return root;
    }

    /** Legacy entry point intentionally cannot establish the server-owned deadline/authority. */
    public static TemporaryStorageRuntime fromCheckpointJson(JsonElement element) {
        throw new IllegalArgumentException("temporary-storage checkpoint authority is required");
    }

    /** Restores only authority-authenticated, bounded fields and the original deadline. */
    public static TemporaryStorageRuntime fromCheckpointJson(
            JsonElement element,
            long authoritativeDeadlineEpochMs,
            CheckpointAuthority authority) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("temporary-storage checkpoint must be an object");
        }
        if (authoritativeDeadlineEpochMs < 0L || authority == null) {
            throw new IllegalArgumentException("temporary-storage checkpoint authority is invalid");
        }
        JsonObject root = element.getAsJsonObject();
        ensureCheckpointSize(root);
        requireString(root, "schema", TemporaryStoragePlan.MAX_TOKEN_CHARS);
        if (!TemporaryStoragePlan.CHECKPOINT_SCHEMA.equals(root.get("schema").getAsString())) {
            throw new IllegalArgumentException("unsupported temporary-storage checkpoint schema");
        }
        UUID operationId = parseUuid(root, "operationId");
        BlockPos selected = parsePosition(root.get("selected"));
        JsonElement deadlineElement = root.get("deadlineEpochMs");
        if (deadlineElement == null || !deadlineElement.isJsonPrimitive()
                || !deadlineElement.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("missing or invalid deadlineEpochMs");
        }
        long deadline = deadlineElement.getAsLong();
        if (deadline < 0L || deadline != authoritativeDeadlineEpochMs) {
            throw new IllegalArgumentException("checkpoint deadline does not match authority");
        }
        String selectedDimension = root.has("selectedDimension")
                ? requireString(root, "selectedDimension", RecoverySchema.MAX_NAMESPACED_ID_CHARS)
                : null;
        TemporaryStorageRuntime runtime = start(
                operationId, selectedDimension, selected, deadline);
        runtime.checkpointAuthority = authority;
        runtime.checkpointRevision = requireLong(root, "checkpointRevision");
        runtime.recoverySequence = requireLong(root, "recoverySequence");
        if (runtime.checkpointRevision < 0L || runtime.recoverySequence < 0L) {
            throw new IllegalArgumentException("checkpoint revision is out of bounds");
        }
        runtime.state = parseEnum(root, "state", TemporaryStoragePlan.State.class);
        if (root.has("interruptedState")) {
            runtime.interruptedState = parseEnum(root, "interruptedState", TemporaryStoragePlan.State.class);
            if (runtime.state != TemporaryStoragePlan.State.INTERRUPTED) {
                throw new IllegalArgumentException("interruptedState without INTERRUPTED state");
            }
        }
        runtime.degradation = parseEnum(
                root, "degradation", TemporaryStoragePlan.DegradationToken.class);
        if (root.has("container")) runtime.container = parseContainer(root.get("container"));
        JsonElement sitesElement = root.get("sites");
        if (sitesElement == null || !sitesElement.isJsonArray()
                || sitesElement.getAsJsonArray().size() < 1
                || sitesElement.getAsJsonArray().size() > 2) {
            throw new IllegalArgumentException("site lifecycle map is out of bounds");
        }
        {
            runtime.sites.clear();
            Set<UUID> restoredSiteIds = new HashSet<>();
            Set<BlockPos> restoredSitePositions = new HashSet<>();
            for (JsonElement value : sitesElement.getAsJsonArray()) {
                if (value == null || !value.isJsonObject()) throw new IllegalArgumentException("invalid site lifecycle");
                JsonObject object = value.getAsJsonObject();
                UUID siteId = parseUuid(object, "siteId");
                BlockPos canonical = parsePosition(object.get("canonical"));
                BlockPos secondary = object.has("secondary")
                        ? parsePosition(object.get("secondary")) : null;
                if (!restoredSiteIds.add(siteId)
                        || !restoredSitePositions.add(canonical)
                        || (secondary != null && !restoredSitePositions.add(secondary))) {
                    throw new IllegalArgumentException("duplicate site lifecycle identity");
                }
                SiteState site = new SiteState(siteId, canonical, secondary);
                site.state = parseEnum(object, "state", TemporaryStoragePlan.State.class);
                site.waypointRegistered = requireBoolean(object, "waypointRegistered");
                site.removalSettled = requireBoolean(object, "removalSettled");
                site.residue = parseEnum(object, "residue", TemporaryStoragePlan.DegradationToken.class);
                if (object.has("identity")) {
                    site.identity = parseContainer(object.get("identity"));
                    if (!site.identity.canonicalPos().equals(canonical)
                            || !Objects.equals(site.identity.secondaryPos(), secondary)
                            || (selectedDimension != null
                            && !selectedDimension.equals(site.identity.dimensionId()))) {
                        throw new IllegalArgumentException("site lifecycle custody identity drifted");
                    }
                }
                runtime.sites.put(siteId, site);
            }
            runtime.activeSiteId = runtime.sites.keySet().iterator().next();
        }
        if (runtime.container != null) {
            SiteState matchingSite = runtime.sites.values().stream()
                    .filter(site -> site.canonical.equals(runtime.container.canonicalPos()))
                    .findFirst().orElse(null);
            if (matchingSite == null) {
                throw new IllegalArgumentException("checkpoint container is outside site lifecycle map");
            }
            if (!Objects.equals(matchingSite.secondary, runtime.container.secondaryPos())
                    || (selectedDimension != null
                    && !selectedDimension.equals(runtime.container.dimensionId()))) {
                throw new IllegalArgumentException("checkpoint container identity drifted");
            }
            if (matchingSite.identity != null && !matchingSite.identity.equals(runtime.container)) {
                throw new IllegalArgumentException("checkpoint container identity was replaced");
            }
            matchingSite.identity = runtime.container;
            runtime.activeSiteId = matchingSite.siteId;
        }
        if (root.has("removalChildId")) {
            if (runtime.container == null) throw new IllegalArgumentException("removal child without container");
            runtime.pendingRemoval = new RemovalChild(
                    parseUuid(root, "removalChildId"), runtime.container);
        }
        JsonElement pendingElement = root.get("pending");
        if (pendingElement == null || !pendingElement.isJsonArray()
                || pendingElement.getAsJsonArray().size() > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
            throw new IllegalArgumentException("pending transfer array out of bounds");
        }
        Set<UUID> ids = new HashSet<>();
        Set<UUID> pendingIntents = new HashSet<>();
        Set<UUID> pendingOuters = new HashSet<>();
        for (JsonElement item : pendingElement.getAsJsonArray()) {
            TemporaryStoragePlan.PendingTransfer pending = parsePending(item);
            if (!ids.add(pending.receiptId())
                    || !pendingIntents.add(pending.intentId())
                    || !pendingOuters.add(pending.outerReceiptId())
                    || runtime.pendingTransfers.contains(pending)) {
                throw new IllegalArgumentException("duplicate pending transfer receipt");
            }
            if (!pending.operationId().equals(operationId)
                    || !authority.restoreProposal(new TransferProposal(
                    pending, new CheckpointRevision(
                            operationId, Math.max(1L, runtime.checkpointRevision), digest(pending))))) {
                throw new IllegalArgumentException("pending transfer is not journal-authenticated");
            }
            runtime.pendingTransfers.add(pending);
        }
        JsonElement settlementsElement = root.get("settlements");
        if (settlementsElement == null && root.has("settled")) {
            JsonArray compatibility = new JsonArray();
            compatibility.add(root.get("settled"));
            settlementsElement = compatibility;
        }
        if (settlementsElement == null) {
            throw new IllegalArgumentException("settlement ledger is missing");
        }
        {
            if (!settlementsElement.isJsonArray()
                    || settlementsElement.getAsJsonArray().size() > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
                throw new IllegalArgumentException("settlement ledger is out of bounds");
            }
            Set<UUID> settlementIds = new HashSet<>();
            Set<UUID> settlementAttempts = new HashSet<>();
            Set<UUID> settlementIntents = new HashSet<>();
            for (JsonElement item : settlementsElement.getAsJsonArray()) {
                TemporaryStoragePlan.SettledTransfer settled = parseSettled(item);
                if (!settlementIds.add(settled.outerReceiptId())
                        || !settlementAttempts.add(settled.attemptId())
                        || !settlementIntents.add(settled.intentId())) {
                    throw new IllegalArgumentException("duplicate settled outer receipt");
                }
                JsonObject row = item.getAsJsonObject();
                ResourceReceipt receipt = parseReceipt(row.get("receipt"));
                if (!receipt.receiptId().equals(settled.outerReceiptId())
                        || !receipt.attemptId().equals(settled.attemptId())
                        || receipt.sequence() != settled.recoverySequence()
                        || !authority.restoreSettledTransfer(settled, receipt)) {
                    throw new IllegalArgumentException("settlement is not journal-authenticated");
                }
                runtime.settledTransfers.add(settled);
                runtime.settledReceipts.put(settled.outerReceiptId(), receipt);
                runtime.settledTransfer = settled;
            }
        }
        JsonElement pendingSettlement = root.get("pendingSettlement");
        if (pendingSettlement != null) {
            runtime.pendingSettlementProposal = parseSettlementProposal(
                    pendingSettlement, runtime);
            if (!authority.restoreSettlement(runtime.pendingSettlementProposal)) {
                throw new IllegalArgumentException("pending settlement is not journal-authenticated");
            }
        }
        JsonElement acknowledged = root.get("acknowledgedAttempts");
        if (acknowledged != null) {
            if (!acknowledged.isJsonArray()
                    || acknowledged.getAsJsonArray().size() > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
                throw new IllegalArgumentException("acknowledgement ledger is out of bounds");
            }
            for (JsonElement value : acknowledged.getAsJsonArray()) {
                if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("invalid transfer acknowledgement");
                }
                UUID attempt;
                try {
                    attempt = UUID.fromString(value.getAsString());
                } catch (IllegalArgumentException invalid) {
                    throw new IllegalArgumentException("invalid transfer acknowledgement", invalid);
                }
                TemporaryStoragePlan.PendingTransfer pending = runtime.pendingTransfers.stream()
                        .filter(item -> item.attemptId().equals(attempt)).findFirst().orElse(null);
                if (pending == null) throw new IllegalArgumentException("acknowledgement lacks pending intent");
                TransferProposal proposal = new TransferProposal(
                        pending, new CheckpointRevision(
                                operationId, Math.max(1L, runtime.checkpointRevision), digest(pending)));
                if (!authority.restoreAcknowledgement(proposal)) {
                    throw new IllegalArgumentException("acknowledgement is not journal-authenticated");
                }
                if (!runtime.acknowledgedAttempts.add(attempt)) {
                    throw new IllegalArgumentException("duplicate transfer acknowledgement");
                }
            }
        }
        validateCheckpointShape(runtime);
        ensureCheckpointSize(runtime.toCheckpointJson());
        return runtime;
    }

    private static void validateCheckpointShape(TemporaryStorageRuntime runtime) {
        TemporaryStoragePlan.State effective = runtime.state == TemporaryStoragePlan.State.INTERRUPTED
                ? runtime.interruptedState : runtime.state;
        if (runtime.state == TemporaryStoragePlan.State.INTERRUPTED
                && (effective == null || effective == TemporaryStoragePlan.State.INTERRUPTED
                || effective == TemporaryStoragePlan.State.DELETED
                || effective == TemporaryStoragePlan.State.RESIDUE)) {
            throw new IllegalArgumentException("interrupted checkpoint lacks a resumable state");
        }
        if (runtime.state != TemporaryStoragePlan.State.INTERRUPTED
                && runtime.interruptedState != null) {
            throw new IllegalArgumentException("interruptedState without INTERRUPTED state");
        }
        if (effective == null) throw new IllegalArgumentException("checkpoint state is missing");
        if (runtime.sites.isEmpty() || runtime.sites.size() > 2) {
            throw new IllegalArgumentException("site lifecycle map is out of bounds");
        }
        Set<UUID> siteIds = new HashSet<>();
        Set<BlockPos> sitePositions = new HashSet<>();
        for (SiteState site : runtime.sites.values()) {
            if (!siteIds.add(site.siteId) || !sitePositions.add(site.canonical)
                    || (site.secondary != null && !sitePositions.add(site.secondary))) {
                throw new IllegalArgumentException("site lifecycle identity is duplicated");
            }
            if (site.identity != null && !runtime.siteIdentityMatches(site, site.identity)) {
                throw new IllegalArgumentException("site lifecycle custody identity drifted");
            }
            if (site.waypointRegistered && site.identity == null) {
                throw new IllegalArgumentException("registered site lacks frozen custody identity");
            }
            if (site.state == TemporaryStoragePlan.State.DELETED
                    && (!site.removalSettled || site.waypointRegistered)) {
                throw new IllegalArgumentException("deleted site lacks settled removal evidence");
            }
        }
        boolean hasContainer = runtime.container != null;
        boolean hasRemoval = runtime.pendingRemoval != null;
        int pending = runtime.pendingTransfers.size();
        if (pending > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
            throw new IllegalArgumentException("pending transfer ledger exceeds bound");
        }
        if (runtime.settledTransfers.size() > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
            throw new IllegalArgumentException("settled transfer ledger exceeds bound");
        }
        if (runtime.pendingTransfers.size() + runtime.settledTransfers.size()
                > TemporaryStoragePlan.MAX_TRANSFER_ENTRIES) {
            throw new IllegalArgumentException("combined transfer ledger exceeds bound");
        }
        long largestRecoverySequence = 0L;
        for (TemporaryStoragePlan.PendingTransfer value : runtime.pendingTransfers) {
            SiteState transferSite = runtime.sites.get(value.siteId());
            if (!value.operationId().equals(runtime.operationId)
                    || !hasContainer || transferSite == null || transferSite.identity == null
                    || !value.container().equals(transferSite.identity)
                    || !value.container().equals(runtime.container)
                    || !baselineMatches(value)) {
                throw new IllegalArgumentException("pending transfer is outside live custody state");
            }
            largestRecoverySequence = Math.max(largestRecoverySequence, value.recoverySequence());
        }
        for (TemporaryStoragePlan.SettledTransfer value : runtime.settledTransfers) {
            SiteState transferSite = runtime.sites.get(value.siteId());
            if (!value.operationId().equals(runtime.operationId)
                    || transferSite == null || transferSite.identity == null
                    || !value.container().equals(transferSite.identity)
                    || !runtime.settledReceipts.containsKey(value.outerReceiptId())) {
                throw new IllegalArgumentException("settled receipt is outside live custody state");
            }
            largestRecoverySequence = Math.max(largestRecoverySequence, value.recoverySequence());
        }
        if (runtime.recoverySequence < largestRecoverySequence
                || (!runtime.pendingTransfers.isEmpty() && runtime.checkpointRevision < 1L)) {
            throw new IllegalArgumentException("checkpoint recovery/revision fence regressed");
        }
        if (runtime.pendingSettlementProposal != null) {
            SettlementProposal proposal = runtime.pendingSettlementProposal;
            TemporaryStoragePlan.PendingTransfer pendingProposal = proposal.proposal().pending();
            if (!runtime.pendingTransfers.contains(pendingProposal)
                    || !pendingProposal.container().equals(runtime.container)
                    || !proposal.settled().container().equals(runtime.container)
                    || !proposal.receipt().receiptId().equals(proposal.settled().outerReceiptId())
                    || !proposal.receipt().attemptId().equals(proposal.settled().attemptId())
                    || proposal.receipt().sequence() != proposal.settled().recoverySequence()
                    || proposal.settled().movedUnits() + proposal.settled().remainingUnits()
                    != pendingProposal.units()
                    || proposal.settled().cumulativeMovedUnits()
                    != pendingProposal.movedUnits() + proposal.settled().movedUnits()) {
                throw new IllegalArgumentException("pending settlement is outside live custody state");
            }
            StorageSettlementTicket ticket = runtime.pendingStorageSettlementTicket;
            if (ticket != null
                    && (!ticket.operationId().equals(runtime.operationId)
                    || !ticket.siteId().equals(proposal.settled().siteId())
                    || !ticket.demandId().equals(proposal.settled().demandId())
                    || ticket.partSequence() != proposal.settled().partSequence()
                    || !ticket.outerReceiptId().equals(proposal.settled().outerReceiptId()))) {
                throw new IllegalArgumentException("storage snapshot ticket disagrees with settlement");
            }
        } else if (runtime.pendingStorageSettlementTicket != null) {
            throw new IllegalArgumentException("storage snapshot ticket lacks pending settlement");
        }
        if (runtime.settledTransfer != null) {
            if (runtime.settledTransfers.isEmpty()
                    || runtime.settledTransfers.get(runtime.settledTransfers.size() - 1)
                    != runtime.settledTransfer) {
                throw new IllegalArgumentException("settled transfer tail is not append-only");
            }
            if (runtime.settledTransfer.remainingUnits() > 0L) {
                if (pending != 1) {
                    throw new IllegalArgumentException("partial settled receipt lacks remaining intent");
                }
                TemporaryStoragePlan.PendingTransfer remaining = runtime.pendingTransfers.get(0);
                if (!remaining.operationId().equals(runtime.settledTransfer.operationId())
                        || !remaining.siteId().equals(runtime.settledTransfer.siteId())
                        || remaining.partSequence() != runtime.settledTransfer.partSequence() + 1
                        || !remaining.demandId().equals(runtime.settledTransfer.demandId())
                        || remaining.direction() != runtime.settledTransfer.direction()
                        || !remaining.displayId().equals(runtime.settledTransfer.displayId())
                        || !remaining.exactKey().equals(runtime.settledTransfer.exactKey())
                        || !remaining.container().equals(runtime.settledTransfer.container())
                        || remaining.units() != runtime.settledTransfer.remainingUnits()
                        || remaining.movedUnits() != runtime.settledTransfer.cumulativeMovedUnits()
                        || !baselineMatches(remaining)
                        || remaining.intentId().equals(runtime.settledTransfer.intentId())
                        || remaining.outerReceiptId().equals(runtime.settledTransfer.outerReceiptId())) {
                    throw new IllegalArgumentException("partial settled receipt disagrees with remainder intent");
                }
            }
        }
        switch (effective) {
            case PLACEMENT_PENDING -> {
                if (hasContainer || hasRemoval || pending != 0) {
                    throw new IllegalArgumentException("placement-pending checkpoint has live residue");
                }
            }
            case REGISTRATION_PENDING, REGISTERED -> {
                if (!hasContainer || hasRemoval || pending != 0) {
                    throw new IllegalArgumentException("registered checkpoint shape is invalid");
                }
            }
            case TRANSFERRING -> {
                if (!hasContainer || hasRemoval || pending != 1) {
                    throw new IllegalArgumentException("transferring checkpoint requires one pending intent");
                }
            }
            case REMOVAL_PENDING -> {
                if (!hasContainer || !hasRemoval || pending != 0) {
                    throw new IllegalArgumentException("removal-pending checkpoint shape is invalid");
                }
            }
            case RESIDUE, DELETED -> {
                if (!hasContainer || hasRemoval || pending != 0) {
                    throw new IllegalArgumentException("terminal checkpoint shape is invalid");
                }
            }
            case INTERRUPTED -> throw new IllegalArgumentException("nested interrupted state");
        }
        if (runtime.state == TemporaryStoragePlan.State.REMOVAL_PENDING
                && runtime.pendingRemoval == null) {
            throw new IllegalArgumentException("removal-pending checkpoint lacks break child");
        }
    }

    private RuntimeResult createTransferChild(
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer,
            TemporaryStoragePlan.ScanDirection direction) {
        return createTransferChild(null, demandId, transfer, direction);
    }

    private RuntimeResult createTransferChild(
            Seam seam,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer,
            TemporaryStoragePlan.ScanDirection direction) {
        if (container == null || transfer == null || demandId == null
                || (state != TemporaryStoragePlan.State.REGISTERED
                && state != TemporaryStoragePlan.State.TRANSFERRING)) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        if (seam == null || seam.checkpointAuthority() == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        try {
            if (pendingTransfers.isEmpty()) {
                RuntimeResult replay = replaySettledLineage(demandId, transfer, direction);
                if (replay != null) return replay;
            }
            if (!pendingTransfers.isEmpty()) {
                if (pendingTransfers.size() != 1) {
                    return RuntimeResult.degraded(
                            TemporaryStoragePlan.ResultCode.REJECTED,
                            TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
                }
                TemporaryStoragePlan.PendingTransfer existing = pendingTransfers.get(0);
                if (!existing.demandId().equals(demandId)
                        || existing.direction() != direction
                        || !existing.exactKey().equals(transfer.exactKey())
                        || !existing.displayId().equals(transfer.displayId())
                        || existing.units() != transfer.units()
                        || !existing.container().equals(container)) {
                    return RuntimeResult.degraded(
                            TemporaryStoragePlan.ResultCode.REJECTED,
                            TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
                }
                return transferChild(
                        seam, existing.attemptId(), demandId, transfer, direction, existing);
            }
            return transferChild(
                    seam, null, demandId, transfer, direction, null);
        } catch (RuntimeException ignored) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
    }

    private RuntimeResult transferChild(
            Seam seam,
            UUID attemptId,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer transfer,
            TemporaryStoragePlan.ScanDirection direction,
            TemporaryStoragePlan.PendingTransfer existingPending) {
        if (seam == null || transfer == null || container == null || activeSiteId == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE);
        }
        SiteState activeSite = sites.get(activeSiteId);
        if (activeSite == null || activeSite.identity == null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
        }
        String from = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? BOT_CUSTODY_PROTOCOL : container.custodyProtocolId();
        String to = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? container.custodyProtocolId() : BOT_CUSTODY_PROTOCOL;
        ScanReportFormatter.TransferDirection taskDirection =
                direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                        ? ScanReportFormatter.TransferDirection.DEPOSIT
                        : ScanReportFormatter.TransferDirection.WITHDRAW;
        ItemStack frozenTemplate = transfer.template().copyWithCount(1);
        MinecraftResourceKeyAdapter keyAdapter = new MinecraftResourceKeyAdapter();
        BoundedContainerTransferTask.ExactStackMatcher matcher = candidate -> {
            if (candidate == null || candidate.isEmpty()
                    || !ItemStack.matches(candidate.copyWithCount(1), frozenTemplate)) {
                return false;
            }
            try {
                return keyAdapter.key(candidate).equals(transfer.exactKey());
            } catch (RuntimeException unsupportedIdentity) {
                return false;
            }
        };
        BoundedContainerTransferTask.IdentityVerifier identityVerifier = (level, target, live) ->
                seam != null && seam.verifyTransferIdentity(container, live);
        BoundedContainerTransferTask.StrictTransferSpec strict =
                new BoundedContainerTransferTask.StrictTransferSpec(
                        transfer.item(), transfer.displayId(), transfer.units(), frozenTemplate,
                        transfer.exactKey(), matcher, identityVerifier);
        BoundedContainerTransferTask task = new BoundedContainerTransferTask(
                taskDirection,
                container.canonicalPos(),
                List.of(new StorageItemArgs.ItemQuery(
                        transfer.item(), transfer.displayId(), transfer.units())),
                strict);
        TemporaryStoragePlan.PendingTransfer pending = existingPending;
        if (existingPending != null) {
            if ((attemptId != null && !existingPending.attemptId().equals(attemptId))
                    || !existingPending.demandId().equals(demandId)
                    || existingPending.direction() != direction
                    || !existingPending.displayId().equals(transfer.displayId())
                    || !existingPending.exactKey().equals(transfer.exactKey())
                    || existingPending.units() != transfer.units()
                    || !existingPending.container().equals(container)) {
                return RuntimeResult.degraded(
                        TemporaryStoragePlan.ResultCode.REJECTED,
                        TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
            }
            TransferChild existingChild = pendingChildren.get(existingPending.attemptId());
            if (existingChild != null) {
                return new RuntimeResult(
                        TemporaryStoragePlan.ResultCode.TRANSFER_CHILD_CREATED,
                        TemporaryStoragePlan.DegradationToken.NONE,
                        existingChild, null);
            }
        } else {
            SiteState site = sites.get(activeSiteId);
            int partSequence = nextTransferPartSequence(
                    site.siteId, demandId, direction, transfer.exactKey());
            CheckpointAuthority authority = seam.checkpointAuthority();
            long sequence = authority.allocateRecoverySequence(
                    operationId, site.siteId, partSequence, demandId, direction);
            if (sequence < 1L) throw new IllegalStateException("transfer authority did not allocate sequence");
            UUID newIntentId = transferIntentId(
                    operationId, site.siteId, demandId, direction, transfer.exactKey(), partSequence);
            UUID newAttemptId = transferAttemptId(
                    operationId, site.siteId, demandId, direction, transfer.exactKey(), partSequence);
            UUID newOuterReceiptId = transferOuterReceiptId(
                    operationId, site.siteId, demandId, direction, transfer.exactKey(), partSequence);
            String newStepId = transferStepId(
                    operationId, site.siteId, demandId, direction, transfer.exactKey(), partSequence);
            TemporaryStoragePlan.TransferBaseline baseline = seam.captureTransferBaseline(
                    container, transfer.exactKey(), transfer.displayId(), transfer.units(), direction);
            if (baseline == null) throw new IllegalStateException("transfer baseline unavailable");
            pending = new TemporaryStoragePlan.PendingTransfer(
                    operationId, site.siteId, partSequence, newIntentId, newStepId, newAttemptId,
                    newOuterReceiptId, sequence, demandId, direction,
                    transfer.displayId(), transfer.exactKey(), transfer.units(), 0L, baseline, container);
            CheckpointRevision revision = new CheckpointRevision(
                    operationId, ++checkpointRevision, digest(pending));
            TransferProposal proposal = new TransferProposal(pending, revision);
            if (checkpointAuthority != null && checkpointAuthority != authority) {
                return RuntimeResult.degraded(
                        TemporaryStoragePlan.ResultCode.REJECTED,
                        TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
            }
            checkpointAuthority = authority;
            if (!authority.persistProposal(proposal)) {
                return RuntimeResult.degraded(
                        TemporaryStoragePlan.ResultCode.REJECTED,
                        TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
            }
            pendingTransfers.add(pending);
            recoverySequence = Math.max(recoverySequence, pending.recoverySequence());
        }
        TransferIntent intent = new TransferIntent(
                pending.operationId(), pending.siteId(), pending.partSequence(), pending.intentId(),
                pending.stepId(), pending.attemptId(), pending.outerReceiptId(),
                pending.recoverySequence(), pending.demandId(), pending.direction(),
                pending.displayId(), pending.exactKey(), pending.units(), from, to, container);
        TransferChild child = new TransferChild(task, intent, transfer);
        pendingChildren.put(pending.attemptId(), child);
        state = TemporaryStoragePlan.State.TRANSFERRING;
        activeSite.state = TemporaryStoragePlan.State.TRANSFERRING;
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.TRANSFER_CHILD_CREATED,
                TemporaryStoragePlan.DegradationToken.NONE,
                child,
                null);
    }

    /** Acknowledges the exact persisted proposal and enables one mapped bounded child. */
    public RuntimeResult enableTransferChild(Seam seam, TransferChild child) {
        if (seam == null || child == null || container == null
                || state != TemporaryStoragePlan.State.TRANSFERRING) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        TemporaryStoragePlan.PendingTransfer pending = pendingTransfers.stream()
                .filter(value -> value.attemptId().equals(child.intent().receiptId()))
                .findFirst().orElse(null);
        if (pending == null || !pendingChildren.containsKey(pending.attemptId())
                || !pendingChildren.get(pending.attemptId()).equals(child)
                || !pending.operationId().equals(child.intent().operationId())
                || !pending.siteId().equals(child.intent().siteId())
                || pending.partSequence() != child.intent().partSequence()
                || !pending.intentId().equals(child.intent().intentId())
                || !pending.stepId().equals(child.intent().stepId())
                || !pending.outerReceiptId().equals(child.intent().outerReceiptId())
                || pending.recoverySequence() != child.intent().recoverySequence()
                || !pending.container().equals(child.intent().container())) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        if (pendingSettlementProposal != null) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
        }
        CheckpointAuthority authority = seam.checkpointAuthority();
        if (authority == null || (checkpointAuthority != null && checkpointAuthority != authority)) {
            return RuntimeResult.degraded(
                    TemporaryStoragePlan.ResultCode.REJECTED,
                    TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
        }
        checkpointAuthority = authority;
        if (!acknowledgedAttempts.contains(pending.attemptId())) {
            TransferProposal proposal = new TransferProposal(
                    pending,
                    new CheckpointRevision(operationId, checkpointRevision, digest(pending)));
            if (!authority.acknowledge(proposal)) {
                return RuntimeResult.degraded(
                        TemporaryStoragePlan.ResultCode.REJECTED,
                        TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
            }
            acknowledgedAttempts.add(pending.attemptId());
        }
        return new RuntimeResult(
                TemporaryStoragePlan.ResultCode.TRANSFER_CHILD_CREATED,
                TemporaryStoragePlan.DegradationToken.NONE,
                child, null);
    }

    private TemporaryStoragePlan.DegradationToken classifyRemovalFailure(Inspection inspection) {
        return switch (inspection.code()) {
            case LOADED_EXACT -> {
                if (!container.equals(inspection.liveIdentity())) yield TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED;
                if (!inspection.empty()) yield TemporaryStoragePlan.DegradationToken.CONTAINER_NONEMPTY;
                if (!inspection.removalSafe()) yield TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL;
                yield TemporaryStoragePlan.DegradationToken.NONE;
            }
            case WAITING_CONTEXT -> TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT;
            case STOLEN -> TemporaryStoragePlan.DegradationToken.CONTAINER_STOLEN;
            case REPLACED -> TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED;
            case NONEMPTY -> TemporaryStoragePlan.DegradationToken.CONTAINER_NONEMPTY;
            case UNSAFE_REMOVAL -> TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL;
        };
    }

    private RuntimeResult markResidue(
            Seam seam,
            TemporaryStoragePlan.DegradationToken reason) {
        state = TemporaryStoragePlan.State.RESIDUE;
        SiteState site = activeSiteId == null ? null : sites.get(activeSiteId);
        if (site != null) {
            site.state = TemporaryStoragePlan.State.RESIDUE;
            site.residue = reason;
        }
        pendingRemoval = null;
        pendingSettlementProposal = null;
        pendingStorageSettlementTicket = null;
        degradation = reason;
        if (seam != null && container != null) {
            try {
                seam.retainResidue(container, reason);
            } catch (RuntimeException ignored) {
                // State remains residue even if the owner's best-effort notification faults.
            }
        }
        return RuntimeResult.degraded(TemporaryStoragePlan.ResultCode.RESIDUE, reason);
    }

    private static JsonObject positionJson(BlockPos position) {
        JsonArray array = new JsonArray();
        array.add(position.getX());
        array.add(position.getY());
        array.add(position.getZ());
        JsonObject object = new JsonObject();
        object.add("pos", array);
        return object;
    }

    private static JsonObject containerJson(TemporaryStoragePlan.ContainerIdentity identity) {
        JsonObject object = new JsonObject();
        object.addProperty("dimension", identity.dimensionId());
        object.add("canonical", positionJson(identity.canonicalPos()).get("pos"));
        if (identity.secondaryPos() != null) {
            object.add("secondary", positionJson(identity.secondaryPos()).get("pos"));
        }
        object.addProperty("kind", identity.kindToken());
        object.addProperty("custody", identity.custodyProtocolId());
        object.addProperty("custodyToken", identity.custodyIdentityToken());
        JsonObject waypoint = new JsonObject();
        waypoint.addProperty("id", identity.waypoint().id());
        waypoint.addProperty("revision", identity.waypoint().revision());
        waypoint.addProperty("fingerprint", identity.waypoint().semanticFingerprint());
        object.add("waypoint", waypoint);
        return object;
    }

    private static JsonObject pendingJson(TemporaryStoragePlan.PendingTransfer pending) {
        JsonObject object = new JsonObject();
        object.addProperty("operationId", pending.operationId().toString());
        object.addProperty("siteId", pending.siteId().toString());
        object.addProperty("partSequence", pending.partSequence());
        object.addProperty("intentId", pending.intentId().toString());
        object.addProperty("stepId", pending.stepId());
        object.addProperty("attemptId", pending.attemptId().toString());
        object.addProperty("outerReceiptId", pending.outerReceiptId().toString());
        object.addProperty("recoverySequence", pending.recoverySequence());
        object.addProperty("demandId", pending.demandId().toString());
        object.addProperty("direction", pending.direction().name());
        object.addProperty("displayId", pending.displayId());
        object.addProperty("units", pending.units());
        object.addProperty("movedUnits", pending.movedUnits());
        object.add("key", keyJson(pending.exactKey()));
        object.add("baseline", baselineJson(pending.baseline()));
        object.add("container", containerJson(pending.container()));
        return object;
    }

    private static JsonObject baselineJson(TemporaryStoragePlan.TransferBaseline baseline) {
        JsonObject object = new JsonObject();
        object.addProperty("sourceCustody", baseline.sourceCustodyProtocolId());
        object.addProperty("destinationCustody", baseline.destinationCustodyProtocolId());
        object.addProperty("sourceUnits", baseline.sourceUnits());
        object.addProperty("destinationUnits", baseline.destinationUnits());
        return object;
    }

    private static JsonObject settledJson(
            TemporaryStoragePlan.SettledTransfer settled,
            ResourceReceipt receipt) {
        JsonObject object = new JsonObject();
        object.addProperty("operationId", settled.operationId().toString());
        object.addProperty("siteId", settled.siteId().toString());
        object.addProperty("partSequence", settled.partSequence());
        object.addProperty("intentId", settled.intentId().toString());
        object.addProperty("stepId", settled.stepId());
        object.addProperty("attemptId", settled.attemptId().toString());
        object.addProperty("outerReceiptId", settled.outerReceiptId().toString());
        object.addProperty("recoverySequence", settled.recoverySequence());
        object.addProperty("demandId", settled.demandId().toString());
        object.addProperty("direction", settled.direction().name());
        object.addProperty("displayId", settled.displayId());
        object.addProperty("movedUnits", settled.movedUnits());
        object.addProperty("cumulativeMovedUnits", settled.cumulativeMovedUnits());
        object.addProperty("remainingUnits", settled.remainingUnits());
        object.add("key", keyJson(settled.exactKey()));
        object.add("container", containerJson(settled.container()));
        if (receipt != null) object.add("receipt", receiptJson(receipt));
        return object;
    }

    private static JsonObject settlementProposalJson(SettlementProposal proposal) {
        JsonObject object = new JsonObject();
        object.add("pending", pendingJson(proposal.proposal().pending()));
        object.addProperty("checkpointRevision", proposal.proposal().checkpoint().revision());
        object.addProperty("checkpointDigest", proposal.proposal().checkpoint().digest());
        object.add("settled", settledJson(proposal.settled(), proposal.receipt()));
        if (proposal.next() != null) object.add("next", pendingJson(proposal.next()));
        return object;
    }

    private static JsonObject receiptJson(ResourceReceipt receipt) {
        JsonObject object = new JsonObject();
        object.addProperty("receiptId", receipt.receiptId().toString());
        object.addProperty("attemptId", receipt.attemptId().toString());
        object.addProperty("stepId", receipt.stepId());
        object.addProperty("sequence", receipt.sequence());
        ResourceReceipt.Transfer transfer = receipt.payload() instanceof ResourceReceipt.Transfer value
                ? value : null;
        if (transfer == null) throw new IllegalArgumentException("temporary storage receipt payload is invalid");
        object.addProperty("demandId", transfer.demandId().toString());
        object.add("resource", keyJson(transfer.resource()));
        object.addProperty("units", transfer.units());
        object.addProperty("from", transfer.fromCustodyProtocolId());
        object.addProperty("to", transfer.toCustodyProtocolId());
        return object;
    }

    private static JsonObject keyJson(ResourceKey key) {
        JsonObject object = new JsonObject();
        object.addProperty("registry", key.registryId());
        object.addProperty("resource", key.resourceId());
        JsonArray components = new JsonArray();
        for (ComponentFingerprint.Entry entry : key.componentFingerprint().entries()) {
            JsonObject component = new JsonObject();
            component.addProperty("id", entry.componentId());
            component.addProperty("digest", entry.valueDigest());
            components.add(component);
        }
        object.add("components", components);
        return object;
    }

    private static TemporaryStoragePlan.ContainerIdentity parseContainer(JsonElement element) {
        if (element == null || !element.isJsonObject()) throw new IllegalArgumentException("invalid container");
        JsonObject object = element.getAsJsonObject();
        String dimension = requireString(object, "dimension", TemporaryStoragePlan.MAX_TOKEN_CHARS);
        BlockPos canonical = parsePosition(object.get("canonical"));
        BlockPos secondary = object.has("secondary") ? parsePosition(object.get("secondary")) : null;
        String kind = requireString(object, "kind", TemporaryStoragePlan.MAX_TOKEN_CHARS);
        String custody = requireString(object, "custody", RecoverySchema.MAX_NAMESPACED_ID_CHARS);
        String custodyToken = requireString(object, "custodyToken", TemporaryStoragePlan.MAX_ID_CHARS);
        JsonElement waypointElement = object.get("waypoint");
        if (waypointElement == null || !waypointElement.isJsonObject()) throw new IllegalArgumentException("invalid waypoint");
        JsonObject waypoint = waypointElement.getAsJsonObject();
        return new TemporaryStoragePlan.ContainerIdentity(
                dimension,
                canonical,
                secondary,
                kind,
                custody,
                custodyToken,
                new TemporaryStoragePlan.WaypointIdentity(
                        requireString(waypoint, "id", TemporaryStoragePlan.MAX_ID_CHARS),
                        requireString(waypoint, "revision", TemporaryStoragePlan.MAX_TOKEN_CHARS),
                        requireString(waypoint, "fingerprint", TemporaryStoragePlan.MAX_TOKEN_CHARS)));
    }

    private static TemporaryStoragePlan.PendingTransfer parsePending(JsonElement element) {
        if (element == null || !element.isJsonObject()) throw new IllegalArgumentException("invalid pending transfer");
        JsonObject object = element.getAsJsonObject();
        return new TemporaryStoragePlan.PendingTransfer(
                parseUuid(object, "operationId"),
                parseUuid(object, "siteId"),
                requireInt(object, "partSequence"),
                parseUuid(object, "intentId"),
                requireString(object, "stepId", TemporaryStoragePlan.MAX_TOKEN_CHARS),
                parseUuid(object, "attemptId"),
                parseUuid(object, "outerReceiptId"),
                requireLong(object, "recoverySequence"),
                parseUuid(object, "demandId"),
                parseEnum(object, "direction", TemporaryStoragePlan.ScanDirection.class),
                requireString(object, "displayId", TemporaryStoragePlan.MAX_TOKEN_CHARS),
                parseKey(object.get("key")),
                requireInt(object, "units"),
                object.has("movedUnits") ? requireLong(object, "movedUnits") : 0L,
                parseBaseline(object.get("baseline")),
                parseContainer(object.get("container")));
    }

    private static TemporaryStoragePlan.TransferBaseline parseBaseline(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid transfer baseline");
        }
        JsonObject object = element.getAsJsonObject();
        return new TemporaryStoragePlan.TransferBaseline(
                requireString(object, "sourceCustody", RecoverySchema.MAX_NAMESPACED_ID_CHARS),
                requireString(object, "destinationCustody", RecoverySchema.MAX_NAMESPACED_ID_CHARS),
                requireLong(object, "sourceUnits"), requireLong(object, "destinationUnits"));
    }

    private static TemporaryStoragePlan.SettledTransfer parseSettled(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid settled transfer");
        }
        JsonObject object = element.getAsJsonObject();
        return new TemporaryStoragePlan.SettledTransfer(
                parseUuid(object, "operationId"),
                parseUuid(object, "siteId"),
                requireInt(object, "partSequence"),
                parseUuid(object, "intentId"),
                requireString(object, "stepId", TemporaryStoragePlan.MAX_TOKEN_CHARS),
                parseUuid(object, "attemptId"),
                parseUuid(object, "outerReceiptId"),
                requireLong(object, "recoverySequence"),
                parseUuid(object, "demandId"),
                parseEnum(object, "direction", TemporaryStoragePlan.ScanDirection.class),
                requireString(object, "displayId", TemporaryStoragePlan.MAX_TOKEN_CHARS),
                parseKey(object.get("key")),
                requireLong(object, "movedUnits"),
                requireLong(object, "cumulativeMovedUnits"),
                requireLong(object, "remainingUnits"),
                parseContainer(object.get("container")));
    }

    private static SettlementProposal parseSettlementProposal(
            JsonElement element,
            TemporaryStorageRuntime runtime) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid pending settlement proposal");
        }
        JsonObject object = element.getAsJsonObject();
        TemporaryStoragePlan.PendingTransfer proposalPending = parsePending(object.get("pending"));
        TemporaryStoragePlan.PendingTransfer pending = runtime.pendingTransfers.stream()
                .filter(value -> value.equals(proposalPending)).findFirst().orElse(null);
        if (pending == null) throw new IllegalArgumentException("pending settlement lacks pending intent");
        CheckpointRevision revision = new CheckpointRevision(
                runtime.operationId,
                requireLong(object, "checkpointRevision"),
                requireString(object, "checkpointDigest", 64));
        JsonElement settledElement = object.get("settled");
        TemporaryStoragePlan.SettledTransfer settled = parseSettled(settledElement);
        ResourceReceipt receipt = parseReceipt(
                settledElement.getAsJsonObject().get("receipt"));
        TemporaryStoragePlan.PendingTransfer next = object.has("next")
                ? parsePending(object.get("next")) : null;
        return new SettlementProposal(
                new TransferProposal(pending, revision), settled, receipt, next);
    }

    private static ResourceReceipt parseReceipt(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("temporary storage receipt is missing");
        }
        JsonObject object = element.getAsJsonObject();
        return new ResourceReceipt(
                parseUuid(object, "receiptId"),
                parseUuid(object, "attemptId"),
                requireString(object, "stepId", TemporaryStoragePlan.MAX_TOKEN_CHARS),
                requireLong(object, "sequence"),
                new ResourceReceipt.Transfer(
                        parseUuid(object, "demandId"),
                        parseKey(object.get("resource")),
                        requireLong(object, "units"),
                        requireString(object, "from", RecoverySchema.MAX_NAMESPACED_ID_CHARS),
                        requireString(object, "to", RecoverySchema.MAX_NAMESPACED_ID_CHARS)));
    }

    private static ResourceKey parseKey(JsonElement element) {
        if (element == null || !element.isJsonObject()) throw new IllegalArgumentException("invalid exact key");
        JsonObject object = element.getAsJsonObject();
        String registry = requireString(object, "registry", RecoverySchema.MAX_NAMESPACED_ID_CHARS);
        String resource = requireString(object, "resource", RecoverySchema.MAX_NAMESPACED_ID_CHARS);
        JsonElement componentsElement = object.get("components");
        if (componentsElement == null || !componentsElement.isJsonArray()
                || componentsElement.getAsJsonArray().size() > RecoverySchema.MAX_COMPONENT_ENTRIES) {
            throw new IllegalArgumentException("component fingerprint out of bounds");
        }
        List<ComponentFingerprint.Entry> entries = new ArrayList<>();
        for (JsonElement componentElement : componentsElement.getAsJsonArray()) {
            if (!componentElement.isJsonObject()) throw new IllegalArgumentException("invalid component");
            JsonObject component = componentElement.getAsJsonObject();
            entries.add(new ComponentFingerprint.Entry(
                    requireString(component, "id", RecoverySchema.MAX_NAMESPACED_ID_CHARS),
                    requireString(component, "digest", 64)));
        }
        return new ResourceKey(registry, resource, new ComponentFingerprint(entries));
    }

    private static BlockPos parsePosition(JsonElement element) {
        if (element == null || !element.isJsonArray() || element.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("invalid position");
        }
        JsonArray array = element.getAsJsonArray();
        return new BlockPos(array.get(0).getAsInt(), array.get(1).getAsInt(), array.get(2).getAsInt());
    }

    private static UUID parseUuid(JsonObject object, String field) {
        String value = requireString(object, field, 36);
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid " + field, invalid);
        }
    }

    private static <E extends Enum<E>> E parseEnum(JsonObject object, String field, Class<E> type) {
        String value = requireString(object, field, TemporaryStoragePlan.MAX_TOKEN_CHARS);
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid " + field, invalid);
        }
    }

    private static String requireString(JsonObject object, String field, int maxChars) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("missing or invalid " + field);
        }
        return TemporaryStoragePlan.bounded(value.getAsString(), maxChars, field);
    }

    private static boolean requireBoolean(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("missing or invalid " + field);
        }
        return value.getAsBoolean();
    }

    private static int requireInt(JsonObject object, String field) {
        long value = requireLong(object, field);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(field + " is outside integer bounds");
        }
        return (int) value;
    }

    private static long requireLong(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("missing or invalid " + field);
        }
        return value.getAsLong();
    }

    private static void ensureCheckpointSize(JsonObject object) {
        if (object.toString().getBytes(StandardCharsets.UTF_8).length > MAX_CHECKPOINT_BYTES) {
            throw new IllegalArgumentException("temporary-storage checkpoint exceeds bound");
        }
    }
}
