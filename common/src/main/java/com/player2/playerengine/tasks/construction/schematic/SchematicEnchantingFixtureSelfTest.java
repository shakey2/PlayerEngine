package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogSelfTest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Exact geometry/order fixture for the approved compact two-tier 15-bookshelf station. */
public final class SchematicEnchantingFixtureSelfTest {
    private SchematicEnchantingFixtureSelfTest() {}

    public static void runAll() {
        SchematicCatalogEntry packaged = packagedEntry();
        SchematicBlueprint blueprint = packaged.blueprint();
        require(packaged.semanticFingerprintSha256().equals(
                        com.player2.playerengine.schematics.SchematicBlueprintCodec
                                .semanticFingerprintSha256(blueprint)),
                "decoded NBT final state does not match the catalog semantic fingerprint");
        require(blueprint.dimensions().equals(new SchematicBlueprint.Dimensions(5, 2, 3)),
                "decoded fixture dimensions changed");
        Map<String, Long> decodedCounts = blueprint.cells().stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        SchematicBlueprint.Cell::blockId, java.util.LinkedHashMap::new,
                        java.util.stream.Collectors.counting()));
        require(decodedCounts.getOrDefault("minecraft:bookshelf", 0L) == 15L
                        && decodedCounts.getOrDefault("minecraft:enchanting_table", 0L) == 1L
                        && blueprint.cells().size() == 16,
                "packaged NBT does not decode to the reviewed 15-shelf station");
        require(packaged.navigationAnchor().equals(new SchematicBlueprint.Point(0, 0, 1)),
                "decoded navigation anchor changed from +Z");
        require(blueprint.cells().stream().allMatch(cell -> cell.position().x() >= -2
                        && cell.position().x() <= 2 && cell.position().y() >= 0
                        && cell.position().y() <= 1 && cell.position().z() >= -2
                        && cell.position().z() <= 0),
                "decoded fixture leaves the approved 5x2x3 bounds");
        require(new HashSet<>(blueprint.occupiedPositions()).size() == blueprint.cells().size(),
                "decoded fixture contains duplicate occupied cells");
        for (SchematicBlueprint.CardinalRotation rotation
                : SchematicBlueprint.CardinalRotation.values()) {
            List<SchematicBlueprint.Point> rotated = blueprint.cells().stream()
                    .map(cell -> cell.position().rotate(rotation, blueprint.dimensions()))
                    .toList();
            require(new HashSet<>(rotated).size() == blueprint.cells().size(),
                    "decoded fixture rotation duplicates a cell: " + rotation);
            require(blueprint.dimensions().rotated(rotation).checkedVolume()
                            == blueprint.dimensions().checkedVolume(),
                    "decoded fixture rotation changed volume: " + rotation);
        }
        require(blueprint.canonicalCells().get(0).position().y() == 0,
                "decoded fixture order is not bottom-up");
        SchematicBuildSiteSelector.Selection layeredAirSelection =
                SchematicBuildSiteSelector.inspectBuildCandidate(
                        new SchematicBuildSiteSelectorSelfTest.LayeredAirWorld(),
                        packaged, new BlockPos(0, 64, 0), "NORTH");
        require(layeredAirSelection.selected()
                        && layeredAirSelection.scaffoldPlan().actionPlans().size() == 16,
                "the packaged two-tier station must admit above ordinary ground with live air between layers");
        long upperActions = layeredAirSelection.scaffoldPlan().actionPlans().stream()
                .filter(action -> action.target().getY() == layeredAirSelection.origin().getY() + 1)
                .count();
        require(upperActions == 7,
                "the packaged site proof must retain all seven upper-tier bookshelf actions");
        require(VanillaPlacementRecipeResolver.canonicalRecipeId(
                        ResourceLocation.fromNamespaceAndPath("minecraft", "bookshelf"))
                        .equals("playerengine:schematic/minecraft/bookshelf"),
                "canonical recipe id crossed the namespace boundary");

        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        require(VanillaPlacementRecipeResolver.policyRows().size() == 1_060,
                "typed v2 placement policy silently fell back to an incomplete row set");
        boolean policyReady = VanillaPlacementRecipeResolver.policyAuthorityAvailable();
        require(policyReady == VanillaPlacementRecipeResolver.policyReviewApproved(),
                "policy launch authority bypassed the independent-review gate");
        VanillaPlacementRecipeResolver.PolicyRow bookshelfRow =
                VanillaPlacementRecipeResolver.policyRow(ResourceLocation.fromNamespaceAndPath("minecraft", "bookshelf"))
                        .orElseThrow(() -> new AssertionError("bookshelf policy row is missing"));
        require(bookshelfRow.executable()
                        && bookshelfRow.placementAdapter().equals("adapter.enchanting_bookshelf.v2")
                        && bookshelfRow.contract().actionSequence().size() == 1
                        && bookshelfRow.contract().actionSequence().get(0).operation()
                                .equals("place.enchanting_bookshelf.v2")
                        && bookshelfRow.contract().producedFootprintCells().size() == 1
                        && bookshelfRow.contract().affectedFootprintCells().size() == 1
                        && bookshelfRow.contract().previewReadHalo().size() == 25
                        && bookshelfRow.contract().support().required()
                        && bookshelfRow.contract().reconciliationVerifier().startsWith("verify.")
                        && bookshelfRow.contract().finalVerifier().startsWith("verify.")
                        && bookshelfRow.contract().logicalItemMultiplicity() == 1,
                "bookshelf row is not bound to its typed executable contract");
        VanillaPlacementRecipeResolver.PolicyRow deniedRailRow =
                VanillaPlacementRecipeResolver.policyRow(ResourceLocation.fromNamespaceAndPath("minecraft", "rail"))
                        .orElseThrow(() -> new AssertionError("rail policy row is missing"));
        require(!deniedRailRow.executable()
                        && deniedRailRow.contract().actionSequence().isEmpty()
                        && deniedRailRow.contract().logicalItemMultiplicity() == 0,
                "denied rail row has an executable fallback contract");
        require(!bookshelfRow.operatorFreeBuild()
                        && !VanillaPlacementRecipeResolver.operatorFreeContractAllowed(bookshelfRow),
                "survival bookshelf row was claimed as an operator-free contract");
        require(deniedRailRow.permanentlyDenied()
                        && !VanillaPlacementRecipeResolver.operatorFreeContractAllowed(deniedRailRow),
                "permanently denied rail row was claimed as an operator-free contract");
        require(!resolver.resolveOperatorFree(Blocks.BOOKSHELF.defaultBlockState()).supported(),
                "operator-free resolution bypassed the typed operator classification");
        require(resolver.resolve(Blocks.AIR.defaultBlockState()).kind()
                        == VanillaPlacementRecipeResolver.Kind.AIR,
                "air handling is not fail-closed");
        if (!policyReady) {
            require(!resolver.resolve(Blocks.BOOKSHELF.defaultBlockState()).supported()
                            && resolver.resolve(Blocks.BOOKSHELF.defaultBlockState()).reasonToken()
                                    .equals("policy_review_pending"),
                    "pending placement review was exposed as production execution");
            chestPairFixtures();
            require(VanillaPlacementRecipeResolver.wallClosureStepSafe(0, true, false),
                    "a loaded non-wall terminator did not close one wall root");
            require(!VanillaPlacementRecipeResolver.wallClosureStepSafe(0, false, true)
                            && !VanillaPlacementRecipeResolver.wallClosureStepSafe(
                                    VanillaPlacementRecipeResolver.MAX_WALL_VERTICAL_CLOSURE, true, true),
                    "wall closure accepted unloaded or capped continuation");
            return;
        }
        VanillaPlacementRecipeResolver.Resolution bookshelf =
                resolver.resolve(Blocks.BOOKSHELF.defaultBlockState());
        require(bookshelf.supported()
                        && bookshelf.recipe().recipeId().equals("playerengine:schematic/minecraft/bookshelf"),
                "bookshelf adapter is not available");
        VanillaPlacementRecipeResolver.Resolution enchantingTable =
                resolver.resolve(Blocks.ENCHANTING_TABLE.defaultBlockState());
        require(enchantingTable.supported()
                        && enchantingTable.recipe().recipeId()
                                .equals("playerengine:schematic/minecraft/enchanting_table"),
                "enchanting table adapter is not available");
        Map<String, Integer> decodedShopping = new java.util.LinkedHashMap<>();
        for (SchematicBlueprint.Cell cell : blueprint.cells()) {
            Block block = BuiltInRegistries.BLOCK.getOptional(
                    ResourceLocation.tryParse(cell.blockId())).orElse(null);
            require(block != null, "decoded fixture block is not registered: " + cell.blockId());
            VanillaPlacementRecipeResolver.Resolution cellResolution =
                    resolver.resolve(block.defaultBlockState());
            require(cellResolution.supported(), "decoded fixture cell has no executable recipe: "
                    + cell.blockId());
            decodedShopping.merge(cellResolution.recipe().recipeId(), 1, Integer::sum);
        }
        require(decodedShopping.getOrDefault("playerengine:schematic/minecraft/bookshelf", 0) == 15
                        && decodedShopping.getOrDefault(
                                "playerengine:schematic/minecraft/enchanting_table", 0) == 1,
                "decoded NBT shopping list no longer matches 15 bookshelves plus one table");
        VanillaPlacementRecipeResolver.Resolution rail =
                resolver.resolve(Blocks.RAIL.defaultBlockState());
        require(!rail.supported() && rail.reasonToken().startsWith("denied.rails_propagation."),
                "rail placement must fail closed without a bounded neighbour oracle");
        VanillaPlacementRecipeResolver.Resolution tripwireHook =
                resolver.resolve(Blocks.TRIPWIRE_HOOK.defaultBlockState());
        require(!tripwireHook.supported()
                        && tripwireHook.reasonToken().startsWith("denied.attachments_propagation."),
                "tripwire-hook placement must fail closed without its long-range wire oracle");
        require(!resolver.resolve(Blocks.TNT.defaultBlockState()).supported()
                        && resolver.resolve(Blocks.TNT.defaultBlockState()).reasonToken()
                                .startsWith("denied.scheduled_effects."),
                "TNT placement must fail closed before powered on-place side effects");
        require(!resolver.resolve(Blocks.SAND.defaultBlockState()).supported()
                        && resolver.resolve(Blocks.SAND.defaultBlockState()).reasonToken()
                                .startsWith("denied.falling_block_stability."),
                "falling-block placement must fail closed before scheduled physics");
        var doubleWallBell = Blocks.BELL.defaultBlockState().setValue(
                net.minecraft.world.level.block.BellBlock.ATTACHMENT,
                net.minecraft.world.level.block.state.properties.BellAttachType.DOUBLE_WALL);
        require(!resolver.resolve(doubleWallBell).supported()
                        && resolver.resolve(doubleWallBell).reasonToken()
                                .equals("attachment_state_requires_multiple_actions"),
                "double-wall bell placement was not denied without its two-support proof");
        require(resolver.resolve(Blocks.STONE.defaultBlockState()).supported(),
                "ordinary vanilla BlockItem adapter is missing");
        require(resolver.resolve(Blocks.CHEST.defaultBlockState()).supported()
                        && resolver.resolve(Blocks.CHEST.defaultBlockState()).recipe().family()
                        == VanillaPlacementRecipeResolver.Family.CHEST_PAIR,
                "chest-pair adapter is missing");
        require(resolver.resolve(Blocks.SNOW.defaultBlockState()).supported()
                        && resolver.resolve(Blocks.SNOW.defaultBlockState()).recipe().itemUnits() == 1,
                "layered snow adapter is missing");
        require(resolver.resolve(Blocks.SNOW.defaultBlockState().setValue(
                        net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 8)).recipe().itemUnits() == 8,
                "snow layer multiplicity is not exact");
        require(resolver.resolve(Blocks.CANDLE.defaultBlockState().setValue(
                        net.minecraft.world.level.block.CandleBlock.CANDLES, 4)).recipe().itemUnits() == 4,
                "candle multiplicity is not exact");
        var doubleSlab = Blocks.OAK_SLAB.defaultBlockState().setValue(
                net.minecraft.world.level.block.SlabBlock.TYPE,
                net.minecraft.world.level.block.state.properties.SlabType.DOUBLE);
        require(resolver.resolve(doubleSlab).recipe().itemUnits() == 2,
                "double slab multiplicity is not exact");
        require(resolver.resolve(Blocks.OAK_STAIRS.defaultBlockState()).recipe().family()
                        == VanillaPlacementRecipeResolver.Family.DIRECTIONAL,
                "directional adapter family is not live");
        require(resolver.resolve(Blocks.LANTERN.defaultBlockState()).recipe().family()
                        == VanillaPlacementRecipeResolver.Family.ATTACHED,
                "lantern attachment adapter is not live");
        var northVine = Blocks.VINE.defaultBlockState().setValue(
                net.minecraft.world.level.block.VineBlock.NORTH, true);
        require(!resolver.resolve(northVine).supported()
                        && resolver.resolve(northVine).reasonToken()
                                .startsWith("denied.multi_face_attachments."),
                "vine side-attachment row was accepted without the reviewed per-face adapter");
        var multiFaceVine = northVine.setValue(
                net.minecraft.world.level.block.VineBlock.EAST, true);
        require(!resolver.resolve(multiFaceVine).supported()
                        && resolver.resolve(multiFaceVine).reasonToken()
                                .startsWith("denied.multi_face_attachments."),
                "multi-face vine did not retain the typed denial reason");
        var waterloggedSlab = Blocks.OAK_SLAB.defaultBlockState().setValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true);
        require(resolver.resolve(waterloggedSlab).supported()
                        && resolver.resolve(waterloggedSlab).recipe().supportsWaterlogging(),
                "waterlogged placement adapter is not live");
        var snowOne = Blocks.SNOW.defaultBlockState();
        var snowTwo = snowOne.setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 2);
        require(VanillaPlacementRecipeResolver.validProgress(snowTwo, snowOne)
                        && resolver.nextActionState(snowTwo, snowOne).orElseThrow().equals(snowTwo),
                "layered progress state is not deterministic");
        var topSlab = Blocks.OAK_SLAB.defaultBlockState().setValue(
                net.minecraft.world.level.block.SlabBlock.TYPE,
                net.minecraft.world.level.block.state.properties.SlabType.TOP);
        require(VanillaPlacementRecipeResolver.supportHints(new BlockPos(0, 0, 0), topSlab)
                        .stream().anyMatch(hint -> hint.clickedPos().equals(new BlockPos(0, 1, 0))
                                && hint.face() == net.minecraft.core.Direction.DOWN),
                "top slab has no underside support plan");
        List<BlockPos> conservativeHalo = VanillaPlacementRecipeResolver.previewReadHalo(
                new BlockPos(0, 0, 0), Blocks.STONE.defaultBlockState(), new BlockPos(0, -1, 0));
        require(conservativeHalo.contains(new BlockPos(2, 0, 0))
                        && conservativeHalo.contains(new BlockPos(0, 2, 0)),
                "placement read fence does not cover the bounded radius-two neighbour closure");
        require(resolver.remainingItemUnits(
                        net.minecraft.world.level.block.Blocks.SNOW.defaultBlockState().setValue(
                                net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 8), snowTwo) == 6,
                "layered material demand is not the exact observed delta");
        require(resolver.remainingItemUnits(
                        Blocks.CANDLE.defaultBlockState().setValue(
                                net.minecraft.world.level.block.CandleBlock.CANDLES, 4),
                        Blocks.CANDLE.defaultBlockState().setValue(
                                net.minecraft.world.level.block.CandleBlock.CANDLES, 2)) == 2,
                "candle theft must reopen only the missing uses");
        var singleSlab = Blocks.OAK_SLAB.defaultBlockState();
        require(resolver.remainingItemUnits(doubleSlab, singleSlab) == 1,
                "double slab theft must reopen one missing use");
        BlockState doubleChest = Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.NORTH)
                .setValue(ChestBlock.TYPE, ChestType.LEFT);
        require(resolver.remainingItemUnits(doubleChest, Blocks.AIR.defaultBlockState()) == 2
                        && resolver.remainingItemUnits(doubleChest,
                                Blocks.CHEST.defaultBlockState()) == 1
                        && resolver.remainingItemUnits(doubleChest, doubleChest) == 0,
                "double chest material delta is not AIR=2, SINGLE=1, exact=0");
        require(VanillaPlacementRecipeResolver.footprint(new BlockPos(0, 0, 0),
                        Blocks.PITCHER_PLANT.defaultBlockState()).size() == 2,
                "double plant footprint must include the upper host");
        require(!resolver.resolve(Blocks.PITCHER_PLANT.defaultBlockState().setValue(
                        net.minecraft.world.level.block.DoublePlantBlock.HALF,
                        net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER)).supported(),
                "multipart secondary cannot launch as a standalone unit");
        for (var unsupported : List.of(
                Blocks.DECORATED_POT.defaultBlockState())) {
            VanillaPlacementRecipeResolver.Resolution resolution = resolver.resolve(unsupported);
            require(!resolution.supported()
                            && resolution.kind() == VanillaPlacementRecipeResolver.Kind.UNSUPPORTED_ITEM,
                    "denied vanilla state was accepted");
        }
        chestPairFixtures();
        require(VanillaPlacementRecipeResolver.wallClosureStepSafe(0, true, false),
                "a loaded non-wall terminator did not close one wall root");
        require(!VanillaPlacementRecipeResolver.wallClosureStepSafe(0, false, true)
                        && !VanillaPlacementRecipeResolver.wallClosureStepSafe(
                                VanillaPlacementRecipeResolver.MAX_WALL_VERTICAL_CLOSURE, true, true),
                "wall closure accepted unloaded or capped continuation");
    }

    private static void chestPairFixtures() {
        BlockPos origin = new BlockPos(4, 2, -3);
        BlockState left = Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.NORTH)
                .setValue(ChestBlock.TYPE, ChestType.LEFT);
        BlockState right = VanillaPlacementRecipeResolver.pairedState(left);
        require(right != null && right.getValue(ChestBlock.TYPE) == ChestType.RIGHT,
                "left chest did not produce its opposite typed mate");

        VanillaPlacementRecipeResolver.ChestPairPlan empty =
                VanillaPlacementRecipeResolver.chestPairActionPlan(
                        origin, left, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(), 0);
        require(empty.executable() && empty.remainingItemUnits() == 2
                        && empty.actions().size() == 2 && !empty.actions().get(0).mate()
                        && empty.actions().get(1).mate()
                        && empty.actions().get(0).expectedState().getValue(ChestBlock.TYPE)
                                == ChestType.SINGLE,
                "empty double chest did not freeze two host-then-mate item actions");
        require(VanillaPlacementRecipeResolver.nextActionState(
                        left, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState())
                        .orElseThrow().getValue(ChestBlock.TYPE) == ChestType.SINGLE,
                "empty double chest did not expose its first SINGLE host action");
        require(VanillaPlacementRecipeResolver.remainingChestPairUnits(
                        left, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState()) == 2,
                "empty double chest demand is not two item units");

        VanillaPlacementRecipeResolver.ChestPairPlan hostSettled =
                VanillaPlacementRecipeResolver.chestPairActionPlan(
                        origin, left, Blocks.CHEST.defaultBlockState().setValue(
                                ChestBlock.FACING, Direction.NORTH),
                        Blocks.AIR.defaultBlockState(), 0);
        require(hostSettled.executable() && hostSettled.remainingItemUnits() == 1
                        && hostSettled.actions().get(0).mate()
                        && hostSettled.debitReceiptDeficit() == 1,
                "SINGLE host did not prioritize the missing mate or retain its debit receipt");
        VanillaPlacementRecipeResolver.ChestPairPlan hostReceiptSettled =
                VanillaPlacementRecipeResolver.chestPairActionPlan(
                        origin, left, Blocks.CHEST.defaultBlockState().setValue(
                                ChestBlock.FACING, Direction.NORTH),
                        Blocks.AIR.defaultBlockState(), 1);
        require(hostReceiptSettled.remainingItemUnits() == 1
                        && hostReceiptSettled.debitReceiptDeficit() == 0,
                "settled host debit was double-counted while the mate remained missing");

        VanillaPlacementRecipeResolver.ChestPairPlan complete =
                VanillaPlacementRecipeResolver.chestPairActionPlan(origin, left, left, right, 2);
        require(complete.executable() && complete.remainingItemUnits() == 0
                        && complete.debitReceiptDeficit() == 0,
                "paired exact chest did not settle both ordinary actions");
        require(VanillaPlacementRecipeResolver.remainingChestPairUnits(left, left, right) == 0,
                "paired exact chest reopened item demand");

        VanillaPlacementRecipeResolver.ChestPairPlan foreign =
                VanillaPlacementRecipeResolver.chestPairActionPlan(
                        origin, left, Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), 0);
        require(!foreign.executable() && foreign.foreignState() && foreign.actions().isEmpty(),
                "foreign chest mate was overwritten by the pair planner");
        require(VanillaPlacementRecipeResolver.nextActionState(
                        left, Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState()).isEmpty(),
                "foreign chest mate was hidden by a host retry");

        BlockState rightFacing = Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.SOUTH)
                .setValue(ChestBlock.TYPE, ChestType.RIGHT);
        BlockState rightMate = VanillaPlacementRecipeResolver.pairedState(rightFacing);
        VanillaPlacementRecipeResolver.ChestPairPlan otherOrientation =
                VanillaPlacementRecipeResolver.chestPairActionPlan(
                        origin, rightFacing, Blocks.AIR.defaultBlockState(), rightMate, 1);
        require(otherOrientation.executable() && otherOrientation.remainingItemUnits() == 1
                        && otherOrientation.actions().get(0).target().equals(origin),
                "right-facing chest did not prioritize its missing host action");
    }

    private static SchematicCatalogEntry packagedEntry() {
        try {
            var service = SchematicCatalogSelfTest.loadPackagedForMatchTest();
            require(service.entries().size() == 1, "packaged catalog entry count changed");
            return service.entries().get(0);
        } catch (Exception unavailable) {
            throw new AssertionError("packaged enchanting manifest/NBT did not decode", unavailable);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
