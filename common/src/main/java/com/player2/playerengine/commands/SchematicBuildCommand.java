package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.RecoveryBudgetPolicy;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildAdmissionResult;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildAdmissionRequest;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildReconstructionAuthority;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask;
import com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogService;
import com.player2.playerengine.schematics.SchematicLookupEpisode;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildSiteAuthorityStore;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildSiteSelectionCodec;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildSiteSelector;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.PlaceSchematicUnitTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicScaffoldFeasibility;
import com.player2.playerengine.tasks.construction.schematic.SchematicTemporaryStorageCheckpointStore;
import com.player2.playerengine.tasks.construction.schematic.TemporaryStorageRuntime;
import com.player2.playerengine.tasks.construction.schematic.SchematicFaultPoint;
import com.player2.playerengine.tasks.construction.schematic.SchematicFeedback;
import com.player2.playerengine.tasks.construction.schematic.VanillaPlacementRecipeResolver;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;
import java.nio.charset.StandardCharsets;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/** Selects one reviewed local schematic and launches its durable new-build root. */
public final class SchematicBuildCommand extends Command {
    /**
     * The manager keeps one factory per catalog generation.  Keep that factory identity stable
     * across concurrent commands while the per-operation binding carries the already-frozen
     * command/site authority.  A retained ticket with no live binding fails closed rather than
     * selecting a new site or synthesizing a plan.
     */
    private static final ConcurrentMap<UUID, ProductionBinding> PRODUCTION_BINDINGS =
            new ConcurrentHashMap<>();
    private static final SchematicBuildRecoveryTask.TaskFactory PRODUCTION_FACTORY =
            SchematicBuildCommand::createProductionTask;
    public static final String LOOKUP_RETRY_GUIDANCE =
            "keep exact x/y/z/facing, the player's exact structure noun/type and stated constraints; "
                    + "change only optional non-noun catalog terms; never replace the noun or emit a catalog ID";

    /** Installs the identity-stable recovery factory before any command can admit a root. */
    public static void onServerStarted(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        var registration = TaskChainRecoveryRuntimeManager
                .registerSchematicTaskFactoryAtServerStart(
                        server,
                        SchematicBuildRecoveryTask.FactoryKey.canonical(),
                        PRODUCTION_FACTORY,
                        new ProductionReconstructionAuthority(
                                SchematicBuildSiteAuthorityStore.forServer(server)));
        if (!registration.accepted()) {
            throw new IllegalStateException("schematic recovery factory registration failed");
        }
    }

    public SchematicBuildCommand() throws CommandException {
        super(
                "build",
                "Build one strictly reviewed, locally packaged schematic matching the thing the player asked"
                        + " to build. The `what` value must keep the player's exact structure noun/type unchanged"
                        + " and preserve stated constraints. Change only optional non-noun catalog terms; room,"
                        + " alcove, design, layout, and dimensions cannot replace the structure noun. Never emit"
                        + " a catalog ID. Catalog misses retry automatically with only those optional terms"
                        + " changed, up to the bounded limit before consulting the player. The command"
                        + " requires integer world x/y/z for the exact blueprint origin (relative zero) and"
                        + " facing north/east/south/west for the schematic front's world compass direction. You choose"
                        + " them explicitly and keep them unchanged on every catalog retry. It never searches"
                        + " nearby, uses the companion position/facing, or snaps Y to the surface. It clears exact"
                        + " breakable terrain conflicts with suitable survival tools, accounts for materials"
                        + " unless Free Building is enabled, records the unfinished build in EllieGPS before"
                        + " mutation, and resumes safely after temporary scheduler interruptions. It does not"
                        + " accept relative coordinates, paths, downloads, arbitrary files, or uncatalogued"
                        + " freeform designs. The AI alone chooses the site; code checks syntax and attempts"
                        + " construction there without site eligibility or predicted-physics checks. Use"
                        + " repair_structure for a saved build. Entity-blocked placement waits and retries;"
                        + " after waiting, this operation may attempt one nonlethal bare-handed nudge of a"
                        + " blocking mob. It never attacks players, uses a weapon, or repeats the nudge.",
                new Arg<>(Integer.class, "x"),
                new Arg<>(Integer.class, "y"),
                new Arg<>(Integer.class, "z"),
                new Arg<>(String.class, "facing"),
                new Arg<>(String.class, "what"));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        SchematicCatalogService catalog = PlayerEngine.getSchematicCatalog();
        if (catalog.state() != SchematicCatalogService.CatalogState.AVAILABLE) {
            fail(mod, "command.playerengine.build.catalog_unavailable",
                    "the reviewed building catalog is unavailable; no build was started");
            return;
        }

        SchematicLookupEpisode episode = ConversationManager.getOrCreateEventQueueData(mod)
                .schematicLookupEpisode();
        BuildRequest buildRequest = parseBuildRequestOrReportFailure(parser, episode,
                attempt -> failLookupExhausted(mod, attempt),
                attempt -> fail(mod, "command.playerengine.build.invalid_arguments", lookupRetryGuidance(attempt)
                        + "; required: integer x y z each from -30000000 to 30000000, cardinal facing, quoted what; no build started"));
        if (buildRequest == null) return;
        String request = buildRequest.what();
        SchematicLookupEpisode.Attempt attempt = episode.begin(request, buildRequest.target());
        switch (attempt.decision()) {
            case TARGET_CHANGED -> {
                fail(mod, "command.playerengine.build.target_changed",
                        lookupRetryGuidance(attempt)
                                + "; target changed during catalog retry; no build started; automatic attempt "
                                + attempt.totalAttemptsUsed() + "/" + SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS);
                return;
            }
            case INVALID_REQUEST -> {
                fail(mod, "command.playerengine.build.invalid_request",
                        invalidLookupModelFeedback(attempt));
                return;
            }
            case NON_MATERIAL_REWORD -> {
                mod.reportAgenticProgress(Component.translatable(
                        "command.playerengine.build.reword_not_material", attempt.retriesLeft()), true);
                finishWithError(nonMaterialLookupModelFeedback(attempt));
                return;
            }
            case EXHAUSTED -> {
                failLookupExhausted(mod, attempt);
                return;
            }
            case SEARCH -> {
                // Search below from the raw request only; neither the result nor feedback retains it.
            }
        }

        SchematicCatalogService.MatchResult matched = catalog.match(request);
        if (matched.kind() == SchematicCatalogService.MatchKind.UNAVAILABLE) {
            fail(mod, "command.playerengine.build.catalog_unavailable",
                    "the reviewed building catalog is unavailable; no build was started");
            return;
        }
        if (!matched.matched()) {
            if (attempt.finalAllowedSearch()) {
                failLookupExhausted(mod, attempt);
            } else {
                String key = matched.kind() == SchematicCatalogService.MatchKind.AMBIGUOUS
                        ? "command.playerengine.build.ambiguous"
                        : "command.playerengine.build.no_match";
                mod.reportAgenticProgress(Component.translatable(
                        key, attempt.retriesUsed(), attempt.retriesLeft()), true);
                finishWithError(noMatchLookupModelFeedback(matched.kind(), attempt));
            }
            return;
        }

        // A unique catalog match ends lookup immediately. Durable admission and execution are
        // downstream failures of this build, not lookup misses that should consume another retry.
        episode.reset();
        SchematicCatalogEntry entry = matched.entry();
        ServerLevel level = mod.getWorld();
        EllieGPSAccess access = resolveAccess(mod, level);
        if (access == null) return;

        SchematicLookupEpisode.BuildTarget target = buildRequest.target();
        SchematicBuildSiteSelector.Selection site = SchematicBuildSiteSelector.inspectBuildCandidate(
                level, access, entry, new BlockPos(target.x(), target.y(), target.z()),
                SchematicBuildSiteSelector.rotationForFacing(target.facing()));
        if (!site.selected()) {
            mod.reportAgenticProgress(SchematicFeedback.siteRejectedBuildPlayer(entry, site), true);
            finishWithError(SchematicFeedback.siteRejectedModel(site, false));
            return;
        }

        Player2ServerRuntimeConfig settings = Player2ServerConfigHolder.get();
        SchematicBuildTask.BuildPolicy policy = productionPolicy(
                level,
                settings.isFreeBuilding(),
                settings.isIgnoreBuildReach(),
                PlayerPlacedBlockStore.get(),
                false);

        mod.reportAgenticProgress(SchematicFeedback.selectedBuildPlayer(entry), true);
        AiConversationFeedback.deferInfo(mod, SchematicFeedback.selectedBuildModel(entry));
        AtomicReference<SchematicBuildTask> taskRef = new AtomicReference<>();
        SchematicBuildAdmissionResult admission = admitProduction(
                mod, level, entry, SchematicBuildTask.OperationMode.NEW_BUILD,
                site, null,
                WaypointTypes.IN_PROGRESS_BUILD, null, policy, taskRef,
                (success, reason) -> {
                    SchematicBuildTask task = taskRef.get();
                    if (task != null) task.acknowledgeDurableTerminalSettlement();
                    SchematicBuildOutcome outcome = terminalOutcomeForCallback(
                            task == null ? null : task.outcome().orElse(null));
                    episode.reset();
                    if (outcome != null) {
                        finishFromOutcome(mod, entry, outcome);
                        return;
                    }
                    if (!success) {
                        finishWithError(isPreExecutionAdmissionFailure(reason)
                                ? admissionModelFeedback("build", reason)
                                : reason);
                        return;
                    }
                    finishFromOutcome(mod, entry, null);
                });
        if (!admission.accepted()) {
            episode.reset();
            reportAdmissionRejected(mod, "build", admission);
            finishWithError(admissionModelFeedback("build", admission));
        }
    }

    @Override
    public String feedbackLabel(String executedLine) {
        return "@build";
    }

    private void failLookupExhausted(PlayerEngineController mod, SchematicLookupEpisode.Attempt attempt) {
        mod.reportAgenticProgress(lookupExhaustionPlayerFeedback(attempt), true);
        finishWithError(lookupExhaustionModelFeedback(attempt));
    }

    static Component lookupExhaustionPlayerFeedback(SchematicLookupEpisode.Attempt attempt) {
        return attempt != null && attempt.totalAttemptCapReached()
                ? Component.translatable("command.playerengine.build.automatic_attempts_exhausted",
                        attempt.totalAttemptsUsed())
                : Component.translatable("command.playerengine.build.retries_exhausted");
    }

    static String lookupExhaustionModelFeedback(SchematicLookupEpisode.Attempt attempt) {
        if (attempt != null && attempt.totalAttemptCapReached()) {
            return "the bounded automatic @build attempt cap was reached ("
                    + attempt.totalAttemptsUsed() + " of "
                    + SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS
                    + "); stop issuing @build and consult the player before proceeding; no build was started";
        }
        return "no reviewed schematic matched after three material retries; stop issuing @build and consult "
                + "the player before proceeding; no build was started";
    }

    static void reportAdmissionRejected(
            PlayerEngineController mod, String operation, SchematicBuildAdmissionResult admission) {
        String action = "repair".equals(operation) ? "repair" : "build";
        PlayerEngine.LOGGER.warn("Schematic {} admission rejected (operation {}, stage {})",
                action, admission.operationId(), admission.reasonToken());
        mod.reportAgenticProgress(Component.translatable(
                "command.playerengine.schematic.admission_rejected", admission.reasonToken()), true);
    }

    static boolean isPreExecutionAdmissionFailure(String reason) {
        return SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON.equals(reason);
    }

    static SchematicBuildOutcome terminalOutcomeForCallback(SchematicBuildOutcome outcome) {
        return outcome != null && outcome.terminal() ? outcome : null;
    }

    static String admissionModelFeedback(
            String operation, SchematicBuildAdmissionResult admission) {
        return admissionModelFeedback(operation, admission.reasonToken());
    }

    static String admissionModelFeedback(String operation, String reasonToken) {
        String action = "repair".equals(operation) ? "repair" : "build";
        String materialStatus = isPreExecutionAdmissionFailure(reasonToken)
                ? "; this failure did not establish a material shortage" : "";
        return "durable schematic admission was rejected at stage " + reasonToken
                + "; no " + action + " was started and no world changes were made"
                + materialStatus;
    }

    static String invalidLookupModelFeedback(SchematicLookupEpisode.Attempt attempt) {
        return lookupRetryGuidance(attempt)
                + "; invalid description; automatic attempt "
                + attempt.totalAttemptsUsed() + " of " + SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS + " used";
    }

    static String nonMaterialLookupModelFeedback(SchematicLookupEpisode.Attempt attempt) {
        return lookupRetryGuidance(attempt)
                + "; non-material repeat; no material retry consumed; "
                + "automatic attempt " + attempt.totalAttemptsUsed() + " of "
                + SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS + " used; " + attempt.retriesLeft()
                + " material retries remain";
    }

    static String noMatchLookupModelFeedback(
            SchematicCatalogService.MatchKind kind, SchematicLookupEpisode.Attempt attempt) {
        String result = kind == SchematicCatalogService.MatchKind.AMBIGUOUS
                ? "more than one reviewed schematic matched"
                : "no reviewed schematic uniquely matched";
        return lookupRetryGuidance(attempt) + "; " + result
                + "; " + attempt.retriesUsed()
                + "/3 retries used; " + attempt.retriesLeft() + " remain; automatic attempt "
                + attempt.totalAttemptsUsed() + "/" + SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS;
    }

    public static String lookupRetryGuidance(SchematicLookupEpisode.Attempt attempt) {
        String prefix = attempt.target() == null ? "@build <x> <y> <z> <facing>"
                : attempt.target().commandPrefix();
        return "retry " + prefix + " \"<what>\" without asking the player; " + LOOKUP_RETRY_GUIDANCE;
    }

    static boolean validRequest(String request) {
        if (request == null || request.isBlank()) return false;
        return request.codePointCount(0, request.length()) <= SchematicLookupEpisode.MAX_QUERY_CODE_POINTS
                && request.getBytes(StandardCharsets.UTF_8).length
                <= SchematicLookupEpisode.MAX_QUERY_UTF8_BYTES;
    }

    record BuildRequest(SchematicLookupEpisode.BuildTarget target, String what) {}

    static BuildRequest parseBuildRequestOrReportFailure(
            ArgParser parser, SchematicLookupEpisode episode,
            java.util.function.Consumer<SchematicLookupEpisode.Attempt> onExhausted,
            java.util.function.Consumer<SchematicLookupEpisode.Attempt> onInvalidArguments) {
        try {
            return parseBuildRequest(parser);
        } catch (CommandException invalid) {
            SchematicLookupEpisode.Attempt attempt = episode.begin(null, null);
            if (attempt.decision() == SchematicLookupEpisode.Decision.EXHAUSTED) {
                onExhausted.accept(attempt);
            } else {
                onInvalidArguments.accept(attempt);
            }
            return null;
        }
    }

    static BuildRequest parseBuildRequest(ArgParser parser) throws CommandException {
        try {
            if (parser.getArgUnits().length != 5) {
                throw new IllegalArgumentException("five explicit arguments required");
            }
            int x = parser.get(Integer.class);
            int y = parser.get(Integer.class);
            int z = parser.get(Integer.class);
            long bound = SchematicBuildSiteSelectionCodec.MAX_ABSOLUTE_COORDINATE;
            if (Math.abs((long) x) > bound || Math.abs((long) y) > bound || Math.abs((long) z) > bound) {
                throw new IllegalArgumentException("coordinates outside supported numeric range");
            }
            String facing = parser.get(String.class);
            String what = parser.get(String.class);
            String rawWhat = parser.getArgUnits()[4];
            if (rawWhat.length() < 2 || !rawWhat.startsWith("\"") || !rawWhat.endsWith("\"")) {
                throw new IllegalArgumentException("quoted description required");
            }
            return new BuildRequest(new SchematicLookupEpisode.BuildTarget(x, y, z, facing), what);
        } catch (CommandException | IllegalArgumentException invalid) {
            // Parser failures can contain the raw argument; never forward that text to either audience.
            throw new CommandException("invalid explicit build arguments", CommandFailureCode.INVALID_ARGUMENT);
        }
    }

    /** Keeps the unchanged repair_structure command's free-form description parser available. */
    static String joinedRequest(ArgParser parser) {
        String[] units = parser.getArgUnits();
        return units.length == 0 ? "" : String.join(" ", units).trim();
    }

    static SchematicBuildTask.BuildPolicy productionPolicy(
            ServerLevel level,
            boolean freeBuilding,
            boolean ignoreBuildReach,
            PlayerPlacedBlockStore store,
            boolean rejectSoftProtection) {
        String dimension = level.dimension().location().toString();
        long deadline = System.currentTimeMillis() + 10L * 60_000L;
        SchematicBuildTask.DurableAuthorityCheckpointStore checkpoints =
                new SchematicBuildTask.DurableAuthorityCheckpointStore();
        return new SchematicBuildTask.BuildPolicy(
                freeBuilding,
                ignoreBuildReach,
                true,
                deadline,
                SchematicBuildTask.DEFAULT_ACTIVE_TICK_BUDGET,
                8,
                8,
                position -> {
                    if (store == null) return true;
                    PlayerPlacedBlockStore.ProtectionLevel protection =
                            store.protectionLevel(dimension, position);
                    return protection == PlayerPlacedBlockStore.ProtectionLevel.HARD
                            || rejectSoftProtection
                            && protection == PlayerPlacedBlockStore.ProtectionLevel.SOFT;
                },
                ignored -> false,
                checkpoints,
                SchematicBuildTask.FinalizedProtection.NONE,
                registryPayloadRuntime(),
                null);
    }

    /**
     * Resolve the reviewed 1.20.1 adapter registry at the live block-entity boundary.  Inventory
     * payloads deliberately remain behind the content-runtime seam: the generic adapter must never
     * load a shulker/pot payload without receipt-bearing custody and the atomic pot gate.  Safe
     * metadata adapters can use the existing production bridge immediately, so production does not
     * silently fall back to PayloadRuntime.NONE when that registry is available.
     */
    private static PlaceSchematicUnitTask.PayloadRuntime registryPayloadRuntime() {
        return new PlaceSchematicUnitTask.PayloadRuntime() {
            @Override
            public boolean matches(BlockEntityPayloadBridge.Payload expected,
                                   net.minecraft.world.level.block.entity.BlockEntity live) {
                if (expected == null) return true;
                BlockEntityPayloadBridge.Adapter adapter = BlockEntityPayloadBridge.adapterFor(
                        expected.blockEntityId()).orElse(null);
                if (adapter == null || live == null || !BlockEntityPayloadBridge.safe(adapter, expected)
                        || requiresContentSettlement(expected)) return false;
                try {
                    return BlockEntityPayloadBridge.verify(adapter, live, expected);
                } catch (RuntimeException unavailable) {
                    return false;
                }
            }

            @Override
            public boolean applyAndVerify(BlockEntityPayloadBridge.Payload expected,
                                          net.minecraft.world.level.block.entity.BlockEntity live) {
                if (expected == null) return true;
                BlockEntityPayloadBridge.Adapter adapter = BlockEntityPayloadBridge.adapterFor(
                        expected.blockEntityId()).orElse(null);
                if (adapter == null || live == null || !BlockEntityPayloadBridge.safe(adapter, expected)
                        || requiresContentSettlement(expected)) return false;
                try {
                    BlockEntityPayloadBridge.ApplyResult applied =
                            BlockEntityPayloadBridge.applyWithResult(adapter, live, expected);
                    live.setChanged();
                    return applied.changed() && BlockEntityPayloadBridge.verify(adapter, live, expected);
                } catch (RuntimeException unavailable) {
                    return false;
                }
            }

            @Override
            public BlockEntityPayloadBridge.Payload rotate(
                BlockEntityPayloadBridge.Payload payload, String rotationToken) {
                if (payload == null) return null;
                return BlockEntityPayloadBridge.rotate(payload,
                        SchematicBlueprint.CardinalRotation.valueOf(
                                rotationToken.toUpperCase(java.util.Locale.ROOT)));
            }

            private boolean requiresContentSettlement(BlockEntityPayloadBridge.Payload payload) {
                return payload.safetyClass()
                        == BlockEntityPayloadBridge.SafetyClass.PAID_INVENTORY_CONTENTS
                        || "minecraft:decorated_pot".equals(payload.blockEntityId());
            }
        };
    }

    /**
     * Shared command admission for build and repair.  The manager owns the durable ticket,
     * claim-backed reservation authority, checkpoint fence, and terminal callback; this method only
     * supplies the already-frozen catalog/site contract and the task factory for that exact root.
     */
    static SchematicBuildAdmissionResult admitProduction(
            PlayerEngineController mod,
            ServerLevel level,
            SchematicCatalogEntry entry,
            SchematicBuildTask.OperationMode mode,
            SchematicBuildSiteSelector.Selection site,
            SchematicCatalogEntry.RevisionKey expectedRevision,
            String waypointType,
            String savedWaypointId,
            SchematicBuildTask.BuildPolicy basePolicy,
            AtomicReference<SchematicBuildTask> taskRef,
            BiConsumer<Boolean, String> onTerminal) {
        UUID operationId = RecoveryIds.newOperationId();
        if (mod == null || level == null || entry == null || site == null || !site.selected()
                || basePolicy == null || taskRef == null || onTerminal == null) {
            return SchematicBuildAdmissionResult.rejected(operationId, "invalid_command_context");
        }
        SchematicScaffoldFeasibility.Plan frozenSitePlan = site.scaffoldPlan();
        if (!frozenSitePlan.feasible()) {
            return SchematicBuildAdmissionResult.rejected(operationId, "site_plan_not_feasible");
        }
        BlockPos origin = site.origin();
        String rotationToken = site.rotationToken();
        if (origin == null || rotationToken == null) {
            return SchematicBuildAdmissionResult.rejected(
                    operationId, "site_origin_or_rotation_unavailable");
        }
        String dimension = level.dimension().location().toString();
        String normalizedRotation = rotationToken.toLowerCase(java.util.Locale.ROOT);
        final com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.CardinalRotation
                cardinalRotation;
        try {
            cardinalRotation = com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                    .CardinalRotation.valueOf(rotationToken.toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException invalidRotation) {
            return SchematicBuildAdmissionResult.rejected(operationId, "site_rotation_invalid");
        }
        BlockPos navigationAnchor = origin.offset(SchematicBuildTask.rotate(
                new BlockPos(entry.navigationAnchor().x(), entry.navigationAnchor().y(),
                        entry.navigationAnchor().z()), rotationToken));
        String actualWaypointId = WaypointRecord.idFor(dimension, navigationAnchor);
        if (savedWaypointId != null && !savedWaypointId.equals(actualWaypointId)) {
            return SchematicBuildAdmissionResult.rejected(
                    operationId, "saved_waypoint_identity_mismatch");
        }
        String contractWaypointId = "waypoint_" + RecoveryIds.semanticId(
                "playerengine:schematic_waypoint", actualWaypointId).toString().replace("-", "");

        // The preview is read-only.  It freezes the same oriented fingerprint/dimensions that every
        // factory-created root will recompute from the catalog entry and selected rotation.
        final SchematicBuildTask preview;
        try {
            preview = new SchematicBuildTask(
                    mod, entry, mode, origin, rotationToken, basePolicy, ignored -> {},
                    SchematicFaultPoint.Injector.NONE, expectedRevision);
        } catch (RuntimeException invalidEntry) {
            return SchematicBuildAdmissionResult.rejected(operationId, "schematic_preview_rejected");
        }
        String generation = PlayerEngine.getSchematicCatalog().generation();
        if (generation == null || generation.isBlank()) {
            return SchematicBuildAdmissionResult.rejected(
                    operationId, "catalog_generation_unavailable");
        }
        String policyAuthority = VanillaPlacementRecipeResolver.loadedPolicyAuthoritySha256()
                .orElse(null);
        if (policyAuthority == null) {
            return SchematicBuildAdmissionResult.rejected(
                    operationId, "placement_policy_unavailable");
        }
        SchematicBuildSiteSelectionCodec.Authority siteAuthority =
                mode == SchematicBuildTask.OperationMode.NEW_BUILD
                ? SchematicBuildSiteSelectionCodec.Authority.freeze(
                        site, entry, policyAuthority, preview.orientedHash(), basePolicy.freeBuilding())
                : new VanillaPlacementRecipeResolver().issueSiteAuthority(
                        operationId, site, entry, preview.orientedHash(), level, mod.getEntity(),
                        basePolicy.freeBuilding(),
                        position -> ChunkReadiness.isReady(level, position),
                        position -> ChunkReadiness.isReady(level, position)
                                && !basePolicy.hardProtected().test(position))
                        .orElse(null);
        if (siteAuthority == null
                || !policyAuthority.equals(siteAuthority.identity().policyAuthorityToken())) {
            return SchematicBuildAdmissionResult.rejected(operationId, "site_authority_rejected");
        }
        SchematicBuildSiteAuthorityStore.Reference siteReference;
        try {
            SchematicBuildSiteAuthorityStore store =
                    SchematicBuildSiteAuthorityStore.forServer(level.getServer());
            SchematicBuildSiteAuthorityStore.Key key =
                    SchematicBuildSiteAuthorityStore.Key.forAuthority(
                            operationId, generation, siteAuthority, entry, preview.orientedHash());
            siteReference = store.persist(key, siteAuthority, entry, preview.orientedHash());
        } catch (Exception unavailable) {
            return SchematicBuildAdmissionResult.rejected(
                    operationId, "site_authority_persist_failed");
        }
        final SchematicBuildRecoveryContract.FrozenSpec frozen;
        try {
            frozen = new SchematicBuildRecoveryContract.FrozenSpec(
                    mode == SchematicBuildTask.OperationMode.NEW_BUILD ? "new_build" : "manual_repair",
                    generation,
                    entry.payloadSha256(),
                    entry.semanticFingerprintSha256(),
                    preview.orientedHash(),
                    contractWaypointId,
                    waypointType == null ? WaypointTypes.IN_PROGRESS_BUILD : waypointType,
                    dimension,
                    new com.player2.playerengine.agentic.resume.TypedValue.CoordinateValue(
                            dimension, origin.getX(), origin.getY(), origin.getZ()),
                    normalizedRotation,
                    new SchematicBuildRecoveryContract.Dimensions(
                            entry.blueprint().dimensions().rotated(cardinalRotation).width(),
                            entry.blueprint().dimensions().rotated(cardinalRotation).height(),
                            entry.blueprint().dimensions().rotated(cardinalRotation).depth()),
                    basePolicy.freeBuilding(),
                     basePolicy.ignoreBuildReach(),
                     (int) Math.ceil(com.player2.playerengine.tasks.construction.schematic.PlaceSchematicUnitTask.DEFAULT_REACH),
                     basePolicy.allowDirtScaffold(),
                     siteReference.contentDigest());
        } catch (RuntimeException invalidContract) {
            return SchematicBuildAdmissionResult.rejected(operationId, "frozen_contract_rejected");
        }

        UUID executionId = RecoveryIds.newExecutionId();
        UUID completionReceiptId = RecoveryIds.newCompletionReceiptId();
        AgenticStepSpec frozenStep = new AgenticStepSpec(
                SchematicBuildRecoveryContract.STEP_KIND,
                SchematicBuildRecoveryContract.STEP_KIND,
                frozen.canonicalWireArgs(),
                "command_selected_schematic");
        AgenticPlan plan = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                mode == SchematicBuildTask.OperationMode.NEW_BUILD ? "schematic build" : "schematic repair",
                List.of(frozenStep), "command");
        RecoveryBudgetPolicy.FrozenBudget budget = RecoveryBudgetPolicy.freeze(
                plan, System.currentTimeMillis());
        List<ResourceClaim> claims = productionClaims(operationId, entry, frozenSitePlan,
                basePolicy.freeBuilding(), level.registryAccess());
        var contract = SchematicBuildRecoveryContract.step(
                SchematicBuildRecoveryContract.STEP_KIND, frozen, claims, List.of(), List.of(),
                new RetryContract(8, 8, 1L, 20L));
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(
                operationId, executionId, completionReceiptId, List.of(contract), List.of(),
                budget.hardDeadlineEpochMs(), budget.originalActiveTickBudget());
        AgenticRunRegistry.AgenticRunState runState = new AgenticRunRegistry.AgenticRunState(
                operationId.toString(), plan.goalSummary(), "schematic_command");
        AgenticRunRegistry.register(mod.getEntity().getUUID(), runState);
        AgenticExecutionContext context = new AgenticExecutionContext(mod, runState);
        ProductionBinding binding = new ProductionBinding(taskRef);
        PRODUCTION_BINDINGS.put(operationId, binding);
        try {
            TaskChainRecoveryRuntimeManager manager = TaskChainRecoveryRuntimeManager.forServer(
                    level.getServer());
            BiConsumer<Boolean, String> durableTerminal = (success, reason) -> {
                try {
                    onTerminal.accept(success, reason);
                } finally {
                    PRODUCTION_BINDINGS.remove(operationId, binding);
                }
            };
            SchematicBuildAdmissionRequest request = new SchematicBuildAdmissionRequest(
                    mod, plan, context, snapshot, budget, frozen, PRODUCTION_FACTORY, completionReceiptId,
                    RecoveryIds.newAttemptId(), durableTerminal);
            SchematicBuildAdmissionResult admission = manager.acceptDirectSchematicAdmission(request);
            if (!admission.accepted()) {
                PRODUCTION_BINDINGS.remove(operationId, binding);
                AgenticRunRegistry.clear(mod.getEntity().getUUID());
            }
            return admission;
        } catch (RuntimeException rejected) {
            PRODUCTION_BINDINGS.remove(operationId, binding);
            AgenticRunRegistry.clear(mod.getEntity().getUUID());
            return SchematicBuildAdmissionResult.rejected(operationId, "admission_runtime_rejected");
        }
    }

    private static SchematicBuildTask createProductionTask(
            SchematicBuildRecoveryTask.TaskFactoryRequest request) {
        Objects.requireNonNull(request, "request");
        SchematicBuildRecoveryContract.FrozenSpec frozen =
                SchematicBuildRecoveryContract.FrozenSpec.fromContract(request.contract());
        ServerLevel level = request.context().controller().getWorld();
        if (level == null || !frozen.dimensionId().equals(level.dimension().location().toString())) {
            throw new IllegalStateException("schematic recovery world unavailable");
        }
        SchematicTemporaryStorageCheckpointStore storageStore =
                SchematicTemporaryStorageCheckpointStore.forServer(level.getServer());
        SchematicBuildSiteAuthorityStore siteStore =
                SchematicBuildSiteAuthorityStore.forServer(level.getServer());
        List<String> storageState;
        SchematicTemporaryStorageCheckpointStore.TicketReference storageReference = null;
        try {
            TypedValue stored = request.checkpoint().state().get(
                    TemporaryStorageRuntime.STORAGE_SNAPSHOT_OVERLAY_KEY);
            if (stored == null) {
                storageState = List.of();
            } else if (stored instanceof TypedValue.TokenValue token) {
                storageReference = SchematicTemporaryStorageCheckpointStore.TicketReference.parse(
                        token.value());
                if (!request.operationId().equals(storageReference.operationId())) {
                    throw new IllegalStateException("schematic temporary storage identity drift");
                }
                storageState = storageStore.load(storageReference)
                        .orElseThrow(() -> new IllegalStateException(
                                "schematic temporary storage snapshot missing"))
                        .tokens();
            } else {
                throw new IllegalStateException("schematic temporary storage reference malformed");
            }
        } catch (Exception unavailable) {
            throw new IllegalStateException("schematic temporary storage authority unavailable", unavailable);
        }
        ResolvedSite resolved = resolveDurableSite(
                siteStore, request.operationId(), frozen);
        validateReconstructionSeed(request.reconstructionSeed(), resolved.authority(), frozen);
        SchematicBuildTask.OperationMode mode = operationMode(frozen);
        BlockPos origin = new BlockPos(
                frozen.origin().x(), frozen.origin().y(), frozen.origin().z());
        SchematicBuildTask.BuildPolicy policy = recoveryPolicy(
                level, request.operationId(), frozen, request.checkpoint())
                .withMaterialReservations(request.context().reservations());
        WaypointState waypoint = waypointState(
                request.context().controller(), resolved.entry(), frozen, origin, request.checkpoint());
        SchematicBuildTask task = new SchematicBuildTask(
                request.context().controller(), resolved.entry(), mode, origin, frozen.rotation(), policy,
                ignored -> {}, SchematicFaultPoint.Injector.NONE,
                mode == SchematicBuildTask.OperationMode.MANUAL_REPAIR
                        ? resolved.entry().revisionKey() : null,
                request.operationId(),
                SchematicBuildTask.checkpointFromRecovery(
                        request.operationId(), frozen, request.checkpoint(),
                        resolved.entry().revisionKey().stableId(), waypoint.id(), waypoint.type(),
                        waypoint.progress(), waypoint.finalObserved(), resolved.reference(),
                        resolved.authority().identity().policyAuthorityToken(), storageState));
        task.bindTemporaryStorageCheckpointStore(storageStore, storageReference);
        task.bindFrozenSiteAuthority(resolved.authority(), resolved.reference());
        task.bindRecoverySpec(frozen);
        ProductionBinding binding = PRODUCTION_BINDINGS.get(request.operationId());
        if (binding != null) binding.taskRef().set(task);
        return task;
    }

    private record ProductionBinding(AtomicReference<SchematicBuildTask> taskRef) {
        private ProductionBinding {
            taskRef = Objects.requireNonNull(taskRef, "taskRef");
        }
    }

    private record ResolvedSite(
            SchematicCatalogEntry entry,
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicBuildSiteAuthorityStore.Reference reference) {
        private ResolvedSite {
            Objects.requireNonNull(entry, "entry");
            Objects.requireNonNull(authority, "authority");
            Objects.requireNonNull(reference, "reference");
        }
    }

    private record WaypointState(
            String id, String type, String progress, String finalObserved) {}

    private record ProductionReconstructionAuthority(SchematicBuildSiteAuthorityStore store)
            implements SchematicBuildReconstructionAuthority {
        private ProductionReconstructionAuthority {
            store = Objects.requireNonNull(store, "store");
        }

        @Override
        public ReconstructionResult reconstruct(ReconstructionRequest request) {
            try {
                ResolvedSite resolved = resolveDurableSite(
                        store, request.operationId(), request.frozenSpec());
                return ReconstructionResult.ready(reconstructionSeed(
                        resolved.authority(), request.frozenSpec()));
            } catch (RuntimeException unavailable) {
                return ReconstructionResult.rejected("schematic_site_authority_unavailable");
            }
        }
    }

    private static ResolvedSite resolveDurableSite(
            SchematicBuildSiteAuthorityStore store,
            UUID operationId,
            SchematicBuildRecoveryContract.FrozenSpec frozen) {
        SchematicCatalogService catalog = PlayerEngine.getSchematicCatalog();
        if (catalog.state() != SchematicCatalogService.CatalogState.AVAILABLE
                || !frozen.catalogGeneration().equals(catalog.generation())) {
            throw new IllegalStateException("schematic frozen catalog unavailable");
        }
        SchematicCatalogEntry entry = null;
        for (SchematicCatalogEntry candidate : catalog.entries()) {
            if (!frozen.payloadHash().equals(candidate.payloadSha256())
                    || !frozen.semanticHash().equals(candidate.semanticFingerprintSha256())) continue;
            if (entry != null) throw new IllegalStateException("schematic catalog identity ambiguous");
            entry = candidate;
        }
        if (entry == null) throw new IllegalStateException("schematic frozen catalog entry unavailable");
        String policyDigest = VanillaPlacementRecipeResolver.loadedPolicyAuthoritySha256()
                .orElseThrow(() -> new IllegalStateException("schematic placement policy unavailable"));
        SchematicBuildSiteAuthorityStore.Key key = new SchematicBuildSiteAuthorityStore.Key(
                operationId, frozen.catalogGeneration(), frozen.payloadHash(),
                frozen.orientedHash(), policyDigest);
        SchematicBuildSiteAuthorityStore.Reference reference =
                new SchematicBuildSiteAuthorityStore.Reference(
                        key, frozen.siteAuthorityDigest(), 0);
        try {
            SchematicBuildSiteSelectionCodec.Authority authority =
                    store.load(reference, entry, frozen.orientedHash());
            return new ResolvedSite(entry, authority, reference);
        } catch (Exception unavailable) {
            throw new IllegalStateException("schematic site authority unavailable", unavailable);
        }
    }

    private static SchematicBuildReconstructionAuthority.ReconstructionSeed reconstructionSeed(
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicBuildRecoveryContract.FrozenSpec frozen) {
        List<SchematicBuildReconstructionAuthority.Position> actions = authority.selection()
                .scaffoldPlan().actionPlans().stream()
                .map(action -> position(frozen.dimensionId(), action.target()))
                .toList();
        List<SchematicBuildReconstructionAuthority.Position> scaffold = authority.scaffold().stream()
                .map(entry -> position(frozen.dimensionId(), entry.position()))
                .toList();
        return new SchematicBuildReconstructionAuthority.ReconstructionSeed(
                "playerengine:schematic_site_authority_v1", frozen.catalogGeneration(),
                frozen.payloadHash(), frozen.semanticHash(), frozen.orientedHash(), actions, scaffold);
    }

    private static SchematicBuildReconstructionAuthority.Position position(
            String dimensionId, BlockPos position) {
        return new SchematicBuildReconstructionAuthority.Position(
                dimensionId, position.getX(), position.getY(), position.getZ());
    }

    private static void validateReconstructionSeed(
            SchematicBuildReconstructionAuthority.ReconstructionSeed seed,
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicBuildRecoveryContract.FrozenSpec frozen) {
        SchematicBuildReconstructionAuthority.ReconstructionSeed expected =
                reconstructionSeed(authority, frozen);
        if (!expected.equals(seed)) {
            throw new IllegalArgumentException("schematic reconstruction seed drift");
        }
    }

    private static SchematicBuildTask.OperationMode operationMode(
            SchematicBuildRecoveryContract.FrozenSpec frozen) {
        return switch (frozen.mode()) {
            case "new_build" -> SchematicBuildTask.OperationMode.NEW_BUILD;
            case "manual_repair" -> SchematicBuildTask.OperationMode.MANUAL_REPAIR;
            default -> throw new IllegalArgumentException("schematic operation mode unsupported");
        };
    }

    private static SchematicBuildTask.BuildPolicy recoveryPolicy(
            ServerLevel level,
            UUID operationId,
            SchematicBuildRecoveryContract.FrozenSpec frozen,
            RecoveryCheckpoint checkpoint) {
        String dimension = level.dimension().location().toString();
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        return new SchematicBuildTask.BuildPolicy(
                frozen.freeBuilding(), frozen.ignoreBuildReach(), frozen.allowDirtScaffold(),
                checkpoint.hardDeadlineEpochMs(), checkpoint.remainingActiveTickBudget(), 8, 8,
                position -> {
                    PlayerPlacedBlockStore.ProtectionLevel protection =
                            store.protectionLevel(dimension, position);
                    return recoveryHardProtected(protection);
                },
                position -> store.allowsOwnedMutation(operationId, dimension, position),
                new SchematicBuildTask.DurableAuthorityCheckpointStore(),
                SchematicBuildTask.FinalizedProtection.NONE,
                registryPayloadRuntime(), null);
    }

    /** Recovery preserves NEW_BUILD's SOFT-remodel policy; only an active HARD lease vetoes. */
    static boolean recoveryHardProtected(PlayerPlacedBlockStore.ProtectionLevel protection) {
        return protection == PlayerPlacedBlockStore.ProtectionLevel.HARD;
    }

    private static WaypointState waypointState(
            PlayerEngineController controller,
            SchematicCatalogEntry entry,
            SchematicBuildRecoveryContract.FrozenSpec frozen,
            BlockPos origin,
            RecoveryCheckpoint checkpoint) {
        BlockPos anchor = origin.offset(SchematicBuildTask.rotate(
                new BlockPos(entry.navigationAnchor().x(), entry.navigationAnchor().y(),
                        entry.navigationAnchor().z()), frozen.rotation()));
        String expectedId = WaypointRecord.idFor(frozen.dimensionId(), anchor);
        String fallbackObserved = SchematicBuildRecoveryTask.finalObservedDigest(checkpoint, sha256Hex(""));
        try {
            EllieGPSRouter.RouteResult route = EllieGPSRouter.forServer(
                    controller.getWorld().getServer()).resolve(controller);
            WaypointRecord record = route.available() ? route.access().byPosition(
                    frozen.dimensionId(), anchor) : null;
            StructureWaypointData data = record == null ? null : record.structureData();
            int[] recordedOrigin = data == null ? null : data.origin();
            if (record != null && data != null && data.isSupportedVersion()
                    && expectedId.equals(record.id)
                    && frozen.dimensionId().equals(record.dimension)
                    && entry.schematicId().equals(data.catalogId())
                    && entry.semanticRevision() == data.semanticRevision()
                    && frozen.semanticHash().equals(data.semanticFingerprintSha256())
                    && frozen.orientedHash().equals(data.orientedFingerprintSha256())
                    && recordedOrigin.length == 3
                    && recordedOrigin[0] == origin.getX()
                    && recordedOrigin[1] == origin.getY()
                    && recordedOrigin[2] == origin.getZ()
                    && frozen.rotation().equalsIgnoreCase(data.cardinalRotation())) {
                return new WaypointState(record.id,
                        record.type == null ? frozen.waypointType() : record.type,
                        data.activity().name().toLowerCase(java.util.Locale.ROOT),
                        data.lastObservedFingerprintSha256());
            }
        } catch (RuntimeException unavailable) {
            // Root initialization performs the authoritative waypoint check and fails closed.
        }
        return new WaypointState(expectedId, frozen.waypointType(),
                "progress:unknown", fallbackObserved);
    }

    private static String checkpointDigest(
            RecoveryCheckpoint checkpoint, String key, String fallback) {
        TypedValue value = checkpoint.state().get(key);
        return value instanceof TypedValue.DigestValue digest
                && "sha256".equals(digest.algorithm()) ? digest.digest() : fallback;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte element : digest) {
                int unsigned = element & 0xff;
                result.append(Character.forDigit(unsigned >>> 4, 16));
                result.append(Character.forDigit(unsigned & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static List<ResourceClaim> productionClaims(
            UUID operationId,
            SchematicCatalogEntry entry,
            SchematicScaffoldFeasibility.Plan sitePlan,
            boolean freeBuilding,
            net.minecraft.core.HolderLookup.Provider registries) {
        return productionClaims(operationId, SchematicBuildTask.productionMaterialDemands(entry, registries),
                sitePlan, freeBuilding);
    }

    /** Package-private admission fixture seam; production supplies the catalog-derived demands. */
    static List<ResourceClaim> productionClaims(
            UUID operationId,
            List<SchematicBuildTask.MaterialDemand> demands,
            SchematicScaffoldFeasibility.Plan sitePlan,
            boolean freeBuilding) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(demands, "demands");
        if (freeBuilding) return List.of();
        Map<ResourceKey, Long> totals = new java.util.TreeMap<>();
        for (SchematicBuildTask.MaterialDemand demand : demands) {
            totals.merge(demand.exactKey(), (long) demand.units(), Math::addExact);
        }
        if (sitePlan != null) {
            int dirt = sitePlan.dirtPositions().size();
            if (dirt > 0) totals.merge(
                    ResourceKey.simple("minecraft:item", "minecraft:dirt"),
                    (long) dirt, Math::addExact);
        }
        List<ResourceClaim> claims = new ArrayList<>();
        CustodyContract custody = new CustodyContract(
                InventoryCustodyRecoveryProtocol.ID, CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        totals.forEach((key, units) -> {
            claims.add(new ResourceClaim(
                    RecoveryIds.semanticId("playerengine:schematic_claim", operationId.toString(),
                            key.registryId(), key.resourceId(), key.componentFingerprint().toString()),
                    new ResourceSelector.Exact(key), units,
                    ResourceClaim.ClaimKind.CONSUMPTIVE, custody));
        });
        return List.copyOf(claims);
    }

    private EllieGPSAccess resolveAccess(PlayerEngineController mod, ServerLevel level) {
        if (!mod.getModSettings().getEllieGpsEnabled()) {
            mod.reportAgenticProgress(WaypointReportFormatter.ellieGpsDisabledPlayerComponent(), true);
            finishWithError(WaypointReportFormatter.ellieGpsDisabledModel());
            return null;
        }
        EllieGPSRouter.RouteResult route = level == null
                ? new EllieGPSRouter.RouteResult(null, EllieGPSRouter.RouteReason.RUNTIME_CLOSED)
                : EllieGPSRouter.forServer(level.getServer()).resolve(mod);
        if (route.available()) return route.access();
        mod.reportAgenticProgress(Component.translatable(route.playerTranslationKey()), true);
        finishWithError(route.modelPhrase());
        return null;
    }

    private void finishFromOutcome(
            PlayerEngineController mod,
            SchematicCatalogEntry entry,
            SchematicBuildOutcome outcome) {
        mod.reportAgenticProgress(SchematicFeedback.buildPlayer(entry, outcome), true);
        String model = SchematicFeedback.buildModel(entry, outcome);
        switch (SchematicFeedback.completion(outcome)) {
            case INFO -> finishWithInfo(model);
            case NOTE -> finishWithNote(model);
            case ERROR -> finishWithError(model);
        }
    }

    private void fail(PlayerEngineController mod, String playerKey, String modelReason) {
        mod.reportAgenticProgress(Component.translatable(playerKey), true);
        finishWithError(modelReason);
    }
}
