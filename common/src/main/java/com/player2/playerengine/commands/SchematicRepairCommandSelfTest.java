package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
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
        } catch (Exception constructionFailure) {
            throw new AssertionError("repair command must construct", constructionFailure);
        }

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
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
