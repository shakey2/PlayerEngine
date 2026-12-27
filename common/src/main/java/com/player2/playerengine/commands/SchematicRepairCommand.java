package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.agentic.elliegps.StructureWaypointSelector;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogService;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildSiteSelector;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicFaultPoint;
import com.player2.playerengine.tasks.construction.schematic.SchematicFeedback;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import java.util.concurrent.atomic.AtomicReference;

/** Strictly selects one saved structure and repairs only its exact pinned reviewed revision. */
public final class SchematicRepairCommand extends Command {
    public SchematicRepairCommand() throws CommandException {
        super(
                "repair_structure",
                "Resume, continue, inspect, or repair one uniquely matching EllieGPS saved build in the"
                        + " current dimension. `what` is required: emit `repair_structure <what>` with the exact"
                        + " saved structure name or short description; never emit `repair_structure` alone. For"
                        + " an interrupted unfinished schematic, this starts a fresh"
                        + " manual-repair operation at the original frozen site using its exact catalog revision"
                        + " and cardinal rotation; it does not revive the terminal ticket. It never chooses a new"
                        + " site, upgrades a design, clears foreign blocks, or selects by path or coordinates. An"
                        + " intact structure is reported without mutation. Entity-blocked placement waits and"
                        + " retries; after waiting, this operation may attempt one nonlethal bare-handed nudge"
                        + " of a blocking mob. It never attacks players, uses a weapon, or repeats the nudge.",
                new Arg<>(String.class, "what", "", 0, false));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        String request = SchematicBuildCommand.joinedRequest(parser);
        if (!SchematicBuildCommand.validRequest(request)) {
            fail(mod, "command.playerengine.repair_structure.invalid_request",
                    invalidRequestModelFeedback(request));
            return;
        }

        ServerLevel level = mod.getWorld();
        EllieGPSAccess access = resolveAccess(mod, level);
        if (access == null) return;
        String dimension = level.dimension().location().toString();
        StructureWaypointSelector.Selection selected = StructureWaypointSelector.select(
                access, request, dimension, mod.getEntity().blockPosition());
        switch (selected.status()) {
            case NO_MATCH -> {
                fail(mod, "command.playerengine.repair_structure.not_found",
                        "no saved build matched; use its exact saved name or short description; nothing was changed");
                return;
            }
            case AMBIGUOUS -> {
                fail(mod, "command.playerengine.repair_structure.ambiguous",
                        "more than one saved build matched; use its exact saved short description to distinguish"
                                + " unfinished from completed builds, and stay near the intended build; nothing was changed");
                return;
            }
            case SEARCH_UNAVAILABLE -> {
                fail(mod, "command.playerengine.repair_structure.search_unavailable",
                        "saved builds could not be searched safely; nothing was changed");
                return;
            }
            case MATCH -> {
                // Continue below with only the selector's defensive record copy.
            }
        }

        WaypointRecord record = selected.record();
        StructureWaypointData data = record == null ? null : record.structureData();
        if (data == null || !data.isSupportedVersion() || !dimension.equals(record.dimension)) {
            fail(mod, "command.playerengine.repair_structure.not_found",
                    "the selected saved build did not contain a supported exact structure record; nothing was changed");
            return;
        }

        SchematicCatalogService catalog = PlayerEngine.getSchematicCatalog();
        SchematicCatalogEntry entry = catalog.byRevision(
                        data.catalogId(),
                        data.semanticRevision(),
                        data.semanticFingerprintSha256())
                .orElse(null);
        if (entry == null) {
            mod.reportAgenticProgress(Component.translatable(
                    "command.playerengine.repair_structure.blueprint_unavailable",
                    Component.translatable(data.playerNameKeySnapshot())), true);
            finishWithError("the exact reviewed blueprint pinned by the saved structure is unavailable; nothing was changed");
            return;
        }

        int[] coordinates = data.origin();
        BlockPos origin = new BlockPos(coordinates[0], coordinates[1], coordinates[2]);
        SchematicBuildSiteSelector.Selection fixedSite = SchematicBuildSiteSelector.inspectFixed(
                level, entry, origin, data.cardinalRotation());
        if (!fixedSite.selected()) {
            mod.reportAgenticProgress(SchematicFeedback.siteRejectedRepairPlayer(entry, fixedSite), true);
            finishWithError(SchematicFeedback.siteRejectedModel(fixedSite, true));
            return;
        }
        Player2ServerRuntimeConfig settings = Player2ServerConfigHolder.get();
        SchematicBuildTask.BuildPolicy policy = SchematicBuildCommand.productionPolicy(
                level,
                settings.isFreeBuilding(),
                settings.isIgnoreBuildReach(),
                PlayerPlacedBlockStore.get(),
                false);
        mod.reportAgenticProgress(SchematicFeedback.selectedRepairPlayer(entry, origin), true);
        AiConversationFeedback.deferInfo(mod, SchematicFeedback.selectedRepairModel(entry, origin));
        AtomicReference<SchematicBuildTask> taskRef = new AtomicReference<>();
        var admission = SchematicBuildCommand.admitProduction(
                mod, level, entry, SchematicBuildTask.OperationMode.MANUAL_REPAIR,
                fixedSite, entry.revisionKey(),
                record.type == null ? com.player2.playerengine.agentic.elliegps.WaypointTypes.MY_STRUCTURE
                        : record.type,
                record.id, policy, taskRef,
                (success, reason) -> {
                    SchematicBuildTask task = taskRef.get();
                    if (task != null) task.acknowledgeDurableTerminalSettlement();
                    SchematicBuildOutcome outcome = SchematicBuildCommand.terminalOutcomeForCallback(
                            task == null ? null : task.outcome().orElse(null));
                    if (outcome != null) {
                        finishFromOutcome(mod, entry, outcome);
                        return;
                    }
                    if (!success) {
                        finishWithError(SchematicBuildCommand.isPreExecutionAdmissionFailure(reason)
                                ? SchematicBuildCommand.admissionModelFeedback("repair", reason)
                                : reason);
                        return;
                    }
                    finishFromOutcome(mod, entry, null);
                });
        if (!admission.accepted()) {
            SchematicBuildCommand.reportAdmissionRejected(mod, "repair", admission);
            finishWithError(SchematicBuildCommand.admissionModelFeedback("repair", admission));
        }
    }

    @Override
    public String feedbackLabel(String executedLine) {
        return "@repair_structure";
    }

    static BlockPos originOf(StructureWaypointData data) {
        int[] origin = data.origin();
        return new BlockPos(origin[0], origin[1], origin[2]);
    }

    static String invalidRequestModelFeedback(String request) {
        if (request == null || request.isBlank()) {
            return "repair_structure requires a nonblank what description; retry @repair_structure with the "
                    + "exact saved structure name or short description; nothing was changed";
        }
        return "the repair_structure what description exceeded the bounded input limit; retry "
                + "@repair_structure with a shorter exact saved structure name or short description; "
                + "nothing was changed";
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
        mod.reportAgenticProgress(SchematicFeedback.repairPlayer(entry, outcome), true);
        String model = SchematicFeedback.repairModel(entry, outcome);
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
