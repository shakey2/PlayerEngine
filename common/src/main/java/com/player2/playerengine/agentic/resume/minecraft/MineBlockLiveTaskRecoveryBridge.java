package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.HarvestReceipt;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.HarvestStatus;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.steps.MineBlockStepFactory;
import com.player2.playerengine.tasks.agentic.MineBlockParams;
import com.player2.playerengine.tasks.agentic.MineBlockTask;
import com.player2.playerengine.tasks.base.Task;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Exact-position harvest evidence and bounded reconstruction for {@code mine_block}. */
public final class MineBlockLiveTaskRecoveryBridge implements LiveTaskRecoveryBridge {

    @Override public String stepKind() { return AgenticSchemas.STEP_MINE_BLOCK; }

    @Override
    public CaptureResult capture(Task exactRoot, CaptureRequest request) {
        if (!(exactRoot instanceof MineBlockTask task)) {
            return CaptureResult.failed("mine_root_type_mismatch");
        }
        String invalid = LiveTaskRecoverySupport.validateCapture(stepKind(), request);
        if (invalid != null) return CaptureResult.failed(invalid);
        LiveTaskCheckpointCapture<MineBlockRecoveryAdapter.Checkpoint> captured =
                task.captureLiveRecoveryCheckpoint(
                        request.operationId(), request.hardDeadlineEpochMs(),
                        request.remainingActiveTickBudget());
        if (captured.status() != LiveTaskCheckpointCapture.Status.CAPTURED) {
            return CaptureResult.failed(captured.reasonToken());
        }
        MineBlockRecoveryAdapter.Checkpoint local = captured.checkpoint();
        if (!request.operationId().equals(local.operationId())) {
            return CaptureResult.failed("mine_operation_mismatch");
        }
        if (local.harvestReceipts().stream().anyMatch(receipt ->
                receipt.status() == HarvestStatus.AMBIGUOUS)) {
            return CaptureResult.failed("mine_receipt_ambiguous");
        }
        String identity = identity(local);
        List<ResourceReceipt> receipts = new ArrayList<>();
        long credited = local.priorCreditedUnits();
        for (HarvestReceipt harvest : local.harvestReceipts()) {
            if (harvest.status() != HarvestStatus.CREDITED) continue;
            ResourceKey key = ResourceKey.simple("minecraft:item", harvest.outputItemId());
            ResourceEffect output = LiveTaskRecoverySupport.uniqueOutput(request.contract(), key)
                    .orElse(null);
            if (output == null) return CaptureResult.failed("mine_unexpected_drop");
            credited = Math.addExact(credited, harvest.outputUnits());
            receipts.add(LiveTaskRecoverySupport.inventoryCredit(
                    request, output, key, harvest.outputUnits(), harvest.sequence(),
                    Integer.toString(harvest.sequence())));
        }
        Map<String, TypedValue> state = new LinkedHashMap<>();
        encodePathState(state, local.pathMaterials());
        state.put("identity", new TypedValue.DigestValue("sha256", identity));
        state.put("target", new TypedValue.TokenValue(local.targetBlockToken()));
        state.put("mine_parameters", new TypedValue.TokenValue(String.join(",",
                countToken(local.maximumBlocks()), countToken(local.radiusMilliBlocks()),
                countToken(local.timeoutMillis()), countToken(local.toolAcquireMaximumContainers()),
                countToken(local.toolAcquireClimbBudget()), local.phaseToken()) + lossesToken(task)));
        long settledMutations = local.harvestReceipts().stream()
                .filter(MineBlockLiveTaskRecoveryBridge::isSettledMutation).count();
        state.put("mutated_blocks", new TypedValue.CountValue(
                local.priorMutatedBlocks() + settledMutations));
        state.put("credited_units", new TypedValue.CountValue(credited));
        HarvestReceipt inFlight = local.harvestReceipts().stream()
                .filter(receipt -> receipt.status() == HarvestStatus.BROKEN_PENDING_CREDIT
                        || receipt.status() == HarvestStatus.OUTPUT_OBSERVED)
                .findFirst().orElse(null);
        if (inFlight != null && local.pathMaterials() != null
                && (local.pathMaterials().acquisition() != null
                    || local.pathMaterials().primary() != null
                        && (!local.pathMaterials().primary().equals(inFlight.position())
                            || !local.pathMaterials().primaryBlockId().equals(inFlight.blockId())))) {
            return CaptureResult.failed("mine_primary_source_receipt_phase_mismatch");
        }
        if (inFlight != null) {
            state.put("active_sequence", new TypedValue.CountValue(inFlight.sequence()));
            state.put("active_position", inFlight.position());
            state.put("active_status", new TypedValue.TokenValue(
                    inFlight.status().name().toLowerCase(java.util.Locale.ROOT)));
            state.put("active_block", new TypedValue.ResourceValue(
                    ResourceKey.simple("minecraft:block", inFlight.blockId())));
            if (inFlight.outputItemId() != null) {
                state.put("active_output", new TypedValue.ResourceValue(
                        ResourceKey.simple("minecraft:item", inFlight.outputItemId())));
                state.put("active_units", new TypedValue.CountValue(inFlight.outputUnits()));
            }
        }
        RecoveryCheckpoint.Phase phase = "terminal_completion".equals(request.causeToken())
                ? RecoveryCheckpoint.Phase.COMPLETE
                : local.harvestReceipts().isEmpty()
                    && (local.pathMaterials() == null || local.pathMaterials().excavated() == 0
                        && local.pathMaterials().acquisition() == null)
                ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                : inFlight == null
                ? RecoveryCheckpoint.Phase.VERIFYING
                : RecoveryCheckpoint.Phase.MUTATING;
        RecoveryCheckpoint checkpoint = LiveTaskRecoverySupport.checkpoint(
                request, phase, state, receipts);
        return CaptureResult.ok(checkpoint, receipts, List.of(identity));
    }

    @Override
    public ReconstructionResult reconstructOriginal(ReconstructionRequest request) {
        try {
            MineBlockRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            return ReconstructionResult.ok(task(spec, spec.remainingBlocks(), request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("mine_checkpoint_invalid");
        }
    }

    @Override
    public ReconstructionResult reconstructReplay(
            ReconstructionRequest request, RecoveryOverlay.ReplayAction action) {
        try {
            if (!request.contract().stepId().equals(action.stepId())
                    || request.contract().order() != action.stepOrder()) {
                return ReconstructionResult.failed("mine_replay_identity_mismatch");
            }
            MineBlockRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            int bounded = Math.toIntExact(Math.min(
                    spec.remainingBlocks(), action.outstandingUnits()));
            if (bounded < 1) return ReconstructionResult.failed("mine_replay_empty");
            return ReconstructionResult.ok(task(spec, bounded, request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("mine_checkpoint_invalid");
        }
    }

    static MineBlockRecoveryAdapter.RestartSpec decode(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                AgenticSchemas.STEP_MINE_BLOCK, frozenStep, contract, checkpoint);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        Map<String, TypedValue> state = expandParameters(checkpoint.state());
        String target = LiveTaskRecoverySupport.token(state, "target");
        Map<String, String> args = LiveTaskRecoverySupport.normalizedArgs(frozenStep);
        String frozenTarget = args.get("blockid");
        if (frozenTarget == null || frozenTarget.isBlank()) frozenTarget = args.get("block");
        if (frozenTarget == null || !target.equals(frozenTarget.strip())) {
            throw new IllegalArgumentException("mine frozen target drift");
        }
        int maximum = Math.toIntExact(LiveTaskRecoverySupport.count(state, "maximum_blocks"));
        int mutated = Math.toIntExact(LiveTaskRecoverySupport.count(state, "mutated_blocks"));
        long credited = LiveTaskRecoverySupport.count(state, "credited_units");
        long radius = LiveTaskRecoverySupport.count(state, "radius_milli");
        long timeout = LiveTaskRecoverySupport.count(state, "timeout_millis");
        int containers = Math.toIntExact(LiveTaskRecoverySupport.count(state, "tool_containers"));
        int climb = Math.toIntExact(LiveTaskRecoverySupport.count(state, "tool_climb"));
        String actualIdentity = identity(
                target, maximum, radius, timeout, containers, climb);
        if (!actualIdentity.equals(LiveTaskRecoverySupport.digestValue(state, "identity"))) {
            throw new IllegalArgumentException("mine frozen identity drift");
        }
        if (mutated < 0 || mutated > maximum) {
            throw new IllegalArgumentException("mine mutated count out of bounds");
        }
        MineBlockRecoveryAdapter.HarvestReceipt pending = null;
        if (state.containsKey("active_position")) {
            MineBlockRecoveryAdapter.HarvestStatus status =
                    MineBlockRecoveryAdapter.HarvestStatus.valueOf(
                            LiveTaskRecoverySupport.token(state, "active_status")
                                    .toUpperCase(java.util.Locale.ROOT));
            if (status != HarvestStatus.BROKEN_PENDING_CREDIT
                    && status != HarvestStatus.OUTPUT_OBSERVED) {
                throw new IllegalArgumentException("mine active status is not pending");
            }
            String outputItem = null;
            long outputUnits = 0L;
            if (status == HarvestStatus.OUTPUT_OBSERVED) {
                TypedValue.ResourceValue output = (TypedValue.ResourceValue) state.get("active_output");
                if (output == null || !"minecraft:item".equals(output.value().registryId())) {
                    throw new IllegalArgumentException("mine active output missing");
                }
                outputItem = output.value().resourceId();
                outputUnits = LiveTaskRecoverySupport.count(state, "active_units");
            }
            TypedValue.ResourceValue block = (TypedValue.ResourceValue) state.get("active_block");
            if (block == null || !"minecraft:block".equals(block.value().registryId())) {
                throw new IllegalArgumentException("mine active block missing");
            }
            pending = new MineBlockRecoveryAdapter.HarvestReceipt(
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "active_sequence")),
                    LiveTaskRecoverySupport.coordinate(state, "active_position"),
                    block.value().resourceId(), status, outputItem, outputUnits);
        }
        var pathState = decodePathState(state, supportsAuthorized(contract));
        if (pending != null && pathState != null && (pathState.acquisition() != null
                || pathState.primary() != null && (!pathState.primary().equals(pending.position())
                    || !pathState.primaryBlockId().equals(pending.blockId())))) {
            throw new IllegalArgumentException("mine primary/source receipt phase mismatch");
        }
        return new MineBlockRecoveryAdapter.RestartSpec(
                target, maximum, maximum - mutated, radius / 1000.0, timeout / 1000.0,
                containers, climb, checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget(), credited, pending,
                pathState, supportsAuthorized(contract));
    }

    /** The phase in a saved step, compact or not. */
    static String phase(RecoveryCheckpoint checkpoint) {
        return LiveTaskRecoverySupport.token(expandParameters(checkpoint.state()), "local_phase");
    }

    /** Only where there are any, and in a field that exists: a checkpoint has no room for another one. */
    private static String lossesToken(MineBlockTask task) {
        return task.minedNoDrops() + task.lostDrops() == 0 ? ""
                : "," + countToken(task.minedNoDrops()) + "," + countToken(task.lostDrops());
    }

    private static MineBlockTask task(
            MineBlockRecoveryAdapter.RestartSpec spec,
            int maximumBlocks,
            ReconstructionRequest request) {
        Map<String, TypedValue> state = expandParameters(request.persistedCheckpoint().state());
        return new MineBlockTask(
                new MineBlockParams(
                        spec.targetBlockToken(), maximumBlocks, spec.radius(),
                        spec.timeoutSeconds(), spec.toolAcquireMaximumContainers(),
                        spec.toolAcquireClimbBudget(), MineBlockStepFactory.countNamed(request.frozenStep().args())),
                request.context().runState(),
                request.context().reservations(),
                spec.maximumBlocks(),
                spec.maximumBlocks() - spec.remainingBlocks(),
                spec.priorCreditedUnits(),
                spec.pendingHarvest(),
                spec.hardDeadlineEpochMs(),
                spec.remainingActiveTickBudget()).restorePathMaterials(
                        spec.pathMaterials(), spec.pathMaterialsAuthorized())
                .restoreLosses(loss(state, "no_drops"), loss(state, "lost_drops"));
    }

    private static int loss(Map<String, TypedValue> state, String key) {
        return state.containsKey(key) ? Math.toIntExact(LiveTaskRecoverySupport.count(state, key)) : 0;
    }

    static void encodePathState(Map<String, TypedValue> values,
            MineBlockRecoveryAdapter.PathCheckpoint path) {
        values.put("mine_checkpoint_version", new TypedValue.CountValue(MineBlockRecoveryAdapter.CHECKPOINT_VERSION));
        if (path == null) path = new MineBlockRecoveryAdapter.PathCheckpoint(null, null, null, 0, 0, 0, 0, null);
        List<String> counters = new ArrayList<>(List.of(countToken(path.generation()), countToken(path.excursions()),
                countToken(path.acquired()), countToken(path.excavated())));
        if (path.primary() != null) {
            values.put("path_primary", path.primary());
            values.put("path_primary_block", new TypedValue.TokenValue(path.primaryBlockId()));
            values.put("path_origin", path.origin());
        }
        var material = path.acquisition();
        if (material != null) {
            counters.addAll(List.of(countToken(material.targetStock()), countToken(material.quota()),
                    countToken(material.acquired()), countToken(material.excavated()),
                    countToken(material.candidates()), Long.toString(material.startedEpochMs()),
                    Boolean.toString(material.returning())));
            var source = material.pending();
            if (source != null) {
                values.put("material_source", source.position());
                values.put("material_source_block", new TypedValue.TokenValue(source.blockId()));
                values.put("material_source_item", new TypedValue.TokenValue(source.itemId()));
                counters.addAll(List.of(countToken(source.inventoryBefore()), Boolean.toString(source.broken()),
                        Long.toString(source.deadlineEpochMs())));
            }
        }
        // At most 14 bounded scalars (103 ASCII bytes at current domain caps); identities stay typed.
        values.put("path_counts", new TypedValue.TokenValue(String.join(",", counters)));
    }

    private static final List<String> PARAMETER_COUNTS = List.of(
            "maximum_blocks", "radius_milli", "timeout_millis", "tool_containers", "tool_climb");
    private static final List<String> PATH_COUNTS = List.of(
            "path_generation", "path_excursions", "path_acquired", "path_excavated");
    private static final List<String> MATERIAL_COUNTS = List.of(
            "material_target", "material_quota", "material_acquired", "material_excavated", "material_candidates");

    private static String countToken(long value) {
        return Long.toString(new TypedValue.CountValue(value).value());
    }

    private static long canonicalLong(String value) {
        long parsed = Long.parseLong(value);
        if (!Long.toString(parsed).equals(value)) throw new IllegalArgumentException("noncanonical mine number");
        return parsed;
    }

    private static TypedValue.BooleanValue canonicalBoolean(String value) {
        if (!"true".equals(value) && !"false".equals(value)) {
            throw new IllegalArgumentException("invalid compact mine boolean");
        }
        return new TypedValue.BooleanValue(Boolean.parseBoolean(value));
    }

    private static void requireCompactVersion(Map<String, TypedValue> state) {
        if (!new TypedValue.CountValue(MineBlockRecoveryAdapter.CHECKPOINT_VERSION)
                .equals(state.get("mine_checkpoint_version"))) {
            throw new IllegalArgumentException("compact mine state requires version two");
        }
    }

    private static Map<String, TypedValue> expandParameters(Map<String, TypedValue> original) {
        if (!original.containsKey("mine_parameters")) return original; // Version 1 and earlier expanded v2.
        requireCompactVersion(original);
        if (PARAMETER_COUNTS.stream().anyMatch(original::containsKey) || original.containsKey("local_phase")) {
            throw new IllegalArgumentException("mixed compact and expanded mine parameters");
        }
        String[] fields = LiveTaskRecoverySupport.token(original, "mine_parameters").split(",", -1);
        if (fields.length != 6 && fields.length != 8) {
            throw new IllegalArgumentException("partial compact mine parameters");
        }
        Map<String, TypedValue> expanded = new LinkedHashMap<>(original);
        expanded.remove("mine_parameters");
        for (int i = 0; i < PARAMETER_COUNTS.size(); i++) {
            expanded.put(PARAMETER_COUNTS.get(i), new TypedValue.CountValue(canonicalLong(fields[i])));
        }
        expanded.put("local_phase", new TypedValue.TokenValue(
                com.player2.playerengine.agentic.resume.RecoverySchema.requireToken(fields[5], "mine phase")));
        if (fields.length == 8) {
            expanded.put("no_drops", new TypedValue.CountValue(canonicalLong(fields[6])));
            expanded.put("lost_drops", new TypedValue.CountValue(canonicalLong(fields[7])));
        }
        return expanded;
    }

    private static Map<String, TypedValue> expandPathCounts(Map<String, TypedValue> original) {
        if (!original.containsKey("path_counts")) return original; // Preserve readable old-v2 checkpoints.
        requireCompactVersion(original);
        List<String> expandedOnly = new ArrayList<>(PATH_COUNTS);
        expandedOnly.addAll(MATERIAL_COUNTS);
        expandedOnly.addAll(List.of("material_started", "material_returning",
                "material_source_inventory", "material_source_broken", "material_source_deadline"));
        if (expandedOnly.stream().anyMatch(original::containsKey)) {
            throw new IllegalArgumentException("mixed compact and expanded mine counters");
        }
        String[] fields = LiveTaskRecoverySupport.token(original, "path_counts").split(",", -1);
        if (fields.length != 4 && fields.length != 11 && fields.length != 14) {
            throw new IllegalArgumentException("partial compact mine counters");
        }
        Map<String, TypedValue> expanded = new LinkedHashMap<>(original);
        expanded.remove("path_counts");
        for (int i = 0; i < PATH_COUNTS.size(); i++) {
            expanded.put(PATH_COUNTS.get(i), new TypedValue.CountValue(canonicalLong(fields[i])));
        }
        if (fields.length >= 11) {
            for (int i = 0; i < MATERIAL_COUNTS.size(); i++) {
                expanded.put(MATERIAL_COUNTS.get(i), new TypedValue.CountValue(canonicalLong(fields[4 + i])));
            }
            expanded.put("material_started", new TypedValue.TokenValue(Long.toString(canonicalLong(fields[9]))));
            expanded.put("material_returning", canonicalBoolean(fields[10]));
        }
        if (fields.length == 14) {
            expanded.put("material_source_inventory", new TypedValue.CountValue(canonicalLong(fields[11])));
            expanded.put("material_source_broken", canonicalBoolean(fields[12]));
            expanded.put("material_source_deadline", new TypedValue.TokenValue(Long.toString(canonicalLong(fields[13]))));
        }
        return expanded;
    }

    static MineBlockRecoveryAdapter.PathCheckpoint decodePathState(Map<String, TypedValue> saved,
            boolean authorized) {
        Map<String, TypedValue> state = expandPathCounts(saved);
        int version = state.containsKey("mine_checkpoint_version")
                ? Math.toIntExact(LiveTaskRecoverySupport.count(state, "mine_checkpoint_version")) : 1;
        if (version < 1 || version > MineBlockRecoveryAdapter.CHECKPOINT_VERSION) {
            throw new IllegalArgumentException("unsupported mine checkpoint version");
        }
        if (version == 1) {
            if (state.keySet().stream().anyMatch(key -> key.startsWith("path_") || key.startsWith("material_"))) {
                throw new IllegalArgumentException("legacy mine carries unknown support state");
            }
            return null;
        }
        MineBlockRecoveryAdapter.MaterialAcquisition material = null;
        if (state.containsKey("material_target")) {
            if (!authorized) throw new IllegalArgumentException("mine path material contract not authorized");
            MineBlockRecoveryAdapter.SourceReceipt source = null;
            if (!state.containsKey("material_source") && state.keySet().stream()
                    .anyMatch(key -> key.startsWith("material_source_"))) {
                throw new IllegalArgumentException("partial support source receipt");
            }
            if (state.containsKey("material_source")) {
                source = new MineBlockRecoveryAdapter.SourceReceipt(
                        LiveTaskRecoverySupport.coordinate(state, "material_source"),
                        LiveTaskRecoverySupport.token(state, "material_source_block"),
                        LiveTaskRecoverySupport.token(state, "material_source_item"),
                        Math.toIntExact(LiveTaskRecoverySupport.count(state, "material_source_inventory")),
                        booleanValue(state, "material_source_broken"),
                        Long.parseLong(LiveTaskRecoverySupport.token(state, "material_source_deadline")));
            }
            material = new MineBlockRecoveryAdapter.MaterialAcquisition(
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "material_target")),
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "material_quota")),
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "material_acquired")),
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "material_excavated")),
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "material_candidates")),
                    Long.parseLong(LiveTaskRecoverySupport.token(state, "material_started")),
                    booleanValue(state, "material_returning"), source);
        } else if (state.keySet().stream().anyMatch(key -> key.startsWith("material_"))) {
            throw new IllegalArgumentException("partial support acquisition state");
        }
        boolean frozen = state.containsKey("path_primary");
        if (!frozen && (state.containsKey("path_primary_block") || state.containsKey("path_origin"))) {
            throw new IllegalArgumentException("partial frozen mine target");
        }
        return new MineBlockRecoveryAdapter.PathCheckpoint(
                frozen ? LiveTaskRecoverySupport.coordinate(state, "path_primary") : null,
                frozen ? LiveTaskRecoverySupport.token(state, "path_primary_block") : null,
                frozen ? LiveTaskRecoverySupport.coordinate(state, "path_origin") : null,
                Math.toIntExact(LiveTaskRecoverySupport.count(state, "path_generation")),
                Math.toIntExact(LiveTaskRecoverySupport.count(state, "path_excursions")),
                Math.toIntExact(LiveTaskRecoverySupport.count(state, "path_acquired")),
                Math.toIntExact(LiveTaskRecoverySupport.count(state, "path_excavated")), material);
    }

    private static boolean booleanValue(Map<String, TypedValue> state, String key) {
        if (!(state.get(key) instanceof TypedValue.BooleanValue value)) {
            throw new IllegalArgumentException("missing typed support boolean");
        }
        return value.value();
    }

    static boolean supportsAuthorized(StepRecoveryContract contract) {
        return contract.codecVersion() == 2
                && new TypedValue.TokenValue("soft_support_v1").equals(contract.canonicalArgs().get("path_material_policy"))
                && new TypedValue.CountValue(MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_MUTATIONS)
                        .equals(contract.canonicalArgs().get("path_material_mutation_limit"));
    }

    private static String identity(MineBlockRecoveryAdapter.Checkpoint checkpoint) {
        return identity(checkpoint.targetBlockToken(), checkpoint.maximumBlocks(),
                checkpoint.radiusMilliBlocks(), checkpoint.timeoutMillis(),
                checkpoint.toolAcquireMaximumContainers(), checkpoint.toolAcquireClimbBudget());
    }

    private static String identity(
            String target, int maximum, long radius, long timeout, int containers, int climb) {
        return LiveTaskRecoverySupport.digest(
                "mine_block", target, Integer.toString(maximum), Long.toString(radius),
                Long.toString(timeout), Integer.toString(containers), Integer.toString(climb));
    }

    private static boolean isSettledMutation(HarvestReceipt receipt) {
        return receipt.status() == HarvestStatus.CREDITED
                || receipt.status() == HarvestStatus.NO_OUTPUT_WRONG_TOOL
                || receipt.status() == HarvestStatus.NO_OUTPUT_SEEN
                || receipt.status() == HarvestStatus.LOST_OUTPUT;
    }
}
