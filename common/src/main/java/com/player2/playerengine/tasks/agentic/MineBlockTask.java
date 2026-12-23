package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.HarvestStatus;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.PathCheckpoint;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.MaterialAcquisition;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.process.BuilderProcess;
import net.minecraft.network.chat.Component;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskCheckpointCapture;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskCheckpointSource;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.tasks.movement.PickupDroppedItemTask;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.MiningRequirement;
import com.player2.playerengine.util.helpers.ItemHelper;
import com.player2.playerengine.util.helpers.StorageHelper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Generic agentic block-mining step (WS4). Resolves the target block's required tool tier
 * (deterministically, WS2 {@link ToolRequirementResolver}), ensures a sufficient tool is held
 * (WS3 {@link ToolAcquisitionTask}), then breaks the nearest matching block(s) within radius and
 * collects their drops — detecting and reporting the vanilla "wrong tool = no drops" degradation to
 * BOTH the player chat and the model command-completion feedback (DESIGN.md §3).
 *
 * <p><b>Design invariants (HARD — violating any is a defect):</b>
 * <ul>
 *   <li>Tool resolution is 100% deterministic — no model calls, no {@code AiTaskClass}/deepsearch.
 *       Tier comes only from {@link MiningRequirement}/{@link StorageHelper} via
 *       {@link ToolRequirementResolver}.</li>
 *   <li>Never calls {@code isCorrectToolForDrops}, {@code Tier.getLevel()}, {@code Tier.getTag()}, or
 *       {@code TierSortingRegistry} — that divergence is confined to {@code MiningRequirement}.</li>
 *   <li>{@code mine_block} NEVER auto-stores: the only outcome is materials in inventory. It never
 *       deposits, reserves, releases, frees, or clears the MINED PRODUCT. The only reservation calls
 *       (inside {@link ToolAcquisitionTask}) are for the pickaxe TOOL draw.</li>
 *   <li>No-drops-on-wrong-tool is OBSERVED, never fabricated. Clean success only when
 *       {@code mineDegradation == CLEAN} and {@code minedNoDrops == 0}.</li>
 *   <li>Common-module only; byte-identical across branches.</li>
 * </ul>
 */
public final class MineBlockTask extends Task implements TransientlyResumableTask,
        LiveTaskCheckpointSource<MineBlockRecoveryAdapter.Checkpoint> {

    private enum Phase {
        RESOLVING,
        ACQUIRING_TOOL,
        FINDING_BLOCK,
        PROBING_PATH,
        ACQUIRING_PATH_MATERIAL,
        BREAKING,
        COLLECTING,
        SETTLING,
        DONE,
        PARTIAL,
        FAILED
    }

    /**
     * Coarse terminal classification for the standalone {@code mine} command surface. The agentic
     * {@code mine_block} step does NOT read this — it routes via the run-state mine slot. The
     * command callback reads {@link #outcome()} to produce its single dual-audience terminal report.
     */
    public enum OutcomeKind {
        CLEAN_SUCCESS,
        PARTIAL_NO_DROPS,
        PARTIAL_TIMEOUT,
        PARTIAL_RANGE_EXHAUSTED,
        PARTIAL_DROPS_LOST,
        PARTIAL_PATH_MATERIAL,
        PARTIAL_BLOCKS_SKIPPED,
        FAILED
    }

    /** Typed gate for a reconstructed exact-position receipt before any fresh scan may run. */
    public enum RecoveredTargetAvailability {
        READY,
        WAITING_CONTEXT,
        DEADLINE_UNAVAILABLE,
        DIMENSION_UNAVAILABLE
    }

    /**
     * Why a non-no-drops partial terminated, so {@link #finishPartial} can pick the truthful
     * {@link OutcomeKind} (and reason token) for BOTH audiences (DESIGN.md §3). The no-drops branch
     * ({@code minedNoDrops > 0}) ALWAYS wins as {@link OutcomeKind#PARTIAL_NO_DROPS} regardless of the
     * cause passed; this enum only resolves the else-branch.
     * <ul>
     *   <li>{@link #TIMEOUT} — genuine overall timeout; more blocks may remain, retrying can continue.</li>
     *   <li>{@link #RANGE_EXHAUSTED} — no more matching blocks within range; the bot must relocate.</li>
     *   <li>{@link #DROPS_UNREACHABLE} — one or more correct-tool breaks produced a drop that could not be
     *       reached within the pickup budget (fell into water/void). The ore WAS destroyed, so this is still
     *       a partial SUCCESS with a visible degradation — never a failure.</li>
     *   <li>{@link #BLOCKS_SKIPPED} — matching blocks are left in range, but all of them were given up on.</li>
     * </ul>
     */
    private enum PartialCause {
        TIMEOUT,
        RANGE_EXHAUSTED,
        DROPS_UNREACHABLE,
        PATH_MATERIAL,
        BLOCKS_SKIPPED
    }

    /** What the current target needs this tick. The order is the order of the checks; the first match wins. */
    enum TargetCase {
        /** The block is already broken; COLLECTING and recovery own it. */
        PENDING_HARVEST,
        MISSING_CHUNK,
        BROKEN,
        CHANGED_TARGET,
        FAILED_ROUTE,
        STALLED_BREAK,
        WORKING
    }

    /**
     * What is known about the current target. While its chunk isn't ready, nothing about its block is.
     *
     * @param sameBlock  the block that was chosen is still there
     * @param brokenAway the position holds another state now, and that is air or a plain fluid
     */
    record TargetFacts(boolean pendingHarvest, boolean chunkReady, boolean breakStarted, boolean sameBlock,
            boolean brokenAway, boolean routeFailed, boolean stalled) {
    }

    static TargetCase classifyTarget(TargetFacts facts) {
        if (facts.pendingHarvest()) return TargetCase.PENDING_HARVEST;
        if (!facts.chunkReady()) return TargetCase.MISSING_CHUNK;
        if (!facts.sameBlock()) {
            return facts.breakStarted() && facts.brokenAway() ? TargetCase.BROKEN : TargetCase.CHANGED_TARGET;
        }
        if (facts.routeFailed()) return TargetCase.FAILED_ROUTE;
        return facts.stalled() ? TargetCase.STALLED_BREAK : TargetCase.WORKING;
    }

    /**
     * The result of a run that has nothing left to choose.
     *
     * @param lastGivenUp     the result of the last target given up since the last broken block, or null
     * @param skippedInRange  a block would be selectable without the skip list
     */
    static String resultWithoutTarget(String lastGivenUp, boolean skippedInRange, boolean minedAny) {
        if (lastGivenUp != null) return lastGivenUp;
        if (skippedInRange) return MineSkipReport.REASON;
        return minedAny ? "no_more_blocks_in_range" : "no_target_block_in_range";
    }

    /** Whether a break has finished. Water that flows into the hole doesn't hide it. */
    static boolean brokenAway(BlockState state) {
        return state.isAir() || state.getBlock() instanceof LiquidBlock;
    }

    /** The skip-list part of one selection query. It counts what only another request's entries leave out. */
    static final class SkipFilter {
        private final MineTargetSkipList skips;
        private final String dimension;
        private final long gameTime;
        private final long requestId;
        private final Vec3 origin;
        private final double radius;
        private int earlier;

        SkipFilter(MineTargetSkipList skips, String dimension, long gameTime, long requestId, Vec3 origin,
                double radius) {
            this.skips = skips;
            this.dimension = dimension;
            this.gameTime = gameTime;
            this.requestId = requestId;
            this.origin = origin;
            this.radius = radius;
        }

        boolean allows(BlockPos pos, String blockId) {
            Optional<MineTargetSkipList.Entry> entry = skips.find(dimension, pos, blockId, gameTime);
            if (entry.isEmpty()) return true;
            if (entry.get().requestId() != requestId && withinRadius(origin, pos, radius)) earlier++;
            return false;
        }

        int earlier() {
            return earlier;
        }
    }

    /**
     * Single typed terminal outcome (null until a terminal method runs), mirroring
     * {@code SmeltDeferredTask.Outcome}. {@code reasonToken} is the raw machine token the task emitted
     * (the command humanizes it for both audiences); it is null on clean success.
     */
    public record Outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String blockId,
            String reasonToken, int pathAcquired, int pathExcavated, String pathFailure, MineSkipReport skips) {
        public Outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String blockId,
                String reasonToken, int pathAcquired, int pathExcavated, String pathFailure) {
            this(kind, mined, noDrops, lostDrops, blockId, reasonToken, pathAcquired, pathExcavated, pathFailure,
                    MineSkipReport.NONE);
        }

        public Outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String blockId,
                String reasonToken) { this(kind, mined, noDrops, lostDrops, blockId, reasonToken, 0, 0, null); }
    }

    private final MineBlockParams params;
    private final AgenticRunRegistry.AgenticRunState runState;
    private final MaterialReservationService ledger;
    private final int durableMaximumBlocks;
    private final int priorMutatedBlocks;
    private final long priorCreditedUnits;
    private final long recoveryHardDeadlineEpochMs;
    private long recoveryRemainingActiveTicks;

    /** Recorded once, on the terminal path; null while the task is still running or was interrupted. */
    private Outcome outcome;

    private Phase phase = Phase.RESOLVING;
    private boolean finished;

    /** Resolved target blocks (a single registry block, or all members of a block tag). */
    private final Set<Block> targetBlocks = new LinkedHashSet<>();
    /** Resolved minimum tool requirement for the target. */
    private MiningRequirement requirement = MiningRequirement.HAND;

    /**
     * Wall-clock budget for chasing a single break's drop before abandoning it as unreachable. Long
     * enough for slow land pathing to a normal drop, short enough to give up on a water/void-trapped
     * drop well before the 120s overall timeout. NOTE: this BOUNDS the unreachable-drop chase — it does
     * not PREVENT a short bounded path toward water during the budget window (the pickup child may walk
     * the bot a little way before the budget trips). A MineBlockParams knob does not exist for this, so a
     * constant is used deliberately.
     */
    private static final long PICKUP_BUDGET_MS = 10_000L;

    private long startMs;
    private long settleStartMs = -1L;
    /** Dedicated per-break pickup-chase timer (NOT shared with settleStartMs). -1L when not chasing. */
    private long pickupStartMs = -1L;

    /**
     * Ground-truth pickup baseline, captured the instant {@link #pickupChild} is created.
     * {@link PickupDroppedItemTask} extends {@code AbstractDoToClosestObjectTask} — it is an INFINITE
     * task that NEVER flips {@code isFinished()}/{@code stopped()} on its own; when no target drop
     * remains it just wanders. So collection CANNOT be detected from the child finishing — it is
     * detected from world/inventory STATE instead: a positive delta of {@link #pickupItem}'s inventory
     * count versus {@link #pickupPreCount} means the item entered the inventory (including by the
     * vanilla proximity auto-pickup that fires while the child is still pathing). {@link #pickupTarget}
     * is the tracked drop entity, used both to corroborate the success predicate (it must be removed,
     * i.e. picked up/merged) and at budget-expiry to distinguish a destroyed drop (void/fire/lava) from
     * one that is still physically present but unreachable. {@link #pickupExpected} is this break's drop
     * stack size: success requires the inventory delta to reach it (so an unrelated same-type item
     * trickling in cannot be mistaken for THIS drop). All null/-1 when not chasing.
     */
    private Item pickupItem;
    private int pickupPreCount = -1;
    private int pickupExpected = -1;
    private ItemEntity pickupTarget;

    private int minedTotal;
    /** Blocks broken with an insufficient tool (vanilla suppressed their drops). Never fabricated. */
    private int minedNoDrops;
    /** Correct-tool breaks whose drop could not be reached within {@link #PICKUP_BUDGET_MS}. */
    private int lostDrops;

    /** Position currently being broken. */
    private BlockPos activePos;
    private String activeBlockId;
    private DestroyBlockTask breakChild;
    private PickupDroppedItemTask pickupChild;

    /**
     * Per-iteration flag: the held tool did NOT meet the block's requirement at break time, so this
     * break yields no drops. Set in BREAKING, consumed and cleared in COLLECTING.
     */
    private boolean usedWrongTool;

    private ToolAcquisitionTask acquireChild;
    private final List<MineBlockRecoveryAdapter.HarvestReceipt> harvestReceipts = new ArrayList<>();
    private int pendingHarvestSequence = -1;
    private boolean resumeStartPending;
    private boolean recoveredPendingHarvest;
    private String pathTargetDimension;
    private BlockPos pathOrigin;
    private int routeGeneration;
    private int probeRetryTicks;
    private int probeFailures;
    private int pathExcursions;
    private int pathAcquired;
    private int pathExcavated;
    private String pathFailure;
    private boolean pathMaterialsAuthorized = true;
    private boolean pathRecheckRequested;
    private MaterialAcquisition materialCheckpoint;
    private MinePathMaterialTask materialChild;
    private MinePathMaterialTask.Evidence materialEvidence;
    private Set<BlockPos> routeFooting = Set.of();
    private MineLiveAccess live;

    /** 10 s for a requested chunk to load. */
    static final int CHUNK_WAIT_TICKS = 200;
    /** The same three tries as the route probe. */
    static final int MAX_BREAK_PATH_FAILURES = 3;
    /** Blocks given up since the last broken one; ends a run where nothing works. */
    static final int MAX_REJECTIONS = 8;
    private static final AtomicLong REQUEST_IDS = new AtomicLong();

    /** Marks this task's entries in the controller's skip list. */
    private final long requestId = REQUEST_IDS.incrementAndGet();
    /** One per chosen target; it survives a transient suspend. */
    private MineBlockProgressLimit progressLimit;
    private int chunkWaitTicks;
    private int breakPathFailures;
    private int rejections;
    /** The result of the last target given up since the last broken block. */
    private String lastGivenUp;
    private int skippedStalled;
    private int skippedNoRoute;
    /** From the last selection query; part of the report only once the run has ended. */
    private int skippedEarlier;

    public MineBlockTask(
            MineBlockParams params,
            AgenticRunRegistry.AgenticRunState runState,
            MaterialReservationService ledger) {
        this(params, runState, ledger, params.maxBlocks(), 0);
    }

    /** Recovered-root constructor retaining the original target bound across repeated handoffs. */
    public MineBlockTask(
            MineBlockParams params,
            AgenticRunRegistry.AgenticRunState runState,
            MaterialReservationService ledger,
            int durableMaximumBlocks,
            int priorMutatedBlocks) {
        this(params, runState, ledger, durableMaximumBlocks, priorMutatedBlocks, null);
    }

    /** Recovered-root constructor retaining one exact pending break/pickup boundary. */
    public MineBlockTask(
            MineBlockParams params,
            AgenticRunRegistry.AgenticRunState runState,
            MaterialReservationService ledger,
            int durableMaximumBlocks,
            int priorMutatedBlocks,
            MineBlockRecoveryAdapter.HarvestReceipt pendingHarvest) {
        this(params, runState, ledger, durableMaximumBlocks, priorMutatedBlocks,
                pendingHarvest, Long.MAX_VALUE);
    }

    /** Recovered-root constructor retaining the original whole-operation wall-clock deadline. */
    public MineBlockTask(
            MineBlockParams params,
            AgenticRunRegistry.AgenticRunState runState,
            MaterialReservationService ledger,
            int durableMaximumBlocks,
            int priorMutatedBlocks,
            MineBlockRecoveryAdapter.HarvestReceipt pendingHarvest,
            long recoveryHardDeadlineEpochMs) {
        this(params, runState, ledger, durableMaximumBlocks, priorMutatedBlocks,
                pendingHarvest, recoveryHardDeadlineEpochMs, Long.MAX_VALUE);
    }

    /** Recovered-root constructor retaining both wall-clock and active-tick budgets. */
    public MineBlockTask(
            MineBlockParams params,
            AgenticRunRegistry.AgenticRunState runState,
            MaterialReservationService ledger,
            int durableMaximumBlocks,
            int priorMutatedBlocks,
            MineBlockRecoveryAdapter.HarvestReceipt pendingHarvest,
            long recoveryHardDeadlineEpochMs,
            long recoveryRemainingActiveTicks) {
        this(params, runState, ledger, durableMaximumBlocks, priorMutatedBlocks, 0L,
                pendingHarvest, recoveryHardDeadlineEpochMs, recoveryRemainingActiveTicks);
    }

    /** Recovered-root constructor retaining cumulative credited output across repeated handoffs. */
    public MineBlockTask(
            MineBlockParams params,
            AgenticRunRegistry.AgenticRunState runState,
            MaterialReservationService ledger,
            int durableMaximumBlocks,
            int priorMutatedBlocks,
            long priorCreditedUnits,
            MineBlockRecoveryAdapter.HarvestReceipt pendingHarvest,
            long recoveryHardDeadlineEpochMs,
            long recoveryRemainingActiveTicks) {
        this.params = params;
        this.runState = runState;
        this.ledger = ledger;
        this.live = new MineLiveAccess.Game(() -> controller, ledger);
        if (durableMaximumBlocks < 1 || priorMutatedBlocks < 0
                || priorMutatedBlocks > durableMaximumBlocks) {
            throw new IllegalArgumentException("invalid recovered mine bounds");
        }
        this.durableMaximumBlocks = durableMaximumBlocks;
        this.priorMutatedBlocks = priorMutatedBlocks;
        RecoverySchema.requireUnits(priorCreditedUnits, "mine prior credited units");
        if (priorCreditedUnits > 0L && priorMutatedBlocks == 0) {
            throw new IllegalArgumentException("mine credited units require a prior mutation");
        }
        this.priorCreditedUnits = priorCreditedUnits;
        if (recoveryHardDeadlineEpochMs <= 0L) {
            throw new IllegalArgumentException("invalid recovered mine deadline");
        }
        if (recoveryRemainingActiveTicks < 0L) {
            throw new IllegalArgumentException("invalid recovered mine active-tick budget");
        }
        this.recoveryHardDeadlineEpochMs = recoveryHardDeadlineEpochMs;
        this.recoveryRemainingActiveTicks = recoveryRemainingActiveTicks;
        if (pendingHarvest != null) {
            if (pendingHarvest.status() != HarvestStatus.BROKEN_PENDING_CREDIT
                    && pendingHarvest.status() != HarvestStatus.OUTPUT_OBSERVED) {
                throw new IllegalArgumentException("recovered mine receipt is not pending");
            }
            this.harvestReceipts.add(pendingHarvest);
            this.pendingHarvestSequence = 0;
            this.activePos = new BlockPos(
                    pendingHarvest.position().x(), pendingHarvest.position().y(),
                    pendingHarvest.position().z());
            this.activeBlockId = pendingHarvest.blockId();
            this.resumeStartPending = true;
            this.recoveredPendingHarvest = true;
        }
    }

    /** Test seam: replaces the calls that need a running game before the first tick. */
    MineBlockTask withLiveAccess(MineLiveAccess access) {
        this.live = access;
        return this;
    }

    @Override
    public boolean isFinished() {
        return finished;
    }

    /** Single typed terminal outcome for the standalone {@code mine} command; null until terminal. */
    public Outcome outcome() {
        return outcome;
    }

    /** Durable state contains exact world facts, never child tasks or drop entity identity. */
    public MineBlockRecoveryAdapter.Checkpoint durableRecoveryCheckpoint(
            UUID operationId, long hardDeadlineEpochMs, long remainingActiveTickBudget) {
        return new MineBlockRecoveryAdapter.Checkpoint(
                MineBlockRecoveryAdapter.CHECKPOINT_VERSION,
                operationId,
                params.blockId(),
                durableMaximumBlocks,
                Math.round(params.radius() * 1000.0),
                Math.round(params.timeoutSeconds() * 1000.0),
                params.toolAcquireMaxContainers(),
                params.toolAcquireClimbBudget(),
                phase.name().toLowerCase(Locale.ROOT),
                priorMutatedBlocks,
                priorCreditedUnits,
                List.copyOf(harvestReceipts),
                hardDeadlineEpochMs,
                Math.min(remainingActiveTickBudget, recoveryRemainingActiveTicks),
                pathCheckpoint());
    }

    @Override
    public LiveTaskCheckpointCapture<MineBlockRecoveryAdapter.Checkpoint>
            captureLiveRecoveryCheckpoint(
                    UUID operationId,
                    long hardDeadlineEpochMs,
                    long remainingActiveTickBudget) {
        if (!resumeStartPending && !finished && !isTerminalPhase()) {
            return LiveTaskCheckpointCapture.failed("mine_not_quiesced");
        }
        snapshotMaterialChild();
        if (pathFailure != null && materialCheckpoint != null && materialCheckpoint.pending() != null) {
            return LiveTaskCheckpointCapture.failed(pathFailure);
        }
        String ambiguity = reconcileLiveHarvestEvidence();
        if (ambiguity != null) {
            return LiveTaskCheckpointCapture.failed(ambiguity);
        }
        if (harvestReceipts.stream().anyMatch(receipt ->
                receipt.status() == HarvestStatus.AMBIGUOUS)) {
            return LiveTaskCheckpointCapture.failed("mine_receipt_ambiguous");
        }
        return LiveTaskCheckpointCapture.captured(durableRecoveryCheckpoint(
                operationId, hardDeadlineEpochMs, remainingActiveTickBudget));
    }

    @Override
    protected void onStart() {
        boolean resuming = resumeStartPending;
        resumeStartPending = false;
        if (resuming && startMs == 0L) {
            startMs = System.currentTimeMillis();
        }
        if (!resuming) {
            this.startMs = System.currentTimeMillis();
            this.phase = Phase.RESOLVING;
        } else if (pendingHarvestSequence >= 0) {
            this.phase = Phase.COLLECTING;
        } else if (activePos != null) {
            this.phase = materialCheckpoint != null ? Phase.ACQUIRING_PATH_MATERIAL : Phase.PROBING_PATH;
        } else {
            this.phase = Phase.RESOLVING;
        }
        if (resuming && resolveTargetBlocks()) {
            requirement = MiningRequirement.HAND;
            for (Block block : targetBlocks) {
                MiningRequirement required = ToolRequirementResolver.requirementFor(block);
                if (required.ordinal() > requirement.ordinal()) requirement = required;
            }
        }
        if (activePos != null && pendingHarvestSequence < 0) installPathScopes();
        setDebugState(phase.name());
        report("mining " + describeTarget(), false);
    }

    @Override
    protected Task onTick() {
        if (finished) {
            return null;
        }
        if (recoveryRemainingActiveTicks <= 0L) {
            skipIdleTargetAtDeadline();
            terminateFailed("mine_timeout");
            return null;
        }
        if (recoveredPendingHarvest && !reconcileRecoveredPendingHarvest()) {
            if (recoveryRemainingActiveTicks != Long.MAX_VALUE) {
                recoveryRemainingActiveTicks--;
            }
            return null;
        }
        if (recoveryRemainingActiveTicks != Long.MAX_VALUE) {
            recoveryRemainingActiveTicks--;
        }

        // Overall timeout: partial-success if any block was mined, else a hard failure.
        double elapsedSec = (System.currentTimeMillis() - startMs) / 1000.0;
        if (System.currentTimeMillis() >= recoveryHardDeadlineEpochMs
                || elapsedSec >= params.timeoutSeconds() && phase != Phase.RESOLVING) {
            skipIdleTargetAtDeadline();
            snapshotMaterialChild();
            if (minedTotal > 0) {
                finishPartial("timeout after partial mine", PartialCause.TIMEOUT);
            } else {
                terminateFailed("mine_timeout");
            }
            return null;
        }

        switch (phase) {
            case RESOLVING:
                return resolve();
            case ACQUIRING_TOOL:
                return acquireTool();
            case FINDING_BLOCK:
                return findBlock();
            case PROBING_PATH:
                return probePath();
            case ACQUIRING_PATH_MATERIAL:
                return acquirePathMaterial();
            case BREAKING:
                return breakBlock();
            case COLLECTING:
                return collect();
            case SETTLING:
                return settle();
            case DONE:
            case PARTIAL:
            case FAILED:
            default:
                return null;
        }
    }

    /** Revalidates the exact break target before a reconstructed task may scan or mutate elsewhere. */
    private boolean reconcileRecoveredPendingHarvest() {
        if (pendingHarvestSequence < 0 || pendingHarvestSequence >= harvestReceipts.size()
                || activePos == null || activeBlockId == null) {
            terminateFailed("mine_pending_checkpoint_invalid");
            return false;
        }
        MineBlockRecoveryAdapter.HarvestReceipt receipt = harvestReceipts.get(pendingHarvestSequence);
        String currentDimension = controller == null || controller.getWorld() == null
                ? null : controller.getWorld().dimension().location().toString();
        boolean loaded = controller != null && controller.getWorld() != null
                && MinePathMaterialProbe.loaded(controller.getWorld(), activePos);
        RecoveredTargetAvailability availability = classifyRecoveredTargetAvailability(
                currentDimension, receipt.position().dimensionId(), loaded,
                recoveryHardDeadlineEpochMs, System.currentTimeMillis(),
                recoveryRemainingActiveTicks);
        if (availability == RecoveredTargetAvailability.WAITING_CONTEXT) {
            setDebugState("WAITING_PENDING_MINE_CHUNK");
            return false;
        }
        if (availability == RecoveredTargetAvailability.DEADLINE_UNAVAILABLE) {
            terminateFailed("mine_timeout");
            return false;
        }
        if (availability == RecoveredTargetAvailability.DIMENSION_UNAVAILABLE) {
            terminateFailed("mine_pending_checkpoint_invalid");
            return false;
        }
        var live = MinePathMaterialProbe.liveState(controller, activePos);
        ResourceLocation liveId = BuiltInRegistries.BLOCK.getKey(live.getBlock());
        if (liveId != null && activeBlockId.equals(liveId.toString())) {
            harvestReceipts.remove(pendingHarvestSequence);
            pendingHarvestSequence = -1;
            activePos = null;
            activeBlockId = null;
            recoveredPendingHarvest = false;
            phase = Phase.RESOLVING;
            return false;
        }
        if (!brokenAway(live)) {
            terminateFailed("mine_pending_block_drift");
            return false;
        }
        minedTotal = Math.max(minedTotal, 1);
        recoveredPendingHarvest = false;
        phase = Phase.COLLECTING;
        return true;
    }

    /** Pure deadline/dimension gate used by deterministic recovery tests. */
    public static RecoveredTargetAvailability classifyRecoveredTargetAvailability(
            String currentDimension,
            String receiptDimension,
            boolean targetLoaded,
            long hardDeadlineEpochMs,
            long nowEpochMs) {
        return classifyRecoveredTargetAvailability(
                currentDimension, receiptDimension, targetLoaded,
                hardDeadlineEpochMs, nowEpochMs, Long.MAX_VALUE);
    }

    public static RecoveredTargetAvailability classifyRecoveredTargetAvailability(
            String currentDimension,
            String receiptDimension,
            boolean targetLoaded,
            long hardDeadlineEpochMs,
            long nowEpochMs,
            long remainingActiveTicks) {
        if (receiptDimension == null || receiptDimension.isBlank()
                || currentDimension != null && !receiptDimension.equals(currentDimension)) {
            return RecoveredTargetAvailability.DIMENSION_UNAVAILABLE;
        }
        if (targetLoaded && currentDimension != null) {
            return RecoveredTargetAvailability.READY;
        }
        return nowEpochMs >= hardDeadlineEpochMs || remainingActiveTicks <= 0L
                ? RecoveredTargetAvailability.DEADLINE_UNAVAILABLE
                : RecoveredTargetAvailability.WAITING_CONTEXT;
    }

    // ---------------------------------------------------------------------------------- RESOLVING

    private Task resolve() {
        if (!resolveTargetBlocks()) {
            terminateFailed("unknown_block_id");
            return null;
        }
        // Deterministic tier resolution: the strictest requirement across the resolved target set, so
        // a tag of mixed-tier blocks demands a tool able to mine the hardest member for drops.
        this.requirement = MiningRequirement.HAND;
        for (Block block : targetBlocks) {
            MiningRequirement req = ToolRequirementResolver.requirementFor(block);
            if (req.ordinal() > this.requirement.ordinal()) {
                this.requirement = req;
            }
        }
        this.phase = ToolRequirementResolver.isHandOnly(requirement)
                ? Phase.FINDING_BLOCK
                : Phase.ACQUIRING_TOOL;
        setDebugState(phase.name() + " req=" + requirement);
        return null;
    }

    /**
     * Resolves {@link MineBlockParams#blockId()} into {@link #targetBlocks}: a registry id
     * (e.g. {@code minecraft:stone}) yields a single block; a tag token (e.g. {@code mineable/pickaxe}
     * or {@code #minecraft:logs}) yields every block in that tag. Returns {@code false} when nothing
     * resolves (caller terminates with {@code unknown_block_id}).
     */
    private boolean resolveTargetBlocks() {
        targetBlocks.clear();
        String raw = params.blockId();
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String token = raw.trim();
        boolean tagSyntax = token.startsWith("#");
        if (tagSyntax) {
            token = token.substring(1);
        }
        // A "mineable/*" style path (no namespace, contains a slash) is unambiguously a tag token.
        boolean looksLikeTag = tagSyntax || (!token.contains(":") && token.contains("/"));
        String normalised = token.contains(":") ? token : "minecraft:" + token;
        ResourceLocation parsed = ResourceLocation.tryParse(normalised);
        if (parsed == null) {
            return false;
        }

        if (looksLikeTag) {
            return resolveTag(parsed);
        }

        // Try a direct registry block id first (the common case).
        Optional<Block> direct = BuiltInRegistries.BLOCK.getOptional(parsed);
        if (direct.isPresent()) {
            targetBlocks.add(direct.get());
            return true;
        }
        // Fall back to interpreting it as a tag (e.g. "logs", "base_stone_overworld").
        return resolveTag(parsed);
    }

    /** Collects every block belonging to the given tag id into {@link #targetBlocks}. */
    private boolean resolveTag(ResourceLocation tagId) {
        TagKey<Block> tag = TagKey.create(Registries.BLOCK, tagId);
        for (Block block : BuiltInRegistries.BLOCK) {
            // Defensive: a datapacked/modded block missing a resource key or holder must NOT crash the
            // whole mine (DESIGN: degradation is visible, never a crash). Skip any such block rather
            // than throwing — getResourceKey/getHolder are Optional precisely for this case.
            boolean inTag = BuiltInRegistries.BLOCK.getResourceKey(block)
                    .flatMap(BuiltInRegistries.BLOCK::getHolder)
                    .map(holder -> holder.is(tag))
                    .orElse(false);
            if (inTag) {
                targetBlocks.add(block);
            }
        }
        return !targetBlocks.isEmpty();
    }

    // ----------------------------------------------------------------------------- ACQUIRING_TOOL

    private Task acquireTool() {
        // Already holds a sufficient tool — skip acquisition entirely.
        if (ToolRequirementResolver.isHeldInventoryOnly(this.controller, requirement)) {
            acquireChild = null;
            this.phase = Phase.FINDING_BLOCK;
            setDebugState(phase.name());
            return null;
        }
        if (acquireChild != null) {
            if (!acquireChild.isFinished() && !acquireChild.stopped()) {
                return acquireChild; // pipeline still working
            }
            // Child terminal — re-check. ToolAcquisitionTask reports FAILED as stopped()==true while
            // isFinished()==false (forced-stop path, mirroring GatherLooseItemsTask).
            boolean acquired = ToolRequirementResolver.isHeldInventoryOnly(this.controller, requirement);
            acquireChild = null;
            if (!acquired) {
                terminateFailed("could_not_acquire_tool:" + tierWord());
                return null;
            }
            this.phase = Phase.FINDING_BLOCK;
            setDebugState(phase.name());
            return null;
        }
        acquireChild = new ToolAcquisitionTask(requirement, params, runState, ledger);
        report("getting a " + tierWord() + " pickaxe before mining...", false);
        setDebugState(phase.name());
        return acquireChild;
    }

    // ------------------------------------------------------------------------------ FINDING_BLOCK

    private Task findBlock() {
        if (minedTotal >= params.maxBlocks()) {
            // Reset the settle timer before SETTLING: COLLECTING's drop-wait shares settleStartMs and
            // may have left it armed, which would otherwise make SETTLING's 0.5s pause fire immediately
            // off a stale timestamp.
            this.settleStartMs = -1L;
            this.phase = Phase.SETTLING;
            setDebugState(phase.name());
            return null;
        }
        Optional<BlockPos> nearest = rejections >= MAX_REJECTIONS ? Optional.empty() : getClosestBlock(true);
        if (nearest.isEmpty()) {
            endWithoutTarget();
            return null;
        }
        this.activePos = nearest.get();
        ResourceLocation activeId = BuiltInRegistries.BLOCK.getKey(
                MinePathMaterialProbe.liveState(controller, activePos).getBlock());
        this.activeBlockId = activeId != null ? activeId.toString() : null;
        this.pathTargetDimension = controller.getWorld().dimension().location().toString();
        this.pathOrigin = controller.getPlayer().blockPosition().immutable();
        this.routeGeneration++;
        this.probeFailures = 0;
        this.probeRetryTicks = 0;
        this.breakPathFailures = 0;
        this.chunkWaitTicks = 0;
        this.pathRecheckRequested = false;
        this.progressLimit = new MineBlockProgressLimit(pathOrigin);
        this.phase = Phase.PROBING_PATH;
        installPathScopes();
        setDebugState(phase.name() + "@" + activePos.toShortString());
        return null;
    }

    /** Nothing can be chosen, or too many targets in a row were given up. */
    private void endWithoutTarget() {
        boolean skippedInRange = lastGivenUp == null && getClosestBlock(false).isPresent();
        String result = resultWithoutTarget(lastGivenUp, skippedInRange, minedTotal > 0);
        if (result.startsWith("path_material_")) {
            terminatePathFailure(result);
        } else if (minedTotal == 0) {
            terminateFailed(result);
        } else if (result.equals(MineSkipReport.REASON)) {
            finishPartial("the blocks left in range are skipped", PartialCause.BLOCKS_SKIPPED);
        } else {
            finishPartial("no more target blocks in range", PartialCause.RANGE_EXHAUSTED);
        }
    }

    /**
     * Nearest reachable, breakable target block within radius that isn't on the skip list. Copies the
     * {@code MineOrCollectTask.getClosestBlock} predicate (unreachable filter + {@link MineLiveAccess#canBreak})
     * rather than extending {@code MineAndCollectTask}.
     *
     * @param useSkips false ignores the skip list and leaves the count of earlier skips as it was
     */
    private Optional<BlockPos> getClosestBlock(boolean useSkips) {
        MineTargetSkipList skips = this.controller.getMineTargetSkipList();
        Vec3 origin = this.controller.getPlayer().position();
        Block[] blocks = targetBlocks.toArray(Block[]::new);
        SkipFilter filter = new SkipFilter(skips, dimensionId(), this.controller.getWorld().getGameTime(), requestId,
                origin, params.radius());
        Optional<BlockPos> found = this.controller.getBlockScanner().getNearestBlock(
                origin,
                check -> MinePathMaterialProbe.loaded(this.controller.getWorld(), check)
                        && !this.controller.getBlockScanner().isUnreachable(check)
                        && live.canBreak(check)
                        // Last, so it counts only what nothing else leaves out.
                        && (!useSkips || skips.size() == 0 || filter.allows(check, blockIdAt(check))),
                blocks);
        if (useSkips) skippedEarlier = filter.earlier();
        // Enforce the configured radius (BlockScanner returns the nearest known, which may be farther).
        if (found.isPresent() && !withinRadius(origin, found.get(), params.radius())) {
            return Optional.empty();
        }
        return found;
    }

    private static boolean withinRadius(Vec3 origin, BlockPos pos, double radius) {
        double dx = pos.getX() + 0.5 - origin.x;
        double dy = pos.getY() + 0.5 - origin.y;
        double dz = pos.getZ() + 0.5 - origin.z;
        return dx * dx + dy * dy + dz * dz <= radius * radius;
    }

    private String dimensionId() {
        return controller.getWorld().dimension().location().toString();
    }

    /** Only for a position whose chunk is ready. */
    private String blockIdAt(BlockPos pos) {
        return BuiltInRegistries.BLOCK.getKey(MinePathMaterialProbe.liveState(controller, pos).getBlock()).toString();
    }

    // ------------------------------------------------------------------------------ CURRENT TARGET

    /**
     * Checks the current target before PROBING_PATH or BREAKING works on it.
     *
     * @return true when the phase may go on; otherwise this tick is done
     */
    private boolean targetStillWorks() {
        if (activeBlockId == null || pathTargetDimension == null || !pathTargetDimension.equals(dimensionId())) {
            terminatePathFailure("path_material_target_changed");
            return false;
        }
        TargetCase now = classifyTarget(targetFacts());
        if (now != TargetCase.MISSING_CHUNK && chunkWaitTicks > 0) {
            // The chunk is back. The route was found before it went away.
            chunkWaitTicks = 0;
            probeFailures = 0;
            probeRetryTicks = 0;
            routeGeneration++;
            if (now == TargetCase.WORKING) {
                installPathScopes();
                if (isTerminalPhase()) return false;
            }
        }
        switch (now) {
            case WORKING:
                return true;
            case MISSING_CHUNK:
                if (chunkWaitTicks++ == 0) {
                    stopBreaking();
                    phase = Phase.PROBING_PATH;
                    setDebugState("WAITING_TARGET_CHUNK@" + activePos.toShortString());
                } else if (chunkWaitTicks >= CHUNK_WAIT_TICKS) {
                    dropTarget("path_material_chunk_unavailable");
                }
                return false;
            case BROKEN:
                finishBreak();
                return false;
            case CHANGED_TARGET:
                dropTarget("path_material_target_changed");
                return false;
            case FAILED_ROUTE:
                rejectTarget(MineSkipReport.Kind.NO_ROUTE, "path_material_target_unreachable");
                return false;
            case STALLED_BREAK:
                rejectTarget(MineSkipReport.Kind.STALLED, MineSkipReport.REASON);
                return false;
            case PENDING_HARVEST:
            default:
                phase = Phase.COLLECTING;
                return false;
        }
    }

    /** Readiness first: every other check reads the block, which could load the chunk on the tick. */
    private TargetFacts targetFacts() {
        boolean pending = pendingHarvestSequence >= 0;
        boolean ready = MinePathMaterialProbe.loaded(controller.getWorld(), activePos);
        if (pending || !ready) return new TargetFacts(pending, ready, breakChild != null, false, false, false, false);
        BlockState state = MinePathMaterialProbe.liveState(controller, activePos);
        boolean sameId = activeBlockId.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        boolean sameBlock = sameId && targetBlocks.contains(state.getBlock());
        boolean routeFailed = sameBlock && breakChild != null
                && (breakChild.pathFailed() || breakChild.stopped() || breakChild.isFinished());
        return new TargetFacts(false, true, breakChild != null, sameBlock, !sameId && brokenAway(state),
                routeFailed, sameBlock && progressStalled());
    }

    /** Counts this tick on the target's limit, unless the companion is paused or eating. */
    private boolean progressStalled() {
        BlockPos feet = controller.getPlayer().blockPosition();
        if (progressLimit == null) progressLimit = new MineBlockProgressLimit(feet);
        MineLiveAccess.BreakSight sight = live.breakSight();
        if (!sight.paused()) progressLimit.tick(feet, sight.pos(), sight.stage(), sight.ticksPerStage());
        return progressLimit.stalled();
    }

    /** At the mine's own deadline an idle target also stays out of the next request. The result is the timeout. */
    private void skipIdleTargetAtDeadline() {
        if (phase != Phase.PROBING_PATH && phase != Phase.BREAKING) return;
        if (activePos == null || activeBlockId == null || progressLimit == null
                || !progressLimit.stalledAtDeadline() || !dimensionId().equals(pathTargetDimension)
                || !MinePathMaterialProbe.loaded(controller.getWorld(), activePos)
                || !activeBlockId.equals(blockIdAt(activePos))) {
            return;
        }
        rejectTarget(MineSkipReport.Kind.STALLED, MineSkipReport.REASON);
    }

    /** Gives the target up: the block stays, and every request leaves it out for a while. */
    private void rejectTarget(MineSkipReport.Kind cause, String result) {
        BlockPos pos = activePos;
        Component block = MinePathMaterialProbe.liveState(controller, pos).getBlock().getName();
        String blockId = activeBlockId;
        // Stop first: if that throws, there is no entry and the mine's own deadline bounds the run.
        stopBreaking();
        controller.getMineTargetSkipList().add(
                pathTargetDimension, pos, blockId, requestId, controller.getWorld().getGameTime());
        if (cause == MineSkipReport.Kind.STALLED) skippedStalled++;
        else skippedNoRoute++;
        rejections++;
        releaseTarget(result);
        controller.reportAgenticProgress(MineSkipReport.skipLine(cause, block, pos), true);
        recordProgress();
    }

    /** Lets the target go without a skip entry. */
    private void dropTarget(String result) {
        stopBreaking();
        releaseTarget(result);
    }

    private void releaseTarget(String result) {
        lastGivenUp = result;
        activePos = null;
        activeBlockId = null;
        progressLimit = null;
        routeFooting = Set.of();
        phase = Phase.FINDING_BLOCK;
        setDebugState(phase.name());
    }

    private void stopBreaking() {
        if (breakChild != null && !breakChild.stopped()) breakChild.stop(this);
        breakChild = null;
        pathRecheckRequested = false;
        clearPathScopes();
        quiesceMovement();
    }

    /** The one place that counts a broken block. */
    private void countBrokenBlock() {
        minedTotal++;
        rejections = 0;
        lastGivenUp = null;
        beginHarvestReceipt();
    }

    /** What was skipped; the earlier requests' part is known only at the end of the run. */
    private MineSkipReport skipReport() {
        return new MineSkipReport(skippedStalled, skippedNoRoute, isTerminalPhase() ? skippedEarlier : 0);
    }

    // ----------------------------------------------------------------------------------- BREAKING

    private Task breakBlock() {
        if (activePos != null && !targetStillWorks()) {
            return null;
        }
        if (pathRecheckRequested) {
            pathRecheckRequested = false;
            if (breakChild != null && breakChild.controller != null && !breakChild.stopped()) breakChild.stop(this);
            breakChild = null;
            quiesceMovement();
            phase = Phase.PROBING_PATH;
            routeGeneration++;
            return null;
        }
        if (activePos == null) {
            this.phase = Phase.FINDING_BLOCK;
            setDebugState(phase.name());
            return null;
        }
        if (breakChild == null) {
            // Snapshot tool sufficiency for THIS block BEFORE breaking (no-drops predicate). The
            // inventory-tier check is the authoritative predicate (DESIGN deterministic-over-baritone);
            // false => vanilla suppresses drops for this break.
            //
            // WS5 reconciliation (Option A — verified, no code change): WS1 gated the ACTUAL drop in
            // LivingEntityInteractionManager.tryBreakBlock on canHarvest(blockState, MAIN-HAND). This
            // inventory-tier prediction must not diverge from that main-hand reality, or a suppressed drop
            // could be silently counted as a successful mine. They agree by construction here: the break
            // runs through DestroyBlockTask -> BuilderProcess, and BuilderProcess (line 462) calls
            // MovementHelper.switchToBestToolFor before breaking, which equips the highest-speed hotbar
            // item — for a tool-requiring block that is the pickaxe whenever one is in the hotbar. So when
            // miningRequirementMetInventory==true the correct tool is equipped to main hand (canHarvest
            // true, drop occurs, usedWrongTool=false ✓), and when it is false no pickaxe exists to equip
            // (canHarvest false, no drop, usedWrongTool=true ✓). KNOWN NARROW GAP: getBestSlot scans only
            // the hotbar (slots 0-8); a pickaxe held in inventory but NOT the hotbar reads
            // miningRequirementMetInventory==true yet is never equipped, so WS1 suppresses the drop while
            // this predicts a drop. This is a pre-existing MineBlockTask hotbar-placement limitation,
            // independent of and not worsened by WS1; closing it (hotbar-aware tier check) is out of scope.
            this.usedWrongTool =
                    !StorageHelper.miningRequirementMetInventory(this.controller, requirement);
            breakChild = live.newBreakChild(
                    activePos, () -> ++breakPathFailures >= MAX_BREAK_PATH_FAILURES);
            report("breaking " + blockNameAt(activePos), false);
            setDebugState(phase.name() + "@" + activePos.toShortString());
        }
        return breakChild;
    }

    private void finishBreak() {
        // A break that ended in water leaves the builder at work on that water.
        if (!breakChild.isFinished() && !breakChild.stopped()) breakChild.stop(this);
        clearPathScopes();
        // Block broken (now air or a fluid) — move to collection. Count-at-BREAK: minedTotal is the single source
        // of truth for "blocks broken" and is incremented here exactly once per break, so a broken-but-
        // uncollected block (drop fell into water/void) is never miscounted as 0. The collect() paths no
        // longer increment minedTotal (that would double-count).
        breakChild = null;
        this.phase = Phase.COLLECTING;
        this.settleStartMs = -1L;
        this.pickupStartMs = -1L;
        countBrokenBlock();
        updateProgress();
        setDebugState(phase.name());
    }

    // --------------------------------------------------------------------------------- COLLECTING

    private Task collect() {
        // No-drops detection (wrong tool): vanilla already produced no drop — we OBSERVE and report it,
        // we never fabricate items. Count it and skip the pickup loop for this block.
        if (usedWrongTool) {
            minedNoDrops++; // minedTotal already counted at break.
            finishHarvestReceipt(HarvestStatus.NO_OUTPUT_WRONG_TOOL, null, 0L);
            usedWrongTool = false;
            clearPickupState();
            activePos = null;
            report("broke " + describeTarget() + " but my " + tierWord()
                    + " tool isn't strong enough — got no drops.", true);
            updateProgress();
            this.phase = Phase.FINDING_BLOCK;
            setDebugState(phase.name());
            return null;
        }

        // Correct tool: prefer the nearby drop (copy the MineOrCollectTask prefer-drop loop).
        Vec3 origin = this.controller.getPlayer().position();
        if (pickupChild == null) {
            // Prefer the nearest ItemEntity dropped near this break (any item — a wrong-tool break is
            // handled above, so a correct-tool break's drop is whatever the loot table produced).
            double pickupRadius = Math.min(8.0, params.radius());
            Optional<ItemEntity> nearby = this.controller.getEntityTracker()
                    .getItemDropsWithin(origin, pickupRadius, e -> !e.isRemoved())
                    .stream()
                    .min(java.util.Comparator.comparingDouble(e -> e.distanceToSqr(origin)));
            if (nearby.isEmpty()) {
                // Nothing left to pick up for this break — settle briefly, then continue mining.
                if (settleStartMs < 0L) {
                    settleStartMs = System.currentTimeMillis();
                }
                double settled = (System.currentTimeMillis() - settleStartMs) / 1000.0;
                if (settled < 0.5) {
                    setDebugState(phase.name() + ":waiting-for-drop");
                    return null;
                }
                // minedTotal already counted at break.
                finishHarvestReceipt(HarvestStatus.AMBIGUOUS, null, 0L);
                activePos = null;
                activeBlockId = null;
                updateProgress();
                this.phase = Phase.FINDING_BLOCK;
                setDebugState(phase.name());
                return null;
            }
            ItemEntity target = nearby.get();
            Item item = target.getItem().getItem();
            int count = Math.max(1, target.getItem().getCount());
            // Capture the ground-truth pickup baseline BEFORE the child runs. Because the pickup child is
            // infinite and never self-finishes, collection is detected below from the inventory delta of
            // this exact item — NOT from the child stopping. pickupTarget corroborates void/destroyed vs.
            // still-present-but-unreachable at budget expiry.
            pickupItem = item;
            pickupPreCount = this.controller.getItemStorage().getItemCount(item);
            pickupExpected = count;
            pickupTarget = target;
            observeHarvestOutput(item, count);
            pickupChild = new PickupDroppedItemTask(new ItemTarget(item, count), true);
            report("collecting " + ItemHelper.stripItemName(item) + " drop", false);
            setDebugState(phase.name() + ":pickup");
            return pickupChild;
        }

        // PRIMARY success detector — ground truth from world/inventory STATE (the player-cited evidence).
        // PickupDroppedItemTask is infinite and never self-finishes, so we MUST detect collection from
        // state, not from the child stopping. This runs every tick: the instant THIS break's drop enters
        // the inventory (by walking onto it OR by vanilla proximity auto-pickup while the child still
        // paths), we stop the infinite child, count NOTHING as lost, and advance immediately — no 10s
        // stall, no false "lost the drop" report.
        //
        // Robust predicate (avoids crediting an UNRELATED same-type item that trickled in concurrently
        // — e.g. a previous session's stray raw_iron proximity-picked while pathing). We require EITHER:
        //   (a) the tracked drop entity is actually removed (definitive: it was picked up / merged), OR
        //   (b) the inventory delta has reached this break's full expected stack size.
        // Either alone is conclusive that THIS drop landed; (b) backstops the case where the tracked
        // entity merged into another stack (its reference still "removed" but only flips after the merge).
        if (pickupItem != null) {
            int delta = this.controller.getItemStorage().getItemCount(pickupItem) - pickupPreCount;
            boolean targetGone = pickupTarget != null && pickupTarget.isRemoved();
            if (delta > 0 && (targetGone || delta >= pickupExpected)) {
                finishHarvestReceipt(
                        HarvestStatus.CREDITED,
                        itemId(pickupItem),
                        Math.min(delta, pickupExpected));
                clearPickupState();
                activePos = null;
                activeBlockId = null;
                settleStartMs = -1L; // stale-timer guard for the next break.
                updateProgress();
                this.phase = Phase.FINDING_BLOCK;
                setDebugState(phase.name());
                return null;
            }
        }

        if (!pickupChild.isFinished() && !pickupChild.stopped()) {
            // Bound the chase: PickupDroppedItemTask's internal wander never flips isFinished()/stopped()
            // for an unreachable (water/void-trapped) drop, so without this budget the pickup child would
            // run until the overall timeout. Start the per-break timer lazily, then ABANDON once it
            // exceeds PICKUP_BUDGET_MS. minedTotal is already credited at break, so abandoning here loses
            // only the drop, not the mine count. Clearing pickupChild + switching to FINDING_BLOCK
            // atomically prevents collect() re-entry for this position (no re-trigger loop).
            if (pickupStartMs < 0L) {
                pickupStartMs = System.currentTimeMillis();
            }
            if (System.currentTimeMillis() - pickupStartMs > PICKUP_BUDGET_MS) {
                // Budget expired. The PRIMARY check above ran every tick and did NOT credit this drop, so
                // the bot genuinely never collected it — this is a TRUE loss (not the old false positive).
                // Whether the tracked entity is gone (destroyed by void/fire/lava, despawned, or picked up
                // by another entity) or still physically present (floating on water, unreachable by land
                // path), the bot did not get it, so it is lost either way.
                boolean gone = pickupTarget != null && pickupTarget.isRemoved();
                if (!pickupChild.stopped()) {
                    pickupChild.stop(this);
                }
                finishHarvestReceipt(
                        HarvestStatus.LOST_OUTPUT,
                        itemId(pickupItem),
                        Math.max(1, pickupExpected));
                clearPickupState();
                activePos = null;
                activeBlockId = null;
                settleStartMs = -1L; // stale-timer guard for the next break.
                lostDrops++;
                // Best-effort per-block progress line (report() is throttle- and terminal-gated; the
                // TERMINAL dual-audience report is the truthfulness carrier, not this line).
                report("broke " + describeTarget() + " but the drop is unreachable ("
                        + (gone ? "gone — destroyed or taken by another entity" : "fell into water/void")
                        + ") — lost the drop, moving on.", true);
                updateProgress();
                this.phase = Phase.FINDING_BLOCK;
                setDebugState(phase.name());
                return null;
            }
            return pickupChild; // still collecting, within budget
        }
        // Defensive fallback: the infinite child should never self-terminate (it wanders forever), but if
        // it ever does, the PRIMARY state check above already ran every tick and did NOT credit this
        // drop — so the bot did NOT collect it. We must NOT advance as a clean success (that would report
        // CLEAN_SUCCESS while a drop was genuinely missed — a DESIGN.md §3 truthfulness bug). Treat it as
        // a true loss, mirroring the budget-expiry path: count it and emit the same best-effort line.
        boolean gone = pickupTarget != null && pickupTarget.isRemoved();
        finishHarvestReceipt(
                HarvestStatus.LOST_OUTPUT,
                itemId(pickupItem),
                Math.max(1, pickupExpected));
        clearPickupState();
        activePos = null;
        activeBlockId = null;
        settleStartMs = -1L; // stale-timer guard for the next break.
        lostDrops++;
        report("broke " + describeTarget() + " but the drop is unreachable ("
                + (gone ? "gone — destroyed or taken by another entity" : "fell into water/void")
                + ") — lost the drop, moving on.", true);
        updateProgress();
        this.phase = Phase.FINDING_BLOCK;
        setDebugState(phase.name());
        return null;
    }

    /** Clears all per-break pickup chase state (child + ground-truth baseline + chase timer). */
    private void clearPickupState() {
        pickupChild = null;
        pickupItem = null;
        pickupPreCount = -1;
        pickupExpected = -1;
        pickupTarget = null;
        pickupStartMs = -1L;
    }

    private void beginHarvestReceipt() {
        if (activePos == null || activeBlockId == null || this.controller.getWorld() == null) {
            pendingHarvestSequence = -1;
            return;
        }
        int sequence = priorMutatedBlocks + harvestReceipts.size();
        if (sequence >= com.player2.playerengine.agentic.resume.RecoverySchema.MAX_RECEIPTS) {
            pendingHarvestSequence = -1;
            return;
        }
        String dimension = this.controller.getWorld().dimension().location().toString();
        boolean loaded = MinePathMaterialProbe.loaded(controller.getWorld(), activePos);
        boolean observedBroken = loaded
                && brokenAway(MinePathMaterialProbe.liveState(controller, activePos));
        harvestReceipts.add(new MineBlockRecoveryAdapter.HarvestReceipt(
                sequence,
                new TypedValue.CoordinateValue(
                        dimension, activePos.getX(), activePos.getY(), activePos.getZ()),
                activeBlockId,
                observedBroken ? HarvestStatus.BROKEN_PENDING_CREDIT : HarvestStatus.AMBIGUOUS,
                null,
                0L));
        pendingHarvestSequence = observedBroken ? harvestReceipts.size() - 1 : -1;
    }

    /** Reconciles only facts visible from the exact active position and tracked pickup baseline. */
    private String reconcileLiveHarvestEvidence() {
        if (breakChild != null && activePos != null && activeBlockId != null) {
            if (controller == null || controller.getWorld() == null
                    || !MinePathMaterialProbe.loaded(controller.getWorld(), activePos)) {
                return "mine_active_chunk_unavailable";
            }
            var liveState = MinePathMaterialProbe.liveState(controller, activePos);
            ResourceLocation liveId = BuiltInRegistries.BLOCK.getKey(liveState.getBlock());
            if (liveId != null && activeBlockId.equals(liveId.toString())) {
                // The side effect never crossed the world boundary. Discard only transient break state.
                breakChild = null;
                phase = Phase.PROBING_PATH;
            } else if (brokenAway(liveState)) {
                if (pendingHarvestSequence < 0) {
                    countBrokenBlock();
                }
                phase = Phase.COLLECTING;
            } else {
                return "mine_active_block_drift";
            }
        }

        if (pendingHarvestSequence < 0 || pendingHarvestSequence >= harvestReceipts.size()) {
            return null;
        }
        MineBlockRecoveryAdapter.HarvestReceipt receipt =
                harvestReceipts.get(pendingHarvestSequence);
        if (controller == null || controller.getWorld() == null) {
            return "mine_live_state_unavailable";
        }
        BlockPos receiptPos = new BlockPos(
                receipt.position().x(), receipt.position().y(), receipt.position().z());
        String receiptDimension = receipt.position().dimensionId();
        String currentDimension = controller.getWorld().dimension().location().toString();
        if (!receiptDimension.equals(currentDimension)) {
            return "mine_active_chunk_unavailable";
        }
        if (!MinePathMaterialProbe.loaded(controller.getWorld(), receiptPos)) {
            if (recoveredPendingHarvest) return null;
            return "mine_active_chunk_unavailable";
        }
        ResourceLocation liveId = BuiltInRegistries.BLOCK.getKey(
                MinePathMaterialProbe.liveState(controller, receiptPos).getBlock());
        if (liveId != null && receipt.blockId().equals(liveId.toString())) {
            if (recoveredPendingHarvest) {
                harvestReceipts.remove(pendingHarvestSequence);
                pendingHarvestSequence = -1;
                activePos = null;
                activeBlockId = null;
                recoveredPendingHarvest = false;
                phase = Phase.RESOLVING;
                return null;
            }
            return "mine_break_not_observed";
        }
        if (receipt.status() == HarvestStatus.OUTPUT_OBSERVED && pickupItem != null) {
            int delta = controller.getItemStorage().getItemCount(pickupItem) - pickupPreCount;
            boolean targetGone = pickupTarget != null && pickupTarget.isRemoved();
            if (delta > 0 && (targetGone || delta >= pickupExpected)) {
                finishHarvestReceipt(
                        HarvestStatus.CREDITED,
                        itemId(pickupItem),
                        Math.min(delta, pickupExpected));
                clearPickupState();
            }
        }
        return null;
    }

    private void observeHarvestOutput(Item item, int units) {
        replacePendingHarvest(HarvestStatus.OUTPUT_OBSERVED, itemId(item), Math.max(1, units), false);
    }

    private void finishHarvestReceipt(HarvestStatus status, String outputItemId, long outputUnits) {
        replacePendingHarvest(status, outputItemId, outputUnits, true);
    }

    private void replacePendingHarvest(
            HarvestStatus status, String outputItemId, long outputUnits, boolean terminal) {
        if (pendingHarvestSequence < 0 || pendingHarvestSequence >= harvestReceipts.size()) return;
        MineBlockRecoveryAdapter.HarvestReceipt current = harvestReceipts.get(pendingHarvestSequence);
        harvestReceipts.set(pendingHarvestSequence,
                current.withStatus(status, outputItemId, outputUnits));
        if (terminal) pendingHarvestSequence = -1;
    }

    private static String itemId(Item item) {
        if (item == null) return null;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(item);
        return id != null ? id.toString() : null;
    }

    private Task probePath() {
        if (!targetStillWorks()) return null;
        if (probeRetryTicks-- > 0) return null;
        MinePathMaterialProbe.Result route = live.probe(
                controller.getPlayer().blockPosition(), activePos, params.radius(), routeGeneration);
        if (!route.complete()) {
            if (++probeFailures >= 3) rejectTarget(MineSkipReport.Kind.NO_ROUTE, route.reason());
            else probeRetryTicks = MinePathMaterialProbe.RETRY_TICKS;
            return null;
        }
        MinePathMaterialProbe.Stock stock = live.stock();
        if (!stock.available()) {
            terminatePathFailure(stock.reason());
            return null;
        }
        routeFooting = route.routeFooting();
        int quota = MinePathMaterialProbe.acquisitionRequired(route.required(), stock.units());
        if (quota == 0) {
            phase = Phase.BREAKING;
            pathRecheckRequested = false;
            return null;
        }
        if (!pathMaterialsAuthorized) {
            terminatePathFailure("path_material_legacy_contract");
            return null;
        }
        if (++pathExcursions > MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_EXCURSIONS
                || pathExcavated + quota > MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_MUTATIONS) {
            pathExcursions = Math.min(pathExcursions, MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_EXCURSIONS);
            terminatePathFailure("path_material_limit");
            return null;
        }
        quiesceMovement();
        materialCheckpoint = new MaterialAcquisition(route.required() + MinePathMaterialProbe.RESERVE,
                quota, 0, 0, 0, System.currentTimeMillis(), false, null);
        phase = Phase.ACQUIRING_PATH_MATERIAL;
        controller.reportAgenticProgress(Component.translatable(
                "message.playerengine.mine.path_material_pause", quota, route.required()), true);
        recordProgress();
        return null;
    }

    private Task acquirePathMaterial() {
        if (!validateFrozenTarget()) return null;
        if (pathRecheckRequested) {
            pathRecheckRequested = false;
            terminatePathFailure("path_material_source_unreachable");
            return null;
        }
        if (materialCheckpoint == null) {
            phase = Phase.PROBING_PATH;
            return null;
        }
        if (materialChild == null) {
            // A reconstructed root derives route footing anew before excavating another source.
            if (routeFooting.isEmpty()) {
                var route = live.probe(pathOrigin, activePos, params.radius(), routeGeneration);
                if (!route.complete()) {
                    terminatePathFailure(route.reason());
                    return null;
                }
                routeFooting = route.routeFooting();
                return null;
            }
            materialChild = reconstructMaterialChild();
        }
        if (!materialChild.isFinished()) return materialChild;
        snapshotMaterialChild();
        if (pathFailure != null) {
            terminatePathFailure(pathFailure);
            return null;
        }
        var returnedStock = live.stock();
        if (!returnedStock.available() || returnedStock.units() < materialCheckpoint.targetStock()) {
            terminatePathFailure(returnedStock.available() ? "path_material_stock_short" : returnedStock.reason());
            return null;
        }
        pathAcquired += materialCheckpoint.acquired();
        pathExcavated += materialCheckpoint.excavated();
        materialCheckpoint = null;
        materialChild = null;
        releaseMaterialEvidence();
        phase = Phase.PROBING_PATH;
        routeGeneration++;
        probeFailures = 0;
        probeRetryTicks = 0;
        controller.reportAgenticProgress(Component.translatable(
                "message.playerengine.mine.path_material_resume", pathAcquired), true);
        recordProgress();
        return null;
    }

    /** While path material is gathered, every change ends the run: the material belongs to this one target. */
    private boolean validateFrozenTarget() {
        if (activePos == null || activeBlockId == null || pathTargetDimension == null
                || !pathTargetDimension.equals(controller.getWorld().dimension().location().toString())) {
            terminatePathFailure("path_material_target_changed");
            return false;
        }
        if (!MinePathMaterialProbe.loaded(controller.getWorld(), activePos)) {
            terminatePathFailure("path_material_chunk_unavailable");
            return false;
        }
        Block frozenBlock = MinePathMaterialProbe.liveState(controller, activePos).getBlock();
        if (!targetBlocks.contains(frozenBlock)
                || !activeBlockId.equals(BuiltInRegistries.BLOCK.getKey(frozenBlock).toString())) {
            snapshotMaterialChild();
            terminatePathFailure("path_material_target_changed");
            return false;
        }
        return true;
    }

    private void installPathScopes() {
        try {
            live.installScopes(this, stack ->
                    materialCheckpoint == null && phase == Phase.BREAKING
                            && MinePathMaterialProbe.maySelect(controller, ledger, stack), this::admitPath);
        } catch (RuntimeException unavailable) {
            clearPathScopes();
            terminatePathFailure("path_material_route_unknown");
        }
    }

    private void clearPathScopes() {
        live.clearScopes(this);
    }

    private boolean admitPath(IPath path) {
        if (materialChild != null) {
            if (materialChild.admits(path)) return true;
            pathRecheckRequested = true;
            return false;
        }
        if (phase != Phase.BREAKING || activePos == null) return false;
        CalculationContext context = new CalculationContext(controller.getBaritone());
        if (!MinePathMaterialProbe.loaded(controller.getWorld(), activePos)
                || !BuilderProcess.singleBlockBreakGoal(activePos, context).isInGoal(path.getDest())) {
            pathRecheckRequested = true;
            return false;
        }
        var demand = MinePathMaterialProbe.count(path, context, activePos, routeGeneration);
        var stock = live.stock();
        if (!demand.complete() || !stock.available() || stock.units() < demand.required()) {
            pathRecheckRequested = true;
            return false;
        }
        routeFooting = demand.routeFooting();
        return true;
    }

    private MinePathMaterialTask reconstructMaterialChild() {
        MinePathMaterialTask child = new MinePathMaterialTask(ledger, activePos, pathOrigin,
                params.radius(), pathDeadline(),
                MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_MUTATIONS - pathExcavated,
                routeFooting, materialCheckpoint, materialEvidence);
        child.controller = controller;
        return child;
    }

    private void snapshotMaterialChild() {
        // A passive pickup during a transient pause is reconciled even if cancel occurs before resume.
        if (materialChild == null && materialCheckpoint != null && materialEvidence != null) {
            materialChild = reconstructMaterialChild();
        }
        if (materialChild == null) return;
        materialCheckpoint = materialChild.checkpoint();
        materialEvidence = materialChild.transientEvidence();
        if (materialChild.failure() != null) pathFailure = materialChild.failure();
    }

    private void releaseMaterialEvidence() {
        if (materialEvidence != null) materialEvidence.close();
        materialEvidence = null;
    }

    private int totalPathAcquired() {
        return pathAcquired + (materialCheckpoint == null ? 0 : materialCheckpoint.acquired());
    }

    private int totalPathExcavated() {
        return pathExcavated + (materialCheckpoint == null ? 0 : materialCheckpoint.excavated());
    }

    private String pathProgress() {
        return " pathAcquired=" + totalPathAcquired() + " pathExcavated=" + totalPathExcavated()
                + (pathFailure == null ? "" : " pathFailure=" + pathFailure);
    }

    private long pathDeadline() {
        return Math.min(recoveryHardDeadlineEpochMs,
                startMs + Math.round(params.timeoutSeconds() * 1000.0));
    }

    private PathCheckpoint pathCheckpoint() {
        boolean frozen = activePos != null && activeBlockId != null && pathOrigin != null;
        return new PathCheckpoint(frozen ? coordinate(activePos) : null,
                frozen ? activeBlockId : null, frozen ? coordinate(pathOrigin) : null,
                routeGeneration, pathExcursions, pathAcquired, pathExcavated, materialCheckpoint);
    }

    private TypedValue.CoordinateValue coordinate(BlockPos pos) {
        return new TypedValue.CoordinateValue(pathTargetDimension,
                pos.getX(), pos.getY(), pos.getZ());
    }

    /** Called only by the existing live recovery bridge before the reconstructed root's first tick. */
    public MineBlockTask restorePathMaterials(PathCheckpoint saved, boolean authorized) {
        pathMaterialsAuthorized = authorized;
        if (saved == null) return this;
        routeGeneration = saved.generation();
        pathExcursions = saved.excursions();
        pathAcquired = saved.acquired();
        pathExcavated = saved.excavated();
        materialCheckpoint = saved.acquisition();
        if (materialCheckpoint != null && !authorized) {
            throw new IllegalArgumentException("mine path material contract not authorized");
        }
        if (saved.primary() != null) {
            activePos = new BlockPos(saved.primary().x(), saved.primary().y(), saved.primary().z());
            activeBlockId = saved.primaryBlockId();
            pathOrigin = new BlockPos(saved.origin().x(), saved.origin().y(), saved.origin().z());
            pathTargetDimension = saved.primary().dimensionId();
            resumeStartPending = true;
        }
        return this;
    }

    private Outcome newOutcome(OutcomeKind kind, int mined, int noDrops, int lost,
            String block, String reason) {
        snapshotMaterialChild();
        if (controller != null && totalPathExcavated() > 0) {
            controller.reportAgenticProgress(Component.translatable(
                    "message.playerengine.mine.path_material_effects",
                    totalPathExcavated(), totalPathAcquired()), true);
        }
        return new Outcome(kind, mined, noDrops, lost, block, reason,
                totalPathAcquired(), totalPathExcavated(), pathFailure, skipReport());
    }

    private void terminatePathFailure(String reason) {
        snapshotMaterialChild();
        pathFailure = reason;
        stopChildren();
        if (minedTotal > 0) finishPartial(reason, PartialCause.PATH_MATERIAL);
        else terminateFailed(reason);
    }

    private void reportPathFailure() {
        controller.reportAgenticProgress(Component.translatable(
                "message.playerengine.mine.path_material_failed", pathFailureForPlayer(pathFailure)), true);
    }

    /** The same component as {@code MineCommand}'s line, so the controller drops the second copy. */
    private void reportBlocksSkipped() {
        controller.reportAgenticProgress(skipReport().playerLine(minedTotal, targetLabel()), true);
    }

    public static String pathFailureForModel(String reason) {
        return switch (reason == null ? "" : reason) {
            case "path_material_inventory_full" -> "not enough accessible inventory room for the complete support top-up";
            case "path_material_stock_short" -> "the original support quota was exhausted or stock fell short during return";
            case "path_material_reservation_unavailable" -> "support stock is reserved or its availability cannot be verified";
            case "path_material_timeout" -> "the path-material acquisition deadline expired";
            case "path_material_source_exhausted", "path_material_source_unreachable" -> "no more safely reachable hand-harvestable support blocks";
            case "path_material_source_changed", "path_material_target_changed" -> "the frozen block changed during path-material work";
            case "path_material_pickup_unverified" -> "support pickup could not be attributed safely; no replacement was mined";
            case "path_material_return_blocked" -> "the return route became blocked";
            case "path_material_chunk_unavailable" -> "the required world chunk is unavailable";
            case "path_material_limit", "path_material_route_too_large" -> "the bounded support-material limit was reached";
            case "path_material_legacy_contract" -> "the saved mining contract does not authorize incidental support excavation";
            default -> "no complete countable route to the selected mining block";
        };
    }

    public static Component pathFailureForPlayer(String reason) {
        String suffix = switch (reason == null ? "" : reason) {
            case "path_material_inventory_full" -> "inventory_full";
            case "path_material_stock_short" -> "stock_short";
            case "path_material_reservation_unavailable" -> "reservation_unavailable";
            case "path_material_timeout" -> "timeout";
            case "path_material_source_exhausted", "path_material_source_unreachable" -> "source_exhausted";
            case "path_material_source_changed", "path_material_target_changed" -> "target_changed";
            case "path_material_pickup_unverified" -> "pickup_unverified";
            case "path_material_return_blocked" -> "return_blocked";
            case "path_material_chunk_unavailable" -> "chunk_unavailable";
            case "path_material_limit", "path_material_route_too_large" -> "limit";
            case "path_material_legacy_contract" -> "legacy_contract";
            default -> "route_unknown";
        };
        return Component.translatable("message.playerengine.mine.path_material_reason." + suffix);
    }

    // ----------------------------------------------------------------------------------- SETTLING

    private Task settle() {
        if (settleStartMs < 0L) {
            settleStartMs = System.currentTimeMillis();
        }
        double settled = (System.currentTimeMillis() - settleStartMs) / 1000.0;
        if (settled < 0.5) {
            return null;
        }
        if (minedNoDrops > 0) {
            // Reached only when minedTotal >= maxBlocks with some no-drops breaks: the no-drops branch
            // in finishPartial wins, so the passed cause is unused here.
            finishPartial("mined with insufficient tool", PartialCause.RANGE_EXHAUSTED);
        } else if (lostDrops > 0) {
            // Hit the block quota but lost one or more drops — a truthful partial, not CLEAN_SUCCESS.
            finishPartial("drops unreachable", PartialCause.DROPS_UNREACHABLE);
        } else {
            finishDone();
        }
        return null;
    }

    // ----------------------------------------------------------------------------------- terminal

    private void finishDone() {
        this.phase = Phase.DONE;
        this.finished = true;
        this.outcome = newOutcome(OutcomeKind.CLEAN_SUCCESS, minedTotal, 0, 0, targetLabel(), null);
        recordProgress();
        // Clean success: no degradation set, factual count only (AgenticDegradationSummary mine arm
        // reads mined= for the clean factual clause). minedNoDrops==0 guaranteed on this path.
        setDebugState(Phase.DONE.name());
        this.controller.log("[Agentic] mine_block: done (mined=" + minedTotal + " block=" + targetLabel() + ")");
        report("mined " + minedTotal + " " + describeTarget(), true);
    }

    private void finishPartial(String message, PartialCause cause) {
        this.phase = Phase.PARTIAL;
        this.finished = true; // PARTIAL maps to a SUCCEEDED step with a visible degradation note.
        if (minedNoDrops > 0) {
            // No-drops degradation always wins regardless of why we stopped iterating.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_NO_DROPS, minedTotal, minedNoDrops, lostDrops,
                    targetLabel(), "incorrect_tool_no_drops");
        } else if (cause == PartialCause.DROPS_UNREACHABLE || lostDrops > 0) {
            // Ore WAS broken but one or more drops could not be reached (water/void) — a truthful partial
            // SUCCESS, never a failure and never CLEAN. Wins over range/timeout so the model is told the
            // drops were lost, not merely that the bot ran out of blocks or time.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_DROPS_LOST, minedTotal, 0, lostDrops,
                    targetLabel(), "drops_unreachable");
        } else if (cause == PartialCause.PATH_MATERIAL) {
            this.outcome = newOutcome(OutcomeKind.PARTIAL_PATH_MATERIAL, minedTotal, 0, 0,
                    targetLabel(), pathFailure);
        } else if (cause == PartialCause.BLOCKS_SKIPPED) {
            // Matching blocks are left in range, but all of them were given up on. Never "no more blocks".
            this.outcome = newOutcome(OutcomeKind.PARTIAL_BLOCKS_SKIPPED, minedTotal, 0, 0,
                    targetLabel(), MineSkipReport.REASON);
        } else if (cause == PartialCause.RANGE_EXHAUSTED) {
            // No more matching blocks within range — NOT a timeout; the bot must relocate to mine more.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, minedTotal, 0, 0,
                    targetLabel(), "no_more_blocks_in_range");
        } else {
            // Genuine overall timeout — more blocks may remain; retrying can continue.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_TIMEOUT, minedTotal, 0, 0,
                    targetLabel(), "timeout");
        }
        recordProgress();
        if (runState != null) {
            // Every partial is a visible degradation the MODEL must see (DESIGN.md §3); the agentic
            // summary reads ONLY the DegradationLevel signal, never the factual *Progress string. The
            // no-drops case wins regardless of why iteration stopped; otherwise the cause picks the
            // truthful token (timeout vs relocate-to-mine-more). AgenticDegradationSummary.mineClause()
            // humanizes each token into an actionable model clause.
            if (minedNoDrops > 0) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "incorrect_tool_no_drops");
            } else if (cause == PartialCause.DROPS_UNREACHABLE || lostDrops > 0) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "drops_unreachable");
            } else if (cause == PartialCause.PATH_MATERIAL) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, pathFailure);
            } else if (cause == PartialCause.BLOCKS_SKIPPED) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, MineSkipReport.REASON);
            } else if (cause == PartialCause.RANGE_EXHAUSTED) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "no_more_blocks_in_range");
            } else {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "timeout");
            }
        }
        setDebugState(Phase.PARTIAL.name());
        this.controller.log("[Agentic] mine_block: partial: " + message
                + " (mined=" + minedTotal + " noDrops=" + minedNoDrops + " lostDrops=" + lostDrops
                + " block=" + targetLabel() + ")");
        if (cause == PartialCause.PATH_MATERIAL) {
            reportPathFailure();
        } else if (minedNoDrops > 0) {
            report("mined " + minedTotal + " " + describeTarget() + " but " + minedNoDrops
                    + " gave no drops (tool too weak).", true);
        } else if (cause == PartialCause.DROPS_UNREACHABLE || lostDrops > 0) {
            report("mined " + minedTotal + " " + describeTarget() + ", lost " + lostDrops
                    + " drop(s) (unreachable).", true);
        } else if (cause == PartialCause.BLOCKS_SKIPPED) {
            reportBlocksSkipped();
        } else {
            report("mined " + minedTotal + " " + describeTarget() + " (" + message + ").", true);
        }
    }

    private void terminateFailed(String reason) {
        this.phase = Phase.FAILED;
        this.finished = false; // forced-stop path: stopped()==true && isFinished()==false => FAILED step.
        this.outcome = newOutcome(OutcomeKind.FAILED, minedTotal, minedNoDrops, lostDrops,
                targetLabel(), reason);
        // Hard-failure channel (B1): write the reason to mineProgress so the executor's
        // progressForKind("mine_block") surfaces the SPECIFIC reason to the model (DESIGN.md §3).
        if (runState != null) {
            runState.setMineProgress(MineSkipReport.failureLine(reason, minedTotal, minedNoDrops, lostDrops,
                    targetLabel(), pathProgress(), skipReport()));
        }
        stopChildren();
        setDebugState("FAILED:" + reason);
        this.controller.log("[Agentic] mine_block: " + reason + " (block=" + targetLabel() + ")");
        if (reason.startsWith("path_material_")) reportPathFailure();
        else if (reason.equals(MineSkipReport.REASON)) reportBlocksSkipped();
        else report("couldn't mine " + describeTarget() + ": " + reason, true);
        if (!this.stopped()) {
            this.stop(this);
        }
    }

    private void stopChildren() {
        snapshotMaterialChild();
        if (materialChild != null && materialChild.controller != null && !materialChild.stopped()) {
            materialChild.stop(this);
        }
        releaseMaterialEvidence();
        clearPathScopes();
        if (breakChild != null && !breakChild.stopped()) {
            breakChild.stop(this);
        }
        if (pickupChild != null && !pickupChild.stopped()) {
            pickupChild.stop(this);
        }
        if (acquireChild != null && !acquireChild.stopped()) {
            acquireChild.stop(this);
        }
    }

    @Override
    protected void onStop(Task interruptTask) {
        // Mirror GatherLooseItemsTask: only treat as a fresh interruption if not already terminal, so
        // terminateFailed's self-stop does not recurse and overwrite the real reason.
        if (!finished && !isTerminalPhase()) {
            snapshotMaterialChild();
            this.phase = Phase.FAILED;
            this.outcome = newOutcome(OutcomeKind.FAILED, minedTotal, minedNoDrops, lostDrops,
                    targetLabel(), pathFailure != null ? pathFailure : "interrupted");
            if (runState != null) {
                runState.setMineProgress(MineSkipReport.interruptedLine(pathProgress(), skipReport()));
            }
            setDebugState("FAILED:interrupted");
        }
        releaseMaterialEvidence();
        clearPathScopes();
        quiesceMovement();
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        java.util.Objects.requireNonNull(cause, "cause");
        if (finished || isTerminalPhase()) return false;
        snapshotMaterialChild();
        if (pathFailure != null) return false;
        String ambiguity = reconcileLiveHarvestEvidence();
        if (ambiguity != null) return false;
        resumeStartPending = true;
        routeGeneration++;
        materialChild = null;
        breakChild = null;
        acquireChild = null;
        pickupChild = null;
        quiesceMovement();
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        resumeStartPending = false;
        if (!finished && !isTerminalPhase()) {
            terminateFailed("cancelled");
        }
        quiesceMovement();
    }

    @Override
    public void afterChildrenStopped() {
        materialChild = null;
        clearPathScopes();
        breakChild = null;
        acquireChild = null;
        pickupChild = null;
        quiesceMovement();
    }

    private boolean isTerminalPhase() {
        return phase == Phase.DONE || phase == Phase.PARTIAL || phase == Phase.FAILED;
    }

    private void quiesceMovement() {
        if (controller == null || controller.getBaritone() == null) return;
        controller.getBaritone().getPathingBehavior().forceCancel();
        controller.getBaritone().getInputOverrideHandler().clearAllKeys();
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof MineBlockTask task
                && java.util.Objects.equals(task.params, this.params);
    }

    @Override
    protected String toDebugString() {
        return "MineBlock[" + targetLabel() + "]";
    }

    // ----------------------------------------------------------------------------------- helpers

    /** Writes the always-rewritten factual progress token (mined / noDrops / block) for the model. */
    private void recordProgress() {
        if (runState != null) {
            runState.setMineProgress(MineSkipReport.progressLine(minedTotal, minedNoDrops, lostDrops,
                    targetLabel(), pathProgress(), skipReport()));
        }
    }

    private void updateProgress() {
        recordProgress();
        setDebugState(phase.name() + " mined=" + minedTotal);
    }

    private String tierWord() {
        return requirement.name().toLowerCase(Locale.ROOT);
    }

    private String describeTarget() {
        return targetLabel();
    }

    private String targetLabel() {
        String raw = params.blockId();
        return raw != null ? raw : "block";
    }

    private String blockNameAt(BlockPos pos) {
        try {
            Block block = this.controller.getWorld().getBlockState(pos).getBlock();
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
            return id != null ? id.getPath() : describeTarget();
        } catch (Exception e) {
            return describeTarget();
        }
    }

    /** Player-facing progress note via the controller seam; suppressed once the run is terminal. */
    private void report(String message, boolean milestone) {
        if (runState != null && runState.isTerminal()) {
            return;
        }
        this.controller.reportAgenticProgress(message, milestone);
    }
}
