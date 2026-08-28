package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryRecipeEvidence;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.SmeltDeferredRecoveryAdapter;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.cooking.SmeltDeferredTask;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess.CookKind;
import com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccessImpl;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;

/** Fixed-furnace, fixed-recipe live bridge for {@code smelt_items}. */
public final class SmeltDeferredLiveTaskRecoveryBridge implements LiveTaskRecoveryBridge {

    private static final CookingRecipeAccess RECIPES = new CookingRecipeAccessImpl();
    private static final String NONE = "none";

    @Override public String stepKind() { return AgenticSchemas.STEP_SMELT_ITEMS; }

    @Override
    public CaptureResult capture(Task exactRoot, CaptureRequest request) {
        if (!(exactRoot instanceof SmeltDeferredTask task)) {
            return CaptureResult.failed("smelt_root_type_mismatch");
        }
        String invalid = LiveTaskRecoverySupport.validateCapture(stepKind(), request);
        if (invalid != null) return CaptureResult.failed(invalid);
        SmeltDeferredTask.DurableCaptureResult captured = task.captureDurableRecovery(
                request.operationId(), request.hardDeadlineEpochMs(),
                request.remainingActiveTickBudget());
        if (captured.status() != SmeltDeferredTask.DurableCaptureStatus.CAPTURED) {
            return CaptureResult.failed(captured.reasonToken());
        }
        SmeltDeferredTask.DurableLiveCapture live = captured.capture();
        SmeltDeferredRecoveryAdapter.Checkpoint local = live.checkpoint();
        if (!request.operationId().equals(local.operationId())) {
            return CaptureResult.failed("smelt_operation_mismatch");
        }
        ResourceKey input = ResourceKey.simple("minecraft:item", local.inputItemId());
        ResourceKey output = ResourceKey.simple("minecraft:item", local.outputItemId());
        if (request.contract().inputs().size() != 1
                || !request.contract().inputs().get(0).selector().accepts(input)
                || LiveTaskRecoverySupport.uniqueOutput(request.contract(), output).isEmpty()) {
            return CaptureResult.failed("smelt_resource_contract_mismatch");
        }

        String identity = identity(local);
        String liveState = LiveTaskRecoverySupport.digest(
                "smelt_live_slots",
                nullable(live.liveInputItemId()), Integer.toString(live.liveInputUnits()),
                nullable(live.liveFuelItemId()), Integer.toString(live.liveFuelUnits()),
                nullable(live.liveOutputItemId()), Integer.toString(live.liveOutputUnits()));
        Map<String, TypedValue> state = new LinkedHashMap<>();
        state.put("identity", new TypedValue.DigestValue("sha256", identity));
        state.put("furnace", local.furnace());
        state.put("furnace_type", resource("minecraft:block", local.furnaceTypeId()));
        state.put("recipe", resource("minecraft:recipe", local.recipeEvidence().recipeId()));
        state.put("recipe_type", resource("minecraft:recipe_type", local.recipeEvidence().recipeTypeId()));
        state.put("recipe_fingerprint", new TypedValue.DigestValue(
                "sha256", local.recipeEvidence().semanticFingerprint()));
        state.put("recipe_epoch", token(local.recipeEvidence().resourceReloadEpoch()));
        state.put("input", new TypedValue.ResourceValue(input));
        state.put("output", new TypedValue.ResourceValue(output));
        state.put("fuel", new TypedValue.TokenValue(
                local.fuelItemId() == null ? NONE : local.fuelItemId()));
        state.put("cook_kind", new TypedValue.TokenValue(local.cookKindToken()));
        state.put("cook_ticks", count(local.cookTicksPerItem()));
        state.put("requested", count(local.requestedInputUnits()));
        state.put("loaded", count(local.loadedInputUnits()));
        state.put("expected", count(local.expectedOutputUnits()));
        state.put("collected", count(local.collectedOutputUnits()));
        state.put("fuel_units", count(local.fuelUnits()));
        state.put("start_game_time", token(local.startGameTime()));
        state.put("stall_polls", count(local.stallPolls()));
        state.put("timeout_seconds", count(local.timeoutSeconds()));
        state.put("local_phase", new TypedValue.TokenValue(
                local.phase().name().toLowerCase(Locale.ROOT)));
        state.put("live_input", new TypedValue.TokenValue(nullable(live.liveInputItemId())));
        state.put("live_input_units", count(live.liveInputUnits()));
        state.put("live_fuel", new TypedValue.TokenValue(nullable(live.liveFuelItemId())));
        state.put("live_fuel_units", count(live.liveFuelUnits()));
        state.put("live_output", new TypedValue.TokenValue(nullable(live.liveOutputItemId())));
        state.put("live_output_units", count(live.liveOutputUnits()));
        state.put("live_state", new TypedValue.DigestValue("sha256", liveState));

        RecoveryCheckpoint.Phase phase = "terminal_completion".equals(request.causeToken())
                ? RecoveryCheckpoint.Phase.COMPLETE
                : switch (local.phase()) {
                    case PRE_DEBIT -> RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS;
                    case DEBIT_COMMITTED -> RecoveryCheckpoint.Phase.MUTATING;
                    case CREDIT_PENDING -> RecoveryCheckpoint.Phase.VERIFYING;
                    case CREDIT_COMMITTED -> RecoveryCheckpoint.Phase.COMPLETE;
                };
        RecoveryCheckpoint checkpoint = LiveTaskRecoverySupport.checkpoint(
                request, phase, state, List.of());
        // Credit receipts are appended only by TicketClaimMutationSink's APPLIED CAS. Capture never
        // manufactures one from a slot count; the checkpoint helper preserves already-settled ones.
        return CaptureResult.ok(checkpoint, List.of(),
                List.of(identity, local.recipeEvidence().semanticFingerprint(), liveState));
    }

    @Override
    public ReconstructionResult reconstructOriginal(ReconstructionRequest request) {
        try {
            SmeltDeferredRecoveryAdapter.Checkpoint local = decode(request);
            SmeltDeferredTask.DurableReconstructionResult result =
                    SmeltDeferredTask.reconstructDurableOriginal(
                            local, request.context().reservations());
            return result.status() == SmeltDeferredTask.DurableReconstructionStatus.RECONSTRUCTED
                    ? ReconstructionResult.ok(result.task())
                    : ReconstructionResult.failed(result.reasonToken());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("smelt_checkpoint_invalid");
        }
    }

    @Override
    public ReconstructionResult reconstructReplay(
            ReconstructionRequest request, RecoveryOverlay.ReplayAction action) {
        try {
            if (!request.contract().stepId().equals(action.stepId())
                    || request.contract().order() != action.stepOrder()) {
                return ReconstructionResult.failed("smelt_replay_identity_mismatch");
            }
            SmeltDeferredRecoveryAdapter.Checkpoint local = decode(request);
            SmeltDeferredTask.DurableReconstructionResult result =
                    SmeltDeferredTask.reconstructDurableReplay(
                            local, request.context().reservations(), action);
            return result.status() == SmeltDeferredTask.DurableReconstructionStatus.RECONSTRUCTED
                    ? ReconstructionResult.ok(result.task())
                    : ReconstructionResult.failed(result.reasonToken());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("smelt_checkpoint_invalid");
        }
    }

    static SmeltDeferredRecoveryAdapter.Checkpoint decode(ReconstructionRequest request) {
        AgenticStepSpec frozenStep = request.frozenStep();
        StepRecoveryContract contract = request.contract();
        RecoveryCheckpoint persisted = request.persistedCheckpoint();
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                AgenticSchemas.STEP_SMELT_ITEMS, frozenStep, contract, persisted);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        Map<String, TypedValue> state = persisted.state();
        TypedValue.CoordinateValue furnace = LiveTaskRecoverySupport.coordinate(state, "furnace");
        String furnaceType = resourceId(state, "furnace_type", "minecraft:block");
        String recipeId = resourceId(state, "recipe", "minecraft:recipe");
        String recipeType = resourceId(state, "recipe_type", "minecraft:recipe_type");
        String recipeFingerprint = LiveTaskRecoverySupport.digestValue(state, "recipe_fingerprint");
        long recipeEpoch = parseLong(state, "recipe_epoch");
        String inputId = resourceId(state, "input", "minecraft:item");
        String outputId = resourceId(state, "output", "minecraft:item");
        String fuelId = LiveTaskRecoverySupport.token(state, "fuel");
        if (NONE.equals(fuelId)) fuelId = null;
        CookKind kind = CookKind.valueOf(
                LiveTaskRecoverySupport.token(state, "cook_kind").toUpperCase(Locale.ROOT));
        SmeltDeferredRecoveryAdapter.DebitCreditPhase localPhase =
                SmeltDeferredRecoveryAdapter.DebitCreditPhase.valueOf(
                        LiveTaskRecoverySupport.token(state, "local_phase").toUpperCase(Locale.ROOT));

        verifyLiveStateDigest(state);
        MaterialReservationService ledger = request.context().reservations();
        if (ledger.durableOperationId().isEmpty()) {
            throw new IllegalArgumentException("smelt durable authority missing");
        }
        ServerLevel world = request.context().controller().getWorld();
        Item input = item(inputId);
        Item output = item(outputId);
        if (world == null || input == null || output == null) {
            throw new IllegalArgumentException("smelt live recipe context missing");
        }
        List<RecoveryRecipeEvidence> matches = RECIPES.recoveryEvidenceForInput(
                        world.getRecipeManager(), input, kind, world.registryAccess(),
                        RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE).stream()
                .filter(evidence -> evidence.recipeId().equals(recipeId)
                        && evidence.recipeTypeId().equals(recipeType)
                        && evidence.semanticFingerprint().equals(recipeFingerprint))
                .toList();
        if (matches.size() != 1) {
            throw new IllegalArgumentException("smelt recipe evidence ambiguous");
        }
        RecoveryRecipeEvidence liveRecipe = matches.get(0);
        if (recipeEpoch != RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE
                && liveRecipe.resourceReloadEpoch() != RecoveryRecipeEvidence.RESOURCE_RELOAD_EPOCH_UNAVAILABLE
                && recipeEpoch != liveRecipe.resourceReloadEpoch()) {
            throw new IllegalArgumentException("smelt recipe epoch drift");
        }

        SmeltDeferredRecoveryAdapter.Checkpoint local = new SmeltDeferredRecoveryAdapter.Checkpoint(
                SmeltDeferredRecoveryAdapter.CHECKPOINT_VERSION,
                ledger.durableOperationId().orElseThrow(), furnace, furnaceType, liveRecipe,
                inputId, outputId, fuelId, kind.name().toLowerCase(Locale.ROOT),
                integer(state, "cook_ticks"), integer(state, "requested"),
                integer(state, "loaded"), integer(state, "expected"),
                integer(state, "collected"), integer(state, "fuel_units"),
                parseLong(state, "start_game_time"), integer(state, "stall_polls"),
                integer(state, "timeout_seconds"), localPhase,
                persisted.hardDeadlineEpochMs(), persisted.remainingActiveTickBudget());
        if (!identity(local).equals(LiveTaskRecoverySupport.digestValue(state, "identity"))) {
            throw new IllegalArgumentException("smelt frozen identity drift");
        }
        verifyFrozenStep(frozenStep, contract, local, input, output);
        return local;
    }

    private static void verifyFrozenStep(
            AgenticStepSpec step,
            StepRecoveryContract contract,
            SmeltDeferredRecoveryAdapter.Checkpoint checkpoint,
            Item input,
            Item output) {
        Map<String, String> args = LiveTaskRecoverySupport.normalizedArgs(step);
        String itemArg = args.get("item");
        if (itemArg == null) throw new IllegalArgumentException("smelt item arg missing");
        ResourceLocation itemId = ResourceLocation.tryParse(
                itemArg.contains(":") ? itemArg : "minecraft:" + itemArg);
        if (itemId == null || BuiltInRegistries.ITEM.get(itemId) != input) {
            throw new IllegalArgumentException("smelt frozen input drift");
        }
        long requestedByStep;
        try {
            requestedByStep = Long.parseLong(args.getOrDefault("count", "1"));
        } catch (NumberFormatException invalid) {
            requestedByStep = 1L;
        }
        if (checkpoint.requestedInputUnits() < 1L
                || checkpoint.requestedInputUnits() > Math.max(1L, requestedByStep)) {
            throw new IllegalArgumentException("smelt frozen count drift");
        }
        String kindArg = args.get("kind");
        if (kindArg != null && !kindArg.isBlank()) {
            CookKind requestedKind = switch (kindArg.trim().toLowerCase(Locale.ROOT)) {
                case "blast", "blasting", "blast_furnace" -> CookKind.BLASTING;
                case "smoke", "smoking", "smoker" -> CookKind.SMOKING;
                case "smelt", "smelting", "furnace" -> CookKind.SMELTING;
                default -> null;
            };
            if (requestedKind != null
                    && !requestedKind.name().equalsIgnoreCase(checkpoint.cookKindToken())) {
                throw new IllegalArgumentException("smelt frozen cook kind drift");
            }
        }
        ResourceKey inputKey = ResourceKey.simple(
                "minecraft:item", BuiltInRegistries.ITEM.getKey(input).toString());
        ResourceKey outputKey = ResourceKey.simple(
                "minecraft:item", BuiltInRegistries.ITEM.getKey(output).toString());
        if (contract.inputs().size() != 1
                || checkpoint.requestedInputUnits() > contract.inputs().get(0).requiredUnits()
                || !contract.inputs().get(0).selector().accepts(inputKey)
                || LiveTaskRecoverySupport.uniqueOutput(contract, outputKey).isEmpty()) {
            throw new IllegalArgumentException("smelt frozen contract drift");
        }
    }

    private static void verifyLiveStateDigest(Map<String, TypedValue> state) {
        String actual = LiveTaskRecoverySupport.digest(
                "smelt_live_slots",
                LiveTaskRecoverySupport.token(state, "live_input"),
                Long.toString(LiveTaskRecoverySupport.count(state, "live_input_units")),
                LiveTaskRecoverySupport.token(state, "live_fuel"),
                Long.toString(LiveTaskRecoverySupport.count(state, "live_fuel_units")),
                LiveTaskRecoverySupport.token(state, "live_output"),
                Long.toString(LiveTaskRecoverySupport.count(state, "live_output_units")));
        if (!actual.equals(LiveTaskRecoverySupport.digestValue(state, "live_state"))) {
            throw new IllegalArgumentException("smelt live-state digest drift");
        }
    }

    private static String identity(SmeltDeferredRecoveryAdapter.Checkpoint checkpoint) {
        return LiveTaskRecoverySupport.digest(
                "smelt_deferred",
                checkpoint.operationId().toString(),
                checkpoint.furnace().dimensionId(),
                Integer.toString(checkpoint.furnace().x()),
                Integer.toString(checkpoint.furnace().y()),
                Integer.toString(checkpoint.furnace().z()),
                checkpoint.furnaceTypeId(),
                checkpoint.recipeEvidence().recipeId(),
                checkpoint.recipeEvidence().recipeTypeId(),
                checkpoint.recipeEvidence().semanticFingerprint(),
                checkpoint.inputItemId(), checkpoint.outputItemId(), nullable(checkpoint.fuelItemId()),
                checkpoint.cookKindToken(), Integer.toString(checkpoint.cookTicksPerItem()),
                Integer.toString(checkpoint.requestedInputUnits()),
                Integer.toString(checkpoint.loadedInputUnits()),
                Integer.toString(checkpoint.expectedOutputUnits()),
                Integer.toString(checkpoint.collectedOutputUnits()),
                Integer.toString(checkpoint.fuelUnits()), Long.toString(checkpoint.startGameTime()),
                Integer.toString(checkpoint.stallPolls()), Integer.toString(checkpoint.timeoutSeconds()),
                checkpoint.phase().name());
    }

    private static TypedValue.ResourceValue resource(String registryId, String resourceId) {
        return new TypedValue.ResourceValue(ResourceKey.simple(registryId, resourceId));
    }

    private static TypedValue.CountValue count(long value) {
        return new TypedValue.CountValue(value);
    }

    private static TypedValue.TokenValue token(long value) {
        return new TypedValue.TokenValue(Long.toString(value));
    }

    private static String resourceId(
            Map<String, TypedValue> state, String key, String registryId) {
        TypedValue value = state.get(key);
        if (!(value instanceof TypedValue.ResourceValue resource)
                || !resource.value().registryId().equals(registryId)) {
            throw new IllegalArgumentException("missing checkpoint resource: " + key);
        }
        return resource.value().resourceId();
    }

    private static int integer(Map<String, TypedValue> state, String key) {
        return Math.toIntExact(LiveTaskRecoverySupport.count(state, key));
    }

    private static long parseLong(Map<String, TypedValue> state, String key) {
        try {
            long value = Long.parseLong(LiveTaskRecoverySupport.token(state, key));
            if (value < 0L) throw new IllegalArgumentException("negative checkpoint long: " + key);
            return value;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("invalid checkpoint long: " + key, invalid);
        }
    }

    private static Item item(String idText) {
        ResourceLocation id = ResourceLocation.tryParse(idText);
        return id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
    }

    private static String nullable(String value) {
        return value == null ? NONE : value;
    }
}
