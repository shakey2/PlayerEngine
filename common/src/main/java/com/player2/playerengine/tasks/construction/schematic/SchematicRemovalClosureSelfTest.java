package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.SnowyDirtBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Deterministic contract checks for the bounded compound-removal authority. */
public final class SchematicRemovalClosureSelfTest {
    private SchematicRemovalClosureSelfTest() {}

    public static void runAll() {
        doublePlantOrdersUpperBeforeLowerAndDigestsStably();
        attachedBlockOrdersDependentBeforeSupport();
        omittedClosureMembersFailClosed();
        checkpointReceiptUnitIdsBindCanonicalClosureIdentity();
        singletonVegetationUsesFrozenStagesAndLivePhysicsFence();
        runProductionCompoundAcceptance();
    }

    private static void singletonVegetationUsesFrozenStagesAndLivePhysicsFence() {
        BlockPos target = new BlockPos(-3, 64, 5);
        BlockState grass = Blocks.SHORT_GRASS.defaultBlockState();
        SchematicPrestateClearPlan.RemovalClosure closure =
                SchematicPrestateClearPlan.RemovalClosure.singleton(entry(target, grass));
        LevelAccessor world = readOnlyWorld(Map.of(
                target, grass,
                target.below(), Blocks.GRASS_BLOCK.defaultBlockState()));
        LevelAccessor compoundPreviewForbidden = (LevelAccessor) Proxy.newProxyInstance(
                LevelAccessor.class.getClassLoader(), new Class<?>[] {LevelAccessor.class},
                (proxy, method, args) -> {
                    throw new AssertionError("singleton proof touched compound preview state");
                });

        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof proof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        compoundPreviewForbidden, closure, ignored -> true);
        SchematicBuildTask.PrestateExecutionAuthority authority =
                SchematicBuildTask.prestateExecutionAuthority(
                        "minecraft:overworld", closure, 0, proof);
        SchematicBuildTask.RecoveredPrestateDecision decision =
                SchematicBuildTask.recoveredPrestateDecision(
                        authority, authority.descriptorBeforeFingerprint(),
                        authority.receiptAfterFingerprint(),
                        authority.descriptorBeforeFingerprint(), true, false);
        require(proof != null
                        && proof.statesAtPrefix(0).equals(List.of(grass))
                        && proof.statesAtPrefix(1).equals(List.of(Blocks.AIR.defaultBlockState()))
                        && authority.executionState().equals(grass)
                        && decision.action()
                        == SchematicBuildTask.RecoveredPrestateAction.RECONSTRUCT_BEFORE
                        && VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        world, target, grass, null, -1, ignored -> true),
                "singleton vegetation drifted before authorized execution or lost its live fence");
    }

    private static void checkpointReceiptUnitIdsBindCanonicalClosureIdentity() {
        BlockPos target = new BlockPos(-4, 2, 7);
        SchematicBuildCheckpoint.ClosureMemberIdentity identity =
                new SchematicBuildCheckpoint.ClosureMemberIdentity(
                        "closure-id", "closure-digest", "double_plant:-4,2,7", 1, 2);
        String unitId = SchematicBuildCheckpoint.prestateUnitId(identity, target);
        require(unitId.equals("prestate_clear_1_-4_2_7"),
                "prestate receipt unit id is not the canonical token-safe identity");

        SchematicBuildCheckpoint.UnitReceipt receipt =
                new SchematicBuildCheckpoint.UnitReceipt(
                        0, unitId, target, "before", "after", 0, true, false, identity);
        SchematicBuildCheckpoint.PendingReceipt pending =
                new SchematicBuildCheckpoint.PendingReceipt(
                        0, unitId, target, "after", 0, 0,
                        false, false, identity, "before");
        require(receipt.closureMember().equals(identity)
                        && pending.closureMember().equals(identity),
                "checkpoint receipt did not retain the full closure authority");

        expectFailure(() -> new SchematicBuildCheckpoint.UnitReceipt(
                        0, "wrong", target, "before", "after", 0, true, false, identity),
                "unit receipt accepted a non-canonical closure unit id");
        expectFailure(() -> new SchematicBuildCheckpoint.PendingReceipt(
                        0, "wrong", target, "after", 0, 0,
                        false, false, identity, "before"),
                "pending receipt accepted a non-canonical closure unit id");
    }

    private static void doublePlantOrdersUpperBeforeLowerAndDigestsStably() {
        BlockPos lowerPos = new BlockPos(4, 2, 7);
        BlockPos upperPos = lowerPos.above();
        BlockState lowerState = Blocks.SUNFLOWER.defaultBlockState()
                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER);
        BlockState upperState = lowerState
                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
        SchematicPrestateClearPlan.Entry lower = entry(lowerPos, lowerState);
        SchematicPrestateClearPlan.Entry upper = entry(upperPos, upperState);
        String upperId = SchematicPrestateClearPlan.RemovalClosure.memberId(
                SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT, upperPos);
        String lowerId = SchematicPrestateClearPlan.RemovalClosure.memberId(
                SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT, lowerPos);
        SchematicPrestateClearPlan.RemovalDependency edge =
                new SchematicPrestateClearPlan.RemovalDependency(upperId, lowerId);

        SchematicPrestateClearPlan.RemovalClosure first =
                SchematicPrestateClearPlan.RemovalClosure.create(
                        SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT,
                        List.of(lower, upper), List.of(edge));
        SchematicPrestateClearPlan.RemovalClosure second =
                SchematicPrestateClearPlan.RemovalClosure.create(
                        SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT,
                        List.of(upper, lower), List.of(edge));

        require(first.orderedMembers().stream().map(
                        SchematicPrestateClearPlan.RemovalMember::position).toList()
                        .equals(List.of(upperPos, lowerPos)),
                "double-plant closure did not order upper before lower");
        require(first.dependencies().equals(List.of(edge)),
                "double-plant closure lost its dependency edge");
        require(first.closureId().equals(second.closureId())
                        && first.digest().equals(second.digest()),
                "compound closure identity depends on supplied member order");

        SchematicPrestateClearPlan plan = new SchematicPrestateClearPlan(
                List.of(lower, upper), List.of(first));
        require(plan.hasCompoundClosure()
                        && plan.orderedClosureMembers().size() == 2
                        && plan.dependencyEdges().equals(List.of(edge)),
                "plan did not retain the compound closure topology");
    }

    private static void attachedBlockOrdersDependentBeforeSupport() {
        BlockPos target = new BlockPos(8, 3, 8);
        BlockPos support = target.relative(Direction.WEST);
        BlockState ladder = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        SchematicPrestateClearPlan.Entry targetEntry = entry(target, ladder);
        SchematicPrestateClearPlan.Entry supportEntry = entry(
                support, Blocks.STONE.defaultBlockState());
        String targetId = SchematicPrestateClearPlan.RemovalClosure.memberId(
                SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT, target);
        String supportId = SchematicPrestateClearPlan.RemovalClosure.memberId(
                SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT, support);
        SchematicPrestateClearPlan.RemovalClosure closure =
                SchematicPrestateClearPlan.RemovalClosure.create(
                        SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT,
                        List.of(supportEntry, targetEntry),
                        List.of(new SchematicPrestateClearPlan.RemovalDependency(
                                targetId, supportId)));
        require(closure.orderedMembers().stream().map(
                        SchematicPrestateClearPlan.RemovalMember::position).toList()
                        .equals(List.of(target, support)),
                "attached removal did not order dependent before support");
    }

    private static void omittedClosureMembersFailClosed() {
        BlockPos lowerPos = new BlockPos(1, 2, 1);
        BlockPos upperPos = lowerPos.above();
        BlockState lowerState = Blocks.SUNFLOWER.defaultBlockState()
                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER);
        String upperId = SchematicPrestateClearPlan.RemovalClosure.memberId(
                SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT, upperPos);
        String lowerId = SchematicPrestateClearPlan.RemovalClosure.memberId(
                SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT, lowerPos);
        expectFailure(() -> SchematicPrestateClearPlan.RemovalClosure.create(
                        SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT,
                        List.of(entry(lowerPos, lowerState)),
                        List.of(new SchematicPrestateClearPlan.RemovalDependency(
                                upperId, lowerId))),
                "closure admitted an omitted double-plant member");
    }

    /** Admission -> physical-child fence -> compound receipt composition for matrix row 4. */
    public static void runProductionCompoundAcceptance() {
        BlockPos support = new BlockPos(0, 4, 0);
        BlockPos authorized = support.east();
        BlockPos outside = support.south();
        BlockState supportState = Blocks.STONE.defaultBlockState();
        BlockState authorizedState = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        BlockState outsideState = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.SOUTH);

        SchematicPrestateClearPlan.ClosureFamily family =
                SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT;
        SchematicPrestateClearPlan.RemovalClosure attached =
                SchematicPrestateClearPlan.RemovalClosure.create(
                        family,
                        List.of(entry(authorized, authorizedState), entry(support, supportState)),
                        List.of(new SchematicPrestateClearPlan.RemovalDependency(
                                SchematicPrestateClearPlan.RemovalClosure.memberId(
                                        family, authorized),
                                SchematicPrestateClearPlan.RemovalClosure.memberId(
                                        family, support))));

        LevelAccessor validAttached = readOnlyWorld(Map.of(
                support, supportState,
                authorized, authorizedState));
        require(VanillaPlacementRecipeResolver.removalClosureNeighborStatesUnchanged(
                        validAttached, attached, ignored -> true),
                "valid attached closure was rejected during admission");
        LevelAccessor authorizedSettled = readOnlyWorld(Map.of(support, supportState));
        require(VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        authorizedSettled, support, supportState,
                        attached, 1, ignored -> true),
                "physical-child fence rejected a support after its owned attachment settled");

        LevelAccessor outsideAttached = readOnlyWorld(Map.of(
                support, supportState,
                authorized, authorizedState,
                outside, outsideState));
        require(!VanillaPlacementRecipeResolver.removalClosureNeighborStatesUnchanged(
                        outsideAttached, attached, ignored -> true)
                        && !VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        readOnlyWorld(Map.of(support, supportState, outside, outsideState)),
                        support, supportState, attached, 1, ignored -> true),
                "outside shared-support attachment escaped admission or the child fence");

        BlockPos grade = new BlockPos(8, 4, 8);
        BlockPos snowCover = grade.above();
        BlockPos outsideGradeAttachment = grade.east();
        BlockState snowyGrass = Blocks.GRASS_BLOCK.defaultBlockState()
                .setValue(SnowyDirtBlock.SNOWY, true);
        BlockState clearGrass = snowyGrass.setValue(SnowyDirtBlock.SNOWY, false);
        BlockState snow = Blocks.SNOW.defaultBlockState();
        SchematicPrestateClearPlan.RemovalClosure snowyClosure =
                SchematicPrestateClearPlan.RemovalClosure.create(
                        family,
                        List.of(entry(snowCover, snow), entry(grade, snowyGrass)),
                        List.of(new SchematicPrestateClearPlan.RemovalDependency(
                                SchematicPrestateClearPlan.RemovalClosure.memberId(
                                        family, snowCover),
                                SchematicPrestateClearPlan.RemovalClosure.memberId(
                                        family, grade))));
        LevelAccessor snowyWorld = readOnlyWorld(Map.of(
                snowCover, snow,
                grade, snowyGrass));
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof snowyProof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        snowyWorld, snowyClosure, ignored -> true);
        require(snowyProof != null
                        && snowyClosure.orderedMembers().get(0).position().equals(snowCover)
                        && snowyClosure.orderedMembers().get(1).position().equals(grade)
                        && snowyProof.statesAtPrefix(1).get(1).equals(clearGrass)
                        && VanillaPlacementRecipeResolver.removalClosureNeighborStatesUnchanged(
                        snowyWorld, snowyClosure, ignored -> true)
                        && VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        snowyWorld, snowCover, snow, snowyClosure, 0, ignored -> true),
                "owned snowy-grass intermediate was not retained by admission");
        LevelAccessor snowSettled = readOnlyWorld(Map.of(grade, clearGrass));
        require(VanillaPlacementRecipeResolver.removalTaskAfterEffectNeighborStatesUnchanged(
                        snowSettled, snowCover, snow, snowyClosure, 0, ignored -> true)
                        && VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        snowSettled, grade, clearGrass, snowyClosure, 1, ignored -> true)
                        && !VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        readOnlyWorld(Map.of(grade, snowyGrass)),
                        grade, clearGrass, snowyClosure, 1, ignored -> true),
                "snowy-grass runtime stage accepted drift or rejected its exact intermediate");
        String dimensionId = "minecraft:overworld";
        SchematicBuildTask.PrestateExecutionAuthority restartAuthority =
                SchematicBuildTask.prestateExecutionAuthority(
                        dimensionId, snowyClosure, 1, snowyProof);
        SchematicBuildCheckpoint.UnitReceipt settledSnowReceipt =
                SchematicBuildTask.composePrestateRemovalReceipt(
                        6, dimensionId, snowyClosure, 0);
        LevelAccessor grassApplied = readOnlyWorld(Map.of());
        boolean snowyAfterStageAuthorized =
                SchematicBuildTask.recoveredPrestateAfterStageAuthorized(
                        dimensionId, snowyClosure, 1, snowyProof,
                        (entry, state) -> grassApplied.getBlockState(entry.position()).equals(state),
                        List.of(settledSnowReceipt), null);
        SchematicBuildTask.RecoveredPrestateDecision beforeRestart =
                SchematicBuildTask.recoveredPrestateDecision(
                        restartAuthority, restartAuthority.descriptorBeforeFingerprint(),
                        restartAuthority.receiptAfterFingerprint(),
                        restartAuthority.descriptorBeforeFingerprint(), true, false);
        SchematicBuildTask.RecoveredPrestateDecision appliedRestart =
                SchematicBuildTask.recoveredPrestateDecision(
                        restartAuthority, restartAuthority.descriptorBeforeFingerprint(),
                        restartAuthority.receiptAfterFingerprint(),
                        restartAuthority.receiptAfterFingerprint(), false,
                        snowyAfterStageAuthorized);
        SchematicBuildTask.RecoveredPrestateDecision foreignRestart =
                SchematicBuildTask.recoveredPrestateDecision(
                        restartAuthority, restartAuthority.descriptorBeforeFingerprint(),
                        restartAuthority.receiptAfterFingerprint(),
                        restartAuthority.receiptBeforeFingerprint(), false, false);
        SchematicBuildTask.RecoveredPrestateDecision descriptorDrift =
                SchematicBuildTask.recoveredPrestateDecision(
                        restartAuthority, restartAuthority.receiptBeforeFingerprint(),
                        restartAuthority.receiptAfterFingerprint(),
                        restartAuthority.descriptorBeforeFingerprint(), true, false);
        SchematicBuildTask.RemovalReceiptDraft grassDraft =
                new SchematicBuildTask.RemovalReceiptDraft(
                        restartAuthority.identity(), restartAuthority.target(),
                        restartAuthority.receiptBeforeFingerprint(),
                        restartAuthority.receiptAfterFingerprint());
        List<SchematicBuildCheckpoint.UnitReceipt> restartedReceipts =
                SchematicBuildTask.reconcilePrestateReceipts(
                        List.of(settledSnowReceipt), List.of(grassDraft));
        List<SchematicBuildCheckpoint.UnitReceipt> replayedReceipts =
                SchematicBuildTask.reconcilePrestateReceipts(
                        restartedReceipts, List.of(grassDraft));
        require(restartAuthority.identity().equals(
                        SchematicBuildTask.prestateClosureMemberIdentity(snowyClosure, 1))
                        && restartAuthority.executionState().equals(clearGrass)
                        && !restartAuthority.descriptorBeforeFingerprint().equals(
                        restartAuthority.receiptBeforeFingerprint())
                        && beforeRestart.action()
                        == SchematicBuildTask.RecoveredPrestateAction.RECONSTRUCT_BEFORE
                        && beforeRestart.authority().identity().memberIndex() == 1
                        && beforeRestart.authority().executionState().equals(clearGrass)
                        && snowyAfterStageAuthorized
                        && appliedRestart.action()
                        == SchematicBuildTask.RecoveredPrestateAction.SETTLE_APPLIED
                        && foreignRestart.action()
                        == SchematicBuildTask.RecoveredPrestateAction.FOREIGN
                        && descriptorDrift.action()
                        == SchematicBuildTask.RecoveredPrestateAction.DESCRIPTOR_DRIFT
                        && restartedReceipts.equals(replayedReceipts)
                        && restartedReceipts.stream().filter(receipt ->
                        restartAuthority.identity().equals(receipt.closureMember())).count() == 1
                        && restartedReceipts.stream().filter(receipt ->
                        restartAuthority.identity().equals(receipt.closureMember())).allMatch(receipt ->
                        receipt.beforeFingerprint().equals(restartAuthority.receiptBeforeFingerprint())
                                && receipt.afterFingerprint().equals(
                                restartAuthority.receiptAfterFingerprint())
                                && receipt.worldApplied()),
                "snowy-grass restart lost its physical stage or exact-once logical receipt");
        SchematicBuildCheckpoint.UnitReceipt driftedGrassReceipt =
                new SchematicBuildCheckpoint.UnitReceipt(
                        7,
                        SchematicBuildCheckpoint.prestateUnitId(
                                restartAuthority.identity(), restartAuthority.target()),
                        restartAuthority.target(),
                        "f".repeat(64), restartAuthority.receiptAfterFingerprint(),
                        0, true, false, restartAuthority.identity());
        expectFailure(() -> SchematicBuildTask.reconcilePrestateReceipts(
                        List.of(settledSnowReceipt, driftedGrassReceipt), List.of(grassDraft)),
                "snowy-grass restart accepted a drifted logical receipt");
        BlockState outsideGradeState = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        require(!VanillaPlacementRecipeResolver.removalClosureNeighborStatesUnchanged(
                        readOnlyWorld(Map.of(
                                snowCover, snow,
                                grade, snowyGrass,
                                outsideGradeAttachment, outsideGradeState)),
                        snowyClosure, ignored -> true),
                "snowy-grass closure admitted an outside support attachment");

        SchematicPrestateClearPlan.RemovalClosure doublePlant = doublePlantClosure();
        Map<BlockPos, BlockState> doublePlantStates = new HashMap<>();
        for (SchematicPrestateClearPlan.RemovalMember member : doublePlant.orderedMembers()) {
            doublePlantStates.put(member.position(), member.expectedState());
        }
        LevelAccessor doublePlantWorld = readOnlyWorld(doublePlantStates);
        SchematicPrestateClearPlan.RemovalMember first = doublePlant.orderedMembers().get(0);
        require(VanillaPlacementRecipeResolver.removalClosureNeighborStatesUnchanged(
                        doublePlantWorld, doublePlant, ignored -> true)
                        && VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                        doublePlantWorld, first.position(), first.expectedState(),
                        doublePlant, 0, ignored -> true),
                "valid double-plant closure failed admission or the physical-child fence");

        int activeIndex = 0;
        SchematicPrestateClearPlan.RemovalMember active =
                doublePlant.orderedMembers().get(activeIndex);
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof doublePlantProof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        doublePlantWorld, doublePlant, ignored -> true);
        SchematicBuildTask.PrestateExecutionAuthority doublePlantAuthority =
                SchematicBuildTask.prestateExecutionAuthority(
                        dimensionId, doublePlant, activeIndex, doublePlantProof);
        LevelAccessor doublePlantApplied = readOnlyWorld(Map.of());
        boolean doublePlantAfterStageAuthorized =
                SchematicBuildTask.recoveredPrestateAfterStageAuthorized(
                        dimensionId, doublePlant, activeIndex, doublePlantProof,
                        (entry, state) -> doublePlantApplied.getBlockState(entry.position()).equals(state),
                        List.of(), null);
        SchematicBuildTask.RecoveredPrestateDecision doublePlantBeforeRestart =
                SchematicBuildTask.recoveredPrestateDecision(
                        doublePlantAuthority,
                        doublePlantAuthority.descriptorBeforeFingerprint(),
                        doublePlantAuthority.receiptAfterFingerprint(),
                        doublePlantAuthority.descriptorBeforeFingerprint(), true, false);
        SchematicBuildTask.RecoveredPrestateDecision doublePlantAppliedRestart =
                SchematicBuildTask.recoveredPrestateDecision(
                        doublePlantAuthority,
                        doublePlantAuthority.descriptorBeforeFingerprint(),
                        doublePlantAuthority.receiptAfterFingerprint(),
                        doublePlantAuthority.receiptAfterFingerprint(), false,
                        doublePlantAfterStageAuthorized);
        List<SchematicBuildTask.RemovalReceiptDraft> receipts =
                SchematicBuildTask.composeNativeDoublePlantReceipts(
                        doublePlant,
                        SchematicBuildTask.prestateClosureMemberIdentity(doublePlant, activeIndex),
                        SchematicBuildTask.prestateWorldDigest(
                                "minecraft:overworld", active.entry(), false),
                        SchematicBuildTask.prestateWorldDigest(
                                "minecraft:overworld", active.entry(), true),
                        "minecraft:overworld", ignored -> true);
        List<SchematicBuildCheckpoint.UnitReceipt> doublePlantRecoveredReceipts =
                SchematicBuildTask.reconcilePrestateReceipts(List.of(), receipts);
        List<SchematicBuildCheckpoint.UnitReceipt> doublePlantReplayReceipts =
                SchematicBuildTask.reconcilePrestateReceipts(
                        doublePlantRecoveredReceipts, receipts);
        require(receipts.size() == 2
                        && receipts.get(0).identity().equals(
                        SchematicBuildTask.prestateClosureMemberIdentity(doublePlant, 0))
                        && receipts.get(0).target().equals(
                        doublePlant.orderedMembers().get(0).position())
                        && receipts.get(0).beforeFingerprint().equals(
                        SchematicBuildTask.prestateWorldDigest(
                                "minecraft:overworld",
                                doublePlant.orderedMembers().get(0).entry(), false))
                        && receipts.get(0).afterFingerprint().equals(
                        SchematicBuildTask.prestateWorldDigest(
                                "minecraft:overworld",
                                doublePlant.orderedMembers().get(0).entry(), true))
                        && receipts.get(1).identity().equals(
                        SchematicBuildTask.prestateClosureMemberIdentity(doublePlant, 1))
                        && receipts.get(1).target().equals(
                        doublePlant.orderedMembers().get(1).position())
                        && receipts.get(1).beforeFingerprint().equals(
                        SchematicBuildTask.prestateWorldDigest(
                                "minecraft:overworld",
                                doublePlant.orderedMembers().get(1).entry(), false))
                        && receipts.get(1).afterFingerprint().equals(
                        SchematicBuildTask.prestateWorldDigest(
                                "minecraft:overworld",
                                doublePlant.orderedMembers().get(1).entry(), true))
                        && receipts.get(0).target().getY() > receipts.get(1).target().getY()
                        && !receipts.get(0).identity().equals(receipts.get(1).identity())
                        && doublePlantAfterStageAuthorized
                        && doublePlantBeforeRestart.action()
                        == SchematicBuildTask.RecoveredPrestateAction.RECONSTRUCT_BEFORE
                        && doublePlantAppliedRestart.action()
                        == SchematicBuildTask.RecoveredPrestateAction.SETTLE_APPLIED
                        && doublePlantRecoveredReceipts.size() == 2
                        && doublePlantRecoveredReceipts.equals(doublePlantReplayReceipts)
                        && !SchematicBuildTask.recoveredPrestateAfterStageAuthorized(
                        dimensionId, doublePlant, activeIndex, doublePlantProof,
                        (entry, state) -> doublePlantWorld.getBlockState(entry.position()).equals(state),
                        List.of(), null),
                "production compound execution lost an exact ordered member receipt");
    }

    private static SchematicPrestateClearPlan.RemovalClosure doublePlantClosure() {
        BlockPos lowerPos = new BlockPos(4, 2, 7);
        BlockPos upperPos = lowerPos.above();
        BlockState lowerState = Blocks.SUNFLOWER.defaultBlockState()
                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER);
        BlockState upperState = lowerState
                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
        SchematicPrestateClearPlan.ClosureFamily family =
                SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT;
        return SchematicPrestateClearPlan.RemovalClosure.create(
                family,
                List.of(entry(lowerPos, lowerState), entry(upperPos, upperState)),
                List.of(new SchematicPrestateClearPlan.RemovalDependency(
                        SchematicPrestateClearPlan.RemovalClosure.memberId(family, upperPos),
                        SchematicPrestateClearPlan.RemovalClosure.memberId(family, lowerPos))));
    }

    private static LevelAccessor readOnlyWorld(Map<BlockPos, BlockState> supplied) {
        Map<BlockPos, BlockState> states = new HashMap<>();
        supplied.forEach((position, state) -> states.put(position.immutable(), state));
        return (LevelAccessor) Proxy.newProxyInstance(
                LevelAccessor.class.getClassLoader(), new Class<?>[] {LevelAccessor.class},
                (proxy, method, args) -> {
                    if (("getBlockState".equals(method.getName())
                            || "getFluidState".equals(method.getName()))
                            && args != null && args.length == 1 && args[0] instanceof BlockPos position) {
                        BlockState state = states.getOrDefault(position, Blocks.AIR.defaultBlockState());
                        return "getBlockState".equals(method.getName())
                                ? state : state.getFluidState();
                    }
                    throw new UnsupportedOperationException(
                            "removal fixture only permits block/fluid state reads");
                });
    }

    private static SchematicPrestateClearPlan.Entry entry(BlockPos position, BlockState state) {
        return new SchematicPrestateClearPlan.Entry(position, state, "",
                FarmBreakToolRequirement.resolve(state),
                SchematicPrestateClearPlan.Reason.FINAL_CONFLICT);
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
