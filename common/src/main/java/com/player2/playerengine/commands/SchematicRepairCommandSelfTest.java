package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Pinned-site and feedback-redaction fixtures for manual schematic repair. */
public final class SchematicRepairCommandSelfTest {
    private SchematicRepairCommandSelfTest() {}

    public static void runAll() {
        try {
            SchematicRepairCommand command = new SchematicRepairCommand();
            require("@repair_structure".equals(
                            command.feedbackLabel("repair_structure private saved-build name")),
                    "repair feedback label must never retain the natural-language slot");
            require(command.getDescription().contains("repair_structure <what>")
                            && command.getDescription().contains("exact saved structure name or short description")
                            && command.getDescription().contains("never emit `repair_structure` alone"),
                    "repair guidance must require the saved-build selector instead of a bare command ID");
        } catch (Exception constructionFailure) {
            throw new AssertionError("repair command must construct", constructionFailure);
        }

        String blankFeedback = SchematicRepairCommand.invalidRequestModelFeedback("   ");
        require(blankFeedback.equals(
                        "repair_structure requires a nonblank what description; retry @repair_structure with the "
                                + "exact saved structure name or short description; nothing was changed"),
                "blank repair feedback must give the model a bounded corrective slot instruction");
        String privateOversizedRequest = "private saved structure ".repeat(30);
        String oversizedFeedback = SchematicRepairCommand.invalidRequestModelFeedback(privateOversizedRequest);
        require(oversizedFeedback.equals(
                        "the repair_structure what description exceeded the bounded input limit; retry "
                                + "@repair_structure with a shorter exact saved structure name or short description; "
                                + "nothing was changed")
                        && !oversizedFeedback.contains("private saved structure"),
                "oversized repair feedback must stay query-free while explaining the correction");

        StructureWaypointData data = new StructureWaypointData(
                "fixture/site",
                1,
                "1".repeat(64),
                "2".repeat(64),
                "Fixture site",
                "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.name",
                "Fixture site",
                "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.completed_description",
                "00000000-0000-0000-0000-000000000001",
                StructureWaypointData.OperationMode.NEW_BUILD,
                StructureWaypointData.Activity.COMPLETE,
                new int[] {12, 64, -8},
                new int[] {13, 64, -8},
                new int[] {12, 64, -8},
                new int[] {12, 64, -8},
                new int[] {1, 1, 1},
                "NORTH",
                1,
                1,
                10L,
                "3".repeat(64),
                "none");
        require(new BlockPos(12, 64, -8).equals(SchematicRepairCommand.originOf(data)),
                "repair must use the exact saved origin without site reselection");
        terminalFailureUsesTypedOutcome();
    }

    private static void terminalFailureUsesTypedOutcome() {
        SchematicBuildOutcome failed = SchematicBuildOutcome.failure(
                UUID.fromString("11111111-2222-3333-4444-555555555557"),
                SchematicBuildTask.OperationMode.MANUAL_REPAIR,
                SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                "foreign_conflict",
                "minecraft:overworld",
                new BlockPos(12, 64, -8),
                "north",
                "revision",
                0,
                1,
                List.of(),
                List.of(),
                List.of());
        require(!failed.successful(), "failed repair fixture unexpectedly reported success");
        require(SchematicBuildCommand.terminalOutcomeForCallback(failed) == failed,
                "failed repair outcome did not select typed completion feedback");
        require(SchematicBuildCommand.terminalOutcomeForCallback(null) == null,
                "missing repair outcome did not retain the generic callback fallback");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
