package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.schematics.SchematicBlueprintCodec;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogSelfTest;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnchantingTableBlockEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Deterministic boundary fixtures for clear-first NEW_BUILD site selection. */
public final class SchematicBuildSiteSelectorSelfTest {
    private static final HolderLookup.Provider TEST_REGISTRIES =
            RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

    private SchematicBuildSiteSelectorSelfTest() {}

    public static void runAll() {
        cardinalFrontIsFrozenFromBotFacing();
        candidateEnumerationIsBoundedAndStable();
        diagnosticSummaryIsBoundedAndStable();
        companionElevationPinsInteriorOrigin();
        airWithSolidSupportSelects();
        scaffoldNeededSelectsWithStablePlan();
        multiLayerPlannedSupportSelects();
        resolverSupportCandidatesCoverSideCeilingAndMultipart();
        breakableTerrainProducesExactClearPlan();
        unbreakableTerrainRejectsEveryCandidate();
        hardProtectedCellsRejectEveryCandidate();
        scaffoldSafetyMatrixRejectsProtectedUnloadedBoundsAndNoPath();
        breakableScaffoldObstructionsAreCleared();
        exactBlockEntityPayloadIsCredited();
        payloadlessPackagedRepairKeepsItsFrozenSite();
        payloadlessDefaultVerificationRemainsFailClosed();
        rawNbtCustodyHashPreservesExactUnicode();
        missingMismatchedForeignAndUnverifiablePayloadsAreRebuilt();
        unsafeReviewedPayloadRejectsAtCatalogBoundary();
        frozenSelectionDoesNotAutoResite();
        SchematicBuildSiteSelectionCodecSelfTest.runAll();
        SchematicBuildSiteAuthorityStoreSelfTest.runAll();
    }

    private static void cardinalFrontIsFrozenFromBotFacing() {
        require("NORTH".equals(SchematicBuildSiteSelector.rotationForFacing(Direction.SOUTH)),
                "canonical +Z front must remain unrotated when the bot faces south");
        require("EAST".equals(SchematicBuildSiteSelector.rotationForFacing(Direction.WEST)),
                "west-facing bot must freeze the clockwise rotation");
        require("SOUTH".equals(SchematicBuildSiteSelector.rotationForFacing(Direction.NORTH)),
                "north-facing bot must freeze the half-turn");
        require("WEST".equals(SchematicBuildSiteSelector.rotationForFacing(Direction.EAST)),
                "east-facing bot must freeze the counter-clockwise rotation");
    }

    private static void candidateEnumerationIsBoundedAndStable() {
        List<SchematicBuildSiteSelector.Offset> first = SchematicBuildSiteSelector.candidateOffsets();
        List<SchematicBuildSiteSelector.Offset> second = SchematicBuildSiteSelector.candidateOffsets();
        require(first.equals(second), "candidate order must be deterministic");
        require(!first.isEmpty() && first.size() <= SchematicBuildSiteSelector.MAX_CANDIDATES,
                "candidate enumeration must be nonempty and bounded");
        require(first.stream().allMatch(offset -> offset.radius() >= SchematicBuildSiteSelector.MIN_RADIUS
                        && offset.radius() <= SchematicBuildSiteSelector.MAX_RADIUS),
                "candidate offsets must remain inside the frozen annulus");
    }

    private static void diagnosticSummaryIsBoundedAndStable() {
        EnumMap<SchematicBuildSiteSelector.RejectionReason, Integer> counts =
                new EnumMap<>(SchematicBuildSiteSelector.RejectionReason.class);
        counts.put(SchematicBuildSiteSelector.RejectionReason.FINAL_CLEAR_UNSAFE, 2);
        counts.put(SchematicBuildSiteSelector.RejectionReason.SCAFFOLD_UNAVAILABLE, 1);
        EnumMap<SchematicBuildSiteSelector.RejectionReason, String> representatives =
                new EnumMap<>(SchematicBuildSiteSelector.RejectionReason.class);
        representatives.put(SchematicBuildSiteSelector.RejectionReason.FINAL_CLEAR_UNSAFE,
                "candidate=1/0/-1;block=minecraft:tall_grass");
        String summary = SchematicBuildSiteSelector.diagnosticSummary(
                "selftest/site", new BlockPos(1, 2, 3), "NORTH", 3, counts, representatives);
        require(summary.equals("schematic=selftest/site bot=1/2/3 rotation=NORTH inspected=3 "
                        + "counts=final_clear_unsafe:2,scaffold_unavailable:1 "
                        + "representatives=final_clear_unsafe@candidate=1/0/-1;block=minecraft:tall_grass"),
                "selector rejection summary must be deterministic and audience-bounded");
        require(summary.length() <= SchematicBuildSiteSelector.MAX_DIAGNOSTIC_SUMMARY_CHARS,
                "selector rejection summary must remain bounded");

        EnumMap<SchematicBuildSiteSelector.RejectionReason, Integer> oversizedCounts =
                new EnumMap<>(SchematicBuildSiteSelector.RejectionReason.class);
        EnumMap<SchematicBuildSiteSelector.RejectionReason, String> oversizedRepresentatives =
                new EnumMap<>(SchematicBuildSiteSelector.RejectionReason.class);
        for (SchematicBuildSiteSelector.RejectionReason reason
                : SchematicBuildSiteSelector.RejectionReason.values()) {
            oversizedCounts.put(reason, SchematicBuildSiteSelector.MAX_CANDIDATES);
            oversizedRepresentatives.put(reason, reason.token() + "\r\n" + "x".repeat(300));
        }
        String bounded = SchematicBuildSiteSelector.diagnosticSummary(
                "s".repeat(300), new BlockPos(1, 2, 3), "NORTH", 256,
                oversizedCounts, oversizedRepresentatives);
        require(bounded.length() == SchematicBuildSiteSelector.MAX_DIAGNOSTIC_SUMMARY_CHARS,
                "oversized selector diagnostics must be truncated at the summary cap");
        require(!bounded.contains("\r") && !bounded.contains("\n"),
                "selector diagnostics must stay on one log line");
        require(bounded.equals(SchematicBuildSiteSelector.diagnosticSummary(
                        "s".repeat(300), new BlockPos(1, 2, 3), "NORTH", 256,
                        oversizedCounts, oversizedRepresentatives)),
                "bounded selector diagnostics must remain deterministic");
    }

    private static void companionElevationPinsInteriorOrigin() {
        int interiorY = -24;
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new FakeWorld(false, false), entry(),
                new BlockPos(0, interiorY, 0), Direction.SOUTH);
        require(selected.selected(),
                "ordinary interior terrain must be accepted as clear work at companion elevation");
        require(selected.origin() != null && selected.origin().getY() == interiorY,
                "site selection must not replace an underground/interior origin with heightmap Y");
    }

    private static void airWithSolidSupportSelects() {
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new FakeWorld(false, false), entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.selected(), "air final cells with solid support must select a site");
        require(selected.origin() != null && selected.candidatesInspected() == 1,
                "the nearest valid candidate must be selected without scanning farther sites");
        require(selected.scaffoldPlan().status() == SchematicScaffoldFeasibility.Status.NOT_NEEDED
                        && selected.scaffoldPlan().positions().isEmpty(),
                "existing sturdy support must not authorize a scaffold footprint");
    }

    private static void scaffoldNeededSelectsWithStablePlan() {
        FakeWorld world = new FakeWorld(false, false, ScaffoldMode.NEEDED);
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                world, entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.selected(), "a legal dirt support proof must admit a scaffold-needed site");
        require(selected.scaffoldPlan().status() == SchematicScaffoldFeasibility.Status.FEASIBLE,
                "scaffold-needed selection must retain a feasible plan");
        require(!selected.scaffoldPlan().positions().isEmpty(),
                "the scaffold-needed plan must retain a nonempty dirt footprint");

        SchematicScaffoldFeasibility.Plan repeat = SchematicScaffoldFeasibility.plan(
                world,
                java.util.Set.of(selected.origin()),
                java.util.Set.of(selected.origin().offset(1, 0, 0)),
                java.util.Set.of(selected.origin().offset(1, 0, 0)),
                List.of(new SchematicScaffoldFeasibility.ActionRequest(
                        selected.origin(), Blocks.BOOKSHELF.defaultBlockState(), true)));
        require(repeat.equals(selected.scaffoldPlan()),
                "the same live facts must produce the same lexicographically stable scaffold plan");
    }

    private static void multiLayerPlannedSupportSelects() {
        SchematicBlueprint.Point lower = new SchematicBlueprint.Point(0, 0, 0);
        SchematicBlueprint.Point upper = new SchematicBlueprint.Point(0, 1, 0);
        SchematicBlueprint.Point navigation = new SchematicBlueprint.Point(1, 0, 0);
        SchematicBlueprint blueprint = new SchematicBlueprint(
                new SchematicBlueprint.Dimensions(1, 2, 1), navigation,
                List.of(
                        new SchematicBlueprint.Cell(lower, "minecraft:bookshelf", Map.of(),
                                "playerengine:schematic/minecraft/bookshelf", null),
                        new SchematicBlueprint.Cell(upper, "minecraft:bookshelf", Map.of(),
                                "playerengine:schematic/minecraft/bookshelf", null)),
                List.of(
                        navigation,
                        new SchematicBlueprint.Point(-1, 1, 0),
                        new SchematicBlueprint.Point(1, 1, 0),
                        new SchematicBlueprint.Point(0, 1, -1),
                        new SchematicBlueprint.Point(0, 1, 1)),
                List.of(navigation));
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new LayeredAirWorld(), catalogEntry(blueprint),
                new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.selected(),
                "a lower final block must be usable as support for a later upper action");
        BlockPos lowerTarget = selected.origin();
        BlockPos upperTarget = lowerTarget.above();
        require(selected.scaffoldPlan().dirtPositions().equals(List.of(lowerTarget.below())),
                "the lower action should use the ordinary ground path and the upper action should not add dirt");
        require(selected.scaffoldPlan().actionPlans().stream()
                        .filter(action -> action.target().equals(upperTarget))
                        .findFirst()
                        .map(action -> action.supportHint() != null
                                && action.supportHint().clickedPos().equals(lowerTarget)
                                && action.supportHint().face() == Direction.UP)
                        .orElse(false),
                "the upper action must freeze the deterministically earlier lower final support");
    }

    private static void resolverSupportCandidatesCoverSideCeilingAndMultipart() {
        BlockPos target = new BlockPos(0, 64, 0);
        BlockState sideState = Blocks.LADDER.defaultBlockState().setValue(
                net.minecraft.world.level.block.LadderBlock.FACING, Direction.EAST);
        SchematicScaffoldFeasibility.Plan side = planAction(
                new RecipeWorld(RecipeMode.SIDE), target, sideState);
        require(side.selectedAction().support() != null
                        && side.selectedAction().support().clickedPos().equals(target.relative(Direction.WEST))
                        && side.selectedAction().support().face() == Direction.EAST,
                "side-attached actions must freeze the lowest legal side support candidate");
        require(side.positions().isEmpty(),
                "an existing side support must not authorize temporary dirt");
        SchematicScaffoldFeasibility.Plan deepSideOnly = planAction(
                new RecipeWorld(RecipeMode.SIDE_TEMPORARY), target, sideState);
        require(!deepSideOnly.plannerProven(),
                "temporary backing dirt must not be admitted for a support-dependent ladder");

        BlockState ceilingState = Blocks.LANTERN.defaultBlockState()
                .setValue(LanternBlock.HANGING, true);
        SchematicScaffoldFeasibility.Plan ceiling = planAction(
                new RecipeWorld(RecipeMode.CEILING), target, ceilingState);
        require(ceiling.selectedAction().support() != null
                        && ceiling.selectedAction().support().clickedPos().equals(target.above())
                        && ceiling.selectedAction().support().face() == Direction.DOWN,
                "ceiling-attached actions must retain the resolver's downward support candidate");
        require(ceiling.positions().isEmpty(),
                "an existing ceiling support must not authorize a dirt footprint");

        BlockState chestPair = Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.TYPE, ChestType.LEFT);
        SchematicScaffoldFeasibility.Plan multipart = planAction(
                new RecipeWorld(RecipeMode.MULTIPART), target, chestPair);
        List<BlockPos> expectedFootprint = VanillaPlacementRecipeResolver.footprint(target, chestPair);
        require(multipart.selectedAction().footprint().equals(expectedFootprint),
                "multipart actions must freeze the exact resolver footprint, including the mate");
    }

    private static SchematicScaffoldFeasibility.Plan planAction(
            RecipeWorld world, BlockPos target, BlockState desired) {
        return SchematicScaffoldFeasibility.plan(
                world,
                java.util.Set.of(target),
                java.util.Set.of(),
                java.util.Set.of(),
                List.of(new SchematicScaffoldFeasibility.ActionRequest(target, desired, true)));
    }

    private static void breakableTerrainProducesExactClearPlan() {
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new FakeWorld(true, false), entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.selected(), "breakable foreign terrain must no longer veto a new build");
        require(selected.candidatesInspected() == 1,
                "the nearest breakable site must be selected without farm-style resiting");
        require(selected.prestateClearPlan().entries().size() == 2,
                "the final conflict and shared required-air/clearance cell must be frozen once each");
        require(selected.prestateClearPlan().entries().stream().allMatch(entry ->
                        entry.expectedState().is(Blocks.SHORT_GRASS)
                                && entry.toolRequirement().expectedState().equals(entry.expectedState())),
                "every clear row must retain its exact live state and matching tool requirement");
    }

    private static void unbreakableTerrainRejectsEveryCandidate() {
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new FakeWorld(true, false, ScaffoldMode.NONE, true),
                entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.status() == SchematicBuildSiteSelector.Status.NO_SAFE_SITE,
                "negative-destroy-speed terrain must still reject admission");
        require(selected.candidatesInspected() == SchematicBuildSiteSelector.MAX_CANDIDATES,
                "unbreakable terrain rejection must remain bounded");
    }

    private static void hardProtectedCellsRejectEveryCandidate() {
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new FakeWorld(false, true), entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.status() == SchematicBuildSiteSelector.Status.NO_SAFE_SITE,
                "hard-protected cells must reject a new candidate");
    }

    private static void scaffoldSafetyMatrixRejectsProtectedUnloadedBoundsAndNoPath() {
        for (ScaffoldMode mode : List.of(
                ScaffoldMode.PROTECTED,
                ScaffoldMode.UNLOADED,
                ScaffoldMode.OUT_OF_BOUNDS,
                ScaffoldMode.NO_SAFE_PATH)) {
            SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                    new FakeWorld(false, false, mode),
                    entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
            require(selected.status() == SchematicBuildSiteSelector.Status.NO_SAFE_SITE,
                    "unsafe scaffold mode must reject every candidate: " + mode);
        }
    }

    private static void breakableScaffoldObstructionsAreCleared() {
        for (ScaffoldMode mode : List.of(ScaffoldMode.VEGETATION, ScaffoldMode.SNOW)) {
            SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                    new FakeWorld(false, false, mode),
                    entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
            require(selected.selected(),
                    "breakable scaffold-path terrain must be cleared rather than vetoing the site: " + mode);
            require(selected.prestateClearPlan().entries().stream().anyMatch(entry ->
                            entry.reason() == SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY
                                    && selected.scaffoldPlan().dirtPositions().contains(entry.position())),
                    "the selected dirt path must freeze its exact breakable prestate: " + mode);
        }
    }

    private static void exactBlockEntityPayloadIsCredited() {
        SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                new PayloadWorld(PayloadMode.EXACT), payloadEntry(emptyPayload()),
                new BlockPos(0, 64, 0), Direction.SOUTH);
        require(selected.selected(),
                "an exact live block entity and reviewed safe payload must be credited as already built");
    }

    private static void payloadlessPackagedRepairKeepsItsFrozenSite() {
        final SchematicCatalogEntry packaged;
        try {
            packaged = SchematicCatalogSelfTest.loadPackagedForMatchTest().entries().get(0);
        } catch (Exception unavailable) {
            throw new AssertionError("packaged repair fixture did not load", unavailable);
        }
        SchematicBlueprint.Cell tableCell = packaged.blueprint().cells().stream()
                .filter(cell -> cell.blockId().equals("minecraft:enchanting_table")).findFirst().orElseThrow();
        require(tableCell.blockEntityPayload() == null,
                "the published revision must retain the omitted table payload that triggered this regression");
        String fingerprint = SchematicBlueprintCodec.semanticFingerprintSha256(packaged.blueprint());
        BlockPos origin = new BlockPos(-1078, 64, 762);
        for (String rotation : List.of("NORTH", "EAST", "SOUTH", "WEST")) {
            Map<BlockPos, BlockState> completed = new HashMap<>();
            packaged.blueprint().cells().stream()
                    .sorted(Comparator.comparingInt((SchematicBlueprint.Cell cell) -> cell.position().y())
                            .thenComparingInt(cell -> cell.position().x())
                            .thenComparingInt(cell -> cell.position().z()))
                    .limit(11)
                    .forEach(cell -> completed.put(
                            SchematicBuildSiteSelector.transformed(origin, cell.position(), rotation),
                            SchematicBuildSiteSelector.rotateState(
                                    SchematicBuildSiteSelector.stateOf(cell), rotation)));
            BlockPos tablePosition = SchematicBuildSiteSelector.transformed(
                    origin, tableCell.position(), rotation);
            EnchantingTableBlockEntity table = new EnchantingTableBlockEntity(
                    tablePosition, Blocks.ENCHANTING_TABLE.defaultBlockState());
            SchematicBuildSiteSelector.WorldView world = new SchematicBuildSiteSelector.WorldView() {
                @Override public void assertServerThread() {}
                @Override public boolean contextAvailable() { return true; }
                @Override
                public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
                    BlockState state = position.getY() < origin.getY() ? Blocks.STONE.defaultBlockState()
                            : completed.getOrDefault(position, Blocks.AIR.defaultBlockState());
                    boolean solid = !state.isAir() && !state.hasBlockEntity();
                    return new SchematicBuildSiteSelector.CellObservation(
                            true, true, true, state, position.equals(tablePosition) ? table : null,
                            false, solid, solid ? EnumSet.allOf(Direction.class) : java.util.Set.of());
                }
                @Override
                public boolean verifyPayload(
                        SchematicBuildSiteSelector.CellObservation observation,
                        BlockEntityPayloadBridge.Payload expected) {
                    return BlockEntityPayloadBridge.verify(
                            TEST_REGISTRIES, observation.blockEntity(), expected);
                }
            };
            SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.inspectFixed(
                    world, packaged, origin, rotation);
            require(selected.selected() && selected.origin().equals(origin)
                            && selected.rotationToken().equals(rotation) && selected.prestateClearPlan().isEmpty(),
                    "the partly built published default table must retain its fixed repair site: " + rotation
                            + " / " + selected.status() + " / " + selected.diagnostics().dominantCategory());
        }
        require(fingerprint.equals(SchematicBlueprintCodec.semanticFingerprintSha256(packaged.blueprint())),
                "default-payload verification must not rewrite the pinned blueprint fingerprint");
    }

    private static void payloadlessDefaultVerificationRemainsFailClosed() {
        BlockPos origin = new BlockPos(0, 64, 0);
        SchematicBuildSiteSelector.Selection credited = SchematicBuildSiteSelector.select(
                new PayloadWorld(PayloadMode.EXACT), payloadEntry(null), origin, Direction.SOUTH);
        require(credited.selected() && credited.prestateClearPlan().isEmpty(),
                "a new-build scan must also credit a verified default table without clearing it");
        require(SchematicBuildSiteSelector.inspectFixed(
                        new PayloadWorld(PayloadMode.MISSING), payloadEntry(null), origin, "WEST").selected(),
                "an absent table block must remain repairable");
        require(BlockEntityPayloadBridge.defaultPayload("minecraft:chest").isEmpty()
                        && BlockEntityPayloadBridge.defaultPayload("minecraft:sign").isEmpty()
                        && BlockEntityPayloadBridge.defaultPayload("other:enchanting_table").isEmpty(),
                "omitted payloads must not authorize unreviewed defaults");

        for (PayloadMode mode : List.of(PayloadMode.MISSING_ENTITY, PayloadMode.MISMATCHED,
                PayloadMode.FOREIGN_ENTITY, PayloadMode.UNSAFE, PayloadMode.UNVERIFIABLE)) {
            for (boolean authoredPayload : List.of(false, true)) {
                SchematicBuildSiteSelector.Selection rejected = SchematicBuildSiteSelector.inspectFixed(
                        new PayloadWorld(mode), payloadEntry(authoredPayload ? emptyPayload() : null),
                        origin, "WEST");
                require(!rejected.selected() && rejected.diagnostics().dominantCategory()
                                == SchematicBuildSiteSelector.RejectionReason.REPLACEMENT_PAYLOAD_MISMATCH,
                        "missing, custom, foreign, unsafe, or unverifiable live data must reject repair: "
                                + mode + " / authored=" + authoredPayload);
            }
        }
    }

    private static void rawNbtCustodyHashPreservesExactUnicode() {
        String composed = "\u00e9";
        String decomposed = "e\u0301";

        CompoundTag composedValue = new CompoundTag();
        composedValue.put("text", StringTag.valueOf(composed));
        CompoundTag decomposedValue = new CompoundTag();
        decomposedValue.put("text", StringTag.valueOf(decomposed));
        require(BlockEntityPayloadBridge.canonicalTagSha256(composedValue)
                        .equals(BlockEntityPayloadBridge.canonicalTagSha256(decomposedValue)),
                "semantic NBT hashing must retain its intentional NFC normalization");
        require(!BlockEntityPayloadBridge.rawCanonicalTagSha256(composedValue)
                        .equals(BlockEntityPayloadBridge.rawCanonicalTagSha256(decomposedValue)),
                "raw prestate hashing must distinguish NFC-equivalent string values");
        EnchantingTableBlockEntity composedTable = new EnchantingTableBlockEntity(
                new BlockPos(0, 64, 0), Blocks.ENCHANTING_TABLE.defaultBlockState());
        composedTable.setCustomName(Component.literal(composed));
        EnchantingTableBlockEntity decomposedTable = new EnchantingTableBlockEntity(
                new BlockPos(0, 64, 0), Blocks.ENCHANTING_TABLE.defaultBlockState());
        decomposedTable.setCustomName(Component.literal(decomposed));
        require(!SchematicBuildSiteSelector.blockEntityContentSha256(TEST_REGISTRIES, composedTable)
                        .equals(SchematicBuildSiteSelector.blockEntityContentSha256(
                                TEST_REGISTRIES, decomposedTable)),
                "selector prestate custody must use the exact raw block-entity hash");

        CompoundTag composedKey = new CompoundTag();
        composedKey.put(composed, StringTag.valueOf("value"));
        CompoundTag decomposedKey = new CompoundTag();
        decomposedKey.put(decomposed, StringTag.valueOf("value"));
        require(BlockEntityPayloadBridge.canonicalTagSha256(composedKey)
                        .equals(BlockEntityPayloadBridge.canonicalTagSha256(decomposedKey)),
                "semantic NBT hashing must retain its intentional NFC-normalized keys");
        require(!BlockEntityPayloadBridge.rawCanonicalTagSha256(composedKey)
                        .equals(BlockEntityPayloadBridge.rawCanonicalTagSha256(decomposedKey)),
                "raw prestate hashing must distinguish NFC-equivalent compound keys");

        CompoundTag firstOrder = new CompoundTag();
        firstOrder.put("z", StringTag.valueOf("last"));
        firstOrder.put("a", StringTag.valueOf("first"));
        CompoundTag secondOrder = new CompoundTag();
        secondOrder.put("a", StringTag.valueOf("first"));
        secondOrder.put("z", StringTag.valueOf("last"));
        String firstHash = BlockEntityPayloadBridge.rawCanonicalTagSha256(firstOrder);
        require(firstHash.equals(BlockEntityPayloadBridge.rawCanonicalTagSha256(firstOrder.copy()))
                        && firstHash.equals(BlockEntityPayloadBridge.rawCanonicalTagSha256(secondOrder)),
                "identical raw NBT must hash stably independent of map insertion order");
    }

    private static void missingMismatchedForeignAndUnverifiablePayloadsAreRebuilt() {
        for (PayloadMode mode : List.of(
                PayloadMode.MISSING,
                PayloadMode.MISMATCHED,
                PayloadMode.FOREIGN,
                PayloadMode.UNVERIFIABLE)) {
            SchematicBuildSiteSelector.Selection selected = SchematicBuildSiteSelector.select(
                    new PayloadWorld(mode), payloadEntry(emptyPayload()),
                    new BlockPos(0, 64, 0), Direction.SOUTH);
            require(selected.selected(),
                    "missing, foreign, or unverifiable prestate must be admitted for exact rebuild: " + mode);
            require(mode == PayloadMode.MISSING
                            ? selected.prestateClearPlan().isEmpty()
                            : selected.prestateClearPlan().entries().size() == 1
                            && selected.prestateClearPlan().entries().get(0).hasBlockEntityContent(),
                    "only occupied block-entity drift must freeze a content-aware clear row: " + mode);
        }
    }

    private static void unsafeReviewedPayloadRejectsAtCatalogBoundary() {
        BlockEntityPayloadBridge.Payload unsafePayload = unsafePayload();
        require(!bridgeSafe(unsafePayload),
                "the production bridge must classify an unsafe payload as unverifiable");
        boolean rejected = false;
        try {
            payloadEntry(unsafePayload);
        } catch (IllegalArgumentException invalid) {
            rejected = "payload_unsafe".equals(invalid.getMessage());
        }
        require(rejected, "an unsafe reviewed payload must reject at the catalog boundary");
    }

    private static void frozenSelectionDoesNotAutoResite() {
        FakeWorld world = new FakeWorld(false, false);
        SchematicBuildSiteSelector.Selection frozen = SchematicBuildSiteSelector.select(
                world, entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(frozen.selected(), "the fixture must first freeze a selected site");
        BlockPos frozenOrigin = frozen.origin();
        world.rejectAll = true;
        SchematicBuildSiteSelector.Selection rescan = SchematicBuildSiteSelector.select(
                world, entry(), new BlockPos(0, 64, 0), Direction.SOUTH);
        require(!rescan.selected(), "a post-freeze rescan must not replace the frozen site");
        require(frozen.selected() && frozen.origin().equals(frozenOrigin),
                "changing live facts after selection must not auto-resite the frozen selection");
    }

    static SchematicCatalogEntry entry() {
        SchematicBlueprint.Point occupied = new SchematicBlueprint.Point(0, 0, 0);
        SchematicBlueprint.Point anchor = new SchematicBlueprint.Point(1, 0, 0);
        return catalogEntry(new SchematicBlueprint(
                new SchematicBlueprint.Dimensions(1, 1, 1), anchor,
                List.of(new SchematicBlueprint.Cell(
                        occupied, "minecraft:bookshelf", Map.of(),
                        "playerengine:schematic/minecraft/bookshelf", null)),
                List.of(anchor), List.of(anchor)));
    }

    private static SchematicCatalogEntry payloadEntry(BlockEntityPayloadBridge.Payload payload) {
        SchematicBlueprint.Point occupied = new SchematicBlueprint.Point(0, 0, 0);
        SchematicBlueprint.Point anchor = new SchematicBlueprint.Point(1, 1, 0);
        return catalogEntry(new SchematicBlueprint(
                new SchematicBlueprint.Dimensions(1, 1, 1), anchor,
                List.of(new SchematicBlueprint.Cell(
                        occupied, "minecraft:enchanting_table", Map.of(),
                        "playerengine:schematic/minecraft/enchanting_table", payload)),
                List.of(anchor), List.of(anchor)));
    }

    private static SchematicCatalogEntry catalogEntry(SchematicBlueprint blueprint) {
        String semantic = SchematicBlueprintCodec.semanticFingerprintSha256(blueprint);
        return new SchematicCatalogEntry(
                "selftest/site",
                "selftest_site",
                "default",
                true,
                1,
                SchematicCatalogEntry.Availability.BUILD_AND_REPAIR,
                "Self-test site",
                "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.name",
                "Self-test site fixture",
                new SchematicCatalogEntry.ShortDescriptions("Unfinished self-test site", "Self-test site"),
                new SchematicCatalogEntry.ShortDescriptionKeys(
                        "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.in_progress_description",
                        "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.completed_description"),
                blueprint.dimensions(),
                "+Z",
                blueprint.navigationAnchor(),
                blueprint.requiredAirCells(),
                blueprint.actionClearanceCells(),
                "playerengine:schematic_catalog/v1/selftest.nbt",
                "0".repeat(64),
                List.of("self-test site"),
                List.of("not a self-test site"),
                List.of("self-test item"),
                List.of("one bookshelf"),
                semantic,
                EnumSet.allOf(SchematicBlueprint.CardinalRotation.class),
                blueprint);
    }

    private static BlockEntityPayloadBridge.Payload emptyPayload() {
        return new BlockEntityPayloadBridge.Payload(
                "minecraft:enchanting_table",
                "playerengine:empty-enchanting-table-v1",
                BlockEntityPayloadBridge.SafetyClass.SAFE_METADATA,
                new BlockEntityPayloadBridge.MapValue(Map.of()));
    }

    private static BlockEntityPayloadBridge.Payload unsafePayload() {
        return new BlockEntityPayloadBridge.Payload(
                "minecraft:enchanting_table",
                "playerengine:empty-enchanting-table-v1",
                BlockEntityPayloadBridge.SafetyClass.UNSAFE_DENIED,
                new BlockEntityPayloadBridge.MapValue(Map.of()));
    }

    private static boolean bridgeSafe(BlockEntityPayloadBridge.Payload payload) {
        try {
            return BlockEntityPayloadBridge.safe(
                    BlockEntityPayloadBridge.requireAdapter(payload), payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private enum ScaffoldMode {
        NONE,
        NEEDED,
        PROTECTED,
        UNLOADED,
        OUT_OF_BOUNDS,
        NO_SAFE_PATH,
        VEGETATION,
        SNOW
    }

    private enum PayloadMode {
        EXACT,
        MISSING,
        MISSING_ENTITY,
        MISMATCHED,
        FOREIGN,
        FOREIGN_ENTITY,
        UNSAFE,
        UNVERIFIABLE
    }

    private static final class FakeWorld implements SchematicBuildSiteSelector.WorldView {
        private final boolean obstructFinalCells;
        private final boolean protectFinalCells;
        private final ScaffoldMode scaffoldMode;
        private final boolean unbreakableFinalCells;
        private boolean rejectAll;

        private FakeWorld(
                boolean obstructFinalCells,
                boolean protectFinalCells) {
            this(obstructFinalCells, protectFinalCells, ScaffoldMode.NONE, false);
        }

        private FakeWorld(
                boolean obstructFinalCells,
                boolean protectFinalCells,
                ScaffoldMode scaffoldMode) {
            this(obstructFinalCells, protectFinalCells, scaffoldMode, false);
        }

        private FakeWorld(
                boolean obstructFinalCells,
                boolean protectFinalCells,
                ScaffoldMode scaffoldMode,
                boolean unbreakableFinalCells) {
            this.obstructFinalCells = obstructFinalCells;
            this.protectFinalCells = protectFinalCells;
            this.scaffoldMode = scaffoldMode;
            this.unbreakableFinalCells = unbreakableFinalCells;
        }

        @Override public void assertServerThread() {}

        @Override public boolean contextAvailable() { return true; }

        @Override
        public boolean finalStateSurvivesSupportRemoval(
                BlockPos dependent, BlockState desired, BlockPos support) {
            return true;
        }

        @Override
        public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
            BlockState state;
            boolean sturdy;
            boolean loaded = true;
            boolean inWorldBounds = true;
            boolean withinWorldBorder = true;
            boolean protectedCell = protectFinalCells && position.getY() >= 64;
            if (position.getY() < 64) {
                if (scaffoldMode == ScaffoldMode.NO_SAFE_PATH) {
                    state = Blocks.AIR.defaultBlockState();
                    sturdy = false;
                } else if (position.getY() == 63
                        && scaffoldMode != ScaffoldMode.NONE) {
                    state = scaffoldMode == ScaffoldMode.VEGETATION
                            ? Blocks.SHORT_GRASS.defaultBlockState()
                            : scaffoldMode == ScaffoldMode.SNOW
                            ? Blocks.SNOW.defaultBlockState()
                            : Blocks.AIR.defaultBlockState();
                    sturdy = false;
                    protectedCell |= scaffoldMode == ScaffoldMode.PROTECTED;
                    if (scaffoldMode == ScaffoldMode.UNLOADED) loaded = false;
                    if (scaffoldMode == ScaffoldMode.OUT_OF_BOUNDS) inWorldBounds = false;
                } else {
                    state = Blocks.STONE.defaultBlockState();
                    sturdy = true;
                }
            } else if (rejectAll || obstructFinalCells) {
                state = rejectAll || unbreakableFinalCells
                        ? Blocks.BEDROCK.defaultBlockState()
                        : Blocks.SHORT_GRASS.defaultBlockState();
                sturdy = false;
            } else {
                state = Blocks.AIR.defaultBlockState();
                sturdy = false;
            }
            return new SchematicBuildSiteSelector.CellObservation(
                    loaded, inWorldBounds, withinWorldBorder, state,
                    null, protectedCell,
                    sturdy, sturdy ? java.util.Set.of(Direction.UP) : java.util.Set.of(),
                    (rejectAll || unbreakableFinalCells) && position.getY() >= 64 ? -1.0F
                            : state.isAir() ? 0.0F : 1.0F);
        }

    }

    static final class LayeredAirWorld implements SchematicBuildSiteSelector.WorldView {
        @Override public void assertServerThread() {}

        @Override public boolean contextAvailable() { return true; }

        @Override
        public boolean finalStateSurvivesSupportRemoval(
                BlockPos dependent, BlockState desired, BlockPos support) {
            return true;
        }

        @Override
        public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
            boolean sturdy = position.getY() <= 62;
            BlockState state = sturdy
                    ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
            return new SchematicBuildSiteSelector.CellObservation(
                    true, true, true, state, null, false, sturdy,
                    sturdy ? java.util.Set.of(Direction.UP) : java.util.Set.of(),
                    state.isAir() ? 0.0F : 1.0F);
        }

    }

    private enum RecipeMode {
        SIDE,
        SIDE_TEMPORARY,
        CEILING,
        MULTIPART
    }

    /** Minimal face-aware fake for the resolver-derived side, ceiling, and multipart fixtures. */
    private static final class RecipeWorld implements SchematicBuildSiteSelector.WorldView {
        private final RecipeMode mode;

        private RecipeWorld(RecipeMode mode) {
            this.mode = mode;
        }

        @Override public void assertServerThread() {}

        @Override public boolean contextAvailable() { return true; }

        @Override
        public boolean finalStateSurvivesSupportRemoval(
                BlockPos dependent, BlockState desired, BlockPos support) {
            return !desired.is(Blocks.LADDER);
        }

        @Override
        public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
            BlockState state = Blocks.AIR.defaultBlockState();
            java.util.Set<Direction> sturdy = java.util.Set.of();
            if (position.getY() < 64) {
                state = Blocks.STONE.defaultBlockState();
                sturdy = java.util.Set.of(Direction.UP);
            }
            BlockPos target = new BlockPos(0, 64, 0);
            if (mode == RecipeMode.SIDE
                    && position.equals(target.relative(Direction.WEST))) {
                state = Blocks.STONE.defaultBlockState();
                sturdy = java.util.Set.of(Direction.EAST);
            }
            if (mode == RecipeMode.CEILING && position.equals(target.above())) {
                state = Blocks.STONE.defaultBlockState();
                sturdy = java.util.Set.of(Direction.DOWN);
            } else if (mode == RecipeMode.CEILING && position.getY() == 64
                    && Math.abs(position.getX() - target.getX())
                    + Math.abs(position.getZ() - target.getZ()) == 1) {
                state = Blocks.SHORT_GRASS.defaultBlockState();
            }
            return new SchematicBuildSiteSelector.CellObservation(
                    true, true, true, state, null, false,
                    sturdy.contains(Direction.UP), sturdy);
        }

    }

    private static final class PayloadWorld implements SchematicBuildSiteSelector.WorldView {
        private final PayloadMode mode;
        private final BlockEntity liveEntity;

        private PayloadWorld(PayloadMode mode) {
            this.mode = mode;
            this.liveEntity = switch (mode) {
                case EXACT, UNVERIFIABLE -> new EnchantingTableBlockEntity(
                        new BlockPos(0, 64, 0), Blocks.ENCHANTING_TABLE.defaultBlockState());
                case MISSING, MISSING_ENTITY -> null;
                case MISMATCHED -> mismatchedTable();
                case FOREIGN, FOREIGN_ENTITY -> new ChestBlockEntity(
                        new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState());
                case UNSAFE -> new EnchantingTableBlockEntity(
                        new BlockPos(0, 64, 0), Blocks.ENCHANTING_TABLE.defaultBlockState()) {
                    @Override
                    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
                        super.saveAdditional(tag, registries);
                        tag.putString("Command", "denied fixture");
                    }
                };
            };
        }

        private static BlockEntity mismatchedTable() {
            EnchantingTableBlockEntity table = new EnchantingTableBlockEntity(
                    new BlockPos(0, 64, 0), Blocks.ENCHANTING_TABLE.defaultBlockState());
            table.setCustomName(Component.literal("mismatched fixture"));
            return table;
        }

        @Override public void assertServerThread() {}

        @Override public boolean contextAvailable() { return true; }

        @Override
        public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
            if (position.getY() == 64) {
                BlockState state = mode == PayloadMode.MISSING
                        ? Blocks.AIR.defaultBlockState()
                        : mode == PayloadMode.FOREIGN
                        ? Blocks.CHEST.defaultBlockState()
                        : Blocks.ENCHANTING_TABLE.defaultBlockState();
                return new SchematicBuildSiteSelector.CellObservation(
                        true, true, true, state, liveEntity, false, false,
                        java.util.Set.of(), state.isAir() ? 0.0F : 1.0F);
            }
            if (position.getY() == 65) {
                return new SchematicBuildSiteSelector.CellObservation(
                        true, true, true, Blocks.AIR.defaultBlockState(),
                        null, false, false);
            }
            return new SchematicBuildSiteSelector.CellObservation(
                    true, true, true, Blocks.STONE.defaultBlockState(),
                    null, false, true);
        }


        @Override
        public boolean verifyPayload(
                SchematicBuildSiteSelector.CellObservation observation,
                BlockEntityPayloadBridge.Payload expected) {
            return mode != PayloadMode.UNVERIFIABLE
                    && BlockEntityPayloadBridge.verify(TEST_REGISTRIES, observation.blockEntity(), expected);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
