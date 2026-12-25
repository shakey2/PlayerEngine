package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogSelfTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Truthfulness and query-redaction fixtures for schematic command feedback. */
public final class SchematicFeedbackSelfTest {
    private SchematicFeedbackSelfTest() {}

    public static void runAll() throws Exception {
        require(SchematicFeedback.residuePositionToken("scaffold:1:64:2").equals("1:64:2")
                        && SchematicFeedback.residuePositionToken("storage@4:64:5").equals("4:64:5"),
                "residue category prefixes changed the bounded position");
        SchematicCatalogEntry entry = SchematicCatalogSelfTest.loadPackagedForMatchTest().entries().get(0);
        String selected = SchematicFeedback.selectedBuildModel(entry);
        require(selected.contains(entry.canonicalName()), "selection uses the reviewed canonical name");
        require(selected.contains("5 x 2 x 3"), "selection includes decoded dimensions");
        require(selected.contains("not complete") && !selected.contains("finished"),
                "selection cannot claim completion");
        require(SchematicFeedback.trackingStartedModel(entry, new BlockPos(1, 64, 2))
                        .contains("started, not completed"),
                "tracking milestone distinguishes start from completion");
        require(SchematicFeedback.repairStartedModel(entry, new BlockPos(1, 64, 2))
                        .contains("not complete"),
                "repair milestone distinguishes start from completion");

        SchematicBuildSiteSelector.Selection rejected = new SchematicBuildSiteSelector.Selection(
                SchematicBuildSiteSelector.Status.NO_SAFE_SITE, null, "NORTH", null, 3,
                SchematicScaffoldFeasibility.Plan.none(), SchematicPrestateClearPlan.none(),
                new SchematicBuildSiteSelector.SelectionDiagnostics(
                        SchematicBuildSiteSelector.RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                        Map.of(SchematicBuildSiteSelector.RejectionReason.REMOVAL_CLOSURE_UNSAFE, 3),
                        Map.of(SchematicBuildSiteSelector.RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                "private-position-detail"),
                        SchematicBuildSiteSelector.NextAction.REVIEW_WORLD_PHYSICS));
        String rejectedBuild = SchematicFeedback.siteRejectedModel(rejected, false);
        require(rejectedBuild.contains("exact requested site")
                        && rejectedBuild.contains("no relocation was attempted")
                        && rejectedBuild.contains("dominant rejection=removal_closure_unsafe")
                        && rejectedBuild.contains("rejection histogram=removal_closure_unsafe:3")
                        && rejectedBuild.contains("allowed next action=review_world_physics")
                        && rejectedBuild.contains("repairEligible=false"),
                "new-build rejection lost typed category, histogram, action, or repair eligibility");
        require(!rejectedBuild.contains("private-position-detail")
                        && SchematicFeedback.siteRejectedBuildPlayer(entry, rejected).toString()
                        .contains("command.playerengine.build.exact_site_unavailable_typed"),
                "selector details escaped or player rejection is not keyed");
        String rejectedRepair = SchematicFeedback.siteRejectedModel(rejected, true);
        require(rejectedRepair.contains("saved repair target")
                        && rejectedRepair.contains("repairEligible=true")
                        && SchematicFeedback.siteRejectedRepairPlayer(entry, rejected).toString()
                        .contains("command.playerengine.repair_structure.site_unavailable"),
                "fixed repair target was collapsed into a not-found result");
        require(SchematicBuildTask.deadlineStatus(true) == SchematicBuildOutcome.Status.UNLOADED
                        && SchematicBuildTask.deadlineStatus(false) == SchematicBuildOutcome.Status.TIMEOUT,
                "unload-through-deadline was collapsed into generic timeout");

        SchematicBuildOutcome promotionPending = new SchematicBuildOutcome(
                UUID.randomUUID(), SchematicBuildTask.OperationMode.NEW_BUILD,
                SchematicBuildOutcome.Status.SUCCESS, "complete", "minecraft:overworld",
                new BlockPos(1, 64, 2), "NORTH", entry.revisionKey().stableId(),
                entry.blueprint().cells().size(), entry.blueprint().cells().size(),
                List.of(), List.of("scaffold:1:64:2"),
                List.of("waypoint_promotion_pending", "structure_waypoint_index_degraded"));
        require(SchematicFeedback.completion(promotionPending) == SchematicFeedback.Completion.NOTE,
                "physical success with pending promotion is a note, not clean success");
        require(SchematicFeedback.buildModel(entry, promotionPending).contains("still lists it as in progress"),
                "the model sees the pending durable category");
        require(SchematicFeedback.buildModel(entry, promotionPending).contains("owned scaffold residue"),
                "the model sees bounded scaffold residue");
        require(SchematicFeedback.buildPlayer(entry, promotionPending).toString()
                        .contains("command.playerengine.build.scaffold_left"),
                "the player sees keyed scaffold residue feedback");
        require(SchematicFeedback.buildPlayer(entry, promotionPending).toString()
                        .contains("command.playerengine.build.tracking_index_degraded"),
                "the player sees index degradation alongside promotion pending");
        SchematicBuildOutcome repairPromotionPending = new SchematicBuildOutcome(
                UUID.randomUUID(), SchematicBuildTask.OperationMode.MANUAL_REPAIR,
                SchematicBuildOutcome.Status.SUCCESS, "complete", "minecraft:overworld",
                new BlockPos(1, 64, 2), "NORTH", entry.revisionKey().stableId(),
                entry.blueprint().cells().size(), entry.blueprint().cells().size(),
                List.of(), List.of("scaffold:1:64:2"),
                List.of("waypoint_promotion_pending", "structure_waypoint_index_degraded"));
        require(SchematicFeedback.repairPlayer(entry, repairPromotionPending).toString()
                        .contains("message.playerengine.elliegps.index_degraded_saved"),
                "repair feedback keeps index degradation alongside promotion pending");


        SchematicBuildOutcome obstructed = new SchematicBuildOutcome(
                UUID.randomUUID(), SchematicBuildTask.OperationMode.NEW_BUILD,
                SchematicBuildOutcome.Status.TIMEOUT, SchematicPlacementObstruction.TIMEOUT,
                "minecraft:overworld", new BlockPos(1, 64, 2), "NORTH",
                entry.revisionKey().stableId(), 1, entry.blueprint().cells().size(),
                List.of(), List.of(), List.of(SchematicPlacementObstruction.NUDGE_RESERVED));
        String obstructionPlayer = SchematicFeedback.buildPlayer(entry, obstructed).toString();
        String obstructionModel = SchematicFeedback.buildModel(entry, obstructed);
        require(obstructionPlayer.contains("command.playerengine.schematic.reason.entity_obstructed")
                        && obstructionPlayer.contains("command.playerengine.schematic.nudge_reserved"),
                "the player sees the typed obstruction and uncertain one-nudge outcome");
        require(obstructionModel.contains("an entity kept blocking placement")
                        && obstructionModel.contains("movement of the blocker is unconfirmed")
                        && obstructionModel.length() <= SchematicFeedback.MAX_MODEL_LENGTH,
                "the model sees bounded obstruction truth without claiming the animal moved");
        require(SchematicFeedback.obstructionWaitingPlayer().toString()
                        .contains("command.playerengine.schematic.entity_wait")
                        && SchematicFeedback.obstructionWaitingModel().contains("temporarily blocked"),
                "the initial wait reaches both audiences without raw entity or log content");

        SchematicBuildOutcome failedWithResidue = new SchematicBuildOutcome(
                UUID.randomUUID(), SchematicBuildTask.OperationMode.MANUAL_REPAIR,
                SchematicBuildOutcome.Status.TIMEOUT, "deadline_expired", "minecraft:overworld",
                new BlockPos(1, 64, 2), "NORTH", entry.revisionKey().stableId(), 1,
                entry.blueprint().cells().size(), List.of(), List.of("storage:4:64:5"),
                List.of("storage_residue"));
        require(SchematicFeedback.repairPlayer(entry, failedWithResidue).toString()
                        .contains("command.playerengine.build.storage_left"),
                "repair failure keeps keyed residue feedback");
        require(SchematicFeedback.repairModel(entry, failedWithResidue)
                        .contains("temporary storage residue"),
                "repair model keeps storage residue truth on failure");
        require(SchematicFeedback.repairPlayer(entry, failedWithResidue).toString().equals(
                        SchematicFeedback.terminalPlayer(failedWithResidue.truth()).toString())
                        && SchematicFeedback.repairModel(entry, failedWithResidue).equals(
                        SchematicFeedback.terminalModel(failedWithResidue.truth())),
                "same-process feedback bypassed the durable terminal truth envelope");

        UUID operationId = UUID.randomUUID();
        UUID deliveryId;
        do {
            deliveryId = UUID.randomUUID();
        } while (deliveryId.equals(operationId));
        SchematicBuildTruth truth = new SchematicBuildTruth(
                operationId, deliveryId, SchematicBuildTruth.Status.PARTIAL,
                SchematicBuildTruth.CauseCategory.PRESTATE, "prestate_closure_drift",
                SchematicBuildTruth.OwnerCategory.RUNNER, SchematicBuildTruth.Mode.NEW_BUILD,
                "minecraft:overworld", new SchematicBuildTruth.Coordinate(1, 64, 2), "NORTH",
                new SchematicBuildTruth.ReviewedStructure(
                        entry.canonicalName(), entry.playerNameKey(), entry.revisionKey().stableId(),
                        "catalog:test", entry.payloadSha256(), entry.semanticFingerprintSha256(),
                        entry.semanticFingerprintSha256()),
                true, 1, 0, 1, 1, entry.blueprint().cells().size(),
                List.of("scaffold:1:64:2"), List.of("structure_waypoint_index_degraded"),
                true, new SchematicBuildTruth.RepairTarget(
                "waypoint:test", "minecraft:overworld",
                new SchematicBuildTruth.Coordinate(1, 64, 2), "NORTH"),
                new SchematicBuildTruth.WaitContext(
                        SchematicBuildTruth.WaitContext.Kind.NONE,
                        "prestate_closure_drift", 12, 0, true));
        require(SchematicFeedback.terminalPlayer(truth).toString()
                        .contains("command.playerengine.build.unfinished_saved")
                        && SchematicFeedback.terminalPlayer(truth).toString()
                        .contains("command.playerengine.build.scaffold_left"),
                "typed player feedback lost repair eligibility or residue");
        String terminalModel = SchematicFeedback.terminalModel(truth);
        require(terminalModel.contains("authenticated mutations recorded 1 clears")
                        && terminalModel.contains("eligible for explicit repair")
                        && terminalModel.contains("cause=prestate, owner=runner"),
                "typed model feedback lost bounded terminal truth");
        require(!terminalModel.contains("1 64 2")
                        && !terminalModel.contains("waypoint:test")
                        && !terminalModel.contains("scaffold:1:64:2")
                        && !terminalModel.contains("structure_waypoint_index_degraded"),
                "typed model feedback exposed durable coordinates or internal tokens");
        require(SchematicBuildTruth.ownerFor("operator_cancelled")
                        == SchematicBuildTruth.OwnerCategory.OPERATOR
                        && SchematicBuildTruth.ownerFor("replaced_terminal")
                        == SchematicBuildTruth.OwnerCategory.REPLACEMENT
                        && SchematicBuildTruth.ownerFor("owner_disconnected")
                        == SchematicBuildTruth.OwnerCategory.OWNER_DISCONNECTED
                        && SchematicBuildTruth.ownerFor("owner_despawned")
                        == SchematicBuildTruth.OwnerCategory.OWNER_DESPAWNED
                        && SchematicBuildTruth.ownerFor("runner_shutdown")
                        == SchematicBuildTruth.OwnerCategory.RUNNER_SHUTDOWN,
                "external terminal owners were collapsed into a generic runner cause");

        SchematicBuildTruth replacement = terminalTruth(
                entry, SchematicBuildTruth.CauseCategory.REPLACED,
                "replaced_terminal", SchematicBuildTruth.OwnerCategory.REPLACEMENT);
        String replacementPlayer = SchematicFeedback.terminalPlayer(replacement).toString();
        require(replacementPlayer.contains("command.playerengine.schematic.terminal_owner")
                        && replacementPlayer.contains("message.playerengine.recovery.reason.replacement"),
                "replacement ownership was not reported to the player with keyed text");
        require(SchematicFeedback.terminalModel(replacement)
                        .contains("cause=replaced, owner=replacement"),
                "replacement ownership was not reported to the model");

        require(SchematicFeedback.terminalPlayer(terminalTruth(
                        entry, SchematicBuildTruth.CauseCategory.CANCELLED,
                        "operator_cancelled", SchematicBuildTruth.OwnerCategory.OPERATOR)).toString()
                        .contains("message.playerengine.recovery.reason.owner_cancelled")
                        && SchematicFeedback.terminalPlayer(terminalTruth(
                        entry, SchematicBuildTruth.CauseCategory.DISCONNECTED,
                        "owner_disconnected", SchematicBuildTruth.OwnerCategory.OWNER_DISCONNECTED)).toString()
                        .contains("message.playerengine.recovery.reason.owner_disconnected")
                        && SchematicFeedback.terminalPlayer(terminalTruth(
                        entry, SchematicBuildTruth.CauseCategory.DESPAWNED,
                        "owner_despawned", SchematicBuildTruth.OwnerCategory.OWNER_DESPAWNED)).toString()
                        .contains("message.playerengine.recovery.reason.owner_despawned")
                        && SchematicFeedback.terminalPlayer(terminalTruth(
                        entry, SchematicBuildTruth.CauseCategory.RUNNER_SHUTDOWN,
                        "runner_shutdown", SchematicBuildTruth.OwnerCategory.RUNNER_SHUTDOWN)).toString()
                        .contains("message.playerengine.recovery.reason.orderly_shutdown"),
                "external terminal causes were not distinct in keyed player feedback");
        stopReasonsAreTranslated();
    }

    /** Why a build stopped, in the languages that are kept up to date. */
    private static void stopReasonsAreTranslated() throws Exception {
        for (String language : List.of("fr_fr", "es_es", "es_mx", "es_cl")) {
            try (var file = SchematicFeedbackSelfTest.class.getResourceAsStream(
                    "/assets/playerengine/lang/" + language + ".json")) {
                var texts = com.google.gson.JsonParser.parseReader(new java.io.InputStreamReader(file,
                        java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                var wrapper = texts.get("command.playerengine.schematic.terminal_owner");
                require(wrapper != null && wrapper.getAsString().endsWith(": %s."),
                        language + " has no usable stop-reason text: " + wrapper);
                for (String reason : List.of("owner_cancelled", "replacement", "owner_disconnected",
                        "owner_despawned", "orderly_shutdown")) {
                    require(texts.has("message.playerengine.recovery.reason." + reason),
                            language + " has no text for the stop reason " + reason);
                }
            }
        }
    }

    private static SchematicBuildTruth terminalTruth(
            SchematicCatalogEntry entry,
            SchematicBuildTruth.CauseCategory cause,
            String reason,
            SchematicBuildTruth.OwnerCategory owner) {
        UUID operationId = UUID.randomUUID();
        UUID deliveryId;
        do {
            deliveryId = UUID.randomUUID();
        } while (deliveryId.equals(operationId));
        return new SchematicBuildTruth(
                operationId, deliveryId, SchematicBuildTruth.Status.CANCELLED, cause, reason, owner,
                SchematicBuildTruth.Mode.NEW_BUILD, "minecraft:overworld",
                new SchematicBuildTruth.Coordinate(1, 64, 2), "NORTH",
                new SchematicBuildTruth.ReviewedStructure(
                        entry.canonicalName(), entry.playerNameKey(), entry.revisionKey().stableId(),
                        "catalog:test", entry.payloadSha256(), entry.semanticFingerprintSha256(),
                        entry.semanticFingerprintSha256()),
                false, 0, 0, 0, 0, entry.blueprint().cells().size(), List.of(), List.of(),
                false, null, new SchematicBuildTruth.WaitContext(
                SchematicBuildTruth.WaitContext.Kind.NONE, reason, 12, 0, true));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
