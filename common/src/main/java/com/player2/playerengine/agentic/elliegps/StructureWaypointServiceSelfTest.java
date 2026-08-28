package com.player2.playerengine.agentic.elliegps;

import net.minecraft.core.BlockPos;

/** Focused checks for frozen structure identity and bounded lifecycle projections. */
public final class StructureWaypointServiceSelfTest {
    private StructureWaypointServiceSelfTest() {}

    public static void runAll() {
        recordUsesTheFrozenNavigationAnchor();
        progressProjectionRetainsImmutableIdentity();
        transitionIdentityCopiesArrays();
    }

    private static void recordUsesTheFrozenNavigationAnchor() {
        StructureWaypointData data = StructureWaypointDataSelfTest.sample();
        WaypointRecord record = StructureWaypointService.newInProgressRecord(
                "minecraft:overworld", new BlockPos(11, 70, 12), data, 42L,
                WaypointRecord.ORIGIN_BOT_PLACED);
        require(record.type.equals(WaypointTypes.IN_PROGRESS_BUILD), "record category was not in progress");
        require(record.id.equals("minecraft:overworld|11,70,12"), "record id was not the anchor id");
        require(record.description.equals(StructureWaypointService.IN_PROGRESS_DESCRIPTION),
                "record description was not catalog-controlled");
        require(record.structureData().sameImmutableIdentity(data), "record identity changed at creation");
    }

    private static void progressProjectionRetainsImmutableIdentity() {
        StructureWaypointData before = StructureWaypointDataSelfTest.sample();
        StructureWaypointData after = StructureWaypointData.current(
                before, before.shortDescriptionSnapshot(), before.shortDescriptionKeySnapshot(),
                "operation-2", StructureWaypointData.OperationMode.NEW_BUILD,
                StructureWaypointData.Activity.INTERRUPTED, 4, 99L, before.lastObservedFingerprintSha256(),
                "WAITING_CONTEXT");
        require(before.sameImmutableIdentity(after), "progress update changed frozen identity");
        require(after.lastVerifiedCompleteUnitCount() == 4, "progress count did not project");
        require(after.activity() == StructureWaypointData.Activity.INTERRUPTED,
                "progress activity did not project");
    }

    private static void transitionIdentityCopiesArrays() {
        StructureWaypointService.StructureIdentity identity =
                new StructureWaypointService.StructureIdentity(StructureWaypointDataSelfTest.sample());
        int[] origin = identity.origin();
        origin[0] = 999;
        require(identity.origin()[0] == 0, "transition identity leaked its coordinate array");
        require(identity.matches(StructureWaypointDataSelfTest.sample()),
                "transition identity did not match the saved structure");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
