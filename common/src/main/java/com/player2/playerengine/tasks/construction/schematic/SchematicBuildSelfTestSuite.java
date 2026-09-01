package com.player2.playerengine.tasks.construction.schematic;

/** Aggregate release-gate entry point for reviewed schematic building and repair. */
public final class SchematicBuildSelfTestSuite {
    private SchematicBuildSelfTestSuite() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        SchematicRepairPlanSelfTest.runAll();
        SchematicBuildFaultMatrixSelfTest.runAll();
        SchematicBuildResumeSelfTest.runAll();
        SchematicProtectionSelfTest.runAll();
        SchematicEnchantingFixtureSelfTest.runAll();
        SchematicBuildSiteSelectorSelfTest.runAll();
        SchematicPrestateClearPlanSelfTest.runAll();
        SchematicRemovalClosureSelfTest.runAll();
        SchematicScaffoldLifetimeSelfTest.runAll();
        SchematicHardeningAcceptanceMatrixSelfTest.runAll();
        SchematicFeedbackSelfTest.runAll();
        SchematicMaterialPlanSelfTest.run();
        TemporaryStoragePlannerSelfTest.runAll();
        SchematicTemporaryStorageCheckpointStoreSelfTest.runAll();
        TemporaryStorageRuntimeSelfTest.runAll();
        MinecraftTemporaryStorageAdapterSelfTest.runAll();
        com.player2.playerengine.containeraccess.ContainerResolverSelfTest.runAll();
        com.player2.playerengine.schematics.SchematicCatalogSelfTest.main(new String[0]);
        com.player2.playerengine.schematics.SchematicMatchPolicySelfTest.main(new String[0]);
        com.player2.playerengine.schematics.SchematicFingerprintVectorSelfTest.main(new String[0]);
         com.player2.playerengine.schematics.VanillaPlacementPolicyCoverageSelfTest.main(new String[0]);
         VanillaPlacementFamilySelfTest.runAll();
         com.player2.playerengine.schematics.VanillaBlockEntityPolicyCoverageSelfTest.main(new String[0]);
         BlockEntityPayloadContentSelfTest.main(new String[0]);
         com.player2.playerengine.agentic.elliegps.WaypointMutationSelfTest.runAll();
        com.player2.playerengine.agentic.elliegps.EllieGPSBoundedSnapshotSelfTest.runAll();
        com.player2.playerengine.agentic.elliegps.StructureWaypointDataSelfTest.runAll();
        com.player2.playerengine.agentic.elliegps.StructureWaypointServiceSelfTest.runAll();
        com.player2.playerengine.agentic.elliegps.StructureWaypointSelectorSelfTest.runAll();
        com.player2.playerengine.agentic.elliegps.EllieGPSMigrationDocumentCodecSelfTest.runAll();
        com.player2.playerengine.tasks.farming.FarmSetupContractSelfTest.runAll();
        com.player2.playerengine.commands.SchematicBuildCommandSelfTest.runAll();
        com.player2.playerengine.commands.SchematicRepairCommandSelfTest.runAll();
        com.player2.playerengine.commands.LocateWaypointsStructureTypesSelfTest.runAll();
        com.player2.playerengine.schematics.SchematicLookupEpisodeSelfTest.run();
        com.player2.playerengine.automaton.command.defaults.LegacyBuildCommandIsolationSelfTest.main(
                new String[0]);
    }
}
