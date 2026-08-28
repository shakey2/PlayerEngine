package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogSelfTest;
import java.util.List;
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
        require(SchematicFeedback.repairPlayer(entry, promotionPending).toString()
                        .contains("message.playerengine.elliegps.index_degraded_saved"),
                "repair feedback keeps index degradation alongside promotion pending");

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
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
