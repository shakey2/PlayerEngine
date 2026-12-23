package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSStore;
import com.player2.playerengine.agentic.elliegps.WaypointIngestionService;
import com.player2.playerengine.agentic.elliegps.WaypointMutationStatus;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftContainerCustodyObserver;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.containeraccess.ContainerKind;
import com.player2.playerengine.containeraccess.ContainerResolver;
import com.player2.playerengine.containeraccess.ContainerScanService;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.containeraccess.ScanMode;
import com.player2.playerengine.containeraccess.StorageAccessCode;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.container.BoundedContainerTransferTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;

/**
 * Production 1.20.1 factory for {@link MinecraftTemporaryStorageAdapter}.
 *
 * <p>The factory is deliberately the only class in this lane that knows how to connect the
 * reusable runtime to Minecraft, EllieGPS, custody, and PlayerPlacedBlockStore.  It performs
 * loaded-chunk checks before every world read and returns typed seam failures instead of loading or
 * mutating the world itself.</p>
 */
public final class MinecraftTemporaryStorageFactory {

    private MinecraftTemporaryStorageFactory() {
    }

    /** Root-owned production inputs; the EllieGPS access is an already-acquired route lease. */
    public record Config(
            PlayerEngineController controller,
            EllieGPSAccess ellieGps,
            PlayerPlacedBlockStore protection,
            UUID operationId,
            TemporaryStorageRuntime.CheckpointAuthority checkpointAuthority
    ) {
        public Config(
                PlayerEngineController controller,
                EllieGPSAccess ellieGps,
                PlayerPlacedBlockStore protection,
                UUID operationId) {
            this(controller, ellieGps, protection, operationId, null);
        }

        public Config {
            controller = Objects.requireNonNull(controller, "controller");
            ellieGps = Objects.requireNonNull(ellieGps, "ellieGps");
            protection = Objects.requireNonNull(protection, "protection");
            operationId = Objects.requireNonNull(operationId, "operationId");
        }
    }

    /** Creates a fresh production adapter after the root has frozen its selected position. */
    public static MinecraftTemporaryStorageAdapter create(
            Config config,
            BlockPos selectedPosition,
            long deadlineEpochMs) {
        Objects.requireNonNull(config, "config");
        ServerLevel level = Objects.requireNonNull(config.controller().getWorld(), "controller world");
        String dimension = level.dimension().location().toString();
        ProductionBackend backend = new ProductionBackend(config, dimension);
        return MinecraftTemporaryStorageAdapter.create(
                config.operationId(), dimension, selectedPosition, deadlineEpochMs, backend);
    }

    /** Rehydrates a production adapter without reselection or identity substitution. */
    public static MinecraftTemporaryStorageAdapter resume(
            MinecraftTemporaryStorageAdapter.Checkpoint checkpoint,
            Config config) {
        throw new IllegalArgumentException("temporary storage restore requires authoritative deadline");
    }

    /** Rehydrates using the deadline held by the durable schematic operation record. */
    public static MinecraftTemporaryStorageAdapter resume(
            MinecraftTemporaryStorageAdapter.Checkpoint checkpoint,
            Config config,
            long authoritativeDeadlineEpochMs) {
        Objects.requireNonNull(config, "config");
        ServerLevel level = Objects.requireNonNull(config.controller().getWorld(), "controller world");
        String dimension = level.dimension().location().toString();
        if (!dimension.equals(checkpoint.dimensionId())
                || !config.operationId().equals(checkpoint.operationId())) {
            throw new IllegalArgumentException("temporary storage checkpoint is for another operation");
        }
        return MinecraftTemporaryStorageAdapter.resume(
                checkpoint, new ProductionBackend(config, dimension), authoritativeDeadlineEpochMs);
    }

    /** Live Minecraft/waypoint/custody backend used by the reusable adapter. */
    private static final class ProductionBackend implements MinecraftTemporaryStorageAdapter.Backend {
        private static final String WAYPOINT_REVISION = "inventory-v1";

        private final PlayerEngineController controller;
        private final EllieGPSAccess ellieGps;
        private final PlayerPlacedBlockStore protection;
        private final UUID operationId;
        private final TemporaryStorageRuntime.CheckpointAuthority checkpointAuthority;
        private final String dimensionId;
        private final MinecraftResourceKeyAdapter resourceKeys = new MinecraftResourceKeyAdapter();
        private final MinecraftContainerCustodyObserver custody;
        private final Map<String, TemporaryStoragePlan.ContainerIdentity> frozenIdentities = new HashMap<>();
        private final Map<BlockPos, MinecraftTemporaryStorageAdapter.PlannedContainer> plannedSites = new HashMap<>();
        private final Map<String, TemporaryStorageRuntime.Inspection> removalPreconditions = new HashMap<>();
        private final Map<String, Long> removalProposalGenerations = new HashMap<>();
        private final Map<String, TemporaryStorageRuntime.RemovalProposal> removalProposalsByWaypoint =
                new HashMap<>();
        private final Map<String, MinecraftTemporaryStorageAdapter.SettledRemoval> settledRemovals = new HashMap<>();
        private final Map<String, RemovalFence> removalFences = new HashMap<>();

        private record RemovalFence(
                long generation,
                WaypointRecord record,
                List<BlockPos> cells) {
            private RemovalFence {
                record = Objects.requireNonNull(record, "removal fence record").copy();
                cells = List.copyOf(cells);
            }
        }

        private ProductionBackend(Config config, String dimensionId) {
            this.controller = config.controller();
            this.ellieGps = config.ellieGps();
            this.protection = config.protection();
            this.operationId = config.operationId();
            this.checkpointAuthority = config.checkpointAuthority();
            this.dimensionId = dimensionId;
            this.custody = new MinecraftContainerCustodyObserver(controller, resourceKeys);
        }

        @Override
        public String dimensionId() {
            return dimensionId;
        }

        @Override
        public TemporaryStorageRuntime.CheckpointAuthority checkpointAuthority() {
            return checkpointAuthority;
        }

        @Override
        public TemporaryStoragePlan.CandidatePredicates candidatePredicates() {
            return new CandidatePredicatesImpl();
        }

        @Override
        public MinecraftTemporaryStorageAdapter.SettledPlacement settlePlacement(
                MinecraftTemporaryStorageAdapter.PlacementChildIntent intent,
                PlaceSchematicUnitTask task) {
            MinecraftTemporaryStorageAdapter.SettledPlacement evidence =
                    MinecraftTemporaryStorageAdapter.Backend.super.settlePlacement(intent, task);
            if (evidence == null || intent == null
                    || !operationId.equals(intent.operationId())
                    || !ownHardCell(intent.target())) {
                return null;
            }
            if (intent.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.DIRT_SUPPORT) {
                return evidence;
            }
            MinecraftTemporaryStorageAdapter.PlannedContainer site = plannedSites.get(intent.target());
            if (site != null && site.secondary() != null && !site.canonical().equals(intent.target())) {
                // The secondary child is independently settled; identity is frozen only from the
                // canonical child after both halves have been observed.
                return evidence;
            }
            ResolvedContainer resolved = resolveChest(intent.target());
            if (resolved == null) return null;
            TemporaryStoragePlan.ContainerIdentity identity = identityFor(
                    resolved, waypointFor(resolved));
            if (identity == null || !isOperationOwned(identity)) return null;
            frozenIdentities.put(identity.waypoint().id(), identity);
            return evidence.withContainer(identity);
        }

        @Override
        public void declarePlacementPlan(
                List<MinecraftTemporaryStorageAdapter.PlannedContainer> containers) {
            plannedSites.clear();
            if (containers == null || containers.size() > 2) {
                throw new IllegalArgumentException("temporary storage placement plan is out of bounds");
            }
            for (MinecraftTemporaryStorageAdapter.PlannedContainer site : containers) {
                if (site == null || plannedSites.put(site.canonical(), site) != null) {
                    throw new IllegalArgumentException("duplicate temporary storage site");
                }
                if (site.secondary() != null && plannedSites.put(site.secondary(), site) != null) {
                    throw new IllegalArgumentException("duplicate temporary storage pair site");
                }
            }
        }

        @Override
        public TemporaryStoragePlan.ContainerIdentity verifyPlannedSite(
                MinecraftTemporaryStorageAdapter.PlannedContainer site,
                List<MinecraftTemporaryStorageAdapter.SettledPlacement> parts) {
            if (site == null || parts == null || parts.size() != site.children().size()) return null;
            Set<UUID> expected = new HashSet<>();
            for (MinecraftTemporaryStorageAdapter.PlacementChildIntent child : site.children()) {
                expected.add(child.childId());
            }
            Set<UUID> observed = new HashSet<>();
            for (MinecraftTemporaryStorageAdapter.SettledPlacement part : parts) {
                if (part == null || !expected.contains(part.childId()) || !observed.add(part.childId())
                        || !ownHardCell(part.target()) || !hasLoaded(part.target())) {
                    return null;
                }
                if (part.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.DIRT_SUPPORT) {
                    if (controller.getWorld().getBlockState(part.target()).getBlock() != Blocks.DIRT) {
                        return null;
                    }
                } else if (controller.getWorld().getBlockState(part.target()).getBlock() != Blocks.CHEST) {
                    return null;
                }
            }
            ResolvedContainer resolved = resolveChest(site.canonical());
            if (resolved == null || (site.secondary() != null
                    && !site.secondary().equals(resolved.secondaryPos()))) return null;
            if (site.secondary() == null && resolved.secondaryPos() != null) return null;
            TemporaryStoragePlan.WaypointIdentity waypoint = waypointFor(resolved);
            TemporaryStoragePlan.ContainerIdentity identity = identityFor(resolved, waypoint);
            if (identity == null || !isOperationOwned(identity)) return null;
            return identity;
        }

        @Override
        public boolean restorePlacementSettlement(
                MinecraftTemporaryStorageAdapter.SettledPlacement settlement) {
            if (settlement == null || !ownHardCell(settlement.target())) return false;
            if (settlement.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.DIRT_SUPPORT
                    || settlement.container() == null) {
                return true;
            }
            return verifySettledPlacement(settlement);
        }

        @Override
        public boolean restoreJournalSettlement(
                MinecraftTemporaryStorageAdapter.JournalSettlement row,
                MinecraftTemporaryStorageAdapter.PlacementChildIntent intent) {
            if (row == null || intent == null || !operationId.equals(row.operationId())
                    || !intent.childId().equals(row.intentId())
                    || !intent.operationId().equals(row.operationId())
                    || intent.kind() != row.kind() || !intent.target().equals(row.target())
                    || row.attemptId() == null || !row.attemptId().equals(intent.childId())
                    || row.itemsBefore() - row.itemsAfter() != intent.count()) {
                return false;
            }
            String expectedFingerprint = resourceKeys.stateFingerprint(intent.expectedBlock().defaultBlockState());
            if (!expectedFingerprint.equals(row.afterFingerprint()) || !ownHardCell(intent.target())
                    || !hasLoaded(intent.target())
                    || controller.getWorld().getBlockState(intent.target()).getBlock() != intent.expectedBlock()) {
                return false;
            }
            if (intent.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.DIRT_SUPPORT) {
                return row.container() == null;
            }
            if (row.container() == null) return false;
            ResolvedContainer resolved = resolveExpected(row.container());
            return resolved != null && row.container().equals(identityFor(resolved, row.container().waypoint()))
                    && isOperationOwned(row.container());
        }

        @Override
        public boolean restoreHistoricalPlacementSettlement(
                MinecraftTemporaryStorageAdapter.JournalSettlement row,
                MinecraftTemporaryStorageAdapter.PlacementChildIntent intent) {
            if (row == null || intent == null || !operationId.equals(row.operationId())
                    || !intent.childId().equals(row.intentId())
                    || !intent.operationId().equals(row.operationId())
                    || intent.kind() != row.kind() || !intent.target().equals(row.target())
                    || row.itemsBefore() - row.itemsAfter() != intent.count()
                    || !resourceKeys.stateFingerprint(intent.expectedBlock().defaultBlockState())
                    .equals(row.afterFingerprint())
                    || !hasLoaded(intent.target())
                    || !controller.getWorld().getBlockState(intent.target()).isAir()) {
                return false;
            }
            return row.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.DIRT_SUPPORT
                    ? row.container() == null
                    : row.container() != null;
        }

        @Override
        public boolean restoreTransferSettlement(
                MinecraftTemporaryStorageAdapter.TransferJournalSettlement settlement) {
            if (settlement == null || settlement.container() == null
                    || !operationId.equals(settlement.operationId())
                    || !isOperationOwned(settlement.container())) return false;
            ResolvedContainer resolved = resolveExpected(settlement.container());
            return resolved != null && verifyTransferIdentity(settlement.container(), resolved);
        }

        @Override
        public boolean restoreTransferIntent(
                MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal) {
            if (proposal == null || !operationId.equals(proposal.operationId())
                    || !isOperationOwned(proposal.container())) return false;
            ResolvedContainer resolved = resolveExpected(proposal.container());
            return resolved != null && verifyTransferIdentity(proposal.container(), resolved);
        }

        @Override
        public boolean restoreSiteRegistration(
                MinecraftTemporaryStorageAdapter.PlannedContainer site,
                TemporaryStoragePlan.ContainerIdentity identity) {
            if (site == null || identity == null || !isOperationOwned(identity)) return false;
            if (site.canonicalSupport() != null && (!hasLoaded(site.canonicalSupport())
                    || !ownHardCell(site.canonicalSupport())
                    || controller.getWorld().getBlockState(site.canonicalSupport()).getBlock() != Blocks.DIRT)) {
                return false;
            }
            if (site.secondarySupport() != null && (!hasLoaded(site.secondarySupport())
                    || !ownHardCell(site.secondarySupport())
                    || controller.getWorld().getBlockState(site.secondarySupport()).getBlock() != Blocks.DIRT)) {
                return false;
            }
            ResolvedContainer resolved = resolveExpected(identity);
            return resolved != null && verifyTransferIdentity(identity, resolved);
        }

        @Override
        public boolean verifySettledPlacement(
                MinecraftTemporaryStorageAdapter.SettledPlacement settlement) {
            if (!MinecraftTemporaryStorageAdapter.Backend.super.verifySettledPlacement(settlement)
                    || settlement == null || settlement.container() == null) {
                return false;
            }
            TemporaryStoragePlan.PlacementProof proof = settlement.placementProof();
            ResolvedContainer resolved = resolveExpected(proof.container());
            if (resolved == null) return false;
            TemporaryStoragePlan.ContainerIdentity live = identityFor(
                    resolved, waypointFor(resolved));
            TemporaryStoragePlan.ContainerIdentity frozen = frozenIdentities.get(
                    proof.container().waypoint().id());
            return proof.container().equals(live) && proof.container().equals(frozen)
                    && isOperationOwned(proof.container());
        }

        @Override
        public TemporaryStorageRuntime.Inspection inspect(
                TemporaryStoragePlan.ContainerIdentity expected) {
            if (expected == null || !dimensionId.equals(expected.dimensionId())) {
                return TemporaryStorageRuntime.Inspection.waitingContext();
            }
            if (!hasLoaded(expected.canonicalPos())
                    || (expected.secondaryPos() != null && !hasLoaded(expected.secondaryPos()))) {
                return TemporaryStorageRuntime.Inspection.waitingContext();
            }
            ContainerResolver.Resolution resolution;
            try {
                resolution = ContainerResolver.resolve(controller.getWorld(), expected.canonicalPos());
            } catch (RuntimeException unavailable) {
                return TemporaryStorageRuntime.Inspection.waitingContext();
            }
            if (!resolution.ok()) {
                return resolution.code() == StorageAccessCode.CONTAINER_UNREACHABLE
                        ? TemporaryStorageRuntime.Inspection.waitingContext()
                        : TemporaryStorageRuntime.Inspection.stolen();
            }
            ResolvedContainer resolved = resolution.resolved();
            TemporaryStoragePlan.ContainerIdentity live = identityFor(
                    resolved, expected.waypoint());
            if (live == null) return TemporaryStorageRuntime.Inspection.replaced(expected);
            if (!expected.equals(live)) return TemporaryStorageRuntime.Inspection.replaced(live);
            if (!isOperationOwned(expected)) {
                return TemporaryStorageRuntime.Inspection.unsafe(expected);
            }
            try {
                if (!resolved.container().isEmpty()) {
                    return TemporaryStorageRuntime.Inspection.nonEmpty(expected);
                }
            } catch (RuntimeException unavailable) {
                return TemporaryStorageRuntime.Inspection.waitingContext();
            }
            return TemporaryStorageRuntime.Inspection.exactEmpty(expected);
        }

        @Override
        public TemporaryStorageRuntime.SeamResult registerWaypoint(
                TemporaryStoragePlan.ContainerIdentity expected) {
            if (expected == null || !dimensionId.equals(expected.dimensionId())) {
                return TemporaryStorageRuntime.SeamResult.rejected(
                        TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
            }
            ResolvedContainer resolved = resolveExpected(expected);
            if (resolved == null) {
                return TemporaryStorageRuntime.SeamResult.rejected(
                        TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
            }
            if (!verifyTransferIdentity(expected, resolved)) {
                return TemporaryStorageRuntime.SeamResult.rejected(
                        TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
            }
            try {
                WaypointRecord existing = ellieGps.byId(expected.waypoint().id());
                if (existing != null && !WaypointRecord.idFor(
                        dimensionId, resolved.canonicalPos()).equals(existing.id)) {
                    return TemporaryStorageRuntime.SeamResult.rejected(
                            TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
                }
                var snapshot = ContainerScanService.snapshot(
                        controller.getWorld(), resolved, ScanMode.LIGHT, List.of());
                WaypointRecord candidate = WaypointIngestionService.ingest(
                        controller, snapshot, WaypointRecord.ORIGIN_BOT_PLACED, existing);
                if (!expected.waypoint().id().equals(candidate.id)
                        || !WaypointRecord.idFor(dimensionId, resolved.canonicalPos()).equals(candidate.id)) {
                    return TemporaryStorageRuntime.SeamResult.rejected(
                            TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
                }
                WaypointMutationStatus status = ellieGps.upsert(candidate).status();
                return waypointMutationResult(
                        status, TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
            } catch (RuntimeException unavailable) {
                return TemporaryStorageRuntime.SeamResult.rejected(
                        TemporaryStoragePlan.DegradationToken.WAYPOINT_REGISTRATION_FAILED);
            }
        }

        @Override
        public TemporaryStorageRuntime.SeamResult retainResidue(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStoragePlan.DegradationToken reason) {
            // Residue deliberately keeps its authoritative INVENTORY record.  No stale mark or
            // deletion is safe without a later exact custody observation.
            return expected == null || reason == null
                    ? TemporaryStorageRuntime.SeamResult.rejected(
                    TemporaryStoragePlan.DegradationToken.INVALID_STATE)
                    : TemporaryStorageRuntime.SeamResult.success();
        }

        @Override
        public TemporaryStorageRuntime.RemovalChild createRemovalChild(
                TemporaryStoragePlan.ContainerIdentity expected) {
            if (expected == null || !isOperationOwned(expected)) return null;
            MinecraftTemporaryStorageAdapter.PlannedContainer site =
                    plannedSites.get(expected.canonicalPos());
            if (site == null || (site.canonicalSupport() != null
                    && !ownHardCell(site.canonicalSupport()))
                    || (site.secondarySupport() != null
                    && !ownHardCell(site.secondarySupport()))) return null;
            TemporaryStorageRuntime.Inspection inspection = inspect(expected);
            if (inspection.code() != TemporaryStorageRuntime.InspectionCode.LOADED_EXACT
                    || !inspection.empty() || !inspection.removalSafe()
                    || !expected.equals(inspection.liveIdentity())) {
                return null;
            }
            UUID childId = UUID.nameUUIDFromBytes((operationId + "|temporary-storage|remove|"
                    + expected.waypoint().id()).getBytes(StandardCharsets.UTF_8));
            removalPreconditions.put(expected.waypoint().id(), inspection);
            return new TemporaryStorageRuntime.RemovalChild(childId, expected);
        }

        @Override
        public TemporaryStorageRuntime.RemovalProposal captureRemovalProposal(
                UUID operationId,
                UUID siteId,
                MinecraftTemporaryStorageAdapter.RemovalChildIntent intent) {
            if (intent == null || !this.operationId.equals(operationId)
                    || !isOperationOwned(intent.child().expected())) return null;
            TemporaryStoragePlan.ContainerIdentity expected = intent.child().expected();
            MinecraftTemporaryStorageAdapter.PlannedContainer site = plannedSites.get(expected.canonicalPos());
            if (site == null || !site.siteId().equals(siteId)
                    || (site.canonicalSupport() != null
                    && !ownHardCell(site.canonicalSupport()))
                    || (site.secondarySupport() != null
                    && !ownHardCell(site.secondarySupport()))) return null;
            TemporaryStorageRuntime.Inspection inspection = inspect(expected);
            if (inspection == null || inspection.code()
                    != TemporaryStorageRuntime.InspectionCode.LOADED_EXACT
                    || !inspection.empty() || !inspection.removalSafe()
                    || !expected.equals(inspection.liveIdentity())) return null;
            WaypointRecord record = ellieGps.byId(expected.waypoint().id());
            if (!exactWaypointProjection(record, expected)) return null;
            for (BlockPos cell : intent.breakOrder()) {
                if (!ownHardCell(cell) || !hasLoaded(cell)) return null;
            }
            long generation = ellieGps.mutationGeneration();
            removalPreconditions.put(expected.waypoint().id(), inspection);
            removalProposalGenerations.put(expected.waypoint().id(), generation);
            TemporaryStorageRuntime.RemovalProposal proposal = new TemporaryStorageRuntime.RemovalProposal(
                    operationId, siteId, intent.child(), intent.breakOrder(), intent.breakReceiptKeys(),
                    generation, expected.waypoint().revision(),
                    expected.waypoint().semanticFingerprint(),
                    EllieGPSStore.exactRecordDigest(record));
            removalProposalsByWaypoint.put(expected.waypoint().id(), proposal);
            return proposal;
        }

        @Override
        public boolean restoreRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            if (proposal == null || !operationId.equals(proposal.operationId())
                    || !isOperationOwned(proposal.child().expected())) return false;
            MinecraftTemporaryStorageAdapter.PlannedContainer site =
                    plannedSites.get(proposal.child().expected().canonicalPos());
            if (site == null || !site.siteId().equals(proposal.siteId())
                    || (site.canonicalSupport() != null && !ownHardCell(site.canonicalSupport()))
                    || (site.secondarySupport() != null && !ownHardCell(site.secondarySupport()))) {
                return false;
            }
            String waypointId = proposal.child().expected().waypoint().id();
            WaypointRecord record = ellieGps.byId(waypointId);
            if (record == null) {
                EllieGPSStore.ExpectedDeleteResult observed = ellieGps.observeExpectedDelete(
                        proposal.child().childId(), waypointId, proposal.waypointGeneration(),
                        proposal.waypointRecordDigest());
                if (!deleteObserved(observed.status())) return false;
                removalProposalGenerations.put(waypointId, proposal.waypointGeneration());
                removalProposalsByWaypoint.put(waypointId, proposal);
                return true;
            }
            for (BlockPos cell : proposal.cells()) {
                if (!hasLoaded(cell) || !ownHardCell(cell)
                        || !controller.getWorld().getBlockState(cell).isAir()) return false;
            }
            if (!exactWaypointProjection(record, proposal.child().expected())
                    || !proposal.waypointRecordDigest().equals(
                    EllieGPSStore.exactRecordDigest(record))) return false;
            // BREAK_SETTLED proves the exact previously-empty container was already removed.  The
            // durable proposal/settlement pair therefore restores that pre-break observation from
            // AIR cells plus the unchanged exact waypoint, without trying to inspect a chest that
            // no longer exists.
            removalPreconditions.put(waypointId,
                    TemporaryStorageRuntime.Inspection.exactEmpty(proposal.child().expected()));
            removalProposalGenerations.put(waypointId, proposal.waypointGeneration());
            removalProposalsByWaypoint.put(waypointId, proposal);
            removalFences.put(waypointId, new RemovalFence(
                    proposal.waypointGeneration(), record, proposal.cells()));
            return true;
        }

        @Override
        public MinecraftTemporaryStorageAdapter.SettledRemoval settleRemoval(
                MinecraftTemporaryStorageAdapter.RemovalChildIntent intent,
                List<BreakSchematicBlockTask> tasks) {
            MinecraftTemporaryStorageAdapter.SettledRemoval settlement =
                    MinecraftTemporaryStorageAdapter.Backend.super.settleRemoval(intent, tasks);
            if (settlement == null || intent == null || !operationId.equals(intent.operationId())
                    || !isOperationOwned(intent.child().expected())
                    || !intent.frozenWaypointRevision().equals(
                    intent.child().expected().waypoint().revision())
                    || !intent.frozenWaypointFingerprint().equals(
                    intent.child().expected().waypoint().semanticFingerprint())) {
                return null;
            }
            MinecraftTemporaryStorageAdapter.PlannedContainer site =
                    plannedSites.get(intent.child().expected().canonicalPos());
            if (site == null) return null;
            Set<BlockPos> chestCells = new HashSet<>();
            chestCells.add(site.canonical());
            if (site.secondary() != null) chestCells.add(site.secondary());
            Set<BlockPos> supportCells = new HashSet<>();
            if (site.canonicalSupport() != null) supportCells.add(site.canonicalSupport());
            if (site.secondarySupport() != null) supportCells.add(site.secondarySupport());
            if (tasks == null || tasks.size() != intent.breakOrder().size()) return null;
            for (int i = 0; i < tasks.size(); i++) {
                BreakSchematicBlockTask task = tasks.get(i);
                if (task == null || !intent.breakOrder().get(i).equals(task.target())
                        || !ownHardCell(task.target())) return null;
                boolean chest = chestCells.contains(task.target())
                        && task.expected().getBlock() == net.minecraft.world.level.block.Blocks.CHEST;
                boolean support = supportCells.contains(task.target())
                        && task.expected().getBlock() == net.minecraft.world.level.block.Blocks.DIRT;
                if (!chest && !support) return null;
            }
            String waypointId = intent.child().expected().waypoint().id();
            Long proposalGeneration = removalProposalGenerations.get(waypointId);
            TemporaryStorageRuntime.RemovalProposal proposal =
                    removalProposalsByWaypoint.get(waypointId);
            WaypointRecord record = ellieGps.byId(waypointId);
            if (proposalGeneration == null || proposal == null
                    || proposalGeneration != proposal.waypointGeneration()
                    || !proposal.child().equals(intent.child())
                    || !proposal.cells().equals(intent.breakOrder())
                    || !proposal.receiptKeys().equals(intent.breakReceiptKeys())
                    || !exactWaypointProjection(record, intent.child().expected())
                    || !proposal.waypointRecordDigest().equals(
                    EllieGPSStore.exactRecordDigest(record))) {
                return null;
            }
            TemporaryStorageRuntime.Inspection precondition = removalPreconditions.get(waypointId);
            if (precondition == null) {
                TemporaryStorageRuntime.Inspection recovered = inspect(intent.child().expected());
                if (recovered.code() == TemporaryStorageRuntime.InspectionCode.LOADED_EXACT
                        && recovered.empty() && recovered.removalSafe()
                        && intent.child().expected().equals(recovered.liveIdentity())) {
                    removalPreconditions.put(waypointId, recovered);
                    precondition = recovered;
                }
            }
            return precondition != null && precondition.code()
                    == TemporaryStorageRuntime.InspectionCode.LOADED_EXACT
                    && precondition.empty() && precondition.removalSafe()
                    && intent.child().expected().equals(precondition.liveIdentity())
                    ? settlement : null;
        }

        @Override
        public boolean verifyRemovalPostcondition(
                MinecraftTemporaryStorageAdapter.RemovalChildIntent intent,
                MinecraftTemporaryStorageAdapter.SettledRemoval settlement) {
            if (intent == null || settlement == null || !settlement.matches(intent)) return false;
            TemporaryStoragePlan.ContainerIdentity frozen = intent.child().expected();
            if (!operationId.equals(intent.operationId()) || !isOperationOwned(frozen)
                    || !WAYPOINT_REVISION.equals(frozen.waypoint().revision())) return false;
            try {
                Long proposalGeneration = removalProposalGenerations.get(frozen.waypoint().id());
                TemporaryStorageRuntime.RemovalProposal proposal =
                        removalProposalsByWaypoint.get(frozen.waypoint().id());
                if (proposalGeneration == null || proposal == null
                        || proposalGeneration != proposal.waypointGeneration()
                        || !proposal.child().equals(intent.child())
                        || !proposal.cells().equals(intent.breakOrder())
                        || !proposal.receiptKeys().equals(intent.breakReceiptKeys())) {
                    return false;
                }
                for (BlockPos cell : intent.breakOrder()) {
                    if (!hasLoaded(cell) || !ownHardCell(cell)
                            || !controller.getWorld().getBlockState(cell).isAir()) {
                        return false;
                    }
                }
                WaypointRecord record = ellieGps.byId(frozen.waypoint().id());
                if (!exactWaypointProjection(record, frozen)
                        || !proposal.waypointRecordDigest().equals(
                        EllieGPSStore.exactRecordDigest(record))) return false;
                removalFences.put(frozen.waypoint().id(), new RemovalFence(
                        proposal.waypointGeneration(), record, intent.breakOrder()));
                return true;
            } catch (RuntimeException unavailable) {
                return false;
            }
        }

        @Override
        public boolean restoreRemovalSettlement(
                MinecraftTemporaryStorageAdapter.SettledRemoval settlement) {
            if (settlement == null || !isOperationOwned(settlement.identity())) return false;
            try {
                for (BlockPos cell : settlement.breakOrder()) {
                    if (!hasLoaded(cell) || !ownHardCell(cell)
                            || !controller.getWorld().getBlockState(cell).isAir()) return false;
                }
                String waypointId = settlement.identity().waypoint().id();
                WaypointRecord record = ellieGps.byId(waypointId);
                if (record == null) {
                    TemporaryStorageRuntime.RemovalProposal proposal =
                            removalProposalsByWaypoint.get(waypointId);
                    if (proposal == null || !deleteObserved(ellieGps.observeExpectedDelete(
                            proposal.child().childId(), waypointId, proposal.waypointGeneration(),
                            proposal.waypointRecordDigest()).status())) return false;
                } else if (!exactWaypointProjection(record, settlement.identity())) {
                    return false;
                }
            } catch (RuntimeException unavailable) {
                return false;
            }
            settledRemovals.put(settlement.identity().waypoint().id(), settlement);
            return true;
        }

        @Override
        public TemporaryStorageRuntime.RemovalDeleteObservation observeOrDeleteWaypoint(
                TemporaryStorageRuntime.RemovalProposal proposal) {
            if (proposal == null || !operationId.equals(proposal.operationId())) return null;
            TemporaryStoragePlan.WaypointIdentity expected = proposal.child().expected().waypoint();
            try {
                TemporaryStoragePlan.ContainerIdentity frozen = frozenIdentities.get(expected.id());
                MinecraftTemporaryStorageAdapter.SettledRemoval settlement = settledRemovals.get(expected.id());
                TemporaryStorageRuntime.RemovalProposal known =
                        removalProposalsByWaypoint.get(expected.id());
                if (!proposal.equals(known) || frozen == null || settlement == null
                        || !settlement.identity().equals(frozen)
                        || !settlement.childId().equals(proposal.child().childId())
                        || !settlement.receiptKeys().equals(proposal.receiptKeys())
                        || !settlement.breakOrder().equals(proposal.cells())
                        || !expected.equals(frozen.waypoint()) || !isOperationOwned(frozen)) {
                    return null;
                }
                EllieGPSStore.ExpectedDeleteResult replay = ellieGps.observeExpectedDelete(
                        proposal.child().childId(), expected.id(), proposal.waypointGeneration(),
                        proposal.waypointRecordDigest());
                if (deleteObserved(replay.status())) {
                    return new TemporaryStorageRuntime.RemovalDeleteObservation(
                            proposal, false, deleteDegradation(replay.status()));
                }
                TemporaryStorageRuntime.Inspection precondition = removalPreconditions.get(expected.id());
                RemovalFence fence = removalFences.get(expected.id());
                 if (fence == null
                        || precondition == null
                        || precondition.code() != TemporaryStorageRuntime.InspectionCode.LOADED_EXACT
                        || !precondition.empty() || !precondition.removalSafe()
                        || !proposal.waypointRecordDigest().equals(
                        EllieGPSStore.exactRecordDigest(fence.record()))) return null;
                 Long proposalGeneration = removalProposalGenerations.get(expected.id());
                 if (proposalGeneration == null || proposalGeneration != proposal.waypointGeneration()
                         || fence.generation() != proposalGeneration) return null;
                for (BlockPos cell : fence.cells()) {
                    if (!hasLoaded(cell) || !ownHardCell(cell)
                            || !controller.getWorld().getBlockState(cell).isAir()) {
                        return null;
                    }
                }
                WaypointRecord record = ellieGps.byId(expected.id());
                if (!exactWaypointProjection(record, frozen)
                        || !record.semanticallyEquals(fence.record())
                        || !proposal.waypointRecordDigest().equals(
                        EllieGPSStore.exactRecordDigest(record))) return null;
                EllieGPSStore.ExpectedDeleteResult deleted = ellieGps.deleteIfExpected(
                        proposal.child().childId(), expected.id(), fence.record(),
                        fence.generation(), proposal.waypointRecordDigest());
                if (!deleteAccepted(deleted.status()) || ellieGps.byId(expected.id()) != null) return null;
                return new TemporaryStorageRuntime.RemovalDeleteObservation(
                        proposal, deleted.status() == EllieGPSStore.ExpectedDeleteStatus.DELETED
                        || deleted.status() == EllieGPSStore.ExpectedDeleteStatus.DELETED_INDEX_DEGRADED,
                        deleteDegradation(deleted.status()));
            } catch (RuntimeException unavailable) {
                return null;
            }
        }

        @Override
        public boolean releaseRemovalFence(TemporaryStorageRuntime.RemovalProposal proposal) {
            if (proposal == null || !operationId.equals(proposal.operationId())) return false;
            String waypointId = proposal.child().expected().waypoint().id();
            MinecraftTemporaryStorageAdapter.PlannedContainer site =
                    plannedSites.get(proposal.child().expected().canonicalPos());
            TemporaryStorageRuntime.RemovalProposal active =
                    removalProposalsByWaypoint.get(waypointId);
            if (site == null || !site.siteId().equals(proposal.siteId())
                    || !isOperationOwned(proposal.child().expected())
                    || (active != null && !proposal.equals(active))
                    || ellieGps.byId(waypointId) != null) return false;
            EllieGPSStore.ExpectedDeleteResult observed = ellieGps.observeExpectedDelete(
                    proposal.child().childId(), waypointId, proposal.waypointGeneration(),
                    proposal.waypointRecordDigest());
            if (deleteObserved(observed.status())
                    && !ellieGps.pruneExpectedDeleteReceipt(
                    proposal.child().childId(), waypointId, proposal.waypointGeneration(),
                    proposal.waypointRecordDigest())) return false;
            // Receipt absence is accepted only for an already-absent waypoint under an exact
            // durable DELETION_ACK replay.  This makes cleanup idempotent across a crash after the
            // first prune without granting any additional deletion authority.
            settledRemovals.remove(waypointId);
            removalPreconditions.remove(waypointId);
            removalProposalGenerations.remove(waypointId);
            removalFences.remove(waypointId);
            removalProposalsByWaypoint.remove(waypointId);
            return true;
        }

        @Override
        public boolean verifyTransferIdentity(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResolvedContainer live) {
            if (expected == null || live == null || !dimensionId.equals(expected.dimensionId())) {
                return false;
            }
            TemporaryStoragePlan.ContainerIdentity identity = identityFor(
                    live, expected.waypoint());
            return expected.equals(identity) && isOperationOwned(expected);
        }

        @Override
        public TemporaryStoragePlan.TransferBaseline captureTransferBaseline(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResourceKey exactKey,
                String displayId,
                int units,
                TemporaryStoragePlan.ScanDirection direction) {
            if (expected == null || exactKey == null || direction == null
                    || !isOperationOwned(expected)) return null;
            ResolvedContainer resolved = resolveExpected(expected);
            if (resolved == null || !verifyTransferIdentity(expected, resolved)) return null;
            long owner = exactCount(controller.getInventory(), exactKey);
            long container = exactCount(resolved.container(), exactKey);
            if (owner < 0L || container < 0L) return null;
            return direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? new TemporaryStoragePlan.TransferBaseline(
                    TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL,
                    expected.custodyProtocolId(), owner, container)
                    : new TemporaryStoragePlan.TransferBaseline(
                    expected.custodyProtocolId(),
                    TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL, container, owner);
        }

        @Override
        public TemporaryStorageRuntime.TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStorageRuntime.TransferChild child,
                TemporaryStoragePlan.TransferBaseline baseline) {
            if (expected == null || child == null || baseline == null
                    || !expected.equals(child.intent().container())
                    || !isOperationOwned(expected)) {
                return new TemporaryStorageRuntime.TransferReconciliation(false, false, false, 0L);
            }
            ResolvedContainer resolved = resolveExpected(expected);
            if (resolved == null || !verifyTransferIdentity(expected, resolved)) {
                return new TemporaryStorageRuntime.TransferReconciliation(false, false, false, 0L);
            }
            long ownerAfter = exactCount(controller.getInventory(), child.exactTransfer().exactKey());
            long containerAfter = exactCount(resolved.container(), child.exactTransfer().exactKey());
            if (ownerAfter < 0L || containerAfter < 0L) {
                return new TemporaryStorageRuntime.TransferReconciliation(false, false, false, 0L);
            }
            long moved = child.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? safeDelta(containerAfter, baseline.destinationUnits(),
                    baseline.sourceUnits(), ownerAfter)
                    : safeDelta(ownerAfter, baseline.destinationUnits(),
                    baseline.sourceUnits(), containerAfter);
            return moved > 0L
                    ? TemporaryStorageRuntime.TransferReconciliation.success(moved)
                    : new TemporaryStorageRuntime.TransferReconciliation(false, true, true, 0L);
        }

        @Override
        public TemporaryStorageRuntime.TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStorageRuntime.TransferChild child) {
            // A post-effect recapture is not evidence; callers must use the durable baseline form.
            return new TemporaryStorageRuntime.TransferReconciliation(false, false, false, 0L);
        }

        @Override
        public boolean operationOwnsRemoval(TemporaryStoragePlan.ContainerIdentity expected) {
            return isOperationOwned(expected);
        }

        @Override
        public void restoreIdentity(TemporaryStoragePlan.ContainerIdentity identity) {
            if (identity != null && dimensionId.equals(identity.dimensionId())) {
                frozenIdentities.put(identity.waypoint().id(), identity);
            }
        }

        private long safeDelta(long destinationAfter, long destinationBefore,
                               long sourceBefore, long sourceAfter) {
            long moved = destinationAfter - destinationBefore;
            long sourceDelta = sourceBefore - sourceAfter;
            return moved > 0L && sourceDelta == moved ? moved : 0L;
        }

        private boolean isOperationOwned(TemporaryStoragePlan.ContainerIdentity expected) {
            if (expected == null || !dimensionId.equals(expected.dimensionId())) return false;
            if (!ownHardCell(expected.canonicalPos())) {
                return false;
            }
            return expected.secondaryPos() == null || ownHardCell(expected.secondaryPos());
        }

        private boolean ownHardCell(BlockPos position) {
            return position != null
                    && protection.protectionLevel(dimensionId, position)
                    == PlayerPlacedBlockStore.ProtectionLevel.HARD
                    && protection.allowsOwnedMutation(operationId, dimensionId, position);
        }

        private ResolvedContainer resolveChest(BlockPos position) {
            if (position == null || !hasLoaded(position)) return null;
            try {
                ContainerResolver.Resolution resolution = ContainerResolver.resolve(
                        controller.getWorld(), position);
                if (!resolution.ok()) return null;
                ResolvedContainer resolved = resolution.resolved();
                return resolved.kind() == ContainerKind.CHEST
                        || resolved.kind() == ContainerKind.DOUBLE_CHEST
                        ? resolved : null;
            } catch (RuntimeException unavailable) {
                return null;
            }
        }

        private ResolvedContainer resolveExpected(TemporaryStoragePlan.ContainerIdentity expected) {
            if (expected == null || !dimensionId.equals(expected.dimensionId())) return null;
            if (!hasLoaded(expected.canonicalPos())
                    || (expected.secondaryPos() != null && !hasLoaded(expected.secondaryPos()))) {
                return null;
            }
            try {
                ContainerResolver.Resolution resolution = ContainerResolver.resolve(
                        controller.getWorld(), expected.canonicalPos());
                return resolution.ok() ? resolution.resolved() : null;
            } catch (RuntimeException unavailable) {
                return null;
            }
        }

        private TemporaryStoragePlan.ContainerIdentity identityFor(
                ResolvedContainer resolved,
                TemporaryStoragePlan.WaypointIdentity waypoint) {
            if (resolved == null || waypoint == null
                    || !dimensionId.equals(controller.getWorld().dimension().location().toString())) {
                return null;
            }
            CustodyIdentity custodyIdentity = custody.identity(
                    MinecraftContainerCustodyObserver.PROTOCOL_ID,
                    dimensionId,
                    resolved.canonicalPos(),
                    resolved.kind(),
                    resolved.secondaryPos());
            return new TemporaryStoragePlan.ContainerIdentity(
                    dimensionId,
                    resolved.canonicalPos(),
                    resolved.secondaryPos(),
                    resolved.kind().token(),
                    custodyIdentity.protocolId(),
                    custodyIdentity.identityToken(),
                    waypoint);
        }

        private TemporaryStoragePlan.WaypointIdentity waypointFor(ResolvedContainer resolved) {
            String id = WaypointRecord.idFor(dimensionId, resolved.canonicalPos());
            String semantic = digest(dimensionId + "|" + resolved.canonicalPos().getX() + ","
                    + resolved.canonicalPos().getY() + "," + resolved.canonicalPos().getZ() + "|"
                    + resolved.kind().token() + "|" + (resolved.secondaryPos() == null
                    ? "-" : resolved.secondaryPos().getX() + "," + resolved.secondaryPos().getY()
                    + "," + resolved.secondaryPos().getZ()));
            return new TemporaryStoragePlan.WaypointIdentity(id, WAYPOINT_REVISION, semantic);
        }

        private long exactCount(Container container, ResourceKey exactKey) {
            if (container == null || exactKey == null) return -1L;
            long count = 0L;
            try {
                for (int slot = 0; slot < container.getContainerSize(); slot++) {
                    ItemStack stack = container.getItem(slot);
                    if (stack == null || stack.isEmpty()) continue;
                    if (exactKey.equals(resourceKeys.key(controller.getWorld().registryAccess(), stack))) {
                        count = Math.addExact(count, stack.getCount());
                    }
                }
                return count;
            } catch (RuntimeException unavailable) {
                return -1L;
            }
        }

        private long exactCount(LivingEntityInventory inventory, ResourceKey exactKey) {
            return exactCount((Container) inventory, exactKey);
        }

        private boolean hasLoaded(BlockPos position) {
            ServerLevel level = controller.getWorld();
            if (level == null || position == null) return false;
            ChunkPos chunk = new ChunkPos(position);
            return ChunkReadiness.isReady(level, chunk.x, chunk.z);
        }

        private final class CandidatePredicatesImpl implements TemporaryStoragePlan.CandidatePredicates {
            @Override
            public boolean isLoaded(BlockPos position) {
                return hasLoaded(position);
            }

            @Override
            public boolean hasSupport(BlockPos position) {
                BlockPos support = position == null ? null : position.below();
                return support != null && hasLoaded(position) && hasLoaded(support)
                        && controller.getWorld().getBlockState(support)
                        .isFaceSturdy(controller.getWorld(), support, Direction.UP);
            }

            @Override
            public boolean protectionAllows(BlockPos position) {
                if (position == null || !protectionAllowsCell(position)) {
                    return false;
                }
                // A chest can form/refresh a neighbour connection.  Do not select beside a
                // protected player/finalized cell; the pair predicate may explicitly authorize a
                // planned, unprotected double-chest partner.
                for (Direction direction : Direction.Plane.HORIZONTAL) {
                    BlockPos neighbor = position.relative(direction);
                    if (!protectionAllowsCell(neighbor)) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public boolean targetAirOrReplaceable(BlockPos position) {
                return position != null && hasLoaded(position)
                        && controller.getWorld().getBlockState(position).canBeReplaced();
            }

            @Override
            public boolean withinBuildHeight(BlockPos position) {
                ServerLevel level = controller.getWorld();
                return position != null && position.getY() >= level.getMinBuildHeight()
                        && position.getY() < level.getMaxBuildHeight();
            }

            @Override
            public boolean withinWorldBorder(BlockPos position) {
                return position != null && controller.getWorld().getWorldBorder().isWithinBounds(position);
            }

            @Override
            public boolean pairCompatible(
                    BlockPos candidate,
                    List<BlockPos> selected,
                    boolean plannedDoubleChest) {
                if (candidate == null) return false;
                for (BlockPos prior : selected) {
                    int distance = Math.abs(candidate.getX() - prior.getX())
                            + Math.abs(candidate.getZ() - prior.getZ());
                    if (distance == 1) {
                        if (!plannedDoubleChest || !hasLoaded(candidate) || !hasLoaded(prior)
                                || !withinWorldBorder(candidate)
                                || !targetAirOrReplaceable(candidate)
                                || !protectionAllowsCell(candidate)) {
                            return false;
                        }
                    } else if (distance <= 2) {
                        return false;
                    }
                }
                return true;
            }
        }

        private boolean protectionAllowsCell(BlockPos position) {
            PlayerPlacedBlockStore.ProtectionLevel level =
                    protection.protectionLevel(dimensionId, position);
            return level == PlayerPlacedBlockStore.ProtectionLevel.NONE || ownHardCell(position);
        }

        private static boolean samePosition(int[] encoded, BlockPos expected) {
            if (encoded == null || expected == null || encoded.length < 3) {
                return encoded == null && expected == null;
            }
            return encoded[0] == expected.getX() && encoded[1] == expected.getY()
                    && encoded[2] == expected.getZ();
        }

        private boolean exactWaypointProjection(
                WaypointRecord record,
                TemporaryStoragePlan.ContainerIdentity frozen) {
            if (record == null || frozen == null
                    || !WAYPOINT_REVISION.equals(frozen.waypoint().revision())
                    || !WaypointTypes.INVENTORY.equals(record.type)
                    || !dimensionId.equals(record.dimension)
                    || !frozen.waypoint().id().equals(record.id)
                    || record.canonicalBlockPos() == null
                    || !frozen.canonicalPos().equals(record.canonicalBlockPos())
                    || !frozen.kindToken().equals(record.inventoryData() == null
                    ? null : record.inventoryData().containerKind)
                    || !samePosition(record.inventoryData() == null
                    ? null : record.inventoryData().secondaryPos, frozen.secondaryPos())) {
                return false;
            }
            String secondary = frozen.secondaryPos() == null ? "-"
                    : frozen.secondaryPos().getX() + "," + frozen.secondaryPos().getY()
                    + "," + frozen.secondaryPos().getZ();
            String projection = digest(dimensionId + "|" + frozen.canonicalPos().getX() + ","
                    + frozen.canonicalPos().getY() + "," + frozen.canonicalPos().getZ() + "|"
                    + frozen.kindToken() + "|" + secondary);
            return frozen.waypoint().semanticFingerprint().equals(projection);
        }

        private static TemporaryStorageRuntime.SeamResult waypointMutationResult(
                WaypointMutationStatus status,
                TemporaryStoragePlan.DegradationToken failure) {
            if (status == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED
                    || status == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED) {
                return TemporaryStorageRuntime.SeamResult.success(
                        TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED);
            }
            return status == WaypointMutationStatus.COMMITTED
                    || status == WaypointMutationStatus.NO_CHANGE
                    ? TemporaryStorageRuntime.SeamResult.success()
                    : TemporaryStorageRuntime.SeamResult.rejected(failure);
        }

        private static boolean deleteAccepted(EllieGPSStore.ExpectedDeleteStatus status) {
            return status == EllieGPSStore.ExpectedDeleteStatus.DELETED
                    || status == EllieGPSStore.ExpectedDeleteStatus.DELETED_INDEX_DEGRADED
                    || deleteObserved(status);
        }

        private static boolean deleteObserved(EllieGPSStore.ExpectedDeleteStatus status) {
            return status == EllieGPSStore.ExpectedDeleteStatus.ALREADY_DELETED
                    || status == EllieGPSStore.ExpectedDeleteStatus.ALREADY_DELETED_INDEX_DEGRADED;
        }

        private static TemporaryStoragePlan.DegradationToken deleteDegradation(
                EllieGPSStore.ExpectedDeleteStatus status) {
            return status == EllieGPSStore.ExpectedDeleteStatus.DELETED_INDEX_DEGRADED
                    || status == EllieGPSStore.ExpectedDeleteStatus.ALREADY_DELETED_INDEX_DEGRADED
                    ? TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED
                    : TemporaryStoragePlan.DegradationToken.NONE;
        }

        private static String digest(String value) {
            try {
                byte[] bytes = MessageDigest.getInstance("SHA-256")
                        .digest(value.getBytes(StandardCharsets.UTF_8));
                StringBuilder result = new StringBuilder(64);
                for (byte b : bytes) {
                    result.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                    result.append(Character.forDigit(b & 0x0f, 16));
                }
                return result.toString();
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 unavailable", impossible);
            }
        }
    }

}
