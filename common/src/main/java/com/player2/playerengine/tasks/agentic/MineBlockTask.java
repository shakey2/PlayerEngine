package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.HarvestStatus;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.PathCheckpoint;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.MaterialAcquisition;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.Movement;
import com.player2.playerengine.automaton.process.BuilderProcess;
import com.player2.playerengine.automaton.utils.BlockStateInterface;
import net.minecraft.network.chat.Component;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskCheckpointCapture;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskCheckpointSource;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.tasks.movement.PickupDroppedItemTask;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.MiningRequirement;
import com.player2.playerengine.util.helpers.StorageHelper;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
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
public final class MineBlockTask extends Task implements TransientlyResumableTask, TrackedTaskOutcomeProvider,
        LiveTaskCheckpointSource<MineBlockRecoveryAdapter.Checkpoint> {

    private enum Phase {
        RESOLVING,
        ACQUIRING_TOOL,
        FINDING_BLOCK,
        /** Walking towards a target the exact route check can't answer for from here. */
        APPROACHING,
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
        PARTIAL_INVENTORY_FULL,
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
     *   <li>{@link #INVENTORY_FULL} — a drop lies there, and nothing may be thrown away to make room for it.</li>
     * </ul>
     */
    private enum PartialCause {
        TIMEOUT,
        RANGE_EXHAUSTED,
        DROPS_UNREACHABLE,
        PATH_MATERIAL,
        BLOCKS_SKIPPED,
        INVENTORY_FULL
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
     * @param sameBlock  the block that was chosen is still there, and no build has reserved it since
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
            String reasonToken, int pathAcquired, int pathExcavated, String pathFailure, MineSkipReport skips,
            Reach reach) {
        public Outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String blockId,
                String reasonToken, int pathAcquired, int pathExcavated, String pathFailure, MineSkipReport skips) {
            this(kind, mined, noDrops, lostDrops, blockId, reasonToken, pathAcquired, pathExcavated, pathFailure,
                    skips, null);
        }

        public Outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String blockId,
                String reasonToken, int pathAcquired, int pathExcavated, String pathFailure) {
            this(kind, mined, noDrops, lostDrops, blockId, reasonToken, pathAcquired, pathExcavated, pathFailure,
                    MineSkipReport.NONE);
        }

        public Outcome(OutcomeKind kind, int mined, int noDrops, int lostDrops, String blockId,
                String reasonToken) { this(kind, mined, noDrops, lostDrops, blockId, reasonToken, 0, 0, null); }
    }

    /**
     * How far this mine looks, once nothing is left to choose.
     *
     * @param radius   blocks around the place where it started
     * @param distance to {@code farther}, from where the companion is now
     * @param farther  the nearest known block that is too far away, or null
     * @param still    nothing moves there until a player comes nearer, so the companion can't go there either
     */
    public record Reach(int radius, int distance, BlockPos farther, boolean still) {
        public Reach(int radius, int distance, BlockPos farther) { this(radius, distance, farther, false); }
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
    public static final String INVENTORY_FULL = "mine_inventory_full";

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

    /** Since the last pause; {@link #mined()} is the count of the whole step. */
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
    /** 10 s for a saved plan's ticket to be written, before its stock counts as unavailable. */
    static final int STOCK_WAIT_TICKS = 200;
    /** The same three tries as the route probe. */
    static final int MAX_BREAK_PATH_FAILURES = 3;
    /** Checks from the nearest place that ran out of time, a second apart, before the way counts as unknown. */
    static final int MAX_SLOW_CHECKS = 4;
    /** Blocks given up since the last broken one; ends a run where nothing works. */
    static final int MAX_REJECTIONS = 8;
    /** A target farther away than this is walked to before the exact check. */
    static final int DIRECT_CHECK_RANGE = 16;
    /** How near each walk goes. The next one is for a check that found nothing from the last. */
    private static final int[] WALK_RANGES = {12, 6, 3};
    /** A walk's own limit without breaking anything, per block of distance: a quarter of walking speed. */
    private static final int WALK_TICKS_PER_BLOCK = 20;
    /** Walking to a far target doesn't use up the time for the work: 1 s per block, 2 min in one run. */
    private static final long WALK_MS_PER_BLOCK = 1_000L;
    static final long MAX_WALK_ALLOWANCE_MS = 120_000L;
    /** A walk's path is checked again for protected blocks this often. */
    private static final int WALK_ADMISSION_TICKS = 20;
    /** Blocks that touch a given-up one and go with it. */
    static final int MAX_VEIN = 64;
    /** A pickaxe is fetched from no farther than before, whatever the reach of the mine. */
    private static final double TOOL_SEARCH_RADIUS = 32.0;
    /** Blocks are left, but another companion digs each of them: a look every second until one is free. */
    static final int SHARED_WAIT_TICKS = 20;
    private static final AtomicLong REQUEST_IDS = new AtomicLong();

    /** Marks this task's entries in the controller's skip list. */
    private final long requestId = REQUEST_IDS.incrementAndGet();
    /** One per chosen target; it survives a transient suspend. */
    private MineBlockProgressLimit progressLimit;
    private int chunkWaitTicks;
    private int sharedWaitTicks;
    private int stockWaitTicks;
    private int breakPathFailures;
    private int rejections;
    /** The result of the last target given up since the last broken block. */
    private String lastGivenUp;
    private int skippedStalled;
    private int skippedNoRoute;
    private int skippedUnknown;
    /** From the last selection query; part of the report only once the run has ended. */
    private int skippedEarlier;

    /** Where the mine started; its radius counts from here, so one target after another can't lead it away. */
    private Vec3 searchCentre;
    private Reach reach;
    private MineApproachTask approachChild;
    /** Range of the last walk to this target; 0 before the first. */
    private int walkRange;
    /** The last walk couldn't get as near as it should. */
    private boolean walkBlocked;
    /** The target whose walk already got its extra time and its line in the chat. */
    private BlockPos announcedWalk;
    private long walkAllowanceMs;
    private IPath admittedWalk;
    private int admittedWalkStep;
    private int admittedWalkTicks;
    private Set<Item> usualDrops;
    private String usualDropsOf;
    private int ticksSinceBreak;
    /** Where the last failed check started, and whether the same check can give another answer. */
    private BlockPos checkedFrom;
    private boolean checkInconclusive;
    private MineSkipReport.Kind checkedCause = MineSkipReport.Kind.UNKNOWN;
    /** The builder's own path ended before the target, or would have broken something protected. */
    private boolean pathFellShort;
    /** Blocks given up for one cause, not yet told to the player. */
    private MineSkipReport.Kind untoldCause;
    private Component untoldBlock;
    private BlockPos untoldPos;
    private int untoldCount;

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

    @Override
    public boolean isTerminal() {
        return isTerminalPhase();
    }

    @Override
    public boolean isSuccessful() {
        return phase == Phase.DONE || phase == Phase.PARTIAL;
    }

    /** One bounded token, also kept in the durable result: {@link MineFailureToken} turns it back into words. */
    @Override
    public String controlledReason() {
        return outcome == null || outcome.reasonToken() == null ? "mine_failed" : MineFailureToken.of(outcome);
    }

    /** For the model when the step succeeded but fell short, as one bounded token; null otherwise. */
    public String shortResult() {
        return phase == Phase.PARTIAL
                ? MineFailureToken.ofShort(outcome, params.countNamed() ? durableMaximumBlocks : 0) : null;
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
        if (resuming) forgetWalk();
        if (activePos != null && pendingHarvestSequence < 0 && !targetBlocks.isEmpty()) {
            boolean settled = materialCheckpoint == null || materialCheckpoint.pending() == null;
            if (settled && claims().isTargetOfAnother(self(), activePos, gameTime())) {
                if (materialCheckpoint != null) settleMaterial();
                releaseTarget(null); // Somebody took it over during the pause.
                phase = Phase.RESOLVING;
            } else {
                claimVein();
            }
        }
        if (activePos != null && pendingHarvestSequence < 0) installPathScopes();
        setDebugState(phase.name());
        report("start", false, MineSkipReport.blockName(params.blockId()));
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
        if (!keepVein()) {
            controller.log("[Agentic] mine_block: a nearer companion took " + activePos.toShortString() + " over");
            stopBreaking();
            releaseTarget(null);
            return null;
        }

        // Overall timeout: partial-success if any block was mined, else a hard failure.
        double elapsedSec = (System.currentTimeMillis() - startMs) / 1000.0;
        if (System.currentTimeMillis() >= recoveryHardDeadlineEpochMs
                || elapsedSec >= params.timeoutSeconds() + walkAllowanceMs / 1000.0 && phase != Phase.RESOLVING) {
            skipIdleTargetAtDeadline();
            snapshotMaterialChild();
            if (minedTotal >= params.maxBlocks() && (phase == Phase.FINDING_BLOCK || phase == Phase.SETTLING)) {
                finishAll(); // The last drop is settled too, so nothing was left to do in more time.
            } else if (mined() > 0) {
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
            case APPROACHING:
                return approach();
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
        // Nothing is left to mine when the pause came right after the last block.
        this.phase = params.maxBlocks() < 1 || ToolRequirementResolver.isHandOnly(requirement)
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
        acquireChild = new ToolAcquisitionTask(requirement, new MineBlockParams(params.blockId(), params.maxBlocks(),
                Math.min(params.radius(), TOOL_SEARCH_RADIUS), params.timeoutSeconds(),
                params.toolAcquireMaxContainers(), params.toolAcquireClimbBudget()), runState, ledger);
        report("get_tool", false, requirement.getMinimumPickaxe().getDescription());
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
        if (sharedWaitTicks > 0 && --sharedWaitTicks > 0) return null;
        Optional<BlockPos> nearest = rejections >= MAX_REJECTIONS ? Optional.empty() : chooseBlock();
        if (nearest.isEmpty()) {
            releaseVein(); // She may wait for others now, and they must not wait for her.
            if (sharedWaitTicks == 0) endWithoutTarget();
            return null;
        }
        this.activePos = nearest.get();
        claimVein();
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
        forgetWalk();
        this.progressLimit = new MineBlockProgressLimit(pathOrigin);
        this.phase = Phase.PROBING_PATH;
        installPathScopes();
        setDebugState(phase.name() + "@" + activePos.toShortString());
        return null;
    }

    /**
     * A vein that nobody works on, else a block that nobody has chosen, else one that its companion is still farther away
     * from. Waits while there are only blocks that others dig.
     */
    private Optional<BlockPos> chooseBlock() {
        MineVeinClaims claims = claims();
        long now = gameTime();
        if (!claims.othersWork(self(), now)) return getClosestBlock(true, pos -> true);
        Optional<BlockPos> found = getClosestBlock(true, pos -> !claims.isVeinOfAnother(self(), pos, now));
        if (found.isEmpty()) found = getClosestBlock(true, pos -> !claims.isTargetOfAnother(self(), pos, now));
        if (found.isEmpty()) found = getClosestBlock(true, pos -> claims.mayTakeOver(self(), pos, away(pos), now));
        if (found.isEmpty() && getClosestBlock(true, pos -> true).isPresent()) {
            sharedWaitTicks = SHARED_WAIT_TICKS;
            setDebugState("WAITING_FOR_OTHERS");
        }
        return found;
    }

    private void claimVein() {
        claims().claim(self(), activePos, vein(activePos), away(activePos), gameTime());
    }

    /**
     * False when a nearer companion has taken over the block that she was still on her way to. Between two targets nothing
     * is kept up, so that a claim ends by itself.
     */
    private boolean keepVein() {
        if (activePos == null) return true;
        boolean onTheWay = pendingHarvestSequence < 0 && materialCheckpoint == null
                && (phase == Phase.PROBING_PATH || phase == Phase.APPROACHING || phase == Phase.BREAKING)
                && !activePos.equals(live.breakSight().pos());
        claims().keep(self(), onTheWay ? away(activePos) : 0.0, gameTime());
        return !onTheWay || !claims().isTargetOfAnother(self(), activePos, gameTime());
    }

    private double away(BlockPos pos) {
        return Math.sqrt(controller.getPlayer().blockPosition().distSqr(pos));
    }

    private void releaseVein() {
        if (controller != null && controller.getPlayer() != null) claims().release(self());
    }

    private MineVeinClaims claims() {
        return MineVeinClaims.of(controller.getWorld());
    }

    private UUID self() {
        return controller.getPlayer().getUUID();
    }

    private long gameTime() {
        return controller.getWorld().getGameTime();
    }

    /** Nothing can be chosen, or too many targets in a row were given up. */
    private void endWithoutTarget() {
        boolean skippedInRange = lastGivenUp == null && getClosestBlock(false, pos -> true).isPresent();
        String result = resultWithoutTarget(lastGivenUp, skippedInRange, mined() > 0);
        if (result.endsWith("_in_range")) reach = findReach();
        if (result.startsWith("path_material_")) {
            terminatePathFailure(result);
        } else if (mined() == 0) {
            terminateFailed(result);
        } else if (result.equals(MineSkipReport.REASON)) {
            finishPartial("the blocks left in range are skipped", PartialCause.BLOCKS_SKIPPED);
        } else {
            finishPartial("no more target blocks in range", PartialCause.RANGE_EXHAUSTED);
        }
    }

    /**
     * Nearest reachable, breakable target block within radius of the start that isn't on the skip list. It knows what
     * {@code scan} knows, however far away: getting there is the walk's part, not a reason to leave it out. Copies the
     * {@code MineOrCollectTask.getClosestBlock} predicate (unreachable filter + {@link MineLiveAccess#canBreak})
     * rather than extending {@code MineAndCollectTask}.
     *
     * @param useSkips false ignores the skip list and leaves the count of earlier skips as it was
     * @param free     what other companions leave to her
     */
    private Optional<BlockPos> getClosestBlock(boolean useSkips, Predicate<BlockPos> free) {
        MineTargetSkipList skips = this.controller.getMineTargetSkipList();
        Vec3 origin = this.controller.getPlayer().position();
        if (searchCentre == null) searchCentre = origin;
        Block[] blocks = targetBlocks.toArray(Block[]::new);
        var workable = live.workable();
        SkipFilter filter = new SkipFilter(skips, dimensionId(), this.controller.getWorld().getGameTime(), requestId,
                searchCentre, params.radius());
        Optional<BlockPos> found = this.controller.getBlockScanner().getNearestBlock(
                origin,
                check -> withinRadius(searchCentre, check, params.radius())
                        && free.test(check)
                        && MinePathMaterialProbe.loaded(this.controller.getWorld(), check)
                        && workable.test(check)
                        && !this.controller.getBlockScanner().isUnreachable(check)
                        && live.canBreak(check)
                        // Last, so it counts only what nothing else leaves out.
                        && (!useSkips || skips.size() == 0 || filter.allows(check, blockIdAt(check))),
                blocks);
        if (useSkips) skippedEarlier = filter.earlier();
        return found;
    }

    /** The nearest known block that is too far away, for the report: beyond the radius, or where nothing moves. */
    private Reach findReach() {
        var workable = live.workable();
        BlockPos farther = controller.getBlockScanner().getNearestBlock(controller.getPlayer().position(),
                check -> MinePathMaterialProbe.loaded(controller.getWorld(), check)
                        && (!withinRadius(searchCentre, check, params.radius()) || !workable.test(check))
                        && !controller.getBlockScanner().isUnreachable(check) && live.canBreak(check),
                targetBlocks.toArray(Block[]::new)).orElse(null);
        int distance = farther == null ? 0 : distance(controller.getPlayer().blockPosition(), farther);
        return new Reach((int) Math.round(params.radius()), distance, farther, farther != null && !workable.test(farther));
    }

    private static int distance(BlockPos from, BlockPos to) {
        return (int) Math.round(Math.sqrt(from.distSqr(to)));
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
                if (!breakChild.pathFailed() && ++breakPathFailures < MAX_BREAK_PATH_FAILURES) {
                    // Something else ended the dig. That says nothing about the way.
                    pathRecheckRequested = true;
                    return true;
                }
                // The check had found a way, so "no way" would be wrong.
                rejectTarget(MineSkipReport.Kind.UNKNOWN);
                return false;
            case STALLED_BREAK:
                rejectTarget(MineSkipReport.Kind.STALLED);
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
        boolean sameBlock = sameId && targetBlocks.contains(state.getBlock()) && !live.reserved(activePos);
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
        rejectTarget(MineSkipReport.Kind.STALLED);
    }

    /**
     * Gives the target up: the block stays, and every request leaves it out for a while. Without a known route the blocks
     * that touch it go too, since the answer is the same for a whole vein. A break that stalled says nothing about them.
     */
    private void rejectTarget(MineSkipReport.Kind cause) {
        BlockPos pos = activePos;
        Component block = MinePathMaterialProbe.liveState(controller, pos).getBlock().getName();
        // Stop first: if that throws, there is no entry and the mine's own deadline bounds the run.
        stopBreaking();
        int count = 0;
        for (BlockPos skipped : cause == MineSkipReport.Kind.STALLED ? List.of(pos) : vein(pos)) {
            controller.getMineTargetSkipList().add(pathTargetDimension, skipped, blockIdAt(skipped), requestId,
                    controller.getWorld().getGameTime());
            count++;
        }
        switch (cause) {
            case STALLED -> skippedStalled += count;
            case NO_ROUTE -> skippedNoRoute += count;
            default -> skippedUnknown += count;
        }
        rejections++;
        releaseTarget(MineSkipReport.REASON);
        if (untoldCount > 0 && (untoldCause != cause || !untoldBlock.equals(block))) tellGivenUp();
        if (untoldCount == 0) {
            untoldCause = cause;
            untoldBlock = block;
            untoldPos = pos;
        }
        untoldCount += count;
        recordProgress();
    }

    /** The target and the target blocks connected to it, corners included. */
    private List<BlockPos> vein(BlockPos first) {
        BlockStateInterface view = new BlockStateInterface(controller.getWorld());
        List<BlockPos> found = new ArrayList<>();
        Set<BlockPos> seen = new LinkedHashSet<>(List.of(first));
        ArrayDeque<BlockPos> open = new ArrayDeque<>(seen);
        while (!open.isEmpty() && found.size() < MAX_VEIN) {
            BlockPos pos = open.poll();
            found.add(pos);
            for (BlockPos near : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
                if (seen.contains(near) || !MinePathMaterialProbe.loaded(controller.getWorld(), near)) continue;
                BlockPos next = near.immutable();
                seen.add(next);
                if (targetBlocks.contains(view.get0(next).getBlock())) open.add(next);
            }
        }
        return found;
    }

    /**
     * Tells the player what was given up, once the companion really goes on with something else. When that was all there
     * is, the result line has the count and this one is never sent.
     */
    private void tellGivenUp() {
        if (untoldCount == 0) return;
        if (runState != null && runState.isTerminal()) return;
        controller.reportAgenticProgress(
                MineSkipReport.skipLine(untoldCause, untoldBlock, untoldPos, untoldCount), true);
        untoldCount = 0;
    }

    /** Lets the target go without a skip entry. */
    private void dropTarget(String result) {
        stopBreaking();
        releaseTarget(result);
    }

    private void releaseTarget(String result) {
        releaseVein();
        lastGivenUp = result;
        activePos = null;
        activeBlockId = null;
        progressLimit = null;
        routeFooting = Set.of();
        phase = Phase.FINDING_BLOCK;
        setDebugState(phase.name());
    }

    private void stopBreaking() {
        stopWalking();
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

    /** The blocks of the whole step, those from before a pause included. */
    private int mined() {
        return priorMutatedBlocks + minedTotal;
    }

    /** What was skipped; the earlier requests' part is known only at the end of the run. */
    private MineSkipReport skipReport() {
        return new MineSkipReport(skippedStalled, skippedNoRoute, skippedUnknown, isTerminalPhase() ? skippedEarlier : 0);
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
            if (pathFellShort) {
                // The check found a route, but the pathfinder's own path is no use: it ends too early, or goes through
                // something protected.
                pathFellShort = false;
                if (!walkCloser(live.standing()) && ++breakPathFailures >= MAX_BREAK_PATH_FAILURES) {
                    rejectTarget(MineSkipReport.Kind.UNKNOWN);
                }
            }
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
            tellGivenUp();
            breakChild = live.newBreakChild(
                    activePos, () -> ++breakPathFailures >= MAX_BREAK_PATH_FAILURES);
            report("breaking", false, blockNameAt(activePos));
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
        this.ticksSinceBreak = 0;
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
            report("no_drops", true, MineSkipReport.blockName(params.blockId()),
                    requirement.getMinimumPickaxe().getDescription());
            updateProgress();
            this.phase = Phase.FINDING_BLOCK;
            setDebugState(phase.name());
            return null;
        }

        // Correct tool: prefer the nearby drop (copy the MineOrCollectTask prefer-drop loop).
        if (pickupChild == null) {
            // The nearest drop of this break (a wrong-tool break is handled above, so the drop is whatever the loot
            // table produced). The stone that was dug away before it lies around here too.
            double pickupRadius = Math.min(8.0, params.radius());
            // A fight can end far from the block, and water carries a drop along, often with her behind it: around both.
            Vec3 her = this.controller.getPlayer().position();
            Vec3 block = activePos == null ? her : Vec3.atCenterOf(activePos);
            ToDoubleFunction<ItemEntity> distance = e -> Math.min(e.distanceToSqr(her), e.distanceToSqr(block));
            Set<Item> usual = usualDrops();
            // An older pile of the same item is only taken for the drop when nothing as young as the break is there.
            Optional<ItemEntity> nearby = this.controller.getEntityTracker()
                    .getItemDropsWithin(block, pickupRadius + Math.sqrt(her.distanceToSqr(block)), e -> !e.isRemoved()
                            && distance.applyAsDouble(e) <= pickupRadius * pickupRadius && fromThisBreak(usual, e))
                    .stream()
                    .min(java.util.Comparator.comparing((ItemEntity e) -> !usual.contains(e.getItem().getItem()))
                            .thenComparing(e -> !asYoungAsTheBreak(e))
                            .thenComparingDouble(distance));
            ticksSinceBreak++;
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
                finishDropNotSeen();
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
            if (!live.roomFor(target.getItem())) {
                endWithFullInventory(item, count);
                return null;
            }
            // Capture the ground-truth pickup baseline BEFORE the child runs. Because the pickup child is
            // infinite and never self-finishes, collection is detected below from the inventory delta of
            // this exact item — NOT from the child stopping. pickupTarget corroborates void/destroyed vs.
            // still-present-but-unreachable at budget expiry.
            pickupItem = item;
            pickupPreCount = this.controller.getItemStorage().getItemCount(item);
            pickupExpected = count;
            pickupTarget = target;
            if (runState != null) runState.setMineDropBaseline(pickupPreCount);
            observeHarvestOutput(item, count);
            pickupChild = pickup(target, new ItemTarget(item, count));
            report("collecting", false, item.getDescription());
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
                if (!gone && pickupTarget != null && !live.roomFor(pickupTarget.getItem())) {
                    endWithFullInventory(pickupItem, Math.max(1, pickupExpected)); // It filled up on the way.
                    return null;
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
                reportLostDrop(gone);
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
        reportLostDrop(gone);
        updateProgress();
        this.phase = Phase.FINDING_BLOCK;
        setDebugState(phase.name());
        return null;
    }

    /** Goes to the drop that was chosen, not to an older pile that lies nearer. When it joined another one, that one counts. */
    private static PickupDroppedItemTask pickup(ItemEntity chosen, ItemTarget item) {
        return new PickupDroppedItemTask(item, true) {
            @Override
            protected Optional<ItemEntity> getClosestTo(PlayerEngineController mod, Vec3 pos) {
                return isValid(mod, chosen) ? Optional.of(chosen) : super.getClosestTo(mod, pos);
            }
        };
    }

    /** The drop stays where it is. Every further block would only add another one. */
    private void endWithFullInventory(Item item, int count) {
        finishHarvestReceipt(HarvestStatus.LOST_OUTPUT, itemId(item), count);
        clearPickupState();
        activePos = null;
        activeBlockId = null;
        updateProgress();
        finishPartial("inventory full", PartialCause.INVENTORY_FULL);
    }

    /** No drop lies there. She may have seen it before a fight: then she has it by now, or it is lost. */
    private void finishDropNotSeen() {
        var seen = pendingHarvestSequence < 0 ? null : harvestReceipts.get(pendingHarvestSequence);
        int before = runState == null ? -1 : runState.getMineDropBaseline();
        if (seen == null || seen.status() != HarvestStatus.OUTPUT_OBSERVED || before < 0) {
            finishHarvestReceipt(HarvestStatus.NO_OUTPUT_SEEN, null, 0L);
            return;
        }
        Item item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(seen.outputItemId()));
        boolean hers = controller.getItemStorage().getItemCount(item) - before >= seen.outputUnits();
        finishHarvestReceipt(hers ? HarvestStatus.CREDITED : HarvestStatus.LOST_OUTPUT, seen.outputItemId(), seen.outputUnits());
        if (hers) return;
        lostDrops++;
        reportLostDrop(true);
    }

    private void reportLostDrop(boolean gone) {
        report(gone ? "drop_gone" : "drop_unreachable", true, MineSkipReport.blockName(params.blockId()));
    }

    /** An item that this block leaves behind, or anything as young as the break: a mod may have changed the loot. */
    private boolean fromThisBreak(Set<Item> usual, ItemEntity drop) {
        return usual.contains(drop.getItem().getItem()) || asYoungAsTheBreak(drop);
    }

    private boolean asYoungAsTheBreak(ItemEntity drop) {
        return drop.getAge() <= ticksSinceBreak + 2;
    }

    private Set<Item> usualDrops() {
        if (usualDrops == null || !Objects.equals(usualDropsOf, activeBlockId)) {
            ResourceLocation id = activeBlockId == null ? null : ResourceLocation.tryParse(activeBlockId);
            usualDrops = id == null ? Set.of() : MineDrops.of(controller.getWorld(), BuiltInRegistries.BLOCK.get(id));
            usualDropsOf = activeBlockId;
        }
        return usualDrops;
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
        BlockPos from = live.standing();
        if (walkRange == 0 && from.distSqr(activePos) > DIRECT_CHECK_RANGE * DIRECT_CHECK_RANGE && walkCloser(from)) {
            return null;
        }
        if (probeFailures > 0 && !checkInconclusive && from.equals(checkedFrom)) {
            // The same check in the same world has the same answer.
            rejectTarget(checkedCause);
            return null;
        }
        MinePathMaterialProbe.Stock stock = live.stock();
        if (stock.pending() && stockWaitTicks++ < STOCK_WAIT_TICKS) return null;
        stockWaitTicks = 0;
        if (!live.claimCheck()) return null;
        if (materialCheckpoint == null) pathOrigin = from;
        MinePathMaterialProbe.Result route = live.probe(from, activePos, params.radius(), routeGeneration);
        if (!route.complete()) {
            routeNotFound(route, from);
            return null;
        }
        checkedFrom = null;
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

    /** Nearer first. From the nearest place the check is repeated only if something changed since. */
    private void routeNotFound(MinePathMaterialProbe.Result route, BlockPos from) {
        controller.log("[Agentic] mine_block: check from " + from.toShortString() + " to " + activePos.toShortString()
                + ": " + route.reason() + ", " + route.search().describe());
        boolean targetAway = "path_material_chunk_unavailable".equals(route.reason());
        if (!targetAway && walkCloser(from)) return;
        checkedFrom = from;
        checkedCause = route.noRoute() ? MineSkipReport.Kind.NO_ROUTE : MineSkipReport.Kind.UNKNOWN;
        // A missing chunk can arrive. A slow moment of the server can use up the time limit: more looks for that.
        boolean slow = route.search().end() == MinePathMaterialProbe.SearchEnd.TIME_LIMIT;
        checkInconclusive = targetAway || slow
                || route.search().end() == MinePathMaterialProbe.SearchEnd.MISSING_CHUNK;
        if (++probeFailures >= (slow ? MAX_SLOW_CHECKS : targetAway ? 3 : 2)) rejectTarget(checkedCause);
        else probeRetryTicks = MinePathMaterialProbe.RETRY_TICKS;
    }

    // -------------------------------------------------------------------------------- APPROACHING

    /** The largest walk range that brings the companion clearly nearer than it is and than the last walk; 0 for none. */
    static int nextWalkRange(int distance, int lastRange) {
        for (int range : WALK_RANGES) {
            if (range * 4 <= distance * 3 && (lastRange == 0 || range < lastRange)) return range;
        }
        return 0;
    }

    /** @return false when the companion is already as near as a walk can bring it */
    private boolean walkCloser(BlockPos from) {
        int distance = distance(from, activePos);
        int range = walkBlocked || materialCheckpoint != null ? 0 : nextWalkRange(distance, walkRange);
        if (range == 0) return false;
        walkRange = range;
        progressLimit = new MineBlockProgressLimit(
                controller.getPlayer().blockPosition(), distance * WALK_TICKS_PER_BLOCK);
        phase = Phase.APPROACHING;
        setDebugState(phase.name() + "@" + activePos.toShortString() + " to " + range);
        controller.log("[Agentic] mine_block: walking to within " + range + " of " + activePos.toShortString()
                + ", " + distance + " blocks away");
        if (!activePos.equals(announcedWalk) && distance > DIRECT_CHECK_RANGE) {
            announcedWalk = activePos;
            walkAllowanceMs = Math.min(MAX_WALK_ALLOWANCE_MS, walkAllowanceMs + distance * WALK_MS_PER_BLOCK);
            tellGivenUp();
            controller.reportAgenticProgress(Component.translatable("message.playerengine.mine.walking",
                    MinePathMaterialProbe.liveState(controller, activePos).getBlock().getName(), distance), true);
        }
        return true;
    }

    /**
     * Walks until the companion is near enough for the next check, or can't get nearer. The target is only looked at
     * again when it is gone; its chunk may be away for a while, since the companion is on its way there.
     */
    private Task approach() {
        if (activePos == null || activeBlockId == null || !dimensionId().equals(pathTargetDimension)) {
            terminatePathFailure("path_material_target_changed");
            return null;
        }
        if (MinePathMaterialProbe.loaded(controller.getWorld(), activePos)
                && !activeBlockId.equals(blockIdAt(activePos))) {
            dropTarget("path_material_target_changed");
            return null;
        }
        if (!live.workable().test(activePos)) {
            // The players went away. Nothing is given up: the next choice leaves it out and says why.
            dropTarget(MinePathMaterialProbe.loaded(controller.getWorld(), activePos)
                    ? null : "path_material_chunk_unavailable");
            return null;
        }
        boolean arrived = controller.getPlayer().blockPosition().distSqr(activePos) <= walkRange * walkRange;
        boolean ended = progressStalled()
                || approachChild != null && (approachChild.noWayOn() || approachChild.stopped());
        if (arrived || ended) {
            walkBlocked = !arrived;
            controller.log("[Agentic] mine_block: " + (arrived ? "walk done at " : "no way nearer than ")
                    + controller.getPlayer().blockPosition().toShortString());
            stopWalking();
            quiesceMovement();
            progressLimit = new MineBlockProgressLimit(controller.getPlayer().blockPosition());
            probeFailures = 0;
            probeRetryTicks = 0;
            routeGeneration++;
            phase = Phase.PROBING_PATH;
            setDebugState(phase.name() + "@" + activePos.toShortString());
            return null;
        }
        if (approachChild == null) approachChild = live.newApproachChild(activePos, walkRange);
        return approachChild;
    }

    private void stopWalking() {
        if (approachChild != null && approachChild.controller != null && !approachChild.stopped()) {
            approachChild.stop(this);
        }
        approachChild = null;
        admittedWalk = null;
    }

    /** A new target, or a companion that something else may have moved: the walk is decided again. */
    private void forgetWalk() {
        approachChild = null;
        admittedWalk = null;
        walkRange = 0;
        walkBlocked = false;
        checkedFrom = null;
        checkInconclusive = false;
        pathFellShort = false;
    }

    /**
     * A walk may dig, but it places nothing and breaks nothing that is protected. A step can dig away the floor a later
     * one counts on, as on the way up from a pit. The companion goes on until it is there; from there a new path starts.
     */
    private boolean admitWalk(IPath path) {
        int current = live.stepOf(path);
        var steps = path.movements();
        if (leavesWorkableArea(path, current)) return false;
        // Between two full looks only the step in work: something can be placed in it at any time.
        boolean known = path == admittedWalk && current == admittedWalkStep && --admittedWalkTicks > 0;
        CalculationContext context = new CalculationContext(controller.getBaritone());
        for (int i = current; i < (known ? Math.min(current + 1, steps.size()) : steps.size()); i++) {
            var step = steps.get(i);
            if (!(step instanceof Movement movement)) return false;
            if (!MinePathMaterialProbe.loaded(controller.getWorld(), step.getSrc())
                    || !MinePathMaterialProbe.loaded(controller.getWorld(), step.getDest())) {
                // Too far ahead to know. The path is looked at again on the way.
                break;
            }
            movement.resetBlockCache();
            boolean places = !known && i == current && !movement.toPlace(context.bsi).isEmpty();
            if (places || movement.toBreak(context.bsi).stream().anyMatch(context::mustStay)) {
                controller.log("[Agentic] mine_block: walk refused, the step to " + step.getDest().toShortString()
                        + (places ? " needs a placed block" : " breaks a protected block"));
                return false;
            }
        }
        if (known) return true;
        admittedWalk = path;
        admittedWalkStep = current;
        admittedWalkTicks = WALK_ADMISSION_TICKS;
        return true;
    }

    /** The companion would freeze there. It stops one step before. */
    private boolean leavesWorkableArea(IPath path, int current) {
        var workable = live.workable();
        var steps = path.movements();
        for (int i = current; i < Math.min(current + 2, steps.size()); i++) {
            if (workable.test(steps.get(i).getDest())) continue;
            controller.log("[Agentic] mine_block: path refused, nothing moves at " + steps.get(i).getDest().toShortString());
            return true;
        }
        return false;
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
                if (!live.claimCheck()) return null;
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
        if (returnedStock.pending() && stockWaitTicks++ < STOCK_WAIT_TICKS) return null;
        stockWaitTicks = 0;
        if (!returnedStock.available() || returnedStock.units() < materialCheckpoint.targetStock()) {
            terminatePathFailure(returnedStock.available() ? "path_material_stock_short" : returnedStock.reason());
            return null;
        }
        settleMaterial();
        phase = Phase.PROBING_PATH;
        routeGeneration++;
        probeFailures = 0;
        probeRetryTicks = 0;
        controller.reportAgenticProgress(Component.translatable(
                "message.playerengine.mine.path_material_resume", pathAcquired), true);
        recordProgress();
        return null;
    }

    /** Counts what the trip for path material brought, and ends it. */
    private void settleMaterial() {
        pathAcquired += materialCheckpoint.acquired();
        pathExcavated += materialCheckpoint.excavated();
        materialCheckpoint = null;
        materialChild = null;
        releaseMaterialEvidence();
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
                            && MinePathMaterialProbe.maySelect(controller, ledger, stack), this::admitPath, this::mayHit);
        } catch (RuntimeException unavailable) {
            clearPathScopes();
            terminatePathFailure("path_material_route_unknown");
        }
    }

    private void clearPathScopes() {
        live.clearScopes(this);
    }

    /** Asked on every tick of a dig: a block can become protected after its path was admitted. */
    private boolean mayHit(BlockPos pos) {
        return pos.equals(activePos) || !new CalculationContext(controller.getBaritone()).mustStay(pos);
    }

    private boolean admitPath(IPath path) {
        if (materialChild != null) {
            if (materialChild.admits(path)) return true;
            pathRecheckRequested = true;
            return false;
        }
        if (phase == Phase.APPROACHING && activePos != null) return admitWalk(path);
        if (phase != Phase.BREAKING || activePos == null) return false;
        CalculationContext context = new CalculationContext(controller.getBaritone());
        if (!MinePathMaterialProbe.loaded(controller.getWorld(), activePos)) {
            pathRecheckRequested = true;
            return false;
        }
        if (!BuilderProcess.singleBlockBreakGoal(activePos, context).isInGoal(path.getDest())) {
            pathRecheckRequested = true;
            pathFellShort = true;
            return false;
        }
        var demand = MinePathMaterialProbe.count(path, context, activePos, routeGeneration);
        if (MinePathMaterialProbe.ROUTE_PROTECTED.equals(demand.reason()) || leavesWorkableArea(path, live.stepOf(path))) {
            pathRecheckRequested = true;
            pathFellShort = true;
            return false;
        }
        var stock = live.stock();
        // Without a count only a path that places nothing goes on.
        boolean enough = stock.available() ? stock.units() >= demand.required()
                : stock.pending() && demand.required() == 0;
        if (!demand.complete() || !enough) {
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
                routeFooting, materialCheckpoint, materialEvidence, live::claimCheck);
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
                startMs + Math.round(params.timeoutSeconds() * 1000.0) + walkAllowanceMs);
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

    /** What the step broke without a drop before a pause; it counts for the end of the whole step. */
    public MineBlockTask restoreLosses(int noDrops, int lost) {
        if (noDrops < 0 || lost < 0 || noDrops + lost > priorMutatedBlocks) {
            throw new IllegalArgumentException("invalid recovered mine losses");
        }
        minedNoDrops = noDrops;
        lostDrops = lost;
        return this;
    }

    public int minedNoDrops() {
        return minedNoDrops;
    }

    public int lostDrops() {
        return lostDrops;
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
                totalPathAcquired(), totalPathExcavated(), pathFailure, skipReport(), reach);
    }

    private void terminatePathFailure(String reason) {
        snapshotMaterialChild();
        pathFailure = reason;
        stopChildren();
        if (mined() > 0) finishPartial(reason, PartialCause.PATH_MATERIAL);
        else terminateFailed(reason);
    }

    /** The one line about the result. The command and the plan add none of their own. */
    private void tellResult() {
        if (MineSkipReport.REASON.equals(outcome.reasonToken())) untoldCount = 0; // That line has the count.
        tellGivenUp();
        if (runState != null && runState.isTerminal()) return;
        controller.reportAgenticProgress(
                MineResultText.playerLine(outcome, params.countNamed() ? durableMaximumBlocks : 0), true);
        if (runState != null && outcome.kind() == OutcomeKind.FAILED) runState.setFailureToldToPlayer();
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
        finishAll();
        return null;
    }

    /** Every block asked for is broken, and each drop is taken or known to be lost. */
    private void finishAll() {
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
    }

    // ----------------------------------------------------------------------------------- terminal

    private void finishDone() {
        this.phase = Phase.DONE;
        this.finished = true;
        releaseVein();
        this.outcome = newOutcome(OutcomeKind.CLEAN_SUCCESS, mined(), 0, 0, targetLabel(), null);
        recordProgress();
        // Clean success: no degradation set, factual count only (AgenticDegradationSummary mine arm
        // reads mined= for the clean factual clause). minedNoDrops==0 guaranteed on this path.
        setDebugState(Phase.DONE.name());
        this.controller.log("[Agentic] mine_block: done (mined=" + mined() + " block=" + targetLabel() + ")");
        tellResult();
    }

    private void finishPartial(String message, PartialCause cause) {
        this.phase = Phase.PARTIAL;
        this.finished = true; // PARTIAL maps to a SUCCEEDED step with a visible degradation note.
        releaseVein();
        if (cause == PartialCause.INVENTORY_FULL) {
            this.outcome = newOutcome(OutcomeKind.PARTIAL_INVENTORY_FULL, mined(), minedNoDrops, lostDrops,
                    targetLabel(), INVENTORY_FULL);
        } else if (minedNoDrops > 0) {
            // No-drops degradation always wins regardless of why we stopped iterating.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_NO_DROPS, mined(), minedNoDrops, lostDrops,
                    targetLabel(), "incorrect_tool_no_drops");
        } else if (cause == PartialCause.DROPS_UNREACHABLE || lostDrops > 0) {
            // Ore WAS broken but one or more drops could not be reached (water/void) — a truthful partial
            // SUCCESS, never a failure and never CLEAN. Wins over range/timeout so the model is told the
            // drops were lost, not merely that the bot ran out of blocks or time.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_DROPS_LOST, mined(), 0, lostDrops,
                    targetLabel(), "drops_unreachable");
        } else if (cause == PartialCause.PATH_MATERIAL) {
            this.outcome = newOutcome(OutcomeKind.PARTIAL_PATH_MATERIAL, mined(), 0, 0,
                    targetLabel(), pathFailure);
        } else if (cause == PartialCause.BLOCKS_SKIPPED) {
            // Matching blocks are left in range, but all of them were given up on. Never "no more blocks".
            this.outcome = newOutcome(OutcomeKind.PARTIAL_BLOCKS_SKIPPED, mined(), 0, 0,
                    targetLabel(), MineSkipReport.REASON);
        } else if (cause == PartialCause.RANGE_EXHAUSTED) {
            // No more matching blocks within range — NOT a timeout; the bot must relocate to mine more.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_RANGE_EXHAUSTED, mined(), 0, 0,
                    targetLabel(), "no_more_blocks_in_range");
        } else {
            // Genuine overall timeout — more blocks may remain; retrying can continue.
            this.outcome = newOutcome(OutcomeKind.PARTIAL_TIMEOUT, mined(), 0, 0,
                    targetLabel(), "timeout");
        }
        recordProgress();
        if (runState != null) {
            // Every partial is a visible degradation the MODEL must see (DESIGN.md §3); the agentic
            // summary reads ONLY the DegradationLevel signal, never the factual *Progress string. The
            // no-drops case wins regardless of why iteration stopped; otherwise the cause picks the
            // truthful token (timeout vs relocate-to-mine-more). AgenticDegradationSummary.mineClause()
            // humanizes each token into an actionable model clause.
            if (cause == PartialCause.INVENTORY_FULL) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, INVENTORY_FULL);
            } else if (minedNoDrops > 0) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "incorrect_tool_no_drops");
            } else if (cause == PartialCause.DROPS_UNREACHABLE || lostDrops > 0) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "drops_unreachable");
            } else if (cause == PartialCause.PATH_MATERIAL) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, pathFailure);
            } else if (cause == PartialCause.BLOCKS_SKIPPED) {
                runState.setMineDegraded(DegradationLevel.PARTIAL, MineSkipReport.REASON);
            } else if (cause == PartialCause.RANGE_EXHAUSTED) {
                // Everything in reach is a full result when nobody asked for a number.
                if (params.countNamed()) runState.setMineDegraded(DegradationLevel.PARTIAL, "no_more_blocks_in_range");
            } else {
                runState.setMineDegraded(DegradationLevel.PARTIAL, "timeout");
            }
        }
        setDebugState(Phase.PARTIAL.name());
        this.controller.log("[Agentic] mine_block: partial: " + message
                + " (mined=" + mined() + " noDrops=" + minedNoDrops + " lostDrops=" + lostDrops
                + " block=" + targetLabel() + ")");
        tellResult();
    }

    private void terminateFailed(String reason) {
        this.phase = Phase.FAILED;
        this.finished = false; // forced-stop path: stopped()==true && isFinished()==false => FAILED step.
        this.outcome = newOutcome(OutcomeKind.FAILED, mined(), minedNoDrops, lostDrops,
                targetLabel(), reason);
        // Hard-failure channel (B1): write the reason to mineProgress so the executor's
        // progressForKind("mine_block") surfaces the SPECIFIC reason to the model (DESIGN.md §3).
        if (runState != null) {
            String said = reach == null ? reason : reason + " (" + MineResultText.reachNote(reach) + ")";
            runState.setMineProgress(MineSkipReport.failureLine(said, mined(), minedNoDrops, lostDrops,
                    targetLabel(), pathProgress(), skipReport()));
        }
        stopChildren();
        setDebugState("FAILED:" + reason);
        this.controller.log("[Agentic] mine_block: " + reason + " (block=" + targetLabel() + ")");
        // A cancelled job didn't fail. Whoever cancelled it says so.
        if (!reason.equals("cancelled")) tellResult();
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
        stopWalking();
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
            this.outcome = newOutcome(OutcomeKind.FAILED, mined(), minedNoDrops, lostDrops,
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
        approachChild = null;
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
        releaseVein(); // After every pause, stop and failure.
        materialChild = null;
        clearPathScopes();
        approachChild = null;
        admittedWalk = null;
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
            String next = reach == null || reach.farther() == null ? "" : MineSkipReport.nextField(reach);
            runState.setMineProgress(MineSkipReport.progressLine(mined(), minedNoDrops, lostDrops,
                    targetLabel(), pathProgress() + next, skipReport()));
        }
    }

    private void updateProgress() {
        recordProgress();
        setDebugState(phase.name() + " mined=" + mined());
    }

    private String tierWord() {
        return requirement.name().toLowerCase(Locale.ROOT);
    }

    private String targetLabel() {
        String raw = params.blockId();
        return raw != null ? raw : "block";
    }

    private Component blockNameAt(BlockPos pos) {
        return MinePathMaterialProbe.liveState(controller, pos).getBlock().getName();
    }

    /** Player-facing progress note via the controller seam; suppressed once the run is terminal. */
    private void report(String step, boolean milestone, Object... args) {
        if (runState != null && runState.isTerminal()) {
            return;
        }
        this.controller.reportAgenticProgress(
                Component.translatable("message.playerengine.mine.step." + step, args), milestone);
    }
}
