package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.DebitResult;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryRecipeEvidence;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.SmeltDeferredRecoveryAdapter;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.FrozenFurnaceCustodyGate;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftInventoryToFurnaceMutationPort;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftCustodyTransferLineage;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftCustodyTransferPayload;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftFurnaceCreditIntentReconciler;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftFurnaceOutputReleaseGuard;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.automaton.api.entity.IInventoryProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardFeedback;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.cooking.FurnaceStateReader.FurnaceState;
import com.player2.playerengine.tasks.cooking.FuelPlanner.FuelPlan;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess.CookKind;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess.CookResolution;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccessImpl;
import com.player2.playerengine.tasks.crafting.DescribesProgress;
import com.player2.playerengine.tasks.deferred.DeferredDegradation;
import com.player2.playerengine.tasks.deferred.DeferredJobRecord;
import com.player2.playerengine.tasks.deferred.DeferredJobStore;
import com.player2.playerengine.tasks.deferred.DeferredProgress;
import com.player2.playerengine.tasks.movement.GetCloseToBlockTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import org.jetbrains.annotations.Nullable;

/**
 * v1 self-contained deferred smelting task: locate a furnace, walk to it, load input + fuel,
 * park-and-wait while the furnace cooks (polling the live BE every server tick, never a wall-clock
 * timer), park-and-resume if the bot wanders off and the chunk stops ticking, then collect the
 * output and finish.
 *
 * <p>Extends {@link Task} directly and uses the canonical parked idiom: while waiting for the cook,
 * {@link #onTick()} returns {@code null} and {@link #isFinished()} stays {@code false} (mirroring
 * {@code SleepThroughNightTask}/{@code WaitForDragonAndPearlTask}). It does NOT extend
 * {@code ResourceTask} and does NOT use a {@code TimerGame} — the furnace Block Entity is the sole
 * source of truth for completion (output count present + input drained), per the plan invariants.
 *
 * <h3>State machine (internal; invisible to {@code StepState})</h3>
 * <pre>
 *   LOCATE_FURNACE -> GO_TO_FURNACE -> LOAD -> WAIT_FOR_COOK -> COLLECT -> DONE
 *                                                              \-> DEGRADED (terminal)
 * </pre>
 * On resume (a job already persisted for this furnace), the furnace position is read straight from
 * the {@link DeferredJobRecord} — the scanner is NOT consulted, because it repopulates each tick and
 * drops the furnace once the bot roams out of the ~8-block scan radius.
 *
 * <h3>v1 scope (SETTLED)</h3>
 * Self-contained "load -> stand by -> collect". NO front-load / overlap "do other work while it
 * cooks" scheduling — that is a deferred follow-up (plan Decision 7). The "may wander within range"
 * flag is reserved ({@code allowYield}) and defaults off; v1 always stands by the furnace.
 *
 * <h3>Terminal outcome (dual-audience source of truth)</h3>
 * The single terminal {@link Outcome} (success + counts, or which {@link DeferredDegradation} +
 * counts) is exposed via {@link #outcome()} so BOTH trigger surfaces report from one shared source:
 * the standalone-command {@code onComplete} and the agentic {@code SmeltStepFactory}. This task does
 * NOT itself push ordinary task-completion chat or model feedback — it only records the outcome.
 * A bounded furnace-experience degradation is routed immediately because it must not be lost across
 * a durable credit retry. (Pushing an {@code InfoMessage} during the wait would suppress the finish
 * prompt; see plan WS8.)
 */
public final class SmeltDeferredTask extends Task
        implements DescribesProgress, TransientlyResumableTask {

    /** Stateless cooking recipe resolver (mirrors the {@code RecipeAccessImpl} singleton pattern). */
    private static final CookingRecipeAccess COOKING_RECIPE_ACCESS = new CookingRecipeAccessImpl();

    /** Distance within which the bot is considered "at" the furnace for loading/collecting. */
    private static final double AT_FURNACE_RANGE = 4.5;

    // -------------------------------------------------------------------------
    // Internal state machine
    // -------------------------------------------------------------------------

    private enum Phase {
        LOCATE_FURNACE,
        GO_TO_FURNACE,
        LOAD,
        WAIT_FOR_COOK,
        COLLECT,
        DONE,
        DEGRADED
    }

    /** Terminal outcome classes, shared by both reporting surfaces. */
    public enum OutcomeKind {
        /** Output count == expected — full success. */
        CLEAN_SUCCESS,
        /** 0 < collected < expected, fuel ran out mid-batch. */
        PARTIAL_OUT_OF_FUEL,
        /** Nothing cooked: no fuel available to load at all. */
        NO_FUEL,
        /** Collected fewer than expected with no fuel/station explanation (contents changed). */
        TAMPERED,
        /** The furnace block was removed/replaced. */
        FURNACE_GONE,
        /** Soft stall (chunk not ticking) — degraded-success-with-retry. */
        STALLED_RETRYING,
        /** Hard real-time timeout — terminal give-up. */
        STALLED_TIMEOUT,
        /** The input item has no smelt/blast/smoke recipe. */
        NO_RECIPE,
        /** The target furnace already had items in its input/fuel slot — refused to load. */
        FURNACE_IN_USE,
        /** A precondition failed (no input items in inventory, no world, etc.). */
        SETUP_FAILED
    }

    /** Selects the owner of bounded furnace-experience degradation feedback. */
    public enum ExperienceFeedbackDelivery {
        AGGREGATE_IN_OUTCOME,
        DEFER_TO_CONVERSATION
    }

    /**
     * Immutable terminal outcome. Read by the command {@code onComplete} and the agentic step
     * factory via {@link #outcome()} to produce the dual-audience report.
     *
     * @param kind          the terminal classification.
     * @param outputItem    the resolved output item (may be null on NO_RECIPE / SETUP_FAILED).
     * @param collected     how many output items the bot actually collected.
     * @param expected      how many output items a clean run would have produced.
     * @param fuelItem      the fuel item chosen (may be null when none was available).
     * @param fuelNeeded    fuel units needed for the batch (for the NO_FUEL message).
     * @param furnacePos    the furnace position (may be null before LOAD).
     * @param reasonLabel   machine-readable reason token (matches {@link DeferredDegradation#label()}
     *                      where applicable; used for the model-facing note / agentic slot).
     * @param experienceRewardDegradations bounded XP degradation categories, normalized into enum order.
     */
    public record Outcome(
            OutcomeKind kind,
            @Nullable Item outputItem,
            int collected,
            int expected,
            @Nullable Item fuelItem,
            int fuelNeeded,
            @Nullable BlockPos furnacePos,
            String reasonLabel,
            List<CompanionExperienceRewardFeedback> experienceRewardDegradations) {

        public Outcome {
            experienceRewardDegradations = orderedExperienceRewardDegradations(
                    experienceRewardDegradations);
        }

        /** Source-compatible constructor for outcomes that carry no experience degradation. */
        public Outcome(
                OutcomeKind kind,
                @Nullable Item outputItem,
                int collected,
                int expected,
                @Nullable Item fuelItem,
                int fuelNeeded,
                @Nullable BlockPos furnacePos,
                String reasonLabel
        ) {
            this(kind, outputItem, collected, expected, fuelItem, fuelNeeded, furnacePos,
                    reasonLabel, List.of());
        }

        private static List<CompanionExperienceRewardFeedback> orderedExperienceRewardDegradations(
                Iterable<CompanionExperienceRewardFeedback> values) {
            EnumSet<CompanionExperienceRewardFeedback> ordered =
                    EnumSet.noneOf(CompanionExperienceRewardFeedback.class);
            if (values != null) {
                for (CompanionExperienceRewardFeedback value : values) {
                    if (value != null) {
                        ordered.add(value);
                    }
                }
            }
            return List.copyOf(ordered);
        }

        /** True only for {@link OutcomeKind#CLEAN_SUCCESS}. */
        public boolean isCleanSuccess() {
            return kind == OutcomeKind.CLEAN_SUCCESS;
        }

        /** Registry name of the output item (e.g. {@code minecraft:iron_ingot}) or {@code "?"}. */
        public String outputName() {
            return outputItem != null
                    ? BuiltInRegistries.ITEM.getKey(outputItem).toString()
                    : "?";
        }

        /** Registry name of the fuel item or {@code "?"}. */
        public String fuelName() {
            return fuelItem != null
                    ? BuiltInRegistries.ITEM.getKey(fuelItem).toString()
                    : "?";
        }
    }

    public enum DurableCaptureStatus {
        CAPTURED,
        NOT_DURABLE,
        WRITE_PENDING,
        LIVE_STATE_UNAVAILABLE,
        AMBIGUOUS_LIVE_STATE,
        CLAIM_STATE_MISMATCH
    }

    /** Bounded, server-thread capture. Counts come from the live furnace; no receipt is synthesized. */
    public record DurableLiveCapture(
            SmeltDeferredRecoveryAdapter.Checkpoint checkpoint,
            List<DesiredClaim> desiredClaims,
            @Nullable String liveInputItemId,
            int liveInputUnits,
            @Nullable String liveFuelItemId,
            int liveFuelUnits,
            @Nullable String liveOutputItemId,
            int liveOutputUnits
    ) {
        public DurableLiveCapture {
            desiredClaims = List.copyOf(desiredClaims);
            if (liveInputUnits < 0 || liveFuelUnits < 0 || liveOutputUnits < 0) {
                throw new IllegalArgumentException("live furnace counts must be non-negative");
            }
        }
    }

    public record DurableCaptureResult(
            DurableCaptureStatus status,
            @Nullable DurableLiveCapture capture,
            String reasonToken
    ) {}

    public enum DurableReconstructionStatus {
        RECONSTRUCTED,
        INVALID_CHECKPOINT,
        CLAIM_STATE_MISMATCH,
        REPLAY_BOUNDS_MISMATCH
    }

    public record DurableReconstructionResult(
            DurableReconstructionStatus status,
            @Nullable SmeltDeferredTask task,
            String reasonToken
    ) {}

    /** Result of attaching one ticket-persisted PREPARED/APPLIED output credit before restart. */
    public record DurableCreditAttachResult(boolean attached, String reasonToken) {}

    public record DurableDebitAttachResult(boolean attached, String reasonToken) {}

    // -------------------------------------------------------------------------
    // Inputs / wiring
    // -------------------------------------------------------------------------

    private final SmeltDeferredParams params;
    @Nullable
    private final BlockPos resumeFurnacePos; // non-null when resuming a persisted job

    /**
     * Per-run material reservation ledger (WS2). {@code null} for the standalone {@code smelt}
     * command path (no agentic run) — every ledger access guards on null and is then a strict no-op,
     * so the command behaves exactly as before. When present, the input free read and FuelPlanner
     * fuel read subtract reservations, and the actually-loaded input is reserved on commit.
     */
    @Nullable
    private final MaterialReservationService ledger;
    @Nullable
    private final SmeltDeferredRecoveryAdapter.Checkpoint resumeRecoveryCheckpoint;

    /** The input item actually reserved on load, released on terminate (belt-and-suspenders, N1). */
    @Nullable
    private Item reservedInput;
    /** How much of {@link #reservedInput} this task reserved (to release exactly its own grant). */
    private int reservedInputCount = 0;
    @Nullable
    private ClaimBackedReservationService.DebitOperation durableInputDebit;
    @Nullable
    private EffectIntent resumeInputDebitIntent;
    private int durablePlannedLoadCount = 0;
    private int durableInputPlacedCount = 0;
    private boolean durableDebitCompleted = false;
    @Nullable
    private ClaimBackedReservationService.DebitOperation durableFuelDebit;
    @Nullable
    private EffectIntent resumeFuelDebitIntent;
    private int durableFuelPlacedCount = 0;
    private boolean durableFuelDebitCompleted = false;
    @Nullable
    private ClaimBackedReservationService.CreditOperation durableOutputCredit;
    private int durableCreditUnits = 0;
    @Nullable
    private CreditIntent resumeCreditIntent;
    private boolean transientResumePrepared = false;
    private boolean durableCaptureReadyForDetach = false;

    /**
     * How many input items short of {@code params.count} the bot actually loaded — non-zero only when
     * fuel removal (fuel == input) or a reservation lowered the loadable input below the requested
     * count. Carried into the terminal {@link Outcome} so a clamped batch is truthful to both audiences
     * (DESIGN §3) even when the (smaller) batch then cooks cleanly.
     */
    private int loadShortfall = 0;

    private Phase phase = Phase.LOCATE_FURNACE;
    private boolean finished = false;

    // Resolved once during LOCATE_FURNACE.
    private String furnaceDimensionId;
    private BlockPos furnacePos;
    private String furnaceTypeId;
    private CookResolution resolution;
    private RecoveryRecipeEvidence recipeEvidence;
    private CookKind chosenKind;
    private FuelPlan fuelPlan;

    // The active cook process (built at LOAD) and progress tracking.
    private DeferredCookProcess process;
    private FurnaceStateReader reader;
    private int collectedCount = 0;

    /** Closed local carrier; reporting ownership is selected by the task's feedback delivery mode. */
    private final EnumSet<CompanionExperienceRewardFeedback> experienceRewardDegradations =
            EnumSet.noneOf(CompanionExperienceRewardFeedback.class);

    private final ExperienceFeedbackDelivery experienceFeedbackDelivery;

    /** The terminal outcome, set exactly once when the task reaches a terminal phase. */
    @Nullable
    private Outcome outcome;

    /**
     * Constructs the task for a fresh job.
     *
     * @param params the immutable parameter bundle (input item, count, preferred kind, thresholds).
     */
    public SmeltDeferredTask(SmeltDeferredParams params) {
        this(params, null, null, null);
    }

    /**
     * Constructs the task with a reservation ledger but no resume position (the agentic fresh-job
     * path). The standalone {@code smelt} command uses the single-arg constructor (null ledger).
     *
     * @param params the parameter bundle.
     * @param ledger the per-run reservation ledger, or {@code null} outside an agentic run.
     */
    public SmeltDeferredTask(SmeltDeferredParams params, @Nullable MaterialReservationService ledger) {
        this(params, null, ledger, null);
    }

    /**
     * Constructs the task, optionally resuming a persisted job at a known furnace position.
     *
     * @param params           the parameter bundle.
     * @param resumeFurnacePos furnace position read from a persisted {@link DeferredJobRecord};
     *                         when non-null, LOCATE_FURNACE skips the scanner and uses this pos.
     * @param ledger           the per-run reservation ledger, or {@code null} outside an agentic run.
     */
    public SmeltDeferredTask(SmeltDeferredParams params, @Nullable BlockPos resumeFurnacePos,
                              @Nullable MaterialReservationService ledger) {
        this(params, resumeFurnacePos, ledger, null);
    }

    /** Builds the agentic variant; only its factory owns aggregate-in-outcome delivery. */
    public static SmeltDeferredTask forAgentic(
            SmeltDeferredParams params,
            @Nullable MaterialReservationService ledger
    ) {
        return new SmeltDeferredTask(
                params, null, ledger, null, ExperienceFeedbackDelivery.AGGREGATE_IN_OUTCOME);
    }

    private SmeltDeferredTask(
            SmeltDeferredParams params,
            @Nullable BlockPos resumeFurnacePos,
            @Nullable MaterialReservationService ledger,
            @Nullable SmeltDeferredRecoveryAdapter.Checkpoint resumeRecoveryCheckpoint
    ) {
        this(params, resumeFurnacePos, ledger, resumeRecoveryCheckpoint,
                ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION);
    }

    private SmeltDeferredTask(
            SmeltDeferredParams params,
            @Nullable BlockPos resumeFurnacePos,
            @Nullable MaterialReservationService ledger,
            @Nullable SmeltDeferredRecoveryAdapter.Checkpoint resumeRecoveryCheckpoint,
            ExperienceFeedbackDelivery experienceFeedbackDelivery
    ) {
        this.params = params;
        this.resumeFurnacePos = resumeFurnacePos != null ? resumeFurnacePos.immutable() : null;
        this.ledger = ledger;
        this.resumeRecoveryCheckpoint = resumeRecoveryCheckpoint;
        this.experienceFeedbackDelivery = experienceFeedbackDelivery != null
                ? experienceFeedbackDelivery : ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION;
        this.furnaceDimensionId = resumeRecoveryCheckpoint != null
                ? resumeRecoveryCheckpoint.furnace().dimensionId() : null;
    }

    /** Reconstructs the frozen original batch without consulting the furnace scanner. */
    public static DurableReconstructionResult reconstructDurableOriginal(
            SmeltDeferredRecoveryAdapter.Checkpoint checkpoint,
            MaterialReservationService ledger
    ) {
        return reconstructDurable(checkpoint, ledger, null);
    }

    /** Reconstructs only the exact persisted replay remainder; an inconsistent action fails closed. */
    public static DurableReconstructionResult reconstructDurableReplay(
            SmeltDeferredRecoveryAdapter.Checkpoint checkpoint,
            MaterialReservationService ledger,
            RecoveryOverlay.ReplayAction action
    ) {
        if (action == null || !action.operationId().equals(checkpoint.operationId())) {
            return reconstructionRejected(
                    DurableReconstructionStatus.REPLAY_BOUNDS_MISMATCH,
                    "smelt_replay_operation_mismatch");
        }
        return reconstructDurable(checkpoint, ledger, action);
    }

    private static DurableReconstructionResult reconstructDurable(
            SmeltDeferredRecoveryAdapter.Checkpoint checkpoint,
            MaterialReservationService ledger,
            @Nullable RecoveryOverlay.ReplayAction action
    ) {
        if (checkpoint == null || ledger == null
                || ledger.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS
                || ledger.durableOperationId().filter(checkpoint.operationId()::equals).isEmpty()) {
            return reconstructionRejected(
                    DurableReconstructionStatus.INVALID_CHECKPOINT,
                    "smelt_durable_authority_mismatch");
        }
        Item input = itemById(checkpoint.inputItemId());
        Item output = itemById(checkpoint.outputItemId());
        Item fuel = checkpoint.fuelItemId() != null ? itemById(checkpoint.fuelItemId()) : null;
        CookKind kind;
        try {
            kind = CookKind.valueOf(checkpoint.cookKindToken().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalidKind) {
            return reconstructionRejected(
                    DurableReconstructionStatus.INVALID_CHECKPOINT,
                    "smelt_cook_kind_invalid");
        }
        if (input == null || output == null
                || (checkpoint.phase() != SmeltDeferredRecoveryAdapter.DebitCreditPhase.PRE_DEBIT
                && fuel == null)) {
            return reconstructionRejected(
                    DurableReconstructionStatus.INVALID_CHECKPOINT,
                    "smelt_checkpoint_resource_missing");
        }
        if (checkpoint.phase() == SmeltDeferredRecoveryAdapter.DebitCreditPhase.CREDIT_COMMITTED) {
            return reconstructionRejected(
                    DurableReconstructionStatus.INVALID_CHECKPOINT,
                    "smelt_checkpoint_already_complete");
        }

        long boundedUnits = checkpoint.requestedInputUnits();
        if (action != null) {
            if (checkpoint.phase() == SmeltDeferredRecoveryAdapter.DebitCreditPhase.PRE_DEBIT) {
                boundedUnits = Math.min(action.batchCount(), action.outstandingUnits());
                if (boundedUnits < 1L || boundedUnits > checkpoint.requestedInputUnits()) {
                    return reconstructionRejected(
                            DurableReconstructionStatus.REPLAY_BOUNDS_MISMATCH,
                            "smelt_replay_input_bounds_mismatch");
                }
            } else {
                long remainingOutput = checkpoint.expectedOutputUnits()
                        - checkpoint.collectedOutputUnits();
                if (action.batchCount() != checkpoint.loadedInputUnits()
                        || action.outstandingUnits() != remainingOutput) {
                    return reconstructionRejected(
                            DurableReconstructionStatus.REPLAY_BOUNDS_MISMATCH,
                            "smelt_replay_committed_bounds_mismatch");
                }
                boundedUnits = checkpoint.loadedInputUnits();
            }
        }
        if (boundedUnits > Integer.MAX_VALUE) {
            return reconstructionRejected(
                    DurableReconstructionStatus.REPLAY_BOUNDS_MISMATCH,
                    "smelt_replay_units_unrepresentable");
        }

        List<DesiredClaim> claims = ledger.currentDesiredClaims(input);
        if (!claimStateMatches(checkpoint, claims, boundedUnits)) {
            return reconstructionRejected(
                    DurableReconstructionStatus.CLAIM_STATE_MISMATCH,
                    "smelt_claim_state_mismatch");
        }

        SmeltDeferredParams params = new SmeltDeferredParams.Builder(input, (int) boundedUnits)
                .preferredKind(kind)
                .stallPolls(checkpoint.stallPolls())
                .timeoutSeconds(checkpoint.timeoutSeconds())
                .build();
        BlockPos furnace = new BlockPos(
                checkpoint.furnace().x(), checkpoint.furnace().y(), checkpoint.furnace().z());
        return new DurableReconstructionResult(
                DurableReconstructionStatus.RECONSTRUCTED,
                new SmeltDeferredTask(params, furnace, ledger, checkpoint),
                "smelt_reconstructed");
    }

    private static DurableReconstructionResult reconstructionRejected(
            DurableReconstructionStatus status, String reasonToken) {
        return new DurableReconstructionResult(status, null, reasonToken);
    }

    /**
     * Attaches the exact ticket intent that straddled a restart. The task does not touch live state
     * here; server-thread reconciliation happens after Minecraft has installed the controller.
     */
    public DurableDebitAttachResult attachPersistedDurableDebit(EffectIntent persisted) {
        if (persisted == null || resumeRecoveryCheckpoint == null || ledger == null
                || ledger.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS) {
            return new DurableDebitAttachResult(false, "smelt_debit_resume_unavailable");
        }
        CustodyTransferJournal journal = persisted.transferJournal();
        MaterialReservationService.CurrentStep currentStep = ledger.currentDurableStep().orElse(null);
        if (!persisted.operationId().equals(resumeRecoveryCheckpoint.operationId())
                || currentStep == null
                || !persisted.stepId().equals(currentStep.stepId())
                || !persisted.attemptId().equals(currentStep.attemptId())
                || persisted.state() != EffectIntent.State.PREPARED
                || journal.protocol() != CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER
                || journal.destinationSlots().size() != 1
                || persisted.requestedUnits() > Integer.MAX_VALUE) {
            return new DurableDebitAttachResult(false, "smelt_debit_resume_identity_mismatch");
        }
        int slot = journal.destinationSlots().get(0).slot();
        if (slot == FurnaceStateReader.SLOT_INPUT
                && journal.resource().resourceId().equals(resumeRecoveryCheckpoint.inputItemId())
                && resumeInputDebitIntent == null && durableInputDebit == null) {
            resumeInputDebitIntent = persisted;
            return new DurableDebitAttachResult(true, "smelt_input_debit_resume_attached");
        }
        if (slot == FurnaceStateReader.SLOT_FUEL
                && journal.resource().resourceId().equals(resumeRecoveryCheckpoint.fuelItemId())
                && resumeFuelDebitIntent == null && durableFuelDebit == null) {
            resumeFuelDebitIntent = persisted;
            return new DurableDebitAttachResult(true, "smelt_fuel_debit_resume_attached");
        }
        return new DurableDebitAttachResult(false, "smelt_debit_resume_slot_mismatch");
    }

    /** Attaches the exact ticket credit intent that straddled a restart. */
    public DurableCreditAttachResult attachPersistedDurableCredit(CreditIntent persisted) {
        if (persisted == null || resumeRecoveryCheckpoint == null || ledger == null
                || ledger.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS) {
            return new DurableCreditAttachResult(false, "smelt_credit_resume_unavailable");
        }
        SmeltDeferredRecoveryAdapter.Checkpoint checkpoint = resumeRecoveryCheckpoint;
        long remaining = checkpoint.expectedOutputUnits() - checkpoint.collectedOutputUnits();
        boolean identityMatches = persisted.operationId().equals(checkpoint.operationId())
                && persisted.stepId().equals(ledger.currentDurableStep()
                        .map(MaterialReservationService.CurrentStep::stepId).orElse(""))
                && persisted.attemptId().equals(ledger.currentDurableStep()
                        .map(MaterialReservationService.CurrentStep::attemptId).orElse(null))
                && persisted.state() != CreditIntent.State.RECONCILED
                && persisted.resource().registryId().equals("minecraft:item")
                && persisted.resource().resourceId().equals(checkpoint.outputItemId())
                && persisted.sourceDimensionId().equals(checkpoint.furnace().dimensionId())
                && persisted.sourceBlockPosition() == new BlockPos(
                        checkpoint.furnace().x(), checkpoint.furnace().y(), checkpoint.furnace().z()).asLong()
                && persisted.sourceFurnaceCustody().equals(sourceFurnaceCustody(persisted.sourceBlockPosition()))
                && persisted.units() > 0L && persisted.units() <= remaining
                && persisted.units() <= Integer.MAX_VALUE
                && persisted.preCreditOutputCount() >= persisted.units();
        if (!identityMatches) {
            return new DurableCreditAttachResult(false, "smelt_credit_resume_identity_mismatch");
        }
        if (resumeCreditIntent != null || durableOutputCredit != null) {
            return new DurableCreditAttachResult(false, "smelt_credit_resume_already_attached");
        }
        resumeCreditIntent = persisted;
        durableCreditUnits = Math.toIntExact(persisted.units());
        return new DurableCreditAttachResult(true, "smelt_credit_resume_attached");
    }

    @Nullable
    private static Item itemById(String idText) {
        ResourceLocation id = ResourceLocation.tryParse(idText);
        return id != null ? BuiltInRegistries.ITEM.getOptional(id).orElse(null) : null;
    }

    private static CustodyIdentity sourceFurnaceCustody(long packedPosition) {
        return new CustodyIdentity(
                "playerengine:furnace_slot",
                CustodyContract.Scope.VANILLA_CONTAINER,
                "furnace_" + Long.toUnsignedString(packedPosition, 16));
    }

    private static boolean claimStateMatches(
            SmeltDeferredRecoveryAdapter.Checkpoint checkpoint,
            List<DesiredClaim> claims,
            long boundedUnits
    ) {
        if (claims.size() != 1) return false;
        DesiredClaim claim = claims.get(0);
        if (claim.mode() != DesiredClaim.Mode.CONSUME
                || claim.lifecycle() == DesiredClaim.DurableLifecycle.RELEASED
                || claim.lifecycle() == DesiredClaim.DurableLifecycle.PLANNED) {
            return false;
        }
        if (checkpoint.phase() == SmeltDeferredRecoveryAdapter.DebitCreditPhase.PRE_DEBIT) {
            return (claim.reconciledUnits() == 0L && claim.outstandingUnits() >= boundedUnits)
                    || (checkpoint.loadedInputUnits() > 0
                    && claim.reconciledUnits() >= checkpoint.loadedInputUnits());
        }
        return checkpoint.loadedInputUnits() > 0
                && claim.reconciledUnits() >= checkpoint.loadedInputUnits();
    }

    /** The terminal outcome, or {@code null} while the task is still running. */
    @Nullable
    public Outcome outcome() {
        return outcome;
    }

    /** Delivery ownership is transient; durable reconstruction intentionally defaults to DEFER. */
    public ExperienceFeedbackDelivery experienceFeedbackDelivery() {
        return experienceFeedbackDelivery;
    }

    /**
     * How many input items short of the requested {@code count} the bot actually loaded into the
     * furnace (≥ 0). Non-zero only when fuel removal (fuel == input) or a reservation lowered the
     * loadable input below the request — a truthful clamp that the trigger surfaces (DESIGN §3) read
     * alongside {@link #outcome()}. Zero on a full load or before LOAD runs.
     */
    public int loadShortfall() {
        return loadShortfall;
    }

    /** Exact recipe/station checkpoint; absent when identity is unsupported or ambiguous. */
    public Optional<SmeltDeferredRecoveryAdapter.Checkpoint> durableRecoveryCheckpoint(
            UUID operationId, long hardDeadlineEpochMs, long remainingActiveTickBudget) {
        ServerLevel world = this.controller != null ? this.controller.getWorld() : null;
        if (world == null || furnaceDimensionId == null
                || !furnaceDimensionId.equals(world.dimension().location().toString())
                || furnacePos == null || furnaceTypeId == null
                || resolution == null || recipeEvidence == null) {
            return Optional.empty();
        }
        String dimension = furnaceDimensionId;
        int loaded = process != null ? process.inputCount()
                : durableInputPlacedCount > 0 ? durableInputPlacedCount
                : resumeInputDebitIntent != null ? Math.toIntExact(resumeInputDebitIntent.requestedUnits())
                : durablePlannedLoadCount;
        int expected = process != null ? process.expectedOutputCount() : 0;
        Item fuel = process != null ? process.fuelItem()
                : (fuelPlan != null ? fuelPlan.fuelItem() : null);
        int fuelUnits = process != null ? process.fuelCount()
                : (fuelPlan != null ? fuelPlan.fuelCount() : 0);
        long startGameTime = process != null ? process.startGameTime() : 0L;
        boolean debitTransferPending = (durableInputDebit != null && !durableDebitCompleted)
                || (durableFuelDebit != null && !durableFuelDebitCompleted)
                || resumeInputDebitIntent != null || resumeFuelDebitIntent != null;
        SmeltDeferredRecoveryAdapter.DebitCreditPhase durablePhase = process == null
                ? (debitTransferPending
                ? SmeltDeferredRecoveryAdapter.DebitCreditPhase.PRE_DEBIT
                : durableInputPlacedCount > 0
                        ? SmeltDeferredRecoveryAdapter.DebitCreditPhase.DEBIT_COMMITTED
                        : SmeltDeferredRecoveryAdapter.DebitCreditPhase.PRE_DEBIT)
                : switch (phase) {
                    case WAIT_FOR_COOK -> SmeltDeferredRecoveryAdapter.DebitCreditPhase.DEBIT_COMMITTED;
                    case COLLECT, DEGRADED -> SmeltDeferredRecoveryAdapter.DebitCreditPhase.CREDIT_PENDING;
                    case DONE -> SmeltDeferredRecoveryAdapter.DebitCreditPhase.CREDIT_COMMITTED;
                    default -> SmeltDeferredRecoveryAdapter.DebitCreditPhase.DEBIT_COMMITTED;
                };
        return Optional.of(new SmeltDeferredRecoveryAdapter.Checkpoint(
                SmeltDeferredRecoveryAdapter.CHECKPOINT_VERSION,
                operationId,
                new TypedValue.CoordinateValue(
                        dimension, furnacePos.getX(), furnacePos.getY(), furnacePos.getZ()),
                furnaceTypeId,
                recipeEvidence,
                itemId(params.inputItem),
                itemId(resolution.output().getItem()),
                fuel != null ? itemId(fuel) : null,
                chosenKind.name().toLowerCase(Locale.ROOT),
                resolution.cookTicks(),
                params.count,
                loaded,
                expected,
                collectedCount,
                fuelUnits,
                startGameTime,
                params.stallPolls,
                params.timeoutSeconds,
                durablePhase,
                hardDeadlineEpochMs,
                remainingActiveTickBudget));
    }

    /**
     * Captures only a quiescent durable point and cross-checks every furnace slot plus the live
     * claim revision. Pending debit writes are reported as pending; this method never waits.
     */
    public DurableCaptureResult captureDurableRecovery(
            UUID operationId, long hardDeadlineEpochMs, long remainingActiveTickBudget) {
        if (ledger == null || ledger.mode() != MaterialReservationService.Mode.DURABLE_CLAIMS
                || ledger.durableOperationId().filter(operationId::equals).isEmpty()) {
            return new DurableCaptureResult(
                    DurableCaptureStatus.NOT_DURABLE, null, "smelt_durable_authority_mismatch");
        }
        ServerLevel world = this.controller != null ? this.controller.getWorld() : null;
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> captureAccess =
                world == null ? null : frozenFurnaceAccess(world);
        if (captureAccess == null || !captureAccess.available()) {
            return new DurableCaptureResult(
                    DurableCaptureStatus.LIVE_STATE_UNAVAILABLE, null, "smelt_live_furnace_unavailable");
        }
        AbstractFurnaceBlockEntity furnace = captureAccess.destination();
        Optional<SmeltDeferredRecoveryAdapter.Checkpoint> captured = durableRecoveryCheckpoint(
                operationId, hardDeadlineEpochMs, remainingActiveTickBudget);
        if (captured.isEmpty()) {
            return new DurableCaptureResult(
                    DurableCaptureStatus.LIVE_STATE_UNAVAILABLE, null, "smelt_checkpoint_unavailable");
        }
        SmeltDeferredRecoveryAdapter.Checkpoint checkpoint = captured.get();
        String liveFurnaceType = BuiltInRegistries.BLOCK.getKey(
                world.getBlockState(furnacePos).getBlock()).toString();
        if (!checkpoint.furnaceTypeId().equals(liveFurnaceType)) {
            return new DurableCaptureResult(
                    DurableCaptureStatus.AMBIGUOUS_LIVE_STATE, null, "smelt_furnace_identity_drift");
        }

        ItemStack liveInput = furnace.getItem(FurnaceStateReader.SLOT_INPUT);
        ItemStack liveFuel = furnace.getItem(FurnaceStateReader.SLOT_FUEL);
        ItemStack liveOutput = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        Item expectedFuel = checkpoint.fuelItemId() != null ? itemById(checkpoint.fuelItemId()) : null;
        Item expectedOutput = itemById(checkpoint.outputItemId());
        boolean identityDrift = (!liveInput.isEmpty() && !liveInput.is(params.inputItem))
                || (!liveFuel.isEmpty() && (expectedFuel == null || !liveFuel.is(expectedFuel)))
                || (!liveOutput.isEmpty() && (expectedOutput == null || !liveOutput.is(expectedOutput)));
        boolean countDrift = liveInput.getCount() > checkpoint.loadedInputUnits()
                || liveFuel.getCount() > checkpoint.fuelUnits()
                || (long) liveOutput.getCount() + checkpoint.collectedOutputUnits()
                > checkpoint.expectedOutputUnits();
        if (identityDrift || countDrift) {
            return new DurableCaptureResult(
                    DurableCaptureStatus.AMBIGUOUS_LIVE_STATE, null, "smelt_furnace_receipt_ambiguous");
        }

        List<DesiredClaim> claims = ledger.currentDesiredClaims(params.inputItem);
        if (!claimStateMatches(checkpoint, claims, params.count)) {
            return new DurableCaptureResult(
                    DurableCaptureStatus.CLAIM_STATE_MISMATCH, null, "smelt_claim_state_mismatch");
        }
        DurableLiveCapture capture = new DurableLiveCapture(
                checkpoint,
                claims,
                liveInput.isEmpty() ? null : itemId(liveInput.getItem()),
                liveInput.getCount(),
                liveFuel.isEmpty() ? null : itemId(liveFuel.getItem()),
                liveFuel.getCount(),
                liveOutput.isEmpty() ? null : itemId(liveOutput.getItem()),
                liveOutput.getCount());
        durableCaptureReadyForDetach = true;
        return new DurableCaptureResult(
                DurableCaptureStatus.CAPTURED, capture, "smelt_checkpoint_captured");
    }

    @Override
    public boolean isFinished() {
        return finished;
    }

    @Override
    public String describeProgress() {
        String fp = furnacePos != null ? furnacePos.toShortString() : "none";
        return String.format(Locale.ROOT,
                "phase=%s furnace=%s collected=%d expected=%d%s",
                phase.name().toLowerCase(Locale.ROOT),
                fp,
                collectedCount,
                resolution != null ? params.count : 0,
                outcome != null ? " outcome=" + outcome.kind().name().toLowerCase(Locale.ROOT) : "");
    }

    // -------------------------------------------------------------------------
    // Task lifecycle
    // -------------------------------------------------------------------------

    @Override
    protected void onStart() {
        this.reader = new FurnaceStateReader(this.controller);
        this.transientResumePrepared = false;
        this.durableCaptureReadyForDetach = false;
        setDebugState("Preparing deferred smelt");
    }

    @Override
    protected Task onTick() {
        if (finished) {
            return null;
        }
        return switch (phase) {
            case LOCATE_FURNACE -> tickLocate();
            case GO_TO_FURNACE -> tickGoToFurnace();
            case LOAD -> tickLoad();
            case WAIT_FOR_COOK -> tickWait();
            case COLLECT -> tickCollect();
            case DONE, DEGRADED -> null;
        };
    }

    @Override
    protected void onStop(Task interruptTask) {
        // The task records its outcome into the job store + the Outcome field; furnace contents
        // legitimately stay loaded. But if the task is interrupted after LOAD without reaching a
        // terminal (which would have released via terminate), release the input reservation here so a
        // forced stop never leaks a reservation into the rest of the run (WS5 clear() is the backstop).
        releaseInputReservation();
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        Objects.requireNonNull(cause, "cause");
        if (finished) {
            return false;
        }
        transientResumePrepared = true;
        durableCaptureReadyForDetach = false;
        quiesceForSuspension();
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        transientResumePrepared = false;
        quiesceForSuspension();
        if (durableCaptureReadyForDetach) {
            // The replacement task owns the durably acknowledged checkpoint. The detached object
            // must not release claims, rewrite the job, or synthesize a second terminal outcome.
            durableCaptureReadyForDetach = false;
            return;
        }
        if (!finished) {
            terminate(new Outcome(
                    OutcomeKind.SETUP_FAILED,
                    resolution != null ? resolution.output().getItem() : null,
                    collectedCount,
                    process != null ? process.expectedOutputCount() : params.count,
                    fuelPlan != null ? fuelPlan.fuelItem() : null,
                    0,
                    furnacePos,
                    "smelt_resume_abandoned"));
        }
    }

    @Override
    public void afterChildrenStopped() {
        quiesceForSuspension();
    }

    private void quiesceForSuspension() {
        if (controller == null) return;
        controller.getInputControls().release(
                com.player2.playerengine.automaton.api.utils.input.Input.CLICK_LEFT);
        controller.getInputControls().release(
                com.player2.playerengine.automaton.api.utils.input.Input.CLICK_RIGHT);
        controller.getBaritone().getPathingBehavior().forceCancel();
        if (controller.getBaritone().getCustomGoalProcess().isActive()) {
            controller.getBaritone().getCustomGoalProcess().onLostControl();
        }
    }

    @Override
    protected boolean isEqual(Task other) {
        if (!(other instanceof SmeltDeferredTask t)) return false;
        return t.params.inputItem == this.params.inputItem
                && t.params.count == this.params.count;
    }

    @Override
    protected String toDebugString() {
        return "Deferred smelt " + params.count + " x "
                + BuiltInRegistries.ITEM.getKey(params.inputItem);
    }

    // -------------------------------------------------------------------------
    // Phase: LOCATE_FURNACE
    // -------------------------------------------------------------------------

    private Task tickLocate() {
        ServerLevel world = this.controller.getWorld();
        if (world == null) {
            return terminate(new Outcome(OutcomeKind.SETUP_FAILED, null, 0, params.count,
                    null, 0, null, "no_world"));
        }

        // Resolve the recipe first (independent of the furnace). On no recipe, fail gracefully.
        RecipeManager mgr = world.getRecipeManager();
        RegistryAccess registries = world.registryAccess();
        Optional<CookResolution> resolved = (params.preferredKind != null)
                ? COOKING_RECIPE_ACCESS.resolve(mgr, params.inputItem, params.preferredKind, registries)
                : COOKING_RECIPE_ACCESS.resolveAny(mgr, params.inputItem, registries);
        if (resolved.isEmpty()) {
            return terminate(new Outcome(OutcomeKind.NO_RECIPE, null, 0, params.count,
                    null, 0, null, "no_recipe"));
        }
        this.resolution = resolved.get();
        this.chosenKind = resolution.kind();
        List<RecoveryRecipeEvidence> durableRecipes = COOKING_RECIPE_ACCESS.recoveryEvidenceForInput(
                mgr, params.inputItem, chosenKind, registries,
                RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE);
        this.recipeEvidence = durableRecipes.size() == 1 ? durableRecipes.get(0) : null;

        // Furnace position: persisted pos on resume (authoritative), else a near-scan locate.
        if (resumeFurnacePos != null) {
            this.furnacePos = resumeFurnacePos;
        } else {
            Optional<BlockPos> nearest = this.controller.getBlockScanner()
                    .getNearestBlock(Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER);
            if (nearest.isEmpty()) {
                return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                        0, params.count, null, 0, null, "no_furnace_in_range"));
            }
            this.furnacePos = nearest.get().immutable();
        }
        String liveDimensionId = world.dimension().location().toString();
        if (furnaceDimensionId == null) {
            furnaceDimensionId = liveDimensionId;
        }
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> locateAccess =
                frozenFurnaceAccess(world);
        if (locateAccess == null
                || locateAccess.status() == FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION
                || locateAccess.status() == FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }
        if (!locateAccess.available()) {
            return terminate(new Outcome(OutcomeKind.FURNACE_GONE, resolution.output().getItem(),
                    0, params.count, null, 0, furnacePos, DeferredDegradation.STATION_GONE.label()));
        }
        var furnaceType = BuiltInRegistries.BLOCK.getKey(
                world.getBlockState(furnacePos).getBlock());
        this.furnaceTypeId = furnaceType != null ? furnaceType.toString() : null;

        if (resumeRecoveryCheckpoint != null) {
            Task resumed = initializeFrozenDurableResume(world, durableRecipes);
            if (finished || phase == Phase.WAIT_FOR_COOK || phase == Phase.COLLECT) {
                return resumed;
            }
        }

        setDebugState("Located furnace at " + furnacePos.toShortString());
        phase = Phase.GO_TO_FURNACE;
        return tickGoToFurnace();
    }

    private Task initializeFrozenDurableResume(
            ServerLevel world, List<RecoveryRecipeEvidence> liveRecipes) {
        SmeltDeferredRecoveryAdapter.Checkpoint checkpoint = resumeRecoveryCheckpoint;
        String dimension = world.dimension().location().toString();
        boolean frozenIdentityMatches = checkpoint.furnace().dimensionId().equals(dimension)
                && checkpoint.furnaceTypeId().equals(furnaceTypeId)
                && checkpoint.inputItemId().equals(itemId(params.inputItem))
                && checkpoint.outputItemId().equals(itemId(resolution.output().getItem()))
                && checkpoint.cookKindToken().equals(chosenKind.name().toLowerCase(Locale.ROOT))
                && checkpoint.cookTicksPerItem() == resolution.cookTicks()
                && liveRecipes.size() == 1
                && checkpoint.recipeEvidence().matchesReenumeratedLiveEvidence(liveRecipes.get(0));
        if (!frozenIdentityMatches) {
            return terminate(new Outcome(
                    OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                    checkpoint.collectedOutputUnits(), checkpoint.expectedOutputUnits(),
                    null, 0, furnacePos, "smelt_frozen_identity_drift"));
        }
        this.recipeEvidence = liveRecipes.get(0);
        if (!claimStateMatches(
                checkpoint, ledger.currentDesiredClaims(params.inputItem), params.count)) {
            return terminate(new Outcome(
                    OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                    checkpoint.collectedOutputUnits(), checkpoint.expectedOutputUnits(),
                    null, 0, furnacePos, "smelt_claim_state_mismatch"));
        }
        if (checkpoint.phase() == SmeltDeferredRecoveryAdapter.DebitCreditPhase.PRE_DEBIT) {
            this.durablePlannedLoadCount = checkpoint.loadedInputUnits();
            Item resumedFuel = itemById(checkpoint.fuelItemId());
            if (resumedFuel != null && checkpoint.fuelUnits() > 0) {
                this.fuelPlan = new FuelPlan(
                        resumedFuel, checkpoint.fuelUnits(),
                        Math.max(1, checkpoint.loadedInputUnits()) * checkpoint.cookTicksPerItem());
            }
            if (resumeFuelDebitIntent != null && checkpoint.loadedInputUnits() > 0) {
                this.durableInputPlacedCount = checkpoint.loadedInputUnits();
                this.durableDebitCompleted = true;
            }
            return null;
        }
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> resumeAccess =
                frozenFurnaceAccess(world);
        if (checkpoint.startGameTime() <= 0L || resumeAccess == null
                || !resumeAccess.available()) {
            return terminate(new Outcome(
                    OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                    checkpoint.collectedOutputUnits(), checkpoint.expectedOutputUnits(),
                    null, 0, furnacePos, "smelt_frozen_furnace_unavailable"));
        }
        AbstractFurnaceBlockEntity furnace = resumeAccess.destination();
        Item fuel = itemById(checkpoint.fuelItemId());
        ItemStack liveInput = furnace.getItem(FurnaceStateReader.SLOT_INPUT);
        ItemStack liveFuel = furnace.getItem(FurnaceStateReader.SLOT_FUEL);
        ItemStack liveOutput = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        boolean ambiguous = fuel == null
                || (!liveInput.isEmpty() && !liveInput.is(params.inputItem))
                || liveInput.getCount() > checkpoint.loadedInputUnits()
                || (!liveFuel.isEmpty() && !liveFuel.is(fuel))
                || liveFuel.getCount() > checkpoint.fuelUnits()
                || (!liveOutput.isEmpty() && !liveOutput.is(resolution.output().getItem()))
                || (long) liveOutput.getCount() + checkpoint.collectedOutputUnits()
                > checkpoint.expectedOutputUnits();
        if (ambiguous) {
            return terminate(new Outcome(
                    OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                    checkpoint.collectedOutputUnits(), checkpoint.expectedOutputUnits(),
                    fuel, 0, furnacePos, "smelt_furnace_receipt_ambiguous"));
        }

        this.fuelPlan = new FuelPlan(
                fuel, checkpoint.fuelUnits(),
                checkpoint.loadedInputUnits() * checkpoint.cookTicksPerItem());
        this.process = new DeferredCookProcess(
                furnaceDimensionId, furnacePos, chosenKind, params.inputItem, checkpoint.loadedInputUnits(),
                resolution.output().getItem(), checkpoint.expectedOutputUnits(),
                checkpoint.cookTicksPerItem(), fuel, checkpoint.fuelUnits(),
                checkpoint.startGameTime(), checkpoint.stallPolls(), checkpoint.timeoutSeconds(),
                this.controller);
        this.collectedCount = checkpoint.collectedOutputUnits();
        this.durablePlannedLoadCount = checkpoint.loadedInputUnits();
        this.durableInputPlacedCount = checkpoint.loadedInputUnits();
        this.durableDebitCompleted = true;
        this.loadShortfall = Math.max(0, params.count - checkpoint.loadedInputUnits());
        this.phase = checkpoint.phase() == SmeltDeferredRecoveryAdapter.DebitCreditPhase.CREDIT_PENDING
                ? Phase.COLLECT : Phase.WAIT_FOR_COOK;
        return phase == Phase.COLLECT ? tickCollect() : tickWait();
    }

    // -------------------------------------------------------------------------
    // Phase: GO_TO_FURNACE
    // -------------------------------------------------------------------------

    private Task tickGoToFurnace() {
        if (!isAtFurnace()) {
            setDebugState("Going to furnace " + furnacePos.toShortString());
            return new GetCloseToBlockTask(furnacePos);
        }
        // Validate the BE still exists before loading.
        FurnaceState s = reader.read(furnaceDimensionId, furnacePos);
        if (s.waitingContext()) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }
        if (!s.present()) {
            return terminate(new Outcome(OutcomeKind.FURNACE_GONE, resolution.output().getItem(),
                    0, params.count, null, 0, furnacePos, DeferredDegradation.STATION_GONE.label()));
        }
        phase = Phase.LOAD;
        return tickLoad();
    }

    // -------------------------------------------------------------------------
    // Phase: LOAD (write input + fuel; persist job record)
    // -------------------------------------------------------------------------

    private Task tickLoad() {
        if (this.ledger != null
                && this.ledger.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS) {
            return tickDurableLoad();
        }
        return tickLegacyLoad();
    }

    /** Original aggregate-ledger load path; durable operations never enter this method. */
    private Task tickLegacyLoad() {
        ServerLevel world = this.controller.getWorld();
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> access =
                world == null ? null : frozenFurnaceAccess(world);
        if (access == null
                || access.status() == FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION
                || access.status() == FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }
        if (!access.available()) {
            return terminate(new Outcome(OutcomeKind.FURNACE_GONE, resolution.output().getItem(),
                    0, params.count, null, 0, furnacePos, DeferredDegradation.STATION_GONE.label()));
        }
        AbstractFurnaceBlockEntity furnace = access.destination();

        Item input = params.inputItem;
        int cookTicks = resolution.cookTicks();

        // Confirm the bot actually holds the input items to load. Input uses the BROAD free read
        // (getItemCount includes container/chest stock) minus any reservation — scope-consistent with
        // the existing broad read. Do NOT "harmonize" this with the fuel freeInventoryOnly read below:
        // the two reads have deliberately different scopes (B3).
        int heldInput = this.ledger != null
                ? this.ledger.free(this.controller, input)
                : this.controller.getItemStorage().getItemCount(input);
        int loadCount = Math.min(params.count, heldInput);
        if (loadCount < 1) {
            return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                    0, params.count, null, 0, furnacePos, "no_input_items"));
        }

        // Plan fuel from inventory (registry burn-times, charcoal>coal>planks/logs, lava excluded).
        // The ledger makes FuelPlanner skip any reserved item as fuel and reserve the chosen fuel.
        Optional<FuelPlan> planned =
                new FuelPlanner().plan(loadCount, cookTicks, this.controller, this.ledger);
        if (planned.isEmpty()) {
            // Nothing cooked — no fuel available/collectable.
            int fuelNeededHint = estimateFuelHint(loadCount, cookTicks);
            return terminate(new Outcome(OutcomeKind.NO_FUEL, resolution.output().getItem(),
                    0, params.count, null, fuelNeededHint, furnacePos, DeferredDegradation.OUT_OF_FUEL.label()));
        }
        this.fuelPlan = planned.get();

        // Refuse to load a furnace whose input or fuel slot is already occupied (leftover batch, a
        // player loaded it, etc.). Writing was previously guarded with isEmpty() checks that SILENTLY
        // skipped the consumption while the process still expected a full output — parking forever on
        // items that never arrive. Reject truthfully up front so both audiences hear "furnace_in_use"
        // (plan Decision 6 / DESIGN.md §3) rather than a silent indefinite park. (The result slot may
        // legitimately hold prior output; only input/fuel occupancy blocks a fresh load.)
        if (!furnace.getItem(FurnaceStateReader.SLOT_INPUT).isEmpty()
                || !furnace.getItem(FurnaceStateReader.SLOT_FUEL).isEmpty()) {
            return terminate(new Outcome(OutcomeKind.FURNACE_IN_USE, resolution.output().getItem(),
                    0, params.count, fuelPlan.fuelItem(), 0, furnacePos, "furnace_in_use"));
        }

        LivingEntityInventory inv =
                ((IInventoryProvider) this.controller.getEntity()).getLivingInventory();

        // Write fuel into slot 1 (now confirmed empty above).
        int fuelSlotIdx = inv.getSlotWithStack(new ItemStack(fuelPlan.fuelItem()));
        if (fuelSlotIdx != -1) {
            furnace.setItem(FurnaceStateReader.SLOT_FUEL, inv.removeItem(fuelSlotIdx, fuelPlan.fuelCount()));
            furnace.setChanged();
        }

        // Write input into slot 0 (now confirmed empty above). Capture the ACTUAL stack moved: when
        // the fuel item == the input item, the fuel removal above already drained part of the same
        // inventory pool, so this removeItem may return FEWER than loadCount. expectedOutput, the cook
        // ETA, and the persisted record must all be driven by this actual count — not the stale
        // pre-fuel loadCount, which would over-promise output (Fix A, ledger-independent).
        int actualLoadCount = 0;
        int inputSlotIdx = inv.getSlotWithStack(new ItemStack(input));
        if (inputSlotIdx != -1) {
            ItemStack removedInputStack = inv.removeItem(inputSlotIdx, loadCount);
            actualLoadCount = removedInputStack.getCount();
            furnace.setItem(FurnaceStateReader.SLOT_INPUT, removedInputStack);
            furnace.setChanged();
        }
        if (actualLoadCount < 1) {
            // The pool was fully consumed by the fuel removal (fuel == input) or vanished — nothing
            // to cook. Surface truthfully to both audiences rather than parking on a phantom batch.
            return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                    0, params.count, fuelPlan.fuelItem(), 0, furnacePos, "no_input_after_fuel"));
        }

        // Reserve the input actually loaded so a later same-tick consult cannot draw it (N1:
        // belt-and-suspenders — free()'s reconcile-to-live-held already hides the removed stack; the
        // cross-step protection is the plan-time pre-seed in WS5). Released on terminate.
        if (this.ledger != null) {
            this.reservedInput = input;
            this.reservedInputCount = this.ledger.reserve(this.controller, input, actualLoadCount);
        }

        long startGameTime = world.getGameTime();
        int expectedOutput = actualLoadCount * resolution.output().getCount();
        Item outputItem = resolution.output().getItem();

        this.process = new DeferredCookProcess(
                furnaceDimensionId, furnacePos, chosenKind, input, actualLoadCount, outputItem, expectedOutput,
                cookTicks, fuelPlan.fuelItem(), fuelPlan.fuelCount(), startGameTime,
                params.stallPolls, params.timeoutSeconds, this.controller);

        // Persist the job record so resume never depends on the scanner.
        persistJobRecord(world, startGameTime, expectedOutput, outputItem, input, actualLoadCount);

        // Truthfulness (DESIGN §3): record the input shortfall so the terminal Outcome can carry it
        // (fuel removal ate into the same pool, OR a reservation lowered free below params.count). This
        // keeps the task an outcome-only recorder — the agentic wrapper turns loadShortfall into the
        // dual-audience report; the standalone command surfaces collected-vs-requested.
        this.loadShortfall = params.count - actualLoadCount;

        setDebugState("Loaded furnace; waiting for cook");
        phase = Phase.WAIT_FOR_COOK;
        return null; // park — do NOT push any InfoMessage here
    }

    /**
     * Claim-backed load path. Persistence is polled across ticks; the mutation port removes input
     * exactly once after PREPARED is durable, and this method places only the confirmed quantity.
     */
    private Task tickDurableLoad() {
        ServerLevel world = this.controller.getWorld();
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> loadAccess =
                world == null ? null : frozenFurnaceAccess(world);
        if (loadAccess == null
                || loadAccess.status() == FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION
                || loadAccess.status() == FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }
        if (!loadAccess.available()) {
            return terminate(new Outcome(OutcomeKind.FURNACE_GONE, resolution.output().getItem(),
                    durableInputPlacedCount, params.count, null, 0, furnacePos,
                    DeferredDegradation.STATION_GONE.label()));
        }
        AbstractFurnaceBlockEntity furnace = loadAccess.destination();

        Item input = params.inputItem;
        int cookTicks = resolution.cookTicks();
        if (durablePlannedLoadCount < 1) {
            int loadCount;
            if (resumeInputDebitIntent != null) {
                loadCount = Math.toIntExact(resumeInputDebitIntent.requestedUnits());
            } else {
                MaterialReservationService.ReadResult inputRead = this.ledger.read(
                        this.controller, input, MaterialReservationService.ReadScope.BROAD);
                if (inputRead.status() == MaterialReservationService.ReadStatus.DURABLE_PENDING) {
                    setDebugState("Waiting for durable input recount");
                    return null;
                }
                if (inputRead.status() != MaterialReservationService.ReadStatus.DURABLE_AVAILABLE) {
                    return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                            0, params.count, null, 0, furnacePos, inputRead.reasonToken()));
                }
                loadCount = Math.min(params.count, inputRead.freeUnits());
            }
            if (loadCount < 1) {
                return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                        0, params.count, null, 0, furnacePos, "no_input_items"));
            }
            this.durablePlannedLoadCount = loadCount;
        }
        if (this.fuelPlan == null) {
            Optional<FuelPlan> planned = new FuelPlanner().plan(
                    durablePlannedLoadCount, cookTicks, this.controller, this.ledger, params.inputItem);
            if (planned.isEmpty()) {
                int fuelNeededHint = estimateFuelHint(durablePlannedLoadCount, cookTicks);
                return terminate(new Outcome(OutcomeKind.NO_FUEL, resolution.output().getItem(),
                        0, params.count, null, fuelNeededHint, furnacePos,
                        DeferredDegradation.OUT_OF_FUEL.label()));
            }
            this.fuelPlan = planned.get();
        }
        if (resumeInputDebitIntent == null && resumeFuelDebitIntent == null
                && durableFuelDebit == null && durableInputDebit == null
                && durableFuelPlacedCount == 0 && durableInputPlacedCount == 0
                && (!furnace.getItem(FurnaceStateReader.SLOT_INPUT).isEmpty()
                || !furnace.getItem(FurnaceStateReader.SLOT_FUEL).isEmpty())) {
            return terminate(new Outcome(OutcomeKind.FURNACE_IN_USE, resolution.output().getItem(),
                    0, params.count, fuelPlan.fuelItem(), 0, furnacePos, "furnace_in_use"));
        }

        // Fuel is transferred first. With no operation input present it cannot cook, and the later
        // input transfer keeps the output lock through its APPLIED/claim acknowledgement.
        if (!durableFuelDebitCompleted) {
            if (durableFuelDebit == null) {
                if (resumeFuelDebitIntent == null
                        && !furnace.getItem(FurnaceStateReader.SLOT_FUEL).isEmpty()) {
                    return terminate(new Outcome(OutcomeKind.FURNACE_IN_USE, resolution.output().getItem(),
                            durableInputPlacedCount, params.count, fuelPlan.fuelItem(), 0, furnacePos,
                            "furnace_fuel_changed_during_debit"));
                }
                MinecraftInventoryToFurnaceMutationPort fuelPort =
                        new MinecraftInventoryToFurnaceMutationPort(
                                this.controller, furnaceDimensionId, furnacePos,
                                FurnaceStateReader.SLOT_FUEL);
                MaterialReservationService.DebitStartResult fuelStart = resumeFuelDebitIntent == null
                        ? this.ledger.beginCurrentDebit(
                        fuelPlan.fuelItem(), fuelPlan.fuelCount(), fuelPort)
                        : this.ledger.resumeCurrentDebit(resumeFuelDebitIntent, fuelPort);
                if (fuelStart.status() != MaterialReservationService.DebitStartStatus.STARTED) {
                    return terminate(new Outcome(OutcomeKind.NO_FUEL, resolution.output().getItem(),
                            durableInputPlacedCount, params.count, fuelPlan.fuelItem(),
                            fuelPlan.fuelCount(), furnacePos, fuelStart.reasonToken()));
                }
                durableFuelDebit = fuelStart.operation();
                resumeFuelDebitIntent = null;
            }
            ClaimBackedReservationService.DebitPoll fuelPoll = durableFuelDebit.poll();
            long confirmedFuel = durableFuelDebit.confirmedAppliedUnits();
            if (confirmedFuel > 0L && durableFuelPlacedCount == 0) {
                ItemStack placedFuel = furnace.getItem(FurnaceStateReader.SLOT_FUEL);
                if (confirmedFuel > Integer.MAX_VALUE || !placedFuel.is(fuelPlan.fuelItem())
                        || placedFuel.getCount() != confirmedFuel) {
                    return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                            durableInputPlacedCount, params.count, fuelPlan.fuelItem(), 0, furnacePos,
                            "durable_fuel_placement_ambiguous"));
                }
                durableFuelPlacedCount = (int) confirmedFuel;
            }
            if (fuelPoll.status() == ClaimBackedReservationService.DebitPollStatus.PENDING) {
                setDebugState("Waiting for durable fuel acknowledgement");
                return null;
            }
            DebitResult fuelDebit = fuelPoll.result();
            if (fuelDebit.status() == DebitResult.Status.SUCCESS && durableFuelPlacedCount == 0
                    && fuelDebit.appliedUnits() <= Integer.MAX_VALUE) {
                durableFuelPlacedCount = (int) fuelDebit.appliedUnits();
            }
            if (fuelDebit.status() != DebitResult.Status.SUCCESS
                    || fuelDebit.appliedUnits() != fuelPlan.fuelCount()
                    || durableFuelPlacedCount != fuelPlan.fuelCount()) {
                return terminate(new Outcome(OutcomeKind.NO_FUEL, resolution.output().getItem(),
                        durableInputPlacedCount, params.count, fuelPlan.fuelItem(),
                        Math.max(0, fuelPlan.fuelCount() - durableFuelPlacedCount), furnacePos,
                        fuelDebit.reasonToken()));
            }
            durableFuelDebitCompleted = true;
        }

        if (!durableDebitCompleted) {
            if (durableInputDebit == null) {
                if (resumeInputDebitIntent == null
                        && !furnace.getItem(FurnaceStateReader.SLOT_INPUT).isEmpty()) {
                    return terminate(new Outcome(OutcomeKind.FURNACE_IN_USE, resolution.output().getItem(),
                            0, params.count, fuelPlan.fuelItem(), 0, furnacePos,
                            "furnace_input_changed_during_debit"));
                }
                MinecraftInventoryToFurnaceMutationPort inputPort =
                        new MinecraftInventoryToFurnaceMutationPort(
                                this.controller, furnaceDimensionId, furnacePos,
                                FurnaceStateReader.SLOT_INPUT);
                MaterialReservationService.DebitStartResult start = resumeInputDebitIntent == null
                        ? this.ledger.beginCurrentDebit(input, durablePlannedLoadCount, inputPort)
                        : this.ledger.resumeCurrentDebit(resumeInputDebitIntent, inputPort);
                if (start.status() != MaterialReservationService.DebitStartStatus.STARTED) {
                    return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                            0, params.count, fuelPlan.fuelItem(), 0, furnacePos, start.reasonToken()));
                }
                durableInputDebit = start.operation();
                resumeInputDebitIntent = null;
            }
            ClaimBackedReservationService.DebitPoll poll = durableInputDebit.poll();
            long confirmed = durableInputDebit.confirmedAppliedUnits();
            if (confirmed > 0L && durableInputPlacedCount == 0) {
                ItemStack placedInput = furnace.getItem(FurnaceStateReader.SLOT_INPUT);
                if (confirmed > Integer.MAX_VALUE || !placedInput.is(input)
                        || placedInput.getCount() != confirmed) {
                    return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                            0, params.count, fuelPlan.fuelItem(), 0, furnacePos,
                            "durable_input_placement_ambiguous"));
                }
                durableInputPlacedCount = (int) confirmed;
            }
            if (poll.status() == ClaimBackedReservationService.DebitPollStatus.PENDING) {
                setDebugState("Waiting for durable input acknowledgement");
                return null;
            }
            DebitResult debit = poll.result();
            if (debit.status() == DebitResult.Status.SUCCESS && durableInputPlacedCount == 0
                    && debit.appliedUnits() <= Integer.MAX_VALUE) {
                durableInputPlacedCount = (int) debit.appliedUnits();
            }
            if (debit.status() != DebitResult.Status.SUCCESS
                    || debit.appliedUnits() != durablePlannedLoadCount
                    || durableInputPlacedCount != durablePlannedLoadCount) {
                return terminate(new Outcome(OutcomeKind.SETUP_FAILED, resolution.output().getItem(),
                        durableInputPlacedCount, params.count, fuelPlan.fuelItem(), 0, furnacePos,
                        debit.reasonToken()));
            }
            durableDebitCompleted = true;
        }

        int actualLoadCount = durableInputPlacedCount;
        long startGameTime = world.getGameTime();
        int expectedOutput = actualLoadCount * resolution.output().getCount();
        Item outputItem = resolution.output().getItem();
        this.process = new DeferredCookProcess(
                furnaceDimensionId, furnacePos, chosenKind, input, actualLoadCount, outputItem, expectedOutput,
                cookTicks, fuelPlan.fuelItem(), fuelPlan.fuelCount(), startGameTime,
                params.stallPolls, params.timeoutSeconds, this.controller);
        persistJobRecord(world, startGameTime, expectedOutput, outputItem, input, actualLoadCount);
        this.loadShortfall = params.count - actualLoadCount;
        setDebugState("Loaded furnace; waiting for cook");
        phase = Phase.WAIT_FOR_COOK;
        return null;
    }

    // -------------------------------------------------------------------------
    // Phase: WAIT_FOR_COOK (parked; poll BE every tick)
    // -------------------------------------------------------------------------

    private Task tickWait() {
        DeferredProgress progress = process.poll(this.controller);
        if (process.waitingForContext()) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }

        boolean saved = ledger != null && ledger.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS;
        if (process.isComplete(progress) || !saved && process.nothingLeftToCook(progress)) {
            phase = Phase.COLLECT; // which takes what is there and says so
            return tickCollect();
        }

        DeferredDegradation degradation = process.degradationOf(progress);
        if (degradation != null) {
            switch (degradation) {
                case STATION_GONE -> {
                    return terminate(new Outcome(OutcomeKind.FURNACE_GONE, process.outputItem(),
                            progress.outputCount(), process.expectedOutputCount(),
                            process.fuelItem(), 0, furnacePos, degradation.label()));
                }
                case OUT_OF_FUEL -> {
                    // Partial vs. nothing distinguished by output collected so far.
                    // Collect whatever finished before reporting the partial.
                    return tickCollectPartial(progress, degradation);
                }
                case STALLED_TIMEOUT -> {
                    return terminate(new Outcome(OutcomeKind.STALLED_TIMEOUT, process.outputItem(),
                            progress.outputCount(), process.expectedOutputCount(),
                            process.fuelItem(), 0, furnacePos, degradation.label()));
                }
                case STALLED_RETRYING -> {
                    // SOFT: navigate back to the furnace so the chunk ticks again, then keep waiting.
                    if (!isAtFurnace()) {
                        setDebugState("Returning to furnace to resume cook");
                        return new GetCloseToBlockTask(furnacePos);
                    }
                    // Already at the furnace but still not simulated — keep parking; the hard
                    // timeout is the only terminal give-up.
                    setDebugState("Waiting for chunk to tick");
                    return null;
                }
                case TAMPERED_OUTPUT -> {
                    // Not classified during the wait by the adapter; handled at COLLECT. No-op here.
                }
            }
        }

        // Healthy in-progress: if the bot drifted off and the chunk isn't ticking, walk back so the
        // furnace makes progress (park-and-resume is a SUCCESS path). Otherwise stand by (park).
        if (!progress.simulated() && !isAtFurnace()) {
            setDebugState("Returning to furnace to keep it ticking");
            return new GetCloseToBlockTask(furnacePos);
        }
        setDebugState("Waiting for items to smelt");
        return null; // park
    }

    // -------------------------------------------------------------------------
    // Phase: COLLECT
    // -------------------------------------------------------------------------

    private Task tickCollect() {
        ServerLevel world = this.controller.getWorld();
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> access =
                world == null ? null : frozenFurnaceAccess(world);
        if (access == null
                || access.status() == FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION
                || access.status() == FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }
        if (!access.available()) {
            return terminate(new Outcome(OutcomeKind.FURNACE_GONE, process.outputItem(),
                    collectedCount, process.expectedOutputCount(),
                    process.fuelItem(), 0, furnacePos, DeferredDegradation.STATION_GONE.label()));
        }
        AbstractFurnaceBlockEntity furnace = access.destination();
        if (!isAtFurnace()) {
            setDebugState("Returning to furnace to collect");
            return new GetCloseToBlockTask(furnacePos);
        }

        if (ledger != null && ledger.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS) {
            return tickDurableCollect(furnace);
        }

        if (cooksAgain(furnace)) {
            phase = Phase.WAIT_FOR_COOK;
            return null;
        }
        collectFromOutputSlot(furnace);

        int expected = process.expectedOutputCount();
        OutcomeKind kind = (collectedCount >= expected)
                ? OutcomeKind.CLEAN_SUCCESS
                : OutcomeKind.TAMPERED;
        String reason = kind == OutcomeKind.TAMPERED
                ? DeferredDegradation.TAMPERED_OUTPUT.label() : "clean";
        return terminate(new Outcome(kind, process.outputItem(), collectedCount, expected,
                process.fuelItem(), 0, furnacePos, reason));
    }

    private Task tickDurableCollect(AbstractFurnaceBlockEntity furnace) {
        if (durableOutputCredit == null) {
            if (resumeCreditIntent != null) {
                CreditIntent persisted = resumeCreditIntent;
                MaterialReservationService.OwnerInventoryEvidence frozenTarget =
                        new MaterialReservationService.OwnerInventoryEvidence(
                                persisted.targetBotCustody(),
                                persisted.preCreditTargetItemCount(),
                                persisted.preCreditTargetDigest());
                MaterialReservationService.CreditStartResult resumed = ledger.resumeCurrentCredit(
                        persisted,
                        durableCreditPort(
                                frozenTarget, persisted.preCreditSourceItemCount(),
                                persisted.preCreditOutputCount(), Math.toIntExact(persisted.units())),
                        this::reconcileDurableCreditIntent);
                if (!resumed.started()) {
                    return terminate(new Outcome(
                            OutcomeKind.SETUP_FAILED, process.outputItem(), collectedCount,
                            process.expectedOutputCount(), process.fuelItem(), 0, furnacePos,
                            resumed.reasonToken()));
                }
                durableCreditUnits = Math.toIntExact(persisted.units());
                durableOutputCredit = resumed.operation();
            }
        }
        if (durableOutputCredit == null) {
            ItemStack output = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
            if (output.isEmpty()) {
                return finishAfterDurableCollection();
            }
            int remainingExpected = Math.max(0, process.expectedOutputCount() - collectedCount);
            int transferUnits = Math.min(output.getCount(), remainingExpected);
            if (transferUnits < 1) {
                return finishAfterDurableCollection();
            }
            Optional<MaterialReservationService.OwnerInventoryEvidence> target =
                    ledger.captureOwnerInventoryEvidence(this.controller, process.outputItem());
            if (target.isEmpty()) {
                setDebugState("Waiting for durable credit inventory evidence");
                return null;
            }
            ItemStack sourceInput = furnace.getItem(FurnaceStateReader.SLOT_INPUT);
            long preSourceInput = sourceInput.is(params.inputItem) ? sourceInput.getCount() : 0L;
            long preOutput = output.getCount();
            CustodyIdentity sourceCustody = sourceFurnaceCustody(furnacePos.asLong());
            MaterialReservationService.OwnerInventoryEvidence frozenTarget = target.get();
            MaterialReservationService.CreditStartResult started = ledger.beginCurrentCredit(
                    process.outputItem(),
                    transferUnits,
                    sourceCustody,
                    this.controller.getWorld().dimension().location().toString(),
                    furnacePos.asLong(),
                    preSourceInput,
                    preOutput,
                    frozenTarget,
                    durableCreditPort(
                            frozenTarget, preSourceInput, preOutput, transferUnits));
            if (!started.started()) {
                return terminate(new Outcome(
                        OutcomeKind.SETUP_FAILED, process.outputItem(), collectedCount,
                        process.expectedOutputCount(), process.fuelItem(), 0, furnacePos,
                        started.reasonToken()));
            }
            durableCreditUnits = transferUnits;
            durableOutputCredit = started.operation();
        }

        ClaimBackedReservationService.CreditPoll poll = durableOutputCredit.poll();
        if (poll.status() == ClaimBackedReservationService.CreditPollStatus.PENDING) {
            setDebugState("Waiting for durable output credit acknowledgement");
            return null;
        }
        ClaimBackedReservationService.CreditResult result = poll.result();
        if (result.status() == ClaimBackedReservationService.CreditStatus.SUCCESS
                || result.status() == ClaimBackedReservationService.CreditStatus.ALREADY_RECONCILED) {
            recordSettlementFeedback(result.intent(), resumeCreditIntent != null);
            collectedCount += durableCreditUnits;
            durableCreditUnits = 0;
            durableOutputCredit = null;
            resumeCreditIntent = null;
            return furnace.getItem(FurnaceStateReader.SLOT_RESULT).isEmpty()
                    ? finishAfterDurableCollection() : tickDurableCollect(furnace);
        }
        if (result.status() == ClaimBackedReservationService.CreditStatus.APPLIED_PENDING_RECONCILIATION
                || result.status() == ClaimBackedReservationService.CreditStatus.RECONCILE_PERSIST_FAILED
                || result.status() == ClaimBackedReservationService.CreditStatus.WAITING_CONTEXT
                || result.status() == ClaimBackedReservationService.CreditStatus.MUTATION_REJECTED) {
            resumeCreditIntent = result.intent();
            durableOutputCredit = null;
            durableCreditUnits = Math.toIntExact(result.intent().units());
            setDebugState("Durable output credit requires recovery");
            return null;
        }
        return terminate(new Outcome(
                OutcomeKind.SETUP_FAILED, process.outputItem(), collectedCount,
                process.expectedOutputCount(), process.fuelItem(), 0, furnacePos,
                result.reasonToken()));
    }

    private ClaimBackedReservationService.CreditMutationPort durableCreditPort(
            MaterialReservationService.OwnerInventoryEvidence frozenTarget,
            long preSourceInput,
            long preOutput,
            int transferUnits
    ) {
        return new ClaimBackedReservationService.CreditMutationPort() {
            @Override
            public CreditIntent prepareIntent(CreditIntent prepared) {
                return prepareDurableCreditIntent(
                        prepared, frozenTarget, preSourceInput, preOutput, transferUnits);
            }

            @Override
            public ClaimBackedReservationService.CreditMutationResult credit(CreditIntent prepared) {
                return applyDurableCredit(
                        prepared, frozenTarget, preSourceInput, preOutput, transferUnits);
            }

            @Override
            public ClaimBackedReservationService.CreditMutationResult cleanupApplied(
                    CreditIntent applied
            ) {
                return cleanupDurableCredit(applied);
            }
        };
    }

    private CreditIntent prepareDurableCreditIntent(
            CreditIntent intent,
            MaterialReservationService.OwnerInventoryEvidence frozenTarget,
            long preSourceInput,
            long preOutput,
            int transferUnits
    ) {
        ServerLevel world = Objects.requireNonNull(this.controller.getWorld(), "credit world");
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> access = frozenFurnaceAccess(world);
        if (access == null || !access.available()) {
            throw new IllegalStateException("credit furnace custody unavailable");
        }
        AbstractFurnaceBlockEntity furnace = access.destination();
        ItemStack sourceOutput = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        ItemStack sourceInput = furnace.getItem(FurnaceStateReader.SLOT_INPUT);
        long liveSourceInput = sourceInput.is(params.inputItem) ? sourceInput.getCount() : 0L;
        Optional<MaterialReservationService.OwnerInventoryEvidence> liveTarget =
                ledger.captureOwnerInventoryEvidence(this.controller, process.outputItem());
        if (liveTarget.isEmpty()
                || liveSourceInput != preSourceInput
                || !sourceOutput.is(process.outputItem())
                || sourceOutput.getCount() != preOutput
                || transferUnits != intent.units()
                || !liveTarget.get().equals(frozenTarget)) {
            throw new IllegalStateException("credit transfer prestate drift");
        }
        ItemStack payload = sourceOutput.copyWithCount(transferUnits);
        MinecraftCustodyTransferLineage.requireUnmarked(payload);
        LivingEntityInventory inventory =
                ((IInventoryProvider) this.controller.getEntity()).getLivingInventory();
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        ResourceKey resource = keys.key(world.registryAccess(), payload);
        String componentSha = MinecraftCustodyTransferPayload.componentSha256(world, payload);
        List<CustodyTransferJournal.SlotPlan> destination =
                planCreditDestination(world, inventory, payload, resource, componentSha);
        long planned = 0L;
        for (CustodyTransferJournal.SlotPlan slot : destination) {
            planned = Math.addExact(planned, slot.transferUnits());
        }
        if (planned != transferUnits) throw new IllegalStateException("credit target has insufficient capacity");
        MinecraftCustodyTransferPayload.Encoded encoded =
                MinecraftCustodyTransferPayload.encode(world, payload);
        ItemStack restoreOutput = sourceOutput.copy();
        restoreOutput.shrink(transferUnits);
        MinecraftCustodyTransferPayload.Encoded expectedOutput =
                MinecraftCustodyTransferPayload.encodeOptional(world, sourceOutput);
        MinecraftCustodyTransferPayload.Encoded restoredOutput =
                MinecraftCustodyTransferPayload.encodeOptional(world, restoreOutput);
        CustodyTransferJournal.FurnaceOutputLock outputLock =
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        transferReceiptId(intent.intentId(), "furnace-output-lock"),
                        expectedOutput.base64(), expectedOutput.sha256(),
                        restoredOutput.base64(), restoredOutput.sha256());
        CustodyTransferJournal journal = new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER,
                CustodyTransferJournal.Phase.PLANNED,
                transferReceiptId(intent.intentId(), "source"),
                transferReceiptId(intent.intentId(), "destination"),
                resource,
                transferUnits,
                MinecraftCustodyTransferPayload.CODEC_ID,
                encoded.base64(),
                encoded.sha256(),
                preOutput,
                frozenTarget.itemCount(),
                List.of(new CustodyTransferJournal.SlotPlan(
                        FurnaceStateReader.SLOT_RESULT, resource, preOutput,
                        transferUnits, componentSha)),
                destination,
                0, 0, 0, 0, outputLock);
        // Persist the settlement barrier in the same PREPARED CAS as the output-lock journal. A
        // retry can therefore distinguish an unarmed legacy intent from a withdrawal that may have
        // crossed the physical mutation boundary.
        return intent.withSettlementReceipt(
                com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt.armed())
                .withTransferJournal(journal);
    }

    private List<CustodyTransferJournal.SlotPlan> planCreditDestination(
            ServerLevel world,
            LivingEntityInventory inventory,
            ItemStack payload,
            ResourceKey resource,
            String componentSha
    ) {
        long remaining = payload.getCount();
        List<CustodyTransferJournal.SlotPlan> result = new ArrayList<>();
        for (int slot = 0; slot < inventory.main.size() && remaining > 0L; slot++) {
            ItemStack live = inventory.main.get(slot);
            if (live.isEmpty() || !ItemStack.isSameItemSameComponents(live, payload)) continue;
            int capacity = Math.max(0, Math.min(live.getMaxStackSize(), inventory.getMaxStackSize())
                    - live.getCount());
            int units = (int) Math.min(remaining, capacity);
            if (units > 0) {
                result.add(new CustodyTransferJournal.SlotPlan(
                        slot, resource, live.getCount(), units, componentSha));
                remaining -= units;
            }
        }
        for (int slot = 0; slot < inventory.main.size() && remaining > 0L; slot++) {
            ItemStack live = inventory.main.get(slot);
            if (!live.isEmpty()) continue;
            int units = (int) Math.min(remaining,
                    Math.min(payload.getMaxStackSize(), inventory.getMaxStackSize()));
            if (units > 0) {
                result.add(new CustodyTransferJournal.SlotPlan(
                        slot, resource, 0L, units, componentSha));
                remaining -= units;
            }
        }
        return remaining == 0L ? List.copyOf(result) : List.of();
    }

    /** Classifies the exact PREPARED credit delta from fresh furnace, recipe, and bot custody state. */
    public ClaimBackedReservationService.CreditMutationResult reconcileDurableCreditIntent(
            CreditIntent intent) {
        if (this.controller == null) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_furnace_unloaded");
        }
        return new MinecraftFurnaceCreditIntentReconciler(this.controller).reconcile(intent);
    }

    private ClaimBackedReservationService.CreditMutationResult applyDurableCredit(
            CreditIntent intent,
            MaterialReservationService.OwnerInventoryEvidence frozenTarget,
            long preSourceInput,
            long preOutput,
            int transferUnits
    ) {
        ServerLevel world = this.controller.getWorld();
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> access =
                world == null ? null : frozenFurnaceAccess(world);
        if (access == null || access.status() == FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION
                || access.status() == FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_furnace_unavailable");
        }
        if (!access.available()) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_furnace_custody_drift");
        }
        AbstractFurnaceBlockEntity furnace = access.destination();
        Optional<MaterialReservationService.OwnerInventoryEvidence> liveTarget =
                ledger.captureOwnerInventoryEvidence(this.controller, process.outputItem());
        if (liveTarget.isEmpty()) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_target_unavailable");
        }
        CustodyTransferJournal journal = intent.transferJournal();
        if (!liveTarget.get().custody().equals(frozenTarget.custody())
                || intent.units() != transferUnits
                || journal.protocol() != CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER
                || journal.units() != intent.units()
                || journal.preSourceResourceUnits() != preOutput
                || journal.preDestinationResourceUnits() != frozenTarget.itemCount()
                || !journal.furnaceOutputLock().active()) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_transfer_journal_mismatch");
        }
        LivingEntityInventory inventory =
                ((IInventoryProvider) this.controller.getEntity()).getLivingInventory();
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED) {
            if (!creditDestinationPre(world, inventory, journal)) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_destination_changed_before_output_lock");
            }
            ItemStack sourceOutput = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
            if (MinecraftCustodyTransferPayload.exactPayloadMatches(
                    world, sourceOutput,
                    journal.furnaceOutputLock().expectedOutputPayloadBase64(),
                    journal.furnaceOutputLock().expectedOutputPayloadSha256())) {
                furnace.setItem(FurnaceStateReader.SLOT_RESULT,
                        MinecraftCustodyTransferLineage.furnaceOutputLock(
                                journal.furnaceOutputLock().receiptId(), 0));
                furnace.setChanged();
            } else if (!hasCreditOutputLock(furnace, journal, 0)) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_furnace_output_changed_before_lock");
            }
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_furnace_output_lock_observed",
                    journal.acknowledgeFurnaceOutputLock());
        }
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_furnace_output_lock_state_invalid");
        }
        TransferProgress source = creditSourceProgress(world, furnace, journal);
        if (source == TransferProgress.DRIFT) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_transfer_live_state_drift");
        }
        if (journal.phase() == CustodyTransferJournal.Phase.PLANNED) {
            if (!creditDestinationPre(world, inventory, journal)) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_destination_changed_before_source_receipt");
            }
            if (source == TransferProgress.COMPLETE) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_source_receipt_observed",
                        journal.advance(CustodyTransferJournal.Phase.SOURCE_REMOVED));
            }
            if (source == TransferProgress.READY) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_source_lock_receipt_missing");
            }
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_source_slot_receipt_observed",
                    journal.acknowledgeNextSourceSlot());
        }
        if (journal.phase() == CustodyTransferJournal.Phase.SOURCE_REMOVED) {
            if (source != TransferProgress.COMPLETE) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_source_receipt_not_observed");
            }
            TransferProgress destination = creditDestinationEscrowProgress(world, inventory, journal);
            if (destination == TransferProgress.DRIFT) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_destination_lineage_mismatch");
            }
            if (destination == TransferProgress.COMPLETE) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_destination_receipt_observed",
                        journal.advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED));
            }
            if (destination == TransferProgress.READY
                    && !installNextCreditEscrow(world, inventory, journal)) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.REJECTED,
                        "credit_destination_commit_rejected");
            }
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_destination_escrow_receipt_observed",
                    journal.acknowledgeNextDestinationEscrow());
        }
        if (journal.phase() == CustodyTransferJournal.Phase.DESTINATION_COMMITTED
                && source == TransferProgress.COMPLETE) {
            if (journal.destinationProgressSlots() == journal.destinationInstalledSlots()) {
                if (journal.destinationInstalledSlots() == journal.destinationSlots().size()) {
                    if (!hasCreditOutputLock(
                            furnace, journal, journal.destinationInstalledSlots())) {
                        return ClaimBackedReservationService.CreditMutationResult.applied(
                                "furnace_output_credit_settlement_lock_missing",
                                journal,
                                com.player2.playerengine.agentic.resume
                                        .FurnaceExperienceSettlementReceipt.ambiguous());
                    }
                    FurnaceExperienceSettlement.Result settlement =
                            FurnaceExperienceSettlement.settle(
                                    this.controller, furnace, furnacePos, transferUnits);
                    settlement.degradation().ifPresent(this::recordExperienceRewardDegradation);
                    return ClaimBackedReservationService.CreditMutationResult.applied(
                            "furnace_output_credit_receipt",
                            journal,
                            settlement.receipt());
                }
                CustodyTransferJournal.SlotPlan next = journal.destinationSlots().get(
                        journal.destinationProgressSlots());
                if (!hasCreditOutputLock(
                        furnace, journal, journal.destinationInstalledSlots())
                        || !MinecraftCustodyTransferLineage.isOwnSentinel(
                        inventory.main.get(next.slot()), journal.destinationReceiptId(), next.slot())) {
                    return new ClaimBackedReservationService.CreditMutationResult(
                            ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                            "credit_destination_install_prestate_drift");
                }
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_destination_install_authorized",
                        journal.authorizeNextDestinationInstall());
            }
            if (journal.destinationProgressSlots() == journal.destinationInstalledSlots() + 1
                    && installNextAuthorizedCreditDestination(world, furnace, inventory, journal)) {
                return ClaimBackedReservationService.CreditMutationResult.progress(
                        "credit_destination_install_receipt_observed",
                        journal.acknowledgeNextDestinationInstall());
            }
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_destination_install_drift");
        }
        return new ClaimBackedReservationService.CreditMutationResult(
                ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                "credit_transfer_receipts_incomplete");
    }

    private ClaimBackedReservationService.CreditMutationResult cleanupDurableCredit(
            CreditIntent intent
    ) {
        CustodyTransferJournal journal = intent.transferJournal();
        if (intent.state() != CreditIntent.State.APPLIED || !journal.complete()
                || !journal.furnaceOutputLock().active()) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.REJECTED,
                    "credit_cleanup_journal_mismatch", journal);
        }
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.RELEASED) {
            return ClaimBackedReservationService.CreditMutationResult.applied(
                    "credit_cleanup_complete", journal);
        }
        ServerLevel world = this.controller.getWorld();
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> access =
                world == null ? null : frozenFurnaceAccess(world);
        if (access == null || !access.available()) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                    "credit_cleanup_furnace_unavailable", journal);
        }
        AbstractFurnaceBlockEntity furnace = access.destination();
        if (journal.furnaceOutputLock().state()
                == CustodyTransferJournal.FurnaceOutputLock.State.HELD) {
            if (!hasCreditOutputLock(furnace, journal, journal.destinationInstalledSlots())) {
                return new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                        "credit_output_lock_missing_before_release", journal);
            }
            return ClaimBackedReservationService.CreditMutationResult.progress(
                    "credit_output_release_authorized",
                    journal.authorizeFurnaceOutputRelease());
        }
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_release_state_invalid", journal);
        }
        ItemStack output = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        ItemStack restore;
        try {
            restore = MinecraftCustodyTransferPayload.decodeOptional(
                    world,
                    journal.furnaceOutputLock().restoreOutputPayloadBase64(),
                    journal.furnaceOutputLock().restoreOutputPayloadSha256());
        } catch (RuntimeException invalidPayload) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_restore_payload_invalid", journal);
        }
        return finishAuthorizedOutputRelease(
                journal,
                new MinecraftFurnaceOutputReleaseGuard.Attempt<>(
                        hasCreditOutputLock(furnace, journal, journal.destinationInstalledSlots()),
                        MinecraftCustodyTransferLineage.hasAnyMarker(output),
                        restore,
                        () -> furnace.getItem(FurnaceStateReader.SLOT_RESULT),
                        expected -> {
                            furnace.setItem(FurnaceStateReader.SLOT_RESULT, expected.copy());
                            furnace.setChanged();
                        },
                        MinecraftCustodyTransferPayload::exactStackMatches));
    }

    static ClaimBackedReservationService.CreditMutationResult finishAuthorizedOutputRelease(
            CustodyTransferJournal journal,
            MinecraftFurnaceOutputReleaseGuard.Attempt<?> attempt
    ) {
        if (journal.furnaceOutputLock().state()
                != CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_release_state_invalid", journal);
        }
        MinecraftFurnaceOutputReleaseGuard.Status release = attempt.evaluate();
        if (release == MinecraftFurnaceOutputReleaseGuard.Status.FOREIGN_MARKER) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_lock_replaced_by_foreign_marker", journal);
        }
        if (release != MinecraftFurnaceOutputReleaseGuard.Status.EXACT) {
            return new ClaimBackedReservationService.CreditMutationResult(
                    ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                    "credit_output_restore_not_exact", journal);
        }
        return ClaimBackedReservationService.CreditMutationResult.progress(
                "credit_output_release_observed",
                journal.acknowledgeFurnaceOutputReleased());
    }

    private TransferProgress creditSourceProgress(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal
    ) {
        if (journal.sourceSlots().size() != 1
                || journal.sourceSlots().get(0).slot() != FurnaceStateReader.SLOT_RESULT) {
            return TransferProgress.DRIFT;
        }
        if (!journal.furnaceOutputLock().active()) return TransferProgress.DRIFT;
        ItemStack live = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        if (journal.sourceProgressSlots() == 0) {
            if (journal.furnaceOutputLock().state()
                    == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED
                    && MinecraftCustodyTransferPayload.exactPayloadMatches(
                    world, live,
                    journal.furnaceOutputLock().expectedOutputPayloadBase64(),
                    journal.furnaceOutputLock().expectedOutputPayloadSha256())) {
                return TransferProgress.READY;
            }
            return hasCreditOutputLock(furnace, journal, 0)
                    ? TransferProgress.NEXT_MUTATED : TransferProgress.DRIFT;
        }
        if (journal.destinationInstalledSlots() == journal.destinationSlots().size()) {
            return TransferProgress.COMPLETE;
        }
        return hasCreditOutputLock(furnace, journal, journal.destinationInstalledSlots())
                || journal.destinationInstalledSlots() < journal.destinationSlots().size()
                && hasCreditOutputLock(furnace, journal, journal.destinationInstalledSlots() + 1)
                ? TransferProgress.COMPLETE : TransferProgress.DRIFT;
    }

    private boolean installNextAuthorizedCreditDestination(
            ServerLevel world,
            AbstractFurnaceBlockEntity furnace,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        int index = journal.destinationInstalledSlots();
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
        ItemStack live = inventory.main.get(slot.slot());
        long post = slot.beforeUnits() + slot.transferUnits();
        boolean currentMarker = hasCreditOutputLock(furnace, journal, index);
        boolean nextMarker = hasCreditOutputLock(furnace, journal, index + 1);
        if (currentMarker) {
            if (!MinecraftCustodyTransferLineage.isOwnSentinel(
                    live, journal.destinationReceiptId(), slot.slot())) {
                return false;
            }
            furnace.setItem(FurnaceStateReader.SLOT_RESULT,
                    MinecraftCustodyTransferLineage.furnaceOutputLock(
                            journal.furnaceOutputLock().receiptId(), index + 1));
            nextMarker = true;
        }
        if (!nextMarker) return false;
        if (MinecraftCustodyTransferLineage.isOwnSentinel(
                live, journal.destinationReceiptId(), slot.slot())) {
            ItemStack payload;
            try {
                payload = MinecraftCustodyTransferPayload.decode(
                        world, journal.payloadBase64(), journal.payloadSha256());
            } catch (RuntimeException invalidPayload) {
                return false;
            }
            inventory.setItem(slot.slot(), payload.copyWithCount((int) post));
            inventory.setChanged();
            furnace.setChanged();
        } else if (!matchesCreditSlot(world, live, slot, post)) {
            return false;
        }
        return hasCreditOutputLock(furnace, journal, index + 1)
                && matchesCreditSlot(world, inventory.main.get(slot.slot()), slot, post);
    }

    private boolean hasCreditOutputLock(
            AbstractFurnaceBlockEntity furnace,
            CustodyTransferJournal journal,
            int installedSlots
    ) {
        return MinecraftCustodyTransferLineage.isOwnFurnaceOutputLock(
                furnace.getItem(FurnaceStateReader.SLOT_RESULT),
                journal.furnaceOutputLock().receiptId(), installedSlots);
    }

    private boolean creditDestinationPre(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        for (CustodyTransferJournal.SlotPlan slot : journal.destinationSlots()) {
            if (slot.slot() < 0 || slot.slot() >= inventory.main.size()) return false;
            ItemStack live = inventory.main.get(slot.slot());
            if (MinecraftCustodyTransferLineage.lineage(
                    live, journal.destinationReceiptId(), slot.slot())
                    != MinecraftCustodyTransferLineage.Lineage.UNMARKED
                    || !matchesCreditSlot(world, live, slot, slot.beforeUnits())) return false;
        }
        return creditResourceCount(inventory, journal.resource())
                == journal.preDestinationResourceUnits();
    }

    private TransferProgress creditDestinationEscrowProgress(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        long escrowedPreUnits = 0L;
        boolean nextMutated = false;
        for (int index = 0; index < journal.destinationSlots().size(); index++) {
            CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
            if (slot.slot() < 0 || slot.slot() >= inventory.main.size()) return TransferProgress.DRIFT;
            ItemStack live = inventory.main.get(slot.slot());
            if (index < journal.destinationEscrowSlots()) {
                if (!MinecraftCustodyTransferLineage.isOwnSentinel(
                        live, journal.destinationReceiptId(), slot.slot())) {
                    return TransferProgress.DRIFT;
                }
                escrowedPreUnits = Math.addExact(escrowedPreUnits, slot.beforeUnits());
            } else if (index == journal.destinationEscrowSlots()
                    && MinecraftCustodyTransferLineage.isOwnSentinel(
                            live, journal.destinationReceiptId(), slot.slot())) {
                nextMutated = true;
                escrowedPreUnits = Math.addExact(escrowedPreUnits, slot.beforeUnits());
            } else if (MinecraftCustodyTransferLineage.lineage(
                    live, journal.destinationReceiptId(), slot.slot())
                    != MinecraftCustodyTransferLineage.Lineage.UNMARKED
                    || !matchesCreditSlot(world, live, slot, slot.beforeUnits())) {
                return TransferProgress.DRIFT;
            }
        }
        long expected;
        try {
            expected = Math.subtractExact(journal.preDestinationResourceUnits(), escrowedPreUnits);
        } catch (ArithmeticException invalid) {
            return TransferProgress.DRIFT;
        }
        if (creditResourceCount(inventory, journal.resource()) != expected) {
            return TransferProgress.DRIFT;
        }
        if (nextMutated) return TransferProgress.NEXT_MUTATED;
        return journal.destinationEscrowSlots() == journal.destinationSlots().size()
                ? TransferProgress.COMPLETE : TransferProgress.READY;
    }

    private boolean installNextCreditEscrow(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        int index = journal.destinationEscrowSlots();
        CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
        ItemStack live = inventory.main.get(slot.slot());
        if (MinecraftCustodyTransferLineage.lineage(
                live, journal.destinationReceiptId(), slot.slot())
                != MinecraftCustodyTransferLineage.Lineage.UNMARKED
                || !matchesCreditSlot(world, live, slot, slot.beforeUnits())) return false;
        inventory.setItem(slot.slot(), MinecraftCustodyTransferLineage.sentinel(
                journal.destinationReceiptId(), slot.slot()));
        inventory.setChanged();
        return creditDestinationEscrowProgress(world, inventory, journal)
                == TransferProgress.NEXT_MUTATED;
    }

    private boolean installAuthorizedCreditDestinations(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        ItemStack payload;
        try {
            payload = MinecraftCustodyTransferPayload.decode(
                    world, journal.payloadBase64(), journal.payloadSha256());
        } catch (RuntimeException invalid) {
            return false;
        }
        for (int index = 0; index < journal.destinationProgressSlots(); index++) {
            CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
            ItemStack live = inventory.main.get(slot.slot());
            if (MinecraftCustodyTransferLineage.isOwnSentinel(
                    live, journal.destinationReceiptId(), slot.slot())) {
                long post = slot.beforeUnits() + slot.transferUnits();
                inventory.setItem(slot.slot(), payload.copyWithCount((int) post));
            } else if (!matchesCreditSlot(world, live, slot,
                    slot.beforeUnits() + slot.transferUnits())) {
                return false;
            }
        }
        inventory.setChanged();
        return true;
    }

    private boolean creditDestinationInstalled(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        for (CustodyTransferJournal.SlotPlan slot : journal.destinationSlots()) {
            if (!matchesCreditSlot(world, inventory.main.get(slot.slot()), slot,
                    slot.beforeUnits() + slot.transferUnits())) return false;
        }
        long expected;
        try {
            expected = Math.addExact(journal.preDestinationResourceUnits(), journal.units());
        } catch (ArithmeticException invalid) {
            return false;
        }
        return creditResourceCount(inventory, journal.resource()) == expected;
    }

    private CreditInstallState creditInstallState(
            ServerLevel world,
            LivingEntityInventory inventory,
            CustodyTransferJournal journal
    ) {
        long expected = journal.preDestinationResourceUnits();
        for (int index = 0; index < journal.destinationSlots().size(); index++) {
            CustodyTransferJournal.SlotPlan slot = journal.destinationSlots().get(index);
            ItemStack live = inventory.main.get(slot.slot());
            if (MinecraftCustodyTransferLineage.isOwnSentinel(
                    live, journal.destinationReceiptId(), slot.slot())) {
                try {
                    expected = Math.subtractExact(expected, slot.beforeUnits());
                } catch (ArithmeticException invalid) {
                    return CreditInstallState.DRIFT;
                }
                continue;
            }
            if (index >= journal.destinationProgressSlots()
                    || !matchesCreditSlot(world, live, slot,
                            slot.beforeUnits() + slot.transferUnits())) {
                return CreditInstallState.DRIFT;
            }
            try {
                expected = Math.addExact(expected, slot.transferUnits());
            } catch (ArithmeticException invalid) {
                return CreditInstallState.DRIFT;
            }
        }
        if (creditResourceCount(inventory, journal.resource()) != expected) {
            return CreditInstallState.DRIFT;
        }
        return journal.destinationProgressSlots() == journal.destinationSlots().size()
                && creditDestinationInstalled(world, inventory, journal)
                ? CreditInstallState.INSTALLED : CreditInstallState.RECOVERABLE;
    }

    private boolean matchesCreditSlot(
            ServerLevel world,
            ItemStack live,
            CustodyTransferJournal.SlotPlan slot,
            long units
    ) {
        if (units == 0L) return live.isEmpty();
        if (live.isEmpty() || live.getCount() != units) return false;
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        return keys.key(world.registryAccess(), live).equals(slot.resource())
                && MinecraftCustodyTransferPayload.componentSha256(world, live)
                        .equals(slot.componentSha256());
    }

    private long creditResourceCount(LivingEntityInventory inventory, ResourceKey resource) {
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        long total = 0L;
        for (ItemStack stack : inventory.main) {
            if (!stack.isEmpty() && keys.key(controller.getWorld().registryAccess(), stack).equals(resource)) {
                total = Math.addExact(total, stack.getCount());
            }
        }
        return total;
    }

    private static UUID transferReceiptId(UUID intentId, String suffix) {
        return UUID.nameUUIDFromBytes((intentId + ":" + suffix).getBytes(StandardCharsets.UTF_8));
    }

    private enum TransferProgress { READY, NEXT_MUTATED, COMPLETE, DRIFT }

    private enum CreditInstallState { RECOVERABLE, INSTALLED, DRIFT }

    /** Reports one bounded category at most once per task instance. */
    private void recordExperienceRewardDegradation(CompanionExperienceRewardFeedback feedback) {
        routeExperienceRewardDegradation(
                experienceRewardDegradations,
                experienceFeedbackDelivery,
                feedback,
                value -> value.reportPlayer(this.controller),
                value -> value.report(this.controller));
    }

    /** Package-private production seam for deterministic feedback ownership tests. */
    static boolean routeExperienceRewardDegradation(
            EnumSet<CompanionExperienceRewardFeedback> carrier,
            ExperienceFeedbackDelivery delivery,
            CompanionExperienceRewardFeedback feedback,
            Consumer<CompanionExperienceRewardFeedback> aggregatePlayerSink,
            Consumer<CompanionExperienceRewardFeedback> deferredTwoAudienceSink
    ) {
        Objects.requireNonNull(carrier, "experience feedback carrier");
        Objects.requireNonNull(delivery, "experience feedback delivery");
        Objects.requireNonNull(aggregatePlayerSink, "aggregate player sink");
        Objects.requireNonNull(deferredTwoAudienceSink, "deferred two-audience sink");
        if (feedback == null || !carrier.add(feedback)) {
            return false;
        }
        if (delivery == ExperienceFeedbackDelivery.AGGREGATE_IN_OUTCOME) {
            aggregatePlayerSink.accept(feedback);
        } else {
            deferredTwoAudienceSink.accept(feedback);
        }
        return true;
    }

    /** Package-private copy helper used by the executable feedback test. */
    static void copyExperienceRewardDegradations(
            Outcome outcome,
            Consumer<CompanionExperienceRewardFeedback> sink
    ) {
        if (outcome == null || sink == null) {
            return;
        }
        outcome.experienceRewardDegradations().forEach(sink);
    }

    /** Narrow cross-package integration entry used by SmeltStepFactory.recordOutcome. */
    public static void copyExperienceRewardDegradationsForAgenticOutcome(
            Outcome outcome,
            Consumer<CompanionExperienceRewardFeedback> sink
    ) {
        copyExperienceRewardDegradations(outcome, sink);
    }

    /** Rehydrates a category from the durable settlement receipt after a cold/retry completion. */
    private void recordSettlementFeedback(CreditIntent intent, boolean resumedCredit) {
        CompanionExperienceRewardFeedback feedback =
                feedbackForSettlementReceipt(intent == null ? null : intent.settlementReceipt());
        if (feedback == null) {
            return;
        }
        if (resumedCredit
                && experienceFeedbackDelivery == ExperienceFeedbackDelivery.DEFER_TO_CONVERSATION
                && feedback == CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED) {
            if (experienceRewardDegradations.add(feedback)) {
                feedback.reportRecoveryOnce(this.controller, intent.intentId());
            }
            return;
        }
        recordExperienceRewardDegradation(feedback);
    }

    static CompanionExperienceRewardFeedback feedbackForSettlementReceipt(
            FurnaceExperienceSettlementReceipt receipt) {
        if (receipt == null) {
            return null;
        }
        return switch (receipt.phase()) {
            case RELEASED -> CompanionExperienceRewardFeedback.RELEASED_TO_WORLD;
            case AMBIGUOUS -> CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED;
            case LEDGER_PRESERVED -> CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED;
            default -> null;
        };
    }

    private Task finishAfterDurableCollection() {
        int expected = process.expectedOutputCount();
        OutcomeKind kind = collectedCount >= expected
                ? OutcomeKind.CLEAN_SUCCESS : OutcomeKind.TAMPERED;
        String reason = kind == OutcomeKind.TAMPERED
                ? DeferredDegradation.TAMPERED_OUTPUT.label() : "clean";
        return terminate(new Outcome(kind, process.outputItem(), collectedCount, expected,
                process.fuelItem(), 0, furnacePos, reason));
    }

    /**
     * Collect-then-report for the OUT_OF_FUEL mid-batch case: gather whatever finished, then report
     * PARTIAL (some produced) or NO_FUEL-equivalent partial=0 (nothing produced).
     */
    private Task tickCollectPartial(DeferredProgress progress, DeferredDegradation degradation) {
        ServerLevel world = this.controller.getWorld();
        FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> access =
                world == null ? null : frozenFurnaceAccess(world);
        if (access == null
                || access.status() == FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION
                || access.status() == FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED) {
            setDebugState("Waiting for frozen furnace custody");
            return null;
        }
        if (access.available()) {
            AbstractFurnaceBlockEntity furnace = access.destination();
            if (!isAtFurnace()) {
                setDebugState("Returning to furnace to collect partial");
                return new GetCloseToBlockTask(furnacePos);
            }
            collectFromOutputSlot(furnace);
        }
        int expected = process.expectedOutputCount();
        if (collectedCount > 0) {
            return terminate(new Outcome(OutcomeKind.PARTIAL_OUT_OF_FUEL, process.outputItem(),
                    collectedCount, expected, process.fuelItem(), 0, furnacePos, degradation.label()));
        }
        return terminate(new Outcome(OutcomeKind.NO_FUEL, process.outputItem(),
                0, expected, process.fuelItem(), 0, furnacePos, degradation.label()));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Somebody put more of the same in while she was on her way, so what is missing can still come. */
    private boolean cooksAgain(AbstractFurnaceBlockEntity furnace) {
        ItemStack output = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        return furnace.getItem(FurnaceStateReader.SLOT_INPUT).is(process.inputItem())
                && (output.isEmpty() || output.is(process.outputItem())
                        && output.getCount() < process.expectedOutputCount());
    }

    /**
     * Pulls the output slot into the bot's inventory and accumulates {@link #collectedCount}. Another product is
     * somebody else's: it stays there, and so does its experience.
     */
    private void collectFromOutputSlot(AbstractFurnaceBlockEntity furnace) {
        ItemStack output = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
        if (output.isEmpty() || !output.is(process.outputItem())) {
            return;
        }
        int before = output.getCount();
        LivingEntityInventory inv =
                ((IInventoryProvider) this.controller.getEntity()).getLivingInventory();
        inv.insertStack(output);
        // insertStack mutates `output` (the live slot stack); whatever remains stays in the slot.
        int actualTransferred = before - output.getCount();
        if (actualTransferred > 0) {
            collectedCount += actualTransferred;
            furnace.setChanged();
            FurnaceExperienceSettlement.settle(
                    this.controller, furnace, furnacePos, actualTransferred)
                    .degradation().ifPresent(this::recordExperienceRewardDegradation);
        }
    }

    /** The sole non-loading path to this task's frozen furnace block entity. */
    private FrozenFurnaceCustodyGate.Result<AbstractFurnaceBlockEntity> frozenFurnaceAccess(
            ServerLevel world) {
        if (world == null || furnaceDimensionId == null || furnacePos == null) return null;
        return FrozenFurnaceCustodyGate.resolve(
                furnaceDimensionId,
                world.dimension().location().toString(),
                () -> ChunkReadiness.isReady(world, furnacePos),
                () -> world.getBlockEntity(furnacePos) instanceof AbstractFurnaceBlockEntity furnace
                        ? furnace : null);
    }

    private boolean isAtFurnace() {
        if (furnacePos == null) return false;
        return furnacePos.closerThan(
                new Vec3i(
                        (int) this.controller.getEntity().position().x,
                        (int) this.controller.getEntity().position().y,
                        (int) this.controller.getEntity().position().z),
                AT_FURNACE_RANGE);
    }

    /** Best-effort fuel-count hint for the NO_FUEL message (charcoal-equivalent, 1600 ticks). */
    private static int estimateFuelHint(int count, int cookTicksPerItem) {
        int total = count * cookTicksPerItem;
        return Math.max(1, (total + 1600 - 1) / 1600);
    }

    private static String itemId(Item item) {
        var id = BuiltInRegistries.ITEM.getKey(item);
        if (id == null) throw new IllegalArgumentException("unregistered smelt item");
        return id.toString();
    }

    /** Persists (or refreshes) the {@link DeferredJobRecord} for this job in the world store. */
    private void persistJobRecord(ServerLevel world, long startGameTime, int expectedOutput,
                                  Item outputItem, Item input, int loadCount) {
        DeferredJobStore store = DeferredJobStore.get();
        if (store == null) {
            // No world store loaded (should not happen on a live server). Log and proceed —
            // the cook still works; only restart-resume is unavailable.
            this.controller.logWarning("DeferredJobStore unavailable; smelt job not persisted.");
            return;
        }
        try {
            String dimensionId = world.dimension().location().toString();
            DeferredJobRecord rec = new DeferredJobRecord();
            rec.id = DeferredJobRecord.idFor(dimensionId, furnacePos);
            rec.kind = process.kind();
            rec.status = DeferredJobRecord.Status.COOKING;
            rec.pos = new int[]{furnacePos.getX(), furnacePos.getY(), furnacePos.getZ()};
            rec.dimension = dimensionId;
            rec.inputItem = BuiltInRegistries.ITEM.getKey(input).toString();
            rec.outputItem = BuiltInRegistries.ITEM.getKey(outputItem).toString();
            rec.inputCount = loadCount;
            rec.expectedOutputCount = expectedOutput;
            rec.fuelItem = BuiltInRegistries.ITEM.getKey(fuelPlan.fuelItem()).toString();
            rec.fuelCount = fuelPlan.fuelCount();
            rec.startGameTime = startGameTime;
            rec.etaGameTime = process.etaGameTime();
            rec.owningBotUuid = this.controller.getEntity().getUUID().toString();
            rec.degradeReason = "";
            // Carry forward any unknown fields from an existing record at this furnace.
            DeferredJobRecord existing = store.get(rec.id);
            if (existing != null) {
                rec.inheritUnknownFieldsFrom(existing);
            }
            store.upsert(rec);
        } catch (Exception e) {
            this.controller.logWarning("Failed to persist deferred smelt job: " + e.getMessage());
        }
    }

    /**
     * Records the terminal outcome, updates the persisted job record's status, and flips
     * {@link #isFinished()} true. Returns {@code null} so the chain advances to onComplete.
     */
    private Task terminate(Outcome o) {
        this.outcome = snapshotOutcome(o);
        this.finished = true;
        this.phase = (o.kind() == OutcomeKind.CLEAN_SUCCESS) ? Phase.DONE : Phase.DEGRADED;
        releaseInputReservation();
        updateJobStatus(o);
        setDebugState("Terminal: " + o.kind().name().toLowerCase(Locale.ROOT));
        return null;
    }

    /** Copies the live EnumSet into the immutable terminal outcome in enum declaration order. */
    private Outcome snapshotOutcome(Outcome o) {
        EnumSet<CompanionExperienceRewardFeedback> feedback =
                EnumSet.noneOf(CompanionExperienceRewardFeedback.class);
        feedback.addAll(o.experienceRewardDegradations());
        feedback.addAll(experienceRewardDegradations);
        return new Outcome(
                o.kind(),
                o.outputItem(),
                o.collected(),
                o.expected(),
                o.fuelItem(),
                o.fuelNeeded(),
                o.furnacePos(),
                o.reasonLabel(),
                List.copyOf(feedback));
    }

    /**
     * Releases this task's own input reservation exactly once (belt-and-suspenders, N1). No-op when no
     * ledger / nothing was reserved. The physical removal at LOAD plus {@code free()}'s reconcile to
     * live held already hide the loaded input from a later consult; this just clears the same-tick
     * forward reservation so it cannot linger past the run's own teardown (WS5 clear() is the backstop).
     */
    private void releaseInputReservation() {
        if (this.ledger != null && this.reservedInput != null && this.reservedInputCount > 0) {
            this.ledger.release(this.reservedInput, this.reservedInputCount);
            this.reservedInputCount = 0;
            this.reservedInput = null;
        }
    }

    /** Updates the persisted record's status/reason for a terminal outcome (best-effort). */
    private void updateJobStatus(Outcome o) {
        if (furnacePos == null) return;
        DeferredJobStore store = DeferredJobStore.get();
        if (store == null) return;
        ServerLevel world = this.controller.getWorld();
        if (world == null) return;
        try {
            String id = DeferredJobRecord.idFor(world.dimension().location().toString(), furnacePos);
            DeferredJobRecord rec = store.get(id);
            if (rec == null) return;
            if (o.kind() == OutcomeKind.CLEAN_SUCCESS) {
                // Completed and collected — remove the job from the store.
                store.delete(id);
                return;
            }
            rec.status = DeferredJobRecord.Status.DEGRADED;
            rec.degradeReason = o.reasonLabel();
            store.upsert(rec);
        } catch (Exception e) {
            this.controller.logWarning("Failed to update deferred smelt job status: " + e.getMessage());
        }
    }
}
