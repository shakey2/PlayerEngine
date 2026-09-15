package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.nio.charset.StandardCharsets;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** Executable codec fixtures for restart authority, corruption rejection, and frozen-empty state. */
public final class SchematicBuildSiteSelectionCodecSelfTest {
    private static final String ORIENTED_FINGERPRINT = "e".repeat(64);
    private SchematicBuildSiteSelectionCodecSelfTest() {
    }

    public static void runAll() {
        roundTripRetainsEveryFrozenField();
        completeClearCapacityRoundTripsWithinEnvelope();
        corruptionFailsClosed();
        prestateRowsRejectTampering();
        compatibilityConstructorsRemainNoClear();
        frozenEmptyRoundTripIsExplicit();
        opaqueResolverReceiptRequiresResolverIssuer();
        uninspectedNewBuildRetainsCatalogIdentity();
    }

    private static void uninspectedNewBuildRetainsCatalogIdentity() {
        var entry = SchematicBuildSiteSelectorSelfTest.entry();
        BlockPos origin = new BlockPos(-170, -20, 93);
        var selection = SchematicBuildSiteSelector.inspectBuildCandidate(
                (net.minecraft.server.level.ServerLevel) null, entry, origin, "WEST");
        var task = SchematicBuildTask.newBuild(entry, origin, "WEST",
                SchematicBuildTask.BuildPolicy.survival(), ignored -> { });
        var authority = SchematicBuildSiteSelectionCodec.Authority.freeze(
                selection, entry, "a".repeat(64), task.orientedHash(), false);
        SchematicBuildSiteSelectionCodec.validateAgainstCatalog(authority, entry, task.orientedHash());
        var restored = SchematicBuildSiteSelectionCodec.decode(SchematicBuildSiteSelectionCodec.encode(authority));
        SchematicBuildSiteSelectionCodec.validateAgainstCatalog(restored, entry, task.orientedHash());
        require(restored.selection().origin().equals(origin)
                        && restored.selection().rotationToken().equals("WEST")
                        && restored.selection().candidatesInspected() == 0
                        && restored.selection().prestateClearPlan().isEmpty()
                        && restored.selection().scaffoldPlan().actionPlans().isEmpty(),
                "new-build durable identity must round-trip without a site or preview proof");
        expectFailure(() -> SchematicBuildSiteSelectionCodec.validateAgainstCatalog(
                restored, entry, "b".repeat(64)), "uninspected admission must retain catalog orientation integrity");
    }

    private static void roundTripRetainsEveryFrozenField() {
        Fixture fixture = fixture(true);
        SchematicBuildSiteSelectionCodec.Authority authority =
                SchematicBuildSiteSelectionCodec.Authority.freeze(
                        fixture.selection(), fixture.identity(), fixture.dimensions(),
                        fixture.orientedFingerprint());
        byte[] first = SchematicBuildSiteSelectionCodec.encode(authority);
        SchematicBuildSiteSelectionCodec.Authority restored =
                SchematicBuildSiteSelectionCodec.decode(first);
        byte[] second = SchematicBuildSiteSelectionCodec.encode(restored);

        require(Arrays.equals(first, second), "site authority encoding must be deterministic");
        require(restored.selection().equals(fixture.selection()),
                "restart decode must reconstruct the exact immutable Selection");
        require(restored.identity().equals(fixture.identity()),
                "catalog and policy identity must survive restart");
        require(restored.identity().freeBuilding(),
                "Free Building authority must survive restart");
        require(restored.dimensions().equals(fixture.dimensions()),
                "dimension caps/linkage must survive restart");
        require(!restored.frozenScaffoldEmpty() && restored.scaffold().size() == 1,
                "scaffold positions and dirt ownership must survive restart");
        require(restored.selection().scaffoldPlan().selectedAction().interactionPlan() != null,
                "frozen checkpoint retains executable resolver click and aim authority");
        require(restored.selection().prestateClearPlan().equals(fixture.selection().prestateClearPlan()),
                "restart decode must reconstruct the exact prestate clear authority");
        require(restored.selection().prestateClearPlan().entries().size() == 4,
                "all prestate clear rows must survive restart");
        require(restored.selection().prestateClearPlan().entries().get(2).hasBlockEntityContent(),
                "block-entity content hash must survive restart");
        List<BlockPos> finalCells = restored.selection().scaffoldPlan().actionPlans().stream()
                .map(SchematicScaffoldFeasibility.ActionPlan::target).toList();
        require(SchematicScaffoldFeasibility.permanentFoundationPositions(finalCells,
                        java.util.Set.copyOf(restored.selection().scaffoldPlan().dirtPositions()))
                        .equals(List.of(finalCells.get(0).below())),
                "serialized frozen positions must retain foundation lifetime without changing receipt schema");
    }

    private static void completeClearCapacityRoundTripsWithinEnvelope() {
        Fixture fixture = fixture(false);
        BlockState stone = Blocks.STONE.defaultBlockState();
        FarmBreakToolRequirement tool = FarmBreakToolRequirement.none(stone);
        ArrayList<SchematicPrestateClearPlan.Entry> rows = new ArrayList<>(
                SchematicPrestateClearPlan.MAX_ENTRIES);
        int side = 21;
        for (int index = 0; index < SchematicPrestateClearPlan.MAX_ENTRIES; index++) {
            rows.add(new SchematicPrestateClearPlan.Entry(
                    new BlockPos(32 + index % side,
                            32 + (index / side) % side,
                            32 + index / (side * side)), stone, "", tool,
                    SchematicPrestateClearPlan.Reason.FINAL_CONFLICT));
        }
        SchematicBuildSiteSelector.Selection base = fixture.selection();
        SchematicBuildSiteSelector.Selection maximum = new SchematicBuildSiteSelector.Selection(
                base.status(), base.origin(), base.rotationToken(), base.collisionAnchor(),
                base.candidatesInspected(), base.scaffoldPlan(),
                new SchematicPrestateClearPlan(rows));
        SchematicBuildSiteSelectionCodec.Authority authority =
                SchematicBuildSiteSelectionCodec.Authority.freeze(
                        maximum, fixture.identity(), fixture.dimensions(),
                        fixture.orientedFingerprint());
        byte[] encoded = SchematicBuildSiteSelectionCodec.encode(authority);
        require(encoded.length <= SchematicBuildSiteSelectionCodec.MAX_BYTES,
                "complete ordinary-terrain clear authority must fit the durable envelope");
        require(SchematicBuildSiteSelectionCodec.decode(encoded).selection()
                        .prestateClearPlan().entries().size()
                        == SchematicPrestateClearPlan.MAX_ENTRIES,
                "complete ordinary-terrain clear authority must survive restart exactly");
    }

    private static void corruptionFailsClosed() {
        Fixture fixture = fixture(true);
        byte[] encoded = SchematicBuildSiteSelectionCodec.encode(
                fixture.selection(), fixture.identity(), fixture.dimensions(),
                fixture.orientedFingerprint());

        byte[] unknownVersion = encoded.clone();
        unknownVersion[7] = (byte) (unknownVersion[7] + 1);
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(unknownVersion),
                "unknown codec versions must fail closed");

        byte[] malformedFlag = encoded.clone();
        malformedFlag[8] = 2;
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(malformedFlag),
                "malformed boolean fields must fail closed");

        byte[] truncated = Arrays.copyOf(encoded, encoded.length - 1);
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(truncated),
                "truncated authorities must fail closed");

        byte[] digestDrift = encoded.clone();
        digestDrift[digestDrift.length - 1] ^= 1;
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(digestDrift),
                "inconsistent authority digests must fail closed");

        BlockPos first = fixture.selection().scaffoldPlan().dirtPositions().get(0);
        List<SchematicBuildSiteSelectionCodec.ScaffoldEntry> duplicate = List.of(
                SchematicBuildSiteSelectionCodec.ScaffoldEntry.dirt(first),
                SchematicBuildSiteSelectionCodec.ScaffoldEntry.dirt(first));
        expectFailure(() -> new SchematicBuildSiteSelectionCodec.Authority(
                        fixture.selection(), fixture.identity(), fixture.dimensions(),
                        fixture.orientedFingerprint(), false, duplicate, null),
                "duplicate scaffold ownership entries must fail closed");
        expectFailure(() -> new SchematicBuildSiteSelectionCodec.ScaffoldEntry(
                        new BlockPos(30_000_001, 64, 0), SchematicBuildSiteSelectionCodec.DIRT_OWNER),
                "out-of-bounds scaffold positions must fail closed");
        expectFailure(() -> new SchematicBuildSiteSelectionCodec.Authority(
                        fixture.selection(), fixture.identity(), fixture.dimensions(),
                        fixture.orientedFingerprint(), false,
                        List.of(
                                SchematicBuildSiteSelectionCodec.ScaffoldEntry.dirt(first),
                                SchematicBuildSiteSelectionCodec.ScaffoldEntry.dirt(first.above())),
                        null),
                "unrelated extra dirt must fail closed");
        expectFailure(() -> new SchematicBuildSiteSelectionCodec.Authority(
                        fixture.selection(), fixture.identity(), fixture.dimensions(),
                        fixture.orientedFingerprint(), false,
                        List.of(new SchematicBuildSiteSelectionCodec.ScaffoldEntry(
                                first, "foreign")), null),
                "foreign scaffold ownership must fail closed");
    }

    private static void frozenEmptyRoundTripIsExplicit() {
        Fixture fixture = fixture(false);
        SchematicBuildSiteSelectionCodec.Authority authority =
                SchematicBuildSiteSelectionCodec.Authority.freeze(
                        fixture.selection(), fixture.identity(), fixture.dimensions(),
                        fixture.orientedFingerprint());
        require(authority.frozenScaffoldEmpty(), "empty dirt plans must carry an explicit frozen-empty flag");
        SchematicBuildSiteSelectionCodec.Authority restored =
                SchematicBuildSiteSelectionCodec.decode(SchematicBuildSiteSelectionCodec.encode(authority));
        require(restored.frozenScaffoldEmpty()
                        && restored.selection().scaffoldPlan().dirtPositions().isEmpty(),
                "restart must preserve a frozen empty scaffold rather than reopening site selection");
    }

    private static void opaqueResolverReceiptRequiresResolverIssuer() {
        Fixture fixture = fixture(false);
        expectRuntimeFailure(() -> SchematicBuildSiteSelectionCodec.withResolverInteractions(
                        fixture.selection(), null),
                "caller data cannot launder a resolver preview without an opaque receipt");
    }

    private static void prestateRowsRejectTampering() {
        Fixture fixture = fixture(true);
        byte[] encoded = SchematicBuildSiteSelectionCodec.encode(
                fixture.selection(), fixture.identity(), fixture.dimensions(),
                fixture.orientedFingerprint());
        byte[] reason = "FINAL_CONFLICT".getBytes(StandardCharsets.UTF_8);
        int reasonOffset = indexOf(encoded, reason);
        require(reasonOffset >= 0, "fixture must encode a clear reason");

        byte[] bitTamper = encoded.clone();
        bitTamper[reasonOffset] ^= 1;
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(bitTamper),
                "clear-row bit tamper must fail closed");

        byte[] unknownReason = encoded.clone();
        byte[] replacement = "UNKNOWN_REASON".getBytes(StandardCharsets.UTF_8);
        require(replacement.length == reason.length, "test reason replacement must preserve width");
        System.arraycopy(replacement, 0, unknownReason, reasonOffset, replacement.length);
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(unknownReason),
                "unknown clear reason must fail closed");

        byte[] rowDeletion = new byte[encoded.length - 1];
        System.arraycopy(encoded, 0, rowDeletion, 0, reasonOffset);
        System.arraycopy(encoded, reasonOffset + 1, rowDeletion, reasonOffset,
                encoded.length - reasonOffset - 1);
        expectFailure(() -> SchematicBuildSiteSelectionCodec.decode(rowDeletion),
                "clear-row byte deletion must fail closed");

        SchematicPrestateClearPlan.Entry entry = fixture.selection().prestateClearPlan().entries().get(0);
        expectRuntimeFailure(() -> new SchematicPrestateClearPlan.Entry(
                        new BlockPos(50, 64, 20), entry.expectedState(), "bad-hash",
                        entry.toolRequirement(), entry.reason()),
                "bad clear-row hash must fail closed");
        expectRuntimeFailure(() -> new SchematicPrestateClearPlan.Entry(
                        new BlockPos(51, 64, 20), entry.expectedState(), "",
                        FarmBreakToolRequirement.none(Blocks.STONE.defaultBlockState()), entry.reason()),
                "clear-row tool/state drift must fail closed");

        ArrayList<SchematicPrestateClearPlan.Entry> tooMany = new ArrayList<>();
        for (int index = 0; index <= SchematicPrestateClearPlan.MAX_ENTRIES; index++) {
            BlockPos position = new BlockPos(100 + index, 64, 20);
            tooMany.add(new SchematicPrestateClearPlan.Entry(
                    position, Blocks.DIRT.defaultBlockState(), "",
                    FarmBreakToolRequirement.none(Blocks.DIRT.defaultBlockState()),
                    SchematicPrestateClearPlan.Reason.FINAL_CONFLICT));
        }
        expectRuntimeFailure(() -> new SchematicPrestateClearPlan(tooMany),
                "oversize clear authority must fail closed");
        expectRuntimeFailure(() -> new SchematicPrestateClearPlan(List.of(entry, entry)),
                "duplicate clear positions must fail closed");
    }

    private static void compatibilityConstructorsRemainNoClear() {
        SchematicBuildSiteSelector.Selection legacy = new SchematicBuildSiteSelector.Selection(
                SchematicBuildSiteSelector.Status.SELECTED, new BlockPos(10, 64, 20),
                "NORTH", null, 1, SchematicScaffoldFeasibility.Plan.withoutScaffold(List.of()));
        require(legacy.prestateClearPlan().isEmpty(),
                "legacy selection constructor must explicitly carry no clear authority");
        SchematicBuildSiteSelectionCodec.Identity identity = new SchematicBuildSiteSelectionCodec.Identity(
                "example@7:" + "a".repeat(64), 7, "a".repeat(64), "b".repeat(64),
                "c".repeat(64), false);
        SchematicBuildSiteSelectionCodec.Authority authority =
                SchematicBuildSiteSelectionCodec.Authority.freeze(
                        legacy, identity, new SchematicBlueprint.Dimensions(1, 1, 1),
                        ORIENTED_FINGERPRINT);
        SchematicBuildSiteSelectionCodec.Authority restored =
                SchematicBuildSiteSelectionCodec.decode(SchematicBuildSiteSelectionCodec.encode(authority));
        require(restored.selection().prestateClearPlan().isEmpty(),
                "new-format decode must preserve an explicit empty legacy plan");
    }

    private static Fixture fixture(boolean scaffoldNeeded) {
        BlockPos target = new BlockPos(10, 64, 20);
        BlockPos support = target.below();
        SchematicScaffoldFeasibility.ActionPlan action = new SchematicScaffoldFeasibility.ActionPlan(
                target, Blocks.BOOKSHELF.defaultBlockState(),
                new VanillaPlacementRecipeResolver.SupportHint(support, Direction.UP),
                new VanillaPlacementRecipeResolver.InteractionPlan(
                        target, support, Direction.UP,
                        Vec3.atCenterOf(support).add(0.0D, 0.5D, 0.0D),
                        0.0F, 0.0F, false, List.of(target)),
                List.of(target), true);
        List<BlockPos> dirt = scaffoldNeeded ? List.of(target.below()) : List.of();
        SchematicScaffoldFeasibility.Plan plan = scaffoldNeeded
                ? SchematicScaffoldFeasibility.Plan.feasible(dirt, List.of(action))
                : SchematicScaffoldFeasibility.Plan.withoutScaffold(List.of(action));
        SchematicBuildSiteSelector.Selection selection = new SchematicBuildSiteSelector.Selection(
                SchematicBuildSiteSelector.Status.SELECTED, target, "NORTH", null, 1, plan,
                clearPlanFixture());
        SchematicBuildSiteSelectionCodec.Identity identity = new SchematicBuildSiteSelectionCodec.Identity(
                "example@7:" + "a".repeat(64), 7, "a".repeat(64), "b".repeat(64),
                "c".repeat(64), true);
        return new Fixture(selection, identity, new SchematicBlueprint.Dimensions(1, 1, 1),
                ORIENTED_FINGERPRINT);
    }

    private static SchematicPrestateClearPlan clearPlanFixture() {
        return new SchematicPrestateClearPlan(List.of(
                new SchematicPrestateClearPlan.Entry(
                        new BlockPos(7, 64, 20), Blocks.DIRT.defaultBlockState(), "",
                        FarmBreakToolRequirement.none(Blocks.DIRT.defaultBlockState()),
                        SchematicPrestateClearPlan.Reason.FINAL_CONFLICT),
                new SchematicPrestateClearPlan.Entry(
                        new BlockPos(8, 64, 20), Blocks.STONE.defaultBlockState(), "",
                        new FarmBreakToolRequirement(
                                FarmBreakToolRequirement.Kind.STANDARD,
                                FarmBreakToolRequirement.Family.PICKAXE,
                                FarmBreakToolRequirement.StandardTier.WOOD,
                                Blocks.STONE.defaultBlockState()),
                        SchematicPrestateClearPlan.Reason.REQUIRED_AIR),
                new SchematicPrestateClearPlan.Entry(
                        new BlockPos(9, 64, 20), Blocks.BOOKSHELF.defaultBlockState(), "a".repeat(64),
                        FarmBreakToolRequirement.custom(Blocks.BOOKSHELF.defaultBlockState()),
                        SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE),
                new SchematicPrestateClearPlan.Entry(
                        new BlockPos(11, 64, 20), Blocks.NETHERRACK.defaultBlockState(), "",
                        FarmBreakToolRequirement.none(Blocks.NETHERRACK.defaultBlockState()),
                        SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY)));
    }

    private static int indexOf(byte[] source, byte[] needle) {
        outer:
        for (int start = 0; start <= source.length - needle.length; start++) {
            for (int offset = 0; offset < needle.length; offset++) {
                if (source[start + offset] != needle[offset]) continue outer;
            }
            return start;
        }
        return -1;
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void expectRuntimeFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private record Fixture(
            SchematicBuildSiteSelector.Selection selection,
            SchematicBuildSiteSelectionCodec.Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String orientedFingerprint) {
    }
}
