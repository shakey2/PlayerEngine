package com.player2.playerengine.tasks.construction.schematic;

import com.google.gson.JsonParser;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.TaskCatalogue;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.EllieGPSStorageScope;
import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.agentic.elliegps.StructureWaypointService;
import com.player2.playerengine.agentic.elliegps.WaypointMutationResult;
import com.player2.playerengine.agentic.elliegps.WaypointMutationStatus;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryAdapter;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DebitResult;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutor;
import com.player2.playerengine.executor.DurableStepOutcome;
import com.player2.playerengine.executor.IStepExecutorAdapter;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.containeraccess.ContainerResolver;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicBlueprintCodec;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import com.player2.playerengine.tasks.farming.FarmRepairToolPlan;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.container.BoundedContainerTransferTask;
import com.player2.playerengine.util.Debug;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Durable schematic root FSM.  The root owns the operation identity, frozen site/design/policy,
 * deadline, lease, receipts, and callback.  Child tasks are disposable views of one keyed logical
 * unit; a transient scheduler interruption reconstructs them from the next live scan.
 */
public final class SchematicBuildTask extends Task
        implements com.player2.playerengine.tasks.base.TransientlyResumableTask,
        TrackedTaskOutcomeProvider, SchematicBuildRecoveryTask {
    public static final int MAX_CELLS = 65_536;
    public static final int MAX_REPAIR_PASSES = 16;
    public static final long DEFAULT_ACTIVE_TICK_BUDGET = 20L * 60L * 10L;
    private static final String TASK_PHASE_OVERLAY_KEY = "schematic_task_phase";
    private static final DebitMutationPort EXTERNAL_PLACE_DEBIT_OWNER = command -> {
        throw new IllegalStateException("schematic Place task owns the physical exact debit");
    };

    public enum OperationMode { NEW_BUILD, MANUAL_REPAIR }

    public enum Phase {
        PREFLIGHT,
        FREEZE,
        PRESTATE_CLEAR,
        RECONCILE,
        REGISTER_BUILD_WAYPOINT,
        CLAIM,
        GATHER,
        STAGE_STORAGE,
        BUILD_LAYER,
        DEFICIT,
        SCAFFOLD,
        VERIFY,
        CLEAN_SCAFFOLD,
        FINALIZE_STORAGE,
        COMMIT,
        TERMINAL
    }

    private enum ChildKind {
        NONE,
        PLACE,
        BREAK_OWNED,
        BREAK_PRESTATE,
        PRESTATE_TOOL,
        SCAFFOLD,
        CLEAN_SCAFFOLD,
        GATHER,
        STORAGE_PLACE,
        STORAGE_TRANSFER,
        STORAGE_REMOVE
    }

    private enum RecoveredDescriptorState {
        NONE,
        BEFORE,
        APPLIED,
        FOREIGN
    }

    private enum StorageStage {
        NOT_EVALUATED,
        NOT_NEEDED,
        GATHER_BOOTSTRAP,
        PLACE,
        DEPOSIT,
        READY,
        WITHDRAW,
        REMOVE,
        COMPLETE,
        RESIDUE
    }

    public record CellSpec(
            BlockPos relativePosition,
            BlockState desiredState,
            String recipeId,
            BlockEntityPayloadBridge.Payload payload
    ) {
        public CellSpec {
            relativePosition = Objects.requireNonNull(relativePosition, "relativePosition").immutable();
            desiredState = Objects.requireNonNull(desiredState, "desiredState");
            recipeId = token(recipeId, "recipeId");
        }
    }

    public interface CheckpointStore {
        CheckpointStore NONE = checkpoint -> {};
        void persist(SchematicBuildCheckpoint checkpoint) throws Exception;
    }

    /**
     * Production checkpoint sink.  The recovery manager owns the durable CAS; this sink only
     * retains the exact root projection until the bridge captures it.  It deliberately refuses to
     * persist before the manager binds its authenticated authority, so production cannot silently
     * fall back to {@link CheckpointStore#NONE}.
     */
    public static final class DurableAuthorityCheckpointStore implements CheckpointStore {
        private volatile SchematicBuildCheckpointAuthority.Bound authority;
        private volatile SchematicBuildCheckpoint latest;

        public void bind(SchematicBuildCheckpointAuthority.Bound authority) {
            Objects.requireNonNull(authority, "authority");
            if (this.authority != null && this.authority != authority) {
                throw new IllegalStateException("schematic checkpoint authority already bound");
            }
            this.authority = authority;
        }

        @Override
        public void persist(SchematicBuildCheckpoint checkpoint) {
            if (authority == null || !authority.isDurableAuthority()) {
                throw new IllegalStateException("schematic durable checkpoint authority unavailable");
            }
            latest = Objects.requireNonNull(checkpoint, "checkpoint");
        }

        public Optional<SchematicBuildCheckpoint> latest() {
            return Optional.ofNullable(latest);
        }
    }

    public interface FinalizedProtection {
        FinalizedProtection NONE = positions -> {};
        void commit(List<BlockPos> positions) throws Exception;
    }

    public record BuildPolicy(
            boolean freeBuilding,
            boolean ignoreBuildReach,
            boolean allowDirtScaffold,
            long hardDeadlineEpochMs,
            long activeTickBudget,
            int maxRepairPasses,
            int maxNoProgressRepeats,
            Predicate<BlockPos> hardProtected,
            Predicate<BlockPos> operationOwned,
            CheckpointStore checkpointStore,
            FinalizedProtection finalizedProtection,
            PlaceSchematicUnitTask.PayloadRuntime payloadRuntime,
            MaterialReservationService materialReservations
    ) {
        public BuildPolicy(
                boolean freeBuilding,
                boolean ignoreBuildReach,
                boolean allowDirtScaffold,
                long hardDeadlineEpochMs,
                long activeTickBudget,
                int maxRepairPasses,
                int maxNoProgressRepeats,
                Predicate<BlockPos> hardProtected,
                Predicate<BlockPos> operationOwned,
                CheckpointStore checkpointStore,
                FinalizedProtection finalizedProtection) {
            this(freeBuilding, ignoreBuildReach, allowDirtScaffold, hardDeadlineEpochMs,
                    activeTickBudget, maxRepairPasses, maxNoProgressRepeats, hardProtected,
                    operationOwned, checkpointStore, finalizedProtection,
                    PlaceSchematicUnitTask.PayloadRuntime.NONE, null);
        }

        public BuildPolicy(
                boolean freeBuilding,
                boolean ignoreBuildReach,
                boolean allowDirtScaffold,
                long hardDeadlineEpochMs,
                long activeTickBudget,
                int maxRepairPasses,
                int maxNoProgressRepeats,
                Predicate<BlockPos> hardProtected,
                Predicate<BlockPos> operationOwned,
                CheckpointStore checkpointStore,
                FinalizedProtection finalizedProtection,
                PlaceSchematicUnitTask.PayloadRuntime payloadRuntime) {
            this(freeBuilding, ignoreBuildReach, allowDirtScaffold, hardDeadlineEpochMs,
                    activeTickBudget, maxRepairPasses, maxNoProgressRepeats, hardProtected,
                    operationOwned, checkpointStore, finalizedProtection, payloadRuntime, null);
        }

        public BuildPolicy {
            if (hardDeadlineEpochMs <= 0L || activeTickBudget < 1L
                    || activeTickBudget > 20L * 60L * 60L * 24L * 30L) {
                throw new IllegalArgumentException("build deadline/budget out of bounds");
            }
            if (maxRepairPasses < 1 || maxRepairPasses > MAX_REPAIR_PASSES
                    || maxNoProgressRepeats < 1 || maxNoProgressRepeats > 64) {
                throw new IllegalArgumentException("build retry bounds out of bounds");
            }
            hardProtected = Objects.requireNonNull(hardProtected, "hardProtected");
            operationOwned = Objects.requireNonNull(operationOwned, "operationOwned");
            checkpointStore = Objects.requireNonNull(checkpointStore, "checkpointStore");
            finalizedProtection = Objects.requireNonNull(finalizedProtection, "finalizedProtection");
            payloadRuntime = Objects.requireNonNull(payloadRuntime, "payloadRuntime");
        }

        /** Returns a copy bound to the caller's existing chain-scoped ledger. */
        public BuildPolicy withMaterialReservations(MaterialReservationService reservations) {
            return new BuildPolicy(freeBuilding, ignoreBuildReach, allowDirtScaffold,
                    hardDeadlineEpochMs, activeTickBudget, maxRepairPasses, maxNoProgressRepeats,
                    hardProtected, operationOwned, checkpointStore, finalizedProtection,
                    payloadRuntime, Objects.requireNonNull(reservations, "reservations"));
        }

        /** Binds the manager's frozen cumulative budget; the task may not invent a new deadline. */
        public BuildPolicy withRecoveryBudget(long hardDeadlineEpochMs, long activeTickBudget) {
            return new BuildPolicy(freeBuilding, ignoreBuildReach, allowDirtScaffold,
                    hardDeadlineEpochMs, activeTickBudget, maxRepairPasses, maxNoProgressRepeats,
                    hardProtected, operationOwned, checkpointStore, finalizedProtection,
                    payloadRuntime, materialReservations);
        }

        /** Binds hard-lease mutation permission only after the durable operation id is allocated. */
        public BuildPolicy withOperationOwned(Predicate<BlockPos> operationOwned) {
            return new BuildPolicy(freeBuilding, ignoreBuildReach, allowDirtScaffold,
                    hardDeadlineEpochMs, activeTickBudget, maxRepairPasses, maxNoProgressRepeats,
                    hardProtected, Objects.requireNonNull(operationOwned, "operationOwned"),
                    checkpointStore, finalizedProtection, payloadRuntime, materialReservations);
        }

        public static BuildPolicy survival() {
            return new BuildPolicy(false, false, true,
                    System.currentTimeMillis() + 10 * 60_000L,
                    DEFAULT_ACTIVE_TICK_BUDGET, 8, 8,
                    ignored -> false, ignored -> false,
                    new DurableAuthorityCheckpointStore(), FinalizedProtection.NONE);
        }

        public static BuildPolicy freeBuildingDefaults() {
            BuildPolicy base = survival();
            return new BuildPolicy(true, base.ignoreBuildReach(), base.allowDirtScaffold(),
                    base.hardDeadlineEpochMs(), base.activeTickBudget(), base.maxRepairPasses(),
                    base.maxNoProgressRepeats(), base.hardProtected(), base.operationOwned(),
                    base.checkpointStore(), base.finalizedProtection(), base.payloadRuntime(),
                    base.materialReservations());
        }
    }

    private static final int MAX_MATERIAL_LINES = 256;
    private static final int MAX_STORAGE_CHECKPOINT_BYTES = 1_048_576;
    private static final int STORAGE_CHECKPOINT_CHUNK_CHARS = 136;

    /** Pure depletion seam shared by the focused material self-test. */
    static int materialRemainingAfterDebits(int requiredUnits, int verifiedDebitedUnits) {
        return materialRemainingAfterDebits(requiredUnits, 0, verifiedDebitedUnits);
    }

    static int materialRemainingAfterDebits(
            int requiredUnits, int replacementUnits, int verifiedDebitedUnits) {
        if (requiredUnits < 0 || verifiedDebitedUnits < 0) {
            throw new IllegalArgumentException("material units must be non-negative");
        }
        if (replacementUnits < 0) throw new IllegalArgumentException("replacement units must be non-negative");
        return Math.max(0, Math.addExact(requiredUnits, replacementUnits) - verifiedDebitedUnits);
    }

    /** Pure live-deficit seam: settled receipts reduce demand before live stock is compared. */
    static int materialLiveDeficit(int requiredUnits, int verifiedDebitedUnits, int availableUnits) {
        return materialLiveDeficit(requiredUnits, 0, verifiedDebitedUnits, availableUnits);
    }

    static int materialLiveDeficit(
            int requiredUnits, int replacementUnits, int verifiedDebitedUnits, int availableUnits) {
        if (availableUnits < 0) throw new IllegalArgumentException("available units must be non-negative");
        return Math.max(0, materialRemainingAfterDebits(
                requiredUnits, replacementUnits, verifiedDebitedUnits) - availableUnits);
    }

    /**
     * Converts an exact-key deficit into the absolute item-only target expected by ResourceTask.
     * ResourceTask cannot distinguish same-item stacks with different NBT/damage, so the current
     * item count must be offset before the child is created; the root still verifies the exact key.
     */
    static int exactAcquisitionTarget(long itemUnits, long exactDeficit) {
        if (itemUnits < 0 || exactDeficit < 0) {
            throw new IllegalArgumentException("acquisition units must be non-negative");
        }
        return Math.toIntExact(Math.addExact(itemUnits, exactDeficit));
    }

    static long exactAcquisitionDeficit(long expectedExactUnits, long exactUnits) {
        if (expectedExactUnits < 0 || exactUnits < 0) {
            throw new IllegalArgumentException("exact acquisition units must be non-negative");
        }
        return Math.max(0L, expectedExactUnits - exactUnits);
    }

    static boolean exactAcquisitionSatisfied(long exactUnits, long expectedExactUnits) {
        return exactUnits >= 0 && expectedExactUnits >= 0 && exactUnits >= expectedExactUnits;
    }

    /** Reconstructed roots must rescan before entering a material phase not persisted in the checkpoint. */
    static Phase normalizeRestoredMaterialPhase(Phase restoredPhase) {
        return switch (Objects.requireNonNull(restoredPhase, "restoredPhase")) {
            // ShoppingList is reconstructed from the live non-exact scan; it is not a durable
            // authority in the checkpoint. Rewind every pre-commit mutating phase so a restored
            // root can never issue a placement with an empty or stale material view.
            case CLAIM, GATHER, STAGE_STORAGE, BUILD_LAYER, DEFICIT, SCAFFOLD,
                    VERIFY, CLEAN_SCAFFOLD, FINALIZE_STORAGE -> Phase.RECONCILE;
            default -> restoredPhase;
        };
    }

    /** Keeps a recovered NOT_APPLIED prestate break on the frozen clear phase. */
    static Phase phaseAfterNotAppliedChild(String childKind) {
        Objects.requireNonNull(childKind, "childKind");
        try {
            return ChildKind.valueOf(childKind.toUpperCase(java.util.Locale.ROOT))
                    == ChildKind.BREAK_PRESTATE ? Phase.PRESTATE_CLEAR : Phase.RECONCILE;
        } catch (IllegalArgumentException invalid) {
            return Phase.RECONCILE;
        }
    }

    /** Admits only exact attempt-local NOT_APPLIED evidence against the authenticated physical before-state. */
    static boolean exactPrestateNotAppliedEvidence(
            SchematicBuildRecoveryTask.ChildEvidence evidence,
            String expectedBeforeDigest,
            String liveDigest) {
        return evidence != null
                && evidence.kind() == SchematicBuildRecoveryTask.ChildEvidence.Kind.NOT_APPLIED
                && expectedBeforeDigest != null
                && expectedBeforeDigest.equals(liveDigest);
    }

    /** Restores the exact root phase only for an in-progress generic recovery checkpoint. */
    static Phase recoverableTaskPhase(
            RecoveryCheckpoint.Phase genericPhase,
            Map<String, TypedValue> state) {
        Objects.requireNonNull(genericPhase, "genericPhase");
        Objects.requireNonNull(state, "state");
        Phase fallback = switch (genericPhase) {
            case DEBITING, MUTATING, BEFORE_SIDE_EFFECTS -> Phase.RECONCILE;
            case VERIFYING, COMPLETE -> Phase.COMMIT;
        };
        if (genericPhase == RecoveryCheckpoint.Phase.VERIFYING
                || genericPhase == RecoveryCheckpoint.Phase.COMPLETE) return fallback;
        TypedValue phaseValue = state.get(TASK_PHASE_OVERLAY_KEY);
        if (!(phaseValue instanceof TypedValue.TokenValue tokenValue)) return fallback;
        try {
            Phase restored = Phase.valueOf(
                    tokenValue.value().toUpperCase(java.util.Locale.ROOT));
            return restored == Phase.TERMINAL || restored == Phase.COMMIT ? null : restored;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** Pure commit-fault seam: only a completed soft commit or confirmed promotion can be successful. */
    static SchematicBuildOutcome.Status statusAfterCommitFault(
            boolean softCommitSucceeded, boolean promotionConfirmed) {
        return softCommitSucceeded || promotionConfirmed
                ? SchematicBuildOutcome.Status.SUCCESS
                : SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
    }

    /** A pending world/item effect cannot authorize terminal cleanup until its checkpoint is durable. */
    static boolean pendingTerminalAdmission(boolean hasPendingEffect, boolean durablyAdmitted) {
        return !hasPendingEffect || durablyAdmitted;
    }

    /** Exponential-but-bounded retry delay keeps a failing durable store from becoming a hot loop. */
    static long pendingTerminalRetryDelay(int failures) {
        int boundedFailures = Math.max(1, Math.min(failures, 7));
        return 1L << (boundedFailures - 1);
    }

    /** A recovered descriptor is classified only against its own frozen before/after digests. */
    enum RecoveredWorldDisposition {
        BEFORE,
        APPLIED,
        FOREIGN
    }

    static final int MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS = 4;

    static RecoveredWorldDisposition recoveredWorldDisposition(
            String beforeDigest, String afterDigest, String liveDigest) {
        Objects.requireNonNull(beforeDigest, "beforeDigest");
        Objects.requireNonNull(afterDigest, "afterDigest");
        Objects.requireNonNull(liveDigest, "liveDigest");
        if (afterDigest.equals(liveDigest)) return RecoveredWorldDisposition.APPLIED;
        if (beforeDigest.equals(liveDigest)) return RecoveredWorldDisposition.BEFORE;
        return RecoveredWorldDisposition.FOREIGN;
    }

    static boolean descriptorTargetIsAuthoritative(List<BlockPos> frozenTargets, BlockPos target) {
        Objects.requireNonNull(frozenTargets, "frozenTargets");
        Objects.requireNonNull(target, "target");
        return frozenTargets.stream().filter(Objects::nonNull).distinct().anyMatch(target::equals);
    }

    static boolean keyedTerminalDrainMayFinish(int attempts, boolean childSettled) {
        return childSettled;
    }

    static boolean terminalFailedBreakNeedsDrain(
            boolean terminal, boolean successful, boolean unresolvedEffect) {
        return terminal && !successful && unresolvedEffect;
    }

    static boolean keyedTerminalSettlementRequired(int attempts, boolean childSettled) {
        return !childSettled && attempts >= MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS;
    }

    static SchematicBuildOutcome.Status freezeTerminalDecision(
            SchematicBuildOutcome.Status existing, SchematicBuildOutcome.Status requested) {
        return existing == null ? Objects.requireNonNull(requested, "requested") : existing;
    }

    /** Stable, deduplicated success degradations for the split waypoint/soft-commit fence. */
    static List<String> successDegradationTokens(boolean promotionPending, boolean indexDegraded) {
        Set<String> tokens = new LinkedHashSet<>();
        if (promotionPending) tokens.add("waypoint_promotion_pending");
        if (indexDegraded) tokens.add("structure_waypoint_index_degraded");
        return List.copyOf(tokens);
    }

    static boolean materialDebitSettlementAccepted(
            DebitResult.Status status,
            boolean intentPresent,
            EffectIntent.State intentState,
            long appliedUnits,
            long movedUnits) {
        return (status == DebitResult.Status.SUCCESS
                || status == DebitResult.Status.PARTIAL_SUCCESS
                || status == DebitResult.Status.ALREADY_RECONCILED
                || status == DebitResult.Status.NO_EFFECT_RECONCILED)
                && intentPresent
                && intentState == EffectIntent.State.RECONCILED
                && appliedUnits == movedUnits;
    }

    private static final class MaterialLine {
        private final Item item;
        private final ItemStack exactTemplate;
        private final ResourceKey exactKey;
        private final String resourceId;
        private final int requiredUnits;
        private int reservedUnits;
        private int verifiedDebitedUnits;
        private int replacementUnits;

        private MaterialLine(ItemStack exactTemplate, ResourceKey exactKey, int requiredUnits) {
            this.exactTemplate = Objects.requireNonNull(exactTemplate, "exactTemplate").copy();
            if (this.exactTemplate.isEmpty()) throw new IllegalArgumentException("material template is empty");
            this.item = this.exactTemplate.getItem();
            this.exactKey = Objects.requireNonNull(exactKey, "exactKey");
            this.resourceId = token(exactKey.resourceId(), "material resourceId");
            if (requiredUnits < 1 || requiredUnits > MAX_CELLS) {
                throw new IllegalArgumentException("material requirement out of bounds");
            }
            this.requiredUnits = requiredUnits;
        }

        private int remainingUnits() {
            return materialRemainingAfterDebits(requiredUnits, replacementUnits, verifiedDebitedUnits);
        }

        private void setReplacementUnits(int target) {
            if (target < 0 || target > MAX_CELLS - requiredUnits) {
                throw new IllegalStateException("replacement material bound exceeded");
            }
            replacementUnits = target;
        }
    }

    /** Never reaches the scheduler; it exists only to reopen a durable child for live settlement. */
    private static final class RecoveredChildProbeTask extends Task {
        private final String identity;

        private RecoveredChildProbeTask(String identity) {
            this.identity = token(identity, "recovered child probe");
        }

        @Override protected void onStart() {
            throw new IllegalStateException("recovered child probe crossed the effect fence");
        }
        @Override protected Task onTick() {
            throw new IllegalStateException("recovered child probe crossed the effect fence");
        }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) {
            return other instanceof RecoveredChildProbeTask probe
                    && identity.equals(probe.identity);
        }
        @Override protected String toDebugString() { return "reconcile schematic child"; }
    }

    private record PlannedCell(CellSpec source, BlockPos target, BlockState desired) {
        String unitId() {
            return repairUnitId(source.recipeId(), target);
        }
    }

    /** Frozen interaction cursor and its exact live material/world handoff. */
    private record FrozenPlacement(
            VanillaPlacementRecipeResolver.InteractionPlan interaction,
            VanillaPlacementRecipeResolver.PlacementExecutionView execution) {
        private FrozenPlacement {
            Objects.requireNonNull(interaction, "interaction");
            Objects.requireNonNull(execution, "execution");
        }
    }

    private static final String EMPTY_SHA256 =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private final SchematicCatalogEntry catalogEntry;
    private final SchematicBlueprint blueprint;
    private final SchematicBlueprint frozenBlueprint;
    private final OperationMode mode;
    private final BlockPos origin;
    private final String rotationToken;
    private final BuildPolicy policy;
    private final Consumer<SchematicBuildOutcome> callback;
    private final UUID operationId;
    private final SchematicFaultPoint.Injector faults;
    private final List<PlannedCell> cells;
    private final List<BlockPos> requiredAir;
    private final List<BlockPos> actionClearance;
    /** Frozen NEW_BUILD-only terrain clearing authority supplied by site selection. */
    private SchematicPrestateClearPlan prestateClearPlan = SchematicPrestateClearPlan.none();
    private final String catalogRevision;
    private final String payloadHash;
    private final String semanticHash;
    private final String orientedHash;
    private final String dimensionsToken;
    private final SchematicCatalogEntry.RevisionKey expectedManualRevision;
    private final boolean reconstructedRoot;
    /** Frozen hard-lease site; both sets are rebuilt identically on transient recovery. */
    private final Set<BlockPos> leaseProtectedCells = new LinkedHashSet<>();
    private final Set<BlockPos> declaredLeaseMutations = new LinkedHashSet<>();
    private final Set<BlockPos> ownedPositions = new HashSet<>();
    private final Set<BlockPos> ownedScaffold = new LinkedHashSet<>();
    /** Frozen support plan; it is derived once before CLAIM and never grows after mutation begins. */
    private final Set<BlockPos> plannedScaffoldSupports = new LinkedHashSet<>();
    private final List<SchematicBuildCheckpoint.UnitReceipt> settledReceipts = new ArrayList<>();
    private final List<SchematicBuildOutcome.Deficit> deficits = new ArrayList<>();
    /** Frozen from the first live non-exact final-placement scan; never expanded after mutation. */
    private final List<MaterialLine> shoppingList = new ArrayList<>();
    /** Same-object replacement demand is live-derived and idempotent across repeated scans. */
    private final Map<String, Integer> replacementDemandUnits = new HashMap<>();
    private final Map<String, Integer> replacementDebitedUnits = new HashMap<>();
    private final AtomicBoolean callbackFired = new AtomicBoolean();
    private final Set<BlockPos> temporaryStorageCells = new LinkedHashSet<>();
    private final Set<String> temporaryStorageDegradations = new LinkedHashSet<>();
    private final List<String> frozenActionPlanTokens = new ArrayList<>();
    /** Exact resolver-authenticated action recipes loaded from the immutable site sidecar. */
    private final Map<BlockPos, SchematicScaffoldFeasibility.ActionPlan> frozenActionPlans =
            new HashMap<>();
    private SchematicBuildSiteSelectionCodec.Authority frozenSiteAuthority;
    private SchematicBuildSiteAuthorityStore.Reference frozenSiteReference;
    private SchematicTemporaryStorageCheckpointStore temporaryStorageCheckpointStore;
    /** Exact immutable snapshot referenced by the currently durable generic root checkpoint. */
    private SchematicTemporaryStorageCheckpointStore.TicketReference temporaryStorageReference;
    /** Staged snapshot which is not authoritative until the next keyed child CAS acknowledges it. */
    private SchematicTemporaryStorageCheckpointStore.TicketReference pendingTemporaryStorageReference;
    private boolean pendingTemporaryStorageReferenceDurablyAcknowledged;
    private StorageStage storageStage = StorageStage.NOT_EVALUATED;
    private MinecraftTemporaryStorageAdapter temporaryStorage;
    private MinecraftTemporaryStorageAdapter.PlacementPlan temporaryStoragePlacement;
    private MinecraftTemporaryStorageAdapter.PlacementChildIntent activeStoragePlacement;
    private MinecraftTemporaryStorageAdapter.TransferIntentProposal activeStorageTransferProposal;
    private TemporaryStorageRuntime.TransferChild activeStorageTransfer;
    private MinecraftTemporaryStorageAdapter.RemovalChildIntent activeStorageRemoval;
    private UUID activeStorageRemovalSiteId;
    private final List<BreakSchematicBlockTask> settledStorageRemovalChildren = new ArrayList<>();
    private int storageRemovalCursor;
    private int storageChestUnits;
    private long storageRecoverySequence;
    private long storageDemandSequence;

    private SchematicBuildCheckpoint checkpoint;
    private SchematicBuildCheckpoint.PendingReceipt recoveredPending;
    /** True only after a captured child effect has been admitted by the durable checkpoint store. */
    private boolean pendingCheckpointDurablyAdmitted;
    /** First terminal decision held until a pending child checkpoint is durably admitted. */
    private SchematicBuildOutcome.Status deferredTerminalStatus;
    private String deferredTerminalReason;
    /** Bounded retry clock for a pending terminal admission; it continues across transient pause. */
    private long pendingTerminalRetryClock;
    private long pendingTerminalRetryAt;
    private int pendingTerminalRetryFailures;
    private SchematicRepairPlan repairPlan;
    private Task activeChild;
    private final SchematicPlacementObstruction placementObstruction = new SchematicPlacementObstruction();
    private Task placementObstructionMovement;
    private boolean placementObstructionFeedbackEmitted;
    private SchematicBuildRecoveryTask.CheckpointPublisher placementCheckpointPublisher;
    private PlannedCell activeCell;
    private MaterialLine activeMaterialLine;
    private ResourceKey activePrestateToolKey;
    private long activePrestateToolTargetUnits;
    private SchematicPrestateClearPlan.Entry activePrestateEntry;
    private SchematicScaffoldFeasibility.ActionPlan activeScaffoldAction;
    private int activeScaffoldPathIndex = -1;
    private SchematicBuildCheckpoint.ScaffoldSupportIdentity activeScaffoldCleanupIdentity;
    private ChildKind activeChildKind = ChildKind.NONE;
    private int repairPass;
    private int noProgressRepeats;
    private int cursor;
    private long activeTicks;
    private Phase phase = Phase.PREFLIGHT;
    private String activeStepId = "root";
    private UUID activeAttemptId = UUID.randomUUID();
    private boolean leaseHeld;
    private boolean releaseLeaseWhenChildrenStop;
    private boolean releaseMaterialsWhenChildrenStop;
    private boolean materialsReleased;
    private boolean protectionBehaviourPushed;
    private boolean shoppingListFrozen;
    private boolean admissionComplete;
    private boolean scaffoldPlanFrozen;
    private boolean scaffoldPlanFrozenEmpty;
    private boolean materialReadPending;
    private PlayerPlacedBlockStore.HardLease hardLease;
    private String leaseFailureReason = "hard_lease_unavailable";
    private EllieGPSAccess waypointAccess;
    private EllieGPSStorageScope waypointScope;
    private WaypointRecord waypointRecord;
    private StructureWaypointData waypointData;
    private String waypointId;
    private boolean waypointRegistered;
    private boolean waypointIndexDegraded;
    private boolean trackingStartedFeedbackEmitted;
    private boolean trackingIndexDegradedFeedbackEmitted;
    private boolean repairStartedFeedbackEmitted;
    private boolean waypointSoftCommitSucceeded;
    private boolean waypointPromotionPending;
    private boolean waypointPromotionConfirmed;
    private boolean transientCheckpointPrepared;
    private boolean terminal;
    private boolean terminalSettlementPending;
    private boolean successful;
    private String designError;
    private SchematicBuildOutcome outcome;
    private String reason = "pending";
    private String dimensionId = "unknown:missing";
    private String catalogGeneration = "catalog:unbound";
    private String finalObservedFingerprint = EMPTY_SHA256;
    private String frozenWaypointType = WaypointTypes.IN_PROGRESS_BUILD;
    private String frozenWaypointIdentity = "identity:unbound";
    private String frozenWaypointProgress = "progress:unknown";
    private String frozenSettingsToken = "settings:unbound";
    private String policyAuthorityToken = "policy:schematic_build_v2";
    private SchematicBuildCheckpointAuthority.Bound checkpointAuthority;
    private UUID checkpointExecutionId;
    /** The manager-bound root capability is retained so every child is narrowed to one exact key. */
    private SchematicBuildKeyedStepExecutor.Bound rootKeyedStepExecutor;
    private SchematicBuildKeyedStepExecutor.Bound boundKeyedStepExecutor;
    /** One installed-root child capability; it is never replaced while its key is unresolved. */
    private SchematicBuildKeyedStepExecutor.RootOwnedChild keyedActiveChild;
    private SchematicBuildKeyedStepExecutor.ChildKey keyedActiveChildKey;
    private SchematicBuildRecoveryTask.RecoveredChild recoveredKeyedChild;
    /** Classification of the one recovered descriptor; never inferred from another unit. */
    private RecoveredDescriptorState recoveredDescriptorState = RecoveredDescriptorState.NONE;
    private boolean preparingRecoveredKeyedChild;
    private CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> keyedLifecycleStage;
    /** Exact local evidence retained across a transient child object replacement. */
    private final Map<SchematicBuildKeyedStepExecutor.ChildKey,
            SchematicBuildRecoveryTask.ChildEvidence> keyedEvidence = new HashMap<>();
    /** Terminal decisions wait here until the installed child reaches SETTLED. */
    private SchematicBuildOutcome.Status deferredKeyedTerminalStatus;
    private String deferredKeyedTerminalReason;
    private int keyedTerminalDrainAttempts;
    private boolean keyedChildPausedBeforeEffect;
    private boolean keyedChildReturnedToScheduler;
    /** Storage transfer settlement is prepared once, then the keyed receipt is persisted. */
    private TemporaryStorageRuntime.RuntimeResult activeStorageTransferSettlement;
    /** Complete receipt/settled/remainder tuple waiting for the same keyed child CAS. */
    private TemporaryStorageRuntime.StorageSettlementSnapshot activeStorageSettlementSnapshot;
    private String materialDebitRootStepId;
    private UUID materialDebitRootAttemptId;
    private boolean materialDebitChildContext;
    private ResourceKey activeMaterialDebitKey;
    private int activeMaterialDebitUnits;
    private EffectIntent activeMaterialDebitIntent;
    private ClaimBackedReservationService.PreparedDebitOperation activeMaterialDebitPreparation;
    private ClaimBackedReservationService.DecodedIntentReconciliation activeMaterialDebitReconciliation;
    private boolean activeMaterialDebitReconciled;
    /** A finalized zero-effect debit must close this child; its intent cannot authorize a retry. */
    private boolean materialDebitNoEffectSettlement;

    // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Bounded disk-only snapshots; no clocks/counters in change identity.
    private int debugStallLines;
    private long debugStallLastLogNanos;
    private long debugStallStateSinceNanos;
    private String debugStallState = "";
    private String debugStallLoggedState = "";
    private String debugStallRoot = "not_sampled";
    private String debugStallKeyed = "not_sampled";
    private String debugStallJournal = "not_sampled";
    private String debugStallLive = "not_sampled";
    private String debugStallDebit = "not_sampled";
    private String debugStallGuard = "not_sampled";

    /** All reads here are passive; diagnostic failure cannot change the root tick result. */
    private void debugPlacementStallSnapshot() {
        try {
            if (debugStallLines >= 256 || !placementObstruction.hasState()) return;
            long now = System.nanoTime();
            PlaceSchematicUnitTask place = activeChild instanceof PlaceSchematicUnitTask value
                    ? value : null;
            String child = activeChild == null ? "none" : activeChild.getClass().getSimpleName();
            String target = place == null ? "none" : encodePosition(place.target());
            String physical = place == null ? "not_sampled" :
                    "finished:" + place.isFinished() + ",stopped:" + place.stopped()
                            + ",reason:" + debugStallText(place.controlledReason(), 96);
            String state = "phase=" + phase + " at=" + debugStallRoot
                    + " child=" + debugStallText(child, 64) + " target=" + target
                    + " attempt=" + activeAttemptId + " physical=" + physical
                    + " keyed=" + (keyedActiveChild == null ? "none" : keyedActiveChild.state())
                    + " path=" + debugStallKeyed + " stagePresent=" + (keyedLifecycleStage != null)
                    + " journal=" + debugStallText(debugStallJournal, 160)
                    + " live=" + debugStallText(debugStallLive, 160)
                    + " debit=" + debugStallText(debugStallDebit, 180)
                    + " intent=" + (activeMaterialDebitIntent == null ? "none"
                    : activeMaterialDebitIntent.state() + ":" + activeMaterialDebitIntent.appliedUnits())
                    + " debitReconciled=" + activeMaterialDebitReconciled
                    + " debitPending=" + (activeMaterialDebitPreparation != null) + ":"
                    + (activeMaterialDebitReconciliation != null)
                    + " obstruction=" + placementObstruction.checkpointToken()
                    + " plannerGuard=" + debugStallText(debugStallGuard, 96)
                    + " movement=" + (placementObstructionMovement != null)
                    + " terminal=" + terminal + ":" + deferredTerminalStatus + ":" + deferredKeyedTerminalStatus
                    + " suspended=" + transientCheckpointPrepared
                    + " rootReason=" + debugStallText(reason, 96);
            if (!state.equals(debugStallState)) {
                debugStallState = state;
                debugStallStateSinceNanos = now;
            }
            boolean changed = !state.equals(debugStallLoggedState);
            long sinceLog = now - debugStallLastLogNanos;
            if (debugStallLines > 0 && (sinceLog < 1_000_000_000L
                    || (!changed && sinceLog < 5_000_000_000L))) return;
            String details = "";
            if (place != null) {
                PlaceSchematicUnitTask.Receipt receipt = place.receipt().orElse(null);
                boolean anchorLoaded = controller != null && controller.getWorld() != null
                        && com.player2.playerengine.util.helpers.ChunkReadiness.isReady(controller.getWorld(), place.target());
                String observed = anchorLoaded
                        ? debugStallText(controller.getWorld().getBlockState(place.target()).toString(), 144)
                        : "anchor_unloaded";
                details = " desired=" + debugStallText(place.desired().toString(), 144)
                        + " observed=" + observed + " attempts=" + place.attempts()
                        + " receipt=" + (receipt == null ? "none"
                        : "world:" + receipt.worldApplied() + ",debit:" + receipt.itemDebited()
                        + ",units:" + receipt.itemUnits() + ",after:" + debugStallText(receipt.afterFingerprint(), 16));
            }
            debugStallLastLogNanos = now;
            debugStallLoggedState = state;
            debugStallLines++;
            String line = "op=" + operationId + " seq=" + debugStallLines
                    + " event=" + (debugStallLines == 256 ? "limit" : changed ? "change" : "heartbeat")
                    + " activeTicks=" + activeTicks
                    + " unchangedMs=" + ((now - debugStallStateSinceNanos) / 1_000_000L)
                    + " obstructionMs=" + placementObstruction.elapsed(System.currentTimeMillis())
                    + " " + state + details + (debugStallLines == 256 ? " LIMIT_REACHED" : "");
            Debug.LOGGER.info("[DBG schematic-placement-stall-2026-09-13] {}", debugStallText(line, 1800));
        } catch (RuntimeException ignored) {
            // No logging, exception text, world mutation, or reconciliation in this failure path.
        }
    }

    private static String debugStallText(String value, int limit) {
        if (value == null) return "null";
        return value.substring(0, Math.min(value.length(), limit)).replace('\r', ' ').replace('\n', ' ');
    }
    // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
    public SchematicBuildTask(
            SchematicCatalogEntry catalogEntry,
            OperationMode mode,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback) {
        this(null, catalogEntry, mode, origin, rotationToken, policy, callback,
                SchematicFaultPoint.Injector.NONE, null, null, null, true);
    }

    public SchematicBuildTask(
            PlayerEngineController controller,
            SchematicCatalogEntry catalogEntry,
            OperationMode mode,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback,
            SchematicFaultPoint.Injector faults) {
        this(controller, catalogEntry, mode, origin, rotationToken, policy, callback,
                faults, null, null, null, true);
    }

    public SchematicBuildTask(
            PlayerEngineController controller,
            SchematicCatalogEntry catalogEntry,
            OperationMode mode,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback,
            SchematicFaultPoint.Injector faults,
            SchematicCatalogEntry.RevisionKey expectedManualRevision) {
        this(controller, catalogEntry, mode, origin, rotationToken, policy, callback,
                faults, expectedManualRevision, null, null, true);
    }

    /** Recovery seam retaining the persisted root identity and frozen checkpoint. */
    public SchematicBuildTask(
            PlayerEngineController controller,
            SchematicCatalogEntry catalogEntry,
            OperationMode mode,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback,
            SchematicFaultPoint.Injector faults,
            SchematicCatalogEntry.RevisionKey expectedManualRevision,
            SchematicBuildCheckpoint restoredCheckpoint) {
        this(controller, catalogEntry, mode, origin, rotationToken, policy, callback,
                faults, expectedManualRevision,
                restoredCheckpoint == null ? null : restoredCheckpoint.operationId(),
                restoredCheckpoint, true);
    }

    /** Recovery factory constructor; the durable operation identity never comes from a new UUID. */
    public SchematicBuildTask(
            PlayerEngineController controller,
            SchematicCatalogEntry catalogEntry,
            OperationMode mode,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback,
            SchematicFaultPoint.Injector faults,
            SchematicCatalogEntry.RevisionKey expectedManualRevision,
            UUID operationId,
            SchematicBuildCheckpoint restoredCheckpoint) {
        this(controller, catalogEntry, mode, origin, rotationToken, policy, callback,
                faults, expectedManualRevision, operationId, restoredCheckpoint, true);
    }

    private SchematicBuildTask(
            PlayerEngineController controller,
            SchematicCatalogEntry catalogEntry,
            OperationMode mode,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback,
            SchematicFaultPoint.Injector faults,
            SchematicCatalogEntry.RevisionKey expectedManualRevision,
            UUID restoredOperationId,
            SchematicBuildCheckpoint restoredCheckpoint,
            boolean canonicalConstructor) {
        this.controller = controller;
        SchematicCatalogEntry typedEntry = Objects.requireNonNull(catalogEntry, "catalogEntry");
        this.catalogEntry = typedEntry;
        this.frozenBlueprint = Objects.requireNonNull(typedEntry.blueprint(), "catalog blueprint");
        this.blueprint = frozenBlueprint;
        this.mode = Objects.requireNonNull(mode, "mode");
        this.origin = Objects.requireNonNull(origin, "origin").immutable();
        this.rotationToken = normalizeRotation(rotationToken);
        this.policy = Objects.requireNonNull(policy, "policy");
        this.callback = Objects.requireNonNull(callback, "callback");
        this.operationId = restoredOperationId == null ? UUID.randomUUID() : restoredOperationId;
        this.faults = Objects.requireNonNull(faults, "faults");
        this.expectedManualRevision = expectedManualRevision;
        this.checkpoint = restoredCheckpoint;
        this.reconstructedRoot = restoredCheckpoint != null;
        if (!typedEntry.allowedRotations().contains(cardinalRotation(this.rotationToken))) {
            this.designError = "rotation_not_allowed";
        }
        this.cells = transformedCells(cellsOf(this.blueprint));
        this.requiredAir = transformedPositions(positionsOf(this.blueprint, "requiredAirCells"));
        this.actionClearance = transformedPositions(positionsOf(this.blueprint, "actionClearanceCells"));
        this.catalogRevision = typedEntry.revisionKey().stableId();
        this.payloadHash = typedEntry.payloadSha256();
        this.semanticHash = typedEntry.semanticFingerprintSha256();
        this.orientedHash = orientedBlueprintHash();
        this.dimensionsToken = dimensionsOf(this.blueprint.dimensions().rotated(
                cardinalRotation(this.rotationToken)));
        for (PlannedCell cell : cells) {
            for (BlockPos position : logicalLeaseMutationCells(cell.target(), cell.desired())) {
                addLeaseCell(position, true);
            }
            // Candidate support is protected from concurrent writes, but becomes an authorized
            // mutation only when the frozen scaffold plan actually selects it.
            addLeaseCell(cell.target().below(), false);
        }
        for (BlockPos position : requiredAir) addLeaseCell(position, false);
        for (BlockPos position : actionClearance) addLeaseCell(position, false);
        if (restoredCheckpoint != null) restoreTemporaryStorageLeaseCells(restoredCheckpoint);
    }

    /** Frozen hard-lease cells for explicit multipart and neighbour-derived vanilla mutations. */
    static List<BlockPos> logicalLeaseMutationCells(BlockPos target, BlockState desired) {
        return VanillaPlacementRecipeResolver.logicalMutationFootprint(target, desired);
    }

    public static SchematicBuildTask newBuild(
            SchematicCatalogEntry catalogEntry, BlockPos origin, String rotationToken, BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback) {
        return new SchematicBuildTask(catalogEntry, OperationMode.NEW_BUILD, origin, rotationToken, policy, callback);
    }

    /** Manual repair authority pinned to the immutable catalog revision key saved by WS3. */
    public static SchematicBuildTask manualRepair(
            SchematicCatalogEntry catalogEntry,
            SchematicCatalogEntry.RevisionKey expectedRevision,
            BlockPos origin,
            String rotationToken,
            BuildPolicy policy,
            Consumer<SchematicBuildOutcome> callback) {
        return new SchematicBuildTask(null, catalogEntry, OperationMode.MANUAL_REPAIR, origin,
                rotationToken, policy, callback, SchematicFaultPoint.Injector.NONE, expectedRevision);
    }

    @Override
    protected void onStart() {
        transientCheckpointPrepared = false;
        if (terminal) return;
        placementObstruction.resume();
        if (controller == null || controller.getEntity() == null || controller.getWorld() == null) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "context_unavailable");
            return;
        }
        String liveDimension = controller.getWorld().dimension().location().toString();
        if (checkpoint != null && !liveDimension.equals(checkpoint.dimensionId())) {
            finish(SchematicBuildOutcome.Status.UNLOADED, "checkpoint_dimension_mismatch");
            return;
        }
        dimensionId = liveDimension;
        if (cells.isEmpty() || cells.size() > MAX_CELLS) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, "blueprint_cells_invalid");
            return;
        }
        if (designError != null) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, designError);
            return;
        }
        if (mode == OperationMode.MANUAL_REPAIR) {
            if (expectedManualRevision == null) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "manual_revision_required");
                return;
            }
            if (!revisionMatches(expectedManualRevision, catalogEntry, catalogRevision)) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "manual_revision_mismatch");
                return;
            }
        }
        if (!entryValidated()) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, "catalog_entry_not_validated");
            return;
        }
        if (!preflightGeometry()) {
            finish("chunk_unloaded".equals(reason)
                            ? SchematicBuildOutcome.Status.UNLOADED
                            : SchematicBuildOutcome.Status.UNSAFE,
                    reason);
            return;
        }
        if (!acquireLease()) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, leaseFailureReason);
            return;
        }
        pushProtectionBehaviour();
        if (!bindStructureWaypoint()) {
            return;
        }
        if (checkpoint == null) {
            phase = Phase.FREEZE;
            checkpoint = checkpoint(false);
            if (!persistCheckpoint()) return;
            phase = initialMutationPhase();
            checkpoint = checkpoint(false);
        } else {
            if (checkpoint.operationId().equals(operationId)
                    && checkpoint.hardDeadlineEpochMs() == policy.hardDeadlineEpochMs()
                    && checkpoint.remainingActiveTickBudget() <= policy.activeTickBudget()
                    && checkpoint.repairPass() <= policy.maxRepairPasses()
                    && checkpoint.noProgressRepeats() <= policy.maxNoProgressRepeats()) {
                // The restored checkpoint is the only authority for remaining work; policy/deadline
                // mismatches are rejected before any world or inventory mutation.
            } else {
                finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "checkpoint_policy_mismatch");
                return;
            }
            if (!checkpoint.sameRoot(checkpointForCurrentRoot())) {
                finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "checkpoint_root_mismatch");
                return;
            }
            restoreCheckpoint(checkpoint);
            if (terminal) return;
        }
    }

    static Phase initialMutationPhase() {
        return Phase.RECONCILE;
    }

    private Phase postAdmissionPhase() {
        return postAdmissionPhase(mode, !prestateClearPlan.isEmpty(), admissionComplete);
    }

    static Phase postAdmissionPhase(
            OperationMode mode, boolean hasPrestateClearPlan, boolean alreadyAdmitted) {
        // Later placement deficits may replenish materials, but cannot restart the frozen clear.
        // Clear-tool acquisition has its own PRESTATE_TOOL route back to PRESTATE_CLEAR.
        return !alreadyAdmitted && mode == OperationMode.NEW_BUILD && hasPrestateClearPlan
                ? Phase.PRESTATE_CLEAR : Phase.BUILD_LAYER;
    }

    @Override
    protected Task onTick() {
        if (terminal) return null;
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Capture the existing return path without changing any branch.
        debugStallRoot = "root_entry";
        try {
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        placementObstructionMovement = null;
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: deferred_keyed_terminal.
        debugStallRoot = "deferred_keyed_terminal";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (deferredKeyedTerminalStatus != null) {
            if (!drainDeferredKeyedTerminal()) return null;
            SchematicBuildOutcome.Status status = deferredKeyedTerminalStatus;
            String deferredReason = deferredKeyedTerminalReason;
            deferredKeyedTerminalStatus = null;
            deferredKeyedTerminalReason = null;
            finish(status, deferredReason);
            return null;
        }
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: deferred_terminal.
        debugStallRoot = "deferred_terminal";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (deferredTerminalStatus != null) {
            pendingTerminalRetryClock = Math.min(Long.MAX_VALUE - 1, pendingTerminalRetryClock + 1);
            activeTicks = Math.min(Long.MAX_VALUE - 1, activeTicks + 1);
            // The original deadline/budget still advances while a pending receipt waits for durable
            // admission.  It cannot authorize cleanup or callback delivery, so we retain the typed
            // decision and only record the bounded wait condition instead of terminalizing blind.
            if (System.currentTimeMillis() >= policy.hardDeadlineEpochMs()
                    || activeTicks >= policy.activeTickBudget()) {
                reason = "pending_checkpoint_admission_wait";
            }
            if (pendingTerminalRetryClock < pendingTerminalRetryAt) return null;
            retryDeferredTerminal();
            return null;
        }
        if (controller == null || controller.getEntity() == null || controller.getWorld() == null) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "context_unavailable");
            return null;
        }
        if (!dimensionId.equals(currentDimension())) {
            finish(SchematicBuildOutcome.Status.UNLOADED, "dimension_changed");
            return null;
        }
        activeTicks++;
        if (activeChild instanceof PlaceSchematicUnitTask place
                && (SchematicPlacementObstruction.TIMEOUT.equals(place.controlledReason())
                || SchematicPlacementObstruction.PERSISTENCE_FAILURE.equals(place.controlledReason()))) {
            finish(mapChildFailure(place.controlledReason()), place.controlledReason());
            return null;
        }
        if (System.currentTimeMillis() >= policy.hardDeadlineEpochMs()
                || activeTicks >= policy.activeTickBudget()) {
            boolean unloadedWait = waitingOnUnloadedFootprint();
            finish(deadlineStatus(unloadedWait),
                    unloadedWait ? "chunk_unloaded_deadline" : "deadline_exhausted");
            return null;
        }
        if (recoveredKeyedChild != null && activeChild == null) {
            if (!prepareRecoveredKeyedChild()) return null;
            if (terminal) return null;
        }
        if (recoveredDescriptorState == RecoveredDescriptorState.FOREIGN
                && deferredKeyedTerminalStatus == null && !terminal) {
            // The descriptor's exact target is foreign.  Freeze this conflict as the first
            // terminal decision; the keyed drain below still owns the exact child reconciliation.
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "foreign_drift");
            if (!terminal) return null;
        }
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: recovered_pending.
        debugStallRoot = "recovered_pending";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (recoveredPending != null) {
            if (!reconcileRecoveredPending()) return null;
            if (terminal) return null;
        }
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: active_child.
        debugStallRoot = "active_child";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (activeChild != null) {
            if (recoveredDescriptorState == RecoveredDescriptorState.BEFORE) {
                if (!settleRecoveredNotAppliedBeforeScheduler()) return null;
                if (keyedActiveChild != null
                        && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) {
                    return null;
                }
                discardDurablyNotAppliedChild();
            }
            if (activeChild == null) return null;
            if (keyedChildPausedBeforeEffect) {
                keyedChildPausedBeforeEffect = false;
                Task resumed = keyedChildForScheduler();
                if (resumed == null) return null;
                checkpoint = checkpoint(false);
                if (!persistCheckpoint()) return null;
                return resumed;
            }
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: active_child_dispatch.
            debugStallRoot = "active_child_dispatch";
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            if (childNeedsTick(activeChild)) {
                Task admitted = keyedChildForScheduler();
                if (admitted == null) return null;
                checkpoint = checkpoint(false);
                if (!persistCheckpoint()) return null;
                return admitted;
            }
            if (activeChild instanceof BreakSchematicBlockTask broken
                    && terminalFailedBreakNeedsDrain(
                    broken.isFinished(), broken.isSuccessful(), broken.hasUnresolvedEffect())) {
                finish(activeChildKind == ChildKind.BREAK_PRESTATE
                                && "prestate_drift".equals(broken.controlledReason())
                                ? SchematicBuildOutcome.Status.FOREIGN_CONFLICT
                                : mapChildFailure(broken.controlledReason()),
                        broken.controlledReason());
                return null;
            }
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: settle_keyed_child.
            debugStallRoot = "settle_keyed_child";
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            if (!settleKeyedChildBeforeRoot()) return null;
            if (keyedActiveChild != null
                    && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) {
                return null;
            }
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: settle_root_receipt.
            debugStallRoot = "settle_root_receipt";
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            if (materialDebitNoEffectSettlement) {
                discardDurablyNotAppliedChild();
                return null;
            }
            settleChild();
            if (terminal) return null;
            if (activeChild instanceof PlaceSchematicUnitTask) {
                placementObstruction.observe(false, System.currentTimeMillis());
            }
            clearKeyedChild();
            activeChild = null;
            activeCell = null;
            activeMaterialLine = null;
            activeChildKind = ChildKind.NONE;
            recoveredKeyedChild = null;
            preparingRecoveredKeyedChild = false;
        }

        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: phase_dispatch.
        debugStallRoot = "phase_dispatch";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        switch (phase) {
            case PREFLIGHT, FREEZE, REGISTER_BUILD_WAYPOINT, SCAFFOLD -> {
                phase = initialMutationPhase();
            }
            case PRESTATE_CLEAR -> {
                if (!admissionComplete) {
                    phase = Phase.RECONCILE;
                    return null;
                }
                if (startPrestateClear()) {
                    checkpoint = checkpoint(false);
                    if (!persistCheckpoint()) return null;
                    return keyedChildForScheduler();
                }
                if (terminal || phase == Phase.PRESTATE_CLEAR) return null;
            }
            case RECONCILE -> {
                if (admissionComplete) {
                    phase = Phase.BUILD_LAYER;
                    return null;
                }
                if (!scanLivePlan()) return null;
                if (repairPlan.hasUnloaded()) return null;
                if (!repairPlan.finalExact()) {
                    if (!shoppingListFrozen && !freezeShoppingList()) return null;
                    phase = Phase.CLAIM;
                    return null;
                }
                phase = Phase.VERIFY;
            }
            case CLAIM -> {
                if (!claimMaterials()) return null;
                if (policy.freeBuilding()) {
                    if (!proveMaterialCapacity()) return null;
                    phase = postAdmissionPhase();
                    admissionComplete = true;
                } else {
                    phase = Phase.STAGE_STORAGE;
                }
            }
            case GATHER -> {
                if (startMaterialGather()) {
                    checkpoint = checkpoint(false);
                    if (!persistCheckpoint()) return null;
                    return keyedChildForScheduler();
                }
                if (terminal || materialReadPending) return null;
                if (!proveMaterialCapacity()) return null;
                phase = postAdmissionPhase();
                admissionComplete = true;
            }
            case STAGE_STORAGE -> {
                if (advanceTemporaryStorageStaging()) {
                    checkpoint = checkpoint(false);
                    if (!persistCheckpoint()) return null;
                    return keyedChildForScheduler();
                }
                if (terminal) return null;
                if (storageStage == StorageStage.READY || storageStage == StorageStage.NOT_NEEDED) {
                    if (!proveMaterialCapacity()) return null;
                    phase = Phase.GATHER;
                }
            }
            case DEFICIT -> {
                if (!reconcileMaterialDeficit()) return null;
            }
            case BUILD_LAYER -> {
                if (!scanLivePlan()) return null;
                if (repairPlan.hasUnloaded()) return null;
                if (!repairPlan.finalExact()) {
                    // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: build_next_unit.
                    debugStallRoot = "build_next_unit";
                    // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
                    startNextUnit();
                    if (activeChild != null) {
                        checkpoint = checkpoint(false);
                        if (!persistCheckpoint()) return null;
                    }
                    // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Root return selector: build_child_dispatch.
                    debugStallRoot = "build_child_dispatch";
                    // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
                    return placementChildForScheduler();
                }
                phase = Phase.VERIFY;
            }
            case VERIFY -> {
                if (!scanLivePlan()) return null;
                if (!repairPlan.finalExact()) {
                    phase = Phase.BUILD_LAYER;
                    return null;
                }
                if (!verifyPermanentFoundation()) return null;
                phase = Phase.CLEAN_SCAFFOLD;
            }
            case CLEAN_SCAFFOLD -> {
                if (startScaffoldCleanup()) {
                    checkpoint = checkpoint(false);
                    if (!persistCheckpoint()) return null;
                    return keyedChildForScheduler();
                }
                if (terminal) return null;
                phase = Phase.FINALIZE_STORAGE;
            }
            case FINALIZE_STORAGE -> {
                if (advanceTemporaryStorageFinalization()) {
                    checkpoint = checkpoint(false);
                    if (!persistCheckpoint()) return null;
                    return keyedChildForScheduler();
                }
                if (terminal) return null;
                if (storageStage == StorageStage.COMPLETE
                        || storageStage == StorageStage.RESIDUE
                        || storageStage == StorageStage.NOT_NEEDED) {
                    phase = Phase.COMMIT;
                }
            }
            case COMMIT -> commit();
            case TERMINAL -> { return null; }
        }
        persistCheckpoint();
        return placementChildForScheduler();
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Snapshot once after the tick, including every early return.
        } finally {
            debugPlacementStallSnapshot();
        }
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
    }

    /** BUILD_LAYER must dispatch the planner's self-step-away even before it creates a place child. */
    Task placementChildForScheduler() {
        return placementObstructionMovement != null
                ? placementObstructionMovement : keyedChildForScheduler();
    }

    /** Shared by parent dispatch and scheduler admission so a cold child follows the same decision. */
    private static boolean childNeedsTick(Task child) {
        return child != null && !child.stopped() && !childFinished(child);
    }

    /** A selected or journal-authorized child may still be waiting for its first framework tick. */
    private static boolean childFinished(Task child) {
        return child != null && child.hasStarted() && child.isFinished();
    }

    /**
     * Returns a physical child only after the authenticated root-owned begin CAS has completed.
     * A pending or already-settled marker never leaks a task into the scheduler.
     */
    private Task keyedChildForScheduler() {
        if (terminal || deferredTerminalStatus != null || deferredKeyedTerminalStatus != null
                || !childNeedsTick(activeChild)) return null;
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            place.bindObstructionRecovery(placementObstruction, this::persistPlacementObstruction,
                    this::placementEffectsPermitted);
        }
        if (rootKeyedStepExecutor == null || rootKeyedStepExecutor.executionId() == null) {
            // Fixtures which do not install the production bridge retain the historical scheduler
            // path; an installed checkpoint authority always fails closed instead.
            return checkpointAuthority == null ? activeChild : null;
        }
        if (!ensureKeyedChildStarted()) return null;
        if (keyedActiveChild == null) return null;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED
                && materialDebitNoEffectSettlement) {
            discardDurablyNotAppliedChild();
            return null;
        }
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED
                && !keyedChildReturnedToScheduler) {
            discardAlreadySettledChild();
            return null;
        }
        if (keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) return null;
        keyedChildReturnedToScheduler = true;
        return keyedActiveChild.taskForEffect();
    }

    private boolean ensureKeyedChildStarted() {
        if (activeChild == null || rootKeyedStepExecutor == null
                || rootKeyedStepExecutor.executionId() == null) return false;
        if (!promoteDurablyAcknowledgedTemporaryStorageCheckpoint()) return false;
        SchematicBuildKeyedStepExecutor.ChildKey requested;
        try {
            requested = rootKeyedStepExecutor.childKey(
                    keyedStepId(activeStepId), activeAttemptId,
                    activeChildKind.name().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException unavailable) {
            return false;
        }
        if (keyedActiveChild != null && !requested.equals(keyedActiveChild.key())) {
            if (keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) return false;
            clearKeyedChild();
        }
        if (keyedActiveChild == null) {
            try {
                keyedActiveChild = rootKeyedStepExecutor.openChild(requested, activeChild);
            } catch (RuntimeException rejected) {
                return false;
            }
            keyedActiveChildKey = requested;
            keyedLifecycleStage = null;
            keyedChildReturnedToScheduler = false;
        }
        SchematicBuildKeyedStepExecutor.State state = keyedActiveChild.state();
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Record existing keyed-start state before early returns.
        debugStallKeyed = "start_" + state;
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (state == SchematicBuildKeyedStepExecutor.State.NEW
                || state == SchematicBuildKeyedStepExecutor.State.BEGIN_PENDING) {
            if (keyedLifecycleStage == null) {
                try {
                    keyedLifecycleStage = keyedActiveChild.begin();
                } catch (RuntimeException unavailable) {
                    keyedLifecycleStage = null;
                    return false;
                }
            }
            SchematicBuildKeyedStepExecutor.JournalResult result = completedKeyedStage();
            if (result == null) return false;
            if (!result.acknowledged()) return false;
            if (!acknowledgeKeyedStorageCheckpoint(result)) return false;
            if (result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.RECONCILE_REQUIRED) {
                if (!driveKeyedReconciliation()) return false;
                state = keyedActiveChild.state();
            }
            if (result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                    || keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED) {
                return true;
            }
            state = keyedActiveChild.state();
        }
        if (state == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
            if (!driveKeyedReconciliation()) return false;
            state = keyedActiveChild.state();
        }
        if (state == SchematicBuildKeyedStepExecutor.State.SETTLE_PENDING) {
            return completePendingKeyedSettlement();
        }
        if (state == SchematicBuildKeyedStepExecutor.State.AUTHORIZED) {
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Identify material preparation admission guard.
            debugStallKeyed = "prepare_debit";
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            if (!ensureExactMaterialDebitPrepared()) return false;
            return keyedActiveChild.markEffectStarted()
                    || keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT;
        }
        return state == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT
                || state == SchematicBuildKeyedStepExecutor.State.SETTLED;
    }

    private SchematicBuildKeyedStepExecutor.JournalResult completedKeyedStage() {
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe stage presence without extra polling.
        debugStallKeyed = keyedLifecycleStage == null ? "stage_absent" : "stage_wait";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (keyedLifecycleStage == null) return null;
        java.util.concurrent.CompletableFuture<SchematicBuildKeyedStepExecutor.JournalResult> future;
        try {
            future = keyedLifecycleStage.toCompletableFuture();
            if (!future.isDone()) return null;
            SchematicBuildKeyedStepExecutor.JournalResult result = future.join();
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Capture existing journal result and retry/fence reason.
            debugStallKeyed = "stage_completed";
            debugStallJournal = activeAttemptId + ":" + (result == null ? "null_result"
                    : result.status() + ":" + result.resolution() + ":" + result.reasonToken());
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            keyedLifecycleStage = null;
            return result;
        } catch (RuntimeException failure) {
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe completion failure without exception text.
            debugStallJournal = activeAttemptId + ":stage_failed";
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            keyedLifecycleStage = null;
            return null;
        }
    }

    /** Promotes only a snapshot included in an acknowledged keyed-journal CAS. */
    private boolean acknowledgeKeyedStorageCheckpoint(
            SchematicBuildKeyedStepExecutor.JournalResult result) {
        if (result == null || !result.acknowledged()
                || pendingTemporaryStorageReference == null) return true;
        pendingTemporaryStorageReferenceDurablyAcknowledged = true;
        return promoteDurablyAcknowledgedTemporaryStorageCheckpoint();
    }

    private boolean promoteDurablyAcknowledgedTemporaryStorageCheckpoint() {
        if (pendingTemporaryStorageReference == null) return true;
        if (!pendingTemporaryStorageReferenceDurablyAcknowledged) return true;
        SchematicTemporaryStorageCheckpointStore.TicketReference reference =
                pendingTemporaryStorageReference;
        if (!operationId.equals(reference.operationId())
                || (temporaryStorageReference != null
                && reference.generation() < temporaryStorageReference.generation())) return false;
        if (temporaryStorage != null) {
            MinecraftTemporaryStorageAdapter.Checkpoint durable = temporaryStorage.checkpoint();
            if (!temporaryStorage.acknowledgeDurableCheckpoint(durable)) return false;
            if (activeStorageSettlementSnapshot != null) {
                if (!temporaryStorage.commitPreparedStorageSnapshot(
                        activeStorageSettlementSnapshot, reference)) return false;
                TemporaryStorageRuntime.StorageSettlementTicket ticket =
                        temporaryStorage.preparedSettlementTicket().orElse(null);
                if (ticket == null) return false;
                TemporaryStorageRuntime.RuntimeResult settled =
                        temporaryStorage.acknowledgePreparedStorageSettlement(ticket);
                if (settled.code() != TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                        && settled.code() != TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL) {
                    return false;
                }
                activeStorageTransferSettlement = settled;
                activeStorageSettlementSnapshot = null;
            }
        }
        temporaryStorageReference = reference;
        pendingTemporaryStorageReference = null;
        pendingTemporaryStorageReferenceDurablyAcknowledged = false;
        return true;
    }

    /** PREPARED is durable before the Place task can cross its effect fence. */
    private boolean ensureExactMaterialDebitPrepared() {
        MaterialReservationService ledger = policy.materialReservations();
        if (policy.freeBuilding() || ledger == null
                || ledger.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS
                || !materialPlacementKind(activeChildKind)) return true;
        EffectIntent persisted;
        try {
            persisted = ledger.currentDebitIntent(activeAttemptId).orElse(null);
        } catch (RuntimeException ambiguous) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "material_debit_lineage_ambiguous");
            return false;
        }
        if (!resolveActiveMaterialDebitIdentity(persisted)) return false;
        if (!enterMaterialDebitChildContext(ledger)) return false;
        if (activeMaterialDebitIntent != null) return true;
        if (persisted != null) {
            activeMaterialDebitIntent = persisted;
            if (persisted.state() != EffectIntent.State.PREPARED) return true;
            MaterialReservationService.PreparedDebitStartResult resumed =
                    ledger.resumePreparedCurrentDebit(
                            activeMaterialDebitKey, activeAttemptId, persisted);
            if (resumed.status() != MaterialReservationService.PreparedDebitStartStatus.STARTED) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, resumed.reasonToken());
                return false;
            }
            activeMaterialDebitPreparation = resumed.operation();
        } else {
            if (recoveredDescriptorState == RecoveredDescriptorState.APPLIED
                    || recoveredDescriptorState == RecoveredDescriptorState.FOREIGN) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "material_debit_intent_missing_after_world_effect");
                return false;
            }
            MaterialReservationService.PreparedDebitStartResult started =
                    ledger.prepareCurrentDebit(activeMaterialDebitKey, activeMaterialDebitUnits,
                            activeAttemptId, EXTERNAL_PLACE_DEBIT_OWNER);
            if (started.status() != MaterialReservationService.PreparedDebitStartStatus.STARTED) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, started.reasonToken());
                return false;
            }
            activeMaterialDebitPreparation = started.operation();
        }
        ClaimBackedReservationService.PreparedDebitPoll poll =
                activeMaterialDebitPreparation.poll();
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe existing debit preparation poll only.
        debugStallDebit = activeAttemptId + ":prepare_poll:" + poll.status();
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (poll.status() == ClaimBackedReservationService.PreparedDebitPollStatus.PENDING) {
            return false;
        }
        if (poll.result().status() != ClaimBackedReservationService.PreparedDebitStatus.PREPARED) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, poll.result().reasonToken());
            return false;
        }
        activeMaterialDebitIntent = poll.result().intent();
        activeMaterialDebitPreparation = null;
        return true;
    }

    private boolean resolveActiveMaterialDebitIdentity(EffectIntent persisted) {
        if (activeMaterialDebitKey != null) {
            return persisted == null || activeMaterialDebitIntentMatches(persisted);
        }
        if (activeMaterialLine != null && activeChild instanceof PlaceSchematicUnitTask place) {
            activeMaterialDebitKey = activeMaterialLine.exactKey;
            activeMaterialDebitUnits = place.itemUnits();
        } else if (persisted != null && persisted.authorizedResources().size() == 1) {
            activeMaterialDebitKey = persisted.authorizedResources().get(0).resource();
            try {
                activeMaterialDebitUnits = Math.toIntExact(persisted.requestedUnits());
            } catch (ArithmeticException invalid) {
                activeMaterialDebitUnits = 0;
            }
        }
        if (activeMaterialDebitKey == null || activeMaterialDebitUnits < 1
                || activeMaterialDebitUnits > VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT
                || (persisted != null && !activeMaterialDebitIntentMatches(persisted))) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "material_debit_authority_missing");
            return false;
        }
        return true;
    }

    private boolean activeMaterialDebitIntentMatches(EffectIntent intent) {
        MaterialReservationService ledger = policy.materialReservations();
        MaterialReservationService.CurrentStep current = ledger == null
                ? null : ledger.currentDurableStep().orElse(null);
        String expectedStepId = materialDebitRootStepId != null
                ? materialDebitRootStepId : current == null ? null : current.stepId();
        return intent != null && operationId.equals(intent.operationId())
                && expectedStepId != null && expectedStepId.equals(intent.stepId())
                && activeAttemptId.equals(intent.attemptId())
                && intent.requestedUnits() == activeMaterialDebitUnits
                && intent.authorizedResources().stream().anyMatch(
                amount -> activeMaterialDebitKey.equals(amount.resource())
                        && amount.units() >= activeMaterialDebitUnits);
    }

    private boolean enterMaterialDebitChildContext(MaterialReservationService ledger) {
        if (materialDebitChildContext) return true;
        MaterialReservationService.CurrentStep current = ledger.currentDurableStep().orElse(null);
        if (current == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "material_debit_root_context_missing");
            return false;
        }
        materialDebitRootStepId = current.stepId();
        if (!activeAttemptId.equals(current.attemptId())) {
            materialDebitRootAttemptId = current.attemptId();
            try {
                ledger.enterDurableStep(operationId, current.stepId(), activeAttemptId);
            } catch (RuntimeException rejected) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "material_debit_child_context_rejected");
                return false;
            }
        }
        materialDebitChildContext = true;
        return true;
    }

    private boolean ensureExactMaterialDebitReconciled(
            SchematicBuildRecoveryTask.ChildEvidence evidence) {
        MaterialReservationService ledger = policy.materialReservations();
        if (policy.freeBuilding() || ledger == null
                || ledger.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS
                || !materialPlacementKind(activeChildKind)) return true;
        if (evidence != null
                && evidence.kind() == SchematicBuildRecoveryTask.ChildEvidence.Kind.NOT_APPLIED
                && activeMaterialDebitIntent == null) {
            try {
                EffectIntent persisted = ledger.currentDebitIntent(activeAttemptId).orElse(null);
                if (persisted == null) return true;
            } catch (RuntimeException ambiguous) {
                return false;
            }
        }
        if (!ensureExactMaterialDebitPrepared()) return false;
        if (activeMaterialDebitReconciled) return true;
        long moved = exactMaterialDebitMovedUnits(evidence);
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Expose unavailable exact debit movement.
        debugStallDebit = activeAttemptId + ":moved:" + moved + ":expected:" + activeMaterialDebitUnits;
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (moved < 0L) return false;
        if (activeMaterialDebitIntent.state() == EffectIntent.State.RECONCILED) {
            if (activeMaterialDebitIntent.appliedUnits() != moved) return false;
            activeMaterialDebitReconciled = true;
            return restoreMaterialDebitRootContext();
        }
        if (activeMaterialDebitReconciliation == null) {
            MaterialReservationService.ExactDebitObservation observation =
                    new MaterialReservationService.ExactDebitObservation(
                            activeMaterialDebitKey, moved,
                            moved == 0L ? "schematic_place_debit_not_applied"
                                    : "schematic_place_debit_applied",
                            CustodyTransferJournal.none());
            MaterialReservationService.DebitReconciliationStartResult started =
                    ledger.reconcileCurrentDebit(activeMaterialDebitKey, activeAttemptId,
                            activeMaterialDebitIntent, observation);
            if (started.status()
                    != MaterialReservationService.DebitReconciliationStartStatus.STARTED) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, started.reasonToken());
                return false;
            }
            activeMaterialDebitReconciliation = started.operation();
        }
        ClaimBackedReservationService.DebitPoll poll = activeMaterialDebitReconciliation.poll();
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe existing debit reconciliation poll only.
        debugStallDebit = activeAttemptId + ":reconcile_poll:" + poll.status() + ":moved:" + moved;
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (poll.status() == ClaimBackedReservationService.DebitPollStatus.PENDING) return false;
        DebitResult result = poll.result();
        EffectIntent intent = result.intent();
        boolean settled = materialDebitSettlementAccepted(
                result.status(), intent != null, intent == null ? null : intent.state(),
                result.appliedUnits(), moved);
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Expose already-computed debit settlement acceptance.
        debugStallDebit = activeAttemptId + ":settled:" + settled + ":result:" + result.status()
                + ":applied:" + result.appliedUnits() + ":moved:" + moved + ":" + result.reasonToken();
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (!settled) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, result.reasonToken());
            return false;
        }
        activeMaterialDebitIntent = intent;
        activeMaterialDebitReconciliation = null;
        activeMaterialDebitReconciled = true;
        return restoreMaterialDebitRootContext();
    }

    private long exactMaterialDebitMovedUnits(SchematicBuildRecoveryTask.ChildEvidence evidence) {
        if (evidence == null || evidence.kind() == SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) {
            return -1L;
        }
        if (evidence.kind() == SchematicBuildRecoveryTask.ChildEvidence.Kind.NOT_APPLIED) return 0L;
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            PlaceSchematicUnitTask.Receipt receipt = place.receipt().orElse(null);
            return receipt != null && receipt.itemDebited()
                    && receipt.itemUnits() == activeMaterialDebitUnits
                    ? activeMaterialDebitUnits : -1L;
        }
        SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor = recoveredKeyedChild == null
                ? null : recoveredKeyedChild.descriptor();
        if (descriptor == null || descriptor.resource() == null
                || !descriptor.resource().equals(activeMaterialDebitKey)) return -1L;
        long live = countExactInventory(activeMaterialDebitKey);
        long moved = descriptor.expectedUnits() - live;
        return moved == activeMaterialDebitUnits ? moved : -1L;
    }

    private boolean restoreMaterialDebitRootContext() {
        if (!materialDebitChildContext) return true;
        MaterialReservationService ledger = policy.materialReservations();
        if (ledger == null || materialDebitRootAttemptId == null) {
            materialDebitChildContext = false;
            materialDebitRootStepId = null;
            return true;
        }
        try {
            ledger.enterDurableStep(operationId, materialDebitRootStepId,
                    materialDebitRootAttemptId);
            materialDebitChildContext = false;
            materialDebitRootStepId = null;
            materialDebitRootAttemptId = null;
            return true;
        } catch (RuntimeException rejected) {
            return false;
        }
    }

    private static boolean materialPlacementKind(ChildKind kind) {
        return kind == ChildKind.PLACE || kind == ChildKind.SCAFFOLD
                || kind == ChildKind.STORAGE_PLACE;
    }

    private boolean driveKeyedReconciliation() {
        if (keyedActiveChild == null) return false;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED) return true;
        if (keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
            return false;
        }
        if (keyedLifecycleStage == null) {
            try {
                keyedLifecycleStage = keyedActiveChild.reconcile();
            } catch (RuntimeException unavailable) {
                keyedLifecycleStage = null;
                return false;
            }
        }
        SchematicBuildKeyedStepExecutor.JournalResult result = completedKeyedStage();
        if (result == null || !result.acknowledged()
                || !acknowledgeKeyedStorageCheckpoint(result)) return false;
        if (result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.EFFECT_NOT_APPLIED
                && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.AUTHORIZED
                && exactMaterialDebitReconciledWithoutEffect()) {
            return settleReconciledMaterialNoEffect();
        }
        return (result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED)
                || (result.resolution()
                == SchematicBuildKeyedStepExecutor.Resolution.EFFECT_NOT_APPLIED
                && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.AUTHORIZED);
    }

    private boolean exactMaterialDebitReconciledWithoutEffect() {
        return activeMaterialDebitReconciled && activeMaterialDebitIntent != null
                && activeMaterialDebitIntent.state() == EffectIntent.State.RECONCILED
                && activeMaterialDebitIntent.appliedUnits() == 0L
                && materialPlacementKind(activeChildKind);
    }

    /** Settles the old child as NOT_APPLIED so a fresh attempt owns any later physical retry. */
    private boolean settleReconciledMaterialNoEffect() {
        if (keyedActiveChild == null) return false;
        materialDebitNoEffectSettlement = true;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.AUTHORIZED
                && !keyedActiveChild.markEffectStarted()) return false;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT
                && keyedLifecycleStage == null) {
            try {
                keyedLifecycleStage = keyedActiveChild.settle();
            } catch (RuntimeException unavailable) {
                keyedActiveChild.markEffectQuiesced();
                return false;
            }
        }
        return completePendingKeyedSettlement();
    }

    /** Polls an already-issued receipt CAS without re-entering or replaying the physical child. */
    private boolean completePendingKeyedSettlement() {
        if (keyedLifecycleStage == null) return false;
        SchematicBuildKeyedStepExecutor.JournalResult result = completedKeyedStage();
        if (result == null) return false;
        if (!result.acknowledged() || !acknowledgeKeyedStorageCheckpoint(result)) return false;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
            return driveKeyedReconciliation();
        }
        return result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED;
    }

    /** Completes keyed settlement before the root mutates its own unit ledger. */
    private boolean settleKeyedChildBeforeRoot() {
        if (activeChild == null || rootKeyedStepExecutor == null
                || rootKeyedStepExecutor.executionId() == null) return true;
        if (!ensureKeyedChildStarted()) return false;
        if (keyedActiveChild == null) return false;
        SchematicBuildKeyedStepExecutor.State state = keyedActiveChild.state();
        if (state == SchematicBuildKeyedStepExecutor.State.SETTLED) return true;
        if (state == SchematicBuildKeyedStepExecutor.State.AUTHORIZED) {
            if (!keyedChildReturnedToScheduler) keyedChildPausedBeforeEffect = true;
            if (!keyedActiveChild.markEffectStarted()
                    && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) {
                return false;
            }
            state = keyedActiveChild.state();
        }
        if (state == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) {
            preparePhysicalReceiptEvidence();
            SchematicBuildRecoveryTask.ChildEvidence evidence = childReceiptEvidence(keyedActiveChild.key());
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe receipt evidence before existing quiescence.
            debugStallLive = activeAttemptId + ":receipt:" + (evidence == null ? "null" : evidence.kind());
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            if (evidence == null
                    || evidence.kind() == SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) {
                keyedActiveChild.markEffectQuiesced();
                keyedLifecycleStage = null;
                return driveKeyedReconciliation();
            }
            if (!ensureExactMaterialDebitReconciled(evidence)) return false;
            if (keyedLifecycleStage == null) {
                try {
                    keyedLifecycleStage = keyedActiveChild.settle();
                } catch (RuntimeException unavailable) {
                    keyedActiveChild.markEffectQuiesced();
                    keyedLifecycleStage = null;
                    return driveKeyedReconciliation();
                }
            }
        }
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
            return driveKeyedReconciliation();
        }
        if (keyedLifecycleStage != null) {
            SchematicBuildKeyedStepExecutor.JournalResult result = completedKeyedStage();
            if (result == null) return false;
            if (!acknowledgeKeyedStorageCheckpoint(result)) return false;
            if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
                return driveKeyedReconciliation();
            }
            return result.acknowledged()
                    && result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                    && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED;
        }
        return keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED;
    }

    private void preparePhysicalReceiptEvidence() {
        Task physical = activeChild;
        try {
            if (physical instanceof PlaceSchematicUnitTask place) {
                place.settlePendingTransition();
            } else if (physical instanceof BreakSchematicBlockTask broken) {
                broken.settlePendingTransition();
            } else if (activeChildKind == ChildKind.STORAGE_TRANSFER
                    && activeStorageTransfer != null && activeStorageTransferSettlement == null
                    && temporaryStorage != null) {
                if (activeStorageSettlementSnapshot == null) {
                    activeStorageSettlementSnapshot =
                            temporaryStorage.prepareSettlementSnapshot(activeStorageTransfer);
                    if (activeStorageSettlementSnapshot != null
                            && !persistTemporaryStorageSidecar()) {
                        activeStorageSettlementSnapshot = null;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Missing local evidence remains UNKNOWN and is owned by live reconciliation.
        }
    }

    /** Bounded terminal drain: one frozen decision cannot spin forever on UNKNOWN evidence. */
    private boolean drainDeferredKeyedTerminal() {
        boolean drained = drainDeferredKeyedTerminalOnce();
        if (drained) {
            keyedTerminalDrainAttempts = 0;
            return true;
        }
        keyedTerminalDrainAttempts = Math.min(
                MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, keyedTerminalDrainAttempts + 1);
        if (keyedTerminalSettlementRequired(keyedTerminalDrainAttempts, false)) {
            return settleTerminallyUnresolvedKeyedChild();
        }
        return false;
    }

    /** Persists a typed no-credit terminal record; exhaustion alone never settles a child. */
    private boolean settleTerminallyUnresolvedKeyedChild() {
        if (keyedActiveChild == null) return false;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED) return true;
        if (keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
            return false;
        }
        if (keyedLifecycleStage == null) {
            try {
                SchematicBuildOutcome.Status terminalStatus = deferredKeyedTerminalStatus;
                String terminalReason = deferredKeyedTerminalReason;
                if (terminalStatus == SchematicBuildOutcome.Status.SUCCESS
                        || terminalStatus == SchematicBuildOutcome.Status.ALREADY_INTACT) {
                    terminalStatus = SchematicBuildOutcome.Status.INTERNAL_FAILURE;
                    terminalReason = "child_terminal_unresolved";
                    deferredKeyedTerminalStatus = terminalStatus;
                    deferredKeyedTerminalReason = terminalReason;
                }
                keyedLifecycleStage = keyedActiveChild.settleTerminalUnknown(
                        terminalStatus.name().toLowerCase(java.util.Locale.ROOT),
                        bounded(terminalReason));
            } catch (RuntimeException unavailable) {
                keyedLifecycleStage = null;
                return false;
            }
        }
        SchematicBuildKeyedStepExecutor.JournalResult result = completedKeyedStage();
        if (result == null || !result.acknowledged()) return false;
        return result.resolution()
                == SchematicBuildKeyedStepExecutor.Resolution.TERMINAL_UNRESOLVED
                && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED;
    }

    private boolean drainDeferredKeyedTerminalOnce() {
        if (keyedActiveChild == null) {
            if (activeChild == null) return true;
            if (!ensureKeyedChildStarted()) return false;
        }
        if (keyedActiveChild == null) return false;
        SchematicBuildKeyedStepExecutor.State state = keyedActiveChild.state();
        if (state == SchematicBuildKeyedStepExecutor.State.BEGIN_PENDING
                || state == SchematicBuildKeyedStepExecutor.State.NEW) {
            if (!ensureKeyedChildStarted()) return false;
            state = keyedActiveChild.state();
        }
        if (state == SchematicBuildKeyedStepExecutor.State.AUTHORIZED) {
            if (activeChild != null && activeChild.hasStarted()
                    && !activeChild.stopped() && !childFinished(activeChild)) {
                keyedChildPausedBeforeEffect = true;
                return false;
            }
            keyedChildPausedBeforeEffect = true;
            if (!keyedActiveChild.markEffectStarted()) return false;
            keyedActiveChild.markEffectQuiesced();
        } else if (state == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) {
            if (activeChild != null && activeChild.hasStarted()
                    && !activeChild.stopped() && !childFinished(activeChild)) {
                keyedActiveChild.markEffectQuiesced();
                return false;
            }
        }
        if (!settleKeyedChildBeforeRoot()) return false;
        if (keyedActiveChild != null
                && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) return false;
        if (activeChild != null) {
            // An unstarted gather has no physical receipt to settle or resource result to report.
            if (!(activeChild instanceof ResourceTask) || activeChild.hasStarted()) {
                settleChild();
                if (terminal) return true;
            }
            clearKeyedChild();
            activeChild = null;
            activeCell = null;
            activeMaterialLine = null;
            activeChildKind = ChildKind.NONE;
        }
        return true;
    }

    private void discardAlreadySettledChild() {
        clearKeyedChild();
        activeChild = null;
        activeCell = null;
        activeMaterialLine = null;
        activeChildKind = ChildKind.NONE;
        recoveredKeyedChild = null;
        preparingRecoveredKeyedChild = false;
        phase = Phase.RECONCILE;
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
    }

    /** Settles an exact-before recovered child without returning a never-started physical task. */
    private boolean settleRecoveredNotAppliedBeforeScheduler() {
        if (recoveredDescriptorState != RecoveredDescriptorState.BEFORE || activeChild == null) {
            return true;
        }
        if (checkpointAuthority != null && (rootKeyedStepExecutor == null
                || rootKeyedStepExecutor.executionId() == null)) return false;
        if (!ensureKeyedChildStarted() || keyedActiveChild == null) return false;
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED) return true;
        if (keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) return false;
        SchematicBuildRecoveryTask.ChildEvidence evidence = childReceiptEvidence(keyedActiveChild.key());
        if (evidence == null
                || evidence.kind() != SchematicBuildRecoveryTask.ChildEvidence.Kind.NOT_APPLIED) {
            return false;
        }
        if (!ensureExactMaterialDebitReconciled(evidence)) return false;
        if (keyedLifecycleStage == null) {
            try {
                keyedLifecycleStage = keyedActiveChild.settle();
            } catch (RuntimeException unavailable) {
                keyedActiveChild.markEffectQuiesced();
                keyedLifecycleStage = null;
                return false;
            }
        }
        SchematicBuildKeyedStepExecutor.JournalResult result = completedKeyedStage();
        return result != null && result.acknowledged()
                && acknowledgeKeyedStorageCheckpoint(result)
                && result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                && keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED;
    }

    /** Clears only the exact recovered child after its durable NOT_APPLIED settlement. */
    private void discardDurablyNotAppliedChild() {
        noProgressRepeats++;
        if (noProgressRepeats > policy.maxNoProgressRepeats()) {
            finish(SchematicBuildOutcome.Status.PARTIAL, "no_progress");
            return;
        }
        phase = phaseAfterNotAppliedChild(activeChildKind.name());
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
        clearKeyedChild();
        activeChild = null;
        activeCell = null;
        activeMaterialLine = null;
        activeChildKind = ChildKind.NONE;
        recoveredKeyedChild = null;
        recoveredDescriptorState = RecoveredDescriptorState.NONE;
        preparingRecoveredKeyedChild = false;
        checkpoint = checkpoint(false);
        persistCheckpoint();
    }

    private void clearKeyedChild() {
        restoreMaterialDebitRootContext();
        keyedActiveChild = null;
        keyedActiveChildKey = null;
        keyedLifecycleStage = null;
        keyedChildReturnedToScheduler = false;
        keyedChildPausedBeforeEffect = false;
        activeStorageTransferSettlement = null;
        activeStorageSettlementSnapshot = null;
        activeMaterialDebitKey = null;
        activeMaterialDebitUnits = 0;
        activeMaterialDebitIntent = null;
        activeMaterialDebitPreparation = null;
        activeMaterialDebitReconciliation = null;
        activeMaterialDebitReconciled = false;
        materialDebitNoEffectSettlement = false;
        recoveredDescriptorState = RecoveredDescriptorState.NONE;
    }

    private boolean prepareRecoveredKeyedChild() {
        SchematicBuildRecoveryTask.RecoveredChild recovered = recoveredKeyedChild;
        if (recovered == null) return true;
        ChildKind kind;
        try {
            kind = ChildKind.valueOf(recovered.stepKind().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException invalid) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_child_kind_invalid");
            return false;
        }
        SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor = recovered.descriptor();
        activeChildKind = kind;
        activeStepId = recovered.stepId();
        activeAttemptId = recovered.attemptId();
        return switch (descriptor.kind()) {
            case WORLD_MUTATION -> prepareRecoveredWorldChild(recovered, kind, descriptor);
            case MATERIAL_PRESENCE -> prepareRecoveredMaterialChild(recovered, descriptor);
            case STORAGE_TRANSFER -> prepareRecoveredStorageTransfer(recovered);
        };
    }

    private boolean prepareRecoveredWorldChild(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            ChildKind kind,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor) {
        recoveredDescriptorState = RecoveredDescriptorState.NONE;
        BlockPos target = recoveredTarget(descriptor);
        if (target == null || !loaded(target)) return false;
        return prepareRecoveredWorldChild(recovered, kind, descriptor, target,
                recoveredWorldDigest(kind, target));
    }

    /** Shared dispatch after the loaded world observation, also exercised by recovery fixtures. */
    private boolean prepareRecoveredWorldChild(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            ChildKind kind,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor,
            BlockPos target,
            String live) {
        if (kind == ChildKind.CLEAN_SCAFFOLD && permanentFoundationPositions().contains(target)) {
            // Old checkpoints may contain an unexecuted cleanup intent for what is foundation.
            // Settle exact no-effect evidence through the existing keyed CAS; never replay the break.
            recoveredDescriptorState = descriptor.beforeDigest().equals(live)
                    ? RecoveredDescriptorState.BEFORE : RecoveredDescriptorState.FOREIGN;
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            return true;
        }
        if (kind == ChildKind.BREAK_PRESTATE) {
            return prepareRecoveredPrestateWorldChild(recovered, descriptor, target, live);
        }
        if (kind == ChildKind.PLACE || kind == ChildKind.BREAK_OWNED) {
            RecoveredWorldDisposition disposition = recoveredWorldDisposition(
                    descriptor.beforeDigest(), descriptor.afterDigest(), live);
            switch (disposition) {
                case APPLIED -> {
                    recoveredDescriptorState = RecoveredDescriptorState.APPLIED;
                    activeChild = new RecoveredChildProbeTask(recovered.stepId());
                    return true;
                }
                case FOREIGN -> {
                    recoveredDescriptorState = RecoveredDescriptorState.FOREIGN;
                    activeChild = new RecoveredChildProbeTask(recovered.stepId());
                    return true;
                }
                case BEFORE -> {
                    return prepareRecoveredFrozenWorldChild(recovered, kind, descriptor, target);
                }
            }
        }
        if (descriptor.afterDigest().equals(live) || !descriptor.beforeDigest().equals(live)) {
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            return true;
        }
        preparingRecoveredKeyedChild = true;
        try {
            switch (kind) {
                case SCAFFOLD -> {
                    if (!shoppingListFrozen && (!scanLivePlan() || !freezeShoppingList())) return false;
                    activeCell = null;
                    activeMaterialLine = materialLine(new ItemStack(Items.DIRT));
                    beginStep(recovered.stepId(), recovered.attemptId());
                    activeChild = new PlaceSchematicUnitTask(target, target.below(), Direction.UP,
                            Blocks.DIRT.defaultBlockState(), Items.DIRT, 1, operationId,
                            interactionPolicy(), faults, null, policy.payloadRuntime(),
                            recovered.attemptId());
                }
                case CLEAN_SCAFFOLD -> {
                    BlockState expected = controller.getWorld().getBlockState(target);
                    activeCell = null;
                    activeMaterialLine = null;
                    beginStep(recovered.stepId(), recovered.attemptId());
                    activeChild = new BreakSchematicBlockTask(target, expected, Direction.UP,
                            operationId, liveState -> plannedScaffoldSupports.contains(target)
                            && liveState.equals(expected), interactionPolicy(), faults,
                            recovered.attemptId());
                }
                case STORAGE_PLACE -> prepareRecoveredStoragePlacement(recovered, target);
                case STORAGE_REMOVE -> prepareRecoveredStorageRemoval(recovered, target);
                default -> activeChild = new RecoveredChildProbeTask(recovered.stepId());
            }
        } finally {
            preparingRecoveredKeyedChild = false;
        }
        if (activeChild == null) return false;
        if (!recovered.stepId().equals(keyedStepId(activeStepId))
                || !recovered.attemptId().equals(activeAttemptId)
                || kind != activeChildKind) {
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            activeCell = null;
            activeMaterialLine = null;
            activeChildKind = kind;
            activeStepId = recovered.stepId();
            activeAttemptId = recovered.attemptId();
        }
        return true;
    }

    /** Reopens only the descriptor's frozen site action; it never selects a different unit. */
    private boolean prepareRecoveredFrozenWorldChild(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            ChildKind kind,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor,
            BlockPos target) {
        if (frozenSiteAuthority == null || frozenSiteReference == null
                || !(mode == OperationMode.NEW_BUILD
                && SchematicBuildSiteSelector.uninspectedBuild(frozenSiteAuthority.selection())
                ? constructionCellAt(target) != null
                : descriptorTargetIsAuthoritative(new ArrayList<>(frozenActionPlans.keySet()), target))) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_recovery_site_authority_missing");
            return false;
        }
        SchematicScaffoldFeasibility.ActionPlan action = frozenActionPlans.get(target);
        PlannedCell cell = mode == OperationMode.NEW_BUILD ? constructionCellAt(target)
                : cells.stream().filter(candidate -> candidate.target().equals(target)).findFirst().orElse(null);
        if (cell == null || mode != OperationMode.NEW_BUILD && (action == null
                || !action.target().equals(target) || !action.desired().equals(cell.desired()))) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_child_descriptor_drift");
            return false;
        }
        preparingRecoveredKeyedChild = true;
        try {
            activeCell = cell;
            activeMaterialLine = null;
            if (kind == ChildKind.BREAK_OWNED) {
                BlockState expected = controller.getWorld().getBlockState(target);
                String before = breakWorldDigest(target, expected);
                String after = breakWorldDigest(target,
                        BreakSchematicBlockTask.removalAfterState(expected, mode == OperationMode.NEW_BUILD), true);
                if (!descriptor.beforeDigest().equals(before)
                        || !descriptor.afterDigest().equals(after)) {
                    finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                            "schematic_child_descriptor_drift");
                    return false;
                }
                activeChildKind = ChildKind.BREAK_OWNED;
                beginStep(recovered.stepId(), recovered.attemptId());
                activeChild = mode == OperationMode.NEW_BUILD
                        ? constructionBreak(cell, expected, FarmBreakToolRequirement.resolve(expected), recovered.attemptId())
                        : new BreakSchematicBlockTask(target, expected, Direction.UP,
                        operationId, state -> receiptOwned(target) && state.equals(expected),
                        interactionPolicy(), faults, recovered.attemptId());
                recoveredDescriptorState = RecoveredDescriptorState.BEFORE;
                return true;
            }
            if (mode != OperationMode.NEW_BUILD && (!action.requiresPlacement() || action.interactionPlan() == null)) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "schematic_child_descriptor_drift");
                return false;
            }
            VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
            VanillaPlacementRecipeResolver.Resolution resolution = resolver.resolve(cell.desired());
            if (!resolution.supported()
                    || !resolution.recipe().recipeId().equals(cell.source().recipeId())) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "schematic_child_descriptor_drift");
                return false;
            }
            BlockState observed = controller.getWorld().getBlockState(target);
            FrozenPlacement frozen = mode == OperationMode.NEW_BUILD
                    ? constructionPlacement(resolver, cell, observed)
                    : frozenPlacement(resolver, action, cell.desired(), observed);
            if (frozen == null) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "schematic_child_descriptor_drift");
                return false;
            }
            BlockState expectedAfter = frozen.execution().expectedAfter();
            BlockEntityPayloadBridge.Payload payload = expectedAfter.equals(cell.desired())
                    ? cell.source().payload() : null;
            List<BlockPos> footprint = worldFootprint(ChildKind.PLACE, target, expectedAfter);
            String before = worldEffectDigest(footprint, Map.of(), payload, false);
            String after = worldEffectDigest(footprint,
                    expectedPlacementStates(footprint, target, expectedAfter), payload, true);
            if (!descriptor.beforeDigest().equals(before)
                    || !descriptor.afterDigest().equals(after)) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "schematic_child_descriptor_drift");
                return false;
            }
            ItemStack nextInput = frozen.execution().nextInput();
            int debitUnits = frozen.execution().remainingInputUnits() == 0
                    ? 0 : nextInput.getCount();
            if (debitUnits > 0 && !ensureMaterialForPlacement(nextInput)) return false;
            Item inputItem = nextInput.isEmpty() ? resolution.recipe().item() : nextInput.getItem();
            int childUnits = Math.max(1, nextInput.isEmpty() ? 1 : nextInput.getCount());
            activeMaterialLine = debitUnits == 0 ? null : materialLine(nextInput);
            activeChildKind = ChildKind.PLACE;
            beginStep(recovered.stepId(), recovered.attemptId());
            activeChild = new PlaceSchematicUnitTask(target, frozen.interaction().clickedPos(),
                    frozen.interaction().face(), expectedAfter, inputItem, childUnits,
                    operationId, interactionPolicy(), faults, payload, policy.payloadRuntime(),
                    recovered.attemptId(), frozen.interaction(),
                    mode == OperationMode.NEW_BUILD ? frozen.execution().expectedBefore() : null);
            recoveredDescriptorState = RecoveredDescriptorState.BEFORE;
            return true;
        } finally {
            preparingRecoveredKeyedChild = false;
        }
    }

    private boolean prepareRecoveredPrestateBreak(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            SchematicPrestateClearPlan.Entry entry,
            SchematicPrestateClearPlan.RemovalClosure closure,
            int memberIndex,
            PrestateExecutionAuthority authority) {
        preparingRecoveredKeyedChild = true;
        try {
            activePrestateEntry = entry;
            activeCell = null;
            activeMaterialLine = null;
            activeChildKind = ChildKind.BREAK_PRESTATE;
            beginStep(recovered.stepId(), recovered.attemptId());
            activeChild = new BreakSchematicBlockTask(entry.position(), authority.executionState(), Direction.UP,
                    operationId, state -> state.equals(authority.executionState()), interactionPolicy(), faults,
                    recovered.attemptId(), entry.toolRequirement(),
                    () -> prestateMutationAuthorized(entry),
                    "prestate_drift", authority.receiptBeforeFingerprint(),
                    authority.receiptAfterFingerprint(), closure, memberIndex);
            recoveredDescriptorState = RecoveredDescriptorState.BEFORE;
            return true;
        } finally {
            preparingRecoveredKeyedChild = false;
        }
    }

    private boolean prepareRecoveredMaterialChild(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor) {
        if (activeChildKind == ChildKind.PRESTATE_TOOL) {
            return prepareRecoveredPrestateTool(recovered, descriptor);
        }
        long exactUnits = countExactInventory(descriptor.resource());
        if (exactAcquisitionSatisfied(exactUnits, descriptor.expectedUnits())) {
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            return true;
        }
        if (!shoppingListFrozen) {
            if (!scanLivePlan() || repairPlan == null || repairPlan.hasUnloaded()
                    || !freezeShoppingList()) return false;
        }
        MaterialLine line = shoppingList.stream()
                .filter(candidate -> candidate.exactKey.equals(descriptor.resource()))
                .findFirst().orElse(null);
        if (line == null || descriptor.expectedUnits() > Integer.MAX_VALUE) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_child_material_invalid");
            return false;
        }
        int targetCount;
        try {
            targetCount = exactAcquisitionTarget(countInventory(line.item),
                    exactAcquisitionDeficit(descriptor.expectedUnits(), exactUnits));
        } catch (RuntimeException invalidTarget) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_child_material_invalid");
            return false;
        }
        ResourceTask gather = TaskCatalogue.getItemTask(line.item, targetCount);
        if (gather == null) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED,
                    "catalogue_resource_unavailable");
            return false;
        }
        activeChildKind = ChildKind.GATHER;
        activeMaterialLine = line;
        activeCell = null;
        preparingRecoveredKeyedChild = true;
        try {
            beginStep(recovered.stepId(), recovered.attemptId());
        } finally {
            preparingRecoveredKeyedChild = false;
        }
        activeChild = gather;
        return true;
    }

    private boolean prepareRecoveredPrestateTool(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor) {
        Item tool;
        ResourceTask gather;
        try {
            if (descriptor.resource() == null || descriptor.expectedUnits() < 1
                    || descriptor.expectedUnits() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("invalid prestate tool descriptor");
            }
            tool = prestateToolForResource(descriptor.resource());
            if (tool == null) throw new IllegalArgumentException("unknown prestate tool resource");
            long exactUnits = countExactInventory(descriptor.resource());
            int targetCount = exactAcquisitionTarget(countInventory(tool),
                    exactAcquisitionDeficit(descriptor.expectedUnits(), exactUnits));
            gather = TaskCatalogue.getItemTask(tool, targetCount);
            if (gather == null) throw new IllegalStateException("tool catalogue unavailable");
        } catch (RuntimeException invalid) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_child_material_invalid");
            return false;
        }
        activePrestateToolKey = descriptor.resource();
        activePrestateToolTargetUnits = descriptor.expectedUnits();
        activeCell = null;
        activeMaterialLine = null;
        if (exactAcquisitionSatisfied(countExactInventory(descriptor.resource()),
                descriptor.expectedUnits())) {
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            return true;
        }
        preparingRecoveredKeyedChild = true;
        try {
            activeChildKind = ChildKind.PRESTATE_TOOL;
            beginStep(recovered.stepId(), recovered.attemptId());
        } finally {
            preparingRecoveredKeyedChild = false;
        }
        activeChild = gather;
        return true;
    }

    private boolean prepareRecoveredStorageTransfer(
            SchematicBuildRecoveryTask.RecoveredChild recovered) {
        if (temporaryStorage == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_checkpoint_missing");
            return false;
        }
        TemporaryStoragePlan.PendingTransfer pending = temporaryStorage.pendingTransfers().stream()
                .filter(value -> value.attemptId().equals(recovered.attemptId())
                        && keyedStepId(value.stepId()).equals(recovered.stepId()))
                .findFirst().orElse(null);
        if (pending == null) {
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            return true;
        }
        if (!temporaryStorage.selectSite(pending.siteId())) return false;
        TemporaryStoragePlan.ExactStackTransfer exact = exactStorageTransfer(
                pending.exactKey(), pending.units(), pending.direction());
        MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal = exact == null ? null
                : temporaryStorage.proposeTransferResume(pending, exact).orElse(null);
        MinecraftTemporaryStorageAdapter.TransferIntentAck acknowledgement = proposal == null ? null
                : temporaryStorage.acknowledgeTransferIntent(proposal).orElse(null);
        if (proposal == null || acknowledgement == null || !persistTemporaryStorageCheckpoint()) {
            return false;
        }
        TemporaryStorageRuntime.RuntimeResult enabled =
                temporaryStorage.enableTransferChild(acknowledgement);
        if (enabled.transferChild() == null) return false;
        activeStorageTransferProposal = proposal;
        activeStorageTransfer = enabled.transferChild();
        activeCell = null;
        activeMaterialLine = null;
        activeChildKind = ChildKind.STORAGE_TRANSFER;
        preparingRecoveredKeyedChild = true;
        try {
            beginStep(proposal.stepId(), proposal.attemptId());
        } finally {
            preparingRecoveredKeyedChild = false;
        }
        activeChild = activeStorageTransfer.task();
        return true;
    }

    private void prepareRecoveredStoragePlacement(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            BlockPos target) {
        if (temporaryStorage == null || temporaryStorage.frozenPlacementPlan() == null) return;
        MinecraftTemporaryStorageAdapter.PlacementChildIntent intent =
                temporaryStorage.frozenPlacementPlan().containers().stream()
                        .flatMap(site -> site.children().stream())
                        .filter(child -> child.target().equals(target)).findFirst().orElse(null);
        MinecraftTemporaryStorageAdapter.PlacementIntentProposal proposal = intent == null ? null
                : temporaryStorage.proposePlacementIntent(intent).orElse(null);
        MinecraftTemporaryStorageAdapter.PlacementIntentAck acknowledgement = proposal == null ? null
                : temporaryStorage.acknowledgePlacementIntent(proposal).orElse(null);
        if (intent == null || proposal == null || acknowledgement == null
                || !proposal.attemptId().equals(recovered.attemptId())) return;
        activeStoragePlacement = intent;
        activeCell = null;
        activeMaterialLine = materialLine(intent.material());
        beginStep(proposal.stepId(), proposal.attemptId());
        activeChild = new PlaceSchematicUnitTask(intent.target(), intent.target().below(),
                Direction.UP, intent.expectedBlock().defaultBlockState(), intent.material(),
                intent.count(), operationId, interactionPolicy(), faults, null,
                policy.payloadRuntime(), proposal.attemptId());
    }

    private void prepareRecoveredStorageRemoval(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            BlockPos target) {
        if (temporaryStorage == null) return;
        MinecraftTemporaryStorageAdapter.RemovalChildIntent intent =
                temporaryStorage.pendingRemovalIntent().orElse(null);
        if (intent == null) return;
        int index = intent.breakOrder().indexOf(target);
        if (index < 0 || !intent.breakReceiptKeys().get(index).equals(recovered.attemptId())) return;
        activeStorageRemoval = intent;
        activeStorageRemovalSiteId = temporaryStorage.siteLifecycles().stream()
                .filter(site -> site.canonical().equals(intent.child().expected().canonicalPos()))
                .map(MinecraftTemporaryStorageAdapter.SiteLifecycleSnapshot::siteId)
                .findFirst().orElse(null);
        storageRemovalCursor = index;
        BlockState expected = controller.getWorld().getBlockState(target);
        activeCell = null;
        activeMaterialLine = null;
        beginStep(recovered.stepId(), recovered.attemptId());
        activeChild = new BreakSchematicBlockTask(target, expected, Direction.UP, operationId,
                liveState -> receiptOwned(target) && liveState.equals(expected),
                interactionPolicy(), faults, recovered.attemptId());
    }

    private boolean scanLivePlan() {
        if (repairPass > policy.maxRepairPasses()) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "repair_pass_limit");
            return false;
        }
        List<SchematicRepairPlan.DesiredUnit> desired = new ArrayList<>();
        for (PlannedCell cell : cells) {
            boolean footprintRequired = VanillaPlacementRecipeResolver.requiresSecondaryFootprint(cell.desired());
            desired.add(new SchematicRepairPlan.DesiredUnit(cell.unitId(), cell.target(), cell.desired(),
                    cell.source().recipeId(), false, false,
                    cell.source().payload() != null || footprintRequired));
        }
        for (BlockPos position : requiredAir) {
            desired.add(new SchematicRepairPlan.DesiredUnit(repairUnitId("required_air", position), position,
                    Blocks.AIR.defaultBlockState(), "minecraft:air", true, false));
        }
        for (BlockPos position : actionClearance) {
            desired.add(new SchematicRepairPlan.DesiredUnit(repairUnitId("action_clearance", position), position,
                    Blocks.AIR.defaultBlockState(), "minecraft:air", false, true));
        }
        if (mode == OperationMode.NEW_BUILD) {
            Set<BlockPos> alreadyPlanned = desired.stream().map(SchematicRepairPlan.DesiredUnit::target)
                    .collect(java.util.stream.Collectors.toSet());
            for (PlannedCell cell : cells) {
                if (logicalCellExact(cell)) continue;
                for (BlockPos position : VanillaPlacementRecipeResolver.footprint(cell.target(), cell.desired())) {
                    if (alreadyPlanned.add(position)) {
                        desired.add(new SchematicRepairPlan.DesiredUnit(
                                repairUnitId("construction_clearance", position), position,
                                Blocks.AIR.defaultBlockState(), "minecraft:air", false, true));
                    }
                }
            }
        }
        Map<BlockPos, SchematicPrestateClearPlan.Entry> preAdmissionClears = new HashMap<>();
        if (mode == OperationMode.NEW_BUILD && !admissionComplete) {
            for (SchematicPrestateClearPlan.Entry entry : prestateClearPlan.entries()) {
                preAdmissionClears.put(entry.position(), entry);
            }
        }
        repairPlan = SchematicRepairPlan.scan(desired,
                position -> observe(position, preAdmissionClears.get(position)),
                repairPass, noProgressRepeats, mode == OperationMode.NEW_BUILD);
        if (repairPlan.hasForeignConflict()) {
            String terminalReason = firstReasonForClassification(
                    repairPlan, SchematicRepairPlan.Classification.FOREIGN_CONFLICT);
            logTerminalPlanDiagnostic(
                    SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                    SchematicRepairPlan.Classification.FOREIGN_CONFLICT, terminalReason);
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, terminalReason);
            return false;
        }
        if (repairPlan.hasUnsafe()) {
            String terminalReason = firstReasonForClassification(
                    repairPlan, SchematicRepairPlan.Classification.UNSAFE);
            logTerminalPlanDiagnostic(
                    SchematicBuildOutcome.Status.UNSAFE,
                    SchematicRepairPlan.Classification.UNSAFE, terminalReason);
            finish(SchematicBuildOutcome.Status.UNSAFE, terminalReason);
            return false;
        }
        if (repairPlan.hasUnloaded()) {
            reason = "chunk_unloaded";
            return true;
        }
        if (!reconcileReplacementDemand()) return false;
        if (repairPlan.finalExact() && cells.stream().allMatch(cell ->
                loadedFootprint(cell.target(), cell.desired())
                        && cell.desired().equals(controller.getWorld().getBlockState(cell.target())))) {
            if (mode == OperationMode.MANUAL_REPAIR && settledReceipts.isEmpty() && ownedScaffold.isEmpty()
                    && (waypointData == null
                    || waypointData.activity() == StructureWaypointData.Activity.COMPLETE)) {
                finish(SchematicBuildOutcome.Status.ALREADY_INTACT, "already_intact");
                return false;
            }
        }
        return true;
    }

    /**
     * A settled debit proves only that an earlier physical unit existed.  If that exact unit is
     * later missing, reopen one bounded demand episode; historical receipts remain immutable and
     * the replacement debit settles against the added demand exactly once.
     */
    private boolean reconcileReplacementDemand() {
        // A reconstructed root refreezes demand from the current live non-exact scan. Historical
        // receipts are provenance only there; subtracting them again would double-discount the
        // already-missing physical units. Same-object runs retain the frozen line/debit counters.
        if (reconstructedRoot || !shoppingListFrozen || settledReceipts.isEmpty()) return true;
        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        for (PlannedCell cell : cells) {
            if (!loaded(cell.target())) continue;
            if (logicalCellExact(cell)) {
                int replacementDebited = replacementDebitedUnits.getOrDefault(cell.unitId(), 0);
                adjustReplacementDemand(cell.unitId(), cell, replacementDebited);
                continue;
            }
            if (!hasSettledFinalReceipt(cell)) continue;
            SchematicRepairPlan.Unit observedUnit = repairPlan == null ? null : repairPlan.units().stream()
                    .filter(unit -> unit.unitId().equals(cell.unitId())).findFirst().orElse(null);
            if (observedUnit == null) continue;
            VanillaPlacementRecipeResolver.Resolution resolution = resolver.resolve(cell.desired());
            if (!resolution.supported()) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, resolution.reasonToken());
                return false;
            }
            MaterialLine line = materialLine(resolution.recipe().item());
            if (line == null) {
                // The frozen list should already contain this identity.  Failing closed keeps a
                // replacement from becoming an untracked item debit.
                finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "replacement_material_line_missing");
                return false;
            }
            try {
                int liveNeed = resolver.remainingItemUnits(cell.desired(), observedUnit.observed());
                if (liveNeed < 0) throw new IllegalStateException("replacement multiplicity unavailable");
                int replacementDebited = replacementDebitedUnits.getOrDefault(cell.unitId(), 0);
                adjustReplacementDemand(cell.unitId(), cell,
                        Math.addExact(replacementDebited, liveNeed));
            } catch (RuntimeException bound) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "replacement_material_bound");
                return false;
            }
        }
        return true;
    }

    private void adjustReplacementDemand(String unitId, PlannedCell cell, int target) {
        VanillaPlacementRecipeResolver.Resolution resolution =
                new VanillaPlacementRecipeResolver().resolve(cell.desired());
        MaterialLine line = resolution.supported() ? materialLine(resolution.recipe().item()) : null;
        if (line == null) {
            if (target == 0) {
                replacementDemandUnits.put(unitId, 0);
                return;
            }
            throw new IllegalStateException("replacement material line missing");
        }
        int current = replacementDemandUnits.getOrDefault(unitId, 0);
        if (target == current) return;
        int nextLineTotal = Math.addExact(line.replacementUnits, target - current);
        line.setReplacementUnits(nextLineTotal);
        replacementDemandUnits.put(unitId, target);
    }

    private boolean hasSettledFinalReceipt(PlannedCell cell) {
        String expected = stateFingerprint(cell.desired());
        if ("state_fingerprint_unavailable".equals(expected)) return false;
        return settledReceipts.stream()
                .filter(receipt -> receipt.target().equals(cell.target()))
                .anyMatch(receipt -> receipt.worldApplied()
                        && expected.equals(receipt.afterFingerprint()));
    }

    /**
     * Reconciles a live intermediate only against the sealed compound sequence.  Advancing the
     * cursor copies frozen steps; it never asks the resolver to choose new geometry or policy.
     */
    private static FrozenPlacement frozenPlacement(
            VanillaPlacementRecipeResolver resolver,
            SchematicScaffoldFeasibility.ActionPlan action,
            BlockState desired,
            BlockState observed) {
        VanillaPlacementRecipeResolver.InteractionPlan cursor = action.interactionPlan();
        if (cursor == null) return null;
        for (int step = 0; step <= VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT; step++) {
            Optional<VanillaPlacementRecipeResolver.PlacementExecutionView> view =
                    resolver.frozenExecutionView(cursor, desired, observed);
            if (view.isPresent()) return new FrozenPlacement(cursor, view.get());
            VanillaPlacementRecipeResolver.HostInteractionPlan host = cursor.hostHandoff();
            if (host == null || !host.isCompound() || host.compound().complete()) return null;
            VanillaPlacementRecipeResolver.CompoundCauldronStep next =
                    host.compound().nextStep().orElse(null);
            if (next == null) return null;
            cursor = resolver.resumeFrozenCompoundInteraction(cursor, next.resultingState())
                    .orElse(null);
            if (cursor == null) return null;
        }
        return null;
    }

    private FrozenPlacement constructionPlacement(
            VanillaPlacementRecipeResolver resolver, PlannedCell cell, BlockState observed) {
        if (controller == null || controller.getWorld() == null || controller.getEntity() == null) return null;
        VanillaPlacementRecipeResolver.InteractionPlan interaction = resolver.constructionPlan(
                controller.getWorld(), controller.getEntity(), cell.target(), cell.desired(), observed)
                .orElse(null);
        if (interaction == null) return null;
        return resolver.constructionExecutionView(controller.getWorld(), cell.target(),
                        interaction, cell.desired(), observed)
                .map(execution -> new FrozenPlacement(interaction, execution)).orElse(null);
    }

    /** Freezes the exact material shopping list from the first live non-exact final-placement scan. */
    private boolean freezeShoppingList() {
        if (shoppingListFrozen) return true;
        if (repairPlan == null) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "material_plan_without_repair_scan");
            return false;
        }
        Map<ResourceKey, Integer> required = new HashMap<>();
        Map<ResourceKey, ItemStack> templates = new HashMap<>();
        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        if (!scaffoldPlanFrozen) {
            plannedScaffoldSupports.clear();
        }
        for (SchematicRepairPlan.Unit unit : repairPlan.units()) {
            if (mode == OperationMode.NEW_BUILD && chestMateMissing(unit) != null) continue;
            if (unit.classification() != SchematicRepairPlan.Classification.REPAIRABLE_MISSING
                    && unit.classification() != SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT
                    && unit.classification() != SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE) {
                continue;
            }
            PlannedCell cell = cells.stream()
                    .filter(candidate -> candidate.unitId().equals(unit.unitId()))
                    .findFirst().orElse(null);
            if (cell == null) {
                if (mode == OperationMode.NEW_BUILD && unit.desiredState().isAir()) continue;
                finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "material_unit_identity_missing");
                return false;
            }
            SchematicScaffoldFeasibility.ActionPlan frozenAction = frozenActionPlans.get(cell.target());
            BlockState materialObserved = unit.classification()
                    == SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE
                    ? Blocks.AIR.defaultBlockState() : unit.observed();
            FrozenPlacement frozenPlacement = mode == OperationMode.NEW_BUILD
                    ? constructionPlacement(resolver, cell, materialObserved)
                    : frozenAction == null ? null
                    : frozenPlacement(resolver, frozenAction, cell.desired(), unit.observed());
            if (!frozenActionPlans.isEmpty() && (frozenAction == null
                    || !frozenAction.desired().equals(cell.desired())
                    || frozenPlacement == null)) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "frozen_action_material_drift");
                return false;
            }
            List<ItemStack> inputs;
            if (frozenPlacement != null) {
                inputs = frozenPlacement.execution().remainingInputs();
            } else {
                VanillaPlacementRecipeResolver.Resolution resolution = resolver.resolve(cell.desired());
                if (!resolution.supported()) {
                    finish(SchematicBuildOutcome.Status.UNSUPPORTED, resolution.reasonToken());
                    return false;
                }
                int units = mode == OperationMode.NEW_BUILD
                        ? resolver.constructionRemainingItemUnits(cell.desired(), materialObserved)
                        : resolver.remainingItemUnits(cell.desired(), materialObserved);
                if (units < 0) {
                    finish(SchematicBuildOutcome.Status.UNSUPPORTED, "material_multiplicity_unavailable");
                    return false;
                }
                inputs = units == 0 ? List.of()
                        : List.of(new ItemStack(resolution.recipe().item(), units));
            }
            try {
                for (ItemStack input : inputs) {
                    if (input == null || input.isEmpty() || input.getCount() < 1) {
                        throw new IllegalArgumentException("invalid frozen material input");
                    }
                    ResourceKey key = keys.key(input);
                    int total = Math.addExact(required.getOrDefault(key, 0), input.getCount());
                    if (total > MAX_CELLS) throw new ArithmeticException("material units exceed bound");
                    required.put(key, total);
                    templates.putIfAbsent(key, input.copyWithCount(1));
                }
            } catch (RuntimeException unavailable) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "material_identity_unavailable");
                return false;
            }
            if (!scaffoldPlanFrozen && !inputs.isEmpty()) {
                VanillaPlacementRecipeResolver.SupportHint firstMissing = null;
                boolean sturdySupport = false;
                for (VanillaPlacementRecipeResolver.SupportHint hint
                        : VanillaPlacementRecipeResolver.supportHints(cell.target(), cell.desired())) {
                    if (!loaded(hint.clickedPos())) {
                        reason = "chunk_unloaded";
                        return false;
                    }
                    if (controller.getWorld().getBlockState(hint.clickedPos())
                            .isFaceSturdy(controller.getWorld(), hint.clickedPos(), hint.face())) {
                        sturdySupport = true;
                        break;
                    }
                    if (firstMissing == null) firstMissing = hint;
                }
                if (!sturdySupport) {
                    if (!policy.allowDirtScaffold() || firstMissing == null
                            || !canScaffoldAt(firstMissing.clickedPos())) {
                        finish(SchematicBuildOutcome.Status.UNSAFE, "no_safe_stance_or_support");
                        return false;
                    }
                    plannedScaffoldSupports.add(firstMissing.clickedPos().immutable());
                }
            }
            if (required.size() > MAX_MATERIAL_LINES) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "material_line_bound");
                return false;
            }
        }
        if (!scaffoldPlanFrozen) {
            scaffoldPlanFrozen = true;
        }
        if (!plannedScaffoldSupports.isEmpty()) {
            try {
                ResourceKey dirtKey = keys.key(Items.DIRT);
                int dirt = Math.addExact(required.getOrDefault(dirtKey, 0), plannedScaffoldSupports.size());
                if (dirt > MAX_CELLS) throw new ArithmeticException("scaffold material units exceed bound");
                required.put(dirtKey, dirt);
                templates.putIfAbsent(dirtKey, new ItemStack(Items.DIRT));
                if (required.size() > MAX_MATERIAL_LINES) {
                    finish(SchematicBuildOutcome.Status.UNSUPPORTED, "material_line_bound");
                    return false;
                }
            } catch (RuntimeException unavailable) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "scaffold_material_identity_unavailable");
                return false;
            }
        }
        if (!freezeTemporaryStoragePlan(required, templates)) return false;
        for (ResourceKey key : required.keySet().stream().sorted().toList()) {
            shoppingList.add(new MaterialLine(templates.get(key), key, required.get(key)));
        }
        shoppingListFrozen = true;
        return true;
    }

    /** Freezes temporary-storage positions before claims or inventory/world effects begin. */
    private boolean freezeTemporaryStoragePlan(
            Map<ResourceKey, Integer> required,
            Map<ResourceKey, ItemStack> templates) {
        if (policy.freeBuilding()) {
            storageStage = StorageStage.NOT_NEEDED;
            return persistTemporaryStorageSidecar();
        }
        if (temporaryStorage != null) {
            if (storageChestUnits > 0) {
                ResourceKey chestKey = new MinecraftResourceKeyAdapter().key(Items.CHEST);
                required.merge(chestKey, storageChestUnits, Math::addExact);
                templates.putIfAbsent(chestKey, new ItemStack(Items.CHEST));
            }
            return persistTemporaryStorageSidecar();
        }
        int shortfallSlots = materialCapacityShortfallSlots(itemTotals(required, templates));
        if (shortfallSlots <= 0) {
            storageStage = StorageStage.NOT_NEEDED;
            return persistTemporaryStorageSidecar();
        }
        if (shortfallSlots > 54 || waypointAccess == null || PlayerPlacedBlockStore.get() == null) {
            finish(SchematicBuildOutcome.Status.UNSAFE, "material_inventory_capacity_unproven");
            return false;
        }
        List<BlockPos> candidates = temporaryStorageCandidates();
        if (candidates.isEmpty()) {
            finish(SchematicBuildOutcome.Status.UNSAFE, "temporary_storage_site_unavailable");
            return false;
        }
        TemporaryStoragePlan.StorageNeed need = new TemporaryStoragePlan.StorageNeed(
                shortfallSlots, 0L, 27, 2);
        Set<BlockPos> candidateSet = new HashSet<>(candidates);
        List<BlockPos> finalCells = cells.stream().map(PlannedCell::target)
                .filter(candidateSet::contains).toList();
        List<BlockPos> clearance = actionClearance.stream().filter(candidateSet::contains).toList();
        List<BlockPos> requiredAirAtCandidates = requiredAir.stream()
                .filter(candidateSet::contains).toList();
        List<BlockPos> footprint = leaseProtectedCells.stream().filter(candidateSet::contains).toList();
        TemporaryStorageRuntime.CheckpointAuthority authority = new TemporaryStorageCheckpointAuthority();
        MinecraftTemporaryStorageFactory.Config config = new MinecraftTemporaryStorageFactory.Config(
                controller, waypointAccess, PlayerPlacedBlockStore.get(), operationId, authority);
        try {
            MinecraftTemporaryStorageAdapter probe = MinecraftTemporaryStorageFactory.create(
                    config, candidates.get(0), policy.hardDeadlineEpochMs());
            TemporaryStoragePlan.SelectionInput input = probe.selectionInput(
                    candidates, footprint, clearance, finalCells, requiredAirAtCandidates,
                    need, false);
            TemporaryStoragePlanner.SelectionResult selected = probe.plan(input);
            if (!selected.selected() || selected.positions().isEmpty()) {
                finish(SchematicBuildOutcome.Status.UNSAFE,
                        "temporary_storage_" + selected.degradationToken());
                return false;
            }
            temporaryStorage = MinecraftTemporaryStorageFactory.create(
                    config, selected.positions().get(0), policy.hardDeadlineEpochMs());
            TemporaryStoragePlanner.SelectionResult repeated = temporaryStorage.plan(
                    temporaryStorage.selectionInput(candidates, footprint, clearance, finalCells,
                            requiredAirAtCandidates, need, false));
            if (!repeated.selected() || !selected.positions().equals(repeated.positions())) {
                finish(SchematicBuildOutcome.Status.UNSAFE, "temporary_storage_selection_drift");
                return false;
            }
            for (BlockPos position : selected.positions()) {
                if (!declareLeaseMutation(position)) {
                    finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, leaseFailureReason);
                    return false;
                }
                temporaryStorageCells.add(position.immutable());
            }
            List<MinecraftTemporaryStorageAdapter.ContainerRequest> requests = selected.positions().stream()
                    .map(position -> new MinecraftTemporaryStorageAdapter.ContainerRequest(position, null))
                    .toList();
            temporaryStoragePlacement = temporaryStorage.placementPlan(requests);
            if (!temporaryStoragePlacement.accepted()) {
                finish(SchematicBuildOutcome.Status.UNSAFE, "temporary_storage_placement_rejected");
                return false;
            }
            storageChestUnits = (int) temporaryStoragePlacement.children().stream()
                    .filter(child -> child.kind()
                            == MinecraftTemporaryStorageAdapter.PlacementKind.CHEST)
                    .count();
            ResourceKey chestKey = new MinecraftResourceKeyAdapter().key(Items.CHEST);
            required.merge(chestKey, storageChestUnits, Math::addExact);
            templates.putIfAbsent(chestKey, new ItemStack(Items.CHEST));
            storageStage = StorageStage.GATHER_BOOTSTRAP;
            return persistTemporaryStorageSidecar();
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.UNSAFE, "temporary_storage_context_unavailable");
            return false;
        }
    }

    private List<BlockPos> temporaryStorageCandidates() {
        BlockPos center = navigationAnchorWorld();
        List<BlockPos> result = new ArrayList<>(441);
        for (int dx = -10; dx <= 10; dx++) {
            for (int dz = -10; dz <= 10; dz++) {
                if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) continue;
                BlockPos candidate = center.offset(dx, 0, dz).immutable();
                if (leaseProtectedCells.contains(candidate)
                        || leaseProtectedCells.contains(candidate.below())) continue;
                result.add(candidate);
            }
        }
        return result;
    }

    private int materialCapacityShortfallSlots(Map<Item, Integer> required) {
        if (controller == null || controller.getInventory() == null) return Integer.MAX_VALUE;
        LivingEntityInventory inventory = controller.getInventory();
        int emptySlots = 0;
        Map<Item, Integer> room = new HashMap<>();
        for (ItemStack stack : inventory.main) {
            if (stack.isEmpty()) {
                emptySlots++;
            } else if (stack.isStackable()) {
                room.merge(stack.getItem(),
                        Math.max(0, stack.getMaxStackSize() - stack.getCount()), Integer::sum);
            }
        }
        long slotsNeeded = 0L;
        for (Map.Entry<Item, Integer> entry : required.entrySet()) {
            Item item = entry.getKey();
            int missing = Math.max(0, entry.getValue() - countInventory(item));
            int remaining = Math.max(0, missing - room.getOrDefault(item, 0));
            if (remaining > 0) {
                slotsNeeded += (remaining + (long) Math.max(1, item.getMaxStackSize()) - 1L)
                        / Math.max(1, item.getMaxStackSize());
            }
        }
        long shortfall = Math.max(0L, slotsNeeded - emptySlots);
        return shortfall > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) shortfall;
    }

    private int materialCapacityShortfallSlots() {
        Map<Item, Integer> required = new HashMap<>();
        for (MaterialLine line : shoppingList) {
            required.merge(line.item, line.remainingUnits(), Math::addExact);
        }
        return materialCapacityShortfallSlots(required);
    }

    private static Map<Item, Integer> itemTotals(
            Map<ResourceKey, Integer> exact,
            Map<ResourceKey, ItemStack> templates) {
        Map<Item, Integer> totals = new HashMap<>();
        exact.forEach((key, units) -> {
            ItemStack template = templates.get(key);
            if (template == null || template.isEmpty()) {
                throw new IllegalArgumentException("material template missing");
            }
            totals.merge(template.getItem(), units, Math::addExact);
        });
        return totals;
    }

    /** Validates catalogue leaves and claims existing carried stock without creating a second ledger. */
    private boolean claimMaterials() {
        if (!shoppingListFrozen) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "material_plan_not_frozen");
            return false;
        }
        for (MaterialLine line : shoppingList) {
            if (!TaskCatalogue.taskExists(line.item)
                    || TaskCatalogue.getItemTask(line.item, 1) == null) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "catalogue_resource_unavailable");
                return false;
            }
        }
        if (policy.freeBuilding()) return true;
        MaterialReservationService ledger = policy.materialReservations();
        if (ledger == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "material_reservation_unavailable");
            return false;
        }
        if (ledger.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS) {
            for (MaterialLine line : shoppingList) {
                int remaining = line.remainingUnits();
                if (remaining == 0) {
                    line.reservedUnits = 0;
                    continue;
                }
                MaterialReservationService.ReadResult read;
                try {
                    read = ledger.readCurrentConsumptiveClaim(line.exactKey);
                } catch (RuntimeException unavailable) {
                    finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "material_claim_unavailable");
                    return false;
                }
                if (read.status() == MaterialReservationService.ReadStatus.DURABLE_PENDING) {
                    materialReadPending = true;
                    return false;
                }
                if (read.status() != MaterialReservationService.ReadStatus.DURABLE_AVAILABLE) {
                    finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, read.reasonToken());
                    return false;
                }
                if (read.freeUnits() < remaining) {
                    recordDeficit(line.item, Math.max(1, remaining - read.freeUnits()),
                            "material_claim_deficit");
                    finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT, "material_claim_deficit");
                    return false;
                }
                line.reservedUnits = remaining;
            }
            materialReadPending = false;
            return true;
        }
        try {
            for (MaterialLine line : shoppingList) {
                reserveLiveMaterials(line);
            }
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "material_claim_failed");
            return false;
        }
        materialReadPending = false;
        return true;
    }

    /** Starts one catalogue resource task only for the current live deficit. */
    private boolean startMaterialGather() {
        materialReadPending = false;
        if (policy.freeBuilding()) return false;
        MaterialLine line = null;
        int deficit = 0;
        for (MaterialLine candidate : shoppingList) {
            int observedDeficit = liveDeficit(candidate);
            if (materialReadPending) return false;
            if (observedDeficit > 0) {
                line = candidate;
                deficit = observedDeficit;
                break;
            }
        }
        if (line == null) return false;
        // ResourceTask targets are item-only absolute carried totals.  Offset the current item
        // count by the exact-key deficit so a wrong-key same-item stack cannot complete the child
        // before the frozen resource identity is present.
        int targetCount;
        try {
            targetCount = exactAcquisitionTarget(countInventory(line.item), deficit);
        } catch (RuntimeException invalidTarget) {
            finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT,
                    "material_gather_target_overflow");
            return false;
        }
        ResourceTask gather = TaskCatalogue.getItemTask(line.item, targetCount);
        if (gather == null) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, "catalogue_resource_unavailable");
            return false;
        }
        activeMaterialLine = line;
        activeCell = null;
        activeChildKind = ChildKind.GATHER;
        beginStep("gather_" + line.resourceId);
        activeChild = gather;
        setDebugState("Gathering " + line.resourceId);
        return true;
    }

    /** Final capacity fence after any root-owned temporary storage deposit has settled. */
    private boolean proveMaterialCapacity() {
        if (policy.freeBuilding() || shoppingList.isEmpty()) return true;
        if (controller == null || controller.getInventory() == null) {
            finish(SchematicBuildOutcome.Status.UNSAFE, "material_inventory_unavailable");
            return false;
        }
        try {
            if (!controller.getSlotHandler().getCursorStack().isEmpty()) {
                finish(SchematicBuildOutcome.Status.UNSAFE, "material_cursor_not_empty");
                return false;
            }
            if (materialCapacityShortfallSlots() > 0) {
                finish(SchematicBuildOutcome.Status.UNSAFE, "material_inventory_capacity_unproven");
                return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.UNSAFE, "material_inventory_capacity_unavailable");
            return false;
        }
    }

    private boolean advanceTemporaryStorageStaging() {
        if (storageStage == StorageStage.NOT_NEEDED || storageStage == StorageStage.READY) return false;
        if (temporaryStorage == null || temporaryStoragePlacement == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_authority_unavailable");
            return false;
        }
        if (storageStage == StorageStage.GATHER_BOOTSTRAP) {
            MaterialLine chest = materialLine(Items.CHEST);
            long exactChestUnits = chest == null ? 0L : countExactInventory(chest.exactKey);
            if (chest != null && exactAcquisitionSatisfied(exactChestUnits, storageChestUnits)) {
                storageStage = StorageStage.PLACE;
                return false;
            }
            ResourceTask gather;
            try {
                int targetCount = exactAcquisitionTarget(countInventory(Items.CHEST),
                        exactAcquisitionDeficit(storageChestUnits, exactChestUnits));
                gather = chest == null ? null : TaskCatalogue.getItemTask(Items.CHEST, targetCount);
            } catch (RuntimeException invalidTarget) {
                finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT,
                        "temporary_storage_bootstrap_unavailable");
                return false;
            }
            if (gather == null) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED,
                        "temporary_storage_bootstrap_unavailable");
                return false;
            }
            activeMaterialLine = chest;
            activeCell = null;
            activeChildKind = ChildKind.GATHER;
            beginStep("gather_storage_chest");
            activeChild = gather;
            return true;
        }
        if (storageStage == StorageStage.PLACE) {
            MinecraftTemporaryStorageAdapter.PlacementChildIntent intent = nextStoragePlacementIntent();
            if (intent == null) {
                for (MinecraftTemporaryStorageAdapter.SiteLifecycleSnapshot site
                        : temporaryStorage.siteLifecycles()) {
                    if (site.waypointRegistered()) continue;
                    TemporaryStorageRuntime.SeamResult registration;
                    if (site.canonical().equals(temporaryStorage.selectedPosition())) {
                        TemporaryStorageRuntime.RuntimeResult primary = temporaryStorage.registerWaypoint();
                        registration = primary.code() == TemporaryStoragePlan.ResultCode.REGISTERED
                                ? TemporaryStorageRuntime.SeamResult.success(primary.degradation())
                                : TemporaryStorageRuntime.SeamResult.rejected(primary.degradation());
                    } else {
                        registration = temporaryStorage.registerSiteWaypoint(site.siteId());
                    }
                    if (!registration.accepted()) {
                        markTemporaryStorageResidue(registration.token());
                        return false;
                    }
                    if (!persistTemporaryStorageCheckpoint()) return false;
                    return false;
                }
                storageStage = StorageStage.DEPOSIT;
                return false;
            }
            if (!ensureMaterialForPlacement(intent.material(), intent.count())) return false;
            MinecraftTemporaryStorageAdapter.PlacementIntentProposal proposal =
                    temporaryStorage.proposePlacementIntent(intent).orElse(null);
            if (proposal == null || !persistTemporaryStorageCheckpoint()) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "temporary_storage_placement_intent_failed");
                return false;
            }
            MinecraftTemporaryStorageAdapter.PlacementIntentAck acknowledgement =
                    temporaryStorage.acknowledgePlacementIntent(proposal).orElse(null);
            if (acknowledgement == null || !persistTemporaryStorageCheckpoint()) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "temporary_storage_placement_ack_failed");
                return false;
            }
            activeStoragePlacement = intent;
            activeCell = null;
            activeMaterialLine = materialLine(intent.material());
            activeChildKind = ChildKind.STORAGE_PLACE;
            beginStep(proposal.stepId(), proposal.attemptId());
            activeChild = new PlaceSchematicUnitTask(
                    intent.target(), intent.target().below(), Direction.UP,
                    intent.expectedBlock().defaultBlockState(), intent.material(), intent.count(),
                    operationId, interactionPolicy(), faults, null, policy.payloadRuntime(),
                    proposal.attemptId());
            return true;
        }
        if (storageStage == StorageStage.DEPOSIT) {
            if (materialCapacityShortfallSlots() <= 0) {
                storageStage = StorageStage.READY;
                return false;
            }
            return startTemporaryStorageTransfer(TemporaryStoragePlan.ScanDirection.DEPOSIT);
        }
        return false;
    }

    private MinecraftTemporaryStorageAdapter.PlacementChildIntent nextStoragePlacementIntent() {
        Set<UUID> settled = new HashSet<>();
        temporaryStorage.siteLifecycles().forEach(site -> settled.addAll(site.settledPartIds()));
        return temporaryStoragePlacement.containers().stream()
                .flatMap(site -> site.children().stream()
                        .sorted(Comparator.comparingInt(child ->
                                child.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.CHEST
                                        && child.target().equals(site.canonical()) ? 1 : 0)))
                .filter(child -> !settled.contains(child.childId()))
                .findFirst().orElse(null);
    }

    private boolean startTemporaryStorageTransfer(TemporaryStoragePlan.ScanDirection direction) {
        TemporaryStoragePlan.PendingTransfer pending = temporaryStorage.pendingTransfers().stream()
                .filter(value -> value.direction() == direction)
                .findFirst().orElse(null);
        TemporaryStoragePlan.ExactStackTransfer exact;
        UUID demandId;
        Optional<MinecraftTemporaryStorageAdapter.TransferIntentProposal> proposed;
        if (pending != null) {
            if (!temporaryStorage.selectSite(pending.siteId())) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
                return false;
            }
            exact = exactStorageTransfer(pending.exactKey(), pending.units(), direction);
            if (exact == null) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.TRANSFER_RECEIPT_MISMATCH);
                return false;
            }
            demandId = pending.demandId();
            proposed = temporaryStorage.proposeTransferResume(pending, exact);
        } else if (direction == TemporaryStoragePlan.ScanDirection.DEPOSIT) {
            StorageStackCandidate candidate = nextStorageDepositCandidate();
            if (candidate == null) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.CAPACITY_UNAVAILABLE);
                return false;
            }
            MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
            exact = new TemporaryStoragePlan.ExactStackTransfer(
                    candidate.stack().getItem(),
                    com.player2.playerengine.containeraccess.StorageItemArgs.displayIdFor(
                            candidate.stack().getItem()),
                    keys.key(candidate.stack()), candidate.stack(), candidate.units());
            demandId = RecoveryIds.semanticId("playerengine:schematic_storage_demand",
                    operationId.toString(), Long.toString(++storageDemandSequence),
                    Integer.toString(candidate.slot()),
                    exact.exactKey().toString());
            if (!selectTemporaryStorageSite(direction, exact.exactKey())) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.CAPACITY_UNAVAILABLE);
                return false;
            }
            proposed = temporaryStorage.proposeDepositTransfer(demandId, exact);
        } else {
            OutstandingStorageTransfer outstanding = nextOutstandingStorageTransfer();
            if (outstanding == null) {
                storageStage = StorageStage.REMOVE;
                return false;
            }
            if (!temporaryStorage.selectSite(outstanding.siteId())) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
                return false;
            }
            exact = exactStorageTransfer(outstanding.exactKey(), outstanding.units(), direction);
            if (exact == null) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.CONTAINER_STOLEN);
                return false;
            }
            demandId = outstanding.demandId();
            proposed = temporaryStorage.proposeWithdrawTransfer(demandId, exact);
        }
        MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal = proposed.orElse(null);
        if (proposal == null || !persistTemporaryStorageCheckpoint()) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_transfer_intent_failed");
            return false;
        }
        MinecraftTemporaryStorageAdapter.TransferIntentAck acknowledgement =
                temporaryStorage.acknowledgeTransferIntent(proposal).orElse(null);
        if (acknowledgement == null || !persistTemporaryStorageCheckpoint()) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_transfer_ack_failed");
            return false;
        }
        TemporaryStorageRuntime.RuntimeResult enabled =
                temporaryStorage.enableTransferChild(acknowledgement);
        if (enabled.transferChild() == null) {
            markTemporaryStorageResidue(enabled.degradation());
            return false;
        }
        activeStorageTransferProposal = proposal;
        activeStorageTransfer = enabled.transferChild();
        activeCell = null;
        activeMaterialLine = null;
        activeChildKind = ChildKind.STORAGE_TRANSFER;
        beginStep(proposal.stepId(), proposal.attemptId());
        activeChild = activeStorageTransfer.task();
        return true;
    }

    private record StorageStackCandidate(int slot, ItemStack stack, int units) {}

    private StorageStackCandidate nextStorageDepositCandidate() {
        if (controller == null || controller.getInventory() == null) return null;
        Map<Item, Integer> excess = new HashMap<>();
        for (MaterialLine line : shoppingList) {
            excess.put(line.item, Math.max(0, countInventory(line.item) - line.remainingUnits()));
        }
        List<ItemStack> main = controller.getInventory().main;
        for (int slot = 0; slot < main.size(); slot++) {
            ItemStack stack = main.get(slot);
            if (stack.isEmpty()) continue;
            MaterialLine line = materialLine(stack.getItem());
            if (line == null) return new StorageStackCandidate(slot, stack.copy(), stack.getCount());
            int availableExcess = excess.getOrDefault(stack.getItem(), 0);
            if (availableExcess > 0) {
                int units = Math.min(stack.getCount(), availableExcess);
                excess.put(stack.getItem(), availableExcess - units);
                return new StorageStackCandidate(slot, stack.copy(), units);
            }
        }
        return null;
    }

    private record OutstandingStorageTransfer(
            UUID siteId, UUID demandId, ResourceKey exactKey, int units) {}

    private OutstandingStorageTransfer nextOutstandingStorageTransfer() {
        Map<String, Long> deposited = new java.util.LinkedHashMap<>();
        Map<String, Long> withdrawn = new java.util.LinkedHashMap<>();
        Map<String, TemporaryStoragePlan.SettledTransfer> exemplar = new HashMap<>();
        for (TemporaryStoragePlan.SettledTransfer settled : temporaryStorage.settledTransfers()) {
            String key = settled.siteId() + "|" + settled.demandId() + "|" + settled.exactKey();
            exemplar.putIfAbsent(key, settled);
            Map<String, Long> destination = settled.direction()
                    == TemporaryStoragePlan.ScanDirection.DEPOSIT ? deposited : withdrawn;
            destination.merge(key, settled.movedUnits(), Math::addExact);
        }
        for (Map.Entry<String, Long> entry : deposited.entrySet()) {
            long remaining = entry.getValue() - withdrawn.getOrDefault(entry.getKey(), 0L);
            if (remaining <= 0L) continue;
            TemporaryStoragePlan.SettledTransfer source = exemplar.get(entry.getKey());
            return new OutstandingStorageTransfer(source.siteId(), source.demandId(), source.exactKey(),
                    (int) Math.min(remaining,
                            com.player2.playerengine.containeraccess.StorageItemArgs.MAX_COUNT));
        }
        return null;
    }

    private TemporaryStoragePlan.ExactStackTransfer exactStorageTransfer(
            ResourceKey key,
            int units,
            TemporaryStoragePlan.ScanDirection direction) {
        ItemStack template = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? exactStackInInventory(key) : exactStackInTemporaryStorage(key);
        if (template == null || template.isEmpty()) return null;
        return new TemporaryStoragePlan.ExactStackTransfer(
                template.getItem(),
                com.player2.playerengine.containeraccess.StorageItemArgs.displayIdFor(template.getItem()),
                key, template, units);
    }

    private ItemStack exactStackInInventory(ResourceKey key) {
        if (controller == null || controller.getInventory() == null) return null;
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        for (ItemStack stack : controller.getInventory().main) {
            if (!stack.isEmpty() && keys.key(stack).equals(key)) return stack.copyWithCount(1);
        }
        return null;
    }

    private ItemStack exactStackInTemporaryStorage(ResourceKey key) {
        if (temporaryStorage == null || controller == null || controller.getWorld() == null) return null;
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        for (MinecraftTemporaryStorageAdapter.SiteLifecycleSnapshot site
                : temporaryStorage.siteLifecycles()) {
            if (site.identity() == null || !site.waypointRegistered()) continue;
            ContainerResolver.Resolution resolution = ContainerResolver.resolve(
                    controller.getWorld(), site.canonical());
            ResolvedContainer resolved = resolution.ok() ? resolution.resolved() : null;
            if (resolved == null) continue;
            for (int slot = 0; slot < resolved.container().getContainerSize(); slot++) {
                ItemStack stack = resolved.container().getItem(slot);
                if (!stack.isEmpty() && keys.key(stack).equals(key)) return stack.copyWithCount(1);
            }
        }
        return null;
    }

    private boolean selectTemporaryStorageSite(
            TemporaryStoragePlan.ScanDirection direction,
            ResourceKey key) {
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        for (MinecraftTemporaryStorageAdapter.SiteLifecycleSnapshot site
                : temporaryStorage.siteLifecycles()) {
            if (!site.waypointRegistered() || site.removalSettled()) continue;
            ContainerResolver.Resolution resolution = ContainerResolver.resolve(
                    controller.getWorld(), site.canonical());
            ResolvedContainer resolved = resolution.ok() ? resolution.resolved() : null;
            if (resolved == null) continue;
            boolean usable = false;
            for (int slot = 0; slot < resolved.container().getContainerSize(); slot++) {
                ItemStack stack = resolved.container().getItem(slot);
                if (direction == TemporaryStoragePlan.ScanDirection.DEPOSIT) {
                    if (stack.isEmpty() || keys.key(stack).equals(key)
                            && stack.getCount() < stack.getMaxStackSize()) {
                        usable = true;
                        break;
                    }
                } else if (!stack.isEmpty() && keys.key(stack).equals(key)) {
                    usable = true;
                    break;
                }
            }
            if (usable && temporaryStorage.selectSite(site.siteId())) return true;
        }
        return false;
    }

    private boolean advanceTemporaryStorageFinalization() {
        if (temporaryStorage == null || storageStage == StorageStage.NOT_NEEDED
                || storageStage == StorageStage.COMPLETE || storageStage == StorageStage.RESIDUE) {
            return false;
        }
        if (storageStage == StorageStage.READY || storageStage == StorageStage.DEPOSIT) {
            storageStage = StorageStage.WITHDRAW;
            return false;
        }
        if (storageStage == StorageStage.WITHDRAW) {
            return startTemporaryStorageTransfer(TemporaryStoragePlan.ScanDirection.WITHDRAW);
        }
        if (storageStage != StorageStage.REMOVE) return false;
        if (activeStorageRemoval == null) {
            activeStorageRemoval = temporaryStorage.pendingRemovalIntent().orElse(null);
            MinecraftTemporaryStorageAdapter.SiteLifecycleSnapshot site = activeStorageRemoval == null
                    ? temporaryStorage.siteLifecycles().stream()
                    .filter(value -> value.waypointRegistered() && !value.removalSettled())
                    .findFirst().orElse(null)
                    : temporaryStorage.siteLifecycles().stream()
                    .filter(value -> value.canonical().equals(
                            activeStorageRemoval.child().expected().canonicalPos()))
                    .findFirst().orElse(null);
            if (site == null) {
                temporaryStorageCells.clear();
                storageStage = StorageStage.COMPLETE;
                return false;
            }
            activeStorageRemovalSiteId = site.siteId();
            TemporaryStorageRuntime.RuntimeResult request = null;
            if (activeStorageRemoval == null) {
                if (site.canonical().equals(temporaryStorage.selectedPosition())) {
                    request = temporaryStorage.requestRemoval();
                    activeStorageRemoval = temporaryStorage.removalIntent(request).orElse(null);
                } else {
                    activeStorageRemoval = temporaryStorage.removalIntent(site.siteId()).orElse(null);
                }
            }
            if (activeStorageRemoval == null || !persistTemporaryStorageCheckpoint()) {
                markTemporaryStorageResidue(request == null
                        ? TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL
                        : request.degradation());
                return false;
            }
            settledStorageRemovalChildren.clear();
            storageRemovalCursor = 0;
        }
        while (storageRemovalCursor < activeStorageRemoval.breakOrder().size()) {
            BlockPos target = activeStorageRemoval.breakOrder().get(storageRemovalCursor);
            if (!loaded(target)) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
                return false;
            }
            BlockState expected = controller.getWorld().getBlockState(target);
            if (expected.isAir()) {
                // A process-lost break is credited only at the final all-AIR + acknowledged
                // removal-proposal fence below. Skipping it here cannot delete the waypoint.
                storageRemovalCursor++;
                continue;
            }
            UUID attempt = activeStorageRemoval.breakReceiptKeys().get(storageRemovalCursor);
            activeChildKind = ChildKind.STORAGE_REMOVE;
            activeCell = null;
            activeMaterialLine = null;
            beginStep("storage_remove_" + encodePosition(target), attempt);
            activeChild = new BreakSchematicBlockTask(target, expected, Direction.UP, operationId,
                    live -> receiptOwned(target) && live.equals(expected), interactionPolicy(), faults, attempt);
            return true;
        }
        MinecraftTemporaryStorageAdapter.SiteLifecycleSnapshot site = temporaryStorage.siteLifecycles().stream()
                .filter(value -> value.siteId().equals(activeStorageRemovalSiteId))
                .findFirst().orElse(null);
        TemporaryStoragePlan.ResultCode removalCode;
        TemporaryStoragePlan.DegradationToken removalDegradation;
        boolean allTaskReceipts = settledStorageRemovalChildren.size()
                == activeStorageRemoval.breakOrder().size();
        if (site != null && site.canonical().equals(temporaryStorage.selectedPosition())) {
            TemporaryStorageRuntime.RuntimeResult removed = allTaskReceipts
                    ? temporaryStorage.settleRemoval(activeStorageRemoval,
                    List.copyOf(settledStorageRemovalChildren))
                    : temporaryStorage.settleRemovalFromLive(activeStorageRemoval);
            removalCode = removed.code();
            removalDegradation = removed.degradation();
        } else {
            MinecraftTemporaryStorageAdapter.SiteRemovalResult removed =
                    allTaskReceipts
                            ? temporaryStorage.settleSiteRemoval(activeStorageRemovalSiteId,
                            activeStorageRemoval, List.copyOf(settledStorageRemovalChildren))
                            : temporaryStorage.settleSiteRemovalFromLive(
                            activeStorageRemovalSiteId, activeStorageRemoval);
            removalCode = removed.code();
            removalDegradation = removed.degradation();
        }
        if (removalCode == TemporaryStoragePlan.ResultCode.DELETED) {
            temporaryStorageCells.removeAll(activeStorageRemoval.breakOrder());
            activeStorageRemoval = null;
            activeStorageRemovalSiteId = null;
            settledStorageRemovalChildren.clear();
            storageRemovalCursor = 0;
            storageStage = StorageStage.REMOVE;
            persistTemporaryStorageCheckpoint();
        } else {
            markTemporaryStorageResidue(removalDegradation);
        }
        return false;
    }

    private void markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken degradation) {
        TemporaryStoragePlan.DegradationToken token = degradation == null
                ? TemporaryStoragePlan.DegradationToken.INVALID_STATE : degradation;
        temporaryStorageDegradations.add("storage_" + token.name().toLowerCase(java.util.Locale.ROOT));
        storageStage = StorageStage.RESIDUE;
    }

    private boolean persistTemporaryStorageCheckpoint() {
        if (!persistTemporaryStorageSidecar()) return false;
        checkpoint = checkpoint(false);
        if (!persistCheckpoint()) return false;
        if (checkpointAuthority == null && pendingTemporaryStorageReference != null) {
            // Unit fixtures have no generic root CAS. Their local checkpoint store is the durable
            // authority, so promote only after that store returned normally.
            pendingTemporaryStorageReferenceDurablyAcknowledged = true;
            return promoteDurablyAcknowledgedTemporaryStorageCheckpoint();
        }
        return true;
    }

    private boolean persistTemporaryStorageSidecar() {
        if (temporaryStorageCheckpointStore == null) return true;
        try {
            long generation = pendingTemporaryStorageReference == null
                    ? temporaryStorageReference == null ? 1L
                    : Math.addExact(temporaryStorageReference.generation(), 1L)
                    : pendingTemporaryStorageReference.generation();
            SchematicTemporaryStorageCheckpointStore.TicketReference staged =
                    temporaryStorageCheckpointStore.persist(
                            operationId, generation, temporaryStorageStateTokens());
            if (pendingTemporaryStorageReferenceDurablyAcknowledged
                    && pendingTemporaryStorageReference != null
                    && !pendingTemporaryStorageReference.equals(staged)) {
                throw new IllegalStateException("durably acknowledged storage snapshot changed");
            }
            if (!staged.equals(pendingTemporaryStorageReference)) {
                pendingTemporaryStorageReference = staged;
                pendingTemporaryStorageReferenceDurablyAcknowledged = false;
            }
            return true;
        } catch (Exception unavailable) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_checkpoint_persist_failed");
            return false;
        }
    }

    private boolean reconcileMaterialDeficit() {
        materialReadPending = false;
        if (policy.freeBuilding()) {
            phase = Phase.BUILD_LAYER;
            return true;
        }
        MaterialLine firstDeficit = null;
        int deficit = 0;
        for (MaterialLine line : shoppingList) {
            int observedDeficit = liveDeficit(line);
            if (materialReadPending) return false;
            if (observedDeficit > 0) {
                firstDeficit = line;
                deficit = observedDeficit;
                break;
            }
        }
        if (firstDeficit == null) {
            noProgressRepeats = 0;
            phase = storageStage == StorageStage.READY || storageStage == StorageStage.NOT_NEEDED
                    ? Phase.BUILD_LAYER : Phase.STAGE_STORAGE;
            return true;
        }
        recordDeficit(firstDeficit.item, deficit, "material_deficit");
        if (policy.materialReservations() != null
                && policy.materialReservations().mode() == MaterialReservationService.Mode.DURABLE_CLAIMS) {
            finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT, "material_claim_deficit");
            return false;
        }
        if (noProgressRepeats >= policy.maxNoProgressRepeats()) {
            finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT, "material_deficit");
            return false;
        }
        phase = Phase.GATHER;
        return true;
    }

    private int liveDeficit(MaterialLine line) {
        return materialLiveDeficit(line.requiredUnits, line.replacementUnits,
                line.verifiedDebitedUnits, availableMaterialUnits(line));
    }

    private int availableMaterialUnits(MaterialLine line) {
        materialReadPending = false;
        int remaining = line.remainingUnits();
        if (remaining == 0) return 0;
        long exactUnits = countExactInventory(line.exactKey);
        int exactAvailable = exactUnits > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) exactUnits;
        if (policy.freeBuilding()) return Math.min(remaining, exactAvailable);
        MaterialReservationService ledger = policy.materialReservations();
        if (ledger == null) return 0;
        if (ledger.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS) {
            try {
                MaterialReservationService.ReadResult read = ledger.readCurrentConsumptiveClaim(line.exactKey);
                if (read.status() == MaterialReservationService.ReadStatus.DURABLE_PENDING) {
                    materialReadPending = true;
                    return 0;
                }
                return read.status() == MaterialReservationService.ReadStatus.DURABLE_AVAILABLE
                        ? Math.min(remaining, Math.min(exactAvailable, read.freeUnits())) : 0;
            } catch (RuntimeException unavailable) {
                return 0;
            }
        }
        try {
            // A legacy reservation is a claim over live carried stock, not a receipt.  Cap the
            // claim view by the current physical inventory so a disappeared stack re-enters
            // DEFICIT instead of being treated as still available merely because the ledger row
            // survived.
            return Math.min(remaining, Math.min(exactAvailable,
                    Math.max(0, ledger.freeInventoryOnly(controller, line.item) + line.reservedUnits)));
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    private void reserveLiveMaterials(MaterialLine line) {
        MaterialReservationService ledger = policy.materialReservations();
        if (policy.freeBuilding() || ledger == null
                || ledger.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS) return;
        int needed = Math.max(0, line.remainingUnits() - line.reservedUnits);
        if (needed == 0) return;
        int free = Math.max(0, ledger.freeInventoryOnly(controller, line.item));
        line.reservedUnits += ledger.reserve(controller, line.item, Math.min(needed, free));
    }

    private SchematicRepairPlan.Observation observe(BlockPos position) {
        return observe(position, null);
    }

    private SchematicRepairPlan.Observation observe(
            BlockPos position, SchematicPrestateClearPlan.Entry preAdmissionClear) {
        if (!loaded(position)) return SchematicRepairPlan.Observation.unloaded();
        BlockState observed = controller.getWorld().getBlockState(position);
        // A hard lease authorizes this root to mutate declared cells, but it is not provenance:
        // an observed pre-existing block becomes owned only after a settled/recovered receipt proves
        // this operation placed it. The operationOwned predicate is lease permission, not provenance.
        boolean protectedOther = protectedByOther(position);
        boolean owned = receiptOwned(position);
        PlannedCell planned = cells.stream().filter(cell -> cell.target().equals(position)).findFirst().orElse(null);
        boolean payloadExact = planned == null
                || (loadedFootprint(planned.target(), planned.desired())
                && VanillaPlacementRecipeResolver.footprintExact(
                        controller.getWorld(), position, planned.desired())
                && payloadMatches(planned.source().payload(), position));
        SchematicRepairPlan.Observation live = new SchematicRepairPlan.Observation(
                observed, true, owned, protectedOther, !protectedOther, payloadExact);
        return projectPrestateForInitialReconcile(
                mode, admissionComplete, preAdmissionClear, live,
                preAdmissionClear != null && prestateEntryMatchesLive(preAdmissionClear));
    }

    /** Material planning sees only an authenticated frozen clear as its post-clear state. */
    static SchematicRepairPlan.Observation projectPrestateForInitialReconcile(
            OperationMode mode,
            boolean admissionComplete,
            SchematicPrestateClearPlan.Entry prestate,
            SchematicRepairPlan.Observation live,
            boolean exactFrozenPrestate) {
        Objects.requireNonNull(mode, "operation mode");
        Objects.requireNonNull(live, "live observation");
        if (mode != OperationMode.NEW_BUILD || admissionComplete
                || prestate == null || !exactFrozenPrestate) {
            return live;
        }
        return new SchematicRepairPlan.Observation(
                prestate.expectedAfterState(), live.loaded(), live.ownedByOperation(),
                live.protectedByOther(), live.safeToMutate(), live.payloadExact());
    }

    private boolean payloadMatches(BlockEntityPayloadBridge.Payload expected, BlockPos position) {
        if (expected == null) return true;
        BlockEntity live = controller.getWorld().getBlockEntity(position);
        return policy.payloadRuntime().matches(expected, live);
    }

    /** Permission to issue a declared mutation; this is intentionally not observed ownership. */
    private boolean leaseAllowsMutation(BlockPos position) {
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        return policy.operationOwned().test(position)
                || (store != null && store.allowsOwnedMutation(operationId, dimensionId, position));
    }

    /** Provenance established only by a settled or recovered receipt. */
    private boolean receiptOwned(BlockPos position) {
        boolean pendingOwned = recoveredPending != null && recoveredPending.target().equals(position);
        return ownedPositions.contains(position)
                || ownedScaffold.contains(position)
                || pendingOwned;
    }

    /** Hard protection from another operation or policy authority, not this root's own lease. */
    private boolean protectedByOther(BlockPos position) {
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        PlayerPlacedBlockStore.HardLease ownLease = store == null ? null : store.hardLease(operationId);
        boolean ownProtected = ownLease != null && ownLease.protectedCells().contains(position);
        boolean otherLease = store != null
                && store.isHardProtected(dimensionId, position)
                && !ownProtected
                && !store.allowsOwnedMutation(operationId, dimensionId, position);
        // A policy HARD row may be this root's own active lease. Exempt mutation permission here;
        // provenance remains receipt-only in receiptOwned().
        boolean policyProtection = policyProtectionCountsAsOther(
                policy.hardProtected().test(position), ownProtected, leaseAllowsMutation(position));
        return otherLease || policyProtection;
    }

    static boolean policyProtectionCountsAsOther(
            boolean policyProtected, boolean ownLeaseProtected, boolean leaseAllowsMutation) {
        return policyProtected && !ownLeaseProtected && !leaseAllowsMutation;
    }

    /** Reclassifies a completed manual-repair record immediately before its first mutation. */
    private boolean ensureManualRepairStarted() {
        if (mode != OperationMode.MANUAL_REPAIR
                || waypointData == null
                || waypointData.activity() != StructureWaypointData.Activity.COMPLETE) {
            return true;
        }
        if (!waypointRegistered || waypointAccess == null || waypointId == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_unavailable");
            return false;
        }
        try {
            WaypointMutationResult mutation = StructureWaypointService.startManualRepair(
                    waypointAccess,
                    waypointId,
                    waypointData,
                    operationId.toString(),
                    completedUnitCount(),
                    controller.getWorld().getGameTime(),
                    EMPTY_SHA256);
            noteWaypointMutation(mutation);
            if (!acceptedWaypointMutation(mutation) || mutation.current() == null
                    || mutation.current().structureData() == null) {
                finish(waypointFailureStatus(mutation), waypointFailureToken(mutation));
                return false;
            }
            waypointRecord = mutation.current();
            waypointData = waypointRecord.structureData();
            emitRepairStartedFeedback();
            return true;
        } catch (EllieGPSAccess.RuntimeClosedException closed) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_runtime_closed");
            return false;
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_transition_failed");
            return false;
        }
    }

    private void emitRepairStartedFeedback() {
        if (repairStartedFeedbackEmitted || controller == null) return;
        repairStartedFeedbackEmitted = true;
        try {
            controller.reportAgenticProgress(
                    SchematicFeedback.repairStartedPlayer(catalogEntry, origin), true);
        } catch (RuntimeException ignored) {
            // Feedback cannot change the accepted manual-repair transition.
        }
        try {
            AiConversationFeedback.deferInfo(
                    controller, SchematicFeedback.repairStartedModel(catalogEntry, origin));
        } catch (RuntimeException ignored) {
            // Conversation delivery is best effort; the waypoint transition remains authoritative.
        }
    }

    /** Returns the first unsettled member in the frozen dependent-before-support closure order. */
    private SchematicPrestateClearPlan.Entry firstPendingPrestateEntry() {
        if (!prestateReceiptsBelongToFrozenPlan()) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "prestate_closure_drift");
            return null;
        }
        for (SchematicPrestateClearPlan.RemovalClosure closure : prestateClearPlan.closures()) {
            if (!prestateClosureLoaded(closure)) return null;
            int prefix = prestateClosurePrefix(closure);
            if (prefix < 0) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "prestate_closure_drift");
                return null;
            }
            List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
            if (prefix >= members.size()) continue;
            if (!prestateClosureAuthorized(closure, prefix)) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "protected_target");
                return null;
            }
            return members.get(prefix).entry();
        }
        return null;
    }

    private boolean prestateReceiptsBelongToFrozenPlan() {
        for (SchematicBuildCheckpoint.UnitReceipt receipt : settledReceipts) {
            if (receipt.closureMember() != null
                    && !prestateIdentityBelongsToFrozenPlan(receipt.closureMember(), receipt.target())) {
                return false;
            }
        }
        return recoveredPending == null || recoveredPending.closureMember() == null
                || prestateIdentityBelongsToFrozenPlan(
                recoveredPending.closureMember(), recoveredPending.target());
    }

    private boolean prestateIdentityBelongsToFrozenPlan(
            SchematicBuildCheckpoint.ClosureMemberIdentity identity, BlockPos target) {
        return prestateMemberForIdentity(identity, target) != null;
    }

    private SchematicPrestateClearPlan.RemovalMember prestateMemberForIdentity(
            SchematicBuildCheckpoint.ClosureMemberIdentity identity, BlockPos target) {
        if (identity == null || target == null) return null;
        for (SchematicPrestateClearPlan.RemovalClosure closure : prestateClearPlan.closures()) {
            if (!closure.closureId().equals(identity.closureId())) continue;
            if (!closure.digest().equals(identity.closureDigest())) return null;
            List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
            if (identity.memberIndex() < 0 || identity.memberIndex() >= members.size()
                    || identity.memberCount() != members.size()) return null;
            SchematicPrestateClearPlan.RemovalMember member = members.get(identity.memberIndex());
            return member.memberId().equals(identity.memberId())
                    && member.position().equals(target) ? member : null;
        }
        return null;
    }

    private SchematicBuildCheckpoint.ClosureMemberIdentity legacySingletonPrestateIdentity(
            BlockPos target) {
        for (SchematicPrestateClearPlan.RemovalClosure closure : prestateClearPlan.closures()) {
            if (closure.compound() || closure.orderedMembers().size() != 1) continue;
            if (closure.orderedMembers().get(0).position().equals(target)) {
                return prestateClosureMemberIdentity(closure, 0);
            }
        }
        return null;
    }

    private boolean prestateClosureLoaded(SchematicPrestateClearPlan.RemovalClosure closure) {
        if (controller == null || controller.getWorld() == null) return false;
        for (SchematicPrestateClearPlan.RemovalMember member : closure.orderedMembers()) {
            if (!loaded(member.position())) return false;
        }
        return true;
    }

    private boolean prepareRecoveredPrestateWorldChild(
            SchematicBuildRecoveryTask.RecoveredChild recovered,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor,
            BlockPos target,
            String live) {
        if (mode != OperationMode.NEW_BUILD || frozenSiteAuthority == null
                || frozenSiteReference == null
                || !descriptorTargetIsAuthoritative(
                new ArrayList<>(prestateClearPlan.positions()), target)) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_recovery_site_authority_missing");
            return false;
        }
        SchematicPrestateClearPlan.Entry entry = prestateClearPlan.entries().stream()
                .filter(candidate -> candidate.position().equals(target)).findFirst().orElse(null);
        SchematicPrestateClearPlan.RemovalClosure closure =
                entry == null ? null : prestateClosureFor(entry);
        int memberIndex = closure == null ? -1 : prestateClosureMemberIndex(closure, target);
        if (entry == null || closure == null || memberIndex < 0) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "prestate_closure_identity_missing");
            return false;
        }
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        controller.getWorld(), closure, this::loaded);
        PrestateExecutionAuthority authority;
        try {
            authority = prestateExecutionAuthority(dimensionId, closure, memberIndex, proof);
        } catch (RuntimeException unavailable) {
            recoveredDescriptorState = RecoveredDescriptorState.FOREIGN;
            activePrestateEntry = entry;
            activeChild = new RecoveredChildProbeTask(recovered.stepId());
            return true;
        }
        if (!authority.target().equals(target)) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "schematic_child_descriptor_drift");
            return false;
        }
        RecoveredWorldDisposition liveDisposition = recoveredWorldDisposition(
                descriptor.beforeDigest(), descriptor.afterDigest(), live);
        boolean beforeAuthorized = liveDisposition == RecoveredWorldDisposition.BEFORE
                && prestateClosurePrefix(closure) == memberIndex
                && prestateMutationAuthorized(entry)
                && prestateEntryMatchesState(entry, authority.executionState());
        boolean afterAuthorized = liveDisposition == RecoveredWorldDisposition.APPLIED
                && recoveredPrestateAfterStageAuthorized(closure, memberIndex);
        RecoveredPrestateDecision decision = recoveredPrestateDecision(
                authority, descriptor.beforeDigest(), descriptor.afterDigest(), live,
                beforeAuthorized, afterAuthorized);
        switch (decision.action()) {
            case SETTLE_APPLIED -> {
                recoveredDescriptorState = RecoveredDescriptorState.APPLIED;
                activePrestateEntry = entry;
                activeCell = null;
                activeMaterialLine = null;
                activeChild = new RecoveredChildProbeTask(recovered.stepId());
                return true;
            }
            case FOREIGN -> {
                recoveredDescriptorState = RecoveredDescriptorState.FOREIGN;
                activePrestateEntry = entry;
                activeChild = new RecoveredChildProbeTask(recovered.stepId());
                return true;
            }
            case RECONSTRUCT_BEFORE -> {
                return prepareRecoveredPrestateBreak(
                        recovered, entry, closure, memberIndex, decision.authority());
            }
            case DESCRIPTOR_DRIFT -> {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "schematic_child_descriptor_drift");
                return false;
            }
        }
        throw new IllegalStateException("unreachable prestate recovery disposition");
    }

    /** Returns the authenticated after-prefix length, or -1 for any ambiguous/mixed state. */
    private int prestateClosurePrefix(SchematicPrestateClearPlan.RemovalClosure closure) {
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        controller == null ? null : controller.getWorld(),
                        closure, this::loaded);
        if (proof == null) return -1;
        int prefix = 0;
        int worldPrefix = 0;
        boolean boundary = false;
        for (int index = 0; index < members.size(); index++) {
            SchematicPrestateClearPlan.RemovalMember member = members.get(index);
            SchematicPrestateClearPlan.Entry entry = member.entry();
            SchematicBuildCheckpoint.ClosureMemberIdentity identity =
                    prestateClosureMemberIdentity(closure, index);
            int settledCount = 0;
            SchematicBuildCheckpoint.UnitReceipt settled = null;
            for (SchematicBuildCheckpoint.UnitReceipt receipt : settledReceipts) {
                SchematicBuildCheckpoint.ClosureMemberIdentity receiptIdentity = receipt.closureMember();
                if (receiptIdentity != null
                        && receiptIdentity.closureId().equals(closure.closureId())) {
                    if (!receiptIdentity.closureDigest().equals(closure.digest())
                            || receiptIdentity.memberIndex() < 0
                            || receiptIdentity.memberIndex() >= members.size()
                            || !members.get(receiptIdentity.memberIndex()).memberId()
                            .equals(receiptIdentity.memberId())
                            || !receipt.target().equals(
                            members.get(receiptIdentity.memberIndex()).position())) {
                        return -1;
                    }
                }
                boolean matches = receiptIdentity != null
                        ? receiptIdentity.equals(identity)
                        : !closure.compound() && receipt.target().equals(entry.position());
                if (matches) {
                    settledCount++;
                    settled = receipt;
                }
            }
            if (settledCount > 1) return -1;
            if (settled != null && !prestateReceiptMatchesEntry(settled, entry)) return -1;
            SchematicBuildCheckpoint.PendingReceipt recovered = recoveredPending;
            if (recovered != null && recovered.closureMember() != null
                    && recovered.closureMember().closureId().equals(closure.closureId())) {
                SchematicBuildCheckpoint.ClosureMemberIdentity pendingIdentity = recovered.closureMember();
                if (!pendingIdentity.closureDigest().equals(closure.digest())
                        || pendingIdentity.memberIndex() < 0
                        || pendingIdentity.memberIndex() >= members.size()
                        || !members.get(pendingIdentity.memberIndex()).memberId()
                        .equals(pendingIdentity.memberId())
                        || !recovered.target().equals(
                        members.get(pendingIdentity.memberIndex()).position())) {
                    return -1;
                }
            }
            boolean pending = prestatePendingMatches(identity, entry, member, closure.compound());
            if (settled != null && pending) return -1;
            if (pending && boundary) return -1;
            boolean before = prestateEntryMatchesState(
                    entry, proof.statesAtPrefix(worldPrefix).get(index));
            boolean after = prestateEntryMatchesAfter(entry);
            if (after && settled != null && !boundary) {
                prefix++;
                worldPrefix = prefix;
                continue;
            }
            if ((before || after) && pending && !boundary) {
                boundary = true;
                if (after) worldPrefix = index + 1;
                continue;
            }
            if (before && settled == null && !boundary) {
                boundary = true;
                continue;
            }
            if (before && settled == null && boundary) continue;
            return -1;
        }
        return prefix;
    }

    /** Exact post-effect crash window authorized by the durable keyed child descriptor. */
    private boolean recoveredPrestateAfterStageAuthorized(
            SchematicPrestateClearPlan.RemovalClosure closure, int memberIndex) {
        if (!prestateClosureLoaded(closure) || !prestateReceiptsBelongToFrozenPlan()) return false;
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        controller.getWorld(), closure, this::loaded);
        return recoveredPrestateAfterStageAuthorized(
                dimensionId, closure, memberIndex, proof, this::prestateEntryMatchesState,
                settledReceipts, recoveredPending);
    }

    static boolean recoveredPrestateAfterStageAuthorized(
            String dimensionId,
            SchematicPrestateClearPlan.RemovalClosure closure,
            int memberIndex,
            VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof,
            java.util.function.BiPredicate<SchematicPrestateClearPlan.Entry, BlockState> liveMatches,
            List<SchematicBuildCheckpoint.UnitReceipt> settledReceipts,
            SchematicBuildCheckpoint.PendingReceipt recoveredPending) {
        if (dimensionId == null || closure == null || proof == null || liveMatches == null
                || settledReceipts == null) return false;
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        if (memberIndex < 0 || memberIndex >= members.size()) return false;
        List<BlockState> stage;
        try {
            stage = proof.statesAtPrefix(memberIndex + 1);
        } catch (RuntimeException invalid) {
            return false;
        }
        SchematicBuildCheckpoint.ClosureMemberIdentity activeIdentity =
                prestateClosureMemberIdentity(closure, memberIndex);
        SchematicPrestateClearPlan.RemovalMember activeMember = members.get(memberIndex);
        boolean activePending = false;
        if (recoveredPending != null) {
            SchematicBuildCheckpoint.ClosureMemberIdentity pendingIdentity =
                    recoveredPending.closureMember();
            boolean pendingIdentityMatches = pendingIdentity != null
                    ? pendingIdentity.equals(activeIdentity)
                    : !closure.compound()
                    && recoveredPending.target().equals(activeMember.position());
            activePending = pendingIdentityMatches
                    && recoveredPending.target().equals(activeMember.position())
                    && (recoveredPending.expectedBeforeFingerprint().isEmpty()
                    || recoveredPending.expectedBeforeFingerprint().equals(
                    prestateWorldDigest(dimensionId, activeMember.entry(), false)))
                    && recoveredPending.expectedAfterFingerprint().equals(
                    prestateWorldDigest(dimensionId, activeMember.entry(), true));
        }
        if (recoveredPending != null && !activePending) return false;
        for (int index = 0; index < members.size(); index++) {
            SchematicPrestateClearPlan.RemovalMember member = members.get(index);
            if (!liveMatches.test(member.entry(), stage.get(index))) return false;
            SchematicBuildCheckpoint.ClosureMemberIdentity identity =
                    prestateClosureMemberIdentity(closure, index);
            int receipts = 0;
            for (SchematicBuildCheckpoint.UnitReceipt receipt : settledReceipts) {
                SchematicBuildCheckpoint.ClosureMemberIdentity receiptIdentity = receipt.closureMember();
                if (receiptIdentity != null
                        && receiptIdentity.closureId().equals(closure.closureId())
                        && (!receiptIdentity.closureDigest().equals(closure.digest())
                        || receiptIdentity.memberIndex() < 0
                        || receiptIdentity.memberIndex() >= members.size()
                        || !members.get(receiptIdentity.memberIndex()).memberId()
                        .equals(receiptIdentity.memberId())
                        || !receipt.target().equals(
                        members.get(receiptIdentity.memberIndex()).position()))) return false;
                boolean matches = receiptIdentity != null
                        ? receiptIdentity.equals(identity)
                        : !closure.compound() && receipt.target().equals(member.position());
                if (!matches) continue;
                receipts++;
                if (!receipt.worldApplied() || receipt.itemUnits() != 0 || receipt.itemDebited()
                        || !receipt.beforeFingerprint().equals(
                        prestateWorldDigest(dimensionId, member.entry(), false))
                        || !receipt.afterFingerprint().equals(
                        prestateWorldDigest(dimensionId, member.entry(), true))) return false;
            }
            if (receipts > 1) return false;
            if (index < memberIndex && receipts != 1) return false;
            if (index == memberIndex && receipts == 1 && activePending) return false;
            if (index > memberIndex && receipts != 0) return false;
        }
        return true;
    }

    private boolean prestateReceiptMatchesEntry(
            SchematicBuildCheckpoint.UnitReceipt receipt,
            SchematicPrestateClearPlan.Entry entry) {
        return receipt.target().equals(entry.position())
                && receipt.worldApplied()
                && receipt.beforeFingerprint().equals(prestateWorldDigest(entry, false))
                && receipt.afterFingerprint().equals(prestateWorldDigest(entry, true));
    }

    private boolean prestatePendingMatches(
            SchematicBuildCheckpoint.ClosureMemberIdentity identity,
            SchematicPrestateClearPlan.Entry entry,
            SchematicPrestateClearPlan.RemovalMember member,
            boolean compound) {
        SchematicBuildCheckpoint.PendingReceipt pending = recoveredPending;
        if (pending == null) return false;
        SchematicBuildCheckpoint.ClosureMemberIdentity pendingIdentity = pending.closureMember();
        boolean identityMatches = pendingIdentity != null
                ? pendingIdentity.equals(identity)
                : !compound && pending.target().equals(entry.position());
        return identityMatches
                && pending.target().equals(entry.position())
                && (pending.expectedBeforeFingerprint().isEmpty()
                || pending.expectedBeforeFingerprint().equals(prestateWorldDigest(entry, false)))
                && pending.expectedAfterFingerprint().equals(prestateWorldDigest(entry, true));
    }

    static SchematicBuildCheckpoint.ClosureMemberIdentity prestateClosureMemberIdentity(
            SchematicPrestateClearPlan.RemovalClosure closure, int index) {
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        SchematicPrestateClearPlan.RemovalMember member = members.get(index);
        return new SchematicBuildCheckpoint.ClosureMemberIdentity(
                closure.closureId(), closure.digest(), member.memberId(), index, members.size());
    }

    record RemovalReceiptDraft(
            SchematicBuildCheckpoint.ClosureMemberIdentity identity,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint) {}

    record PrestateExecutionAuthority(
            SchematicBuildCheckpoint.ClosureMemberIdentity identity,
            BlockPos target,
            BlockState executionState,
            String descriptorBeforeFingerprint,
            String receiptBeforeFingerprint,
            String receiptAfterFingerprint) {}

    enum RecoveredPrestateAction {
        RECONSTRUCT_BEFORE,
        SETTLE_APPLIED,
        FOREIGN,
        DESCRIPTOR_DRIFT
    }

    record RecoveredPrestateDecision(
            RecoveredPrestateAction action,
            PrestateExecutionAuthority authority) {}

    /** Separates a closure member's physical prefix-stage authority from its frozen logical receipt. */
    static PrestateExecutionAuthority prestateExecutionAuthority(
            String dimensionId,
            SchematicPrestateClearPlan.RemovalClosure closure,
            int memberIndex,
            VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof) {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(closure, "prestate closure");
        Objects.requireNonNull(proof, "prestate proof");
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        if (memberIndex < 0 || memberIndex >= members.size()) {
            throw new IllegalArgumentException("prestate member index is out of bounds");
        }
        List<BlockState> beforeStage = proof.statesAtPrefix(memberIndex);
        List<BlockState> afterStage = proof.statesAtPrefix(memberIndex + 1);
        if (beforeStage.size() != members.size() || afterStage.size() != members.size()) {
            throw new IllegalArgumentException("prestate proof width does not match closure");
        }
        for (int index = 0; index < memberIndex; index++) {
            if (!beforeStage.get(index).equals(members.get(index).expectedAfterState())) {
                throw new IllegalArgumentException("prestate proof prefix is not settled");
            }
        }
        SchematicPrestateClearPlan.RemovalMember member = members.get(memberIndex);
        BlockState executionState = beforeStage.get(memberIndex);
        if (executionState.equals(member.expectedAfterState())
                || !afterStage.get(memberIndex).equals(member.expectedAfterState())) {
            throw new IllegalArgumentException("prestate proof has no exact active transition");
        }
        SchematicPrestateClearPlan.Entry entry = member.entry();
        return new PrestateExecutionAuthority(
                prestateClosureMemberIdentity(closure, memberIndex), member.position(), executionState,
                prestateExecutionWorldDigest(dimensionId, entry, executionState),
                prestateWorldDigest(dimensionId, entry, false),
                prestateWorldDigest(dimensionId, entry, true));
    }

    /** Shared keyed-restart decision used by production and executable acceptance fixtures. */
    static RecoveredPrestateDecision recoveredPrestateDecision(
            PrestateExecutionAuthority authority,
            String descriptorBeforeFingerprint,
            String descriptorAfterFingerprint,
            String liveFingerprint,
            boolean beforeStageAuthorized,
            boolean afterStageAuthorized) {
        Objects.requireNonNull(authority, "prestate execution authority");
        if (!authority.descriptorBeforeFingerprint().equals(descriptorBeforeFingerprint)
                || !authority.receiptAfterFingerprint().equals(descriptorAfterFingerprint)) {
            return new RecoveredPrestateDecision(
                    RecoveredPrestateAction.DESCRIPTOR_DRIFT, authority);
        }
        RecoveredWorldDisposition disposition = recoveredWorldDisposition(
                descriptorBeforeFingerprint, descriptorAfterFingerprint, liveFingerprint);
        RecoveredPrestateAction action = switch (disposition) {
            case BEFORE -> beforeStageAuthorized
                    ? RecoveredPrestateAction.RECONSTRUCT_BEFORE
                    : RecoveredPrestateAction.FOREIGN;
            case APPLIED -> afterStageAuthorized
                    ? RecoveredPrestateAction.SETTLE_APPLIED
                    : RecoveredPrestateAction.FOREIGN;
            case FOREIGN -> RecoveredPrestateAction.FOREIGN;
        };
        return new RecoveredPrestateDecision(action, authority);
    }

    static SchematicBuildCheckpoint.UnitReceipt composePrestateRemovalReceipt(
            int sequence,
            String dimensionId,
            SchematicPrestateClearPlan.RemovalClosure closure,
            int memberIndex) {
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        SchematicPrestateClearPlan.RemovalMember member = members.get(memberIndex);
        SchematicBuildCheckpoint.ClosureMemberIdentity identity =
                prestateClosureMemberIdentity(closure, memberIndex);
        return new SchematicBuildCheckpoint.UnitReceipt(
                sequence, SchematicBuildCheckpoint.prestateUnitId(identity, member.position()), member.position(),
                prestateWorldDigest(dimensionId, member.entry(), false),
                prestateWorldDigest(dimensionId, member.entry(), true),
                0, true, false, identity);
    }

    /** Idempotently appends exactly the missing frozen logical receipts and rejects any drift. */
    static List<SchematicBuildCheckpoint.UnitReceipt> reconcilePrestateReceipts(
            List<SchematicBuildCheckpoint.UnitReceipt> existing,
            List<RemovalReceiptDraft> expectedDrafts) {
        Objects.requireNonNull(existing, "existing prestate receipts");
        Objects.requireNonNull(expectedDrafts, "expected prestate receipts");
        if (expectedDrafts.isEmpty()) {
            throw new IllegalArgumentException("expected prestate receipts are empty");
        }
        ArrayList<SchematicBuildCheckpoint.UnitReceipt> result = new ArrayList<>(existing);
        HashSet<SchematicBuildCheckpoint.ClosureMemberIdentity> expectedIdentities = new HashSet<>();
        ArrayList<RemovalReceiptDraft> missing = new ArrayList<>();
        for (RemovalReceiptDraft draft : expectedDrafts) {
            Objects.requireNonNull(draft, "expected prestate receipt");
            if (!expectedIdentities.add(draft.identity())) {
                throw new IllegalArgumentException("duplicate expected prestate receipt identity");
            }
            int matches = 0;
            for (SchematicBuildCheckpoint.UnitReceipt receipt : existing) {
                if (!draft.identity().equals(receipt.closureMember())) continue;
                matches++;
                if (!receipt.target().equals(draft.target()) || !receipt.worldApplied()
                        || receipt.itemUnits() != 0 || receipt.itemDebited()
                        || !receipt.beforeFingerprint().equals(draft.beforeFingerprint())
                        || !receipt.afterFingerprint().equals(draft.afterFingerprint())) {
                    throw new IllegalArgumentException("persisted prestate receipt drift");
                }
            }
            if (matches > 1) {
                throw new IllegalArgumentException("duplicate persisted prestate receipt");
            }
            if (matches == 0) missing.add(draft);
        }
        if (missing.isEmpty()) return List.copyOf(result);
        int nextSequence = existing.stream()
                .mapToInt(SchematicBuildCheckpoint.UnitReceipt::sequence).max().orElse(-1) + 1;
        if (nextSequence > SchematicBuildCheckpoint.MAX_RECEIPTS - missing.size()) {
            throw new IllegalStateException("prestate receipt sequence exhausted");
        }
        for (RemovalReceiptDraft draft : missing) {
            result.add(new SchematicBuildCheckpoint.UnitReceipt(
                    nextSequence++,
                    SchematicBuildCheckpoint.prestateUnitId(draft.identity(), draft.target()),
                    draft.target(),
                    draft.beforeFingerprint(), draft.afterFingerprint(),
                    0, true, false, draft.identity()));
        }
        return List.copyOf(result);
    }

    /** Pure production composition shared by live execution and native-physics GameTests. */
    static List<RemovalReceiptDraft> composeNativeDoublePlantReceipts(
            SchematicPrestateClearPlan.RemovalClosure closure,
            SchematicBuildCheckpoint.ClosureMemberIdentity activeIdentity,
            String activeBeforeFingerprint,
            String activeAfterFingerprint,
            String dimensionId,
            Predicate<SchematicPrestateClearPlan.Entry> afterExact) {
        Objects.requireNonNull(closure, "closure");
        Objects.requireNonNull(activeIdentity, "activeIdentity");
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(afterExact, "afterExact");
        if (closure.family() != SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT
                || !closure.closureId().equals(activeIdentity.closureId())
                || !closure.digest().equals(activeIdentity.closureDigest())
                || activeIdentity.memberIndex() < 0
                || activeIdentity.memberIndex() >= closure.orderedMembers().size()) {
            return List.of();
        }
        SchematicPrestateClearPlan.RemovalMember active =
                closure.orderedMembers().get(activeIdentity.memberIndex());
        if (!active.memberId().equals(activeIdentity.memberId())
                || !activeBeforeFingerprint.equals(
                prestateWorldDigest(dimensionId, active.entry(), false))
                || !activeAfterFingerprint.equals(
                prestateWorldDigest(dimensionId, active.entry(), true))) return List.of();
        ArrayList<RemovalReceiptDraft> drafts = new ArrayList<>(closure.orderedMembers().size());
        for (int index = 0; index < closure.orderedMembers().size(); index++) {
            SchematicPrestateClearPlan.RemovalMember member = closure.orderedMembers().get(index);
            if (!afterExact.test(member.entry())) return List.of();
            drafts.add(new RemovalReceiptDraft(
                    prestateClosureMemberIdentity(closure, index), member.position(),
                    prestateWorldDigest(dimensionId, member.entry(), false),
                    prestateWorldDigest(dimensionId, member.entry(), true)));
        }
        return List.copyOf(drafts);
    }

    private SchematicBuildCheckpoint.ClosureMemberIdentity prestateClosureMemberIdentity(
            SchematicPrestateClearPlan.Entry entry) {
        for (SchematicPrestateClearPlan.RemovalClosure closure : prestateClearPlan.closures()) {
            List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
            for (int index = 0; index < members.size(); index++) {
                if (members.get(index).position().equals(entry.position())) {
                    return prestateClosureMemberIdentity(closure, index);
                }
            }
        }
        return null;
    }

    private boolean prestateEntryMatchesAfter(SchematicPrestateClearPlan.Entry entry) {
        if (controller == null || controller.getWorld() == null || !loaded(entry.position())) return false;
        if (!controller.getWorld().getBlockState(entry.position()).equals(entry.expectedAfterState())) return false;
        return controller.getWorld().getBlockEntity(entry.position()) == null;
    }

    private boolean prestateEntryMatchesState(
            SchematicPrestateClearPlan.Entry entry,
            BlockState expectedLiveState) {
        if (controller == null || controller.getWorld() == null || expectedLiveState == null
                || !loaded(entry.position())
                || !controller.getWorld().getBlockState(entry.position()).equals(expectedLiveState)) {
            return false;
        }
        if (expectedLiveState.equals(entry.expectedAfterState())) {
            return controller.getWorld().getBlockEntity(entry.position()) == null;
        }
        if (!expectedLiveState.equals(entry.expectedState()) && entry.hasBlockEntityContent()) return false;
        BlockEntity blockEntity = controller.getWorld().getBlockEntity(entry.position());
        if (!entry.hasBlockEntityContent()) return blockEntity == null;
        return blockEntity != null && entry.blockEntityContentSha256().equals(
                SchematicBuildSiteSelector.blockEntityContentSha256(blockEntity));
    }

    private boolean prestateClosureAuthorized(
            SchematicPrestateClearPlan.RemovalClosure closure, int prefix) {
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        if (prefix < 0 || prefix >= members.size() || !prestateClosureLoaded(closure)) return false;
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        controller.getWorld(), closure, this::loaded);
        if (proof == null) return false;
        List<BlockState> stage = proof.statesAtPrefix(prefix);
        for (int index = 0; index < members.size(); index++) {
            SchematicPrestateClearPlan.RemovalMember member = members.get(index);
            if (protectedByOther(member.position()) || !leaseAllowsMutation(member.position())) return false;
            if (!prestateEntryMatchesState(member.entry(), stage.get(index))) return false;
        }
        SchematicPrestateClearPlan.Entry active = members.get(prefix).entry();
        BlockState activeState = stage.get(prefix);
        if (activeState.equals(active.expectedAfterState())) return false;
        try {
            if (!closure.compound()) {
                if (!VanillaPlacementRecipeResolver.removalNeighborStatesUnchanged(
                        controller.getWorld(), active.position(), this::loaded)) return false;
                if (!VanillaPlacementRecipeResolver.liveMutationClosureSafe(
                        controller.getWorld(), active.position(), activeState, this::loaded)) {
                    return false;
                }
                List<BlockPos> mutation = VanillaPlacementRecipeResolver.liveMutationFootprint(
                        controller.getWorld(), active.position(), activeState, this::loaded);
                return mutation.size() == 1 && mutation.get(0).equals(active.position());
            }
            for (int index = prefix; index < members.size(); index++) {
                SchematicPrestateClearPlan.RemovalMember member = members.get(index);
                BlockState executionState = stage.get(index);
                if (executionState.equals(member.expectedAfterState())) continue;
                List<BlockPos> mutation = VanillaPlacementRecipeResolver.liveMutationFootprint(
                        controller.getWorld(), member.position(), executionState, this::loaded);
                if (mutation.isEmpty() || !mutation.contains(member.position())
                        || !closure.footprint().containsAll(mutation)) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean startPrestateClear() {
        if (mode != OperationMode.NEW_BUILD || prestateClearPlan.isEmpty()) {
            phase = Phase.RECONCILE;
            return false;
        }
        SchematicPrestateClearPlan.Entry entry = firstPendingPrestateEntry();
        if (terminal) return false;
        if (entry == null) {
            for (SchematicPrestateClearPlan.Entry candidate : prestateClearPlan.entries()) {
                if (!loaded(candidate.position())) return false;
            }
            phase = Phase.RECONCILE;
            return false;
        }
        SchematicPrestateClearPlan.RemovalClosure activeClosure = prestateClosureFor(entry);
        int activeClosureIndex = activeClosure == null ? -1 : prestateClosurePrefix(activeClosure);
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof activeProof =
                activeClosure == null ? null
                        : VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        controller.getWorld(), activeClosure, this::loaded);
        if (activeClosure == null || activeClosureIndex < 0
                || activeClosureIndex >= activeClosure.orderedMembers().size()
                || activeProof == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "prestate_closure_identity_missing");
            return false;
        }
        BlockState executionState = activeProof.statesAtPrefix(activeClosureIndex)
                .get(activeClosureIndex);
        if (!prestateEntryMatchesState(entry, executionState)) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "prestate_drift");
            return false;
        }
        if (!prestateMutationAuthorized(entry)) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "protected_target");
            return false;
        }
        FarmBreakToolRequirement requirement = entry.toolRequirement();
        if (requirement.requiresTool()
                && FarmRepairToolPlan.bestSlot(controller.getInventory(), requirement, 1) < 0) {
            Item tool = prestateFallbackItem(requirement);
            ResourceKey toolKey;
            long targetUnits;
            ResourceTask gather;
            try {
                if (tool == null) throw new IllegalStateException("missing standard tool fallback");
                toolKey = new MinecraftResourceKeyAdapter().key(new ItemStack(tool));
                long exactUnits = countExactInventory(toolKey);
                targetUnits = Math.addExact(exactUnits, 1L);
                if (targetUnits > Integer.MAX_VALUE) {
                    throw new ArithmeticException("prestate tool target overflow");
                }
                int targetCount = exactAcquisitionTarget(countInventory(tool),
                        exactAcquisitionDeficit(targetUnits, exactUnits));
                gather = TaskCatalogue.getItemTask(tool, targetCount);
                if (gather == null) throw new IllegalStateException("tool catalogue unavailable");
            } catch (RuntimeException unavailable) {
                finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT,
                        "repair_tool_unavailable");
                return false;
            }
            activePrestateEntry = null;
            activeCell = null;
            activeMaterialLine = null;
            activePrestateToolKey = toolKey;
            activePrestateToolTargetUnits = targetUnits;
            activeChildKind = ChildKind.PRESTATE_TOOL;
            beginStep("prestate_tool_" + requirement.kind().name().toLowerCase(java.util.Locale.ROOT)
                    + "_" + encodePosition(entry.position()).replace(':', '_'));
            activeChild = gather;
            return true;
        }
        activePrestateToolKey = null;
        activePrestateToolTargetUnits = 0L;
        activePrestateEntry = entry;
        activeCell = null;
        activeMaterialLine = null;
        activeChildKind = ChildKind.BREAK_PRESTATE;
        beginStep("prestate_clear_" + encodePosition(entry.position()).replace(':', '_'));
        activeChild = new BreakSchematicBlockTask(entry.position(), executionState, Direction.UP,
                operationId, state -> state.equals(executionState), interactionPolicy(), faults,
                activeAttemptId, entry.toolRequirement(),
                () -> prestateMutationAuthorized(entry),
                "prestate_drift", prestateWorldDigest(entry, false),
                prestateWorldDigest(entry, true),
                activeClosure.compound() ? activeClosure : null,
                activeClosure.compound() ? activeClosureIndex : -1);
        return true;
    }

    private boolean prestateEntryMatchesLive(SchematicPrestateClearPlan.Entry entry) {
        if (controller == null || controller.getWorld() == null || !loaded(entry.position())) {
            return false;
        }
        BlockState live = controller.getWorld().getBlockState(entry.position());
        if (live.isAir() || !live.equals(entry.expectedState())) return false;
        BlockEntity blockEntity = controller.getWorld().getBlockEntity(entry.position());
        return prestateBlockEntityContentMatches(entry.blockEntityContentSha256(),
                blockEntity == null ? null
                        : () -> SchematicBuildSiteSelector.blockEntityContentSha256(blockEntity));
    }

    /** Serialization failure is frozen-prestate drift, never an exception out of the task tick. */
    static boolean prestateBlockEntityContentMatches(
            String expectedSha256, Supplier<String> liveSha256) {
        Objects.requireNonNull(expectedSha256, "expected block-entity content hash");
        if (liveSha256 == null) return expectedSha256.isEmpty();
        if (expectedSha256.isEmpty()) return false;
        try {
            return expectedSha256.equals(liveSha256.get());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean prestateMutationAuthorized(SchematicPrestateClearPlan.Entry entry) {
        SchematicPrestateClearPlan.RemovalClosure closure = prestateClosureFor(entry);
        if (closure == null) return false;
        int prefix = prestateClosurePrefix(closure);
        if (prefix < 0) return false;
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        return prefix < members.size()
                && members.get(prefix).position().equals(entry.position())
                && prestateClosureAuthorized(closure, prefix);
    }

    private SchematicPrestateClearPlan.RemovalClosure prestateClosureFor(
            SchematicPrestateClearPlan.Entry entry) {
        for (SchematicPrestateClearPlan.RemovalClosure closure : prestateClearPlan.closures()) {
            for (SchematicPrestateClearPlan.RemovalMember member : closure.orderedMembers()) {
                if (member.position().equals(entry.position())) return closure;
            }
        }
        return null;
    }

    private static int prestateClosureMemberIndex(
            SchematicPrestateClearPlan.RemovalClosure closure, BlockPos target) {
        if (closure == null || target == null) return -1;
        List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
        for (int index = 0; index < members.size(); index++) {
            if (members.get(index).position().equals(target)) return index;
        }
        return -1;
    }

    private SchematicPrestateClearPlan.RemovalClosure prestateClosureFor(
            SchematicBuildCheckpoint.ClosureMemberIdentity identity) {
        if (identity == null) return null;
        for (SchematicPrestateClearPlan.RemovalClosure closure : prestateClearPlan.closures()) {
            if (closure.closureId().equals(identity.closureId())
                    && closure.digest().equals(identity.closureDigest())) return closure;
        }
        return null;
    }

    /** Atomically validates and receipts every member changed by one native double-plant break. */
    private boolean settleDoublePlantClosure(
            SchematicPrestateClearPlan.RemovalClosure closure,
            SchematicBuildCheckpoint.ClosureMemberIdentity activeIdentity,
            String activeBeforeFingerprint,
            String activeAfterFingerprint) {
        if (closure == null || activeIdentity == null) return false;
        List<RemovalReceiptDraft> drafts = composeNativeDoublePlantReceipts(
                closure, activeIdentity, activeBeforeFingerprint, activeAfterFingerprint,
                dimensionId, this::prestateEntryMatchesAfter);
        if (drafts.size() != closure.orderedMembers().size()) return false;
        try {
            List<SchematicBuildCheckpoint.UnitReceipt> reconciled =
                    reconcilePrestateReceipts(settledReceipts, drafts);
            settledReceipts.clear();
            settledReceipts.addAll(reconciled);
            return true;
        } catch (RuntimeException driftOrOverflow) {
            return false;
        }
    }

    private boolean settleSinglePrestateReceipt(
            SchematicPrestateClearPlan.RemovalClosure closure,
            SchematicBuildCheckpoint.ClosureMemberIdentity identity,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint,
            boolean worldApplied) {
        if (closure == null || identity == null || target == null || !worldApplied
                || identity.memberIndex() < 0
                || identity.memberIndex() >= closure.orderedMembers().size()
                || !prestateClosureMemberIdentity(closure, identity.memberIndex()).equals(identity)) {
            return false;
        }
        SchematicBuildCheckpoint.UnitReceipt expected = composePrestateRemovalReceipt(
                0, dimensionId, closure, identity.memberIndex());
        if (!expected.target().equals(target)
                || !expected.beforeFingerprint().equals(beforeFingerprint)
                || !expected.afterFingerprint().equals(afterFingerprint)) return false;
        try {
            List<SchematicBuildCheckpoint.UnitReceipt> reconciled = reconcilePrestateReceipts(
                    settledReceipts, List.of(new RemovalReceiptDraft(
                            identity, expected.target(), expected.beforeFingerprint(),
                            expected.afterFingerprint())));
            settledReceipts.clear();
            settledReceipts.addAll(reconciled);
            return true;
        } catch (RuntimeException driftOrOverflow) {
            return false;
        }
    }

    private boolean settleRecoveredAppliedPrestateReceipt() {
        if (activePrestateEntry == null) return false;
        SchematicPrestateClearPlan.RemovalClosure closure =
                prestateClosureFor(activePrestateEntry);
        int memberIndex = prestateClosureMemberIndex(closure, activePrestateEntry.position());
        if (closure == null || memberIndex < 0) return false;
        SchematicBuildCheckpoint.ClosureMemberIdentity identity =
                prestateClosureMemberIdentity(closure, memberIndex);
        String before = prestateWorldDigest(activePrestateEntry, false);
        String after = prestateWorldDigest(activePrestateEntry, true);
        return closure.family() == SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT
                ? settleDoublePlantClosure(closure, identity, before, after)
                : settleSinglePrestateReceipt(
                closure, identity, activePrestateEntry.position(), before, after, true);
    }

    private Item prestateToolForResource(ResourceKey resource) {
        if (resource == null) return null;
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        if (mode == OperationMode.NEW_BUILD && frozenSiteAuthority != null && SchematicBuildSiteSelector.uninspectedBuild(
                frozenSiteAuthority.selection())) {
            Item tool = keys.item(resource).orElse(null);
            return tool != null && keys.key(new ItemStack(tool)).equals(resource) ? tool : null;
        }
        for (SchematicPrestateClearPlan.Entry entry : prestateClearPlan.entries()) {
            Item candidate = prestateFallbackItem(entry.toolRequirement());
            if (candidate != null && resource.equals(keys.key(new ItemStack(candidate)))) {
                return candidate;
            }
        }
        return null;
    }

    private static Item prestateFallbackItem(FarmBreakToolRequirement requirement) {
        if (requirement == null || !requirement.isStandard()) return null;
        FarmRepairToolPlan plan = FarmRepairToolPlan.fromRequirements(List.of(requirement));
        return plan.standardRequirements().isEmpty()
                ? null : plan.standardRequirements().get(0).craftFallbackItem();
    }

    /** Current authored cell, air constraint, or secondary footprint; never a relocated target. */
    private PlannedCell constructionCellAt(BlockPos target) {
        PlannedCell cell = cells.stream().filter(value -> value.target().equals(target)).findFirst().orElse(null);
        if (cell != null) return cell;
        String kind = requiredAir.contains(target) ? "required_air"
                : actionClearance.contains(target) ? "action_clearance" : null;
        if (kind == null && cells.stream().anyMatch(value ->
                VanillaPlacementRecipeResolver.footprint(value.target(), value.desired()).contains(target))) {
            kind = "construction_clearance";
        }
        if (kind == null) return null;
        return new PlannedCell(new CellSpec(BlockPos.ZERO, Blocks.AIR.defaultBlockState(), kind, null),
                target, Blocks.AIR.defaultBlockState());
    }

    private void startConstructionClear(SchematicRepairPlan.Unit unit) {
        PlannedCell cell = constructionCellAt(unit.target());
        if (cell == null || protectedByOther(unit.target())) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "protected_target");
            return;
        }
        if (!declareLeaseMutation(unit.target()) || !leaseAllowsMutation(unit.target())) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, leaseFailureReason);
            return;
        }
        if (BreakSchematicBlockTask.removalAfterState(unit.observed(), true).equals(unit.observed())) {
            // A water-to-water native removal cannot prove an effect or earn a receipt.
            finish(SchematicBuildOutcome.Status.PARTIAL, "break_target_rejected");
            return;
        }
        FarmBreakToolRequirement requirement = FarmBreakToolRequirement.resolve(unit.observed());
        if (startConstructionTool(requirement, unit.target())) return;
        if (terminal) return;
        activeCell = cell;
        activeMaterialLine = null;
        activeChildKind = ChildKind.BREAK_OWNED;
        beginStep("break_" + cell.unitId());
        activeChild = constructionBreak(cell, unit.observed(), requirement, activeAttemptId);
    }

    private BreakSchematicBlockTask constructionBreak(
            PlannedCell cell, BlockState expected, FarmBreakToolRequirement requirement, UUID attempt) {
        String contentHash = SchematicBuildSiteSelector.blockEntityContentSha256(
                controller.getWorld().getBlockEntity(cell.target()));
        return new BreakSchematicBlockTask(cell.target(), expected, Direction.UP, operationId,
                live -> live.equals(expected) && leaseAllowsMutation(cell.target()),
                interactionPolicy(), faults, attempt, requirement,
                () -> !protectedByOther(cell.target()) && leaseAllowsMutation(cell.target())
                        && contentHash.equals(SchematicBuildSiteSelector.blockEntityContentSha256(
                        controller.getWorld().getBlockEntity(cell.target()))),
                "prestate_drift", stateFingerprint(expected),
                stateFingerprint(BreakSchematicBlockTask.removalAfterState(expected, true)));
    }

    private boolean startConstructionTool(FarmBreakToolRequirement requirement, BlockPos target) {
        if (!requirement.requiresTool()
                || FarmRepairToolPlan.bestSlot(controller.getInventory(), requirement, 1) >= 0) return false;
        try {
            Item tool = prestateFallbackItem(requirement);
            if (tool == null) throw new IllegalStateException("missing standard tool fallback");
            ResourceKey toolKey = new MinecraftResourceKeyAdapter().key(new ItemStack(tool));
            long exactUnits = countExactInventory(toolKey);
            long targetUnits = Math.addExact(exactUnits, 1L);
            if (targetUnits > Integer.MAX_VALUE) throw new ArithmeticException("tool target overflow");
            ResourceTask gather = TaskCatalogue.getItemTask(tool, exactAcquisitionTarget(countInventory(tool),
                    exactAcquisitionDeficit(targetUnits, exactUnits)));
            if (gather == null) throw new IllegalStateException("tool catalogue unavailable");
            activePrestateEntry = null;
            activeCell = null;
            activeMaterialLine = null;
            activePrestateToolKey = toolKey;
            activePrestateToolTargetUnits = targetUnits;
            activeChildKind = ChildKind.PRESTATE_TOOL;
            beginStep("prestate_tool_" + requirement.kind().name().toLowerCase(java.util.Locale.ROOT)
                    + "_" + encodePosition(target).replace(':', '_'));
            activeChild = gather;
            return true;
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT, "repair_tool_unavailable");
            return true;
        }
    }

    private void startNextUnit() {
        if (repairPlan == null) return;
        SchematicRepairPlan.Unit unit = nextActionUnit();
        if (unit == null) {
            if (repairPlan != null && repairPlan.units().stream().anyMatch(candidate ->
                    candidate.classification() == SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT
                            && VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                            candidate.desiredState(), candidate.observed()))) {
                if (repairPass++ >= MAX_REPAIR_PASSES) {
                    finish(SchematicBuildOutcome.Status.UNSUPPORTED, "neighbor_state_unresolved");
                } else {
                    phase = Phase.RECONCILE;
                }
                return;
            }
            phase = Phase.VERIFY;
            return;
        }
        PlannedCell cell = cells.stream().filter(value -> value.unitId().equals(unit.unitId())).findFirst().orElse(null);
        if (unit.classification() == SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE) {
            startConstructionClear(unit);
            return;
        }
        if (cell == null) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "unit_identity_missing");
            return;
        }
        if (!ensureManualRepairStarted()) return;
        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        VanillaPlacementRecipeResolver.Resolution resolution = resolver.resolve(cell.desired());
        if (!resolution.supported()) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, resolution.reasonToken());
            return;
        }
        if (!resolution.recipe().recipeId().equals(cell.source().recipeId())) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, "recipe_identity_mismatch");
            return;
        }

        SchematicScaffoldFeasibility.ActionPlan frozenAction = frozenActionPlans.get(cell.target());
        FrozenPlacement frozen = mode == OperationMode.NEW_BUILD
                ? constructionPlacement(resolver, cell, unit.observed())
                : frozenAction == null ? null
                : frozenPlacement(resolver, frozenAction, cell.desired(), unit.observed());
        boolean progressPlacement = frozen != null && !frozen.execution().complete();
        if ((!frozenActionPlans.isEmpty() || mode == OperationMode.NEW_BUILD)
                && unit.classification() == SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT
                && !progressPlacement) {
            activeCell = cell;
            activeMaterialLine = null;
            activeChildKind = ChildKind.BREAK_OWNED;
            beginStep("break_" + cell.unitId());
            activeChild = new BreakSchematicBlockTask(cell.target(), unit.observed(), Direction.UP,
                    operationId, state -> receiptOwned(cell.target()) && state.equals(unit.observed()),
                    interactionPolicy(), faults, activeAttemptId);
            return;
        }
        if (!frozenActionPlans.isEmpty() || mode == OperationMode.NEW_BUILD) {
            if ((mode != OperationMode.NEW_BUILD
                    && (frozenAction == null || !frozenAction.desired().equals(cell.desired()))) || frozen == null
                    || frozen.execution().complete()
                    || !frozen.execution().expectedBefore().equals(unit.observed())) {
                finish(SchematicBuildOutcome.Status.UNSUPPORTED, "frozen_action_execution_drift");
                return;
            }
            ItemStack nextInput = frozen.execution().nextInput();
            int debitUnits = frozen.execution().remainingInputUnits() == 0 ? 0 : nextInput.getCount();
            if (debitUnits > 0 && !ensureMaterialForPlacement(nextInput)) return;
            VanillaPlacementRecipeResolver.InteractionPlan placementPlan = frozen.interaction();
            if (frozenAction != null && startRequiredFrozenSupport(frozenAction, placementPlan)) return;
            Item inputItem = nextInput.isEmpty() ? resolution.recipe().item() : nextInput.getItem();
            int childUnits = Math.max(1, nextInput.isEmpty() ? 1 : nextInput.getCount());
            activeCell = cell;
            activeMaterialLine = debitUnits == 0 ? null : materialLine(nextInput);
            activeChildKind = ChildKind.PLACE;
            beginStep("place_" + cell.unitId());
            BlockEntityPayloadBridge.Payload payload = frozen.execution().expectedAfter().equals(cell.desired())
                    ? cell.source().payload() : null;
            activeChild = new PlaceSchematicUnitTask(cell.target(), placementPlan.clickedPos(),
                    placementPlan.face(), frozen.execution().expectedAfter(), inputItem, childUnits,
                    operationId, interactionPolicy(), faults, payload, policy.payloadRuntime(),
                    activeAttemptId, placementPlan,
                    mode == OperationMode.NEW_BUILD ? frozen.execution().expectedBefore() : null);
            return;
        }

        boolean legacyProgressPlacement = unit.classification()
                == SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT
                && resolver.nextActionState(cell.desired(), unit.observed()).isPresent();
        if (unit.classification() == SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT
                && !legacyProgressPlacement) {
            activeCell = cell;
            activeMaterialLine = null;
            activeChildKind = ChildKind.BREAK_OWNED;
            beginStep("break_" + cell.unitId());
            activeChild = new BreakSchematicBlockTask(cell.target(), unit.observed(), Direction.UP,
                    operationId, state -> receiptOwned(cell.target()) && state.equals(unit.observed()),
                    interactionPolicy(), faults, activeAttemptId);
            return;
        }
        BlockState placementState = resolver.nextActionState(cell.desired(), unit.observed())
                .orElse(cell.desired());
        if (resolution.recipe().family() == VanillaPlacementRecipeResolver.Family.CHEST_PAIR
                && unit.observed().isAir() && hasChestNeighbor(cell)) {
            placementState = cell.desired();
        }
        if (waitForPlacementObstruction(cell.target(), placementState)) return;
        if (!ensureMaterialForPlacement(new ItemStack(resolution.recipe().item()))) {
            return;
        }
        Optional<VanillaPlacementRecipeResolver.InteractionPlan> plan = resolver.plan(
                controller.getWorld(), controller.getEntity(), new ItemStack(resolution.recipe().item(), 1),
                cell.target(), placementState, unit.observed());
        if (plan.isEmpty()) {
            VanillaPlacementRecipeResolver.SupportHint scaffoldHint = null;
            boolean hasSafeSupport = false;
            for (VanillaPlacementRecipeResolver.SupportHint hint
                    : VanillaPlacementRecipeResolver.supportHints(cell.target(), placementState)) {
                if (!loaded(hint.clickedPos())) continue;
                if (controller.getWorld().getBlockState(hint.clickedPos())
                        .isFaceSturdy(controller.getWorld(), hint.clickedPos(), hint.face())) {
                    hasSafeSupport = true;
                    break;
                }
                if (scaffoldHint == null) scaffoldHint = hint;
            }
            if (!hasSafeSupport && scaffoldHint != null) {
                BlockPos support = scaffoldHint.clickedPos();
                if (!policy.allowDirtScaffold() || !plannedScaffoldSupports.contains(support)
                        || !canScaffoldAt(support)) {
                    finish(SchematicBuildOutcome.Status.UNSAFE, "no_safe_stance_or_support");
                    return;
                }
                if (!declareLeaseMutation(support)) {
                    finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, leaseFailureReason);
                    return;
                }
                if (!ensureMaterialForPlacement(new ItemStack(Items.DIRT))) return;
                activeCell = null;
                activeMaterialLine = materialLine(new ItemStack(Items.DIRT));
                activeChildKind = ChildKind.SCAFFOLD;
                beginStep("scaffold_" + encodePosition(support));
                activeChild = new PlaceSchematicUnitTask(support, support.below(), Direction.UP,
                        Blocks.DIRT.defaultBlockState(), Items.DIRT, 1, operationId,
                        interactionPolicy(), faults, null, policy.payloadRuntime(), activeAttemptId);
                return;
            }
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, "placement_preview_mismatch");
            return;
        }
        activeCell = cell;
        activeMaterialLine = materialLine(new ItemStack(resolution.recipe().item()));
        activeChildKind = ChildKind.PLACE;
        beginStep("place_" + cell.unitId());
        VanillaPlacementRecipeResolver.InteractionPlan placementPlan = plan.get();
        activeChild = new PlaceSchematicUnitTask(cell.target(), placementPlan.clickedPos(),
                placementPlan.face(), placementState,
                resolution.recipe().item(), 1, operationId,
                interactionPolicy(), faults, cell.source().payload(), policy.payloadRuntime(), activeAttemptId,
                placementPlan);
    }

    /**
     * A chest pair is one logical two-cell action.  Once the first half is a settled SINGLE, its
     * occupied cell must never be retried as a LEFT/RIGHT placement; the missing mate is the only
     * executable next unit and consumes exactly one additional item.
     */
    private SchematicRepairPlan.Unit nextActionUnit() {
        for (SchematicRepairPlan.Unit candidate : repairPlan.actionableUnits()) {
            if (candidate.classification() == SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE) {
                return candidate;
            }
        }
        for (SchematicRepairPlan.Unit candidate : repairPlan.actionableUnits()) {
            if (candidate.classification() != SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT) {
                continue;
            }
            if (VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                    candidate.desiredState(), candidate.observed())) {
                // Neighbor updates, not a second useOn at an occupied host, settle this
                // predecessor. Keep missing neighbors ahead of the final verification pass.
                continue;
            }
            if (chestMateMissing(candidate) == null) return candidate;
        }
        return repairPlan.actionableUnits().stream()
                .filter(value -> value.classification() == SchematicRepairPlan.Classification.REPAIRABLE_MISSING)
                .filter(value -> chestMateMissing(value) == null)
                .findFirst().orElse(null);
    }

    private SchematicRepairPlan.Unit chestMateMissing(SchematicRepairPlan.Unit unit) {
        if (unit == null || unit.observed().getBlock() != unit.desiredState().getBlock()
                || !(unit.desiredState().getBlock() instanceof ChestBlock)
                || !unit.desiredState().hasProperty(ChestBlock.TYPE)
                || !unit.observed().hasProperty(ChestBlock.TYPE)
                || unit.observed().getValue(ChestBlock.TYPE) != ChestType.SINGLE
                || unit.desiredState().getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return null;
        }
        BlockPos matePosition = unit.target().relative(
                ChestBlock.getConnectedDirection(unit.desiredState()));
        return repairPlan.units().stream()
                .filter(candidate -> candidate.target().equals(matePosition))
                .filter(candidate -> candidate.classification()
                        == SchematicRepairPlan.Classification.REPAIRABLE_MISSING)
                .filter(candidate -> candidate.desiredState().getBlock() == unit.desiredState().getBlock())
                .findFirst().orElse(null);
    }

    private boolean ensureMaterialForPlacement(Item item, int units) {
        return ensureMaterialForPlacement(new ItemStack(item, units));
    }

    private boolean ensureMaterialForPlacement(ItemStack exactInput) {
        if (policy.freeBuilding()) return true;
        if (exactInput == null || exactInput.isEmpty()) return false;
        Item item = exactInput.getItem();
        int units = exactInput.getCount();
        MaterialLine line = materialLine(exactInput);
        return ensureMaterialForPlacement(line, item, units);
    }

    private boolean ensureMaterialForPlacement(MaterialLine line, Item item, int units) {
        materialReadPending = false;
        int available = line == null ? 0 : availableMaterialUnits(line);
        if (!materialReadyForPlacement(item, units, available, materialReadPending,
                "carried_stock_disappeared")) return false;
        reserveLiveMaterials(line);
        available = availableMaterialUnits(line);
        return materialReadyForPlacement(item, units, available, materialReadPending,
                "material_reservation_unavailable");
    }

    /** A pending authority read owns no deficit and leaves the caller's phase/budget untouched. */
    boolean materialReadyForPlacement(
            Item item, int units, int available, boolean readPending, String deficitReason) {
        if (readPending) return false;
        if (available < units) {
            recordDeficit(item, Math.max(1, units - available), deficitReason);
            noProgressRepeats++;
            phase = Phase.DEFICIT;
            return false;
        }
        return true;
    }

    private MaterialLine materialLine(Item item) {
        MaterialLine simple = materialLine(new ItemStack(item));
        if (simple != null) return simple;
        List<MaterialLine> sameItem = shoppingList.stream().filter(line -> line.item == item).toList();
        return sameItem.size() == 1 ? sameItem.get(0) : null;
    }

    private MaterialLine materialLine(ItemStack exactInput) {
        if (exactInput == null || exactInput.isEmpty()) return null;
        try {
            ResourceKey exact = new MinecraftResourceKeyAdapter().key(exactInput);
            return shoppingList.stream().filter(line -> line.exactKey.equals(exact)).findFirst().orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean canScaffoldAt(BlockPos position) {
        if (requiredAir.contains(position) || actionClearance.contains(position)
                || cells.stream().anyMatch(cell -> cell.target().equals(position))) return false;
        return !protectedByOther(position);
    }

    /** Verifies or advances one frozen bottom-up support path. */
    private boolean startRequiredFrozenSupport(
            SchematicScaffoldFeasibility.ActionPlan action,
            VanillaPlacementRecipeResolver.InteractionPlan placement) {
        if (!scaffoldReceiptsBelongToFrozenPlan()) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "scaffold_receipt_identity_drift");
            return true;
        }
        List<SchematicScaffoldFeasibility.SupportPathStep> path = action.supportPath();
        if (!action.requiresPlacement() || path.isEmpty()) {
            finish(SchematicBuildOutcome.Status.UNSUPPORTED, "frozen_support_path_missing");
            return true;
        }
        for (int index = 0; index < path.size(); index++) {
            SchematicScaffoldFeasibility.SupportPathStep step = path.get(index);
            if (!loaded(step.position())) {
                reason = "chunk_unloaded";
                return true;
            }
            switch (step.lifetime()) {
                case MUST_REMAIN -> {
                    if (!supportStepMatchesLive(step)) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                "frozen_support_drift");
                        return true;
                    }
                }
                case FINAL_DEPENDENCY -> {
                    if (!finalSupportDependencySettled(step)) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                "final_support_dependency_unsettled");
                        return true;
                    }
                }
                case PLACEMENT_ONLY -> {
                    if (ownedScaffold.contains(step.position())) {
                        if (!controller.getWorld().getBlockState(step.position()).is(Blocks.DIRT)
                                || !hasSettledScaffoldReceipt(step.position())) {
                            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                    "scaffold_receipt_drift");
                            return true;
                        }
                        continue;
                    }
                    if (!supportStepMatchesLive(step)
                            || !policy.allowDirtScaffold()
                            || !plannedScaffoldSupports.contains(step.position())
                            || !canScaffoldAt(step.position())) {
                        finish(SchematicBuildOutcome.Status.UNSAFE,
                                "no_safe_stance_or_support");
                        return true;
                    }
                    if (!declareLeaseMutation(step.position())) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                leaseFailureReason);
                        return true;
                    }
                    if (!ensureMaterialForPlacement(new ItemStack(Items.DIRT))) return true;
                    activeScaffoldAction = action;
                    activeScaffoldPathIndex = index;
                    SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                            scaffoldSupportIdentity(action, index);
                    activeCell = null;
                    activeMaterialLine = materialLine(new ItemStack(Items.DIRT));
                    activeChildKind = ChildKind.SCAFFOLD;
                    beginStep(identity.unitId());
                    activeChild = new PlaceSchematicUnitTask(
                            step.position(), step.position().below(), Direction.UP,
                            Blocks.DIRT.defaultBlockState(), Items.DIRT, 1, operationId,
                            interactionPolicy(), faults, null, policy.payloadRuntime(), activeAttemptId);
                    return true;
                }
            }
        }
        SchematicScaffoldFeasibility.SupportPathStep top = path.get(path.size() - 1);
        if (!top.position().equals(placement.clickedPos())
                || placement.needsSolidSupport()
                && !controller.getWorld().getBlockState(placement.clickedPos())
                .isFaceSturdy(controller.getWorld(), placement.clickedPos(), placement.face())) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                    "frozen_support_face_drift");
            return true;
        }
        return false;
    }

    private boolean supportStepMatchesLive(
            SchematicScaffoldFeasibility.SupportPathStep step) {
        BlockState live = controller.getWorld().getBlockState(step.position());
        if (!live.equals(step.expectedPrestate())) return false;
        BlockEntity blockEntity = controller.getWorld().getBlockEntity(step.position());
        if (step.expectedBlockEntitySha256().isEmpty()) return blockEntity == null;
        try {
            return blockEntity != null && step.expectedBlockEntitySha256().equals(
                    SchematicBuildSiteSelector.blockEntityContentSha256(blockEntity));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean finalSupportDependencySettled(
            SchematicScaffoldFeasibility.SupportPathStep step) {
        PlannedCell dependency = cells.stream()
                .filter(cell -> cell.target().equals(step.position())).findFirst().orElse(null);
        if (dependency == null) return false;
        String payloadDigest = dependency.source().payload() == null ? ""
                : BlockEntityPayloadBridge.semanticPayloadSha256(dependency.source().payload());
        boolean liveExact = logicalCellExact(dependency);
        boolean supportSettled = hasSettledFinalReceipt(dependency)
                || admissionExactSupportVerified(frozenActionPlans.get(step.position()), step, liveExact,
                        controller.getWorld().getBlockEntity(step.position()), policy.payloadRuntime());
        return finalSupportDependencyAdmitted(
                dependency.desired().equals(step.expectedPrestate()),
                supportSettled, liveExact, payloadDigest.equals(step.expectedBlockEntitySha256()));
    }

    /** Admission credit is read-only evidence; it never creates placement or material receipts. */
    static boolean admissionExactSupportVerified(
            SchematicScaffoldFeasibility.ActionPlan admission,
            SchematicScaffoldFeasibility.SupportPathStep step,
            boolean liveExact,
            BlockEntity live,
            PlaceSchematicUnitTask.PayloadRuntime payloadRuntime) {
        if (admission == null || step == null || !liveExact || admission.requiresPlacement()
                || step.lifetime() != SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY
                || !admission.target().equals(step.position())
                || !admission.desired().equals(step.expectedPrestate())
                || !Objects.toString(admission.payloadSemanticSha256(), "")
                        .equals(step.expectedBlockEntitySha256())) return false;
        if (!admission.desired().hasBlockEntity()) return live == null;
        if (live == null) return false;
        // Authored payloads are already covered by logicalCellExact. Omitted payloads must now
        // re-prove the same reviewed default used at admission, rather than inherit null's shortcut.
        if (admission.payloadSemanticSha256() != null) return true;
        BlockEntityPayloadBridge.Payload expected = BlockEntityPayloadBridge.defaultPayload(
                BuiltInRegistries.BLOCK.getKey(admission.desired().getBlock()).toString()).orElse(null);
        return expected != null && payloadRuntime != null && payloadRuntime.matches(expected, live);
    }

    static boolean finalSupportDependencyAdmitted(
            boolean desiredMatches,
            boolean supportSettled,
            boolean liveExact,
            boolean payloadMatches) {
        return desiredMatches && supportSettled && liveExact && payloadMatches;
    }

    private boolean scaffoldReceiptsBelongToFrozenPlan() {
        for (SchematicBuildCheckpoint.UnitReceipt receipt : settledReceipts) {
            if (receipt.scaffoldSupport() != null
                    && !scaffoldIdentityBelongsToFrozenPlan(
                    receipt.scaffoldSupport(), receipt.target())) return false;
        }
        return recoveredPending == null || recoveredPending.scaffoldSupport() == null
                || scaffoldIdentityBelongsToFrozenPlan(
                recoveredPending.scaffoldSupport(), recoveredPending.target());
    }

    private boolean scaffoldIdentityBelongsToFrozenPlan(
            SchematicBuildCheckpoint.ScaffoldSupportIdentity identity, BlockPos target) {
        if (identity == null || target == null) return false;
        for (SchematicScaffoldFeasibility.ActionPlan action : frozenActionPlans.values()) {
            if (!encodePosition(action.target()).equals(identity.dependentAction())
                    || !supportPathDigest(action).equals(identity.pathDigest())) continue;
            List<SchematicScaffoldFeasibility.SupportPathStep> path = action.supportPath();
            if (identity.pathLength() != path.size() || identity.pathIndex() >= path.size()) return false;
            SchematicScaffoldFeasibility.SupportPathStep step = path.get(identity.pathIndex());
            return step.position().equals(target) && step.lifetime() == identity.lifetime();
        }
        return false;
    }

    private boolean hasSettledScaffoldReceipt(BlockPos target) {
        String before = stateFingerprint(Blocks.AIR.defaultBlockState());
        String after = stateFingerprint(Blocks.DIRT.defaultBlockState());
        return settledReceipts.stream().anyMatch(receipt -> receipt.scaffoldSupport() != null
                && receipt.target().equals(target)
                && scaffoldIdentityBelongsToFrozenPlan(receipt.scaffoldSupport(), target)
                && receipt.worldApplied()
                && receipt.beforeFingerprint().equals(before)
                && receipt.afterFingerprint().equals(after));
    }

    private SchematicBuildCheckpoint.ScaffoldSupportIdentity scaffoldPlacementIdentity(
            BlockPos target) {
        String before = stateFingerprint(Blocks.AIR.defaultBlockState());
        String after = stateFingerprint(Blocks.DIRT.defaultBlockState());
        SchematicBuildCheckpoint.ScaffoldSupportIdentity found = null;
        for (SchematicBuildCheckpoint.UnitReceipt receipt : settledReceipts) {
            if (receipt.scaffoldSupport() == null || !receipt.target().equals(target)
                    || !receipt.worldApplied()
                    || !receipt.beforeFingerprint().equals(before)
                    || !receipt.afterFingerprint().equals(after)
                    || !scaffoldIdentityBelongsToFrozenPlan(receipt.scaffoldSupport(), target)) continue;
            if (found != null && !found.equals(receipt.scaffoldSupport())) return null;
            found = receipt.scaffoldSupport();
        }
        return found;
    }

    enum ScaffoldCleanupReconciliationState {
        RECOVERED,
        FOREIGN_DRIFT
    }

    record ScaffoldCleanupReconciliation(
            ScaffoldCleanupReconciliationState state,
            SchematicBuildCheckpoint.UnitReceipt receipt) {
        ScaffoldCleanupReconciliation {
            Objects.requireNonNull(state, "state");
            if ((state == ScaffoldCleanupReconciliationState.RECOVERED) != (receipt != null)) {
                throw new IllegalArgumentException("scaffold cleanup reconciliation is inconsistent");
            }
        }
    }

    static SchematicBuildCheckpoint.UnitReceipt composeScaffoldCleanupReceipt(
            int sequence,
            SchematicBuildCheckpoint.ScaffoldSupportIdentity identity,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(target, "target");
        if (!stateFingerprint(Blocks.DIRT.defaultBlockState()).equals(beforeFingerprint)
                || !stateFingerprint(Blocks.AIR.defaultBlockState()).equals(afterFingerprint)) {
            throw new IllegalArgumentException("scaffold cleanup receipt is not exact dirt-to-air");
        }
        return new SchematicBuildCheckpoint.UnitReceipt(
                sequence, identity.unitId(), target, beforeFingerprint, afterFingerprint,
                0, true, false, null, identity);
    }

    /** AIR is root-owned cleanup evidence only behind this exact durable dirt-to-air intent. */
    static ScaffoldCleanupReconciliation reconcileScaffoldCleanup(
            SchematicBuildCheckpoint.PendingReceipt pending,
            boolean durablyAdmitted,
            SchematicBuildCheckpoint.ScaffoldSupportIdentity ownedIdentity,
            BlockPos target,
            String observedAfterFingerprint) {
        String expectedBefore = stateFingerprint(Blocks.DIRT.defaultBlockState());
        String expectedAfter = stateFingerprint(Blocks.AIR.defaultBlockState());
        boolean exact = durablyAdmitted && pending != null && ownedIdentity != null && target != null
                && target.equals(pending.target())
                && ownedIdentity.equals(pending.scaffoldSupport())
                && pending.closureMember() == null
                && pending.unitId().equals(ownedIdentity.unitId())
                && pending.expectedBeforeFingerprint().equals(expectedBefore)
                && pending.expectedAfterFingerprint().equals(expectedAfter)
                && expectedAfter.equals(observedAfterFingerprint)
                && pending.expectedItemUnits() == 0
                && pending.itemCountBefore() == 0
                && !pending.itemDebited();
        if (!exact) {
            return new ScaffoldCleanupReconciliation(
                    ScaffoldCleanupReconciliationState.FOREIGN_DRIFT, null);
        }
        // The durable intent may predate the effect; exact live AIR closes that crash window.
        return new ScaffoldCleanupReconciliation(
                ScaffoldCleanupReconciliationState.RECOVERED,
                composeScaffoldCleanupReceipt(pending.sequence(), ownedIdentity, target,
                        expectedBefore, expectedAfter));
    }

    /** Requires every dependent final action to be settled and safe without this support. */
    private boolean scaffoldCleanupSafe(BlockPos target) {
        if (controller == null || controller.getWorld() == null
                || permanentFoundationPositions().contains(target)) return false;
        boolean referenced = false;
        for (SchematicScaffoldFeasibility.ActionPlan action : frozenActionPlans.values()) {
            boolean pathContains = action.supportPath().stream().anyMatch(step ->
                    step.lifetime() == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY
                            && step.position().equals(target));
            if (!pathContains) continue;
            referenced = true;
            PlannedCell dependent = cells.stream()
                    .filter(cell -> cell.target().equals(action.target())).findFirst().orElse(null);
            if (dependent == null || !hasSettledFinalReceipt(dependent) || !logicalCellExact(dependent)) {
                return false;
            }
            if (action.support() != null && action.support().clickedPos().equals(target)
                    && !VanillaPlacementRecipeResolver.finalStateSurvivesSupportRemoval(
                    controller.getWorld(), dependent.target(), dependent.desired(), target, this::loaded)) {
                return false;
            }
        }
        return referenced;
    }

    private SchematicBuildCheckpoint.ScaffoldSupportIdentity scaffoldSupportIdentity(
            SchematicScaffoldFeasibility.ActionPlan action, int index) {
        List<SchematicScaffoldFeasibility.SupportPathStep> path = action.supportPath();
        if (index < 0 || index >= path.size()
                || path.get(index).lifetime()
                != SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY) {
            throw new IllegalArgumentException("invalid active scaffold path member");
        }
        return new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                supportPathDigest(action), encodePosition(action.target()), index, path.size(),
                path.get(index).lifetime());
    }

    private String supportPathDigest(SchematicScaffoldFeasibility.ActionPlan action) {
        StringBuilder canonical = new StringBuilder(encodePosition(action.target()))
                .append('|').append(stateFingerprint(action.desired()));
        for (SchematicScaffoldFeasibility.SupportPathStep step : action.supportPath()) {
            canonical.append('|').append(encodePosition(step.position()))
                    .append('|').append(stateFingerprint(step.expectedPrestate()))
                    .append('|').append(step.expectedBlockEntitySha256())
                    .append('|').append(encodePosition(step.dependentAction()))
                    .append('|').append(step.lifetime().name());
        }
        return sha256(canonical.toString());
    }

    private boolean hasChestNeighbor(PlannedCell cell) {
        if (cell == null || VanillaPlacementRecipeResolver.family(cell.desired())
                != VanillaPlacementRecipeResolver.Family.CHEST_PAIR) return false;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos neighbor = cell.target().relative(direction);
            if (!loaded(neighbor)) continue;
            if (cells.stream().anyMatch(candidate -> candidate.target().equals(neighbor)
                    && candidate.desired().getBlock() == cell.desired().getBlock())
                    && !controller.getWorld().getBlockState(neighbor).isAir()) return true;
        }
        return false;
    }

    private PlaceSchematicUnitTask.InteractionPolicy interactionPolicy() {
        return new PlaceSchematicUnitTask.InteractionPolicy(policy.ignoreBuildReach(), policy.freeBuilding(),
                PlaceSchematicUnitTask.DEFAULT_REACH,
                this::protectedByOther, this::leaseAllowsMutation, mode == OperationMode.NEW_BUILD);
    }

    /**
     * Captures a child intent/effect before any root terminal decision.  The child may already be
     * stopped or terminal after a post-use exception; its checkpoint evidence remains the only
     * authority for live reconciliation on restart.
     */
    private SchematicBuildCheckpoint.PendingReceipt withPrestateClosureIdentity(
            SchematicBuildCheckpoint.PendingReceipt pending) {
        if (pending == null || activePrestateEntry == null) return pending;
        SchematicBuildCheckpoint.ClosureMemberIdentity identity =
                prestateClosureMemberIdentity(activePrestateEntry);
        if (identity == null) {
            throw new IllegalStateException("prestate closure member identity missing");
        }
        if (pending.closureMember() != null && !identity.equals(pending.closureMember())) {
            throw new IllegalStateException("prestate pending closure identity drift");
        }
        if (!pending.target().equals(activePrestateEntry.position())) {
            throw new IllegalStateException("prestate pending target drift");
        }
        String expectedBefore = pending.expectedBeforeFingerprint().isEmpty()
                ? prestateWorldDigest(activePrestateEntry, false)
                : pending.expectedBeforeFingerprint();
        if (!expectedBefore.equals(prestateWorldDigest(activePrestateEntry, false))
                || !pending.expectedAfterFingerprint().equals(
                prestateWorldDigest(activePrestateEntry, true))) {
            throw new IllegalStateException("prestate pending receipt fingerprint drift");
        }
        return new SchematicBuildCheckpoint.PendingReceipt(
                pending.sequence(),
                SchematicBuildCheckpoint.prestateUnitId(identity, pending.target()),
                pending.target(),
                pending.expectedAfterFingerprint(), pending.expectedItemUnits(),
                pending.itemCountBefore(), pending.worldApplied(), pending.itemDebited(),
                identity, expectedBefore);
    }

    private SchematicBuildCheckpoint.PendingReceipt withScaffoldSupportIdentity(
            SchematicBuildCheckpoint.PendingReceipt pending) {
        if (pending == null || activeScaffoldAction == null || activeScaffoldPathIndex < 0) {
            throw new IllegalStateException("active scaffold path identity missing");
        }
        SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                scaffoldSupportIdentity(activeScaffoldAction, activeScaffoldPathIndex);
        SchematicScaffoldFeasibility.SupportPathStep step =
                activeScaffoldAction.supportPath().get(activeScaffoldPathIndex);
        String expectedBefore = stateFingerprint(step.expectedPrestate());
        String expectedAfter = stateFingerprint(Blocks.DIRT.defaultBlockState());
        if (!pending.target().equals(step.position())
                || !pending.expectedAfterFingerprint().equals(expectedAfter)
                || !pending.expectedBeforeFingerprint().isEmpty()
                && !pending.expectedBeforeFingerprint().equals(expectedBefore)
                || pending.closureMember() != null
                || pending.scaffoldSupport() != null
                && !pending.scaffoldSupport().equals(identity)) {
            throw new IllegalStateException("scaffold pending receipt drift");
        }
        return new SchematicBuildCheckpoint.PendingReceipt(
                pending.sequence(), identity.unitId(), pending.target(), expectedAfter,
                pending.expectedItemUnits(), pending.itemCountBefore(), pending.worldApplied(),
                pending.itemDebited(), null, identity, expectedBefore);
    }

    private SchematicBuildCheckpoint.PendingReceipt withScaffoldCleanupIdentity(
            SchematicBuildCheckpoint.PendingReceipt pending) {
        SchematicBuildCheckpoint.ScaffoldSupportIdentity identity = activeScaffoldCleanupIdentity;
        if (pending == null || identity == null
                || !scaffoldIdentityBelongsToFrozenPlan(identity, pending.target())
                || pending.closureMember() != null
                || pending.scaffoldSupport() != null
                && !pending.scaffoldSupport().equals(identity)) {
            throw new IllegalStateException("scaffold cleanup identity missing");
        }
        String expectedBefore = stateFingerprint(Blocks.DIRT.defaultBlockState());
        String expectedAfter = stateFingerprint(Blocks.AIR.defaultBlockState());
        if (!pending.expectedBeforeFingerprint().isEmpty()
                && !pending.expectedBeforeFingerprint().equals(expectedBefore)
                || !pending.expectedAfterFingerprint().equals(expectedAfter)
                || pending.expectedItemUnits() != 0 || pending.itemDebited()) {
            throw new IllegalStateException("scaffold cleanup pending receipt drift");
        }
        return new SchematicBuildCheckpoint.PendingReceipt(
                pending.sequence(), identity.unitId(), pending.target(), expectedAfter,
                0, pending.itemCountBefore(), pending.worldApplied(), false,
                null, identity, expectedBefore);
    }

    private boolean capturePendingChildBeforeTerminal() {
        if (recoveredPending != null) {
            if (pendingTerminalAdmission(true, pendingCheckpointDurablyAdmitted)) return true;
            return persistPendingCheckpointBeforeTerminal();
        }
        if (activeChild == null) return true;
        Optional<SchematicBuildCheckpoint.PendingReceipt> pending = Optional.empty();
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            pending = place.checkpointPending(nextReceiptSequence(),
                    activeCell == null ? activeStepId : activeCell.unitId());
            if (activeChildKind == ChildKind.SCAFFOLD) {
                pending = pending.map(this::withScaffoldSupportIdentity);
            }
        } else if (activeChild instanceof BreakSchematicBlockTask broken) {
            pending = broken.checkpointPending(nextReceiptSequence(), activeStepId);
            if (activeChildKind == ChildKind.BREAK_PRESTATE) {
                pending = pending.map(this::withPrestateClosureIdentity);
            } else if (activeChildKind == ChildKind.CLEAN_SCAFFOLD) {
                pending = pending.map(this::withScaffoldCleanupIdentity);
            }
        }
        if (pending.isEmpty()) return true;
        recoveredPending = pending.get();
        pendingCheckpointDurablyAdmitted = false;
        checkpoint = null;
        try {
            checkpoint = checkpoint(false);
        } catch (RuntimeException unavailable) {
            schedulePendingCheckpointRetry("pending_checkpoint_shape_failed");
            return false;
        }
        return persistPendingCheckpointBeforeTerminal();
    }

    /** Persists captured evidence without re-entering finish() on a checkpoint fault. */
    private boolean persistPendingCheckpointBeforeTerminal() {
        if (recoveredPending == null) return true;
        if (checkpoint == null || checkpoint.pendingReceipt() == null
                || checkpoint.pendingReceipt().sequence() != recoveredPending.sequence()) {
            checkpoint = null;
            try {
                checkpoint = checkpoint(false);
            } catch (RuntimeException unavailable) {
                schedulePendingCheckpointRetry("pending_checkpoint_shape_failed");
                return false;
            }
        }
        try {
            faults.at(SchematicFaultPoint.BEFORE_CHECKPOINT_PERSIST, checkpoint.attemptId());
            policy.checkpointStore().persist(checkpoint);
            faults.at(SchematicFaultPoint.AFTER_CHECKPOINT_PERSIST, checkpoint.attemptId());
            pendingCheckpointDurablyAdmitted = true;
            return true;
        } catch (SchematicFaultPoint.InjectedFault fault) {
            schedulePendingCheckpointRetry(fault.point().token());
            pendingCheckpointDurablyAdmitted = false;
            return false;
        } catch (Exception unavailable) {
            schedulePendingCheckpointRetry("pending_checkpoint_persist_failed");
            pendingCheckpointDurablyAdmitted = false;
            return false;
        }
    }

    private void schedulePendingCheckpointRetry(String nextReason) {
        reason = bounded(nextReason);
        pendingTerminalRetryFailures = Math.min(Integer.MAX_VALUE, pendingTerminalRetryFailures + 1);
        long delay = pendingTerminalRetryDelay(pendingTerminalRetryFailures);
        pendingTerminalRetryAt = pendingTerminalRetryClock > Long.MAX_VALUE - delay
                ? Long.MAX_VALUE : pendingTerminalRetryClock + delay;
    }

    private void retryDeferredTerminal() {
        if (deferredTerminalStatus == null || !capturePendingChildBeforeTerminal()) return;
        SchematicBuildOutcome.Status status = deferredTerminalStatus;
        String deferredReason = deferredTerminalReason;
        deferredTerminalStatus = null;
        deferredTerminalReason = null;
        finish(status, deferredReason);
    }

    private void settleChild() {
        if (activeChildKind == ChildKind.PRESTATE_TOOL) {
            boolean present = activePrestateToolKey != null
                    && activePrestateToolTargetUnits > 0
                    && exactAcquisitionSatisfied(countExactInventory(activePrestateToolKey),
                    activePrestateToolTargetUnits);
            if (!present) {
                noProgressRepeats++;
                if (noProgressRepeats > policy.maxNoProgressRepeats()) {
                    finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT,
                            "repair_tool_unavailable");
                    return;
                }
                phase = Phase.PRESTATE_CLEAR;
                activeStepId = "root";
                activeAttemptId = UUID.randomUUID();
                checkpoint = checkpoint(false);
                return;
            }
            noProgressRepeats = 0;
            phase = Phase.PRESTATE_CLEAR;
            activeStepId = "root";
            activeAttemptId = UUID.randomUUID();
            checkpoint = checkpoint(false);
            return;
        }
        if (activeChildKind == ChildKind.BREAK_PRESTATE
                && activeChild instanceof RecoveredChildProbeTask) {
            if (recoveredDescriptorState == RecoveredDescriptorState.FOREIGN) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "prestate_drift");
                return;
            }
            if (recoveredDescriptorState != RecoveredDescriptorState.APPLIED) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "schematic_child_descriptor_drift");
                return;
            }
            if (!settleRecoveredAppliedPrestateReceipt()) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                        "prestate_closure_drift");
                return;
            }
            noProgressRepeats = 0;
            phase = Phase.PRESTATE_CLEAR;
            activeStepId = "root";
            activeAttemptId = UUID.randomUUID();
            checkpoint = checkpoint(false);
            return;
        }
        if (activeChildKind == ChildKind.STORAGE_PLACE
                && activeChild instanceof PlaceSchematicUnitTask place) {
            settleTemporaryStoragePlacement(place);
            return;
        }
        if (activeChildKind == ChildKind.STORAGE_TRANSFER
                && activeChild instanceof BoundedContainerTransferTask) {
            settleTemporaryStorageTransfer();
            return;
        }
        if (activeChildKind == ChildKind.STORAGE_REMOVE
                && activeChild instanceof BreakSchematicBlockTask broken) {
            settleTemporaryStorageRemovalChild(broken);
            return;
        }
        if (activeChild instanceof ResourceTask gather) {
            boolean gatherFinished = childFinished(gather);
            MaterialLine line = activeMaterialLine;
            if (line == null) {
                finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "gather_material_identity_missing");
                return;
            }
            if (storageStage == StorageStage.GATHER_BOOTSTRAP) {
                MaterialLine chest = activeMaterialLine;
                long exactChestUnits = chest == null ? 0L : countExactInventory(chest.exactKey);
                if (!gatherFinished || !exactAcquisitionSatisfied(exactChestUnits, storageChestUnits)) {
                    recordDeficit(Items.CHEST,
                            Math.max(1, (int) exactAcquisitionDeficit(storageChestUnits, exactChestUnits)),
                            "temporary_storage_bootstrap_deficit");
                    finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT,
                            "temporary_storage_bootstrap_deficit");
                    return;
                }
                reserveLiveMaterials(line);
                storageStage = StorageStage.PLACE;
                phase = Phase.STAGE_STORAGE;
                activeStepId = "root";
                activeAttemptId = UUID.randomUUID();
                checkpoint = checkpoint(false);
                return;
            }
            long exactUnits = countExactInventory(line.exactKey);
            boolean exactSatisfied = exactAcquisitionSatisfied(exactUnits, line.remainingUnits());
            int exactDeficit = (int) exactAcquisitionDeficit(line.remainingUnits(), exactUnits);
            int deficit = Math.max(liveDeficit(line), exactDeficit);
            if (gatherFinished && exactSatisfied && materialReadPending) {
                phase = Phase.GATHER;
            } else if (!gatherFinished || !exactSatisfied || deficit > 0) {
                recordDeficit(line.item, Math.max(1, deficit),
                        gatherFinished ? "gather_target_not_carried" : "gather_interrupted");
                noProgressRepeats++;
                phase = Phase.DEFICIT;
            } else {
                reserveLiveMaterials(line);
                deficit = liveDeficit(line);
                if (materialReadPending) {
                    phase = Phase.GATHER;
                } else if (deficit > 0) {
                    recordDeficit(line.item, deficit, "material_reservation_unavailable");
                    noProgressRepeats++;
                    phase = Phase.DEFICIT;
                } else {
                    noProgressRepeats = 0;
                    phase = Phase.GATHER;
                }
            }
            activeStepId = "root";
            activeAttemptId = UUID.randomUUID();
            checkpoint = checkpoint(false);
            return;
        }
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            PlaceSchematicUnitTask.ReceiptDisposition disposition = place.settlePendingTransition();
            if (disposition == PlaceSchematicUnitTask.ReceiptDisposition.PENDING
                    || disposition == PlaceSchematicUnitTask.ReceiptDisposition.WORLD_DEFICIT
                    || disposition == PlaceSchematicUnitTask.ReceiptDisposition.MATERIAL_DEFICIT
                    || disposition == PlaceSchematicUnitTask.ReceiptDisposition.FOREIGN_DRIFT) {
                capturePendingChildBeforeTerminal();
                return;
            }
            if (!place.isSuccessful()) {
                capturePendingChildBeforeTerminal();
                if (activeChildKind == ChildKind.SCAFFOLD && "material_deficit".equals(place.controlledReason())) {
                    recordDeficit(place.item(), place.itemUnits(), "scaffold_material_deficit");
                    finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT, "scaffold_material_deficit");
                } else {
                    if (place.controlledReason().contains("material") || place.controlledReason().contains("item")) {
                        recordDeficit(place.item(), place.itemUnits(), place.controlledReason());
                    }
                    finish(mapChildFailure(place.controlledReason()), place.controlledReason());
                }
                return;
            }
            if (activeChildKind == ChildKind.SCAFFOLD) {
                boolean recorded = false;
                if (disposition == PlaceSchematicUnitTask.ReceiptDisposition.SETTLED
                        && place.receipt().isPresent()) {
                    if (activeScaffoldAction == null || activeScaffoldPathIndex < 0) {
                        finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                                "scaffold_receipt_identity_missing");
                        return;
                    }
                    SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                            scaffoldSupportIdentity(activeScaffoldAction, activeScaffoldPathIndex);
                    SchematicScaffoldFeasibility.SupportPathStep step =
                            activeScaffoldAction.supportPath().get(activeScaffoldPathIndex);
                    PlaceSchematicUnitTask.Receipt receipt = place.receipt().orElseThrow();
                    if (!receipt.target().equals(step.position())
                            || !receipt.beforeFingerprint().equals(
                            stateFingerprint(step.expectedPrestate()))
                            || !receipt.afterFingerprint().equals(
                            stateFingerprint(Blocks.DIRT.defaultBlockState()))) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                "scaffold_receipt_drift");
                        return;
                    }
                    ownedScaffold.add(place.target());
                    recorded = true;
                    settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                            nextReceiptSequence(), identity.unitId(), receipt.target(),
                            receipt.beforeFingerprint(), receipt.afterFingerprint(), receipt.itemUnits(),
                            receipt.worldApplied(), receipt.itemDebited(), null, identity));
                    if (receipt.itemDebited()) {
                        releaseVerifiedMaterial(
                                materialLine(Items.DIRT), receipt.itemUnits(), null, false);
                    }
                }
                noProgressRepeats = recorded ? 0 : noProgressRepeats + 1;
            } else if (activeCell != null && disposition == PlaceSchematicUnitTask.ReceiptDisposition.SETTLED
                    && place.receipt().isPresent()) {
                ownedPositions.add(activeCell.target());
                if (logicalCellExact(activeCell)) cursor++;
                noProgressRepeats = 0;
                boolean replacement = activeCell != null && hasSettledFinalReceipt(activeCell);
                place.receipt().ifPresent(receipt -> {
                    settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                            nextReceiptSequence(), activeCell.unitId(), receipt.target(), receipt.beforeFingerprint(),
                            receipt.afterFingerprint(), receipt.itemUnits(), receipt.worldApplied(), receipt.itemDebited()));
                    if (receipt.itemDebited()) {
                        releaseVerifiedMaterial(activeMaterialLine, receipt.itemUnits(),
                                activeCell == null ? null : activeCell.unitId(), replacement);
                    }
                });
            } else if (activeCell != null) {
                noProgressRepeats++;
            }
        } else if (activeChild instanceof BreakSchematicBlockTask broken) {
            BreakSchematicBlockTask.ReceiptDisposition disposition = broken.settlePendingTransition();
            if (disposition == BreakSchematicBlockTask.ReceiptDisposition.PENDING
                    || disposition == BreakSchematicBlockTask.ReceiptDisposition.FOREIGN_DRIFT) {
                capturePendingChildBeforeTerminal();
                return;
            }
            if (!broken.isSuccessful()) {
                capturePendingChildBeforeTerminal();
                finish(activeChildKind == ChildKind.BREAK_PRESTATE
                                && "prestate_drift".equals(broken.controlledReason())
                                ? SchematicBuildOutcome.Status.FOREIGN_CONFLICT
                                : mapChildFailure(broken.controlledReason()),
                        broken.controlledReason());
                return;
            }
            Optional<BreakSchematicBlockTask.Receipt> breakReceipt = broken.receipt();
            if (activeChildKind == ChildKind.BREAK_PRESTATE) {
                SchematicBuildCheckpoint.ClosureMemberIdentity closureIdentity =
                        prestateClosureMemberIdentity(activePrestateEntry);
                SchematicPrestateClearPlan.RemovalClosure closure = prestateClosureFor(closureIdentity);
                if (closureIdentity == null || closure == null || breakReceipt.isEmpty()) {
                    finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                            "prestate_closure_identity_missing");
                    return;
                }
                BreakSchematicBlockTask.Receipt receipt = breakReceipt.get();
                if (closure.family() == SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT) {
                    if (!settleDoublePlantClosure(closure, closureIdentity,
                            receipt.beforeFingerprint(), receipt.afterFingerprint())) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                "prestate_closure_drift");
                        return;
                    }
                } else {
                    if (!settleSinglePrestateReceipt(
                            closure, closureIdentity, receipt.target(),
                            receipt.beforeFingerprint(), receipt.afterFingerprint(),
                            receipt.worldApplied())) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                "prestate_closure_drift");
                        return;
                    }
                }
            } else if (activeChildKind == ChildKind.CLEAN_SCAFFOLD) {
                SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                        activeScaffoldCleanupIdentity;
                if (identity == null || breakReceipt.isEmpty()
                        || !scaffoldIdentityBelongsToFrozenPlan(identity, broken.target())) {
                    finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                            "scaffold_cleanup_receipt_identity_missing");
                    return;
                }
                BreakSchematicBlockTask.Receipt receipt = breakReceipt.get();
                String before = stateFingerprint(Blocks.DIRT.defaultBlockState());
                String after = stateFingerprint(Blocks.AIR.defaultBlockState());
                if (!receipt.beforeFingerprint().equals(before)
                        || !receipt.afterFingerprint().equals(after)
                        || !receipt.worldApplied()) {
                    finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                            "scaffold_cleanup_receipt_drift");
                    return;
                }
                ownedScaffold.remove(broken.target());
                settledReceipts.add(composeScaffoldCleanupReceipt(
                        nextReceiptSequence(), identity, receipt.target(), before, after));
            } else {
                if (activeCell != null) ownedPositions.remove(activeCell.target());
                if (breakReceipt.isPresent()) {
                    BreakSchematicBlockTask.Receipt receipt = breakReceipt.get();
                    String unitId = activeCell == null ? activeStepId : activeCell.unitId();
                    settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                            nextReceiptSequence(), unitId, receipt.target(), receipt.beforeFingerprint(),
                            receipt.afterFingerprint(), 0, receipt.worldApplied(), false));
                }
            }
            if (activeChildKind == ChildKind.BREAK_OWNED && mode != OperationMode.NEW_BUILD) repairPass++;
            if (breakReceipt.isEmpty()) noProgressRepeats++;
            else noProgressRepeats = 0;
        }
        if (noProgressRepeats > policy.maxNoProgressRepeats()) {
            finish(SchematicBuildOutcome.Status.PARTIAL, "no_progress");
            return;
        }
        if (repairPass > SchematicBuildTask.MAX_REPAIR_PASSES) {
            finish(SchematicBuildOutcome.Status.INTERNAL_FAILURE, "repair_pass_limit");
            return;
        }
        phase = activeChildKind == ChildKind.BREAK_PRESTATE
                ? Phase.PRESTATE_CLEAR : Phase.RECONCILE;
        activeScaffoldAction = null;
        activeScaffoldPathIndex = -1;
        activeScaffoldCleanupIdentity = null;
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
        checkpoint = checkpoint(false);
    }

    private void settleTemporaryStoragePlacement(PlaceSchematicUnitTask place) {
        PlaceSchematicUnitTask.ReceiptDisposition disposition = place.settlePendingTransition();
        if (disposition != PlaceSchematicUnitTask.ReceiptDisposition.SETTLED
                || !place.isSuccessful() || place.receipt().isEmpty()
                || activeStoragePlacement == null) {
            capturePendingChildBeforeTerminal();
            if (!terminal && disposition != PlaceSchematicUnitTask.ReceiptDisposition.PENDING) {
                finish(mapChildFailure(place.controlledReason()), place.controlledReason());
            }
            return;
        }
        MinecraftTemporaryStorageAdapter.PlacementIntentProposal proposal =
                temporaryStorage.proposePlacementIntent(activeStoragePlacement).orElse(null);
        MinecraftTemporaryStorageAdapter.PlacementIntentAck acknowledgement = proposal == null
                ? null : temporaryStorage.acknowledgePlacementIntent(proposal).orElse(null);
        MinecraftTemporaryStorageAdapter.PlacementSettlementResult settled =
                temporaryStorage.enablePlacementChild(acknowledgement, place);
        if (settled.code() == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_placement_receipt_rejected");
            return;
        }
        place.receipt().ifPresent(receipt -> {
            settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                    nextReceiptSequence(), activeStepId, receipt.target(), receipt.beforeFingerprint(),
                    receipt.afterFingerprint(), receipt.itemUnits(), receipt.worldApplied(),
                    receipt.itemDebited()));
            if (receipt.itemDebited()) {
                releaseVerifiedMaterial(activeMaterialLine, receipt.itemUnits(), null, false);
            }
        });
        activeStoragePlacement = null;
        storageStage = StorageStage.PLACE;
        phase = Phase.STAGE_STORAGE;
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
        checkpoint = checkpoint(false);
    }

    private void settleTemporaryStorageTransfer() {
        if (activeStorageTransfer == null || activeStorageTransferProposal == null
                || (!activeStorageTransfer.task().isFinished() && activeStorageTransferSettlement == null)) {
            markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
            return;
        }
        TemporaryStorageRuntime.RuntimeResult settled = activeStorageTransferSettlement;
        if (settled == null) {
            preparePhysicalReceiptEvidence();
            if (checkpointAuthority == null && activeStorageSettlementSnapshot != null
                    && !persistTemporaryStorageCheckpoint()) return;
            settled = activeStorageTransferSettlement;
        }
        if (settled == null) {
            markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING);
            return;
        }
        TemporaryStoragePlan.ScanDirection direction = activeStorageTransferProposal.direction();
        activeStorageTransfer = null;
        activeStorageTransferProposal = null;
        activeStorageTransferSettlement = null;
        activeStorageSettlementSnapshot = null;
        if (settled.code() != TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                && settled.code() != TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL) {
            markTemporaryStorageResidue(settled.degradation());
        } else {
            storageStage = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? StorageStage.DEPOSIT : StorageStage.WITHDRAW;
        }
        phase = direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                ? Phase.STAGE_STORAGE : Phase.FINALIZE_STORAGE;
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
        checkpoint = checkpoint(false);
    }

    private void settleTemporaryStorageRemovalChild(BreakSchematicBlockTask broken) {
        BreakSchematicBlockTask.ReceiptDisposition disposition = broken.settlePendingTransition();
        if (disposition != BreakSchematicBlockTask.ReceiptDisposition.SETTLED
                || !broken.isSuccessful() || broken.receipt().isEmpty()) {
            capturePendingChildBeforeTerminal();
            if (!terminal && disposition != BreakSchematicBlockTask.ReceiptDisposition.PENDING) {
                markTemporaryStorageResidue(TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
            }
            return;
        }
        settledStorageRemovalChildren.add(broken);
        broken.receipt().ifPresent(receipt -> settledReceipts.add(
                new SchematicBuildCheckpoint.UnitReceipt(nextReceiptSequence(), activeStepId,
                        receipt.target(), receipt.beforeFingerprint(), receipt.afterFingerprint(),
                        0, receipt.worldApplied(), false)));
        storageRemovalCursor++;
        phase = Phase.FINALIZE_STORAGE;
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
        checkpoint = checkpoint(false);
    }

    private boolean logicalCellExact(PlannedCell cell) {
        if (cell == null || !loaded(cell.target())) return false;
        if (!loadedFootprint(cell.target(), cell.desired())
                || !VanillaPlacementRecipeResolver.footprintExact(
                controller.getWorld(), cell.target(), cell.desired())) return false;
        return cell.source().payload() == null || payloadMatches(cell.source().payload(), cell.target());
    }

    private boolean loadedFootprint(BlockPos target, BlockState desired) {
        return VanillaPlacementRecipeResolver.footprint(target, desired).stream().allMatch(this::loaded);
    }

    /** Settles one verified item debit against this root's legacy reservation view. */
    private void releaseVerifiedMaterial(
            MaterialLine line, int units, String unitId, boolean replacement) {
        if (line == null || units <= 0 || policy.freeBuilding()) return;
        int remainingBefore = line.remainingUnits();
        if (remainingBefore <= 0) return;
        int settled = Math.min(units, remainingBefore);
        line.verifiedDebitedUnits += settled;
        if (replacement && unitId != null) {
            replacementDebitedUnits.merge(unitId, settled, Integer::sum);
        }
        MaterialReservationService ledger = policy.materialReservations();
        if (ledger != null && ledger.mode() == MaterialReservationService.Mode.LEGACY_AGGREGATE) {
            int release = Math.min(settled, line.reservedUnits);
            if (release > 0) {
                ledger.release(line.item, release);
                line.reservedUnits -= release;
            }
        }
    }

    static SchematicBuildCheckpoint.PendingReceipt checkpointReceiptForBreak(
            BreakSchematicBlockTask broken, int sequence, String unitId) {
        return broken.checkpointPending(sequence, unitId).orElseGet(() ->
                new SchematicBuildCheckpoint.PendingReceipt(
                        sequence, unitId, broken.target(), broken.checkpointAfterFingerprint(),
                        0, 0, false, false));
    }

    static boolean hasPendingMutationReceipt(Task child) {
        // Resource acquisition can be selected before its first tick assigns a controller.
        // Only these interaction children own mutation receipts; their terminal checks are local.
        return (child instanceof PlaceSchematicUnitTask || child instanceof BreakSchematicBlockTask)
                && !child.isFinished();
    }

    private SchematicBuildCheckpoint.PendingReceipt pendingReceiptForCheckpoint() {
        if (!hasPendingMutationReceipt(activeChild)) return null;
        int pendingSequence = nextReceiptSequence();
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            String unitId = activeCell == null ? activeStepId : activeCell.unitId();
            int before = policy.freeBuilding() ? 0 : countInventory(place.item());
            SchematicBuildCheckpoint.PendingReceipt pending = place.checkpointPending(
                    pendingSequence, unitId).orElseGet(() -> new SchematicBuildCheckpoint.PendingReceipt(
                    pendingSequence, unitId, place.target(), stateFingerprint(place.desired()),
                    policy.freeBuilding() ? 0 : place.itemUnits(), before,
                    false, false));
            return activeChildKind == ChildKind.SCAFFOLD
                    ? withScaffoldSupportIdentity(pending) : pending;
        }
        if (activeChild instanceof BreakSchematicBlockTask broken) {
            SchematicBuildCheckpoint.PendingReceipt pending = checkpointReceiptForBreak(
                    broken, pendingSequence, activeStepId);
            return activeChildKind == ChildKind.BREAK_PRESTATE
                    ? withPrestateClosureIdentity(pending)
                    : activeChildKind == ChildKind.CLEAN_SCAFFOLD
                    ? withScaffoldCleanupIdentity(pending) : pending;
        }
        return null;
    }

    private boolean reconcileRecoveredPending() {
        SchematicBuildCheckpoint.PendingReceipt pending = recoveredPending;
        if (pending == null) return true;
        if (!loaded(pending.target())) {
            reason = "chunk_unloaded";
            return false;
        }
        if (pending.closureMember() != null) {
            SchematicPrestateClearPlan.RemovalClosure closure =
                    prestateClosureFor(pending.closureMember());
            if (closure != null
                    && closure.family() == SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT) {
                if (!prestateClosureLoaded(closure)) {
                    reason = "chunk_unloaded";
                    return false;
                }
                boolean allAfter = closure.orderedMembers().stream()
                        .allMatch(member -> prestateEntryMatchesAfter(member.entry()));
                boolean allBefore = closure.orderedMembers().stream()
                        .allMatch(member -> prestateEntryMatchesLive(member.entry()));
                if (allAfter) {
                    if (!settleDoublePlantClosure(closure, pending.closureMember(),
                            pending.expectedBeforeFingerprint(),
                            pending.expectedAfterFingerprint())) {
                        finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                                "prestate_closure_drift");
                        return false;
                    }
                    return completeRecoveredPendingSettlement();
                }
                if (!allBefore) {
                    finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                            "prestate_closure_drift");
                    return false;
                }
            }
        }
        PlannedCell pendingCell = cells.stream()
                .filter(cell -> cell.unitId().equals(pending.unitId())).findFirst().orElse(null);
        if (pendingCell != null && !loadedFootprint(pendingCell.target(), pendingCell.desired())) {
            reason = "chunk_unloaded";
            return false;
        }
        BlockState live = controller.getWorld().getBlockState(pending.target());
        boolean prestateBreakStep = activeChildKind == ChildKind.BREAK_PRESTATE
                || isPrestateClearStep(pending.unitId()) || isPrestateClearStep(activeStepId);
        String liveFingerprint = prestateBreakStep
                ? recoveredWorldDigest(ChildKind.BREAK_PRESTATE, pending.target())
                : stateFingerprint(live);
        boolean payloadPending = pendingCell != null && pendingCell.source().payload() != null
                && !payloadMatches(pendingCell.source().payload(), pending.target());
        if (payloadPending) {
            liveFingerprint = "payload_pending";
        }
        boolean breakStep = prestateBreakStep
                || isBreakStep(pending.unitId()) || isBreakStep(activeStepId);
        boolean foreign = !liveFingerprint.equals(pending.expectedAfterFingerprint())
                && !breakStep && !payloadPending && !live.isAir();
        Item pendingItem = pendingItem(pending);
        int itemCount = pendingItem == null ? pending.itemCountBefore() : countInventory(pendingItem);
        SchematicBuildRecoveryAdapter.Reconciliation reconciliation =
                SchematicBuildRecoveryAdapter.reconcile(
                        new SchematicBuildRecoveryAdapter.PendingMutation(
                                pending.sequence(), activeAttemptId, pending.unitId(), pending.target(),
                                pending.expectedAfterFingerprint(), pending.itemCountBefore(),
                                pending.expectedItemUnits(), pending.worldApplied(), pending.itemDebited()),
                        new SchematicBuildRecoveryAdapter.LiveObservation(
                                true, true, liveFingerprint, itemCount, foreign));
        switch (reconciliation.state()) {
            case UNLOADED -> { reason = "chunk_unloaded"; return false; }
            case FOREIGN_DRIFT -> {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "foreign_drift");
                return false;
            }
            case WORLD_WITHOUT_DEBIT -> {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "world_without_item_debit");
                return false;
            }
            case DEBIT_WITHOUT_WORLD -> {
                recordDeficit(pendingItem, pending.expectedItemUnits(), "item_debited_without_world");
                finish(SchematicBuildOutcome.Status.RESOURCE_DEFICIT, "item_debited_without_world");
                return false;
            }
            case SETTLED -> {
                if (!settleRecoveredPending(pending, liveFingerprint)) return false;
            }
            case PENDING, AMBIGUOUS -> {
                if (pendingCell != null && pendingCell.source().payload() != null
                        && pendingCell.desired().equals(live)) {
                    ownedPositions.add(pending.target());
                }
                recoveredPending = null;
                pendingCheckpointDurablyAdmitted = false;
                checkpoint = checkpoint(false);
                return persistCheckpoint();
            }
        }
        return !terminal;
    }

    private boolean settleRecoveredPending(
            SchematicBuildCheckpoint.PendingReceipt pending, String afterFingerprint) {
        boolean prestateBreakStep = activeChildKind == ChildKind.BREAK_PRESTATE
                || isPrestateClearStep(pending.unitId()) || isPrestateClearStep(activeStepId);
        boolean scaffoldCleanupStep = pending.scaffoldSupport() != null
                && (activeChildKind == ChildKind.CLEAN_SCAFFOLD
                || activeStepId.startsWith("clean_scaffold_"));
        boolean breakStep = prestateBreakStep
                || scaffoldCleanupStep || isBreakStep(pending.unitId()) || isBreakStep(activeStepId);
        if (scaffoldCleanupStep) {
            SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                    ownedScaffold.contains(pending.target())
                            && !permanentFoundationPositions().contains(pending.target())
                            ? scaffoldPlacementIdentity(pending.target()) : null;
            if (identity != null && !scaffoldIdentityBelongsToFrozenPlan(identity, pending.target())) {
                identity = null;
            }
            ScaffoldCleanupReconciliation cleanup = reconcileScaffoldCleanup(
                    pending, pendingCheckpointDurablyAdmitted, identity,
                    pending.target(), afterFingerprint);
            if (cleanup.state() == ScaffoldCleanupReconciliationState.FOREIGN_DRIFT) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                        "scaffold_cleanup_receipt_drift");
                return false;
            }
            ownedScaffold.remove(pending.target());
            settledReceipts.add(cleanup.receipt());
        } else if (breakStep) {
            ownedPositions.remove(pending.target());
            SchematicBuildCheckpoint.ClosureMemberIdentity closureIdentity = prestateBreakStep
                    ? pending.closureMember() : null;
            if (prestateBreakStep && closureIdentity == null) {
                closureIdentity = legacySingletonPrestateIdentity(pending.target());
            }
            SchematicPrestateClearPlan.RemovalMember prestateMember = prestateBreakStep
                    ? prestateMemberForIdentity(closureIdentity, pending.target()) : null;
            if (prestateBreakStep && prestateMember == null) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "prestate_closure_identity_missing");
                return false;
            }
            String beforeFingerprint = pending.expectedBeforeFingerprint().isEmpty()
                    ? prestateBreakStep
                    ? prestateWorldDigest(prestateMember.entry(), false) : "recovered_before"
                    : pending.expectedBeforeFingerprint();
            if (prestateBreakStep
                    && (!beforeFingerprint.equals(prestateWorldDigest(prestateMember.entry(), false))
                    || !afterFingerprint.equals(prestateWorldDigest(prestateMember.entry(), true)))) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                        "prestate_closure_drift");
                return false;
            }
            String unitId = closureIdentity == null ? activeStepId
                    : SchematicBuildCheckpoint.prestateUnitId(closureIdentity, pending.target());
            settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                    nextReceiptSequence(), unitId, pending.target(), beforeFingerprint,
                    afterFingerprint, 0, true, false, closureIdentity));
        } else if (pending.scaffoldSupport() != null
                || activeStepId.contains("scaffold") && activeCell == null) {
            SchematicBuildCheckpoint.ScaffoldSupportIdentity identity = pending.scaffoldSupport();
            String expectedBefore = stateFingerprint(Blocks.AIR.defaultBlockState());
            String expectedAfter = stateFingerprint(Blocks.DIRT.defaultBlockState());
            if (identity == null || !scaffoldIdentityBelongsToFrozenPlan(identity, pending.target())) {
                finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                        "scaffold_receipt_identity_missing");
                return false;
            }
            if (!pending.expectedBeforeFingerprint().equals(expectedBefore)
                    || !afterFingerprint.equals(expectedAfter)) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                        "scaffold_receipt_drift");
                return false;
            }
            ownedScaffold.add(pending.target());
            settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                    nextReceiptSequence(), identity.unitId(), pending.target(), expectedBefore,
                    afterFingerprint, pending.expectedItemUnits(), true,
                    pending.itemDebited(), null, identity));
            if (pending.itemDebited()) {
                releaseVerifiedMaterial(materialLine(Items.DIRT), pending.expectedItemUnits(), null, false);
            }
        } else {
            PlannedCell pendingCell = cells.stream()
                    .filter(cell -> cell.unitId().equals(pending.unitId()))
                    .findFirst().orElse(null);
            boolean logicalFinal = pendingCell != null
                    && loadedFootprint(pendingCell.target(), pendingCell.desired())
                    && pendingCell.desired().equals(controller.getWorld().getBlockState(pending.target()))
                    && (pendingCell.source().payload() == null
                    || payloadMatches(pendingCell.source().payload(), pending.target()));
            ownedPositions.add(pending.target());
            boolean replacement = pendingCell != null && hasSettledFinalReceipt(pendingCell);
            settledReceipts.add(new SchematicBuildCheckpoint.UnitReceipt(
                    nextReceiptSequence(), pending.unitId(), pending.target(), "recovered_before",
                    afterFingerprint, pending.expectedItemUnits(), true,
                    pending.itemDebited()));
            if (pending.itemDebited()) {
                PlannedCell recoveredCell = cells.stream()
                        .filter(cell -> cell.unitId().equals(pending.unitId())).findFirst().orElse(null);
                releaseVerifiedMaterial(materialLine(pendingItem(pending)), pending.expectedItemUnits(),
                        recoveredCell == null ? null : recoveredCell.unitId(), replacement);
            }
            if (logicalFinal) cursor++;
        }
        return completeRecoveredPendingSettlement();
    }

    private boolean completeRecoveredPendingSettlement() {
        recoveredPending = null;
        pendingCheckpointDurablyAdmitted = false;
        activeScaffoldAction = null;
        activeScaffoldPathIndex = -1;
        activeScaffoldCleanupIdentity = null;
        activeStepId = "root";
        activeAttemptId = UUID.randomUUID();
        phase = Phase.RECONCILE;
        checkpoint = checkpoint(false);
        return persistCheckpoint();
    }

    private Item pendingItem(SchematicBuildCheckpoint.PendingReceipt pending) {
        if (pending.expectedItemUnits() == 0) return null;
        if (pending.unitId().contains("scaffold") || activeStepId.contains("scaffold")) return Items.DIRT;
        return cells.stream().filter(cell -> cell.unitId().equals(pending.unitId()))
                .findFirst().flatMap(cell -> Optional.ofNullable(new VanillaPlacementRecipeResolver()
                        .resolve(cell.desired()).recipe())).map(VanillaPlacementRecipeResolver.PlacementRecipe::item)
                .orElse(null);
    }

    private static boolean isBreakStep(String stepId) {
        return stepId != null && (stepId.startsWith("break_") || stepId.startsWith("clean_scaffold_"));
    }

    private static boolean isPrestateClearStep(String stepId) {
        return stepId != null && stepId.startsWith("prestate_clear_");
    }

    private int countInventory(Item item) {
        try {
            return Math.max(0, controller.getItemStorage().getItemCountInventoryOnly(item));
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    private int nextReceiptSequence() {
        int highWater = settledReceipts.stream().mapToInt(SchematicBuildCheckpoint.UnitReceipt::sequence)
                .max().orElse(-1);
        if (highWater >= SchematicBuildCheckpoint.MAX_RECEIPTS - 1) {
            throw new IllegalStateException("receipt sequence exhausted");
        }
        return highWater + 1;
    }

    private void recordDeficit(Item item, int units, String deficitReason) {
        if (item == null || units < 1) return;
        try {
            String resourceId = new MinecraftResourceKeyAdapter().key(item).resourceId();
            replaceDeficit(resourceId, units, deficitReason);
        } catch (RuntimeException unavailable) {
            replaceDeficit("minecraft:unknown_item", units, deficitReason);
        }
    }

    private void replaceDeficit(String resourceId, int units, String deficitReason) {
        int boundedUnits = Math.max(1, Math.min(1_000_000, units));
        String boundedReason = bounded(deficitReason);
        for (int index = 0; index < deficits.size(); index++) {
            if (deficits.get(index).resourceId().equals(resourceId)) {
                deficits.set(index, new SchematicBuildOutcome.Deficit(resourceId, boundedUnits, boundedReason));
                return;
            }
        }
        if (deficits.size() < SchematicBuildOutcome.MAX_DEFICITS) {
            deficits.add(new SchematicBuildOutcome.Deficit(resourceId, boundedUnits, boundedReason));
        }
    }

    /** Receipt provenance stays in the existing checkpoint; retention is derived from frozen geometry. */
    private List<BlockPos> permanentFoundationPositions() {
        return SchematicScaffoldFeasibility.permanentFoundationPositions(
                cells.stream().map(PlannedCell::target).toList(), plannedScaffoldSupports);
    }

    private List<BlockPos> temporaryScaffoldPositions() {
        Set<BlockPos> foundation = new HashSet<>(permanentFoundationPositions());
        return ownedScaffold.stream().filter(position -> !foundation.contains(position)).toList();
    }

    private List<BlockPos> finalizedStructurePositions() {
        List<BlockPos> positions = new ArrayList<>(cells.stream().map(PlannedCell::target).toList());
        positions.addAll(permanentFoundationPositions());
        return List.copyOf(positions);
    }

    private boolean verifyPermanentFoundation() {
        for (BlockPos target : permanentFoundationPositions()) {
            if (!loaded(target)) {
                reason = "chunk_unloaded";
                return false;
            }
            if (!permanentFoundationMatches(target, controller.getWorld().getBlockState(target),
                    ownedScaffold.contains(target), settledReceipts,
                    identity -> scaffoldIdentityBelongsToFrozenPlan(identity, target))
                    || controller.getWorld().getBlockEntity(target) != null
                    || protectedByOther(target)) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "scaffold_receipt_drift");
                return false;
            }
        }
        return true;
    }

    /** Historical placement alone cannot authorize a missing, replaced, cleaned, or unowned foundation. */
    static boolean permanentFoundationMatches(
            BlockPos target, BlockState observed, boolean owned,
            List<SchematicBuildCheckpoint.UnitReceipt> receipts,
            Predicate<SchematicBuildCheckpoint.ScaffoldSupportIdentity> frozenIdentity) {
        if (!owned || !Blocks.DIRT.defaultBlockState().equals(observed)) return false;
        for (int index = receipts.size() - 1; index >= 0; index--) {
            SchematicBuildCheckpoint.UnitReceipt receipt = receipts.get(index);
            if (!receipt.target().equals(target) || !receipt.worldApplied()) continue;
            SchematicBuildCheckpoint.ScaffoldSupportIdentity identity = receipt.scaffoldSupport();
            return identity != null && frozenIdentity.test(identity)
                    && receipt.unitId().equals(identity.unitId())
                    && receipt.beforeFingerprint().equals(stateFingerprint(Blocks.AIR.defaultBlockState()))
                    && receipt.afterFingerprint().equals(stateFingerprint(Blocks.DIRT.defaultBlockState()));
        }
        return false;
    }

    private boolean startScaffoldCleanup() {
        BlockPos target = temporaryScaffoldPositions().stream().max(Comparator.comparingInt((BlockPos position) -> position.getY())
                .thenComparingInt(position -> position.getX()).thenComparingInt(position -> position.getZ())).orElse(null);
        if (target == null) return false;
        if (!loaded(target)) {
            reason = "chunk_unloaded";
            return true;
        }
        BlockState observed = controller.getWorld().getBlockState(target);
        if (observed.isAir()) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                    "scaffold_cleanup_receipt_drift");
            return false;
        }
        if (!observed.is(Blocks.DIRT)) {
            finish(SchematicBuildOutcome.Status.PARTIAL, "scaffold_replaced");
            return false;
        }
        SchematicBuildCheckpoint.ScaffoldSupportIdentity identity = scaffoldPlacementIdentity(target);
        if (identity == null) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "scaffold_cleanup_receipt_identity_missing");
            return false;
        }
        if (!scaffoldCleanupSafe(target)) {
            finish(SchematicBuildOutcome.Status.PARTIAL, "scaffold_cleanup_unsafe");
            return false;
        }
        if (!declareLeaseMutation(target)) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, leaseFailureReason);
            return false;
        }
        activeChildKind = ChildKind.CLEAN_SCAFFOLD;
        activeCell = null;
        activeScaffoldCleanupIdentity = identity;
        beginStep("clean_scaffold_" + encodePosition(target));
        activeChild = new BreakSchematicBlockTask(target, observed, Direction.UP, operationId,
                state -> state.is(Blocks.DIRT) && ownedScaffold.contains(target),
                interactionPolicy(), faults, activeAttemptId);
        return true;
    }

    private void commit() {
        // Cleanup/storage may span ticks. Re-prove the complete structure at the actual commit fence.
        if (!scanLivePlan() || repairPlan.hasUnloaded()) return;
        if (!repairPlan.finalExact()) {
            phase = Phase.RECONCILE;
            return;
        }
        if (!verifyPermanentFoundation()) return;
        // A durable COMMIT_PENDING marker proves only that the final verification passed.  It
        // does not prove that the soft protection write completed, so keep the two fences
        // separate across recovery and fault probes.
        waypointSoftCommitSucceeded = false;
        waypointPromotionConfirmed = waypointData != null
                && waypointData.activity() == StructureWaypointData.Activity.COMPLETE;
        waypointPromotionPending = false;
        checkpoint = checkpoint(true);
        try {
            faults.at(SchematicFaultPoint.BEFORE_COMMIT_MARKER, UUID.randomUUID());
            if (!waypointRegistered || waypointAccess == null || waypointId == null || waypointData == null) {
                throw new IllegalStateException("structure waypoint is not bound");
            }
            if (waypointData.activity() != StructureWaypointData.Activity.COMMIT_PENDING
                    && waypointData.activity() != StructureWaypointData.Activity.COMPLETE) {
                WaypointMutationResult marker = StructureWaypointService.markCommitPending(
                        waypointAccess,
                        waypointId,
                        waypointData,
                        cells.size(),
                        controller.getWorld().getGameTime(),
                        orientedHash);
                noteWaypointMutation(marker);
                if (!acceptedWaypointMutation(marker) || marker.current() == null
                        || marker.current().structureData() == null) {
                    throw new IllegalStateException(waypointFailureToken(marker));
                }
                waypointRecord = marker.current();
                waypointData = waypointRecord.structureData();
            }
            // The root checkpoint is a retry fence in addition to the durable waypoint marker.
            // Persisting it after the waypoint CAS means a checkpoint failure cannot erase the
            // COMMIT_PENDING authority needed by the next recovery attempt.
            policy.checkpointStore().persist(checkpoint);
            faults.at(SchematicFaultPoint.AFTER_COMMIT_MARKER, checkpoint.attemptId());
            faults.at(SchematicFaultPoint.BEFORE_SOFT_COMMIT, checkpoint.attemptId());
            PlayerPlacedBlockStore finalizedStore = PlayerPlacedBlockStore.get();
            if (finalizedStore == null) throw new IllegalStateException("protection store unavailable");
            finalizedStore.commitFinalizedBuildDurably(
                    dimensionId,
                    finalizedStructurePositions(),
                    temporaryScaffoldPositions(),
                    temporaryStorageCells);
            policy.finalizedProtection().commit(finalizedStructurePositions());
            // The physical/soft commit is now durable for this root.  Any subsequent failure is
            // a promotion degradation, never a reason to report that the world was uncommitted.
            waypointSoftCommitSucceeded = true;
            waypointPromotionPending = !waypointPromotionConfirmed;
            faults.at(SchematicFaultPoint.AFTER_SOFT_COMMIT, checkpoint.attemptId());
            faults.at(SchematicFaultPoint.BEFORE_PROMOTION, checkpoint.attemptId());
            if (waypointData.activity() == StructureWaypointData.Activity.COMMIT_PENDING) {
                WaypointMutationResult promotion = StructureWaypointService.finishStructure(
                        waypointAccess,
                        waypointId,
                        waypointData,
                        controller.getWorld().getGameTime(),
                        orientedHash);
                noteWaypointMutation(promotion);
                if (!acceptedWaypointMutation(promotion) || promotion.current() == null
                        || promotion.current().structureData() == null) {
                    throw new IllegalStateException(waypointFailureToken(promotion));
                }
                waypointRecord = promotion.current();
                waypointData = waypointRecord.structureData();
                waypointPromotionConfirmed = true;
                waypointPromotionPending = false;
            } else if (waypointData.activity() == StructureWaypointData.Activity.COMPLETE) {
                // A reconstructed root may observe the already-promoted record before retrying
                // the idempotent soft commit.  Preserve that confirmed inference.
                waypointPromotionConfirmed = true;
                waypointPromotionPending = false;
            }
            faults.at(SchematicFaultPoint.AFTER_PROMOTION, checkpoint.attemptId());
            finish(SchematicBuildOutcome.Status.SUCCESS,
                    waypointPromotionPending
                            ? "waypoint_promotion_pending"
                            : waypointIndexDegraded() ? "complete_index_degraded" : "complete");
        } catch (SchematicFaultPoint.InjectedFault fault) {
            finishCommitFailure(fault.point().token());
        } catch (Exception unavailable) {
            finishCommitFailure("commit_persistence_failed");
        }
    }

    /** Resolve a commit exception without erasing a successful physical/soft commit. */
    private void finishCommitFailure(String failureToken) {
        if (statusAfterCommitFault(waypointSoftCommitSucceeded, waypointPromotionConfirmed)
                == SchematicBuildOutcome.Status.SUCCESS) {
            finish(SchematicBuildOutcome.Status.SUCCESS,
                    waypointPromotionPending
                            ? "waypoint_promotion_pending"
                            : waypointIndexDegraded() ? "complete_index_degraded" : "complete");
            return;
        }
        finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, failureToken);
    }

    private CompletionStage<Boolean> persistPlacementObstruction() {
        checkpoint = checkpoint(false);
        if (!persistCheckpoint() || placementCheckpointPublisher == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(false);
        }
        if (placementObstruction.waiting() && !placementObstructionFeedbackEmitted) {
            placementObstructionFeedbackEmitted = true;
            try {
                controller.reportAgenticProgress(SchematicFeedback.obstructionWaitingPlayer(), true);
            } catch (RuntimeException ignored) {
                // Delivery cannot invalidate the saved collision budget.
            }
            try {
                AiConversationFeedback.deferInfo(controller, SchematicFeedback.obstructionWaitingModel());
            } catch (RuntimeException ignored) {
                // The bounded terminal outcome still reports the final obstruction result.
            }
        }
        return placementCheckpointPublisher.publish();
    }

    private boolean placementEffectsPermitted() {
        return !terminal && !transientCheckpointPrepared && deferredTerminalStatus == null
                && deferredKeyedTerminalStatus == null
                && System.currentTimeMillis() < policy.hardDeadlineEpochMs()
                && activeTicks < policy.activeTickBudget()
                && placementCheckpointPublisher != null && placementCheckpointPublisher.permitsEffects();
    }

    private boolean waitForPlacementObstruction(BlockPos target, BlockState desired) {
        try {
            SchematicPlacementObstruction.Recovery recovery = placementObstruction.tick(
                    controller, target, desired, true, this::persistPlacementObstruction,
                    this::placementEffectsPermitted);
            // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe planner guard result; private publication fields are unsampled.
            debugStallGuard = recovery.waiting() ? recovery.reason() : "clear";
            // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
            if (!recovery.waiting()) return false;
            reason = recovery.reason();
            placementObstructionMovement = recovery.movement();
            if (recovery.failed()) {
                finish(mapChildFailure(recovery.reason()), recovery.reason());
            }
            return true;
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.UNSAFE, "placement_obstruction_unavailable");
            return true;
        }
    }

    private SchematicBuildOutcome.Status mapChildFailure(String childReason) {
        if (childReason == null) return SchematicBuildOutcome.Status.INTERNAL_FAILURE;
        if (SchematicPlacementObstruction.TIMEOUT.equals(childReason)) return SchematicBuildOutcome.Status.TIMEOUT;
        if (SchematicPlacementObstruction.PERSISTENCE_FAILURE.equals(childReason)) {
            return SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
        }
        if (childReason.contains("world_applied") || childReason.contains("world_without")) {
            return SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
        }
        if (childReason.contains("debit_without")) {
            return SchematicBuildOutcome.Status.RESOURCE_DEFICIT;
        }
        if (childReason.contains("receipt") || childReason.contains("persist")) {
            return SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
        }
        if (childReason.contains("material") || childReason.contains("item")) return SchematicBuildOutcome.Status.RESOURCE_DEFICIT;
        if (childReason.contains("protected") || childReason.contains("foreign")) return SchematicBuildOutcome.Status.FOREIGN_CONFLICT;
        if (childReason.contains("payload")) return SchematicBuildOutcome.Status.UNSAFE;
        if (childReason.contains("unsafe")) return SchematicBuildOutcome.Status.UNSAFE;
        if (childReason.contains("chunk") || childReason.contains("dimension")) return SchematicBuildOutcome.Status.UNLOADED;
        return SchematicBuildOutcome.Status.PARTIAL;
    }

    private boolean preflightGeometry() {
        for (PlannedCell cell : cells) {
            if (!loaded(cell.target())) { reason = "chunk_unloaded"; return false; }
            VanillaPlacementRecipeResolver.Resolution resolution =
                    new VanillaPlacementRecipeResolver().resolve(cell.desired());
            if (!resolution.supported()) {
                reason = "unsupported_block_family";
                return false;
            }
            if (!resolution.recipe().recipeId().equals(cell.source().recipeId())) {
                reason = "recipe_identity_mismatch";
                return false;
            }
            if (!payloadContractValid(cell.source().payload())) {
                reason = "unsupported_payload_policy";
                return false;
            }
            if (cell.source().payload() != null
                    && policy.payloadRuntime() == PlaceSchematicUnitTask.PayloadRuntime.NONE) {
                reason = "NORTH".equals(rotationToken)
                        ? "payload_bridge_unavailable" : "payload_rotation_bridge_unavailable";
                return false;
            }
        }
        for (BlockPos position : requiredAir) {
            if (!loaded(position)) { reason = "chunk_unloaded"; return false; }
        }
        for (BlockPos position : actionClearance) {
            if (!loaded(position)) { reason = "chunk_unloaded"; return false; }
        }
        return true;
    }

    private boolean entryValidated() {
        // SchematicCatalogEntry validates and freezes its blueprint in its constructor.  There is
        // no second mutable validation flag for the task to reinterpret.
        return true;
    }

    private boolean acquireLease() {
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        if (store == null) {
            leaseFailureReason = "hard_lease_unavailable";
            return false;
        }
        PlayerPlacedBlockStore.LeaseResult result;
        try {
            if (hardLease == null) {
                result = store.acquireHardLease(
                        operationId, dimensionId, leaseProtectedCells, declaredLeaseMutations);
            } else {
                result = store.acquireHardLease(hardLease);
            }
        } catch (RuntimeException invalidLease) {
            leaseFailureReason = "hard_lease_invalid";
            return false;
        }
        if (!result.acquired()) {
            leaseFailureReason = result.status() == PlayerPlacedBlockStore.LeaseStatus.OVERLAP
                    ? "hard_lease_overlap" : "hard_lease_invalid";
            return false;
        }
        hardLease = result.lease();
        leaseHeld = true;
        leaseFailureReason = "hard_lease_acquired";
        return true;
    }

    private void releaseLease() {
        if (!leaseHeld) return;
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        if (store != null) store.releaseHardLease(operationId);
        leaseHeld = false;
    }

    /** Keep pathing/manual helpers from touching blocks outside this root's declared lease. */
    private void pushProtectionBehaviour() {
        if (protectionBehaviourPushed || controller == null) return;
        protectionBehaviourPushed = true;
        controller.getBehaviour().push();
        controller.getBehaviour().avoidBlockPlacing(position ->
                protectedByOther(position) || !leaseAllowsMutation(position));
        controller.getBehaviour().avoidBlockBreaking(position ->
                protectedByOther(position) || !leaseAllowsMutation(position));
    }

    private void popProtectionBehaviour() {
        if (!protectionBehaviourPushed || controller == null) return;
        protectionBehaviourPushed = false;
        controller.getBehaviour().pop();
    }

    /** Releases only this root's legacy reservations; never clears another task's chain claims. */
    private void releaseMaterialReservations() {
        if (materialsReleased) return;
        materialsReleased = true;
        if (policy.freeBuilding()) return;
        MaterialReservationService ledger = policy.materialReservations();
        if (ledger == null || ledger.mode() != MaterialReservationService.Mode.LEGACY_AGGREGATE) return;
        for (MaterialLine line : shoppingList) {
            if (line.reservedUnits > 0) {
                ledger.release(line.item, line.reservedUnits);
                line.reservedUnits = 0;
            }
        }
    }

    private void addLeaseCell(BlockPos position, boolean declared) {
        BlockPos immutable = Objects.requireNonNull(position, "lease position").immutable();
        leaseProtectedCells.add(immutable);
        if (declared) declaredLeaseMutations.add(immutable);
    }

    private void restoreTemporaryStorageLeaseCells(SchematicBuildCheckpoint restored) {
        for (String encoded : restored.temporaryStorageState()) {
            if (!encoded.startsWith("storage:")) continue;
            BlockPos position = decodePosition(encoded.substring("storage:".length()));
            temporaryStorageCells.add(position);
            addLeaseCell(position, true);
        }
    }

    /** Expands the hard lease only at the exact point a scaffold/cleanup write is about to occur. */
    private boolean declareLeaseMutation(BlockPos position) {
        BlockPos immutable = Objects.requireNonNull(position, "lease mutation").immutable();
        if (declaredLeaseMutations.contains(immutable)) return true;
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        if (!leaseHeld || store == null) {
            leaseFailureReason = "hard_lease_unavailable";
            return false;
        }
        leaseProtectedCells.add(immutable);
        declaredLeaseMutations.add(immutable);
        // PlayerPlacedBlockStore exposes an immutable lease identity.  Rotate this root's own
        // lease at the declaration fence; another operation can only win the tiny gap by taking
        // the newly protected cell, in which case reacquisition fails closed before any write.
        store.releaseHardLease(operationId);
        leaseHeld = false;
        PlayerPlacedBlockStore.LeaseResult result = store.acquireHardLease(
                operationId, dimensionId, leaseProtectedCells, declaredLeaseMutations);
        if (result.acquired()) {
            hardLease = result.lease();
            leaseHeld = true;
            return true;
        }
        declaredLeaseMutations.remove(immutable);
        leaseProtectedCells.remove(immutable);
        PlayerPlacedBlockStore.LeaseResult rollback = store.acquireHardLease(
                operationId, dimensionId, leaseProtectedCells, declaredLeaseMutations);
        if (rollback.acquired()) {
            hardLease = rollback.lease();
            leaseHeld = true;
        }
        leaseFailureReason = result.status() == PlayerPlacedBlockStore.LeaseStatus.OVERLAP
                ? "hard_lease_overlap" : "hard_lease_invalid";
        return false;
    }

    /** Resolve the operation's EllieGPS lease and bind the exact same-ID structure record. */
    private boolean bindStructureWaypoint() {
        EllieGPSRouter.RouteResult route;
        try {
            EllieGPSRouter router = EllieGPSRouter.forServer(controller.getWorld().getServer());
            route = waypointScope == null ? router.resolve(controller) : router.resolveScope(waypointScope);
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_route_failed");
            return false;
        }
        if (route.unavailable()) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_route_unavailable");
            return false;
        }
        waypointAccess = route.access();
        waypointScope = waypointAccess.scope();
        BlockPos navigationAnchor = navigationAnchorWorld();
        boolean registeredNewBuild = false;
        try {
            WaypointRecord current = waypointAccess.byPosition(dimensionId, navigationAnchor);
            if (current == null) {
                if (checkpoint != null) {
                    finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_missing");
                    return false;
                }
                if (mode != OperationMode.NEW_BUILD) {
                    finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "structure_waypoint_missing");
                    return false;
                }
                StructureWaypointData initial = initialWaypointData();
                WaypointRecord candidate = StructureWaypointService.newInProgressRecord(
                        dimensionId, navigationAnchor, initial,
                        controller.getWorld().getGameTime(), WaypointRecord.ORIGIN_BOT_PLACED);
                WaypointMutationResult mutation = StructureWaypointService.registerInProgress(
                        waypointAccess, candidate);
                noteWaypointMutation(mutation);
                if (!acceptedWaypointMutation(mutation) || mutation.current() == null) {
                    finish(waypointFailureStatus(mutation), waypointFailureToken(mutation));
                    return false;
                }
                current = mutation.current();
                registeredNewBuild = true;
            }
            if (!bindExistingWaypoint(current)) return false;
            waypointRegistered = true;
            if (registeredNewBuild) emitTrackingStartedFeedback(navigationAnchor);
            return true;
        } catch (EllieGPSAccess.RuntimeClosedException closed) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_runtime_closed");
            return false;
        } catch (RuntimeException unavailable) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_bind_failed");
            return false;
        }
    }

    private void emitTrackingStartedFeedback(BlockPos navigationAnchor) {
        if (trackingStartedFeedbackEmitted || controller == null) return;
        trackingStartedFeedbackEmitted = true;
        try {
            controller.reportAgenticProgress(
                    SchematicFeedback.trackingStartedPlayer(catalogEntry, navigationAnchor), true);
        } catch (RuntimeException ignored) {
            // Feedback cannot change the accepted waypoint authority or the root outcome.
        }
        try {
            AiConversationFeedback.deferInfo(
                    controller, SchematicFeedback.trackingStartedModel(catalogEntry, navigationAnchor));
        } catch (RuntimeException ignored) {
            // Conversation delivery is best effort; the bounded player milestone remains authoritative.
        }
        emitTrackingIndexDegradedFeedback(navigationAnchor);
    }

    private void emitTrackingIndexDegradedFeedback(BlockPos navigationAnchor) {
        if (!waypointIndexDegraded || trackingIndexDegradedFeedbackEmitted || controller == null) return;
        trackingIndexDegradedFeedbackEmitted = true;
        try {
            controller.reportAgenticProgress(
                    SchematicFeedback.trackingIndexDegradedPlayer(navigationAnchor), true);
        } catch (RuntimeException ignored) {
            // The indexed record remains the durable authority even if this note is unavailable.
        }
    }

    private boolean bindExistingWaypoint(WaypointRecord current) {
        if (current == null || !dimensionId.equals(current.dimension)
                || !WaypointTypes.IN_PROGRESS_BUILD.equals(current.type)
                && !WaypointTypes.MY_STRUCTURE.equals(current.type)) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "structure_waypoint_conflict");
            return false;
        }
        StructureWaypointData data = current.structureData();
        if (!waypointDesignMatches(data)) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "structure_waypoint_identity_mismatch");
            return false;
        }
        if (mode == OperationMode.NEW_BUILD) {
            boolean completedRecovery = checkpoint != null
                    && WaypointTypes.MY_STRUCTURE.equals(current.type)
                    && data.activity() == StructureWaypointData.Activity.COMPLETE;
            if ((!WaypointTypes.IN_PROGRESS_BUILD.equals(current.type)
                    && !completedRecovery)
                    || data.operationMode() != StructureWaypointData.OperationMode.NEW_BUILD
                    || !operationId.toString().equals(data.lastOperationId())) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "structure_waypoint_conflict");
                return false;
            }
        } else if (WaypointTypes.MY_STRUCTURE.equals(current.type)) {
            if (data.activity() != StructureWaypointData.Activity.COMPLETE) {
                finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "structure_waypoint_conflict");
                return false;
            }
        } else if (data.operationMode() != StructureWaypointData.OperationMode.MANUAL_REPAIR
                || !operationId.toString().equals(data.lastOperationId())) {
            finish(SchematicBuildOutcome.Status.FOREIGN_CONFLICT, "structure_waypoint_conflict");
            return false;
        }
        waypointRecord = current;
        waypointId = current.id;
        waypointData = data;
        frozenWaypointType = current.type;
        frozenWaypointIdentity = current.id;
        frozenWaypointProgress = data.activity().name().toLowerCase();
        finalObservedFingerprint = data.lastObservedFingerprintSha256();
        return true;
    }

    private StructureWaypointData initialWaypointData() {
        return new StructureWaypointData(
                catalogEntry.schematicId(),
                catalogEntry.semanticRevision(),
                semanticHash,
                orientedHash,
                catalogEntry.canonicalName(),
                catalogEntry.playerNameKey(),
                catalogEntry.shortDescriptions().inProgress(),
                catalogEntry.shortDescriptionKeys().inProgress(),
                operationId.toString(),
                StructureWaypointData.OperationMode.NEW_BUILD,
                StructureWaypointData.Activity.ACTIVE,
                coordinates(origin),
                coordinates(navigationAnchorWorld()),
                waypointBoundsMin(),
                waypointBoundsMax(),
                waypointDimensions(),
                cardinalRotation(rotationToken).name(),
                cells.size(),
                0,
                controller.getWorld().getGameTime(),
                EMPTY_SHA256,
                StructureWaypointService.NONE_REASON);
    }

    private StructureWaypointData expectedWaypointIdentityData() {
        return new StructureWaypointData(
                catalogEntry.schematicId(),
                catalogEntry.semanticRevision(),
                semanticHash,
                orientedHash,
                catalogEntry.canonicalName(),
                catalogEntry.playerNameKey(),
                catalogEntry.shortDescriptions().inProgress(),
                catalogEntry.shortDescriptionKeys().inProgress(),
                operationId.toString(),
                mode == OperationMode.NEW_BUILD
                        ? StructureWaypointData.OperationMode.NEW_BUILD
                        : StructureWaypointData.OperationMode.MANUAL_REPAIR,
                StructureWaypointData.Activity.ACTIVE,
                coordinates(origin),
                coordinates(navigationAnchorWorld()),
                waypointBoundsMin(),
                waypointBoundsMax(),
                waypointDimensions(),
                cardinalRotation(rotationToken).name(),
                cells.size(),
                0,
                0L,
                EMPTY_SHA256,
                StructureWaypointService.NONE_REASON);
    }

    private boolean waypointDesignMatches(StructureWaypointData candidate) {
        return candidate != null && candidate.isSupportedVersion()
                && new StructureWaypointService.StructureIdentity(expectedWaypointIdentityData()).matches(candidate);
    }

    private BlockPos navigationAnchorWorld() {
        SchematicBlueprint.Point anchor = blueprint.navigationAnchor();
        return origin.offset(rotate(new BlockPos(anchor.x(), anchor.y(), anchor.z()), rotationToken));
    }

    private int[] coordinates(BlockPos position) {
        return new int[] {position.getX(), position.getY(), position.getZ()};
    }

    private int[] waypointDimensions() {
        SchematicBlueprint.Dimensions dimensions = blueprint.dimensions().rotated(cardinalRotation(rotationToken));
        return new int[] {dimensions.width(), dimensions.height(), dimensions.depth()};
    }

    private int[] waypointBoundsMin() {
        return waypointBounds(false);
    }

    private int[] waypointBoundsMax() {
        return waypointBounds(true);
    }

    private int[] waypointBounds(boolean maximum) {
        int x = maximum ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        int y = maximum ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        int z = maximum ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        for (PlannedCell cell : cells) {
            BlockPos target = cell.target();
            if (maximum) {
                x = Math.max(x, target.getX());
                y = Math.max(y, target.getY());
                z = Math.max(z, target.getZ());
            } else {
                x = Math.min(x, target.getX());
                y = Math.min(y, target.getY());
                z = Math.min(z, target.getZ());
            }
        }
        return new int[] {x, y, z};
    }

    private static boolean acceptedWaypointMutation(WaypointMutationResult mutation) {
        if (mutation == null) return false;
        return switch (mutation.status()) {
            case COMMITTED, COMMITTED_INDEX_DEGRADED, NO_CHANGE, NO_CHANGE_INDEX_DEGRADED -> true;
            default -> false;
        };
    }

    private void noteWaypointMutation(WaypointMutationResult mutation) {
        if (mutation != null
                && (mutation.status() == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED
                || mutation.status() == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED)) {
            boolean newlyDegraded = !waypointIndexDegraded;
            waypointIndexDegraded = true;
            if (newlyDegraded && controller != null) {
                try {
                    AiConversationFeedback.deferInfo(controller,
                            SchematicFeedback.trackingIndexDegradedModel(navigationAnchorWorld()));
                } catch (RuntimeException ignored) {
                    // The bounded model note is best effort; the degradation token is durable.
                }
            }
            emitTrackingIndexDegradedFeedback(navigationAnchorWorld());
        }
    }

    private boolean waypointIndexDegraded() {
        return waypointIndexDegraded;
    }

    private List<String> terminalDegradationTokens() {
        Set<String> tokens = new LinkedHashSet<>(
                successDegradationTokens(waypointPromotionPending, waypointIndexDegraded()));
        tokens.addAll(temporaryStorageDegradations);
        if (placementObstruction.nudgeReserved()) tokens.add(SchematicPlacementObstruction.NUDGE_RESERVED);
        if (!temporaryStorageCells.isEmpty()) tokens.add("storage_residue");
        return List.copyOf(tokens);
    }

    private static String waypointFailureToken(WaypointMutationResult mutation) {
        if (mutation == null) return "structure_waypoint_mutation_failed";
        return switch (mutation.status()) {
            case NOT_FOUND, NOT_FOUND_INDEX_DEGRADED -> "structure_waypoint_missing";
            case REJECTED_TYPE_CONFLICT, REJECTED_TARGET_CONFLICT -> "structure_waypoint_conflict";
            case FAILED_STORE_UNAVAILABLE -> "structure_waypoint_store_unavailable";
            case FAILED_JSON_COMMIT -> "structure_waypoint_persist_failed";
            default -> "structure_waypoint_mutation_failed";
        };
    }

    private static SchematicBuildOutcome.Status waypointFailureStatus(WaypointMutationResult mutation) {
        if (mutation == null) return SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
        return switch (mutation.status()) {
            case NOT_FOUND, NOT_FOUND_INDEX_DEGRADED,
                    REJECTED_TYPE_CONFLICT, REJECTED_TARGET_CONFLICT ->
                    SchematicBuildOutcome.Status.FOREIGN_CONFLICT;
            default -> SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
        };
    }

    private boolean persistCheckpoint() {
        if (checkpoint == null || terminal) return true;
        try {
            faults.at(SchematicFaultPoint.BEFORE_CHECKPOINT_PERSIST, checkpoint.attemptId());
            policy.checkpointStore().persist(checkpoint);
            faults.at(SchematicFaultPoint.AFTER_CHECKPOINT_PERSIST, checkpoint.attemptId());
            if (recoveredPending != null) pendingCheckpointDurablyAdmitted = true;
            return true;
        } catch (SchematicFaultPoint.InjectedFault fault) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, fault.point().token());
            return false;
        } catch (Exception unavailable) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "checkpoint_persistence_failed");
            return false;
        }
    }

    private List<String> shoppingStateTokens() {
        return shoppingList.stream()
                .map(line -> line.resourceId + ":" + line.requiredUnits + ":"
                        + line.reservedUnits + ":" + line.verifiedDebitedUnits)
                .toList();
    }

    private List<String> claimStateTokens() {
        return shoppingList.stream()
                .map(line -> "claim:" + line.resourceId + ":" + line.requiredUnits)
                .toList();
    }

    private List<String> custodyStateTokens() {
        List<String> state = new ArrayList<>(shoppingList.stream()
                .map(line -> "owner_inventory:" + line.resourceId + ":" + line.verifiedDebitedUnits)
                .toList());
        // Explicit operation runtime extension; it never contributes material custody or credit.
        state.add(placementObstruction.checkpointToken());
        return List.copyOf(state);
    }

    private final class TemporaryStorageCheckpointAuthority
            implements TemporaryStorageRuntime.CheckpointAuthority {
        @Override
        public long allocateRecoverySequence(
                UUID requestedOperation,
                UUID siteId,
                int partSequence,
                UUID demandId,
                TemporaryStoragePlan.ScanDirection direction) {
            if (!operationId.equals(requestedOperation) || siteId == null || demandId == null
                    || direction == null || partSequence < 0) return -1L;
            if (storageRecoverySequence == Long.MAX_VALUE) return -1L;
            return ++storageRecoverySequence;
        }

        @Override
        public boolean persistProposal(TemporaryStorageRuntime.TransferProposal proposal) {
            return transferProposalOwned(proposal) && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean acknowledge(TemporaryStorageRuntime.TransferProposal proposal) {
            return transferProposalOwned(proposal) && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean appendSettlementAndNext(TemporaryStorageRuntime.SettlementProposal proposal) {
            if (proposal == null || !operationId.equals(proposal.settled().operationId())
                    || temporaryStorage == null) return false;
            TemporaryStorageRuntime.StorageSettlementSnapshot snapshot =
                    temporaryStorage.preparedSettlementSnapshot().orElse(null);
            if (snapshot == null || !snapshot.settlement().equals(proposal)
                    || (activeStorageSettlementSnapshot != null
                    && !activeStorageSettlementSnapshot.equals(snapshot))) return false;
            SchematicTemporaryStorageCheckpointStore.TicketReference reference;
            if (pendingTemporaryStorageReference != null) {
                if (!pendingTemporaryStorageReferenceDurablyAcknowledged) return false;
                reference = pendingTemporaryStorageReference;
            } else {
                reference = temporaryStorageReference;
            }
            if (reference == null) return false;
            TemporaryStorageRuntime.StorageSettlementTicket ticket =
                    temporaryStorage.preparedSettlementTicket().orElse(null);
            return ticket != null && ticket.equals(
                    TemporaryStorageRuntime.StorageSettlementTicket.forSnapshot(
                            snapshot, reference));
        }

        @Override
        public boolean persistRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            return removalProposalOwned(proposal) && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean acknowledgeRemoval(TemporaryStorageRuntime.RemovalProposal proposal) {
            return removalProposalOwned(proposal) && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean appendRemovalSettlement(
                TemporaryStorageRuntime.RemovalProposal proposal,
                List<UUID> receiptKeys) {
            return removalProposalOwned(proposal) && receiptKeys != null
                    && proposal.receiptKeys().equals(receiptKeys)
                    && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean appendRemovalDeleteEffect(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            return removalObservationOwned(observation) && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean acknowledgeRemovalDeletion(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            return removalObservationOwned(observation) && persistTemporaryStorageAuthorityFence();
        }

        @Override
        public boolean restoreProposal(TemporaryStorageRuntime.TransferProposal proposal) {
            return transferProposalOwned(proposal);
        }

        @Override
        public boolean restoreAcknowledgement(TemporaryStorageRuntime.TransferProposal proposal) {
            return transferProposalOwned(proposal);
        }

        @Override
        public boolean restoreSettlement(TemporaryStorageRuntime.SettlementProposal proposal) {
            return proposal != null && operationId.equals(proposal.settled().operationId());
        }

        @Override
        public boolean restoreRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            return removalProposalOwned(proposal);
        }

        @Override
        public boolean restoreRemovalAcknowledgement(
                TemporaryStorageRuntime.RemovalProposal proposal) {
            return removalProposalOwned(proposal);
        }

        @Override
        public boolean restoreRemovalSettlement(
                TemporaryStorageRuntime.RemovalProposal proposal,
                List<UUID> receiptKeys) {
            return removalProposalOwned(proposal) && receiptKeys != null
                    && proposal.receiptKeys().equals(receiptKeys);
        }

        @Override
        public boolean restoreRemovalDeleteEffect(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            return removalObservationOwned(observation);
        }

        @Override
        public boolean restoreRemovalDeletionAcknowledgement(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            return removalObservationOwned(observation);
        }

        @Override
        public boolean restoreSettledTransfer(
                TemporaryStoragePlan.SettledTransfer settled,
                ResourceReceipt receipt) {
            return settled != null && receipt != null
                    && operationId.equals(settled.operationId())
                    && settled.outerReceiptId().equals(receipt.receiptId());
        }

        private boolean transferProposalOwned(TemporaryStorageRuntime.TransferProposal proposal) {
            return proposal != null && operationId.equals(proposal.pending().operationId());
        }

        private boolean removalProposalOwned(TemporaryStorageRuntime.RemovalProposal proposal) {
            return proposal != null && operationId.equals(proposal.operationId());
        }

        private boolean removalObservationOwned(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            return observation != null && removalProposalOwned(observation.proposal());
        }
    }

    private boolean persistTemporaryStorageAuthorityFence() {
        if (!persistTemporaryStorageSidecar()) return false;
        checkpoint = checkpoint(false);
        return persistCheckpoint();
    }

    private List<String> temporaryStorageStateTokens() {
        List<String> values = new ArrayList<>();
        temporaryStorageCells.stream()
                .map(position -> "storage:" + encodePosition(position))
                .forEach(values::add);
        values.add("storage_stage:" + storageStage.name().toLowerCase(java.util.Locale.ROOT));
        values.add("storage_chests:" + storageChestUnits);
        values.add("storage_sequence:" + storageRecoverySequence);
        values.add("storage_demand_sequence:" + storageDemandSequence);
        temporaryStorageDegradations.stream()
                .map(value -> "storage_degradation:" + value)
                .forEach(values::add);
        if (temporaryStorage != null) {
            byte[] encoded = temporaryStorage.checkpoint().toJson().toString()
                    .getBytes(StandardCharsets.UTF_8);
            if (encoded.length < 1 || encoded.length > MAX_STORAGE_CHECKPOINT_BYTES) {
                throw new IllegalStateException("temporary storage checkpoint is out of bounds");
            }
            String base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(encoded);
            int chunks = (base64.length() + STORAGE_CHECKPOINT_CHUNK_CHARS - 1)
                    / STORAGE_CHECKPOINT_CHUNK_CHARS;
            for (int index = 0; index < chunks; index++) {
                int start = index * STORAGE_CHECKPOINT_CHUNK_CHARS;
                int end = Math.min(base64.length(), start + STORAGE_CHECKPOINT_CHUNK_CHARS);
                values.add(String.format(java.util.Locale.ROOT, "storagecp:%06d:%s",
                        index, base64.substring(start, end)));
            }
        }
        return List.copyOf(values);
    }

    private SchematicBuildCheckpoint checkpoint(boolean commitPending) {
        SchematicBuildCheckpoint.PendingReceipt pending = pendingReceiptForCheckpoint();
        if (pending == null) pending = recoveredPending;
        return new SchematicBuildCheckpoint(
                SchematicBuildCheckpoint.CURRENT_VERSION,
                operationId,
                mode,
                phase,
                dimensionId,
                origin,
                rotationToken,
                dimensionsToken,
                catalogRevision,
                catalogGeneration,
                payloadHash,
                semanticHash,
                orientedHash,
                finalObservedFingerprint,
                waypointId == null ? "waypoint:unbound" : waypointId,
                 waypointData == null ? frozenWaypointType : frozenWaypointType,
                frozenWaypointIdentity,
                waypointData == null ? frozenWaypointProgress : waypointData.activity().name().toLowerCase(),
                frozenSettingsToken,
                policyAuthorityToken,
                shoppingStateTokens(),
                claimStateTokens(),
                custodyStateTokens(),
                temporaryStorageStateTokens(),
                "callback:" + operationId,
                terminalSettlementPending ? "terminal:pending" : "terminal:durable",
                List.copyOf(frozenActionPlanTokens),
                plannedScaffoldSupports.stream().map(SchematicBuildTask::encodePosition).toList(),
                scaffoldPlanFrozenEmpty,
                admissionComplete,
                prestateClearPlan.closureDigest(),
                activeStepId,
                activeAttemptId,
                Math.min(cursor, SchematicBuildCheckpoint.MAX_RECEIPTS),
                repairPass,
                noProgressRepeats,
                policy.hardDeadlineEpochMs(),
                Math.max(0L, policy.activeTickBudget() - activeTicks),
                settledReceipts,
                pending,
                ownedScaffold.stream().map(SchematicBuildTask::encodePosition).toList(),
                plannedScaffoldSupports.stream().map(SchematicBuildTask::encodePosition).toList(),
                commitPending);
    }

    private SchematicBuildCheckpoint checkpointForCurrentRoot() {
        return checkpoint == null ? null : new SchematicBuildCheckpoint(
                SchematicBuildCheckpoint.CURRENT_VERSION, operationId, mode, checkpoint.phase(), dimensionId,
                origin, rotationToken, dimensionsToken, catalogRevision, catalogGeneration, payloadHash,
                semanticHash, orientedHash, finalObservedFingerprint, waypointId == null
                        ? checkpoint.waypointId() : waypointId,
                checkpoint.waypointType(), checkpoint.waypointIdentity(), checkpoint.waypointProgress(),
                 checkpoint.frozenSettingsToken(), checkpoint.policyAuthorityToken(),
                 checkpoint.shoppingState(), checkpoint.claimState(), checkpoint.custodyState(),
                 checkpoint.temporaryStorageState(), checkpoint.callbackSettlementAuthority(),
                 checkpoint.terminalSettlementAuthority(), List.copyOf(frozenActionPlanTokens),
                 plannedScaffoldSupports.stream().map(SchematicBuildTask::encodePosition).toList(),
                 scaffoldPlanFrozenEmpty,
                 admissionComplete,
                 prestateClearPlan.closureDigest(),
                 checkpoint.activeStepId(), checkpoint.attemptId(), checkpoint.cursor(),
                 checkpoint.repairPass(), checkpoint.noProgressRepeats(),
                 checkpoint.hardDeadlineEpochMs(), checkpoint.remainingActiveTickBudget(),
                 checkpoint.settledReceipts(), checkpoint.pendingReceipt(), checkpoint.ownedScaffold(),
                 checkpoint.plannedScaffold(),
                 checkpoint.commitPending());
    }

    private void restoreCheckpoint(SchematicBuildCheckpoint restored) {
        phase = restored.commitPending() ? Phase.COMMIT : normalizeRestoredMaterialPhase(restored.phase());
        boolean legacyClosure = "clear:legacy".equals(restored.prestateClosureDigest())
                || "clear:recovered".equals(restored.prestateClosureDigest());
        if (legacyClosure) {
            admissionComplete = false;
            if (phase == Phase.PRESTATE_CLEAR) phase = Phase.RECONCILE;
        } else if (!prestateClearPlan.closureDigest().equals(restored.prestateClosureDigest())) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "prestate_closure_digest_mismatch");
            return;
        }
        if (!legacyClosure) admissionComplete = restored.admissionComplete();
        if (phase == Phase.PRESTATE_CLEAR && !admissionComplete) phase = Phase.RECONCILE;
        catalogGeneration = restored.catalogGeneration();
        frozenWaypointType = restored.waypointType();
        frozenWaypointIdentity = restored.waypointIdentity();
        frozenWaypointProgress = restored.waypointProgress();
        frozenSettingsToken = restored.frozenSettingsToken();
        policyAuthorityToken = restored.policyAuthorityToken();
        finalObservedFingerprint = restored.finalObservedFingerprint();
        frozenActionPlanTokens.clear();
        frozenActionPlanTokens.addAll(restored.actionPlan());
        activeStepId = restored.activeStepId();
        activeAttemptId = restored.attemptId();
        // A transient restart of this exact root retains its pending live continuation. A newly
        // reconstructed root restores only the durable spent reservation, never a candidate.
        if (!placementObstruction.hasState()) placementObstruction.restore(restored.custodyState());
        cursor = restored.cursor();
        repairPass = restored.repairPass();
        noProgressRepeats = restored.noProgressRepeats();
        activeTicks = Math.max(0L, policy.activeTickBudget() - restored.remainingActiveTickBudget());
        settledReceipts.clear();
        settledReceipts.addAll(restored.settledReceipts());
        ownedPositions.clear();
        ownedScaffold.clear();
        for (String encoded : restored.ownedScaffold()) ownedScaffold.add(decodePosition(encoded));
        plannedScaffoldSupports.clear();
        for (String encoded : restored.plannedScaffold()) plannedScaffoldSupports.add(decodePosition(encoded));
        temporaryStorageCells.clear();
        temporaryStorageDegradations.clear();
        StringBuilder storageCheckpoint = new StringBuilder();
        try {
            for (String encoded : restored.temporaryStorageState()) {
                if (encoded.startsWith("storage:")) {
                    temporaryStorageCells.add(decodePosition(encoded.substring("storage:".length())));
                } else if (encoded.startsWith("storage_stage:")) {
                    storageStage = StorageStage.valueOf(encoded.substring("storage_stage:".length())
                            .toUpperCase(java.util.Locale.ROOT));
                } else if (encoded.startsWith("storage_chests:")) {
                    storageChestUnits = Integer.parseInt(encoded.substring("storage_chests:".length()));
                } else if (encoded.startsWith("storage_sequence:")) {
                    storageRecoverySequence = Long.parseLong(
                            encoded.substring("storage_sequence:".length()));
                } else if (encoded.startsWith("storage_demand_sequence:")) {
                    storageDemandSequence = Long.parseLong(
                            encoded.substring("storage_demand_sequence:".length()));
                } else if (encoded.startsWith("storage_degradation:")) {
                    temporaryStorageDegradations.add(
                            encoded.substring("storage_degradation:".length()));
                } else if (encoded.startsWith("storagecp:")) {
                    int separator = encoded.indexOf(':', "storagecp:".length());
                    if (separator < 0) {
                        throw new IllegalArgumentException("invalid storage checkpoint chunk");
                    }
                    storageCheckpoint.append(encoded.substring(separator + 1));
                }
            }
            if (!storageCheckpoint.isEmpty()) {
                byte[] json = Base64.getUrlDecoder().decode(storageCheckpoint.toString());
                if (json.length < 1 || json.length > MAX_STORAGE_CHECKPOINT_BYTES) {
                    throw new IllegalArgumentException("temporary storage checkpoint is out of bounds");
                }
                MinecraftTemporaryStorageAdapter.Checkpoint storage =
                        MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(
                                JsonParser.parseString(new String(json, StandardCharsets.UTF_8)));
                temporaryStorage = MinecraftTemporaryStorageFactory.resume(storage,
                        new MinecraftTemporaryStorageFactory.Config(
                                controller, waypointAccess, PlayerPlacedBlockStore.get(), operationId,
                                new TemporaryStorageCheckpointAuthority()),
                        policy.hardDeadlineEpochMs());
                temporaryStoragePlacement = temporaryStorage.frozenPlacementPlan();
                if (!temporaryStorage.acknowledgeDurableCheckpoint(storage)) {
                    throw new IllegalArgumentException("temporary storage durable checkpoint rejected");
                }
                resumeTicketedTemporaryStorageSettlement();
            } else if (!temporaryStorageCells.isEmpty()) {
                throw new IllegalArgumentException("temporary storage checkpoint is missing");
            }
        } catch (RuntimeException invalidStorage) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                    "temporary_storage_checkpoint_invalid");
            return;
        }
        scaffoldPlanFrozenEmpty = restored.scaffoldPlanFrozenEmpty();
        scaffoldPlanFrozen = scaffoldPlanFrozenEmpty || !plannedScaffoldSupports.isEmpty()
                || !restored.actionPlan().isEmpty();
        for (SchematicBuildCheckpoint.UnitReceipt receipt : settledReceipts) {
            String unitId = receipt.unitId();
            if (receipt.scaffoldSupport() == null
                    && !unitId.startsWith("scaffold_") && !unitId.startsWith("clean_scaffold_")) {
                ownedPositions.add(receipt.target());
            }
        }
        recoveredPending = restored.pendingReceipt();
        pendingCheckpointDurablyAdmitted = recoveredPending != null;
    }

    /** Persist a bounded activity transition while retaining the frozen structure identity. */
    private boolean updateWaypointActivity(StructureWaypointData.Activity activity, String reasonToken) {
        if (!waypointRegistered || waypointAccess == null || waypointId == null || waypointData == null
                || waypointData.activity() == StructureWaypointData.Activity.COMMIT_PENDING
                || waypointData.activity() == StructureWaypointData.Activity.COMPLETE) {
            return true;
        }
        try {
            WaypointMutationResult mutation = StructureWaypointService.updateActivity(
                    waypointAccess,
                    waypointId,
                    waypointData,
                    activity,
                    Math.min(completedUnitCount(), waypointData.plannedLogicalUnitCount()),
                    controller == null || controller.getWorld() == null
                            ? waypointData.lastVerifiedGameTime() : controller.getWorld().getGameTime(),
                    waypointData.lastObservedFingerprintSha256(),
                    bounded(reasonToken));
            noteWaypointMutation(mutation);
            if (acceptedWaypointMutation(mutation) && mutation.current() != null
                    && mutation.current().structureData() != null) {
                waypointRecord = mutation.current();
                waypointData = waypointRecord.structureData();
            }
            return acceptedWaypointMutation(mutation);
        } catch (RuntimeException ignored) {
            // The primary task outcome remains authoritative; a closed or failed index must not
            // cause a second callback or erase a COMMIT_PENDING fence.
            return false;
        }
    }

    /** Delete only an untouched provisional NEW_BUILD record; any effect keeps an audit trail. */
    private void deleteUntouchedProvisionalWaypoint() {
        if (mode != OperationMode.NEW_BUILD || !waypointRegistered || waypointAccess == null
                || waypointId == null || waypointData == null
                || waypointData.operationMode() != StructureWaypointData.OperationMode.NEW_BUILD
                || waypointData.activity() == StructureWaypointData.Activity.COMMIT_PENDING
                || activeChild != null || !settledReceipts.isEmpty()
                || !ownedPositions.isEmpty() || !ownedScaffold.isEmpty() || recoveredPending != null) {
            return;
        }
        try {
            WaypointMutationResult deletion = waypointAccess.delete(waypointId);
            noteWaypointMutation(deletion);
            if (acceptedWaypointMutation(deletion)
                    || deletion.status() == WaypointMutationStatus.NOT_FOUND
                    || deletion.status() == WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED) {
                waypointRegistered = false;
                waypointRecord = null;
                waypointData = null;
                waypointId = null;
            }
        } catch (RuntimeException ignored) {
            // Retain the in-progress record when deletion cannot be durably confirmed.
        }
    }

    private SchematicBuildTruth terminalTruth(
            SchematicBuildOutcome.Status status,
            String reasonToken,
            int completed,
            List<String> residue,
            List<String> degradation) {
        int cleared = (int) settledReceipts.stream()
                .filter(receipt -> receipt.closureMember() != null && receipt.worldApplied())
                .map(SchematicBuildCheckpoint.UnitReceipt::target).distinct().count();
        int scaffold = (int) settledReceipts.stream()
                .filter(receipt -> receipt.scaffoldSupport() != null && receipt.worldApplied()
                        && receipt.afterFingerprint().equals(
                        stateFingerprint(Blocks.DIRT.defaultBlockState())))
                .map(SchematicBuildCheckpoint.UnitReceipt::target).distinct().count();
        int placed = (int) cells.stream().filter(this::hasSettledFinalReceipt).count();
        boolean mutationOccurred = cleared > 0 || scaffold > 0 || placed > 0
                || residue.stream().anyMatch(token -> token.startsWith("storage:"));
        boolean success = status == SchematicBuildOutcome.Status.SUCCESS
                || status == SchematicBuildOutcome.Status.ALREADY_INTACT;
        boolean repairEligible = !success && mutationOccurred && admissionComplete
                && waypointId != null && frozenSiteReference != null;
        SchematicBuildTruth.Status typedStatus = SchematicBuildTruth.Status.valueOf(status.name());
        SchematicBuildTruth.RepairTarget repairTarget = repairEligible
                ? new SchematicBuildTruth.RepairTarget(
                waypointId, dimensionId,
                new SchematicBuildTruth.Coordinate(origin.getX(), origin.getY(), origin.getZ()),
                rotationToken)
                : null;
        boolean footprintLoaded = controller != null && controller.getWorld() != null
                && cells.stream().allMatch(cell -> loaded(cell.target()))
                && prestateClearPlan.entries().stream().allMatch(entry -> loaded(entry.position()));
        return new SchematicBuildTruth(
                operationId,
                RecoveryIds.semanticId("playerengine:schematic_terminal_truth", operationId.toString()),
                typedStatus,
                SchematicBuildTruth.causeFor(typedStatus, reasonToken),
                reasonToken,
                SchematicBuildTruth.ownerFor(reasonToken),
                SchematicBuildTruth.Mode.valueOf(mode.name()),
                dimensionId,
                new SchematicBuildTruth.Coordinate(origin.getX(), origin.getY(), origin.getZ()),
                rotationToken,
                new SchematicBuildTruth.ReviewedStructure(
                        catalogEntry.canonicalName(), catalogEntry.playerNameKey(), catalogRevision,
                        catalogGeneration, payloadHash, semanticHash, orientedHash),
                mutationOccurred,
                cleared,
                placed,
                scaffold,
                completed,
                cells.size(),
                residue,
                degradation,
                repairEligible,
                repairTarget,
                SchematicBuildTruth.waitFor(
                        typedStatus, reasonToken, Math.max(0L, activeTicks), 0L, footprintLoaded));
    }

    /** Read-only terminal snapshot used when the durable coordinator owns external cancellation. */
    public SchematicBuildTruth previewTerminalTruth(
            SchematicBuildOutcome.Status status,
            String reasonToken,
            UUID deliveryId) {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(deliveryId, "deliveryId");
        List<String> residue = new ArrayList<>(SchematicBuildOutcome.MAX_TOKENS);
        temporaryScaffoldPositions().stream().limit(SchematicBuildOutcome.MAX_TOKENS)
                .map(position -> "scaffold:" + encodePosition(position))
                .forEach(residue::add);
        temporaryStorageCells.stream()
                .limit(Math.max(0, SchematicBuildOutcome.MAX_TOKENS - residue.size()))
                .map(position -> "storage:" + encodePosition(position))
                .forEach(residue::add);
        return terminalTruth(status, bounded(reasonToken), completedUnitCount(),
                List.copyOf(residue), terminalDegradationTokens()).withDeliveryId(deliveryId);
    }

    /**
     * Closes the physical-effect boundary, admits any in-flight intent, reconciles it from live
     * state, and only then exposes terminal truth to the durable coordinator.
     */
    public SchematicBuildTruth prepareExternalTerminalTruth(
            SchematicBuildOutcome.Status status,
            String reasonToken,
            UUID deliveryId) {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(deliveryId, "deliveryId");
        if (controller == null || controller.getWorld() == null) return null;
        try {
            controller.getBaritone().getPathingBehavior().forceCancel();
            controller.getBaritone().getInputOverrideHandler().clearAllKeys();
            controller.getInputControls().release(
                    com.player2.playerengine.automaton.api.utils.input.Input.CLICK_LEFT);
            controller.getInputControls().release(
                    com.player2.playerengine.automaton.api.utils.input.Input.CLICK_RIGHT);
        } catch (RuntimeException unavailable) {
            return null;
        }
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            place.settlePendingTransition();
            if (place.isFinished()) settleChild();
            else if (!capturePendingChildBeforeTerminal()) return null;
        } else if (activeChild instanceof BreakSchematicBlockTask broken) {
            broken.settlePendingTransition();
            if (broken.isFinished()) settleChild();
            else if (!capturePendingChildBeforeTerminal()) return null;
        }
        if (terminal) {
            return outcome == null ? null : outcome.truth().withDeliveryId(deliveryId);
        }
        if (recoveredPending != null) {
            if (!capturePendingChildBeforeTerminal() || !reconcileRecoveredPending()
                    || recoveredPending != null || terminal) return null;
        }
        return previewTerminalTruth(status, reasonToken, deliveryId);
    }

    private void finish(SchematicBuildOutcome.Status status, String reasonToken) {
        if (terminal) return;
        placementObstruction.cancel();
        placementObstructionMovement = null;
        if (!keyedTerminalAdmission(status, reasonToken)) return;
        if (deferredTerminalStatus != null) return;
        if (!capturePendingChildBeforeTerminal()) {
            // A post-intent effect has no terminal authority until its checkpoint is durably
            // admitted. Retain the first requested outcome and retry from the root tick; no lease,
            // material, custody, or callback cleanup is allowed on this path.
            deferredTerminalStatus = Objects.requireNonNull(status, "status");
            deferredTerminalReason = bounded(reasonToken);
            if (pendingTerminalRetryAt <= pendingTerminalRetryClock) {
                schedulePendingCheckpointRetry(deferredTerminalReason);
            }
            return;
        }
        terminal = true;
        successful = status == SchematicBuildOutcome.Status.SUCCESS
                || status == SchematicBuildOutcome.Status.ALREADY_INTACT;
        phase = Phase.TERMINAL;
        reason = bounded(reasonToken);
        if (status != SchematicBuildOutcome.Status.SUCCESS
                && status != SchematicBuildOutcome.Status.ALREADY_INTACT) {
            deleteUntouchedProvisionalWaypoint();
            if (waypointRegistered && waypointData != null
                    && waypointData.activity() != StructureWaypointData.Activity.COMMIT_PENDING
                    && waypointData.activity() != StructureWaypointData.Activity.COMPLETE) {
                updateWaypointActivity(
                        status == SchematicBuildOutcome.Status.CANCELLED
                                ? StructureWaypointData.Activity.CANCELLED
                                : StructureWaypointData.Activity.FAILED,
                        reason);
            }
        }
        if (checkpointAuthority != null) {
            // The manager's terminal CAS is the release fence.  A task terminal flag is only a
            // decision; it cannot release the hard lease, claim-backed materials, custody, or the
            // callback while the durable ticket is still completing.
            terminalSettlementPending = true;
        } else if (activeChild != null && activeChild.hasStarted()
                && !activeChild.stopped() && !childFinished(activeChild)) {
            releaseLeaseWhenChildrenStop = true;
            releaseMaterialsWhenChildrenStop = true;
        } else {
            releaseLease();
            releaseMaterialReservations();
        }
        int completed = completedUnitCount();
        List<String> residue = new ArrayList<>(SchematicBuildOutcome.MAX_TOKENS);
        temporaryScaffoldPositions().stream().limit(SchematicBuildOutcome.MAX_TOKENS)
                .map(position -> "scaffold:" + encodePosition(position))
                .forEach(residue::add);
        temporaryStorageCells.stream()
                .limit(Math.max(0, SchematicBuildOutcome.MAX_TOKENS - residue.size()))
                .map(position -> "storage:" + encodePosition(position))
                .forEach(residue::add);
        if (waypointData != null) {
            finalObservedFingerprint = waypointData.lastObservedFingerprintSha256();
            frozenWaypointProgress = waypointData.activity().name().toLowerCase();
        }
        List<String> degradation = terminalDegradationTokens();
        SchematicBuildTruth truth = terminalTruth(
                status, reason, completed, List.copyOf(residue), degradation);
        outcome = new SchematicBuildOutcome(operationId, mode, status, reason, dimensionId, origin,
                rotationToken, catalogRevision, catalogGeneration, payloadHash, semanticHash, orientedHash,
                finalObservedFingerprint, finalWaypointCategory(), completed, cells.size(),
                List.copyOf(deficits),
                List.copyOf(residue),
                degradation,
                truth);
        if (checkpointAuthority == null && callbackFired.compareAndSet(false, true)) {
            try {
                faults.at(SchematicFaultPoint.BEFORE_CALLBACK, UUID.randomUUID());
                callback.accept(outcome);
                faults.at(SchematicFaultPoint.AFTER_CALLBACK, operationId);
            } catch (SchematicFaultPoint.InjectedFault ignored) {
                // Callback ownership remains consumed exactly once even when its fault probe fires.
            } catch (RuntimeException ignored) {
                // Completion consumers cannot change the already committed typed outcome.
            }
        }
    }

    /** A terminal decision is not observable until the exact keyed child is durably settled. */
    private boolean keyedTerminalAdmission(
            SchematicBuildOutcome.Status status, String reasonToken) {
        if (checkpointAuthority == null) return true;
        if (keyedActiveChild == null && (activeChild == null || checkpointAuthority == null)) return true;
        if (keyedActiveChild == null) {
            deferredKeyedTerminalStatus = freezeTerminalDecision(deferredKeyedTerminalStatus, status);
            deferredKeyedTerminalReason = bounded(reasonToken);
            return false;
        }
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.SETTLED) return true;
        if (deferredKeyedTerminalStatus == null) {
            deferredKeyedTerminalStatus = freezeTerminalDecision(deferredKeyedTerminalStatus, status);
            deferredKeyedTerminalReason = bounded(reasonToken);
        }
        if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) {
            keyedActiveChild.markEffectQuiesced();
        } else if (keyedActiveChild.state() == SchematicBuildKeyedStepExecutor.State.AUTHORIZED
                && (activeChild == null || !activeChild.hasStarted()
                || activeChild.stopped() || childFinished(activeChild))) {
            keyedActiveChild.markEffectStarted();
            keyedActiveChild.markEffectQuiesced();
        }
        return false;
    }

    /** Called by the manager only after its durable terminal settlement and claim release. */
    public void acknowledgeDurableTerminalSettlement() {
        if (!terminal || checkpointAuthority == null || !terminalSettlementPending) return;
        if (keyedActiveChild != null
                && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) return;
        terminalSettlementPending = false;
        releaseLeaseWhenChildrenStop = false;
        releaseMaterialsWhenChildrenStop = false;
        releaseLease();
        releaseMaterialReservations();
        popProtectionBehaviour();
        // Immutable content-addressed snapshots are inert once the terminal root no longer
        // references them; bounded world-save maintenance may reclaim them later.
        if (callbackFired.compareAndSet(false, true)) {
            try {
                faults.at(SchematicFaultPoint.BEFORE_CALLBACK, UUID.randomUUID());
                callback.accept(outcome);
                faults.at(SchematicFaultPoint.AFTER_CALLBACK, operationId);
            } catch (SchematicFaultPoint.InjectedFault ignored) {
                // Callback ownership remains consumed exactly once even when its fault probe fires.
            } catch (RuntimeException ignored) {
                // Completion consumers cannot change the already committed typed outcome.
            }
        }
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        if (terminal || cause == null) return false;
        placementObstruction.pause();
        placementObstructionMovement = null;
        if (keyedActiveChild != null && activeChild != null
                && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED
                && checkpointAuthority != null) {
            return prepareKeyedTransientPause();
        }
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            place.settlePendingTransition();
            if (place.isFinished()) {
                settleChild();
                if (terminal) return false;
            } else {
                recoveredPending = place.checkpointPending(nextReceiptSequence(),
                                activeCell == null ? activeStepId : activeCell.unitId())
                        .map(pending -> activeChildKind == ChildKind.SCAFFOLD
                                ? withScaffoldSupportIdentity(pending) : pending)
                        .orElse(recoveredPending);
            }
            activeChild = null;
            activeCell = null;
            activeMaterialLine = null;
            activeScaffoldAction = null;
            activeScaffoldPathIndex = -1;
            activeScaffoldCleanupIdentity = null;
            activeChildKind = ChildKind.NONE;
        } else if (activeChild instanceof BreakSchematicBlockTask broken) {
            broken.settlePendingTransition();
            if (broken.isFinished()) {
                settleChild();
                if (terminal) return false;
            } else {
                recoveredPending = broken.checkpointPending(nextReceiptSequence(), activeStepId)
                        .map(pending -> activeChildKind == ChildKind.BREAK_PRESTATE
                                ? withPrestateClosureIdentity(pending)
                                : activeChildKind == ChildKind.CLEAN_SCAFFOLD
                                ? withScaffoldCleanupIdentity(pending) : pending)
                        .orElse(recoveredPending);
            }
            activeChild = null;
            activeCell = null;
            activeMaterialLine = null;
            activeScaffoldCleanupIdentity = null;
            activeChildKind = ChildKind.NONE;
        }
        if (activeChild instanceof ResourceTask gather && !childFinished(gather)) {
            // ResourceTask has no world/item receipt owned by this root.  Drop the disposable
            // gather child at the interruption fence and reconstruct its absolute target from the
            // frozen line plus live inventory on the next root tick.
            activeChild = null;
            activeCell = null;
            activeMaterialLine = null;
            activeChildKind = ChildKind.NONE;
            activeStepId = "root";
            activeAttemptId = UUID.randomUUID();
        }
        if (childFinished(activeChild)) {
            settleChild();
            if (terminal) return false;
            activeChild = null;
            activeCell = null;
            activeChildKind = ChildKind.NONE;
        }
        try {
            if (controller != null) controller.getBaritone().getPathingBehavior().forceCancel();
        } catch (RuntimeException ignored) {
            // The child still receives its own input cleanup in Task.interrupt().
        }
        if (waypointData != null && waypointData.activity() == StructureWaypointData.Activity.ACTIVE
                && !updateWaypointActivity(StructureWaypointData.Activity.INTERRUPTED, "transient_interrupted")) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_progress_failed");
            if (deferredTerminalStatus != null && !terminal) {
                // Keep the detached root resumable while the pending effect retries its durable
                // admission; returning false would make Task.interrupt() reap it permanently.
                transientCheckpointPrepared = true;
                return true;
            }
            return false;
        }
        if (recoveredPending == null) {
            activeStepId = "root";
            activeAttemptId = UUID.randomUUID();
        }
        phase = Phase.RECONCILE;
        checkpoint = checkpoint(false);
        if (!persistCheckpoint()) {
            if (deferredTerminalStatus != null && !terminal) {
                // The in-memory pending receipt remains owned by this same root and is retried on
                // resume.  No child/lease/material cleanup is authorized before admission.
                transientCheckpointPrepared = true;
                return true;
            }
            return false;
        }
        transientCheckpointPrepared = true;
        return true;
    }

    /** Retains the installed root/child identity while a scheduler-owned pause quiesces inputs. */
    private boolean prepareKeyedTransientPause() {
        SchematicBuildKeyedStepExecutor.State state = keyedActiveChild.state();
        if (state == SchematicBuildKeyedStepExecutor.State.AUTHORIZED) {
            // The intent is durable but no physical effect crossed the fence; resume the same child.
            keyedChildPausedBeforeEffect = true;
        } else if (state == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT) {
            keyedActiveChild.markEffectQuiesced();
            keyedChildPausedBeforeEffect = false;
        }
        if (activeChild instanceof PlaceSchematicUnitTask place) {
            recoveredPending = place.checkpointPending(nextReceiptSequence(),
                            activeCell == null ? activeStepId : activeCell.unitId())
                    .map(pending -> activeChildKind == ChildKind.SCAFFOLD
                            ? withScaffoldSupportIdentity(pending) : pending)
                    .orElse(recoveredPending);
        } else if (activeChild instanceof BreakSchematicBlockTask broken) {
            recoveredPending = broken.checkpointPending(nextReceiptSequence(), activeStepId)
                    .map(pending -> activeChildKind == ChildKind.BREAK_PRESTATE
                            ? withPrestateClosureIdentity(pending)
                            : activeChildKind == ChildKind.CLEAN_SCAFFOLD
                            ? withScaffoldCleanupIdentity(pending) : pending)
                    .orElse(recoveredPending);
        }
        try {
            if (controller != null) controller.getBaritone().getPathingBehavior().forceCancel();
        } catch (RuntimeException ignored) {
            // Child interruption still performs its own input cleanup.
        }
        if (waypointData != null && waypointData.activity() == StructureWaypointData.Activity.ACTIVE
                && !updateWaypointActivity(StructureWaypointData.Activity.INTERRUPTED, "transient_interrupted")) {
            finish(SchematicBuildOutcome.Status.PERSISTENCE_FAILURE, "structure_waypoint_progress_failed");
            transientCheckpointPrepared = true;
            return true;
        }
        phase = Phase.RECONCILE;
        checkpoint = checkpoint(false);
        if (!persistCheckpoint()) {
            // Keep the same root and keyed child; the next resume retries the durable fence.
            transientCheckpointPrepared = true;
            return true;
        }
        transientCheckpointPrepared = true;
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        if (!terminal) finish(SchematicBuildOutcome.Status.CANCELLED, "transient_resume_abandoned");
    }

    @Override
    public void afterChildrenStopped() {
        if (controller != null) {
            try {
                controller.getInputControls().release(com.player2.playerengine.automaton.api.utils.input.Input.CLICK_LEFT);
                controller.getInputControls().release(com.player2.playerengine.automaton.api.utils.input.Input.CLICK_RIGHT);
            } catch (RuntimeException ignored) {
                // Runner shutdown may already have detached input controls.
            }
        }
        if (releaseLeaseWhenChildrenStop) {
            releaseLeaseWhenChildrenStop = false;
            releaseLease();
        }
        if (releaseMaterialsWhenChildrenStop) {
            releaseMaterialsWhenChildrenStop = false;
            releaseMaterialReservations();
        }
        popProtectionBehaviour();
    }

    @Override
    protected void onStop(Task interruptTask) {
        afterChildrenStopped();
        if (!terminal && !transientCheckpointPrepared) {
            finish(SchematicBuildOutcome.Status.CANCELLED,
                    interruptTask == null ? "cancelled_operator" : "replaced_terminal");
        }
    }

    @Override public boolean isFinished() { return terminal; }
    @Override public boolean isTerminal() { return terminal; }
    @Override public boolean isSuccessful() { return terminal && successful; }
    @Override public String controlledReason() { return reason; }
    public Optional<SchematicBuildOutcome> outcome() { return Optional.ofNullable(outcome); }
    public UUID operationId() { return operationId; }
    public OperationMode operationMode() { return mode; }
    public Phase phase() { return phase; }
    public BlockPos origin() { return origin; }
    public String rotationToken() { return rotationToken; }
    public String catalogRevision() { return catalogRevision; }
    public Optional<SchematicBuildCheckpoint> checkpoint() { return Optional.ofNullable(checkpoint); }
    public List<BlockPos> plannedPositions() { return cells.stream().map(PlannedCell::target).toList(); }
    public String payloadHash() { return payloadHash; }
    public String semanticHash() { return semanticHash; }
    public String orientedHash() { return orientedHash; }
    public String dimensionsToken() { return dimensionsToken; }
    public String catalogGeneration() { return catalogGeneration; }
    public String finalObservedFingerprint() { return finalObservedFingerprint; }
    public String finalWaypointCategory() {
        if (waypointData != null) return waypointData.activity().name().toLowerCase();
        return frozenWaypointType;
    }

    /**
     * Conservative, deterministic material demand used to authenticate command admission.  The
     * live root later narrows this to its exact non-exact scan; admission must still own a complete
     * claim set and therefore never under-claim a reviewed placement unit.
     */
    public record MaterialDemand(ResourceKey exactKey, int units) {
        public MaterialDemand {
            Objects.requireNonNull(exactKey, "exactKey");
            if (units < 1 || units > MAX_CELLS) {
                throw new IllegalArgumentException("material demand out of bounds");
            }
        }

        public String resourceId() {
            return exactKey.resourceId();
        }
    }

    public static List<MaterialDemand> productionMaterialDemands(SchematicCatalogEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Map<ResourceKey, Integer> totals = new java.util.TreeMap<>();
        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        for (SchematicBlueprint.Cell source : entry.blueprint().cells()) {
            BlockState desired;
            try {
                desired = stateOf(source);
            } catch (RuntimeException invalid) {
                continue;
            }
            if (VanillaPlacementRecipeResolver.isSecondaryState(desired)) continue;
            VanillaPlacementRecipeResolver.PlacementInputDemand demand =
                    resolver.admissionInputDemand(desired).orElse(null);
            if (demand == null) continue;
            for (ItemStack input : demand.inputs()) {
                if (input == null || input.isEmpty() || input.getCount() < 1) continue;
                totals.merge(keys.key(input), input.getCount(), Math::addExact);
            }
        }
        // The frozen temporary-storage plan may require at most two independent single chests.
        // Claiming the bounded bootstrap stock up front keeps that later world mutation under the
        // same durable material authority; unused claim units are simply released at settlement.
        totals.merge(keys.key(Items.CHEST), 2, Math::addExact);
        return totals.entrySet().stream()
                .map(entryValue -> new MaterialDemand(entryValue.getKey(), entryValue.getValue()))
                .toList();
    }

    /** Binds the command-selected scaffold/action plan before the first durable effect. */
    public void bindFrozenSitePlan(SchematicScaffoldFeasibility.Plan plan) {
        Objects.requireNonNull(plan, "scaffold plan");
        if (!plan.feasible()) throw new IllegalArgumentException("site scaffold plan is not feasible");
        if (activeChild != null || leaseHeld || !settledReceipts.isEmpty()) {
            throw new IllegalStateException("site scaffold plan is already in effect");
        }
        Set<BlockPos> incoming = new LinkedHashSet<>(plan.dirtPositions());
        if (scaffoldPlanFrozen && (!incoming.equals(plannedScaffoldSupports)
                || plan.dirtPositions().isEmpty() != scaffoldPlanFrozenEmpty)) {
            throw new IllegalStateException("site scaffold plan drift");
        }
        plannedScaffoldSupports.clear();
        plannedScaffoldSupports.addAll(incoming);
        for (BlockPos support : incoming) addLeaseCell(support, false);
        frozenActionPlanTokens.clear();
        for (SchematicScaffoldFeasibility.ActionPlan action : plan.actionPlans()) {
            StringBuilder token = new StringBuilder("action:")
                    .append(encodePosition(action.target()));
            if (!action.supportPath().isEmpty()) {
                token.append(":path:").append(supportPathDigest(action));
            } else {
                token.append(":").append(stateFingerprint(action.desired()));
                if (action.support() != null) {
                    token.append(":support:").append(encodePosition(action.support().clickedPos()));
                } else {
                    token.append(":support:none");
                }
            }
            frozenActionPlanTokens.add(token.toString());
            for (BlockPos footprint : action.footprint()) addLeaseCell(footprint, false);
        }
        scaffoldPlanFrozenEmpty = incoming.isEmpty();
        scaffoldPlanFrozen = true;
        if (checkpoint != null) checkpoint = checkpointForCurrentRoot();
    }

    /** Binds the world-save-owned immutable storage snapshot store before the root can run. */
    public void bindTemporaryStorageCheckpointStore(
            SchematicTemporaryStorageCheckpointStore store) {
        bindTemporaryStorageCheckpointStore(store, null);
    }

    public void bindTemporaryStorageCheckpointStore(
            SchematicTemporaryStorageCheckpointStore store,
            SchematicTemporaryStorageCheckpointStore.TicketReference reference) {
        Objects.requireNonNull(store, "temporary storage checkpoint store");
        if (activeChild != null || leaseHeld || !settledReceipts.isEmpty()) {
            throw new IllegalStateException("temporary storage checkpoint store is already in effect");
        }
        if (temporaryStorageCheckpointStore != null && temporaryStorageCheckpointStore != store) {
            throw new IllegalStateException("temporary storage checkpoint store already bound");
        }
        if (reference != null && !operationId.equals(reference.operationId())) {
            throw new IllegalArgumentException("temporary storage checkpoint operation drift");
        }
        if (temporaryStorageReference != null && reference != null
                && !temporaryStorageReference.equals(reference)) {
            throw new IllegalStateException("temporary storage checkpoint reference already bound");
        }
        temporaryStorageCheckpointStore = store;
        if (reference != null) temporaryStorageReference = reference;
    }

    /** Replays only the tuple named by the durable root ticket; no latest-snapshot scan is allowed. */
    private void resumeTicketedTemporaryStorageSettlement() {
        TemporaryStorageRuntime.StorageSettlementSnapshot snapshot = temporaryStorage == null
                ? null : temporaryStorage.preparedSettlementSnapshot().orElse(null);
        if (snapshot == null) return;
        if (temporaryStorageReference == null
                || !temporaryStorage.commitPreparedStorageSnapshot(
                snapshot, temporaryStorageReference)) {
            throw new IllegalArgumentException("temporary storage settlement ticket is unavailable");
        }
        TemporaryStorageRuntime.StorageSettlementTicket ticket =
                temporaryStorage.preparedSettlementTicket().orElse(null);
        TemporaryStorageRuntime.RuntimeResult settled = ticket == null ? null
                : temporaryStorage.acknowledgePreparedStorageSettlement(ticket);
        if (settled == null || (settled.code() != TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                && settled.code() != TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL)) {
            throw new IllegalArgumentException("temporary storage settlement replay was rejected");
        }
        activeStorageTransferSettlement = settled;
        activeStorageSettlementSnapshot = null;
    }

    /**
     * Binds the create-only sidecar loaded by the production factory. A digest-only checkpoint is
     * never sufficient to reconstruct executable placement geometry after process loss.
     */
    public void bindFrozenSiteAuthority(
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicBuildSiteAuthorityStore.Reference reference) {
        Objects.requireNonNull(authority, "site authority");
        Objects.requireNonNull(reference, "site authority reference");
        SchematicBuildSiteSelectionCodec.validateAgainstCatalog(authority, catalogEntry, orientedHash);
        if (authority.identity().freeBuilding() != policy.freeBuilding()) {
            throw new IllegalArgumentException("schematic site free-building authority drift");
        }
        SchematicBuildSiteAuthorityStore.Key key = reference.key();
        if (!operationId.equals(key.operationId())
                || !payloadHash.equals(key.payloadHash())
                || !orientedHash.equals(key.orientedFingerprint())
                || !authority.identity().policyAuthorityToken().equals(key.policyDigest())
                || !reference.contentDigest().equals(
                sha256Bytes(SchematicBuildSiteSelectionCodec.encode(authority)))) {
            throw new IllegalArgumentException("schematic site authority reference drift");
        }
        SchematicBuildSiteSelector.Selection selection = authority.selection();
        if (!selection.selected() || !origin.equals(selection.origin())
                || !rotationToken.equals(selection.rotationToken())
                || !dimensionsToken.equals(dimensionsOf(authority.dimensions()))) {
            throw new IllegalArgumentException("schematic site authority root drift");
        }
        if (frozenSiteReference != null && (!frozenSiteReference.equals(reference)
                || !frozenSiteAuthority.digest().equals(authority.digest()))) {
            throw new IllegalStateException("schematic site authority already bound");
        }
        if (checkpoint != null
                && !checkpoint.frozenSettingsToken().equals(reference.token())) {
            throw new IllegalArgumentException("checkpoint site authority reference drift");
        }
        Map<BlockPos, SchematicScaffoldFeasibility.ActionPlan> incoming = new HashMap<>();
        for (SchematicScaffoldFeasibility.ActionPlan action
                : selection.scaffoldPlan().actionPlans()) {
            if (incoming.put(action.target(), action) != null) {
                throw new IllegalArgumentException("duplicate frozen action target");
            }
        }
        Set<BlockPos> expectedTargets = cells.stream().map(PlannedCell::target)
                .collect(java.util.stream.Collectors.toSet());
        if (!incoming.keySet().equals(expectedTargets)
                && !(mode == OperationMode.NEW_BUILD
                && SchematicBuildSiteSelector.uninspectedBuild(selection))) {
            throw new IllegalArgumentException("schematic site authority action set drift");
        }
        frozenSiteAuthority = authority;
        frozenSiteReference = reference;
        frozenActionPlans.clear();
        frozenActionPlans.putAll(incoming);
        catalogGeneration = key.catalogGeneration();
        frozenSettingsToken = reference.token();
        policyAuthorityToken = authority.identity().policyAuthorityToken();
        prestateClearPlan = mode == OperationMode.NEW_BUILD
                ? Objects.requireNonNull(selection.prestateClearPlan(), "prestate clear plan")
                : SchematicPrestateClearPlan.none();
        for (SchematicPrestateClearPlan.Entry entry : prestateClearPlan.entries()) {
            addLeaseCell(entry.position(), true);
        }
        bindFrozenSitePlan(selection.scaffoldPlan());
    }

    /** Binds the immutable recovery contract before the manager can capture or execute the root. */
    public void bindRecoverySpec(SchematicBuildRecoveryContract.FrozenSpec frozen) {
        Objects.requireNonNull(frozen, "frozen");
        if (frozenSiteAuthority == null || frozenSiteReference == null
                || !frozen.mode().equals(mode == OperationMode.NEW_BUILD ? "new_build" : "manual_repair")
                || !frozen.payloadHash().equals(payloadHash)
                || !frozen.semanticHash().equals(semanticHash)
                || !frozen.orientedHash().equals(orientedHash)
                || !frozen.catalogGeneration().equals(frozenSiteReference.key().catalogGeneration())
                || !frozen.siteAuthorityDigest().equals(frozenSiteReference.contentDigest())
                || !frozen.dimensionId().equals(dimensionIdForContract())
                || !frozen.origin().equals(new TypedValue.CoordinateValue(
                        frozen.dimensionId(), origin.getX(), origin.getY(), origin.getZ()))
                || !frozen.rotation().equals(rotationToken.toLowerCase(java.util.Locale.ROOT))
                || !frozen.dimensions().wireValue().equals(dimensionsToken)
                || frozen.freeBuilding() != policy.freeBuilding()
                || frozen.ignoreBuildReach() != policy.ignoreBuildReach()
                || frozen.allowDirtScaffold() != policy.allowDirtScaffold()
                || frozen.reach() != (int) Math.ceil(PlaceSchematicUnitTask.DEFAULT_REACH)) {
            throw new IllegalArgumentException("schematic recovery contract drift");
        }
        catalogGeneration = frozen.catalogGeneration();
        dimensionId = frozen.dimensionId();
        frozenWaypointType = frozen.waypointType();
        frozenWaypointIdentity = frozen.waypointId();
        frozenSettingsToken = frozenSiteReference.token();
        policyAuthorityToken = frozenSiteAuthority.identity().policyAuthorityToken();
    }

    private String dimensionIdForContract() {
        if (controller != null && controller.getWorld() != null) {
            return controller.getWorld().dimension().location().toString();
        }
        return checkpoint == null ? "unknown:missing" : checkpoint.dimensionId();
    }

    /** Creates the generic root projection consumed by the recovery manager's durable bridge. */
    @Override
    public SchematicBuildRecoveryProjection captureSchematicRecoveryCheckpoint(
            SchematicBuildRecoveryTask.CaptureRequest request) {
        Objects.requireNonNull(request, "request");
        if (checkpointAuthority == null || !checkpointAuthority.isDurableAuthority()) {
            throw new IllegalStateException("schematic checkpoint authority unavailable");
        }
        bindRecoverySpec(request.frozenSpec());
        RecoveryCheckpoint persisted = request.persistedCheckpoint();
        RecoveryCheckpoint.Phase genericPhase = recoveryProjectionPhase(
                terminal, successful, phase, hasPostClaimOrEffectEvidence());
        Map<String, TypedValue> state = recoveryState(
                request.operationId(), request.executionId(), genericPhase, persisted);
        List<ResourceReceipt> receipts = recoveryReceipts(persisted);
        RecoveryCheckpoint captured = new RecoveryCheckpoint(
                persisted.checkpointId(), persisted.cursor(), persisted.activeStepId(), genericPhase,
                persisted.attemptId(), request.hardDeadlineEpochMs(),
                Math.min(request.remainingActiveTickBudget(),
                        Math.max(0L, policy.activeTickBudget() - activeTicks)),
                SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                SchematicBuildRecoveryContract.CODEC_VERSION, state, receipts);
        List<String> fingerprints = List.of(
                payloadHash, semanticHash, orientedHash, finalObservedFingerprint,
                sha256(frozenWaypointIdentity));
        return new SchematicBuildRecoveryProjection(operationId, request.frozenSpec(), captured,
                receipts, fingerprints, request.materialAuthority());
    }

    /** A local checkpoint alone is not proof that a world/item effect crossed its fence. */
    static RecoveryCheckpoint.Phase recoveryProjectionPhase(
            boolean terminal,
            boolean successful,
            Phase phase,
            boolean hasPostClaimOrEffectEvidence
    ) {
        Objects.requireNonNull(phase, "phase");
        if (terminal) {
            // A failed preflight is a terminal decision, not proof of material custody or a
            // verified construction. Keep its pre-effect boundary for durable failure settlement.
            return !successful && !hasPostClaimOrEffectEvidence
                    ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                    : RecoveryCheckpoint.Phase.COMPLETE;
        }
        if (phase == Phase.COMMIT || phase == Phase.VERIFY) {
            return RecoveryCheckpoint.Phase.VERIFYING;
        }
        boolean mayStillBePreEffect = phase == Phase.PREFLIGHT
                || phase == Phase.FREEZE
                || phase == Phase.RECONCILE
                || phase == Phase.REGISTER_BUILD_WAYPOINT
                || phase == Phase.CLAIM;
        return mayStillBePreEffect && !hasPostClaimOrEffectEvidence
                ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                : RecoveryCheckpoint.Phase.MUTATING;
    }

    private boolean hasPostClaimOrEffectEvidence() {
        boolean materialAuthorityEntered = shoppingList.stream().anyMatch(line ->
                line.reservedUnits > 0 || line.verifiedDebitedUnits > 0)
                || replacementDebitedUnits.values().stream().anyMatch(units -> units > 0);
        boolean storageEntered = temporaryStorage != null
                || (storageStage != StorageStage.NOT_EVALUATED
                && storageStage != StorageStage.NOT_NEEDED);
        return liveKeyedChildHasPostClaimOrEffectEvidence(
                activeChild != null,
                keyedActiveChild == null ? null : keyedActiveChild.state(),
                keyedChildPausedBeforeEffect)
                || recoveredKeyedChild != null
                || recoveredPending != null
                || activeMaterialDebitIntent != null
                || activeMaterialDebitPreparation != null
                || !settledReceipts.isEmpty()
                || !ownedPositions.isEmpty()
                || !ownedScaffold.isEmpty()
                || cursor > 0
                || repairPass > 0
                || materialAuthorityEntered
                || storageEntered;
    }

    /** A keyed child paused before its effect is durable intent, not post-effect evidence. */
    static boolean liveKeyedChildHasPostClaimOrEffectEvidence(
            boolean activeChildPresent,
            SchematicBuildKeyedStepExecutor.State keyedChildState,
            boolean keyedChildPausedBeforeEffect) {
        boolean liveChildPresent = activeChildPresent || keyedChildState != null;
        boolean explicitlyPausedBeforeEffect = keyedChildState
                == SchematicBuildKeyedStepExecutor.State.AUTHORIZED
                && keyedChildPausedBeforeEffect;
        return liveChildPresent && !explicitlyPausedBeforeEffect;
    }

    @Override
    public SchematicBuildRecoveryTask.LiveObservation observeSchematicRecovery(
            SchematicBuildRecoveryTask.ObservationRequest request) {
        Objects.requireNonNull(request, "request");
        if (controller == null || controller.getWorld() == null
                || !request.frozenSpec().dimensionId().equals(
                controller.getWorld().dimension().location().toString())) {
            return SchematicBuildRecoveryTask.LiveObservation.failed("schematic_live_dimension_mismatch");
        }
        long verified = Math.min(cells.size(), Math.max(0, completedUnitCount()));
        return SchematicBuildRecoveryTask.LiveObservation.observed(
                new RecoveryOverlay.ReplayVerifiedRemainder(verified, Math.max(0L, cells.size() - verified)));
    }

    /**
     * Supplies only receipt evidence minted from this exact child attempt.  The physical task's
     * completion flag is deliberately not consulted: a split world/item effect must remain
     * UNKNOWN until its typed receipt or the live reconciler proves one side.
     */
    @Override
    public SchematicBuildRecoveryTask.ChildRecoveryDescriptor childRecoveryDescriptor(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        if (!exactInstalledChildKey(key) || controller == null || controller.getWorld() == null) {
            return null;
        }
        Task physical = physicalChildForEvidence();
        try {
            if (physical instanceof PlaceSchematicUnitTask place) {
                List<BlockPos> footprint = worldFootprint(activeChildKind, place.target(), place.desired());
                String payloadDigest = place.payload() == null ? null
                        : BlockEntityPayloadBridge.semanticPayloadSha256(place.payload());
                String before = worldEffectDigest(footprint, Map.of(), place.payload(), false);
                Map<BlockPos, BlockState> expected = expectedPlacementStates(
                        footprint, place.target(), place.desired());
                String after = worldEffectDigest(footprint, expected, place.payload(), true);
                if (!policy.freeBuilding() && activeMaterialLine != null
                        && policy.materialReservations() != null
                        && policy.materialReservations().mode()
                        == MaterialReservationService.Mode.DURABLE_CLAIMS) {
                    long preDebitExactUnits = countExactInventory(activeMaterialLine.exactKey);
                    if (preDebitExactUnits < place.itemUnits()) return null;
                    return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.worldWithMaterialBaseline(
                            coordinate(place.target()), before, after, payloadDigest,
                            activeMaterialLine.exactKey, preDebitExactUnits);
                }
                return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.world(
                        coordinate(place.target()), before, after, payloadDigest);
            }
            if (physical instanceof BreakSchematicBlockTask broken) {
                if (activeChildKind == ChildKind.BREAK_PRESTATE) {
                    SchematicPrestateClearPlan.Entry entry = prestateClearPlan.entries().stream()
                            .filter(candidate -> candidate.position().equals(broken.target()))
                            .findFirst().orElse(null);
                    SchematicPrestateClearPlan.RemovalClosure closure =
                            entry == null ? null : prestateClosureFor(entry);
                    int memberIndex = closure == null
                            ? -1 : prestateClosureMemberIndex(closure, broken.target());
                    VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                            closure == null ? null
                                    : VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                                    controller.getWorld(), closure, this::loaded);
                    if (entry == null || closure == null || memberIndex < 0
                            || prestateClosurePrefix(closure) != memberIndex
                            || !prestateMutationAuthorized(entry)) return null;
                    PrestateExecutionAuthority authority = prestateExecutionAuthority(
                            dimensionId, closure, memberIndex, proof);
                    if (!authority.target().equals(broken.target())
                            || !authority.executionState().equals(broken.expected())) return null;
                    return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.world(
                            coordinate(broken.target()), authority.descriptorBeforeFingerprint(),
                            authority.receiptAfterFingerprint());
                }
                String before = breakWorldDigest(broken.target(), broken.expected());
                String after = breakWorldDigest(broken.target(), broken.expectedAfterState(), true);
                return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.world(
                        coordinate(broken.target()), before, after);
            }
            if (activeChildKind == ChildKind.PRESTATE_TOOL
                    && activePrestateToolKey != null
                    && activePrestateToolTargetUnits > 0) {
                return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.material(
                        activePrestateToolKey, activePrestateToolTargetUnits);
            }
            if (activeChildKind == ChildKind.GATHER && activeMaterialLine != null) {
                return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.material(
                        activeMaterialLine.exactKey, activeMaterialLine.remainingUnits());
            }
            if (activeChildKind == ChildKind.STORAGE_TRANSFER && activeStorageTransfer != null) {
                return SchematicBuildRecoveryTask.ChildRecoveryDescriptor.storageTransfer();
            }
        } catch (RuntimeException unavailable) {
            return null;
        }
        return null;
    }

    @Override
    public SchematicBuildRecoveryTask.ChildEvidence childReceiptEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        if (!exactInstalledChildKey(key)) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        SchematicBuildRecoveryTask.ChildEvidence cached = keyedEvidence.get(key);
        if (cached != null) return cached;
        SchematicBuildRecoveryTask.ChildEvidence evidence = localChildEvidence(key);
        if (evidence.kind() != SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) {
            rememberKeyedEvidence(key, evidence);
        }
        return evidence;
    }

    /**
     * Live evidence is read only with respect to the root ledger.  Physical child reconciliation
     * may first materialize its own bounded receipt; the keyed journal remains the only durable
     * commit authority.
     */
    @Override
    public SchematicBuildRecoveryTask.ChildEvidence childLiveEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe live-evidence admission guards.
        debugStallLive = activeAttemptId + ":key_or_reconcile_state_unavailable";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (!exactInstalledChildKey(key)) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        if (keyedActiveChild == null
                || keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        if (recoveredKeyedChild != null
                && recoveredKeyedChild.stepId().equals(key.stepId())
                && recoveredKeyedChild.attemptId().equals(key.attemptId())) {
            preparePhysicalReceiptEvidence();
            SchematicBuildRecoveryTask.ChildEvidence local = localChildEvidence(key);
            if (local.kind() != SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) {
                return materialDebitGatedEvidence(key, local);
            }
            SchematicBuildRecoveryTask.ChildEvidence recovered = recoveredChildEvidence(key);
            return materialDebitGatedEvidence(key, recovered);
        }
        if (activeChildKind == ChildKind.BREAK_PRESTATE) {
            preparePhysicalReceiptEvidence();
            SchematicBuildRecoveryTask.ChildEvidence local = localChildEvidence(key);
            if (livePrestateBreakStillExpected(local)) {
                return materialDebitGatedEvidence(key, local);
            }
        }
        if (!liveChildStateMatches(key)) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Record successful existing footprint/payload check.
        debugStallLive = activeAttemptId + ":live_state_verified";
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        preparePhysicalReceiptEvidence();
        if (activeChildKind == ChildKind.GATHER
                || activeChildKind == ChildKind.PRESTATE_TOOL) {
            SchematicBuildRecoveryTask.ChildEvidence gathered = activeChildKind == ChildKind.GATHER
                    ? liveGatherEvidence(key)
                    : livePresenceEvidence(key, activePrestateToolKey,
                    activePrestateToolTargetUnits, "prestate-tool");
            if (gathered.kind() != SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) {
                rememberKeyedEvidence(key, gathered);
            }
            return gathered;
        }
        SchematicBuildRecoveryTask.ChildEvidence evidence = localChildEvidence(key);
        return materialDebitGatedEvidence(key, evidence);
    }

    private boolean livePrestateBreakStillExpected(
            SchematicBuildRecoveryTask.ChildEvidence local) {
        Task physical = physicalChildForEvidence();
        if (!(physical instanceof BreakSchematicBlockTask broken)
                || activeChildKind != ChildKind.BREAK_PRESTATE
                || activePrestateEntry == null
                || !activePrestateEntry.position().equals(broken.target())) {
            return false;
        }
        try {
            SchematicPrestateClearPlan.RemovalClosure closure =
                    prestateClosureFor(activePrestateEntry);
            int memberIndex = prestateClosureMemberIndex(closure, broken.target());
            VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                    VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                            controller.getWorld(), closure, this::loaded);
            if (memberIndex < 0 || prestateClosurePrefix(closure) != memberIndex) return false;
            PrestateExecutionAuthority authority = prestateExecutionAuthority(
                    dimensionId, closure, memberIndex, proof);
            if (!authority.executionState().equals(broken.expected())) return false;
            return exactPrestateNotAppliedEvidence(local,
                    authority.descriptorBeforeFingerprint(),
                    recoveredWorldDigest(ChildKind.BREAK_PRESTATE, broken.target()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private SchematicBuildRecoveryTask.ChildEvidence materialDebitGatedEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key,
            SchematicBuildRecoveryTask.ChildEvidence evidence) {
        // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Observe evidence presented to the material gate.
        debugStallLive = activeAttemptId + ":debit_gate_evidence:" + (evidence == null ? "null" : evidence.kind());
        // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
        if (evidence == null
                || evidence.kind() == SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        if (!ensureExactMaterialDebitReconciled(evidence)) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        rememberKeyedEvidence(key, evidence);
        return evidence;
    }

    private boolean liveChildStateMatches(SchematicBuildKeyedStepExecutor.ChildKey key) {
        Task physical = physicalChildForEvidence();
        try {
            if (physical instanceof PlaceSchematicUnitTask place) {
                // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Identify failed full-footprint checks without repeating them.
                debugStallLive = activeAttemptId + ":footprint_unloaded_or_inexact";
                // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
                if (!loadedFootprint(place.target(), place.desired())
                        || !VanillaPlacementRecipeResolver.footprintExact(
                        controller.getWorld(), place.target(), place.desired())) return false;
                // [DEBUG-INSTR:schematic-placement-stall-2026-09-13] Separate exact footprint from the payload check.
                debugStallLive = activeAttemptId + ":footprint_exact_payload_unverified";
                // [/DEBUG-INSTR:schematic-placement-stall-2026-09-13]
                return place.payload() == null || payloadMatches(place.payload(), place.target());
            }
            if (physical instanceof BreakSchematicBlockTask broken) {
                boolean air = loaded(broken.target())
                        && controller != null && controller.getWorld() != null
                        && controller.getWorld().getBlockState(broken.target()).isAir();
                return activeChildKind != ChildKind.BREAK_PRESTATE || (air
                        && controller.getWorld().getBlockEntity(broken.target()) == null);
            }
            if (activeChildKind == ChildKind.STORAGE_TRANSFER && temporaryStorage != null) {
                if (activeStorageSettlementSnapshot != null) {
                    ResourceReceipt receipt = activeStorageSettlementSnapshot.outerReceipt();
                    return key.attemptId().equals(receipt.attemptId())
                            && key.stepId().equals(keyedStepId(receipt.stepId()));
                }
                return temporaryStorage.settledTransfers().stream().anyMatch(settled ->
                        operationId.equals(settled.operationId())
                                && key.attemptId().equals(settled.attemptId())
                                && keyedStepId(settled.stepId()).equals(key.stepId()));
            }
            if (activeChildKind == ChildKind.GATHER && activeMaterialLine != null) {
                return activeMaterialLine.remainingUnits() > 0
                        && exactAcquisitionSatisfied(
                        countExactInventory(activeMaterialLine.exactKey),
                        activeMaterialLine.remainingUnits());
            }
            if (activeChildKind == ChildKind.PRESTATE_TOOL) {
                return activePrestateToolKey != null && activePrestateToolTargetUnits > 0
                        && exactAcquisitionSatisfied(countExactInventory(activePrestateToolKey),
                        activePrestateToolTargetUnits);
            }
        } catch (RuntimeException unavailable) {
            return false;
        }
        return false;
    }

    private boolean exactInstalledChildKey(SchematicBuildKeyedStepExecutor.ChildKey key) {
        return key != null && operationId.equals(key.operationId())
                && checkpointExecutionId != null && checkpointExecutionId.equals(key.executionId())
                && ((keyedActiveChildKey != null && keyedActiveChildKey.equals(key))
                || keyedEvidence.containsKey(key));
    }

    private Task physicalChildForEvidence() {
        Task candidate = activeChild;
        return candidate;
    }

    private SchematicBuildRecoveryTask.ChildEvidence localChildEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        Task physical = physicalChildForEvidence();
        if (physical instanceof RecoveredChildProbeTask
                && activeChildKind == ChildKind.CLEAN_SCAFFOLD
                && recoveredDescriptorState == RecoveredDescriptorState.BEFORE
                && recoveredKeyedChild != null
                && recoveredKeyedChild.stepId().equals(key.stepId())
                && recoveredKeyedChild.attemptId().equals(key.attemptId())
                && permanentFoundationPositions().contains(recoveredTarget(recoveredKeyedChild.descriptor()))) {
            // The exact before-state was observed before installing this inert replacement; it
            // cannot perform the obsolete cleanup, even without a cached live-reconciliation result.
            return SchematicBuildRecoveryTask.ChildEvidence.notApplied();
        }
        if (physical == null && keyedChildPausedBeforeEffect && !keyedChildReturnedToScheduler) {
            return SchematicBuildRecoveryTask.ChildEvidence.notApplied();
        }
        if (physical instanceof PlaceSchematicUnitTask place) {
            PlaceSchematicUnitTask.Receipt receipt = place.receipt().orElse(null);
            if (receipt != null) {
                if (!operationId.equals(receipt.operationId())
                        || !key.attemptId().equals(receipt.attemptId())) {
                    return SchematicBuildRecoveryTask.ChildEvidence.unknown();
                }
                return SchematicBuildRecoveryTask.ChildEvidence.applied(
                        worldReceipt(key, receipt.operationId(), receipt.attemptId(), receipt.target(),
                                receipt.beforeFingerprint(), receipt.afterFingerprint()));
            }
            try {
                if (place.checkpointPending(nextReceiptSequence(), key.stepId()).isEmpty()) {
                    return SchematicBuildRecoveryTask.ChildEvidence.notApplied();
                }
            } catch (RuntimeException ignored) {
                // Sequence or live evidence unavailable: keep the effect ambiguous.
            }
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        if (physical instanceof BreakSchematicBlockTask broken) {
            BreakSchematicBlockTask.Receipt receipt = broken.receipt().orElse(null);
            if (receipt != null) {
                if (!operationId.equals(receipt.operationId())
                        || !key.attemptId().equals(receipt.attemptId())) {
                    return SchematicBuildRecoveryTask.ChildEvidence.unknown();
                }
                return SchematicBuildRecoveryTask.ChildEvidence.applied(
                        worldReceipt(key, receipt.operationId(), receipt.attemptId(), receipt.target(),
                                receipt.beforeFingerprint(), receipt.afterFingerprint()));
            }
            try {
                if (broken.checkpointPending(nextReceiptSequence(), key.stepId()).isEmpty()) {
                    return SchematicBuildRecoveryTask.ChildEvidence.notApplied();
                }
            } catch (RuntimeException ignored) {
                // Sequence or live evidence unavailable: keep the effect ambiguous.
            }
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        if (activeChildKind == ChildKind.STORAGE_TRANSFER && temporaryStorage != null) {
            if (activeStorageSettlementSnapshot != null) {
                ResourceReceipt receipt = activeStorageSettlementSnapshot.outerReceipt();
                if (operationId.equals(activeStorageSettlementSnapshot.operationId())
                        && key.attemptId().equals(receipt.attemptId())
                        && key.stepId().equals(keyedStepId(receipt.stepId()))) {
                    return SchematicBuildRecoveryTask.ChildEvidence.applied(
                            storageSnapshotReceipt(key, receipt));
                }
            }
            for (TemporaryStoragePlan.SettledTransfer settled : temporaryStorage.settledTransfers()) {
                if (!operationId.equals(settled.operationId())
                        || !key.attemptId().equals(settled.attemptId())
                        || !keyedStepId(settled.stepId()).equals(key.stepId())) continue;
                String from = settled.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                        ? TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL
                        : settled.container().custodyProtocolId();
                String to = settled.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                        ? settled.container().custodyProtocolId()
                        : TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL;
                return SchematicBuildRecoveryTask.ChildEvidence.applied(new ResourceReceipt(
                        settled.outerReceiptId(), settled.attemptId(), key.stepId(),
                        settled.recoverySequence(),
                        new ResourceReceipt.Transfer(settled.demandId(), settled.exactKey(),
                                settled.movedUnits(), from, to)));
            }
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        return SchematicBuildRecoveryTask.ChildEvidence.unknown();
    }

    private SchematicBuildRecoveryTask.ChildEvidence recoveredChildEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        SchematicBuildRecoveryTask.RecoveredChild recovered = recoveredKeyedChild;
        if (recovered == null) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor = recovered.descriptor();
        try {
            return switch (descriptor.kind()) {
                case WORLD_MUTATION -> {
                    ChildKind kind = ChildKind.valueOf(
                            recovered.stepKind().toUpperCase(java.util.Locale.ROOT));
                    BlockPos target = recoveredTarget(descriptor);
                    String live = target == null ? null : recoveredWorldDigest(kind, target);
                    RecoveredWorldDisposition disposition = recoveredWorldDisposition(
                            descriptor.beforeDigest(), descriptor.afterDigest(), live);
                    if (kind == ChildKind.PLACE || kind == ChildKind.BREAK_OWNED
                            || kind == ChildKind.BREAK_PRESTATE) {
                        recoveredDescriptorState = switch (disposition) {
                            case BEFORE -> RecoveredDescriptorState.BEFORE;
                            case APPLIED -> RecoveredDescriptorState.APPLIED;
                            case FOREIGN -> RecoveredDescriptorState.FOREIGN;
                        };
                    }
                    yield switch (disposition) {
                        case APPLIED -> SchematicBuildRecoveryTask.ChildEvidence.applied(
                                worldReceipt(key, operationId, key.attemptId(), target,
                                        descriptor.beforeDigest(), descriptor.afterDigest()));
                        case BEFORE -> SchematicBuildRecoveryTask.ChildEvidence.notApplied();
                        case FOREIGN -> SchematicBuildRecoveryTask.ChildEvidence.unknown();
                    };
                }
                case MATERIAL_PRESENCE -> countExactInventory(descriptor.resource())
                        >= descriptor.expectedUnits()
                        ? liveMaterialPresenceEvidence(key, descriptor)
                        : activeChild instanceof RecoveredChildProbeTask
                        ? SchematicBuildRecoveryTask.ChildEvidence.unknown()
                        : SchematicBuildRecoveryTask.ChildEvidence.notApplied();
                case STORAGE_TRANSFER -> recoveredStorageTransferEvidence(key);
            };
        } catch (RuntimeException unavailable) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
    }

    private SchematicBuildRecoveryTask.ChildEvidence liveMaterialPresenceEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key,
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor) {
        return SchematicBuildRecoveryTask.ChildEvidence.applied(new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:schematic-gather-live-receipt",
                        operationId.toString(), key.executionId().toString(), key.stepId(),
                        key.attemptId().toString()),
                key.attemptId(), key.stepId(), nextReceiptSequence(),
                new ResourceReceipt.PresenceObserved(
                        RecoveryIds.semanticId("playerengine:schematic-gather-demand",
                                operationId.toString(), key.stepId()),
                        descriptor.resource(),
                        new CustodyContract(InventoryCustodyRecoveryProtocol.ID,
                                CustodyContract.Scope.OWNER_INVENTORY,
                                CustodyContract.Ownership.PRESENCE, true))));
    }

    private SchematicBuildRecoveryTask.ChildEvidence recoveredStorageTransferEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        if (temporaryStorage == null) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        SchematicBuildRecoveryTask.ChildEvidence existing = settledStorageTransferEvidence(key);
        if (existing.kind() != SchematicBuildRecoveryTask.ChildEvidence.Kind.UNKNOWN) return existing;
        if (activeStorageTransfer == null) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        TemporaryStorageRuntime.RuntimeResult reconciled =
                temporaryStorage.reconcileInterruptedTransfer(activeStorageTransfer);
        TemporaryStorageRuntime.StorageSettlementSnapshot prepared =
                temporaryStorage.preparedSettlementSnapshot().orElse(null);
        if (prepared != null) {
            activeStorageSettlementSnapshot = prepared;
            if (!persistTemporaryStorageSidecar()) {
                return SchematicBuildRecoveryTask.ChildEvidence.unknown();
            }
            ResourceReceipt receipt = prepared.outerReceipt();
            return key.attemptId().equals(receipt.attemptId())
                    && key.stepId().equals(keyedStepId(receipt.stepId()))
                    ? SchematicBuildRecoveryTask.ChildEvidence.applied(
                    storageSnapshotReceipt(key, receipt))
                    : SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        if (reconciled.code() == TemporaryStoragePlan.ResultCode.REJECTED
                && reconciled.degradation() == TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING) {
            activeStorageTransferSettlement = null;
            return SchematicBuildRecoveryTask.ChildEvidence.notApplied();
        }
        return SchematicBuildRecoveryTask.ChildEvidence.unknown();
    }

    private SchematicBuildRecoveryTask.ChildEvidence settledStorageTransferEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        if (temporaryStorage == null) return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        if (activeStorageSettlementSnapshot != null) {
            ResourceReceipt receipt = activeStorageSettlementSnapshot.outerReceipt();
            if (operationId.equals(activeStorageSettlementSnapshot.operationId())
                    && key.attemptId().equals(receipt.attemptId())
                    && key.stepId().equals(keyedStepId(receipt.stepId()))) {
                return SchematicBuildRecoveryTask.ChildEvidence.applied(
                        storageSnapshotReceipt(key, receipt));
            }
        }
        for (TemporaryStoragePlan.SettledTransfer settled : temporaryStorage.settledTransfers()) {
            if (!operationId.equals(settled.operationId())
                    || !key.attemptId().equals(settled.attemptId())
                    || !keyedStepId(settled.stepId()).equals(key.stepId())) continue;
            String from = settled.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL
                    : settled.container().custodyProtocolId();
            String to = settled.direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? settled.container().custodyProtocolId()
                    : TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL;
            return SchematicBuildRecoveryTask.ChildEvidence.applied(new ResourceReceipt(
                    settled.outerReceiptId(), settled.attemptId(), key.stepId(),
                    settled.recoverySequence(),
                    new ResourceReceipt.Transfer(settled.demandId(), settled.exactKey(),
                            settled.movedUnits(), from, to)));
        }
        return SchematicBuildRecoveryTask.ChildEvidence.unknown();
    }

    private static ResourceReceipt storageSnapshotReceipt(
            SchematicBuildKeyedStepExecutor.ChildKey key,
            ResourceReceipt receipt) {
        return new ResourceReceipt(receipt.receiptId(), receipt.attemptId(), key.stepId(),
                receipt.sequence(), receipt.payload());
    }

    private TypedValue.CoordinateValue coordinate(BlockPos target) {
        return new TypedValue.CoordinateValue(dimensionId,
                target.getX(), target.getY(), target.getZ());
    }

    private BlockPos recoveredTarget(
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor) {
        TypedValue.CoordinateValue value = descriptor.target();
        if (value == null || !dimensionId.equals(value.dimensionId())) return null;
        return new BlockPos(value.x(), value.y(), value.z());
    }

    private List<BlockPos> worldFootprint(ChildKind kind, BlockPos target, BlockState desired) {
        if (kind == ChildKind.PLACE) {
            SchematicScaffoldFeasibility.ActionPlan action = frozenActionPlans.get(target);
            if (action != null) return action.footprint();
            if (mode == OperationMode.NEW_BUILD) {
                // Every intermediate attempt hashes the same authored footprint, including on restart.
                desired = cells.stream().filter(cell -> cell.target().equals(target))
                        .map(PlannedCell::desired).findFirst().orElse(desired);
            }
        }
        if (kind == ChildKind.STORAGE_PLACE) {
            MinecraftTemporaryStorageAdapter.PlacementChildIntent intent = temporaryStorage == null
                    || temporaryStorage.frozenPlacementPlan() == null ? null
                    : temporaryStorage.frozenPlacementPlan().containers().stream()
                    .flatMap(site -> site.children().stream())
                    .filter(child -> child.target().equals(target)).findFirst().orElse(null);
            if (intent != null) desired = intent.expectedBlock().defaultBlockState();
        }
        if (kind == ChildKind.BREAK_OWNED || kind == ChildKind.BREAK_PRESTATE
                || kind == ChildKind.CLEAN_SCAFFOLD
                || kind == ChildKind.STORAGE_REMOVE) return List.of(target);
        List<BlockPos> footprint = VanillaPlacementRecipeResolver.footprint(target, desired);
        return footprint.isEmpty() ? List.of(target) : footprint;
    }

    private Map<BlockPos, BlockState> expectedPlacementStates(
            List<BlockPos> footprint,
            BlockPos target,
            BlockState desired) {
        Map<BlockPos, BlockState> expected = new HashMap<>();
        if (mode == OperationMode.NEW_BUILD) {
            Map<BlockPos, BlockState> directWrites =
                    VanillaPlacementRecipeResolver.constructionResultStates(target, desired);
            for (BlockPos position : footprint) {
                expected.put(position, directWrites.getOrDefault(position,
                        controller.getWorld().getBlockState(position)));
            }
            return Map.copyOf(expected);
        }
        for (BlockPos position : footprint) {
            if (position.equals(target)) {
                expected.put(position, desired);
                continue;
            }
            PlannedCell cell = cells.stream().filter(value -> value.target().equals(position))
                    .findFirst().orElse(null);
            expected.put(position, cell == null
                    ? controller.getWorld().getBlockState(position) : cell.desired());
        }
        return Map.copyOf(expected);
    }

    private String recoveredWorldDigest(ChildKind kind, BlockPos target) {
        if (kind == ChildKind.BREAK_OWNED && mode == OperationMode.NEW_BUILD) {
            return breakWorldDigest(target, controller.getWorld().getBlockState(target));
        }
        BlockState desired = switch (kind) {
            case SCAFFOLD -> Blocks.DIRT.defaultBlockState();
            case BREAK_PRESTATE -> prestateClearPlan.entries().stream()
                    .filter(entry -> entry.position().equals(target))
                    .map(SchematicPrestateClearPlan.Entry::expectedState).findFirst()
                    .orElse(controller.getWorld().getBlockState(target));
            case STORAGE_PLACE -> temporaryStorage == null
                    || temporaryStorage.frozenPlacementPlan() == null
                    ? controller.getWorld().getBlockState(target)
                    : temporaryStorage.frozenPlacementPlan().containers().stream()
                    .flatMap(site -> site.children().stream())
                    .filter(child -> child.target().equals(target))
                    .map(child -> child.expectedBlock().defaultBlockState())
                    .findFirst().orElse(controller.getWorld().getBlockState(target));
            default -> cells.stream().filter(cell -> cell.target().equals(target))
                    .map(PlannedCell::desired).findFirst()
                    .orElse(controller.getWorld().getBlockState(target));
        };
        List<BlockPos> footprint = worldFootprint(kind, target, desired);
        BlockEntityPayloadBridge.Payload payload = null;
        String expectedPayloadDigest = recoveredKeyedChild == null
                ? null : recoveredKeyedChild.descriptor().payloadDigest();
        if (expectedPayloadDigest != null) {
            payload = cells.stream().filter(cell -> cell.target().equals(target))
                    .map(cell -> cell.source().payload()).filter(Objects::nonNull)
                    .filter(value -> expectedPayloadDigest.equals(
                            BlockEntityPayloadBridge.semanticPayloadSha256(value)))
                    .findFirst().orElse(null);
        }
        return worldEffectDigest(footprint, Map.of(), payload,
                expectedPayloadDigest, false,
                kind == ChildKind.BREAK_PRESTATE ? Map.of() : null);
    }

    private String prestateWorldDigest(SchematicPrestateClearPlan.Entry entry, boolean after) {
        return prestateWorldDigest(dimensionId, entry, after);
    }

    static String prestateWorldDigest(
            String dimensionId, SchematicPrestateClearPlan.Entry entry, boolean after) {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(entry, "prestate entry");
        BlockState state = after ? entry.expectedAfterState() : entry.expectedState();
        String blockEntityHash = after ? "" : entry.blockEntityContentSha256();
        return prestateWorldDigest(dimensionId, entry, state, blockEntityHash);
    }

    static String prestateExecutionWorldDigest(
            String dimensionId,
            SchematicPrestateClearPlan.Entry entry,
            BlockState executionState) {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(entry, "prestate entry");
        Objects.requireNonNull(executionState, "prestate execution state");
        return prestateWorldDigest(
                dimensionId, entry, executionState, entry.blockEntityContentSha256());
    }

    private static String prestateWorldDigest(
            String dimensionId,
            SchematicPrestateClearPlan.Entry entry,
            BlockState state,
            String blockEntityHash) {
        String canonical = dimensionId + '|' + encodePosition(entry.position()) + '|'
                + stateFingerprint(state) + "|block_entity:"
                + (blockEntityHash.isEmpty() ? "absent" : blockEntityHash) + "|payload:none";
        return sha256(canonical);
    }

    private String breakWorldDigest(BlockPos target, BlockState state) {
        return breakWorldDigest(target, state, false);
    }

    private String breakWorldDigest(BlockPos target, BlockState state, boolean removed) {
        if (mode != OperationMode.NEW_BUILD) {
            return worldEffectDigest(List.of(target), Map.of(target, state), null, true);
        }
        String content = removed || state.isAir() ? "" : SchematicBuildSiteSelector.blockEntityContentSha256(
                controller.getWorld().getBlockEntity(target));
        return worldEffectDigest(List.of(target), Map.of(target, state), null, null, true,
                Map.of(target, content));
    }

    private String worldEffectDigest(
            List<BlockPos> footprint,
            Map<BlockPos, BlockState> projectedStates,
            BlockEntityPayloadBridge.Payload expectedPayload,
            boolean projectExpectedPayload) {
        String payloadDigest = expectedPayload == null ? null
                : BlockEntityPayloadBridge.semanticPayloadSha256(expectedPayload);
        return worldEffectDigest(footprint, projectedStates, expectedPayload,
                payloadDigest, projectExpectedPayload, null);
    }

    private String worldEffectDigest(
            List<BlockPos> footprint,
            Map<BlockPos, BlockState> projectedStates,
            BlockEntityPayloadBridge.Payload expectedPayload,
            String expectedPayloadDigest,
            boolean projectExpectedPayload,
            Map<BlockPos, String> blockEntityContentHashes) {
        ArrayList<BlockPos> ordered = new ArrayList<>(footprint);
        ordered.sort(Comparator.comparingInt((BlockPos position) -> position.getX())
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ));
        StringBuilder canonical = new StringBuilder(dimensionId);
        for (BlockPos position : ordered) {
            BlockState state = projectedStates.get(position);
            if (state == null) state = controller.getWorld().getBlockState(position);
            canonical.append('|').append(encodePosition(position)).append('|')
                    .append(stateFingerprint(state));
            if (blockEntityContentHashes != null) {
                String blockEntityHash = blockEntityContentHashes.containsKey(position)
                        ? blockEntityContentHashes.get(position)
                        : SchematicBuildSiteSelector.blockEntityContentSha256(
                                controller.getWorld().getBlockEntity(position));
                if (blockEntityHash == null
                        || (!blockEntityHash.isEmpty() && !blockEntityHash.matches("[0-9a-f]{64}"))) {
                    throw new IllegalArgumentException("invalid block-entity content hash");
                }
                canonical.append("|block_entity:")
                        .append(blockEntityHash.isEmpty() ? "absent" : blockEntityHash);
            }
        }
        canonical.append("|payload:");
        if (expectedPayloadDigest == null) {
            canonical.append("none");
        } else if (projectExpectedPayload) {
            canonical.append(expectedPayloadDigest);
        } else {
            boolean payloadMatches = expectedPayload != null && ordered.stream()
                    .map(position -> controller.getWorld().getBlockEntity(position))
                    .filter(Objects::nonNull)
                    .anyMatch(live -> policy.payloadRuntime().matches(expectedPayload, live));
            canonical.append(payloadMatches
                    ? expectedPayloadDigest : "mismatch");
        }
        return sha256(canonical.toString());
    }

    private long countExactInventory(ResourceKey exact) {
        if (controller == null || controller.getInventory() == null || exact == null) return 0L;
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        long total = 0L;
        try {
            for (ItemStack stack : controller.getInventory().main) {
                if (!stack.isEmpty() && exact.equals(keys.key(stack))) {
                    total = Math.addExact(total, stack.getCount());
                }
            }
            return total;
        } catch (RuntimeException overflowOrUnavailable) {
            return 0L;
        }
    }

    private SchematicBuildRecoveryTask.ChildEvidence liveGatherEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        if (activeMaterialLine == null || activeMaterialLine.remainingUnits() < 1) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        try {
            if (!exactAcquisitionSatisfied(countExactInventory(activeMaterialLine.exactKey),
                    activeMaterialLine.remainingUnits())) {
                return SchematicBuildRecoveryTask.ChildEvidence.unknown();
            }
            ResourceKey resource = activeMaterialLine.exactKey;
            return SchematicBuildRecoveryTask.ChildEvidence.applied(new ResourceReceipt(
                    RecoveryIds.semanticId("playerengine:schematic-gather-live-receipt",
                            operationId.toString(), key.executionId().toString(), key.stepId(),
                            key.attemptId().toString()),
                    key.attemptId(), key.stepId(), nextReceiptSequence(),
                    new ResourceReceipt.PresenceObserved(
                            RecoveryIds.semanticId("playerengine:schematic-gather-demand",
                                    operationId.toString(), key.stepId()),
                            resource,
                            new CustodyContract(InventoryCustodyRecoveryProtocol.ID,
                                    CustodyContract.Scope.OWNER_INVENTORY,
                                    CustodyContract.Ownership.PRESENCE, true))));
        } catch (RuntimeException unavailable) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
    }

    private SchematicBuildRecoveryTask.ChildEvidence livePresenceEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key,
            ResourceKey resource,
            long expectedUnits,
            String demandKind) {
        if (resource == null || expectedUnits < 1
                || countExactInventory(resource) < expectedUnits) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
        try {
            return SchematicBuildRecoveryTask.ChildEvidence.applied(new ResourceReceipt(
                    RecoveryIds.semanticId("playerengine:schematic-" + demandKind + "-live-receipt",
                            operationId.toString(), key.executionId().toString(), key.stepId(),
                            key.attemptId().toString()),
                    key.attemptId(), key.stepId(), nextReceiptSequence(),
                    new ResourceReceipt.PresenceObserved(
                            RecoveryIds.semanticId("playerengine:schematic-" + demandKind + "-demand",
                                    operationId.toString(), key.stepId()),
                            resource,
                            new CustodyContract(InventoryCustodyRecoveryProtocol.ID,
                                    CustodyContract.Scope.OWNER_INVENTORY,
                                    CustodyContract.Ownership.PRESENCE, true))));
        } catch (RuntimeException unavailable) {
            return SchematicBuildRecoveryTask.ChildEvidence.unknown();
        }
    }

    private ResourceReceipt worldReceipt(
            SchematicBuildKeyedStepExecutor.ChildKey key,
            UUID operation,
            UUID attempt,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint) {
        String receiptToken = operation + "|" + key.executionId() + "|"
                + key.stepId() + "|" + attempt;
        return new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:schematic-world-receipt", receiptToken),
                attempt,
                key.stepId(),
                nextReceiptSequence(),
                new ResourceReceipt.WorldMutation(
                        RecoveryIds.semanticId("playerengine:schematic-world-effect", receiptToken),
                        new TypedValue.CoordinateValue(dimensionId,
                                target.getX(), target.getY(), target.getZ()),
                        sha256Fingerprint(beforeFingerprint), sha256Fingerprint(afterFingerprint)));
    }

    private void rememberKeyedEvidence(
            SchematicBuildKeyedStepExecutor.ChildKey key,
            SchematicBuildRecoveryTask.ChildEvidence evidence) {
        if (keyedEvidence.size() >= SchematicBuildCheckpoint.MAX_RECEIPTS) {
            keyedEvidence.clear();
        }
        keyedEvidence.put(key, evidence);
    }

    @Override
    public void bindSchematicCheckpointAuthority(SchematicBuildCheckpointAuthority.Bound authority) {
        Objects.requireNonNull(authority, "authority");
        if (!operationId.equals(authority.operationId())) {
            throw new IllegalArgumentException("schematic checkpoint operation identity drift");
        }
        if (checkpointExecutionId != null && !checkpointExecutionId.equals(authority.executionId())) {
            throw new IllegalArgumentException("schematic checkpoint execution identity drift");
        }
        checkpointAuthority = authority;
        checkpointExecutionId = authority.executionId();
        if (policy.checkpointStore() instanceof DurableAuthorityCheckpointStore durable) {
            durable.bind(authority);
        } else if (policy.checkpointStore() == CheckpointStore.NONE) {
            throw new IllegalStateException("schematic production root cannot use CheckpointStore.NONE");
        }
    }

    @Override
    public void bindSchematicCheckpointPublisher(SchematicBuildRecoveryTask.CheckpointPublisher publisher) {
        placementCheckpointPublisher = Objects.requireNonNull(publisher, "checkpoint publisher");
    }

    @Override
    public Map<String, TypedValue> schematicCheckpointStateOverlay() {
        Map<String, TypedValue> overlay = new java.util.LinkedHashMap<>();
        overlay.put(TASK_PHASE_OVERLAY_KEY,
                new TypedValue.TokenValue(phase.name().toLowerCase(java.util.Locale.ROOT)));
        if (placementObstruction.hasState()) {
            overlay.put(SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY,
                    new SchematicBuildRecoveryTask.PlacementRuntimeState(
                            finalObservedFingerprint, placementObstruction.checkpointToken()).encoded());
        }
        SchematicTemporaryStorageCheckpointStore.TicketReference reference =
                pendingTemporaryStorageReference != null
                        ? pendingTemporaryStorageReference : temporaryStorageReference;
        if (reference != null) {
            overlay.put(TemporaryStorageRuntime.STORAGE_SNAPSHOT_OVERLAY_KEY,
                    new TypedValue.TokenValue(reference.token()));
        }
        return Map.copyOf(overlay);
    }

    private Map<String, TypedValue> recoveryState(
            UUID operationId,
            UUID executionId,
            RecoveryCheckpoint.Phase genericPhase,
            RecoveryCheckpoint persistedCheckpoint) {
        Objects.requireNonNull(genericPhase, "generic recovery phase");
        return boundedRecoveryState(
                operationId, executionId, persistedCheckpoint, finalObservedFingerprint,
                schematicCheckpointStateOverlay(),
                activeChildKind != ChildKind.NONE);
    }

    /** Keeps the exact child descriptor while omitting a redundant root-phase overlay. */
    static Map<String, TypedValue> boundedRecoveryState(
            UUID operationId,
            UUID executionId,
            RecoveryCheckpoint persistedCheckpoint,
            String finalObservedFingerprint,
            Map<String, TypedValue> taskOverlay,
            boolean liveChildOwnsExactPhase) {
        Objects.requireNonNull(operationId, "schematic recovery operation");
        Objects.requireNonNull(executionId, "schematic recovery execution");
        RecoveryCheckpoint persisted = Objects.requireNonNull(
                persistedCheckpoint, "persisted recovery checkpoint");
        ChildMarkerCaptureDisposition markerDisposition = authenticatedChildMarkerDisposition(
                operationId, executionId, persisted);
        if (!liveChildOwnsExactPhase
                && markerDisposition == ChildMarkerCaptureDisposition.UNRESOLVED) {
            throw new IllegalStateException("unresolved schematic child lacks a live owner");
        }
        Map<String, TypedValue> values = new java.util.LinkedHashMap<>();
        persisted.state().forEach((key, value) -> {
            if (key.startsWith("schematic_child_")
                    || TASK_PHASE_OVERLAY_KEY.equals(key)
                    || SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY.equals(key)
                    || TemporaryStorageRuntime.STORAGE_SNAPSHOT_OVERLAY_KEY.equals(key)) {
                values.put(key, value);
            }
        });
        if (!liveChildOwnsExactPhase
                && markerDisposition == ChildMarkerCaptureDisposition.SETTLED) {
            removeChildEffectDescriptor(values);
        }
        // FrozenSpec and the site authority sidecar already own every immutable identity. Keep the
        // generic checkpoint small enough for one complete child marker plus its effect descriptor.
        values.put("final_observed", new TypedValue.DigestValue("sha256", finalObservedFingerprint));
        values.putAll(Objects.requireNonNull(taskOverlay, "schematic task overlay"));
        if (values.containsKey(SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY)) {
            SchematicBuildRecoveryTask.PlacementRuntimeState runtime =
                    SchematicBuildRecoveryTask.PlacementRuntimeState.read(values).orElseThrow();
            values.put(SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY,
                    new SchematicBuildRecoveryTask.PlacementRuntimeState(
                            finalObservedFingerprint, runtime.obstruction()).encoded());
            values.remove("final_observed");
        }
        if (liveChildOwnsExactPhase
                && markerDisposition != ChildMarkerCaptureDisposition.ABSENT) {
            // The generic phase conservatively restores RECONCILE and the authenticated child
            // marker restores the exact child. Keeping both phase copies can make the legal
            // marker(7)+descriptor(7)+final/storage shape exceed the sixteen-field schema bound.
            values.remove(TASK_PHASE_OVERLAY_KEY);
        }
        if (values.size() > RecoverySchema.MAX_TYPED_ARGS_PER_STEP) {
            throw new IllegalStateException("schematic recovery checkpoint state exceeds bound");
        }
        return Map.copyOf(values);
    }

    private enum ChildMarkerCaptureDisposition { ABSENT, UNRESOLVED, SETTLED, TERMINAL }

    private static ChildMarkerCaptureDisposition authenticatedChildMarkerDisposition(
            UUID operationId,
            UUID executionId,
            RecoveryCheckpoint checkpoint) {
        Map<String, TypedValue> state = checkpoint.state();
        boolean anyPresent = state.keySet().stream()
                .anyMatch(key -> key.startsWith("schematic_child_"));
        if (!anyPresent) return ChildMarkerCaptureDisposition.ABSENT;
        String intentId = childToken(state, "schematic_child_intent_id");
        String checkpointId = childToken(state, "schematic_child_checkpoint_id");
        TypedValue revisionValue = state.get("schematic_child_checkpoint_revision");
        String stepId = childToken(state, "schematic_child_step_id");
        String attemptId = childToken(state, "schematic_child_attempt_id");
        String stepKind = childToken(state, "schematic_child_step_kind");
        String status = childToken(state, "schematic_child_status");
        if (intentId == null || checkpointId == null
                || !(revisionValue instanceof TypedValue.CountValue revision)
                || stepId == null || attemptId == null || stepKind == null || status == null) {
            throw new IllegalStateException("schematic child marker is incomplete");
        }
        try {
            UUID parsedIntent = UUID.fromString(intentId);
            UUID parsedCheckpoint = UUID.fromString(checkpointId);
            UUID.fromString(attemptId);
            RecoverySchema.requireToken(stepId, "schematic child step id");
            RecoverySchema.requireToken(stepKind, "schematic child step kind");
            RecoverySchema.requireToken(status, "schematic child status");
            UUID expectedIntent = RecoveryIds.semanticId(
                    "playerengine:schematic-child-intent",
                    operationId.toString(), executionId.toString(), stepId, attemptId,
                    stepKind, checkpointId, Long.toString(revision.value()));
            if (!parsedCheckpoint.equals(checkpoint.checkpointId())
                    || !parsedIntent.equals(expectedIntent)) {
                throw new IllegalStateException("schematic child marker identity drift");
            }
        } catch (IllegalStateException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("schematic child marker identity is invalid", invalid);
        }
        boolean effectPresent = state.keySet().stream()
                .anyMatch(key -> key.startsWith("schematic_child_effect_"));
        return switch (status) {
            case "intent", "unknown", "retry_effect" -> {
                if (!effectPresent || !validChildEffectDescriptor(state)) {
                    throw new IllegalStateException("unresolved schematic child descriptor is invalid");
                }
                yield ChildMarkerCaptureDisposition.UNRESOLVED;
            }
            case "applied", "not_applied" -> {
                if (effectPresent && !validChildEffectDescriptor(state)) {
                    throw new IllegalStateException("settled schematic child descriptor is invalid");
                }
                yield ChildMarkerCaptureDisposition.SETTLED;
            }
            case "terminal_unresolved" -> {
                if (effectPresent
                        || childToken(state, "schematic_child_terminal_outcome") == null
                        || childToken(state, "schematic_child_terminal_reason") == null) {
                    throw new IllegalStateException("terminal schematic child marker is invalid");
                }
                yield ChildMarkerCaptureDisposition.TERMINAL;
            }
            default -> throw new IllegalStateException("schematic child status is invalid");
        };
    }

    private static boolean validChildEffectDescriptor(Map<String, TypedValue> state) {
        Set<String> known = Set.of(
                "schematic_child_effect_kind", "schematic_child_effect_target",
                "schematic_child_effect_before", "schematic_child_effect_after",
                "schematic_child_effect_payload", "schematic_child_effect_resource",
                "schematic_child_effect_units");
        if (state.keySet().stream().anyMatch(key -> key.startsWith("schematic_child_effect_")
                && !known.contains(key))) return false;
        String kind = childToken(state, "schematic_child_effect_kind");
        TypedValue target = state.get("schematic_child_effect_target");
        TypedValue before = state.get("schematic_child_effect_before");
        TypedValue after = state.get("schematic_child_effect_after");
        TypedValue payload = state.get("schematic_child_effect_payload");
        TypedValue resource = state.get("schematic_child_effect_resource");
        TypedValue units = state.get("schematic_child_effect_units");
        if (kind == null) return false;
        return switch (kind) {
            case "world_mutation" -> target instanceof TypedValue.CoordinateValue
                    && before instanceof TypedValue.DigestValue
                    && after instanceof TypedValue.DigestValue
                    && (payload == null || payload instanceof TypedValue.DigestValue)
                    && ((resource == null && units == null)
                    || (resource instanceof TypedValue.ResourceValue
                    && units instanceof TypedValue.CountValue));
            case "material_presence" -> target == null && before == null && after == null
                    && payload == null && resource instanceof TypedValue.ResourceValue
                    && units instanceof TypedValue.CountValue;
            case "storage_transfer" -> target == null && before == null && after == null
                    && payload == null && resource == null && units == null;
            default -> false;
        };
    }

    private static String childToken(Map<String, TypedValue> state, String key) {
        TypedValue value = state.get(key);
        return value instanceof TypedValue.TokenValue token ? token.value() : null;
    }

    private static void removeChildEffectDescriptor(Map<String, TypedValue> state) {
        state.keySet().removeIf(key -> key.startsWith("schematic_child_effect_"));
    }

    /** The keyed child journal owns receipt identity, including receipts from earlier attempts. */
    static List<ResourceReceipt> recoveryReceipts(RecoveryCheckpoint persisted) {
        return Objects.requireNonNull(persisted, "persisted recovery checkpoint").settledReceipts();
    }

    private static String sha256Fingerprint(String value) {
        return value != null && value.matches("[0-9a-f]{64}") ? value : sha256(value == null ? "" : value);
    }

    private static String sha256(String value) {
        return sha256Bytes(Objects.requireNonNull(value, "value").getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Bytes(byte[] value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    Objects.requireNonNull(value, "value"));
            StringBuilder result = new StringBuilder(64);
            for (byte element : digest) {
                int unsigned = element & 0xff;
                result.append(Character.forDigit(unsigned >>> 4, 16));
                result.append(Character.forDigit(unsigned & 0x0f, 16));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Rehydrates only the bounded root identity; live observation rebuilds the remaining work. */
    public static SchematicBuildCheckpoint checkpointFromRecovery(
            UUID operationId,
            SchematicBuildRecoveryContract.FrozenSpec frozen,
            RecoveryCheckpoint persisted,
            String catalogRevision,
            String actualWaypointId,
            String actualWaypointType,
            String actualWaypointProgress,
            String finalObservedFingerprint,
            SchematicBuildSiteAuthorityStore.Reference siteReference,
            String policyAuthorityDigest) {
        return checkpointFromRecovery(operationId, frozen, persisted, catalogRevision,
                actualWaypointId, actualWaypointType, actualWaypointProgress,
                finalObservedFingerprint, siteReference, policyAuthorityDigest, List.of());
    }

    /** Rehydrates the root plus its separately persisted bounded storage-FSM projection. */
    public static SchematicBuildCheckpoint checkpointFromRecovery(
            UUID operationId,
            SchematicBuildRecoveryContract.FrozenSpec frozen,
            RecoveryCheckpoint persisted,
            String catalogRevision,
            String actualWaypointId,
            String actualWaypointType,
            String actualWaypointProgress,
            String finalObservedFingerprint,
            SchematicBuildSiteAuthorityStore.Reference siteReference,
            String policyAuthorityDigest,
            List<String> temporaryStorageState) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(frozen, "frozen");
        Objects.requireNonNull(persisted, "persisted");
        temporaryStorageState = List.copyOf(Objects.requireNonNull(
                temporaryStorageState, "temporaryStorageState"));
        java.util.Optional<SchematicBuildRecoveryTask.PlacementRuntimeState> placementRuntime =
                SchematicBuildRecoveryTask.PlacementRuntimeState.read(persisted.state());
        if (persisted.phase() == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                && temporaryStorageState.isEmpty() && placementRuntime.isEmpty()) return null;
        Phase taskPhase = recoverableTaskPhase(persisted.phase(), persisted.state());
        if (taskPhase == null) return null;
        TypedValue.CoordinateValue coordinate = frozen.origin();
        Objects.requireNonNull(siteReference, "siteReference");
        return new SchematicBuildCheckpoint(
                SchematicBuildCheckpoint.CURRENT_VERSION, operationId,
                "manual_repair".equals(frozen.mode()) ? OperationMode.MANUAL_REPAIR : OperationMode.NEW_BUILD,
                taskPhase, frozen.dimensionId(), new BlockPos(coordinate.x(), coordinate.y(), coordinate.z()),
                frozen.rotation(), frozen.dimensions().wireValue(), catalogRevision,
                frozen.catalogGeneration(), frozen.payloadHash(), frozen.semanticHash(), frozen.orientedHash(),
                SchematicBuildRecoveryTask.finalObservedDigest(persisted, finalObservedFingerprint),
                actualWaypointId, actualWaypointType, actualWaypointId,
                actualWaypointProgress, siteReference.token(), policyAuthorityDigest,
                 List.of(), List.of(), placementRuntime.map(state -> List.of(state.obstruction()))
                        .orElseGet(List::of), temporaryStorageState,
                 "callback:" + operationId, "terminal:pending", List.of(), List.of(), true,
                persisted.phase() != RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                "clear:recovered",
                persisted.activeStepId(), persisted.attemptId(), 0, 0, 0,
                persisted.hardDeadlineEpochMs(), persisted.remainingActiveTickBudget(), List.of(), null,
                List.of(), List.of(), persisted.phase() == RecoveryCheckpoint.Phase.COMPLETE);
    }

    public record KeyedStep(String stepId, UUID attemptId, Phase phase) {
        public KeyedStep {
            stepId = token(stepId, "stepId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(phase, "phase");
        }
    }

    /** Stable key supplied to the task-step adapter when this root is submitted durably. */
    public KeyedStep activeKeyedStep() {
        return new KeyedStep(keyedStepId(activeStepId), activeAttemptId, phase);
    }

    /**
     * Binds the manager's existing keyed executor to this exact root.  The adapter is not
     * constructed here: the recovery bridge supplies the controller-owned instance so a child
     * cannot silently create a second execution ledger.  A new child attempt refreshes the bound
     * tuple in {@link #beginStep(String)} before any task is returned to the scheduler.
     */
    @Override
    public void bindSchematicKeyedStepExecutor(SchematicBuildKeyedStepExecutor.Bound bound) {
        Objects.requireNonNull(bound, "bound keyed step executor");
        if (!operationId.equals(bound.operationId())) {
            throw new IllegalArgumentException("schematic keyed executor operation identity drift");
        }
        if (bound.executionId() == null) {
            throw new IllegalArgumentException("schematic keyed executor is not authenticated");
        }
        if (checkpointExecutionId != null && !checkpointExecutionId.equals(bound.executionId())) {
            throw new IllegalArgumentException("schematic keyed executor execution identity drift");
        }
        if (rootKeyedStepExecutor != null && rootKeyedStepExecutor != bound
                && keyedActiveChild != null
                && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) {
            throw new IllegalStateException("schematic keyed executor root replacement");
        }
        rootKeyedStepExecutor = bound;
        boundKeyedStepExecutor = bound;
    }

    /** Compatibility alias retained for the command-side factory while it migrates to the interface name. */
    public void bindKeyedStepExecutor(SchematicBuildKeyedStepExecutor.Bound bound) {
        bindSchematicKeyedStepExecutor(bound);
    }

    /** Exact operation/step/attempt capability for the current durable child. */
    public SchematicBuildKeyedStepExecutor.Bound boundKeyedStepExecutor() {
        if (boundKeyedStepExecutor == null) {
            throw new IllegalStateException("schematic keyed executor unavailable");
        }
        return boundKeyedStepExecutor;
    }

    @Override
    public boolean restoreSchematicChild(SchematicBuildRecoveryTask.RecoveredChild child) {
        Objects.requireNonNull(child, "recovered schematic child");
        if (activeChild != null || keyedActiveChild != null || recoveredKeyedChild != null) return false;
        ChildKind kind;
        try {
            kind = ChildKind.valueOf(child.stepKind().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException invalid) {
            return false;
        }
        if (kind == ChildKind.NONE
                || (child.descriptor().kind()
                == SchematicBuildRecoveryTask.ChildRecoveryDescriptor.EffectKind.MATERIAL_PRESENCE
                && kind != ChildKind.GATHER && kind != ChildKind.PRESTATE_TOOL)
                || (child.descriptor().kind()
                == SchematicBuildRecoveryTask.ChildRecoveryDescriptor.EffectKind.STORAGE_TRANSFER
                && kind != ChildKind.STORAGE_TRANSFER)
                || (child.descriptor().kind()
                == SchematicBuildRecoveryTask.ChildRecoveryDescriptor.EffectKind.WORLD_MUTATION
                && (kind == ChildKind.GATHER || kind == ChildKind.PRESTATE_TOOL
                || kind == ChildKind.STORAGE_TRANSFER))) {
            return false;
        }
        if (child.descriptor().target() != null
                && !dimensionId.equals(child.descriptor().target().dimensionId())) return false;
        recoveredKeyedChild = child;
        activeChildKind = kind;
        activeStepId = child.stepId();
        activeAttemptId = child.attemptId();
        return true;
    }

    @Override
    public boolean restoreSchematicTerminalDecision(String statusToken, String reasonToken) {
        if (terminal || activeChild != null || keyedActiveChild != null
                || recoveredKeyedChild != null) return false;
        SchematicBuildOutcome.Status status;
        try {
            status = SchematicBuildOutcome.Status.valueOf(
                    RecoverySchema.requireToken(statusToken,
                            "schematic terminal status").toUpperCase(java.util.Locale.ROOT));
            reasonToken = bounded(RecoverySchema.requireToken(
                    reasonToken, "schematic terminal reason"));
        } catch (RuntimeException invalid) {
            return false;
        }
        if (status == SchematicBuildOutcome.Status.SUCCESS
                || status == SchematicBuildOutcome.Status.ALREADY_INTACT) return false;
        deferredKeyedTerminalStatus = status;
        deferredKeyedTerminalReason = reasonToken;
        keyedTerminalDrainAttempts = MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS;
        return true;
    }

    /**
     * Explicit child submission seam for integrations that execute a child outside the root's
     * ordinary scheduler return path.  It is intentionally fail-closed when the manager has not
     * supplied its adapter; the legacy root-only helper must not be used as an implicit fallback.
     */
    public SchematicBuildKeyedStepExecutor.RootOwnedChild openKeyedChild(
            String stepKind,
            Task child) {
        SchematicBuildKeyedStepExecutor.Bound root = boundKeyedStepExecutor();
        SchematicBuildKeyedStepExecutor.ChildKey key = root.childKey(
                keyedStepId(activeStepId), activeAttemptId, stepKind);
        return root.openChild(key, child);
    }

    /**
     * Installs this root through the durable executor boundary.  Child task objects remain internal
     * implementation details; the externally visible execution is keyed by this root identity and
     * the current attempt, so a chain replacement cannot settle a stale schematic callback.
     */
    public StepExecution submitKeyedRoot(
            IStepExecutorAdapter executor,
            RollbackPolicy rollbackPolicy,
            Consumer<DurableStepOutcome> onComplete) {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(rollbackPolicy, "rollbackPolicy");
        Objects.requireNonNull(onComplete, "onComplete");
        KeyedStep step = activeKeyedStep();
        return executor.submitKeyed(operationId, step.stepId(), step.attemptId(),
                "schematic_build", this, rollbackPolicy, onComplete);
    }

    /** Pure lease seam used by protection fixtures and by the shared hard-lease adapter. */
    public static boolean sitesOverlap(List<BlockPos> first, List<BlockPos> second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        if (first.size() > MAX_CELLS || second.size() > MAX_CELLS) {
            throw new IllegalArgumentException("site exceeds schematic bound");
        }
        Set<BlockPos> positions = new HashSet<>();
        for (BlockPos position : first) positions.add(Objects.requireNonNull(position, "first position").immutable());
        return second.stream().map(position -> Objects.requireNonNull(position, "second position").immutable())
                .anyMatch(positions::contains);
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof SchematicBuildTask task
                && operationId.equals(task.operationId)
                && mode == task.mode
                && origin.equals(task.origin)
                && rotationToken.equals(task.rotationToken);
    }

    @Override
    protected String toDebugString() {
        return "SchematicBuildTask:" + mode + ":" + phase + ":" + operationId.toString().substring(0, 8);
    }

    public static BlockPos rotate(BlockPos relative, String rotationToken) {
        Objects.requireNonNull(relative, "relative");
        return switch (quarterTurns(rotationToken)) {
            case 0 -> relative.immutable();
            case 1 -> new BlockPos(-relative.getZ(), relative.getY(), relative.getX());
            case 2 -> new BlockPos(-relative.getX(), relative.getY(), -relative.getZ());
            case 3 -> new BlockPos(relative.getZ(), relative.getY(), -relative.getX());
            default -> throw new IllegalStateException("rotation quarter outside range");
        };
    }

    private List<PlannedCell> transformedCells(List<CellSpec> source) {
        List<PlannedCell> result = new ArrayList<>();
        for (CellSpec cell : source) {
            BlockPos rotated = rotate(cell.relativePosition(), rotationToken);
            BlockPos target = origin.offset(rotated.getX(), rotated.getY(), rotated.getZ());
            BlockState state = rotateState(cell.desiredState(), quarterTurns(rotationToken));
            BlockEntityPayloadBridge.Payload payload = cell.payload();
            if (payload != null) {
                try {
                    payload = policy.payloadRuntime().rotate(payload, rotationToken);
                } catch (RuntimeException unsupportedRotation) {
                    designError = "payload_rotation_unsupported";
                }
            }
            result.add(new PlannedCell(new CellSpec(cell.relativePosition(), cell.desiredState(),
                    cell.recipeId(), payload), target, state));
        }
        result.sort((left, right) -> {
            int positionOrder = compareFinalPlacementOrder(left.target(), right.target());
            return positionOrder != 0 ? positionOrder : left.unitId().compareTo(right.unitId());
        });
        return List.copyOf(result);
    }

    static int compareFinalPlacementOrder(BlockPos left, BlockPos right) {
        Objects.requireNonNull(left, "left");
        Objects.requireNonNull(right, "right");
        int y = Integer.compare(left.getY(), right.getY());
        if (y != 0) return y;
        int x = Integer.compare(left.getX(), right.getX());
        return x != 0 ? x : Integer.compare(left.getZ(), right.getZ());
    }

    private List<BlockPos> transformedPositions(List<BlockPos> source) {
        return source.stream().map(position -> origin.offset(rotate(position, rotationToken)))
                .sorted(Comparator.comparingInt((BlockPos position) -> position.getY())
                        .thenComparingInt(position -> position.getX()).thenComparingInt(position -> position.getZ()))
                .toList();
    }

    private static BlockState rotateState(BlockState state, int quarterTurns) {
        return switch (quarterTurns) {
            case 0 -> state;
            case 1 -> state.rotate(net.minecraft.world.level.block.Rotation.CLOCKWISE_90);
            case 2 -> state.rotate(net.minecraft.world.level.block.Rotation.CLOCKWISE_180);
            case 3 -> state.rotate(net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90);
            default -> throw new IllegalArgumentException("rotation quarter out of bounds");
        };
    }

    /**
     * Converts the already-decoded, immutable blueprint into live 1.20.1 block states.  The
     * catalog blueprint is the only accepted source; there is deliberately no fallback that can
     * manufacture a design from a path, template, raw payload, or reflective ad-hoc cell shape.
     */
    private List<CellSpec> cellsOf(SchematicBlueprint source) {
        SchematicBlueprint typedBlueprint = Objects.requireNonNull(source, "blueprint");
        List<CellSpec> cells = new ArrayList<>(typedBlueprint.cells().size());
        Set<BlockPos> multipartHosts = new HashSet<>();
        for (SchematicBlueprint.Cell cell : typedBlueprint.cells()) {
            try {
                BlockState state = stateOf(cell);
                if (VanillaPlacementRecipeResolver.requiresSecondaryFootprint(state)) {
                    multipartHosts.add(new BlockPos(
                            cell.position().x(), cell.position().y(), cell.position().z()).immutable());
                }
            } catch (RuntimeException ignored) {
                // The main pass records the bounded design error; this pre-pass only finds hosts.
            }
        }
        for (SchematicBlueprint.Cell cell : typedBlueprint.cells()) {
            try {
                BlockPos position = new BlockPos(
                        cell.position().x(), cell.position().y(), cell.position().z());
                BlockState state = stateOf(cell);
                if (VanillaPlacementRecipeResolver.isSecondaryState(state)) {
                    if (!multipartHosts.contains(
                            VanillaPlacementRecipeResolver.hostPosition(position, state))) {
                        designError = designError == null
                                ? "multipart_secondary_without_host" : designError;
                    }
                    // DoublePlantBlock's normal item interaction creates the upper half as part of
                    // the lower-host action.  Never turn an encoded secondary row into a second
                    // material unit or a second useOn attempt.
                    continue;
                }
                cells.add(new CellSpec(position, state, cell.logicalRecipeId(),
                        cell.blockEntityPayload()));
            } catch (RuntimeException unsupportedState) {
                designError = designError == null ? "blueprint_state_unresolved" : designError;
            }
        }
        if (cells.size() > MAX_CELLS) {
            throw new IllegalArgumentException("too many schematic cells");
        }
        return List.copyOf(cells);
    }

    /** Resolves the blueprint's canonical registry id and bounded property vector fail-closed. */
    private static BlockState stateOf(SchematicBlueprint.Cell cell) {
        ResourceLocation id = ResourceLocation.tryParse(cell.blockId());
        if (id == null) {
            throw new IllegalArgumentException("blueprint block id is invalid");
        }
        Block block = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        if (block == null || !id.equals(BuiltInRegistries.BLOCK.getKey(block))) {
            throw new IllegalArgumentException("blueprint block id is not registered");
        }
        BlockState state = block.defaultBlockState();
        for (Map.Entry<String, String> propertyValue : cell.properties().entrySet()) {
            Property<?> property = block.getStateDefinition().getProperty(propertyValue.getKey());
            if (property == null) {
                throw new IllegalArgumentException("blueprint property is not registered");
            }
            state = setProperty(state, property, propertyValue.getValue());
        }
        return state;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState setProperty(BlockState state, Property<?> property, String value) {
        Optional<?> parsed = property.getValue(value);
        if (parsed.isEmpty()) {
            throw new IllegalArgumentException("blueprint property value is invalid");
        }
        return state.setValue((Property) property, (Comparable) parsed.get());
    }

    private static List<BlockPos> positionsOf(SchematicBlueprint typedBlueprint, String accessor) {
        Objects.requireNonNull(typedBlueprint, "blueprint");
        List<SchematicBlueprint.Point> points = switch (accessor) {
            case "requiredAirCells" -> typedBlueprint.requiredAirCells();
            case "actionClearanceCells" -> typedBlueprint.actionClearanceCells();
            default -> throw new IllegalArgumentException("unsupported blueprint point set");
        };
        List<BlockPos> positions = new ArrayList<>(points.size());
        for (SchematicBlueprint.Point point : points) {
            positions.add(new BlockPos(point.x(), point.y(), point.z()));
        }
        return List.copyOf(positions);
    }

    private static String dimensionsOf(SchematicBlueprint.Dimensions dimensions) {
        Objects.requireNonNull(dimensions, "dimensions");
        return dimensions.width() + "x" + dimensions.height() + "x" + dimensions.depth();
    }

    private static String normalizeRotation(String value) {
        if (value == null || value.isBlank()) return "NORTH";
        String token = value.strip().toUpperCase(java.util.Locale.ROOT);
        return switch (token) {
            case "NORTH", "0", "R0", "DEGREES_0" -> "NORTH";
            case "EAST", "90", "R90", "CW90", "CLOCKWISE_90" -> "EAST";
            case "SOUTH", "180", "R180", "CW180", "CLOCKWISE_180" -> "SOUTH";
            case "WEST", "270", "-90", "R270", "CCW90", "COUNTERCLOCKWISE_90" -> "WEST";
            default -> throw new IllegalArgumentException("unknown cardinal rotation");
        };
    }

    private static int quarterTurns(String value) {
        return switch (normalizeRotation(value)) {
            case "NORTH" -> 0;
            case "EAST" -> 1;
            case "SOUTH" -> 2;
            case "WEST" -> 3;
            default -> throw new IllegalStateException("rotation token not normalized");
        };
    }

    private static String hashCells(List<PlannedCell> cells) {
        String canonical = cells.stream().map(cell -> cell.unitId() + "=" + cell.desired())
                .sorted().reduce("", (left, right) -> left + "|" + right);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest) {
                result.append(Character.forDigit((value >>> 4) & 0xf, 16));
                result.append(Character.forDigit(value & 0xf, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Computes the WS1 canonical oriented digest from the frozen blueprint, never from live state. */
    private String orientedBlueprintHash() {
        try {
            SchematicBlueprint.CardinalRotation rotation = cardinalRotation(rotationToken);
            return SchematicBlueprintCodec.orientedFingerprintSha256(
                    frozenBlueprint, rotation, new SchematicBlueprintCodec.RotationTransformer() {
                        @Override
                        public Map<String, String> rotateProperties(
                                SchematicBlueprint.Cell cell,
                            SchematicBlueprint.CardinalRotation ignored) {
                            BlockState rotated = rotateState(stateOf(cell), quarterTurns(rotationToken));
                            Map<String, String> result = new java.util.LinkedHashMap<>();
                            for (String propertyName : cell.properties().keySet()) {
                                Property<?> property = rotated.getBlock().getStateDefinition()
                                        .getProperty(propertyName);
                                if (property == null) {
                                    throw new IllegalArgumentException("rotated property disappeared");
                                }
                                result.put(propertyName, propertyValueName(property,
                                        propertyValue(rotated, property)));
                            }
                            return result;
                        }

                        @Override
                        public BlockEntityPayloadBridge.Payload rotatePayload(
                                SchematicBlueprint.Cell cell,
                                SchematicBlueprint.CardinalRotation ignored) {
                            BlockEntityPayloadBridge.Payload payload = cell.blockEntityPayload();
                            if (payload == null) return null;
                            return policy.payloadRuntime().rotate(payload, rotationToken);
                        }
                    });
        } catch (RuntimeException unsupported) {
            designError = designError == null ? "oriented_fingerprint_unavailable" : designError;
            return hashCells(cells);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String propertyValueName(Property<?> property, Comparable<?> value) {
        return ((Property) property).getName(value);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Comparable<?> propertyValue(BlockState state, Property<?> property) {
        return (Comparable<?>) state.getValue((Property) property);
    }

    private static SchematicBlueprint.CardinalRotation cardinalRotation(String rotation) {
        return switch (normalizeRotation(rotation)) {
            case "NORTH" -> SchematicBlueprint.CardinalRotation.NORTH;
            case "EAST" -> SchematicBlueprint.CardinalRotation.EAST;
            case "SOUTH" -> SchematicBlueprint.CardinalRotation.SOUTH;
            case "WEST" -> SchematicBlueprint.CardinalRotation.WEST;
            default -> throw new IllegalStateException("rotation token not normalized");
        };
    }

    private static boolean payloadContractValid(BlockEntityPayloadBridge.Payload payload) {
        if (payload == null) return true;
        if (payload.safetyClass() == BlockEntityPayloadBridge.SafetyClass.UNSAFE_DENIED) return false;
        return payload.blockEntityId().matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                && payload.adapterId().matches("[a-z0-9_.-]+(?::[a-z0-9_./-]+)?");
    }

    private static boolean revisionMatches(
            SchematicCatalogEntry.RevisionKey expected,
            SchematicCatalogEntry entry,
            String actualToken) {
        return expected != null
                && (entry.revisionKey().equals(expected)
                || entry.revisionKey().stableId().equals(expected.stableId()))
                && entry.revisionKey().stableId().equals(actualToken);
    }

    private static String token(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > 160 || !value.matches("[A-Za-z0-9_.:/-]+")) {
            throw new IllegalArgumentException(field + " is not a bounded token");
        }
        return value;
    }

    private static String bounded(String value) {
        if (value == null || value.isBlank()) return "internal_contract_failure";
        String checked = value.strip().replaceAll("[^a-zA-Z0-9_.-]", "_").toLowerCase(java.util.Locale.ROOT);
        return checked.length() <= 64 ? checked : checked.substring(0, 64);
    }

    private int completedUnitCount() {
        if (controller != null && controller.getWorld() != null) {
            int exact = 0;
            for (PlannedCell cell : cells) {
                if (!loadedFootprint(cell.target(), cell.desired())) {
                    if (ownedPositions.contains(cell.target())) exact++;
                    continue;
                }
                boolean payloadExact = cell.source().payload() == null;
                try {
                    if (!payloadExact) {
                        payloadExact = policy.payloadRuntime().matches(cell.source().payload(),
                                controller.getWorld().getBlockEntity(cell.target()));
                    }
                } catch (RuntimeException unavailable) {
                    payloadExact = false;
                }
                if (VanillaPlacementRecipeResolver.footprintExact(
                        controller.getWorld(), cell.target(), cell.desired()) && payloadExact) {
                    exact++;
                }
            }
            return exact;
        }
        return (int) Math.min(cells.size(), ownedPositions.size());
    }

    static String firstReasonForClassification(
            SchematicRepairPlan plan, SchematicRepairPlan.Classification classification) {
        if (classification == null) return "internal_contract_failure";
        String fallback = switch (classification) {
            case FOREIGN_CONFLICT -> "foreign_conflict";
            case UNSAFE -> "unsafe";
            default -> "internal_contract_failure";
        };
        if (plan == null) return fallback;
        return plan.units().stream()
                .filter(unit -> unit.classification() == classification)
                .map(SchematicRepairPlan.Unit::reasonToken)
                .filter(reasonToken -> reasonToken != null && !reasonToken.isBlank())
                .findFirst()
                .orElse(fallback);
    }

    /** Disk-only bounded evidence for a terminal live-plan classification. */
    private void logTerminalPlanDiagnostic(
            SchematicBuildOutcome.Status status,
            SchematicRepairPlan.Classification classification,
            String reasonToken) {
        SchematicRepairPlan.Unit blocker = repairPlan == null ? null : repairPlan.units().stream()
                .filter(unit -> unit.classification() == classification)
                .findFirst()
                .orElse(null);
        String blockerDetails = blocker == null
                ? "none"
                : "pos=" + bounded(encodePosition(blocker.target()))
                        + ",expected=" + bounded(blocker.desiredState().toString())
                        + ",observed=" + bounded(blocker.observed().toString());
        Debug.logInternal(
                "[SchematicBuildTask] terminal-plan operation=%s status=%s classification=%s reason=%s "
                        + "counts=exact:%d,missing:%d,owned_drift:%d,foreign_conflict:%d,unloaded:%d,unsafe:%d "
                        + "blocker=%s",
                operationId,
                status == null ? "unknown" : status.name().toLowerCase(java.util.Locale.ROOT),
                classification == null ? "unknown" : classification.name().toLowerCase(java.util.Locale.ROOT),
                bounded(reasonToken),
                classificationCount(SchematicRepairPlan.Classification.EXACT),
                classificationCount(SchematicRepairPlan.Classification.REPAIRABLE_MISSING),
                classificationCount(SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT),
                classificationCount(SchematicRepairPlan.Classification.FOREIGN_CONFLICT),
                classificationCount(SchematicRepairPlan.Classification.UNLOADED),
                classificationCount(SchematicRepairPlan.Classification.UNSAFE),
                blockerDetails);
    }

    private long classificationCount(SchematicRepairPlan.Classification classification) {
        return repairPlan == null ? 0L : repairPlan.units().stream()
                .filter(unit -> unit.classification() == classification)
                .count();
    }

    private void beginStep(String stepId) {
        beginStep(stepId, UUID.randomUUID());
    }

    private void beginStep(String stepId, UUID attemptId) {
        if (keyedActiveChild != null
                && keyedActiveChild.state() != SchematicBuildKeyedStepExecutor.State.SETTLED) {
            throw new IllegalStateException("schematic keyed child must settle before the next step");
        }
        clearKeyedChild();
        String checkedStep = token(stepId, "stepId");
        UUID checkedAttempt = Objects.requireNonNull(attemptId, "attemptId");
        if (preparingRecoveredKeyedChild && recoveredKeyedChild != null
                && recoveredKeyedChild.stepId().equals(keyedStepId(checkedStep))
                && recoveredKeyedChild.stepKind().equals(
                activeChildKind.name().toLowerCase(java.util.Locale.ROOT))) {
            checkedAttempt = recoveredKeyedChild.attemptId();
        }
        activeStepId = checkedStep;
        activeAttemptId = checkedAttempt;
        boundKeyedStepExecutor = rootKeyedStepExecutor;
    }

    /** RecoverySchema step IDs are deliberately narrower than the task's diagnostic unit IDs. */
    private static String keyedStepId(String stepId) {
        String checked = Objects.requireNonNull(stepId, "stepId")
                .replaceAll("[^A-Za-z0-9._-]", "_");
        if (checked.length() <= 64) return checked;
        String digest = sha256(checked);
        return checked.substring(0, 47) + "_" + digest.substring(0, 16);
    }

    private static String encodePosition(BlockPos position) {
        return position.getX() + ":" + position.getY() + ":" + position.getZ();
    }

    static String repairUnitId(String identity, BlockPos position) {
        String checkedIdentity = token(identity, "repair unit identity");
        String coordinates = encodePosition(Objects.requireNonNull(position, "position"));
        String candidate = checkedIdentity + "/" + coordinates;
        return candidate.length() <= 128
                ? candidate
                : sha256(checkedIdentity) + "/" + coordinates;
    }

    private static BlockPos decodePosition(String value) {
        String[] parts = value.split(":", -1);
        if (parts.length != 3) throw new IllegalArgumentException("invalid scaffold position");
        try {
            return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("invalid scaffold position", invalid);
        }
    }

    private boolean loaded(BlockPos position) {
        try {
            return controller.getChunkTracker().isChunkLoaded(position);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static SchematicBuildOutcome.Status deadlineStatus(boolean unloadedWait) {
        return unloadedWait ? SchematicBuildOutcome.Status.UNLOADED
                : SchematicBuildOutcome.Status.TIMEOUT;
    }

    private boolean waitingOnUnloadedFootprint() {
        if (!"chunk_unloaded".equals(reason)) return false;
        for (PlannedCell cell : cells) {
            if (!loadedFootprint(cell.target(), cell.desired())) return true;
        }
        for (SchematicPrestateClearPlan.Entry entry : prestateClearPlan.entries()) {
            if (!loaded(entry.position())) return true;
        }
        for (BlockPos position : requiredAir) if (!loaded(position)) return true;
        for (BlockPos position : actionClearance) if (!loaded(position)) return true;
        for (SchematicScaffoldFeasibility.ActionPlan action : frozenActionPlans.values()) {
            for (SchematicScaffoldFeasibility.SupportPathStep step : action.supportPath()) {
                if (!loaded(step.position())) return true;
            }
        }
        if (recoveredPending != null && !loaded(recoveredPending.target())) return true;
        for (BlockPos position : ownedScaffold) if (!loaded(position)) return true;
        return false;
    }

    private String currentDimension() {
        return controller.getWorld().dimension().location().toString();
    }

    static String stateFingerprint(BlockState state) {
        try {
            return new MinecraftResourceKeyAdapter().stateFingerprint(Objects.requireNonNull(state, "state"));
        } catch (RuntimeException unavailable) {
            return "state_fingerprint_unavailable";
        }
    }
}
