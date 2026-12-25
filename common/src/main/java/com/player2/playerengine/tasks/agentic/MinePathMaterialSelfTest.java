package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.TypedValue;
import java.util.HashSet;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Focused production arithmetic/receipt/capacity checks; world navigation still requires live evidence. */
public final class MinePathMaterialSelfTest {
    private MinePathMaterialSelfTest() {}

    public static void runAll() {
        require(MinePathMaterialProbe.acquisitionRequired(7, 0) == 17, "zero-stock exact quota");
        require(MinePathMaterialProbe.acquisitionRequired(7, 2) == 15, "partial-stock exact quota");
        require(MinePathMaterialProbe.acquisitionRequired(7, 7) == 0, "no reserve-only refill");
        require(MinePathMaterialProbe.acquisitionRequired(9, 10) == 0, "reuse carried reserve");
        require(MinePathMaterialProbe.acquisitionRequired(0, 0) == 0, "reachable target needs no gather");
        rejects(() -> MinePathMaterialProbe.acquisitionRequired(MinePathMaterialProbe.MAX_SUPPORTS + 1, 0));

        var placed = new HashSet<BlockPos>();
        var broken = new HashSet<BlockPos>();
        BlockPos support = new BlockPos(3, 64, 8);
        require(MinePathMaterialProbe.appendPlacements(placed, broken, List.of(), List.of(support)),
                "first missing support must count");
        require(MinePathMaterialProbe.appendPlacements(placed, broken, List.of(), List.of(support))
                        && placed.size() == 1, "duplicate movement references consume one support");
        require(!MinePathMaterialProbe.appendPlacements(placed, broken, List.of(support), List.of()),
                "place/break reuse must not undercount");
        require(!MinePathMaterialProbe.appendPlacements(new HashSet<>(), new HashSet<>(),
                        List.of(support), List.of(support)), "same-movement replacement is uncountable");
        coordinateHashBoundaries();

        ItemStack dirt = new ItemStack(Items.DIRT, 63);
        ItemStack incoming = Items.DIRT.getDefaultInstance();
        require(MinePathMaterialProbe.mergeCapacity(dirt, incoming, 64) == 1, "ordinary dirt merges");
        dirt.set(DataComponents.CUSTOM_NAME, Component.literal("kept dirt"));
        require(MinePathMaterialProbe.mergeCapacity(dirt, incoming, 64) == 0,
                "component-modified dirt is not capacity for an ordinary drop");
        require(MinePathMaterialProbe.mergeCapacity(new ItemStack(Items.DIRT, 10), incoming, 16) == 6,
                "NPC inventory stack cap applies");
        require(MinePathMaterialProbe.mergeCapacity(ItemStack.EMPTY, incoming, 16) == 16,
                "empty slot respects inventory cap");

        var pos = new TypedValue.CoordinateValue("minecraft:overworld", 1, 63, 2);
        var source = new MineBlockRecoveryAdapter.SourceReceipt(pos, "minecraft:dirt",
                "minecraft:dirt", 2, false, 50_000L);
        var selected = new MineBlockRecoveryAdapter.MaterialAcquisition(17, 15, 0, 0, 1,
                1_000L, false, source);
        rejectsState(selected::credit);
        var mutated = selected.recordBroken();
        require(mutated.pending().broken() && mutated.excavated() == 1 && mutated.acquired() == 0,
                "source break is separate from inventory credit");
        rejectsState(mutated::recordBroken);
        var credited = mutated.credit();
        require(credited.pending() == null && credited.acquired() == 1 && credited.excavated() == 1,
                "exact credit settles its source");
        rejectsState(credited::credit);
        require(credited.targetStock() == 17 && credited.quota() == 15 && credited.startedEpochMs() == 1_000L,
                "resume retains original quota and deadline origin");
        rejects(() -> new MineBlockRecoveryAdapter.MaterialAcquisition(17, 15, 1, 0,
                1, 1_000L, false, null));
        rejects(() -> new MineBlockRecoveryAdapter.SourceReceipt(pos, "minecraft:stone",
                "minecraft:stone", 0, false, 50_000L));
        mutationAndQuotaBoundaries();
        exactInsertionEvidence();
        terminalSettlementAndGrassYield();
        enclosedSourcesDoNotConsumeCandidateBudget();
    }

    private static void coordinateHashBoundaries() {
        BlockPos vanilla = new BlockPos(-235, 64, -96);
        BlockPos better = new com.player2.playerengine.automaton.api.utils.BetterBlockPos(vanilla);

        var betterFirst = new java.util.LinkedHashSet<BlockPos>();
        require(MinePathMaterialProbe.appendPlacements(betterFirst, new HashSet<>(),
                        List.of(), List.of(better, vanilla)) && betterFirst.size() == 1,
                "BetterBlockPos then vanilla duplicate counts once");
        var vanillaFirst = new java.util.LinkedHashSet<BlockPos>();
        require(MinePathMaterialProbe.appendPlacements(vanillaFirst, new HashSet<>(),
                        List.of(), List.of(vanilla, better)) && vanillaFirst.size() == 1,
                "vanilla then BetterBlockPos duplicate counts once");

        var placedThenBroken = new HashSet<BlockPos>();
        var broken = new HashSet<BlockPos>();
        require(MinePathMaterialProbe.appendPlacements(placedThenBroken, broken,
                        List.of(), List.of(vanilla)), "first cross-step support is accepted");
        require(!MinePathMaterialProbe.appendPlacements(placedThenBroken, broken,
                        List.of(better), List.of()), "cross-step break matches prior BetterBlockPos placement");
        var brokenThenPlaced = new HashSet<BlockPos>();
        require(MinePathMaterialProbe.appendPlacements(new HashSet<>(), brokenThenPlaced,
                        List.of(better), List.of()), "first cross-step break is accepted");
        require(!MinePathMaterialProbe.appendPlacements(new HashSet<>(), brokenThenPlaced,
                        List.of(), List.of(vanilla)), "cross-step placement matches prior BetterBlockPos break");
        require(!MinePathMaterialProbe.appendPlacements(new HashSet<>(), new HashSet<>(),
                        List.of(vanilla), List.of(better)), "same-step mixed-type replacement is rejected");

        var mutableSupport = new BlockPos.MutableBlockPos(1, 2, 3);
        var supportOrder = List.of(mutableSupport, better, new BlockPos(7, 8, 9));
        var duplicateFootingForward = new java.util.LinkedHashSet<BlockPos>();
        duplicateFootingForward.add(vanilla);
        duplicateFootingForward.add(better);
        var result = new MinePathMaterialProbe.Result(null, mutableSupport, vanilla, vanilla, 0,
                supportOrder, duplicateFootingForward);
        mutableSupport.set(9, 9, 9);
        require(result.start().equals(new BlockPos(1, 2, 3))
                        && result.supports().get(0).equals(new BlockPos(1, 2, 3))
                        && result.supports().get(1).equals(vanilla)
                        && result.supports().get(2).equals(new BlockPos(7, 8, 9))
                        && result.routeFooting().contains(vanilla),
                "result snapshots mutable coordinates and normalizes mixed coordinate hashes");
        require(result.routeFooting().size() == 1
                        && result.routeFooting().iterator().next().getClass() == BlockPos.class
                        && result.routeFooting().contains(new BlockPos(-235, 64, -96))
                        && result.supports().get(0).getClass() == BlockPos.class
                        && result.routeFooting().stream().allMatch(pos -> pos.getClass() == BlockPos.class),
                "Result collapses the crash coordinate to one ordinary immutable BlockPos");
        rejectsUnsupported(() -> result.routeFooting().add(new BlockPos(10, 11, 12)));

        var mutableFooting = new BlockPos.MutableBlockPos(4, 5, 6);
        var mutableFootingSet = new java.util.LinkedHashSet<BlockPos>();
        mutableFootingSet.add(mutableFooting);
        var mutableSnapshot = new MinePathMaterialProbe.Result(null, vanilla, vanilla, vanilla, 0,
                List.of(), mutableFootingSet);
        mutableFooting.set(8, 8, 8);
        require(mutableSnapshot.routeFooting().contains(new BlockPos(4, 5, 6)),
                "route footing owns a snapshot of mutable coordinate input");

        var duplicateFootingReverse = new java.util.LinkedHashSet<BlockPos>();
        duplicateFootingReverse.add(better);
        duplicateFootingReverse.add(vanilla);
        var reverseResult = new MinePathMaterialProbe.Result(null, vanilla, vanilla, vanilla, 0,
                List.of(), duplicateFootingReverse);
        require(reverseResult.routeFooting().size() == 1
                        && reverseResult.routeFooting().contains(new BlockPos(-235, 64, -96))
                        && reverseResult.routeFooting().iterator().next().getClass() == BlockPos.class,
                "Result collapses mixed duplicate footing in reverse insertion order");
    }

    private static void mutationAndQuotaBoundaries() {
        var gather = MinePathMaterialTask.AcquisitionDecision.GATHER;
        var returning = MinePathMaterialTask.AcquisitionDecision.RETURN;
        require(!com.player2.playerengine.automaton.behavior.InventoryBehavior
                        .placementBlockedByPolicy(false, false),
                "ordinary exact schematic material does not require a generic throwaway");
        require(com.player2.playerengine.automaton.behavior.InventoryBehavior
                        .placementBlockedByPolicy(true, false), "mine placement remains fenced");
        require(!com.player2.playerengine.automaton.behavior.InventoryBehavior
                        .placementBlockedByPolicy(true, true), "eligible mine placement remains available");
        require(MinePathMaterialTask.acquisitionDecision(17, 17, 0, 17, false) == returning,
                "external top-up abandons only an unmutated source before break");
        require(MinePathMaterialTask.acquisitionDecision(2, 17, 15, 15, false)
                        == MinePathMaterialTask.AcquisitionDecision.SHORT,
                "original quota exhaustion cannot authorize a new top-up");
        require(MinePathMaterialTask.acquisitionDecision(16, 17, 17, 17, true)
                        == MinePathMaterialTask.AcquisitionDecision.SHORT,
                "stock loss during return cannot become success");
        require(MinePathMaterialTask.mutationAllowed(true, true, false, gather, 2_000, 9_000, 1_000),
                "unchanged authorized source can cross mutation boundary");
        require(!MinePathMaterialTask.mutationAllowed(true, false, false, gather, 2_000, 9_000, 1_000),
                "foreign break before first child tick has no owned mutation");
        require(!MinePathMaterialTask.mutationAllowed(false, true, false, gather, 2_000, 9_000, 1_000),
                "cancel/preempt detached authority cannot remove a source");
        require(!MinePathMaterialTask.mutationAllowed(true, true, true, gather, 2_000, 9_000, 1_000),
                "already-broken receipt cannot authorize a second mutation");
        require(!MinePathMaterialTask.mutationAllowed(true, true, false, returning, 2_000, 9_000, 1_000),
                "live target met while approaching blocks the pending mutation");
        require(!MinePathMaterialTask.mutationAllowed(true, true, false, gather, 9_000, 9_000, 1_000),
                "source or root deadline is checked at the actual mutation");
        require(!MinePathMaterialTask.mutationAllowed(true, true, false, gather, 61_000, 99_000, 1_000),
                "transient resume cannot reset excursion budget");
    }

    private static void exactInsertionEvidence() {
        var inventory = new com.player2.playerengine.automaton.api.entity.LivingEntityInventory(null);
        Object owner = new Object();
        ItemStack expected = new ItemStack(Items.DIRT, 1);
        var pickup = inventory.watchInsertion(owner, expected, () -> accessibleDirt(inventory));
        require(inventory.insertStack(expected), "real immediate insertion succeeds");
        expected.setCount(1); // AutomatoneEntity restores the removed entity's stack after insertion.
        require(pickup.incomingUnits() == 1 && pickup.insertedUnits() == 1 && pickup.verifiedUnit(),
                "receipt captures consumed count before caller restoration");
        require(MinePathMaterialTask.creditDecision(true, pickup, false, accessibleDirt(inventory))
                        == MinePathMaterialTask.CreditDecision.CREDIT,
                "owned immediate pickup is credited after exact insertion");
        require(MinePathMaterialTask.creditDecision(false, pickup, false, 1)
                        == MinePathMaterialTask.CreditDecision.REJECT,
                "an insertion cannot prove an unowned source break");
        require(MinePathMaterialTask.creditDecision(true, null, true, 1)
                        == MinePathMaterialTask.CreditDecision.REJECT,
                "durable broken receipt without transient evidence is not replayed");
        inventory.clearInsertionWitness(owner);

        ItemStack delayed = new ItemStack(Items.DIRT, 1);
        var retained = inventory.watchInsertion(owner, delayed, () -> accessibleDirt(inventory));
        require(MinePathMaterialTask.creditDecision(true, retained, true, 1)
                        == MinePathMaterialTask.CreditDecision.WAIT,
                "observed source remains pending until its own insertion");
        inventory.insertStack(delayed.copy());
        require(retained.attempts() == 0
                        && MinePathMaterialTask.creditDecision(true, retained, false, 2)
                                == MinePathMaterialTask.CreditDecision.REJECT,
                "another actor takes source plus foreign matching pickup cannot credit");
        // The same passive witness survives a root pause; no inventory/receipt reset is performed.
        inventory.insertStack(delayed);
        require(retained.beforeFree() == 2 && retained.afterFree() == 3
                        && MinePathMaterialTask.creditDecision(true, retained, false, 3)
                                == MinePathMaterialTask.CreditDecision.CREDIT,
                "retained transient evidence observes a delayed own pickup using current stock");
        inventory.clearInsertionWitness(owner);

        var mainOnly = new com.player2.playerengine.automaton.api.entity.LivingEntityInventory(null);
        mainOnly.main.set(10, new ItemStack(Items.DIRT, 32));
        ItemStack inaccessible = new ItemStack(Items.DIRT, 1);
        int mergeSlot = mainOnly.getOccupiedSlotWithRoomForStack(inaccessible);
        require(mergeSlot == 10 && !MinePathMaterialProbe.pickupSlotAccessible(mainOnly, mergeSlot, false),
                "vanilla main merge takes precedence over an empty hotbar");
        var inaccessiblePickup = mainOnly.watchInsertion(owner, inaccessible, () -> accessibleDirt(mainOnly));
        mainOnly.insertStack(inaccessible);
        require(inaccessiblePickup.insertedUnits() == 1 && inaccessiblePickup.beforeFree() == 0
                        && inaccessiblePickup.afterFree() == 0
                        && MinePathMaterialTask.creditDecision(true, inaccessiblePickup, false, 0)
                                == MinePathMaterialTask.CreditDecision.REJECT,
                "real but inaccessible pickup cannot satisfy support credit");
        mainOnly.clearInsertionWitness(owner);

        var full = new com.player2.playerengine.automaton.api.entity.LivingEntityInventory(null);
        for (int i = 0; i < full.main.size(); i++) full.main.set(i, new ItemStack(Items.STONE, 64));
        full.main.set(0, new ItemStack(Items.DIRT, 63));
        ItemStack mergedDrop = new ItemStack(Items.DIRT, 2);
        var partial = full.watchInsertion(owner, mergedDrop, () -> accessibleDirt(full));
        full.insertStack(mergedDrop);
        require(partial.insertedUnits() == 1 && !partial.verifiedUnit()
                        && MinePathMaterialTask.creditDecision(true, partial, true, 64)
                                == MinePathMaterialTask.CreditDecision.REJECT,
                "merged or partially inserted drop fails the one-source one-unit proof");
        full.clearInsertionWitness(owner);

        ItemStack cancelled = new ItemStack(Items.DIRT, 1);
        var detached = inventory.watchInsertion(owner, cancelled, () -> accessibleDirt(inventory));
        inventory.clearInsertionWitness(owner);
        inventory.insertStack(cancelled);
        require(detached.attempts() == 0, "terminal cleanup prevents stale observer adoption");

        ItemStack uncertain = new ItemStack(Items.DIRT, 1);
        var unavailable = inventory.watchInsertion(owner, uncertain,
                () -> { throw new IllegalStateException("fixture unavailable"); });
        require(inventory.insertStack(uncertain) && !unavailable.verifiedUnit(),
                "observer exception preserves real insertion but prevents silent credit");
        inventory.clearInsertionWitness(owner);
    }

    private static void terminalSettlementAndGrassYield() {
        var position = new TypedValue.CoordinateValue("minecraft:overworld", 1, 63, 2);
        var grass = new MineBlockRecoveryAdapter.SourceReceipt(position, "minecraft:grass_block",
                "minecraft:dirt", 0, false, 50_000L);
        require(grass.itemId().equals("minecraft:dirt")
                        && MinePathMaterialTask.expectedSourceItem(net.minecraft.world.level.block.Blocks.GRASS_BLOCK)
                                == Items.DIRT,
                "grass source receipt and runtime mapping agree on ordinary dirt yield");
        require(MinePathMaterialTask.expectedDrop(Items.DIRT, new ItemStack(Items.DIRT, 1))
                        && !MinePathMaterialTask.expectedDrop(Items.DIRT, new ItemStack(Items.GRASS_BLOCK, 1)),
                "ordinary grass dirt is accepted and Silk Touch self-drop is refused");
        rejects(() -> new MineBlockRecoveryAdapter.SourceReceipt(position, "minecraft:grass_block",
                "minecraft:grass_block", 0, false, 50_000L));
        rejects(() -> new MineBlockRecoveryAdapter.SourceReceipt(position, "minecraft:stone",
                "minecraft:dirt", 0, false, 50_000L));

        var state = new MineBlockRecoveryAdapter.MaterialAcquisition(17, 17, 0, 0, 1,
                1_000L, false, grass).recordBroken();
        var inventory = new com.player2.playerengine.automaton.api.entity.LivingEntityInventory(null);
        ItemStack drop = new ItemStack(Items.DIRT, 1);
        Object owner = new Object();
        var proof = inventory.watchInsertion(owner, drop, () -> accessibleDirt(inventory));
        inventory.insertStack(drop); // Pickup occurs after the pending tick, just before excursion expiry.
        var expired = new MinePathMaterialTask(null, new BlockPos(8, 68, 8), BlockPos.ZERO,
                16, 61_000L, 512, java.util.Set.of(), state, null, () -> true);
        expired.completeFailure("path_material_timeout", true, proof, accessibleDirt(inventory));
        require(expired.isFinished() && "path_material_timeout".equals(expired.failure())
                        && expired.acquired() == 1 && expired.excavated() == 1
                        && expired.checkpoint().pending() == null,
                "actual terminal commit settles proved pickup while retaining timeout and no new work");
        expired.completeFailure("path_material_pickup_unverified", true, proof, accessibleDirt(inventory));
        require(expired.acquired() == 1 && "path_material_timeout".equals(expired.failure()),
                "terminal receipt cannot credit twice or replace the original timeout during cleanup");

        var unproved = new MinePathMaterialTask(null, new BlockPos(8, 68, 8), BlockPos.ZERO,
                16, 61_000L, 512, java.util.Set.of(), state, null, () -> true);
        unproved.completeFailure("path_material_timeout", true, null, 1);
        require(unproved.acquired() == 0 && unproved.excavated() == 1
                        && unproved.checkpoint().pending().broken()
                        && "path_material_timeout".equals(unproved.failure()),
                "terminal cleanup retains unproved receipt without inventing credit or changing timeout");
        inventory.clearInsertionWitness(owner);
    }

    private static void enclosedSourcesDoNotConsumeCandidateBudget() {
        var solid = net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        List<net.minecraft.world.level.block.state.BlockState> enclosed = java.util.Collections.nCopies(6, solid);
        var surfaceGrass = List.of(solid, air, solid, solid, solid, solid);
        var exposedDirt = List.of(solid, solid, solid, solid, air, solid);
        var candidates = new java.util.ArrayList<List<net.minecraft.world.level.block.state.BlockState>>();
        for (int i = 0; i < 867; i++) candidates.add(enclosed);
        candidates.add(surfaceGrass);
        candidates.add(exposedDirt);
        var eligible = candidates.stream().filter(MinePathMaterialTask::hasExposedFace)
                .limit(MinePathMaterialTask.MAX_CANDIDATES).toList();
        require(eligible.size() == 2 && eligible.contains(surfaceGrass) && eligible.contains(exposedDirt),
                "more than 512 enclosed dirt sources cannot starve surface grass or exposed dirt");
        require(!MinePathMaterialTask.hasExposedFace(enclosed),
                "fully enclosed source is rejected before a candidate is selected or counted");
    }

    private static int accessibleDirt(
            com.player2.playerengine.automaton.api.entity.LivingEntityInventory inventory) {
        int count = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack stack = inventory.main.get(i);
            if (stack.is(Items.DIRT)) count += stack.getCount();
        }
        return count;
    }

    private static void rejects(Runnable work) {
        try { work.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid mine support input accepted");
    }
    private static void rejectsUnsupported(Runnable work) {
        try { work.run(); } catch (UnsupportedOperationException expected) { return; }
        throw new AssertionError("immutable route footing accepted mutation");
    }
    private static void rejectsState(Runnable work) {
        try { work.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("duplicate or out-of-order support transition accepted");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
