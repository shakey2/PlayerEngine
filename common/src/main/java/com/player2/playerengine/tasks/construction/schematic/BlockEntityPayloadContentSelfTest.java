package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.InventoryContents;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.InventoryStack;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;

/** Executable fixtures for exact content shopping, custody receipts, restart, and Free audit. */
public final class BlockEntityPayloadContentSelfTest {
    private static final HolderLookup.Provider TEST_REGISTRIES =
            RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    private static final String STONE_FINGERPRINT =
            BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:stone");
    private static final String DIRT_FINGERPRINT =
            BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:dirt");
    private static final String GOLD_FINGERPRINT =
            BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:gold_ingot");

    private BlockEntityPayloadContentSelfTest() {
    }

    public static void main(String[] args) {
        InventoryStack stone = new InventoryStack(0, "minecraft:stone", 3, STONE_FINGERPRINT);
        InventoryStack dirt = new InventoryStack(4, "minecraft:dirt", 1, DIRT_FINGERPRINT);
        InventoryContents expected = new InventoryContents(List.of(stone, dirt));
        UUID operation = UUID.fromString("00000000-0000-0000-0000-000000000001");
        BlockEntityPayloadContentPlan plan = BlockEntityPayloadContentPlan.of(
                operation, "target-main", 1L, "minecraft:shulker_box", expected, false);

        // Count is not part of the variant fingerprint: a smaller same-variant stack is a deficit.
        InventoryStack partialStone = new InventoryStack(0, "minecraft:stone", 1, STONE_FINGERPRINT);
        BlockEntityPayloadContentPlan.Audit audit = plan.audit(
                new InventoryContents(List.of(partialStone)));
        require(audit.status() == BlockEntityPayloadContentPlan.MatchStatus.DEFICIT,
                "partial same-variant stack is an exact deficit");
        require(audit.deficits().size() == 2
                        && audit.shoppingList().equals(List.of(
                                new InventoryStack(0, "minecraft:stone", 2, STONE_FINGERPRINT), dirt)),
                "shopping list contains only missing quantities");
        require(plan.audit(new InventoryContents(List.of(
                                 new InventoryStack(0, "minecraft:stone", 4, STONE_FINGERPRINT)))).status()
                        == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT,
                "same-variant overfill is a non-overwritable conflict");
        BlockEntityPayloadContentPlan partialPlan = singlePlan(operation, "target-partial");
        FakeMutation partialTransfer = new FakeMutation(
                List.of(partialStone),
                List.of(new InventoryStack(10, "minecraft:stone", 2, STONE_FINGERPRINT)),
                "source-partial");
        BlockEntityPayloadContentRuntime partialRuntime = new BlockEntityPayloadContentRuntime(
                partialPlan, partialTransfer, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(partialRuntime.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && partialRuntime.receipts().get(0).before().stack().orElseThrow().count() == 1
                        && partialRuntime.receipts().get(0).debit().sourceTransfers().get(0)
                                .transferredCount() == 2,
                "same-slot partial count credits variant and debits only the missing quantity");
        BlockEntityPayloadContentPlan.Audit foreignVariant = plan.audit(new InventoryContents(List.of(
                new InventoryStack(0, "minecraft:gold_ingot", 1, GOLD_FINGERPRINT))));
        require(foreignVariant.status() == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT
                        && foreignVariant.shoppingList().isEmpty(),
                "foreign item variant is a non-overwritable conflict");
        BlockEntityPayloadContentPlan.Audit brickConflict = plan.audit(new InventoryContents(List.of(
                new InventoryStack(0, "minecraft:brick", 1,
                        BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:brick")))));
        require(brickConflict.status() == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT
                        && brickConflict.shoppingList().isEmpty(),
                "shulker brick mismatch cannot borrow pot replacement semantics");
        FakeMutation alreadyComplete = new FakeMutation(stone, dirt);
        BlockEntityPayloadContentRuntime alreadyRuntime = new BlockEntityPayloadContentRuntime(
                plan, alreadyComplete, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(alreadyRuntime.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && alreadyComplete.mutationCalls == 0,
                "matching live exact slots receive credit without mutation");

        InventoryStack sourceDirt = new InventoryStack(11, "minecraft:dirt", 1, DIRT_FINGERPRINT);
        FakeMutation transfer = new FakeMutation(
                List.of(stone), List.of(sourceDirt), "source-main");
        BlockEntityPayloadContentRuntime.InMemoryJournal journal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime runtime = new BlockEntityPayloadContentRuntime(
                plan, transfer, journal);
        BlockEntityPayloadContentRuntime.StepResult moved = runtime.step();
        require(moved.state() == BlockEntityPayloadContentRuntime.State.COMPLETE,
                "exact slot transfer completes from live target and source evidence");
        require(moved.receipts().size() == 1
                        && moved.receipts().get(0).debitRequired()
                        && moved.receipts().get(0).debitSettled(),
                "paid exact transfer emits one settled debit receipt");
        require(transfer.mutationCalls == 1 && transfer.sourceSlots.isEmpty(),
                "one pending intent consumes the exact source quantity once");
        require(runtime.step().receipts().size() == 1 && transfer.mutationCalls == 1,
                "settled exact slot is not transferred twice");

        // Pre-side-effect crash clears the durable intent; retry then performs one complete transfer.
        FakeMutation beforeCrash = new FakeMutation(
                List.of(stone), List.of(sourceDirt), "source-main");
        beforeCrash.throwBefore = true;
        BlockEntityPayloadContentRuntime.InMemoryJournal beforeJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime beforeRuntime = new BlockEntityPayloadContentRuntime(
                plan, beforeCrash, beforeJournal);
        require(beforeRuntime.step().state() == BlockEntityPayloadContentRuntime.State.RETRYABLE
                        && beforeJournal.pending().isEmpty(),
                "pre-side-effect crash clears intent for exact retry");
        beforeCrash.throwBefore = false;
        require(beforeRuntime.resume().state() == BlockEntityPayloadContentRuntime.State.COMPLETE,
                "retry after pre-effect crash terminates complete");

        // Post-side-effect crash settles both live sides exactly once.
        FakeMutation afterCrash = new FakeMutation(
                List.of(stone), List.of(sourceDirt), "source-main");
        afterCrash.throwAfter = true;
        BlockEntityPayloadContentRuntime.InMemoryJournal afterJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime afterRuntime = new BlockEntityPayloadContentRuntime(
                plan, afterCrash, afterJournal);
        BlockEntityPayloadContentRuntime.StepResult post = afterRuntime.step();
        require(post.state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && post.receipts().size() == 1
                        && post.receipts().get(0).debitSettled(),
                "post-side-effect crash settles exact target/source exactly once");

        FakeMutation foreign = new FakeMutation(stone);
        foreign.targetSlots.put(9, new InventoryStack(9, "minecraft:gold_ingot", 1,
                GOLD_FINGERPRINT));
        BlockEntityPayloadContentRuntime foreignRuntime =
                new BlockEntityPayloadContentRuntime(
                        plan, foreign, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(foreignRuntime.step().failure()
                        == BlockEntityPayloadContentRuntime.Failure.LIVE_SLOT_CONFLICT,
                "foreign target extra fails closed");
        FakeMutation concurrentForeign = new FakeMutation(
                List.of(), List.of(sourceStone()), "source-split");
        concurrentForeign.mode = FakeMode.TARGET_EXTRA_AFTER;
        BlockEntityPayloadContentRuntime.InMemoryJournal concurrentJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime concurrentRuntime = new BlockEntityPayloadContentRuntime(
                singlePlan(operation, "target-concurrent"), concurrentForeign, concurrentJournal);
        require(concurrentRuntime.step().state() == BlockEntityPayloadContentRuntime.State.RETRYABLE
                        && concurrentRuntime.failure()
                                == BlockEntityPayloadContentRuntime.Failure.LIVE_SLOT_CONFLICT
                        && concurrentJournal.pending().isPresent()
                        && concurrentJournal.receipts().isEmpty(),
                "foreign extra appearing during transfer blocks receipt settlement");

        // Free mode retains deficits and executes authorized no-debit target mutations.
        BlockEntityPayloadContentPlan freePlan = BlockEntityPayloadContentPlan.of(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                "target-free", 1L, "minecraft:shulker_box", expected, true);
        BlockEntityPayloadContentPlan.Audit freeAudit =
                freePlan.audit(new InventoryContents(List.of()));
        require(freeAudit.shoppingList().equals(List.of(stone, dirt))
                        && !freeAudit.acquisitionRequired() && !freeAudit.debitRequired(),
                "free audit retains deficits without acquisition or debit");
        FakeMutation freeMutation = new FakeMutation();
        BlockEntityPayloadContentRuntime freeRuntime = new BlockEntityPayloadContentRuntime(
                freePlan, freeMutation, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        BlockEntityPayloadContentRuntime.StepResult freeFirst = freeRuntime.step();
        require(freeFirst.state() == BlockEntityPayloadContentRuntime.State.READY
                        && freeFirst.failure() == BlockEntityPayloadContentRuntime.Failure.NONE
                        && freeFirst.receipts().size() == 1
                        && !freeFirst.receipts().get(0).debitRequired()
                        && freeMutation.mutationCalls == 1,
                "free deficit is mutated and settled with no debit, not marked complete early");
        BlockEntityPayloadContentRuntime.StepResult freeComplete = freeRuntime.step();
        require(freeComplete.state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && freeComplete.receipts().size() == 2
                        && freeMutation.mutationCalls == 2,
                "free mode completes only after every exact target slot matches");

        // A persisted paid intent from a crashed owner settles both sides on restart.
        BlockEntityPayloadContentRuntime.InMemoryJournal restartJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime.SourceTransfer restartSource =
                new BlockEntityPayloadContentRuntime.SourceTransfer(
                        "source-main",
                        BlockEntityPayloadContentRuntime.SlotState.of(11, sourceDirt),
                        BlockEntityPayloadContentRuntime.SlotState.of(11, null));
        restartJournal.persist(new BlockEntityPayloadContentRuntime.PendingIntent(
                plan.contentUnit(), plan.operationId(), 4, dirt,
                new BlockEntityPayloadContentRuntime.SlotState(4, Optional.empty()),
                Optional.of(restartSource)));
        FakeMutation restarted = new FakeMutation(
                List.of(stone, dirt), List.of(), "source-main");
        BlockEntityPayloadContentRuntime restartedRuntime = new BlockEntityPayloadContentRuntime(
                plan, restarted, restartJournal);
        require(restartedRuntime.resume().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && restartJournal.pending().isEmpty()
                        && restartJournal.receipts().size() == 1,
                "restart settles persisted post-transfer target/source intent exactly once");

        BlockEntityPayloadContentRuntime.InMemoryJournal conflictingJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        conflictingJournal.persist(new BlockEntityPayloadContentRuntime.PendingIntent(
                plan.contentUnit(),
                UUID.fromString("00000000-0000-0000-0000-000000000099"),
                4,
                dirt,
                new BlockEntityPayloadContentRuntime.SlotState(4, Optional.empty()),
                Optional.of(restartSource)));
        BlockEntityPayloadContentRuntime conflictingRuntime =
                new BlockEntityPayloadContentRuntime(
                        plan, restarted, conflictingJournal);
        require(conflictingRuntime.step().failure()
                        == BlockEntityPayloadContentRuntime.Failure.PENDING_OPERATION_CONFLICT,
                "foreign pending operation fails closed");

        // Four split outcomes: neither, source-only, target-only (reconciled), and both.
        BlockEntityPayloadContentPlan singlePlan = BlockEntityPayloadContentPlan.of(
                operation, "target-split", 1L, "minecraft:shulker_box",
                new InventoryContents(List.of(stone)), false);
        FakeMutation neither = new FakeMutation(List.of(), List.of(sourceStone()), "source-split");
        neither.mode = FakeMode.NONE;
        BlockEntityPayloadContentRuntime neitherRuntime = new BlockEntityPayloadContentRuntime(
                singlePlan, neither, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(neitherRuntime.step().state() == BlockEntityPayloadContentRuntime.State.RETRYABLE
                        && neitherRuntime.failure()
                        == BlockEntityPayloadContentRuntime.Failure.MUTATION_NO_EFFECT,
                "neither-side outcome is retryable without a receipt");

        FakeMutation sourceOnly = new FakeMutation(
                List.of(), List.of(sourceStone()), "source-split");
        sourceOnly.mode = FakeMode.SOURCE_ONLY_THEN_BOTH;
        BlockEntityPayloadContentRuntime.InMemoryJournal sourceOnlyJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime sourceOnlyRuntime = new BlockEntityPayloadContentRuntime(
                singlePlan, sourceOnly, sourceOnlyJournal);
        require(sourceOnlyRuntime.step().state()
                        == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && sourceOnlyJournal.receipts().size() == 1
                        && sourceOnly.mutationCalls == 2
                        && sourceOnly.sourceSlots.isEmpty(),
                "source-only outcome finishes target without re-debiting custody");
        FakeMutation sourceOnlyCrash = new FakeMutation(
                List.of(), List.of(sourceStone()), "source-split-crash");
        sourceOnlyCrash.mode = FakeMode.SOURCE_ONLY_THEN_BOTH;
        sourceOnlyCrash.throwAfterSourceOnly = true;
        BlockEntityPayloadContentRuntime.InMemoryJournal sourceOnlyCrashJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime sourceOnlyCrashRuntime =
                new BlockEntityPayloadContentRuntime(
                        singlePlan(operation, "target-source-only-crash"),
                        sourceOnlyCrash, sourceOnlyCrashJournal);
        require(sourceOnlyCrashRuntime.step().state()
                        == BlockEntityPayloadContentRuntime.State.RETRYABLE
                        && sourceOnlyCrashJournal.pending().isPresent(),
                "source-only crash persists the split intent for restart");
        sourceOnlyCrash.throwAfterSourceOnly = false;
        require(sourceOnlyCrashRuntime.resume().state()
                        == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && sourceOnlyCrashRuntime.receipts().size() == 1
                        && sourceOnlyCrash.mutationCalls == 2,
                "source-only crash restart completes target without a second debit");

        FakeMutation targetOnly = new FakeMutation(
                List.of(), List.of(sourceStone()), "source-split");
        targetOnly.mode = FakeMode.TARGET_ONLY_THEN_BOTH;
        BlockEntityPayloadContentRuntime targetOnlyRuntime = new BlockEntityPayloadContentRuntime(
                singlePlan, targetOnly, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(targetOnlyRuntime.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && targetOnly.mutationCalls == 2
                        && targetOnlyRuntime.failure() == BlockEntityPayloadContentRuntime.Failure.NONE,
                "target-only outcome retries source custody and settles both sides");

        InventoryStack splitExpected = new InventoryStack(
                0, "minecraft:stone", 64, STONE_FINGERPRINT);
        BlockEntityPayloadContentPlan splitPlan = BlockEntityPayloadContentPlan.of(
                operation, "target-split-64", 1L, "minecraft:shulker_box",
                new InventoryContents(List.of(splitExpected)), false);
        FakeMutation splitMutation = new FakeMutation(
                List.of(),
                List.of(
                        new InventoryStack(10, "minecraft:stone", 32, STONE_FINGERPRINT),
                        new InventoryStack(11, "minecraft:stone", 32, STONE_FINGERPRINT)),
                "source-split-64");
        BlockEntityPayloadContentRuntime splitRuntime = new BlockEntityPayloadContentRuntime(
                splitPlan, splitMutation, new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(splitRuntime.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && splitRuntime.receipts().get(0).debit().sourceTransfers().size() == 2
                        && splitMutation.sourceSlots.isEmpty(),
                "paid exact transfer settles split 32-plus-32 source parts");
        expectFailure(() -> new BlockEntityPayloadContentRuntime.PendingIntent(
                        splitPlan.contentUnit(), splitPlan.operationId(), 0,
                        new InventoryStack(0, "minecraft:stone", 1, STONE_FINGERPRINT),
                        new BlockEntityPayloadContentRuntime.SlotState(0, Optional.empty()),
                        List.of(new BlockEntityPayloadContentRuntime.SourceTransfer(
                                "source-split-64",
                                BlockEntityPayloadContentRuntime.SlotState.of(10, sourceStone()),
                                BlockEntityPayloadContentRuntime.SlotState.of(10, null)))),
                "source part excess cannot over-credit a smaller target deficit");

        // Same operation and slot are distinct receipt keys for two shulkers with different targets.
        InventoryStack targetStone = new InventoryStack(0, "minecraft:stone", 3, STONE_FINGERPRINT);
        InventoryContents oneStack = new InventoryContents(List.of(targetStone));
        BlockEntityPayloadContentPlan shulkerA = BlockEntityPayloadContentPlan.of(
                operation, "shulker-a", 1L, "minecraft:shulker_box", oneStack, false);
        BlockEntityPayloadContentPlan shulkerB = BlockEntityPayloadContentPlan.of(
                operation, "shulker-b", 1L, "minecraft:shulker_box", oneStack, false);
        BlockEntityPayloadContentRuntime.InMemoryJournal sharedJournal =
                new BlockEntityPayloadContentRuntime.InMemoryJournal();
        BlockEntityPayloadContentRuntime runtimeA = new BlockEntityPayloadContentRuntime(
                shulkerA,
                new FakeMutation(List.of(), List.of(sourceStone()), "source-shared"),
                sharedJournal);
        require(runtimeA.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE,
                "first slot-zero shulker settles");
        BlockEntityPayloadContentRuntime runtimeB = new BlockEntityPayloadContentRuntime(
                shulkerB,
                new FakeMutation(List.of(), List.of(sourceStone()), "source-shared"),
                sharedJournal);
        require(runtimeB.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && sharedJournal.receipts().size() == 2
                        && !sharedJournal.receipts().get(0).contentUnit()
                                .equals(sharedJournal.receipts().get(1).contentUnit()),
                "two shulkers sharing slot zero do not collapse idempotence receipts");

        // A later replacement has a new frozen sequence and therefore a new receipt after theft.
        BlockEntityPayloadContentPlan replacement = BlockEntityPayloadContentPlan.of(
                operation, "shulker-a", 2L, "minecraft:shulker_box", oneStack, false);
        BlockEntityPayloadContentRuntime replacementRuntime = new BlockEntityPayloadContentRuntime(
                replacement,
                new FakeMutation(List.of(), List.of(sourceStone()), "source-shared"),
                sharedJournal);
        require(replacementRuntime.step().state() == BlockEntityPayloadContentRuntime.State.COMPLETE
                        && sharedJournal.receipts().size() == 3,
                "theft then replacement sequence creates a new billed receipt");

        // Decorated pots use one atomic ordered Decorations record.  Duplicate sherds retain
        // multiplicity as four distinct target units and four exact source debits.
        net.minecraft.nbt.CompoundTag potTag = new net.minecraft.nbt.CompoundTag();
        potTag.putString("id", "minecraft:decorated_pot");
        net.minecraft.nbt.ListTag potSherds = new net.minecraft.nbt.ListTag();
        potSherds.add(net.minecraft.nbt.StringTag.valueOf("minecraft:angler_pottery_sherd"));
        potSherds.add(net.minecraft.nbt.StringTag.valueOf("minecraft:angler_pottery_sherd"));
        potSherds.add(net.minecraft.nbt.StringTag.valueOf("minecraft:angler_pottery_sherd"));
        potSherds.add(net.minecraft.nbt.StringTag.valueOf("minecraft:angler_pottery_sherd"));
        potTag.put("sherds", potSherds);
        BlockEntityPayloadBridge.Payload potPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:decorated_pot", potTag);
        InventoryContents potExpected = BlockEntityPayloadBridge.inventoryContents(potPayload);
        BlockEntityPayloadContentPlan potPlan = BlockEntityPayloadContentPlan.of(
                operation, "pot-paid", 1L, "minecraft:decorated_pot", potExpected, false);
        require(potPlan.audit(BlockEntityPayloadBridge.decoratedPotPristineContents()).status()
                        == BlockEntityPayloadContentPlan.MatchStatus.DEFICIT
                        && potPlan.audit(BlockEntityPayloadBridge.decoratedPotPristineContents())
                                .shoppingList().equals(List.copyOf(potExpected.stacks())),
                "pristine pot exposes four exact sherd deficits");
        PotFakeMutation potMutation = new PotFakeMutation(
                BlockEntityPayloadBridge.decoratedPotPristineContents(),
                List.of(new InventoryStack(10, "minecraft:angler_pottery_sherd", 4,
                        BlockEntityPayloadBridge.taglessStackFingerprint(
                                "minecraft:angler_pottery_sherd"))),
                "pot-source");
        BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal potJournal =
                new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal();
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime potRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        potPlan, potPayload, potMutation, potJournal);
        require(potRuntime.step().state() == BlockEntityPayloadContentRuntime.PotState.COMPLETE
                        && potMutation.atomicCalls == 1
                        && potMutation.debitCalls == 4
                        && potJournal.receipts().size() == 1
                        && potMutation.sourceSlots.isEmpty(),
                "paid pot settles duplicate sherd multiplicity before one atomic apply");

        List<BlockEntityPayloadContentRuntime.PotIngredientTransfer> orderedPotTransfers =
                potTransfers(potExpected, potMutation.initialSources(), "pot-resume-source");
        BlockEntityPayloadContentRuntime.PotPendingIntent orderedPotIntent =
                new BlockEntityPayloadContentRuntime.PotPendingIntent(
                        potPlan.contentUnit(), potPlan.operationId(),
                        BlockEntityPayloadBridge.decoratedPotPristineContents(), potExpected,
                        orderedPotTransfers, true);
        for (int settledParts : List.of(1, 2, 4)) {
            PotFakeMutation resumedParts = new PotFakeMutation(
                    BlockEntityPayloadBridge.decoratedPotPristineContents(), potMutation.initialSources(),
                    "pot-resume-source");
            for (int index = 0; index < settledParts; index++) {
                resumedParts.debitSource(orderedPotTransfers.get(index));
            }
            resumedParts.debitCalls = 0;
            BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal resumedJournal =
                    new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal();
            resumedJournal.persist(orderedPotIntent);
            BlockEntityPayloadContentRuntime.DecoratedPotRuntime resumedPartsRuntime =
                    new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                            potPlan, potPayload, resumedParts, resumedJournal);
            require(resumedPartsRuntime.resume().state()
                            == BlockEntityPayloadContentRuntime.PotState.COMPLETE
                            && resumedParts.debitCalls == 4 - settledParts
                            && resumedJournal.receipts().size() == 1,
                    "pot resumes after " + settledParts + " grouped source debits without double debit");
        }
        expectFailure(() -> new BlockEntityPayloadContentRuntime.PotPendingIntent(
                        potPlan.contentUnit(), potPlan.operationId(),
                        BlockEntityPayloadBridge.decoratedPotPristineContents(), potExpected,
                        List.of(new BlockEntityPayloadContentRuntime.PotIngredientTransfer(
                                0, potExpected.stacks().get(0),
                                new BlockEntityPayloadContentRuntime.SourceTransfer(
                                        "pot-resume-source",
                                        BlockEntityPayloadContentRuntime.SlotState.of(
                                                10, potMutation.initialSources().get(0)),
                                        BlockEntityPayloadContentRuntime.SlotState.of(10, null)))),
                        true),
                "malformed pot intent missing ordered sherd parts is rejected");
        PotFakeMutation potPostFault = new PotFakeMutation(
                BlockEntityPayloadBridge.decoratedPotPristineContents(), potMutation.initialSources(),
                "pot-post-fault-source");
        potPostFault.throwAfterAtomic = true;
        BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal potPostJournal =
                new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal();
        require(new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        potPlan, potPayload, potPostFault, potPostJournal).step().state()
                        == BlockEntityPayloadContentRuntime.PotState.COMPLETE
                        && potPostJournal.receipts().size() == 1,
                "pot post-atomic fault reconciles target/source before receipt");

        BlockEntityPayloadContentPlan freePotPlan = BlockEntityPayloadContentPlan.of(
                UUID.fromString("00000000-0000-0000-0000-000000000003"),
                "pot-free", 1L, "minecraft:decorated_pot", potExpected, true);
        PotFakeMutation freePotMutation = new PotFakeMutation(
                BlockEntityPayloadBridge.decoratedPotPristineContents(), List.of(), "pot-free-source");
        BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal freePotJournal =
                new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal();
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime freePotRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        freePotPlan, potPayload, freePotMutation, freePotJournal);
        require(freePotRuntime.step().state() == BlockEntityPayloadContentRuntime.PotState.COMPLETE
                        && freePotMutation.atomicCalls == 1
                        && freePotMutation.debitCalls == 0
                        && !freePotJournal.receipts().get(0).debitRequired(),
                "free pot applies exact target without acquisition or debit");

        // Restart after all source debits but before the atomic world apply settles exactly once.
        PotFakeMutation restartPotMutation = new PotFakeMutation(
                BlockEntityPayloadBridge.decoratedPotPristineContents(), potMutation.initialSources(),
                "pot-restart-source");
        restartPotMutation.mode = PotMode.SOURCE_ONLY;
        BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal restartPotJournal =
                new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal();
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime restartPotRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        potPlan, potPayload, restartPotMutation, restartPotJournal);
        require(restartPotRuntime.step().state()
                        == BlockEntityPayloadContentRuntime.PotState.RETRYABLE
                        && restartPotJournal.pending().isPresent()
                        && restartPotMutation.debitCalls == 4,
                "pot restart leaves source-settled atomic intent pending");
        restartPotMutation.mode = PotMode.BOTH;
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime resumedPotRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        potPlan, potPayload, restartPotMutation, restartPotJournal);
        require(resumedPotRuntime.resume().state() == BlockEntityPayloadContentRuntime.PotState.COMPLETE
                        && restartPotMutation.debitCalls == 4
                        && restartPotMutation.atomicCalls == 2,
                "pot restart applies target without repeating source debits");

        // Target-only restart evidence (target already exact, source still before) settles source
        // custody and emits the single receipt without applying the pot again.
        PotFakeMutation targetOnlyPot = new PotFakeMutation(
                potExpected, potMutation.initialSources(), "pot-target-only-source");
        BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal targetOnlyJournal =
                new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal();
        targetOnlyJournal.persist(new BlockEntityPayloadContentRuntime.PotPendingIntent(
                potPlan.contentUnit(), potPlan.operationId(),
                BlockEntityPayloadBridge.decoratedPotPristineContents(), potExpected,
                potTransfers(potExpected, potMutation.initialSources(), "pot-target-only-source"),
                true));
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime targetOnlyPotRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        potPlan, potPayload, targetOnlyPot, targetOnlyJournal);
        require(targetOnlyPotRuntime.resume().state() == BlockEntityPayloadContentRuntime.PotState.COMPLETE
                        && targetOnlyPot.atomicCalls == 0
                        && targetOnlyPot.debitCalls == 4
                        && targetOnlyJournal.receipts().size() == 1,
                "pot target-only evidence settles source without duplicate atomic apply");

        PotFakeMutation neitherPot = new PotFakeMutation(
                BlockEntityPayloadBridge.decoratedPotPristineContents(), potMutation.initialSources(),
                "pot-neither-source");
        neitherPot.mode = PotMode.NEITHER;
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime neitherPotRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        potPlan, potPayload, neitherPot,
                        new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal());
        require(neitherPotRuntime.step().state() == BlockEntityPayloadContentRuntime.PotState.RETRYABLE,
                "pot neither-side fault remains pending without receipt");
        PotFakeMutation foreignPot = new PotFakeMutation(
                new InventoryContents(List.of(new InventoryStack(
                        0, "minecraft:gold_ingot", 1,
                        BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:gold_ingot")))),
                List.of(), "pot-foreign-source");
        BlockEntityPayloadContentRuntime.DecoratedPotRuntime foreignPotRuntime =
                new BlockEntityPayloadContentRuntime.DecoratedPotRuntime(
                        BlockEntityPayloadContentPlan.of(
                                UUID.fromString("00000000-0000-0000-0000-000000000004"),
                                "pot-foreign", 1L, "minecraft:decorated_pot", potExpected, true),
                        potPayload, foreignPot,
                        new BlockEntityPayloadContentRuntime.InMemoryDecoratedPotJournal());
        require(foreignPotRuntime.step().failure()
                        == BlockEntityPayloadContentRuntime.Failure.POT_TARGET_CONFLICT,
                "foreign pot decoration drift fails closed");

        net.minecraft.nbt.CompoundTag safeItemTag = new net.minecraft.nbt.CompoundTag();
        safeItemTag.putInt("minecraft:custom_model_data", 17);
        InventoryStack taggedStone = new InventoryStack(
                0,
                "minecraft:stone",
                1,
                BlockEntityPayloadBridge.stackFingerprint("minecraft:stone", safeItemTag),
                safeItemTag);
        BlockEntityPayloadContentPlan taggedFreePlan = BlockEntityPayloadContentPlan.of(
                 operation, "tagged-free", 1L, "minecraft:shulker_box",
                 new InventoryContents(List.of(taggedStone)), true);
        require(taggedFreePlan.audit(new InventoryContents(List.of())).shoppingList().get(0)
                        .canonicalItemTag().equals(safeItemTag),
                "free shopping audit retains bounded tag reconstruction data");
        FakeMutation taggedFreeMutation = new FakeMutation();
        BlockEntityPayloadContentRuntime taggedFreeRuntime = new BlockEntityPayloadContentRuntime(
                taggedFreePlan, taggedFreeMutation,
                new BlockEntityPayloadContentRuntime.InMemoryJournal());
        require(taggedFreeRuntime.step().receipts().get(0).expected().canonicalItemTag()
                        .equals(safeItemTag)
                        && !taggedFreeRuntime.receipts().get(0).debitRequired()
                        && taggedFreeRuntime.step().state()
                                == BlockEntityPayloadContentRuntime.State.COMPLETE,
                "free mode reconstructs bounded tagged stack without debit");
        expectFailure(() -> new InventoryStack(0, "minecraft:stone", 65, STONE_FINGERPRINT),
                "overstacked stone is rejected");
        expectFailure(() -> new InventoryStack(0, "minecraft:diamond_sword", 2, STONE_FINGERPRINT),
                "overstacked unstackable item is rejected");
        expectFailure(() -> BlockEntityPayloadContentPlan.of(
                                operation, "nested-target", 1L, "minecraft:shulker_box",
                                new InventoryContents(List.of(new InventoryStack(
                                        0, "minecraft:shulker_box", 1,
                                        BlockEntityPayloadBridge.taglessStackFingerprint(
                                                "minecraft:shulker_box")))), false),
                "nested shulker target content is rejected by direct plan construction");
    }

    private static InventoryStack sourceStone() {
        return new InventoryStack(10, "minecraft:stone", 3, STONE_FINGERPRINT);
    }

    private static BlockEntityPayloadContentPlan singlePlan(UUID operation, String targetUnitId) {
        return BlockEntityPayloadContentPlan.of(
                operation, targetUnitId, 1L, "minecraft:shulker_box",
                new InventoryContents(List.of(new InventoryStack(
                        0, "minecraft:stone", 3, STONE_FINGERPRINT))), false);
    }

    private static List<BlockEntityPayloadContentRuntime.PotIngredientTransfer> potTransfers(
            InventoryContents expected, List<InventoryStack> source, String sourceUnitId) {
        java.util.ArrayList<BlockEntityPayloadContentRuntime.PotIngredientTransfer> transfers =
                new java.util.ArrayList<>();
        InventoryStack ingredient = source.get(0);
        for (int index = 0; index < expected.stacks().size(); index++) {
            int remaining = ingredient.count() - expected.stacks().get(index).count();
            BlockEntityPayloadContentRuntime.SourceTransfer debit =
                    new BlockEntityPayloadContentRuntime.SourceTransfer(
                            sourceUnitId,
                            BlockEntityPayloadContentRuntime.SlotState.of(ingredient.slot(), ingredient),
                            remaining == 0
                                    ? BlockEntityPayloadContentRuntime.SlotState.of(ingredient.slot(), null)
                                    : BlockEntityPayloadContentRuntime.SlotState.of(
                                            ingredient.slot(),
                                            new InventoryStack(
                                                    ingredient.slot(), ingredient.itemId(), remaining,
                                                    ingredient.stackFingerprintSha256(),
                                                    ingredient.canonicalItemTag())));
            transfers.add(new BlockEntityPayloadContentRuntime.PotIngredientTransfer(
                    expected.stacks().get(index).slot(), expected.stacks().get(index), debit));
            if (remaining > 0) {
                ingredient = debit.after().stack().orElseThrow();
            }
        }
        return List.copyOf(transfers);
    }

    private enum FakeMode {
        BOTH,
        NONE,
        SOURCE_ONLY,
        SOURCE_ONLY_THEN_BOTH,
        TARGET_ONLY_THEN_BOTH,
        TARGET_EXTRA_AFTER
    }

    private static final class FakeMutation
            implements BlockEntityPayloadContentRuntime.ExactSlotMutation {
        private final Map<Integer, InventoryStack> targetSlots = new HashMap<>();
        private final Map<Integer, InventoryStack> sourceSlots = new HashMap<>();
        private final String sourceUnitId;
        private boolean throwBefore;
        private boolean throwAfter;
        private boolean throwAfterSourceOnly;
        private int mutationCalls;
        private FakeMode mode = FakeMode.BOTH;

        private FakeMutation(InventoryStack... initial) {
            this(List.of(initial), List.of(), "fixture-source");
        }

        private FakeMutation(
                List<InventoryStack> target,
                List<InventoryStack> source,
                String sourceUnitId) {
            this.sourceUnitId = sourceUnitId;
            for (InventoryStack stack : target) targetSlots.put(stack.slot(), stack);
            for (InventoryStack stack : source) sourceSlots.put(stack.slot(), stack);
        }

        @Override
        public InventoryContents readTargetContents() {
            return new InventoryContents(List.copyOf(targetSlots.values()));
        }

        @Override
        public InventoryContents readSourceContents() {
            return new InventoryContents(List.copyOf(sourceSlots.values()));
        }

        @Override
        public String sourceUnitId() {
            return sourceUnitId;
        }

        @Override
        public void mutate(BlockEntityPayloadContentRuntime.PendingIntent intent) {
            mutationCalls++;
            if (throwBefore) throw new IllegalStateException("pre-effect fixture");
            if (mode == FakeMode.NONE) return;
            if (mode == FakeMode.SOURCE_ONLY
                    || (mode == FakeMode.SOURCE_ONLY_THEN_BOTH && mutationCalls == 1)) {
                debitSources(intent);
                if (throwAfterSourceOnly) throw new IllegalStateException("source-only post-effect fixture");
                return;
            }
            if (!targetSlots.containsKey(intent.slot())
                    || !targetSlots.get(intent.slot()).equals(intent.expected())) {
                targetSlots.put(intent.slot(), intent.expected());
            }
            if (mode == FakeMode.TARGET_EXTRA_AFTER) {
                targetSlots.put(9, new InventoryStack(
                        9, "minecraft:gold_ingot", 1,
                        BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:gold_ingot")));
            }
            if (mode == FakeMode.TARGET_ONLY_THEN_BOTH && mutationCalls == 1) return;
            if (intent.sourceTransfers().isEmpty()) return;
            debitSources(intent);
            if (throwAfter) throw new IllegalStateException("post-effect fixture");
        }

        private void debitSources(BlockEntityPayloadContentRuntime.PendingIntent intent) {
            for (BlockEntityPayloadContentRuntime.SourceTransfer transfer : intent.sourceTransfers()) {
                InventoryStack current = sourceSlots.get(transfer.before().slot());
                if (transfer.after().stack().filter(value -> value.equals(current)).isPresent()
                        || (transfer.after().stack().isEmpty() && current == null)) {
                    continue;
                }
                if (!transfer.before().stack().orElseThrow().equals(current)) {
                    throw new IllegalStateException("source fixture fence mismatch");
                }
                if (transfer.after().stack().isPresent()) {
                    sourceSlots.put(transfer.after().slot(), transfer.after().stack().orElseThrow());
                } else {
                    sourceSlots.remove(transfer.after().slot());
                }
            }
        }
    }

    private enum PotMode {
        BOTH,
        NEITHER,
        SOURCE_ONLY,
        TARGET_ONLY
    }

    /** Fake uses one ordered four-side target replacement, never a virtual per-slot setter. */
    private static final class PotFakeMutation
            implements BlockEntityPayloadContentRuntime.DecoratedPotAtomicMutation {
        private final Map<Integer, InventoryStack> targetSlots = new HashMap<>();
        private final Map<Integer, InventoryStack> sourceSlots = new HashMap<>();
        private final List<InventoryStack> initialSources;
        private final String sourceUnitId;
        private PotMode mode = PotMode.BOTH;
        private int debitCalls;
        private int atomicCalls;
        private boolean throwAfterAtomic;

        private PotFakeMutation(
                InventoryContents target, List<InventoryStack> source, String sourceUnitId) {
            this.sourceUnitId = sourceUnitId;
            this.initialSources = List.copyOf(source);
            for (InventoryStack stack : target.stacks()) targetSlots.put(stack.slot(), stack);
            for (InventoryStack stack : source) sourceSlots.put(stack.slot(), stack);
        }

        private List<InventoryStack> initialSources() {
            return initialSources;
        }

        @Override
        public InventoryContents readPotContents() {
            return new InventoryContents(List.copyOf(targetSlots.values()));
        }

        @Override
        public InventoryContents readSourceContents() {
            return new InventoryContents(List.copyOf(sourceSlots.values()));
        }

        @Override
        public String sourceUnitId() {
            return sourceUnitId;
        }

        @Override
        public void debitSource(BlockEntityPayloadContentRuntime.PotIngredientTransfer transfer) {
            debitCalls++;
            if (mode == PotMode.NEITHER || mode == PotMode.TARGET_ONLY) return;
            BlockEntityPayloadContentRuntime.SourceTransfer source = transfer.source();
            InventoryStack current = sourceSlots.get(source.before().slot());
            if (!source.before().stack().orElseThrow().equals(current)) {
                throw new IllegalStateException("pot source fixture fence mismatch");
            }
            if (source.after().stack().isPresent()) {
                sourceSlots.put(source.after().slot(), source.after().stack().orElseThrow());
            } else {
                sourceSlots.remove(source.after().slot());
            }
        }

        @Override
        public void applyAtomicTarget(
                BlockEntityPayloadBridge.Payload payload,
                BlockEntityPayloadContentRuntime.DecoratedPotRuntime authorization) {
            atomicCalls++;
            if (mode == PotMode.NEITHER || mode == PotMode.SOURCE_ONLY) return;
            InventoryContents expected = BlockEntityPayloadBridge.inventoryContents(payload);
            targetSlots.clear();
            for (InventoryStack stack : expected.stacks()) targetSlots.put(stack.slot(), stack);
            if (throwAfterAtomic) throw new IllegalStateException("pot post-apply fixture");
        }
    }

    private static void expectFailure(Runnable action, String label) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(label);
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
