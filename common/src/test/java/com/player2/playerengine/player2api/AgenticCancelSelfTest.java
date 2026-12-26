package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.*;
import static com.player2.playerengine.player2api.AutonomyFixture.EMPTY;
import static com.player2.playerengine.player2api.AutonomyFixture.require;

import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticStepFactoryRegistry;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.ChainResumeWorldRuntime;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.MinecraftRecoveryStepContractEnvironment;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.RecoveryBudgetPolicy;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryRetryBudget;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.RecoverySupplyPlan;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.commands.ChainTicketCommands;
import com.player2.playerengine.commands.ChainTicketCommandService.BoundedTicketView;
import com.player2.playerengine.commands.ChainTicketCommandService.OutboxAcknowledgement;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeAccess;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.tasks.agentic.FuelGatherParams;
import com.player2.playerengine.tasks.agentic.FuelGatherTask;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.agentic.MineBlockTask;
import com.player2.playerengine.tasks.agentic.ToolAcquisitionTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * An {@code agentic} plan that something else ends while a step runs is a cancelled plan (owner decision 2026-12-24,
 * round 5): once in the action log, and exactly one line for the player, which never speaks of a failure. After the
 * player's own order or stop that line is the answer to it. A step that really fails has one line too, without
 * internal names, and a step that succeeds has its own line alone, unless the plan had to be repaired. The plans come
 * from real replies through the real planner, plan executor, durable recovery and task chain.
 */
public final class AgenticCancelSelfTest {
    /** Without a ticket and with one. */
    private static final List<String> PLANS = List.of("resolve_storage_chest", "gather_loose_items");
    private static final java.util.function.BooleanSupplier JOB_WAITS = () -> true;
    private static final List<String> SAVED_PLANS = List.of("gather_loose_items", "mine_block");
    private static final List<String> CANCELLED = List.of("message.playerengine.recovery.cancelled");
    private static final List<String> STOP_ANSWER = List.of("message.playerengine.agent.owner_stop_ack[Ada]");
    private static final String GATHERED = gathered(0, "nothing_there");
    private static final String REPAIRED = "message.playerengine.recovery.repair_succeeded";
    /**
     * What she is doing right now. The player reads it only if the last line is 1.5 s old, so a slow PC shows more. And no
     * way leads anywhere in this empty world.
     */
    private static final List<String> DOING = List.of("message.playerengine.gather.started",
            "message.playerengine.gather.moving", "message.playerengine.gather.freeing_slot",
            "message.playerengine.storage_chest.searching", "message.playerengine.storage_chest.none_nearby",
            "message.playerengine.storage_chest.found", "message.playerengine.storage_chest.placing",
            "message.playerengine.storage_chest.verifying", "message.playerengine.tool.searching",
            "message.playerengine.tool.none_in_chests", "message.playerengine.tool.taking",
            "message.playerengine.tool.crafting", "message.playerengine.mine.step.",
            "message.playerengine.path.no_route");
    /** The second line is the guard's own: there is nothing to scan in this empty world. */
    private static final List<String> GUARD_ANSWER = List.of("message.playerengine.autonomy.order_hero[Ada]",
            "message.playerengine.default_state.runtime.hero_scan_unavailable");

    private static final String FELL_SHORT = "Durable task-chain result: the plan ran to its end, but its mining fell short: %s."
            + " Do not claim more than that.";
    private static final String GATHER_FELL_SHORT = FELL_SHORT.replace("its mining", "its gathering");
    private static final String GATHERING_DONE = "Durable task-chain result: the requested operation completed successfully."
            + " The gathering step %s.";
    private static final String NOTHING_LEFT = GATHERING_DONE.formatted("confirmed no pickup; no matching items were left nearby");

    /** Tickets of plans that a case is done with, before it starts another one. */
    private static final Set<UUID> ENDED = new HashSet<>();

    private AgenticCancelSelfTest() {}

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        AssertionError failures = new AssertionError("Agentic cancel checks failed");
        try {
            for (String kind : PLANS) {
                run(failures, "order cuts off own " + kind, () -> anOrderCutsOffHerOwnPlan(kind));
                run(failures, "stop ends " + kind, () -> aStopEndsAPlan(kind));
                run(failures, "another job replaces " + kind, () -> anotherJobReplacesAPlan(kind));
                run(failures, "another job replaces unstarted " + kind, () -> anotherJobReplacesAnUnstartedStep(kind));
                run(failures, "chain cancel ends " + kind, () -> aChainCancelEndsAPlan(kind));
            }
            run(failures, "a plan that simply succeeds", () -> aPlanSucceeds(false, false, List.of(GATHERED)));
            run(failures, "a plan paused by a fight succeeds", () -> aPlanSucceeds(true, false, List.of(GATHERED)));
            run(failures, "a repaired plan succeeds", () -> aPlanSucceeds(true, true, List.of(REPAIRED, GATHERED)));
            run(failures, "three, a fight, two more", () -> aPausedGatherCountsTheWholeStep(1, Items.DIRT));
            run(failures, "three, a fight, two of another kind", () -> aPausedGatherCountsTheWholeStep(1, Items.GRAVEL));
            run(failures, "three, a fight, nothing left", () -> aPausedGatherCountsTheWholeStep(1, null));
            run(failures, "three, a fight, two more, a fight, two more", () -> aPausedGatherCountsTheWholeStep(2, Items.DIRT));
            run(failures, "three, a fight, two more, stop", AgenticCancelSelfTest::aStopAfterThePausedGatherPicksUpMore);
            run(failures, "three, then the bag is full", () -> aFullBag(true));
            run(failures, "nothing, for the bag is full", () -> aFullBag(false));
            run(failures, "a bag full of the same", () -> aBagFullOfTheSame(Items.DIRT, 0));
            run(failures, "a bag full of something else to gather", () -> aBagFullOfTheSame(Items.GRAVEL, 4));
            run(failures, "a full bag with room on a stack", AgenticCancelSelfTest::roomOnAStack);
            run(failures, "a full bag without junk", AgenticCancelSelfTest::aBagWithoutJunk);
            run(failures, "a full bag, and she makes room", () -> sheMakesRoom(Items.AIR));
            run(failures, "a full bag, and she makes room with emeralds in her hand", () -> sheMakesRoom(Items.EMERALD));
            for (int fights = 1; fights <= 3; fights++) {
                int times = fights;
                run(failures, "mining, " + times + " fight(s)", () -> aPausedMineCountsTheWholeStep(times, false));
                run(failures, "mining, " + times + " fight(s) over a drop", () -> aPausedMineCountsTheWholeStep(times, true));
            }
            run(failures, "mining, a fight after the last block", AgenticCancelSelfTest::aFightAfterTheLastBlock);
            run(failures, "mining, two, a fight, two more", AgenticCancelSelfTest::twoBlocksBeforeAFightAndTwoAfterIt);
            for (boolean fight : new boolean[]{false, true}) {
                String when = fight ? ", with a fight" : "";
                run(failures, "mining, no block is left" + when, () -> noBlockIsLeft(fight));
                run(failures, "mining, no way to the rest" + when, () -> noWayToTheRest(fight));
                run(failures, "mining, a drop is lost" + when, () -> aDropIsLost(fight));
            }
            for (boolean fight : new boolean[]{false, true}) {
                String when = fight ? ", with a fight" : "";
                run(failures, "mining without a number, all there was" + when, () -> allThereWas(fight));
                run(failures, "mining, all done as the time ends" + when, () -> allDoneAsTheTimeEnds(fight));
                run(failures, "mining, her drop is in an unloaded chunk, lost one: " + fight, () -> aDropInAnUnloadedChunk(fight));
            }
            run(failures, "mining, the drop is taken in a fight", AgenticCancelSelfTest::theDropIsTakenInAFight);
            run(failures, "mining, she takes the drop in a fight", AgenticCancelSelfTest::sheTakesTheDropInAFight);
            run(failures, "mining, a fight far away from the drop", AgenticCancelSelfTest::aFightFarFromTheDrop);
            run(failures, "mining, a fight before she sees the drop", AgenticCancelSelfTest::aFightBeforeSheSeesTheDrop);
            run(failures, "mining, no pickaxe after a fight", AgenticCancelSelfTest::noPickaxeAfterAFight);
            run(failures, "mining falls short, then a gather", AgenticCancelSelfTest::aShortMineBeforeAnotherStep);
            run(failures, "mining, then nothing is left to gather", AgenticCancelSelfTest::aCleanMineBeforeAnEmptySweep);
            for (String kind : SAVED_PLANS) {
                run(failures, "a new job during a fight, " + kind, () -> aNewJobDuringAFight(kind, false, false));
                run(failures, "a short new job during a fight, " + kind, () -> aNewJobDuringAFight(kind, false, true));
                run(failures, "a new job as a fight begins, " + kind, () -> aNewJobAsAFightBegins(kind));
                run(failures, "a new job before the first step, " + kind, () -> aNewJobBeforeTheFirstStep(kind));
                run(failures, "a stop during a fight, " + kind, () -> aStopDuringAFight(kind));
                for (boolean fight : new boolean[]{false, true}) {
                    String when = (fight ? " in a fight, " : ", ") + kind;
                    for (String again : List.of("at once", "as the old plan ends", "later")) {
                        run(failures, "stop and a new job, next stop " + again + when,
                                () -> aNewJobInTheMessageOfTheStop(kind, fight, again));
                    }
                    run(failures, "stop and a nod" + when, () -> aNodInTheMessageOfTheStop(kind, fight));
                    run(failures, "stop, then follow" + when, () -> aStateAfterTheStop(kind, fight, CompanionDefaultState.FOLLOW_OWNER));
                    run(failures, "stop, then follow, then a job" + when, () -> aStateAndAJobAfterTheStop(kind, fight));
                    run(failures, "follow, then stop" + when, () -> aStateBeforeTheStop(kind, fight));
                    run(failures, "chat off" + when, () -> chatOffEndsAPlan(kind, fight));
                }
                for (boolean second : new boolean[]{false, true}) {
                    String when = (second ? " before the second step, " : " before the first step, ") + kind;
                    run(failures, "stop" + when, () -> aStopBeforeAStep(kind, second, false));
                    run(failures, "stop and a new job" + when, () -> aStopBeforeAStep(kind, second, true));
                }
            }
            run(failures, "stop, then guard", () -> aStateAfterTheStop("mine_block", true, CompanionDefaultState.HERO));
            run(failures, "stop, then stay", () -> aStateAfterTheStop("mine_block", false, CompanionDefaultState.IDLE));
            run(failures, "the first stop as a result is saved", AgenticCancelSelfTest::theFirstStopIsForTheNewJob);
            run(failures, "a meal right after a fight", () -> aMealRightAfterAFight(false));
            run(failures, "a meal right after a fight over a drop", () -> aMealRightAfterAFight(true));
            run(failures, "a fight of one tick", AgenticCancelSelfTest::aFightOfOneTick);
            run(failures, "a fight while she gathers fuel", AgenticCancelSelfTest::aFightWhileSheGathersFuel);
            run(failures, "fuel, fights without end", () -> fightsWithoutEnd(false));
            run(failures, "fuel, fights without end, one coal in between", () -> fightsWithoutEnd(true));
            run(failures, "fuel, she has half of it", () -> halfOfTheFuel(false));
            run(failures, "fuel, she has half of it, and a chest", () -> halfOfTheFuel(true));
            run(failures, "furnace, gold in it", () -> whatLiesInTheFurnace(Items.AIR, Items.GOLD_INGOT, 2, 0, false));
            run(failures, "furnace, half of hers", () -> whatLiesInTheFurnace(Items.AIR, Items.IRON_INGOT, 2, 2, false));
            run(failures, "furnace, ore in it again", () -> whatLiesInTheFurnace(Items.RAW_IRON, Items.AIR, 0, 0, true));
            run(failures, "furnace, ore again and one is done", () -> whatLiesInTheFurnace(Items.RAW_IRON, Items.IRON_INGOT, 1, 0, true));
            run(failures, "furnace, ore again and all of hers", () -> whatLiesInTheFurnace(Items.RAW_IRON, Items.IRON_INGOT, 4, 4, false));
            run(failures, "furnace, ore again behind gold", () -> whatLiesInTheFurnace(Items.RAW_IRON, Items.GOLD_INGOT, 1, 0, false));
            run(failures, "a quiet tick between two fights", () -> aLullInAFight(1));
            run(failures, "eight quiet ticks between two fights", () -> aLullInAFight(8));
            run(failures, "stop before a queued order", () -> aStopBeforeAQueuedOrder(false));
            run(failures, "stop before a queued order, with a plan", () -> aStopBeforeAQueuedOrder(true));
            run(failures, "stop as the first save fails", () -> aStopAsTheFirstSaveFails(false));
            run(failures, "stop as the first save fails, and the next plan", () -> aStopAsTheFirstSaveFails(true));
            run(failures, "stop after she is loaded again", AgenticCancelSelfTest::aStopAfterSheIsLoadedAgain);
            run(failures, "stop while a build waits", () -> aStopWhileABuildWaits(AutonomyCommandsSelfTest::ownerStop, true));
            run(failures, "stop command while a build waits",
                    () -> aStopWhileABuildWaits(f -> say(f, "stop that", command("stop")), true));
            run(failures, "typed stop while a build waits",
                    () -> aStopWhileABuildWaits(f -> f.controller.getCommandExecutor().executeWithPrefix("stop"), true));
            for (boolean on : new boolean[]{true, false}) {
                for (String line : List.of("stop", "bodylang nod_head; stop", "chatclef off")) {
                    run(failures, "nobody asked for " + line + ", autonomy " + on + ", a build waits",
                            () -> aStopWhileABuildWaits(f -> aCommandNobodyAskedFor(f, on, line, AgenticCancelSelfTest::aNote), false));
                }
                run(failures, "nobody asked for stop after a revival, autonomy " + on + ", a build waits",
                        () -> aStopWhileABuildWaits(f -> aCommandNobodyAskedFor(f, on, "stop",
                                body -> ConversationManager.sendDeathRevival(body.controller, body.character, "a fall")), false));
                run(failures, "nobody asked for stop after a return, autonomy " + on + ", a build waits",
                        () -> aStopWhileABuildWaits(f -> aCommandNobodyAskedFor(f, on, "stop",
                                body -> {
                                    ConversationManager.sendReturnMessage(body.controller, body.character, "Owner");
                                    body.helloInItsOwnTurn();
                                }), false));
                run(failures, "stop by a player, autonomy " + on + ", a build waits",
                        () -> aStopWhileABuildWaits(f -> {
                            switchTo(f, on);
                            say(f, "stop that", command("stop"));
                        }, true));
            }
            run(failures, "chat off while a build waits",
                    () -> aStopWhileABuildWaits(f -> f.controller.setChatClefEnabled(false), true));
            run(failures, "stop in the first greeting, a build waits",
                    () -> aStopWhileABuildWaits(f -> {}, AgenticCancelSelfTest::aStopInTheFirstGreeting, false));
            run(failures, "unloaded while a build waits", () -> aStopWhileABuildWaits(f -> f.controller.stop(
                    com.player2.playerengine.executor.StopReason.CANCELLED_DISCONNECT), false));
            run(failures, "a fight past the deadline", AgenticCancelSelfTest::aFightPastTheDeadline);
            run(failures, "an order during a fight in her own plan", () -> aNewJobDuringAFight("gather_loose_items", true, false));
            run(failures, "a new plan over a saved one", () -> aNewPlanOverASavedOne(false));
            run(failures, "a new plan over a saved one, in a fight", () -> aNewPlanOverASavedOne(true));
            run(failures, "a gesture during a fight", AgenticCancelSelfTest::aGestureDuringAFight);
            run(failures, "a job of her own during a fight", AgenticCancelSelfTest::aJobOfHerOwnDuringAFight);
            run(failures, "a new job between two steps", AgenticCancelSelfTest::aNewJobBetweenTwoSteps);
            run(failures, "ticket cancel ends gather", AgenticCancelSelfTest::aTicketCancelEndsAPlan);
            run(failures, "another job replaces a pickup command", AgenticCancelSelfTest::anotherJobReplacesAPickupCommand);
            run(failures, "no pickaxe in a plan", () -> aMissingPickaxeIsOneLine(true));
            run(failures, "no pickaxe on command", () -> aMissingPickaxeIsOneLine(false));
            run(failures, "stop answer in four languages", AgenticCancelSelfTest::theStopAnswerIsTranslated);
        } finally {
            com.player2.playerengine.PlayerEngine.shutdownBackgroundExecutors();
        }
        if (failures.getSuppressed().length != 0) throw failures;
        System.out.println("AgenticCancelSelfTest passed");
    }

    private static void anOrderCutsOffHerOwnPlan(String kind) throws Exception {
        try (var f = running(true, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            say(f, "guard here", command("hero"), EMPTY);
            settle(f);
            require(order(f) == CompanionDefaultState.HERO, "the order holds " + log(f));
            requireOneEnd(f, kind, run, "CANCELLED", told, GUARD_ANSWER);
        }
    }

    private static void aStopEndsAPlan(String kind) throws Exception {
        try (var f = running(false, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            ownerStop(f);
            settle(f);
            requireOneEnd(f, kind, run, "CANCELLED", told, STOP_ANSWER);
            requireStopped(f);
        }
    }

    private static void anotherJobReplacesAPlan(String kind) throws Exception {
        try (var f = running(false, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            say(f, "go there instead", command("goto 500 64 500"));
            settle(f);
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "the new job runs " + log(f));
            // What the ended plan does while the new job runs: a cleanup of the controls would release the key.
            var controls = f.controller.getBaritone().getInputOverrideHandler();
            int kept = 0;
            for (int i = 0; i < 40; i++) {
                controls.setInputForceState(Input.MOVE_LEFT, true);
                f.ticks(1);
                Thread.sleep(1);
                if (controls.isInputForcedDown(Input.MOVE_LEFT)) kept++;
            }
            require(kept == 40, "the ended plan leaves the controls to the new job: " + kept + " of 40 ticks");
            requireOneEnd(f, kind, run, "REPLACED", told, CANCELLED);
        }
    }

    /** The step is installed, but its first tick has not come: a gather ends by another way then. */
    private static void anotherJobReplacesAnUnstartedStep(String kind) throws Exception {
        try (var f = planned(false, plan(kind))) {
            for (int i = 0; i < 400 && f.controller.getUserTaskChain().getCurrentTask() == null; i++) {
                f.server.drain();
                Thread.sleep(2); // a ticket is saved by another thread
            }
            Task step = f.controller.getUserTaskChain().getCurrentTask();
            require(step != null && !step.isActive(), "the step waits for its first tick: " + step);
            int told = f.owner.lines.size();
            var run = planRun(f);
            goThere(f);
            settle(f);
            require(field(f.controller.getBaritone(), "holdReason") == JOB_WAITS, "the ended plan leaves the new job's wait alone");
            requireOneEnd(f, kind, run, "CANCELLED", told, CANCELLED); // "REPLACED" is for a job that a command starts
        }
    }

    private static void aChainCancelEndsAPlan(String kind) throws Exception {
        try (var f = running(false, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            f.controller.getUserTaskChain().cancel(f.controller);
            settle(f);
            requireOneEnd(f, kind, run, "CANCELLED", told, CANCELLED);
        }
    }

    /**
     * The step says what it did. Only a plan that the ticket records as repaired adds a line, once, when it goes on.
     * A pause for a fight repairs nothing.
     */
    private static void aPlanSucceeds(boolean interrupted, boolean repaired, List<String> expected) throws Exception {
        try (var f = running(false, "gather_loose_items")) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            if (interrupted) {
                var fight = startFight(f);
                if (repaired) recordRepair(f);
                fight.on = false;
            }
            requireSuccess(f, run, told, expected);
            requireModelReads(f, NOTHING_LEFT);
        }
    }

    /** The bag is full before she has all that lies there. */
    private static void aFullBag(boolean some) throws Exception {
        try (var f = gathering()) {
            var run = planRun(f);
            ItemEntity three = drop(f, Items.DIRT, 3);
            drop(f, Items.GRAVEL, 2);
            f.ticks(3); // she sees them
            if (some) {
                pickUp(f, three);
                requireGathered(f, run, 3);
            }
            fillBag(f, Items.BEDROCK); // her armour slots stay empty
            var free = com.player2.playerengine.agentic.AgenticToolContextBuilder.class
                    .getDeclaredMethod("countFreeInventorySlots", com.player2.playerengine.PlayerEngineController.class);
            free.setAccessible(true);
            require(free.invoke(null, f.controller).equals(0), "the planner reads " + free.invoke(null, f.controller) + " free slots");
            AutonomyFixture.set(f.controller.getUserTaskChain().getCurrentTask(), "triedFreeInventory", true);
            requireTicket(f, some ? TicketState.SUCCEEDED : TicketState.FAILED);
            settle(f);
            requireModelReads(f, some ? GATHER_FELL_SHORT.formatted("picked up at least 3 item(s): 3 dirt;"
                    + " the inventory is full, so more may be lying there")
                    : "Durable task-chain result: the plan stopped at its gathering step: confirmed no pickup;"
                    + " the inventory is full, so more may be lying there. Do not claim it succeeded.");
        }
    }

    private static void fillBag(AutonomyFixture f, Item item) {
        for (int slot = 0; slot < f.body.inventory.main.size(); slot++) {
            if (f.body.inventory.getItem(slot).isEmpty()) f.body.inventory.setItem(slot, new ItemStack(item, 64));
        }
    }

    /** Dirt is all she carries, and what lies there doesn't fit. She throws no dirt to pick up dirt. */
    private static void aBagFullOfTheSame(Item lying, int room) throws Exception {
        try (var f = gathering()) {
            f.body.inventory.setItem(5, new ItemStack(Items.DIRT, 64 - room));
            fillBag(f, Items.DIRT);
            drop(f, lying, 3);
            requireTicket(f, TicketState.FAILED);
            require(f.world.drops.size() == 1 && f.body.inventory.countItem(Items.DIRT) == 36 * 64 - room, "she throws nothing");
            settle(f);
            requireModelReads(f, "Durable task-chain result: the plan stopped at its gathering step: confirmed no pickup;"
                    + " the inventory is full, so more may be lying there. Do not claim it succeeded.");
        }
    }

    /** Nothing in the bag is useless, so she keeps all of it. */
    private static void aBagWithoutJunk() throws Exception {
        try (var f = gathering()) {
            AutonomyFixture.set(f.world, "random", net.minecraft.util.RandomSource.create(0));
            f.body.inventory.setItem(3, new ItemStack(Items.EMERALD, 3));
            fillBag(f, Items.BEDROCK);
            drop(f, Items.DIRT, 3);
            AutonomyFixture.set(f.body, "onGround", true);
            f.ticks(6);
            require(f.world.drops.size() == 1 && f.body.inventory.countItem(Items.EMERALD) == 3
                    && f.controller.getSlotHandler().getCursorStack().isEmpty(), "she throws nothing");
            requireTicket(f, TicketState.FAILED);
            settle(f);
            requireModelReads(f, "Durable task-chain result: the plan stopped at its gathering step: confirmed no pickup;"
                    + " the inventory is full, so more may be lying there. Do not claim it succeeded.");
        }
    }

    /** Four more dirt fit on a stack of hers, so a full bag is no reason to stop or to throw something. */
    private static void roomOnAStack() throws Exception {
        try (var f = gathering()) {
            var run = planRun(f);
            f.body.inventory.setItem(5, new ItemStack(Items.DIRT, 60));
            fillBag(f, Items.BEDROCK);
            for (int slot = f.body.inventory.main.size(); slot < f.body.inventory.getContainerSize(); slot++) {
                f.body.inventory.setItem(slot, new ItemStack(Items.BEDROCK, 64));
            }
            ItemEntity three = drop(f, Items.DIRT, 3);
            f.ticks(10);
            require(!run.isTerminal() && f.world.drops.size() == 1 && f.body.inventory.getEmptySlot() < 0, "she goes for it");
            f.body.inventory.getItem(5).grow(3);
            f.world.drops.remove(three);
            three.discard();
            requireGathered(f, run, 3);
        }
    }

    /** Something useless goes, but not before she is there: on the way she would pick it up again. */
    private static void sheMakesRoom(Item holds) throws Exception {
        try (var f = gathering()) {
            var run = planRun(f);
            AutonomyFixture.set(f.world, "random", net.minecraft.util.RandomSource.create(0));
            f.body.inventory.setItem(3, new ItemStack(Items.EMERALD, 3));
            f.body.inventory.setItem(7, new ItemStack(Items.COBBLESTONE, 64));
            f.body.inventory.setItem(9, new ItemStack(Items.COBBLESTONE, 40));
            f.body.inventory.setItem(11, new ItemStack(Items.GRAVEL, 5)); // useless, too, but on her list
            fillBag(f, Items.BEDROCK);
            ItemEntity three = drop(f, Items.DIRT, 3);
            f.controller.getBaritoneSettings().allowPlace.set(false); // no bridge of cobblestone: the test moves her
            moveTo(f, 8, 64, 0);
            f.ticks(20);
            require(!run.isTerminal() && f.world.drops.size() == 1 && f.body.inventory.getEmptySlot() < 0,
                    "she keeps all of it on the way");
            f.controller.getSlotHandler().setCursorStack(new ItemStack(holds, 3));
            moveTo(f, 1, 64, 0);
            f.ticks(5); // also in the middle of a jump
            var thrown = f.world.drops.stream().map(entity -> ((ItemEntity) entity).getItem()).filter(stack -> !stack.is(Items.DIRT)).toList();
            require(thrown.stream().allMatch(stack -> stack.is(Items.COBBLESTONE)) && thrown.size() == (holds == Items.AIR ? 1 : 2)
                    && thrown.get(0).getCount() == 40 && f.body.inventory.countItem(Items.EMERALD) == (holds == Items.AIR ? 3 : 6)
                    && f.body.inventory.getEmptySlot() >= 0
                    && f.controller.getSlotHandler().getCursorStack().isEmpty(), "only cobblestone goes, the small pile first: " + thrown);
            pickUp(f, three);
            requireGathered(f, run, 3);
        }
    }

    private static Fight startFight(AutonomyFixture f) throws Exception {
        var fight = new Fight(f);
        for (int i = 0; i < 400 && ticket(f).state() != TicketState.INTERRUPTION_ACTIVE; i++) {
            f.ticks(1);
            Thread.sleep(2); // another thread saves the ticket
        }
        require(ticket(f).state() == TicketState.INTERRUPTION_ACTIVE, "the fight interrupts " + ticket(f));
        return fight;
    }

    private static void requireSuccess(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int told,
            List<String> expected) throws Exception {
        List<String> lines = linesOfSuccess(f, run, told);
        require(lines.equals(expected), "the player reads " + lines + " instead of " + expected);
    }

    private static List<String> linesOfSuccess(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int told)
            throws Exception {
        for (int i = 0; i < 4_000 && !run.isTerminal(); i++) {
            f.ticks(1);
            Thread.sleep(2);
        }
        requireTicket(f, TicketState.SUCCEEDED);
        settle(f);
        return readable(f, told);
    }

    /**
     * After a pause the step goes on with a new task. The player hears of everything the step has picked up, and the
     * ticket credits it: three dirt first, then two of {@code more} after each fight. Null: nothing is left then.
     */
    private static void aPausedGatherCountsTheWholeStep(int fights, Item more) throws Exception {
        try (var f = gathering()) {
            var run = planRun(f);
            ItemEntity three = drop(f, Items.DIRT, 3);
            List<ItemEntity> later = new ArrayList<>();
            for (int i = 0; i < fights; i++) later.add(drop(f, more == null ? Items.DIRT : more, 2));
            f.ticks(3); // she sees them
            pickUp(f, three);
            requireGathered(f, run, 3);
            int all = 3;
            int told = 0;
            for (ItemEntity two : later) {
                pauseForAFight(f, more == null ? two : null);
                requireGathered(f, run, all);
                told = f.owner.lines.size();
                if (more == null) continue;
                pickUp(f, two);
                all += 2;
                requireGathered(f, run, all);
            }
            requireSuccess(f, run, told, List.of(gathered(all, "all_done")));
            requireModelReads(f, GATHERING_DONE.formatted("picked up at least " + all + " item(s): " + (more == null || more == Items.DIRT
                    ? all + " dirt" : "3 dirt, " + (all - 3) + " gravel")));
            requireClosed(f, "DONE", more == null || more == Items.DIRT ? Map.of("minecraft:dirt", (long) all)
                    : Map.of("minecraft:dirt", 3L, "minecraft:gravel", all - 3L));
            requireFree(f);
        }
    }

    /** The second attempt has picked something up, and the player stops her before it ends. */
    private static void aStopAfterThePausedGatherPicksUpMore() throws Exception {
        try (var f = gathering()) {
            var run = planRun(f);
            ItemEntity three = drop(f, Items.DIRT, 3);
            ItemEntity two = drop(f, Items.DIRT, 2);
            f.ticks(3);
            pickUp(f, three);
            requireGathered(f, run, 3);
            pauseForAFight(f, null);
            f.ticks(3);
            pickUp(f, two);
            requireGathered(f, run, 5);
            int told = f.owner.lines.size();
            ownerStop(f);
            settle(f);
            requireOneEnd(f, "gather_loose_items", run, "CANCELLED", told, STOP_ANSWER);
            requireClosed(f, "CANCELLED", null);
            requireFree(f);
        }
    }

    /**
     * One block before each fight and one after the last; the player hears of all of them, and the ticket credits each
     * once. {@code overADrop}: the fight comes when a block is broken and its drop still lies there.
     */
    private static void aPausedMineCountsTheWholeStep(int fights, boolean overADrop) throws Exception {
        int all = fights + 1;
        try (var f = mining(all)) {
            var run = planRun(f);
            int told = 0;
            for (int mined = 1; mined <= all; mined++) {
                told = f.owner.lines.size();
                ItemEntity ore = breakOre(f, new BlockPos(1, 64, mined));
                if (overADrop && mined < all) pauseForAFight(f, null);
                takeOre(f, ore);
                requireMined(f, run, mined);
                if (!overADrop && mined < all) pauseForAFight(f, null);
            }
            requireMineSuccess(f, run, told, "success[" + all + ",", all);
        }
    }

    /** She has all of them and only waits half a second before she says so. */
    private static void aFightAfterTheLastBlock() throws Exception {
        try (var f = mining(1)) {
            var run = planRun(f);
            takeOre(f, breakOre(f, new BlockPos(1, 64, 1)));
            int told = f.owner.lines.size();
            pauseForAFight(f, null);
            requireMineSuccess(f, run, told, "success[1,", 1);
        }
    }

    private static void twoBlocksBeforeAFightAndTwoAfterIt() throws Exception {
        try (var f = mining(4)) {
            var run = planRun(f);
            int told = 0;
            for (int mined = 1; mined <= 4; mined++) {
                if (mined == 3) pauseForAFight(f, null);
                told = f.owner.lines.size();
                takeOre(f, breakOre(f, new BlockPos(1, 64, mined)));
                requireMined(f, run, mined);
            }
            requireMineSuccess(f, run, told, "success[4,", 4); // and she looks for no fifth one
        }
    }

    /** One of three, then there is no other one. What she mined before the fight counts, so this is no failure. */
    private static void noBlockIsLeft(boolean fight) throws Exception {
        try (var f = mining(3)) {
            var run = planRun(f);
            int told = oneOfThree(f, fight);
            setPhase((MineBlockTask) f.controller.getUserTaskChain().getCurrentTask(), "FINDING_BLOCK"); // she has a pickaxe
            requirePartOfTheMine(f, run, told, "partial_range_exhausted[1,", 1, 1,
                    "mined 1 of 3 matching block(s); no more of them within range, move on to mine more");
        }
    }

    /** Nobody named a number, so one block is a full result and no reason to mine more. */
    private static void allThereWas(boolean fight) throws Exception {
        try (var f = running(planned(false, plan("mine_block").replace("\"args\":{}",
                "\"args\":{\"blockId\":\"minecraft:iron_ore\"}")))) {
            f.placeChest(new BlockPos(500, 64, 500));
            var run = planRun(f);
            int told = oneOfThree(f, fight);
            setPhase((MineBlockTask) f.controller.getUserTaskChain().getCurrentTask(), "FINDING_BLOCK");
            List<String> lines = linesOfSuccess(f, run, told);
            require(lines.size() == 1 && lines.get(0).startsWith("message.playerengine.mine.partial_range_exhausted[1,"),
                    "the player reads " + lines);
            requireMined(f, run, 1);
            requireModelReads(f, "Durable task-chain result: the plan ran to its end: mined 1 matching block(s);"
                    + " no more of them within range. Do not claim more than that.");
            require(run.getMineDegradation() == AgenticRunRegistry.DegradationLevel.CLEAN, "a full result");
        }
    }

    /** She has all of them, and the time for the job ends in the half second before she says so. */
    private static void allDoneAsTheTimeEnds(boolean fight) throws Exception {
        try (var f = mining(2)) {
            var run = planRun(f);
            takeOre(f, breakOre(f, new BlockPos(1, 64, 1)));
            if (fight) pauseForAFight(f, null);
            takeOre(f, breakOre(f, new BlockPos(1, 64, 2)));
            int told = f.owner.lines.size();
            AutonomyFixture.set(f.controller.getUserTaskChain().getCurrentTask(), "startMs", 1L);
            requireMineSuccess(f, run, told, "success[2,", 2);
        }
    }

    /**
     * The fight led her away from a drop. The plan waits for its chunk and doesn't guess what became of the drop.
     * {@code lostOne}: such a step is saved with two more numbers.
     */
    private static void aDropInAnUnloadedChunk(boolean lostOne) throws Exception {
        try (var f = mining(2)) {
            var run = planRun(f);
            if (lostOne) {
                ItemEntity lost = breakOre(f, new BlockPos(1, 64, 1));
                f.world.drops.remove(lost);
                f.ticks(1);
                AutonomyFixture.set(f.controller.getUserTaskChain().getCurrentTask(), "pickupStartMs", 1L);
                f.ticks(1);
            }
            ItemEntity ore = breakOre(f, new BlockPos(1, 64, 2));
            var fight = startFight(f);
            Object chunks = field(f.world, "chunks");
            Object chunk = field(chunks, "loaded");
            AutonomyFixture.set(chunks, "loaded", null);
            fight.on = false;
            var store = (ChainTicketStore) field(TaskChainRecoveryRuntimeManager.forServer(f.server), "store");
            List<String> waits = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                f.ticks(1);
                Thread.sleep(2);
                String reason = store.get(ticket(f).operationId()).orElseThrow().recovery().statusReasonToken();
                if (ticket(f).state() == TicketState.WAITING_CONTEXT && !waits.contains(reason)) waits.add(reason);
                require(f.controller.getUserTaskChain().getCurrentTask() == null, "the plan waits for the chunk: " + ticket(f));
            }
            require(waits.equals(List.of("cash_in_mine_chunk_unloaded")), "why the plan waits: " + waits);
            AutonomyFixture.set(chunks, "loaded", chunk);
            for (int i = 0; i < 400 && !f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            int told = f.owner.lines.size();
            takeOre(f, ore);
            if (!lostOne) breakAndTake(f, new BlockPos(1, 64, 1));
            if (lostOne) {
                requirePartOfTheMine(f, run, told, "partial_drops_lost[2,", 2, 1,
                        "mined 2 of 2 matching block(s); 1 drop(s) could not be reached and are lost");
            } else {
                requireMineSuccess(f, run, told, "success[2,", 2);
            }
        }
    }

    private static void breakAndTake(AutonomyFixture f, BlockPos pos) throws Exception {
        takeOre(f, breakOre(f, pos));
    }

    /** Her pickaxe is gone after the fight and she finds no other one. The plan fails, and the model hears of the first block. */
    private static void noPickaxeAfterAFight() throws Exception {
        try (var f = mining(2)) {
            int told = oneOfThree(f, true);
            Task climb = null;
            for (int i = 0; i < 400 && climb == null; i++) {
                if (field(f.controller.getUserTaskChain().getCurrentTask(), "acquireChild") instanceof ToolAcquisitionTask tool) {
                    climb = (Task) field(tool, "climbChild");
                }
                if (climb == null) f.ticks(1);
                Thread.sleep(2);
            }
            require(climb != null, "she tries to make the pickaxe " + readable(f, 0));
            climb.stop();
            requireTicket(f, TicketState.FAILED);
            settle(f);
            requireModelReads(f, "Durable task-chain result: the plan stopped at its mining step. mining failed: could not get"
                    + " a diamond pickaxe or better; 1 matching block(s) were mined before that. Do not claim it succeeded.");
            require(readable(f, told).stream().filter(line -> line.startsWith("message.playerengine.mine.failed")).count() == 1,
                    "one line, the job's: " + readable(f, told));
        }
    }

    /** One of three, then she can't work out a way to the others. */
    private static void noWayToTheRest(boolean fight) throws Exception {
        try (var f = mining(3)) {
            var run = planRun(f);
            int told = oneOfThree(f, fight);
            var mine = (MineBlockTask) f.controller.getUserTaskChain().getCurrentTask();
            AutonomyFixture.set(mine, "skippedUnknown", 4);
            AutonomyFixture.set(mine, "lastGivenUp", com.player2.playerengine.tasks.agentic.MineSkipReport.REASON);
            setPhase(mine, "FINDING_BLOCK");
            requirePartOfTheMine(f, run, told, "partial_blocks_skipped", 1, 1, "mined 1 of 3 matching block(s); couldn't"
                    + " work out a way to 4 matching block(s) in range in time; skipped about 5 min, try another block or place");
        }
    }

    private static int oneOfThree(AutonomyFixture f, boolean fight) throws Exception {
        takeOre(f, breakOre(f, new BlockPos(1, 64, 1)));
        int told = f.owner.lines.size();
        if (fight) pauseForAFight(f, null);
        return told;
    }

    /** She breaks two, but gets only the second drop. */
    private static void aDropIsLost(boolean fight) throws Exception {
        try (var f = mining(2)) {
            var run = planRun(f);
            ItemEntity ore = breakOre(f, new BlockPos(1, 64, 1));
            requireGoesForTheDrop(f);
            f.world.drops.remove(ore);
            f.ticks(1);
            AutonomyFixture.set(f.controller.getUserTaskChain().getCurrentTask(), "pickupStartMs", 1L); // she tried for long
            f.ticks(1);
            require(run.getMineProgress().contains("lostDrops=1 "), "the drop is lost: " + run.getMineProgress());
            if (fight) pauseForAFight(f, null);
            int told = f.owner.lines.size();
            takeOre(f, breakOre(f, new BlockPos(1, 64, 2)));
            requirePartOfTheMine(f, run, told, "partial_drops_lost[2,", 2, 1,
                    "mined 2 of 2 matching block(s); 1 drop(s) could not be reached and are lost");
        }
    }

    /** The last of two is broken and she goes for its drop. Then a fight comes, and somebody else takes the drop. */
    private static void theDropIsTakenInAFight() throws Exception {
        try (var f = mining(2)) {
            var run = planRun(f);
            breakAndTake(f, new BlockPos(1, 64, 1));
            pauseForAFight(f, breakOre(f, new BlockPos(1, 64, 2)));
            for (int i = 0; i < 400 && !run.getMineProgress().contains("lostDrops=1 "); i++) {
                f.ticks(1);
                Thread.sleep(2); // she waits half a second for the drop
            }
            int told = f.owner.lines.size();
            requirePartOfTheMine(f, run, told, "partial_drops_lost[2,", 2, 1,
                    "mined 2 of 2 matching block(s); 1 drop(s) could not be reached and are lost");
        }
    }

    /** The same, but she walks over the drop herself as she fights. */
    private static void sheTakesTheDropInAFight() throws Exception {
        try (var f = mining(2)) {
            var run = planRun(f);
            breakAndTake(f, new BlockPos(1, 64, 1));
            ItemEntity ore = breakOre(f, new BlockPos(1, 64, 2));
            int told = f.owner.lines.size();
            var fight = startFight(f);
            pickUp(f, ore);
            fight.on = false;
            requireMineSuccess(f, run, told, "success[2,", 2);
        }
    }

    /** The fight ends 30 blocks away from the drop. She goes back for it. */
    private static void aFightFarFromTheDrop() throws Exception {
        try (var f = mining(1)) {
            var run = planRun(f);
            ItemEntity ore = breakOre(f, new BlockPos(1, 64, 1));
            AutonomyFixture.set(f.body, "position", new net.minecraft.world.phys.Vec3(30, 64, 0));
            pauseForAFight(f, null);
            int told = f.owner.lines.size();
            takeOre(f, ore);
            requireMineSuccess(f, run, told, "success[1,", 1);
        }
    }

    /** The block has just been broken when the fight comes. */
    private static void aFightBeforeSheSeesTheDrop() throws Exception {
        try (var f = mining(1)) {
            var run = planRun(f);
            ItemEntity ore = justBroken(f, new BlockPos(1, 64, 1));
            pauseForAFight(f, null);
            int told = f.owner.lines.size();
            takeOre(f, ore);
            requireMineSuccess(f, run, told, "success[1,", 1);
        }
    }

    /** The plan goes on after a mine that fell short, and the model still hears of the mine. */
    private static void aShortMineBeforeAnotherStep() throws Exception {
        try (var f = running(planned(false, mine(3, "mine_block", "gather_loose_items")))) {
            f.placeChest(new BlockPos(500, 64, 500));
            var run = planRun(f);
            int told = oneOfThree(f, false);
            setPhase((MineBlockTask) f.controller.getUserTaskChain().getCurrentTask(), "FINDING_BLOCK");
            List<String> lines = linesOfSuccess(f, run, told);
            require(lines.size() == 2 && lines.get(1).equals(GATHERED), "both steps say what they did: " + lines);
            requireModelReads(f, FELL_SHORT.formatted(
                    "mined 1 of 3 matching block(s); no more of them within range, move on to mine more"));
        }
    }

    /** She has all the ore. The sweep after it finds nothing, and that makes the plan no smaller. */
    private static void aCleanMineBeforeAnEmptySweep() throws Exception {
        try (var f = running(planned(false, mine(1, "mine_block", "gather_loose_items")))) {
            f.placeChest(new BlockPos(500, 64, 500));
            var run = planRun(f);
            int told = f.owner.lines.size();
            breakAndTake(f, new BlockPos(1, 64, 1));
            List<String> lines = linesOfSuccess(f, run, told);
            require(lines.size() == 2 && lines.get(1).equals(GATHERED), "both steps say what they did: " + lines);
            requireModelReads(f, NOTHING_LEFT);
        }
    }

    private static AutonomyFixture mining(int blocks) throws Exception {
        var f = running(planned(false, mine(blocks, "mine_block")));
        f.placeChest(new BlockPos(500, 64, 500)); // for its loaded chunk: she has to see that a block is gone
        return f;
    }

    private static String mine(int blocks, String... kinds) {
        return plan(kinds).replace("\"args\":{}", "\"args\":{\"blockId\":\"minecraft:iron_ore\",\"maxBlocks\":" + blocks + "}");
    }

    /** This world has nothing to dig: the block at {@code pos} counts as just broken, and she goes for its drop. */
    private static ItemEntity breakOre(AutonomyFixture f, BlockPos pos) throws Exception {
        ItemEntity ore = justBroken(f, pos);
        requireGoesForTheDrop(f);
        return ore;
    }

    private static ItemEntity justBroken(AutonomyFixture f, BlockPos pos) throws Exception {
        var mine = (MineBlockTask) f.controller.getUserTaskChain().getCurrentTask();
        AutonomyFixture.set(mine, "activePos", pos);
        AutonomyFixture.set(mine, "activeBlockId", "minecraft:iron_ore");
        setPhase(mine, "COLLECTING");
        var broken = MineBlockTask.class.getDeclaredMethod("countBrokenBlock");
        broken.setAccessible(true);
        broken.invoke(mine);
        return drop(f, Items.IRON_ORE, 1);
    }

    private static void takeOre(AutonomyFixture f, ItemEntity ore) throws Exception {
        requireGoesForTheDrop(f);
        pickUp(f, ore);
        f.ticks(1);
    }

    private static void requireGoesForTheDrop(AutonomyFixture f) throws Exception {
        for (int i = 0; i < 20 && field(f.controller.getUserTaskChain().getCurrentTask(), "pickupChild") == null; i++) {
            f.ticks(1);
        }
        require(field(f.controller.getUserTaskChain().getCurrentTask(), "pickupChild") != null, "she goes for the drop");
    }

    private static void setPhase(Task task, String name) throws Exception {
        for (Object phase : field(task, "phase").getClass().getEnumConstants()) {
            if (phase.toString().equals(name)) AutonomyFixture.set(task, "phase", phase);
        }
    }

    private static void requireMined(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int all) {
        require(run.getMineProgress().contains("mined=" + all + " "), all + " are hers: " + run.getMineProgress());
    }

    private static void requireMineSuccess(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int told,
            String line, int all) throws Exception {
        List<String> lines = linesOfSuccess(f, run, told);
        require(lines.size() == 1 && lines.get(0).startsWith("message.playerengine.mine." + line),
                "the player reads " + lines + " instead of " + line);
        requireMined(f, run, all);
        requireModelReads(f, "Durable task-chain result: the requested operation completed successfully.");
        requireClosed(f, "DONE", Map.of("minecraft:iron_ore", (long) all));
        requireFree(f);
    }

    private static void requirePartOfTheMine(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int told,
            String line, int mined, int credited, String model) throws Exception {
        List<String> lines = linesOfSuccess(f, run, told);
        require(lines.size() == 1 && lines.get(0).startsWith("message.playerengine.mine." + line),
                "the player reads " + lines + " instead of " + line);
        requireMined(f, run, mined);
        requireModelReads(f, FELL_SHORT.formatted(model));
        requireClosed(f, "DONE", Map.of("minecraft:iron_ore", (long) credited));
        requireFree(f);
    }

    /** What the model's history has about the one plan of this world. */
    private static void requireModelReads(AutonomyFixture f, String expected) throws Exception {
        var history = (ConversationHistory) field(f.controller.getAIPersistantData(), "conversationHistory");
        List<String> read = new ArrayList<>();
        for (var message : history.getListJSON()) {
            String text = message.get("content").getAsString();
            if (text.startsWith("Durable task-chain result")) read.add(text);
        }
        require(read.equals(List.of(expected)), "the model reads " + read + " instead of " + expected);
    }

    private static AutonomyFixture gathering() throws Exception {
        return running(planned(false, plan("gather_loose_items").replace("minecraft:dirt", "minecraft:dirt,minecraft:gravel")));
    }

    private static void requireGathered(AutonomyFixture f, AgenticRunRegistry.AgenticRunState run, int all) {
        f.ticks(1);
        require(run.getGatherProgress().contains("gathered=" + all + " "), all + " are hers: " + run.getGatherProgress());
    }

    /** Until a new task goes on with the step. {@code burnt}: is gone when the fight is over. */
    private static void pauseForAFight(AutonomyFixture f, ItemEntity burnt) throws Exception {
        Task first = f.controller.getUserTaskChain().getCurrentTask();
        var fight = startFight(f);
        if (burnt != null) f.world.drops.remove(burnt);
        fight.on = false;
        for (int i = 0; i < 400 && !(first.getClass().isInstance(f.controller.getUserTaskChain().getCurrentTask())
                && f.controller.getUserTaskChain().hasActiveForegroundTask()); i++) {
            f.ticks(1);
            Thread.sleep(2);
        }
        Task next = f.controller.getUserTaskChain().getCurrentTask();
        require(first.getClass().isInstance(next) && next != first, "a new task goes on " + ticket(f));
        f.ticks(2);
    }

    /** The ticket has its end once: everything credited, no claim open, and nothing of it still running. */
    private static void requireClosed(AutonomyFixture f, String end, Map<String, Long> credited) throws Exception {
        var manager = TaskChainRecoveryRuntimeManager.forServer(f.server);
        ChainTicket saved = ((ChainTicketStore) field(manager, "store")).get(ticket(f).operationId()).orElseThrow();
        Map<String, Long> units = new TreeMap<>();
        for (ResourceReceipt receipt : saved.checkpoint().receiptLedger()) {
            if (receipt.payload() instanceof ResourceReceipt.ResourceDelta delta) {
                units.merge(delta.resource().resourceId(), delta.units(), Long::sum);
            }
        }
        require(credited == null || units.equals(credited), "credited " + units + " instead of " + credited);
        require(saved.claims().desiredClaims().stream().allMatch(claim -> claim.lifecycle()
                == DesiredClaim.DurableLifecycle.RELEASED), "no claim is open " + saved.claims().desiredClaims());
        require(((ChainResumeWorldRuntime) field(manager, "runtime")).runtimes().get(saved.operationId()).isEmpty(),
                "nothing of it still runs");
        require(!TaskChainRecoveryRuntimeManager.hasSavedPlan(f.controller), "the plan has let go of her");
        List<String> ends = log(f).stream().filter(line -> line.startsWith("agentic")).toList();
        require(ends.size() == 1 && ends.get(0).startsWith("agentic do it " + end), "one end, " + end + ": " + ends);
    }

    /** A stop has nothing left to stop, and the next saved plan runs to its end. */
    private static void requireFree(AutonomyFixture f) throws Exception {
        int told = f.owner.lines.size();
        ownerStop(f);
        settle(f);
        require(readable(f, told).equals(STOP_ANSWER), "the stop is answered: " + readable(f, told));
        ENDED.add(ticket(f).operationId());
        ((java.util.Queue<?>) field(f.transport, "replies")).clear(); // what settle left over
        release(f, plan(f, false, plan("gather_loose_items")));
        for (int i = 0; i < 400 && tickets(f).isEmpty(); i++) {
            f.ticks(1);
            Thread.sleep(2);
        }
        told = f.owner.lines.size();
        // The same line twice is told once. No texts are loaded here, so another number in it would not show.
        var last = f.controller.getClass().getDeclaredField("lastAgenticReportMessage");
        last.setAccessible(true);
        last.set(f.controller, "");
        requireSuccess(f, planRun(f), told, List.of(GATHERED));
    }

    /** Lies at her feet. */
    private static ItemEntity drop(AutonomyFixture f, Item item, int count) {
        var drop = new ItemEntity(f.world, 0, 64, 0, new ItemStack(item, count), 0, 0, 0) {
            @Override public boolean onGround() { return true; }
        };
        if (f.world.drops == null) f.world.drops = new ArrayList<>();
        f.world.drops.add(drop);
        return drop;
    }

    /** What the game does when she walks over it. */
    private static void pickUp(AutonomyFixture f, ItemEntity drop) {
        int slot = 0;
        while (!f.body.inventory.getItem(slot).isEmpty()) slot++;
        f.body.inventory.setItem(slot, drop.getItem().copy());
        f.world.drops.remove(drop);
        drop.discard();
    }

    /** Puts into the ticket what a finished repair leaves there. This empty world has nothing to repair with. */
    private static void recordRepair(AutonomyFixture f) throws Exception {
        saveRecovery(f, current -> new ChainTicket.RecoveryGroup(new RecoveryOverlay(UUID.randomUUID(),
                current.operationId(), current.identity().executionId(), current.identity().semanticPlanHash(), 0, 0, 0L,
                new RecoverySupplyPlan(UUID.randomUUID(), List.of(), List.of(), List.of(), List.of(), List.of(),
                        List.of()),
                List.of(), List.of(), List.of(), 0, RecoveryOverlay.Phase.WAITING_CONTEXT),
                current.recovery().retryBudget().beginRound(System.currentTimeMillis()).budget(), 0L,
                "recovery_action_complete"));
    }

    private static void saveRecovery(AutonomyFixture f, Function<ChainTicket, ChainTicket.RecoveryGroup> recovery)
            throws Exception {
        var store = (ChainTicketStore) field(TaskChainRecoveryRuntimeManager.forServer(f.server), "store");
        ChainTicket ticket = store.get(ticket(f).operationId()).orElseThrow();
        var saved = store.compareAndSetAsync(ticket.operationId(), ChainTicketStore.ExpectedVersion.of(ticket),
                (current, nonce) -> current.journalRevision(current.checkpoint(), current.claims(),
                        recovery.apply(current), nonce),
                new OperationMutationGate(ticket.operationId())).toCompletableFuture();
        for (int i = 0; i < 2_000 && !saved.isDone(); i++) {
            f.server.drain(); // the write ends on this thread
            Thread.sleep(2);
        }
        require(saved.isDone() && saved.join().committed(), "the change is on record " + saved);
    }

    /** Takes the body while it is on, as the real safety chains do: always active, and only the priority changes. */
    private static final class Fight extends TaskChain {
        private boolean on = true;

        private Fight(AutonomyFixture f) {
            super(f.controller.getTaskRunner());
        }

        @Override protected void onStop() {}
        @Override public void onInterrupt(TaskChain other) {}
        @Override protected void onTick() {}
        @Override public float getPriority() { return on ? 55 : 0; }
        @Override public boolean isActive() { return true; }
        @Override public String getName() { return "fight"; }
    }

    /**
     * Somebody gives her another job while she fights. The plan ends as cancelled and never comes back over that job.
     * {@code done}: she is there already, so the job has ended when the fight is over.
     */
    private static void aNewJobDuringAFight(String kind, boolean own, boolean done) throws Exception {
        try (var f = saved(own, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            var fight = startFight(f);
            f.controller.getBaritone().holdWhile(JOB_WAITS);
            say(f, "go there instead", command(done ? "goto 0 64 0" : "goto 500 64 500"));
            for (int i = 0; i < 400 && !run.isTerminal(); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            require(run.isTerminal(), "the plan ends at once, not after the fight: " + ticket(f));
            requireLeftToTheNewJob(f, fight, done);
            requireOneEnd(f, kind, run, "REPLACED", told, CANCELLED);
        }
    }

    /** The fight is over, but in the same tick she begins to eat: still the same pause. */
    private static void aMealRightAfterAFight(boolean mine) throws Exception {
        try (var f = mine ? mining(1) : running(false, "gather_loose_items")) {
            var run = planRun(f);
            ItemEntity ore = mine ? breakOre(f, new BlockPos(1, 64, 1)) : null;
            var fight = startFight(f);
            var meal = new Fight(f);
            fight.on = false;
            for (int i = 0; i < 40; i++) {
                f.ticks(1);
                Thread.sleep(2);
                require(ticket(f).state() == TicketState.INTERRUPTION_ACTIVE
                        && f.controller.getUserTaskChain().getCurrentTask() == null, "the plan waits for the meal: " + ticket(f));
            }
            int told = f.owner.lines.size();
            meal.on = false;
            if (mine) {
                for (int i = 0; i < 400 && !f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) {
                    f.ticks(1);
                    Thread.sleep(2);
                }
                takeOre(f, ore);
                requireMineSuccess(f, run, told, "success[1,", 1);
            } else {
                requireSuccess(f, run, told, List.of(GATHERED));
                requireClosed(f, "DONE", null);
            }
        }
    }

    /** As with a change of gear: it is over before the pause is on record. */
    private static void aFightOfOneTick() throws Exception {
        try (var f = running(false, "gather_loose_items")) {
            var run = planRun(f);
            int told = f.owner.lines.size();
            var fight = new Fight(f);
            f.ticks(1);
            fight.on = false;
            f.ticks(1);
            require(ticket(f).state() != TicketState.INTERRUPTION_ACTIVE, "the pause is not on record yet");
            requireSuccess(f, run, told, List.of(GATHERED));
        }
    }

    /** She mines coal for the furnace when something attacks her. After the fight she goes on with that. */
    private static void aFightWhileSheGathersFuel() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            switchTo(f, false);
            f.body.inventory.setItem(0, new ItemStack(Items.STONE_PICKAXE));
            var fuel = new FuelGatherTask(new FuelGatherParams(Items.COAL, 1, 32.0, 60.0, 1, 1), null, null);
            f.controller.getUserTaskChain().runTask(f.controller, fuel, () -> {});
            Object first = null;
            for (int fights = 0; fights < 3; fights++) {
                for (int i = 0; i < 40 && !fuel.stopped() && (field(fuel, "climbChild") == null
                        || field(fuel, "climbChild") == first); i++) f.ticks(1);
                Object mining = field(fuel, "climbChild");
                require(!fuel.stopped() && mining != null && mining != first,
                        "she mines coal after " + fights + " fight(s): " + fuel + " " + readable(f, 0));
                first = mining;
                var fight = new Fight(f);
                f.ticks(5);
                fight.on = false;
            }
        }
    }

    /** Fights that never let her get any fuel end the search some time. {@code progress}: one coal in between. */
    private static void fightsWithoutEnd(boolean progress) throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            switchTo(f, false);
            f.body.inventory.setItem(0, new ItemStack(Items.STONE_PICKAXE));
            var fuel = new FuelGatherTask(new FuelGatherParams(Items.COAL, 2, 32.0, 60.0, 1, 1), null, null);
            f.controller.getUserTaskChain().runTask(f.controller, fuel, () -> {});
            int fights = 0;
            for (; fights < 60 && !fuel.stopped(); fights++) {
                if (progress && fights == 15) f.body.inventory.setItem(1, new ItemStack(Items.COAL));
                f.ticks(8);
                var fight = new Fight(f);
                f.ticks(2);
                fight.on = false;
                f.ticks(1);
            }
            require(fights > (progress ? 30 : 5) && fights < (progress ? 45 : 30), "she gives up after " + fights + " fights");
        }
    }

    /** Sixteen need two coal and she has one. {@code chest}: there are five in a chest, and one of them is enough. */
    private static void halfOfTheFuel(boolean chest) throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            switchTo(f, false);
            f.teachSmelting(Items.RAW_IRON, Items.IRON_INGOT);
            if (chest) {
                BlockPos pos = new BlockPos(12, 64, 0);
                f.placeChest(pos);
                f.world.chest.setItem(0, new ItemStack(Items.COAL, 5));
                require(f.controller.getItemStorage().containers.WritableCache(f.controller, pos).isPresent(), "she knows the chest");
            }
            f.body.inventory.setItem(0, new ItemStack(Items.STONE_PICKAXE));
            f.body.inventory.setItem(1, new ItemStack(Items.RAW_IRON, 16));
            f.body.inventory.setItem(2, new ItemStack(Items.COAL));
            f.ticks(1); // she counts what she has
            Task smelt = new com.player2.playerengine.agentic.steps.SmeltStepFactory().createTask(
                    new AgenticStepSpec("s0", "smelt_items", Map.of("item", "minecraft:raw_iron", "count", "16"), "none"),
                    new AgenticExecutionContext(f.controller, new AgenticRunRegistry.AgenticRunState("run", "smelt", "test")))
                    .orElseThrow();
            f.controller.getUserTaskChain().runTask(f.controller, smelt, () -> {});
            Object work = null;
            for (int i = 0; i < 40 && work == null; i++) {
                f.ticks(1);
                Object fuel = field(smelt, "fuelGatherChild");
                if (fuel != null) work = field(fuel, chest ? "withdrawChild" : "climbChild");
            }
            require(work != null, "she gets one more, and doesn't smelt " + field(smelt, "clampedSmeltCount"));
            require(!chest || ((com.player2.playerengine.containeraccess.StorageItemArgs.ItemQuery) ((List<?>)
                    field(work, "entries")).get(0)).countOrAll() == 1, "one from the chest");
            if (chest) return; // it is too far away to see the rest here
            f.body.inventory.setItem(3, new ItemStack(Items.COAL));
            for (int i = 0; i < 40 && field(smelt, "clampedSmeltCount").equals(-1); i++) f.ticks(1);
            require(field(smelt, "clampedSmeltCount").equals(16), "she smelts " + field(smelt, "clampedSmeltCount"));
        }
    }

    /**
     * She comes for four ingots, and this lies in the furnace. {@code hers}: what she takes. {@code waits}: more of her
     * ore is in it again, so her ingots can still come.
     */
    private static void whatLiesInTheFurnace(Item raw, Item cooked, int count, int hers, boolean waits) throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            f.placeChest(new BlockPos(500, 64, 500)); // for its loaded chunk
            BlockPos pos = new BlockPos(1, 64, 0);
            f.world.furnace = new net.minecraft.world.level.block.entity.FurnaceBlockEntity(pos,
                    net.minecraft.world.level.block.Blocks.FURNACE.defaultBlockState());
            ItemStack output = new ItemStack(cooked, count);
            AutonomyFixture.set(f.world.furnace, "items", net.minecraft.core.NonNullList.of(ItemStack.EMPTY,
                    new ItemStack(raw, 3), ItemStack.EMPTY, output));
            var smelt = new com.player2.playerengine.tasks.cooking.SmeltDeferredTask(
                    new com.player2.playerengine.tasks.cooking.SmeltDeferredParams.Builder(Items.RAW_IRON, 4).build());
            AutonomyFixture.set(smelt, "controller", f.controller);
            AutonomyFixture.set(smelt, "furnaceDimensionId", "minecraft:overworld");
            AutonomyFixture.set(smelt, "furnacePos", pos);
            AutonomyFixture.set(smelt, "process", new com.player2.playerengine.tasks.cooking.DeferredCookProcess(
                    "minecraft:overworld", pos,
                    com.player2.playerengine.tasks.cooking.resolver.CookingRecipeAccess.CookKind.SMELTING,
                    Items.RAW_IRON, 4, Items.IRON_INGOT, 4, 200, Items.COAL, 1, 0L, 100, 600, f.controller));
            setPhase(smelt, "COLLECT");
            var collect = smelt.getClass().getDeclaredMethod("tickCollect");
            collect.setAccessible(true);
            require(collect.invoke(smelt) == null, "she is there");
            require(output.getCount() == count - hers && f.body.inventory.countItem(cooked) == hers,
                    "she takes " + f.body.inventory.countItem(cooked) + " " + cooked);
            require(smelt.isFinished() != waits && (waits || smelt.outcome().collected() == hers), "outcome " + smelt.outcome());
            require(!waits || field(smelt, "phase").toString().equals("WAIT_FOR_COOK"), "she waits: " + field(smelt, "phase"));
        }
    }

    /** For a moment nothing attacks her, then the next one comes: still the same pause. */
    private static void aLullInAFight(int quiet) throws Exception {
        try (var f = running(false, "gather_loose_items")) {
            var run = planRun(f);
            var fight = startFight(f);
            for (int i = 0; i < 60; i++) {
                fight.on = i % 20 >= quiet;
                f.ticks(1);
                Thread.sleep(2);
                require(ticket(f).state() == TicketState.INTERRUPTION_ACTIVE
                        && f.controller.getUserTaskChain().getCurrentTask() == null, "tick " + i + ", still one pause: " + ticket(f));
            }
            int told = f.owner.lines.size();
            fight.on = false;
            requireSuccess(f, run, told, List.of(GATHERED));
        }
    }

    /** "Follow me" is accepted, but waits for the server's next tick. The stop comes first. */
    private static void aStopBeforeAQueuedOrder(boolean plan) throws Exception {
        try (var f = plan ? savedWithoutAutonomy("mine_block") : new AutonomyFixture()) {
            if (!plan) {
                meet(f);
                switchTo(f, false);
            }
            f.transport.script(command("follow"), false);
            f.conversation.clearTtsCooldown();
            f.conversation.onEvent(new Event.UserMessage("follow me", "Owner", false, f.owner.id));
            f.ticks(1);
            for (int i = 0; i < 4_000 && (f.conversation.isProcessingForSelfTest() || f.server.queue.isEmpty()); i++) {
                Thread.sleep(2);
            }
            require(!f.conversation.isProcessingForSelfTest() && !f.server.queue.isEmpty(), "the order waits");
            ownerStop(f);
            settle(f);
            requireStopped(f);
        }
    }

    /** The disk takes no plan. She was stopped while it was being saved. */
    private static void aStopAsTheFirstSaveFails(boolean nextPlan) throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            switchTo(f, false);
            var store = (ChainTicketStore) field(TaskChainRecoveryRuntimeManager.forServer(f.server), "store");
            for (int i = 0; i < 400 && !java.nio.file.Files.isDirectory(store.ticketsRoot()); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            f.ticks(5);
            var saves = new java.util.concurrent.CountDownLatch(1);
            ((java.util.concurrent.ExecutorService) field(field(store, "writeBarrier"), "writer")).execute(() -> {
                try {
                    saves.await();
                } catch (InterruptedException closed) {
                    Thread.currentThread().interrupt();
                }
            });
            release(f, plan(f, false, mine(3, "mine_block")));
            java.nio.file.Files.delete(store.ticketsRoot());
            java.nio.file.Files.createFile(store.ticketsRoot());
            var run = planRun(f);
            take(f, CompanionDefaultState.FOLLOW_OWNER);
            ownerStop(f);
            require(!run.isTerminal(), "the plan is still being saved");
            UUID bot = f.controller.getEntity().getUUID();
            var next = new AgenticRunRegistry.AgenticRunState("next", "a plan without a ticket", "test");
            if (nextPlan) AgenticRunRegistry.register(bot, next);
            saves.countDown();
            for (int i = 0; i < 2_000 && !run.isTerminal(); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            settle(f);
            require(run.toSnapshot().state().equals("failed") && tickets(f).isEmpty(), "no plan was saved: " + run.toSnapshot());
            require(AgenticRunRegistry.get(bot).orElse(null) == (nextPlan ? next : null), "the status of the next plan stays");
            AgenticRunRegistry.clear(bot);
            requireStopped(f);
        }
    }

    /** Her old plan is still being closed when she is there again and gets a job and a stop. */
    private static void aStopAfterSheIsLoadedAgain() throws Exception {
        try (var f = savedWithoutAutonomy("mine_block")) {
            f.reloadBody();
            require(TaskChainRecoveryRuntimeManager.hasSavedPlan(f.controller), "the old plan is still being closed");
            goThere(f);
            ownerStop(f);
            settle(f);
            requireStopped(f);
            requireTicket(f, TicketState.CANCELLED);
        }
    }

    private interface Step { void run(AutonomyFixture f) throws Exception; }

    /** Since a restart a build waits for its materials. The player's stop ends it; an unload doesn't. */
    private static void aStopWhileABuildWaits(Step stop, boolean ends) throws Exception {
        aStopWhileABuildWaits(AutonomyCommandsSelfTest::meet, stop, ends);
    }

    private static void aStopWhileABuildWaits(Step before, Step stop, boolean ends) throws Exception {
        try (var f = new AutonomyFixture()) {
            leaveABuild(f);
            before.run(f);
            for (int i = 0; i < 400 && tickets(f).isEmpty(); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            f.ticks(20);
            require(ticket(f).state() == TicketState.WAITING_CONTEXT, "the build waits: " + ticket(f));
            int told = f.owner.lines.size();
            stop.run(f);
            if (ends) requireTicket(f, TicketState.CANCELLED);
            settle(f);
            require(ticket(f).state() == (ends ? TicketState.CANCELLED : TicketState.WAITING_CONTEXT), "the build: " + ticket(f));
            List<String> lines = readable(f, told); // the stop's own answer says nothing about a build
            require(lines.stream().filter(CANCELLED.get(0)::equals).count() == (ends ? 1 : 0), "the player reads " + lines);
        }
    }

    /** Whatever the model wants, the reply to the first greeting is the gesture. */
    private static void aStopInTheFirstGreeting(AutonomyFixture f) throws Exception {
        int before = f.chats().size();
        f.transport.script(command("stop"), false);
        ConversationManager.sendGreeting(f.controller, f.character);
        f.helloInItsOwnTurn();
        f.ticks(1);
        AutonomyFixture.await(() -> f.chats().size() > before, "the greeting");
        f.settle();
    }

    private static void aNote(AutonomyFixture f) {
        f.conversation.onEvent(new Event.InfoMessage("It is getting dark."));
    }

    /** The model says {@code command} after {@code event}. Nobody has asked for it. */
    private static void aCommandNobodyAskedFor(AutonomyFixture f, boolean autonomy, String command, Step event) throws Exception {
        switchTo(f, autonomy);
        goThere(f);
        int before = f.chats().size();
        f.transport.script(command(command), false);
        f.conversation.clearTtsCooldown();
        event.run(f);
        f.ticks(1);
        AutonomyFixture.await(() -> f.chats().size() > before, "the turn after it");
        f.settle();
        require(f.controller.getUserTaskChain().getCurrentTask() == null, command + " stops what she does " + log(f));
    }

    /** What a build that ran when the server went down has left on the disk. */
    private static void leaveABuild(AutonomyFixture f) throws Exception {
        String hash = "a".repeat(64);
        long now = System.currentTimeMillis();
        long deadline = now + 3_600_000L;
        var step = SchematicBuildRecoveryContract.step("schematic", new SchematicBuildRecoveryContract.FrozenSpec(
                "new_build", "catalog_generation_1", hash, hash, hash, "waypoint_1", "in_progress_build", "minecraft:overworld",
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2), "north",
                new SchematicBuildRecoveryContract.Dimensions(2, 3, 4), false, false, 4, true, hash),
                List.of(), List.of(), List.of(), RetryContract.none());
        var snapshot = DurableChainSnapshot.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), List.of(step),
                List.of(), deadline, 100L);
        var checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0, step.stepId(),
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, UUID.randomUUID(), deadline, 100L, step.checkpointCodecId(),
                step.codecVersion(), step.canonicalArgs(), List.of());
        java.nio.file.Path root = f.server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        var sha256 = TaskChainRecoveryRuntimeManager.class.getDeclaredMethod("sha256", String.class);
        sha256.setAccessible(true);
        String world = ((String) sha256.invoke(null, root.toAbsolutePath().normalize().toString())).substring(0, 32);
        var ticket = new ChainTicket(new ChainTicket.IdentityGroup(RecoverySchema.TICKET_SCHEMA_VERSION,
                snapshot.operationId(), snapshot.executionId(), snapshot.completionReceiptId(), snapshot.semanticPlanHash(),
                f.body.id, f.owner.id, "playerengine:" + world, "minecraft:overworld", "test_origin", "test_authority"),
                new ChainTicket.BudgetGroup(now, now, deadline, 100L), new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(0, step.stepId(), null, checkpoint, null, List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.PLAN_ACCEPTING, 0L, null, UUID.randomUUID(), 0L, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
        var gate = new OperationMutationGate(ticket.operationId());
        try (var disk = new ChainTicketStore(root, Runnable::run, RecoveryFaultInjector.NONE, System::currentTimeMillis,
                world, any -> null)) {
            require(disk.createAsync(ticket, gate).toCompletableFuture().join().committed(), "the build is saved");
            var saved = disk.get(ticket.operationId()).orElseThrow();
            require(disk.compareAndSetAsync(ticket.operationId(), ChainTicketStore.ExpectedVersion.of(saved),
                    (current, nonce) -> current.advanceStateAndLease(ChainTicketState.RUNNING, UUID.randomUUID(), deadline, nonce),
                    gate).toCompletableFuture().join().committed(), "the build runs");
        }
    }

    /** The fight goes on after the plan's own deadline. Nobody waits for its end to hear that the plan has failed. */
    private static void aFightPastTheDeadline() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            var step = new AgenticStepSpec("gather", "gather_loose_items",
                    Map.of("itemfilters", "minecraft:dirt"), "none");
            var plan = new AgenticPlan(1, "do it", List.of(step), "");
            long now = System.currentTimeMillis();
            var budget = new RecoveryBudgetPolicy.FrozenBudget(now, now + 3_000, 6_000);
            var compiled = new RecoveryContractCompiler(new AgenticStepFactoryRegistry()
                    .createRecoveryContractRegistry(new MinecraftRecoveryStepContractEnvironment(f.controller)),
                    RecoveryProtocolRegistry.standard()).compile(plan, RecoveryContractCompiler.CompilationRequest.create(
                    budget.hardDeadlineEpochMs(), budget.originalActiveTickBudget(), RecoverySchema.MAX_STEPS));
            var run = new AgenticRunRegistry.AgenticRunState(compiled.snapshot().operationId().toString(), "do it", "test");
            AgenticRunRegistry.register(f.controller.getEntity().getUUID(), run);
            List<String> ends = new ArrayList<>();
            require(TaskChainRecoveryRuntimeManager.forServer(f.server).accept(f.controller, plan,
                    new AgenticExecutionContext(f.controller, run), compiled.snapshot(),
                    budget, (success, reason) -> ends.add(success + " " + reason)), "the plan is saved");
            for (int i = 0; i < 400 && !f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            startFight(f);
            int told = f.owner.lines.size();
            require(System.currentTimeMillis() < budget.hardDeadlineEpochMs(), "the pause began before the deadline");
            while (System.currentTimeMillis() < budget.hardDeadlineEpochMs()) {
                f.ticks(1);
                Thread.sleep(2);
                require(ends.isEmpty(), "the plan waits until its deadline: " + ends);
            }
            requireTicket(f, TicketState.FAILED); // she still fights
            settle(f);
            require(ends.equals(List.of("false deadline_expired")), "one report: " + ends);
            require(readable(f, told).equals(List.of("message.playerengine.recovery.deadline_expired")),
                    "one line: " + readable(f, told));
            requireModelReads(f, "Durable task-chain result: the original operation deadline expired before completion.");
            require(!TaskChainRecoveryRuntimeManager.hasSavedPlan(f.controller), "nothing of the plan is left");
        }
    }

    /** The new order is a plan too, and the old plan is still on record when it comes. */
    private static void aNewPlanOverASavedOne(boolean fighting) throws Exception {
        try (var f = mining(3)) {
            int told = f.owner.lines.size();
            var old = planRun(f);
            var fight = fighting ? startFight(f) : null;
            release(f, plan(f, false, plan("gather_loose_items")));
            f.ticks(3);
            var next = AgenticRunRegistry.get(f.controller.getEntity().getUUID()).orElse(null);
            require(next != null && next != old, "the new plan is not refused");
            if (fighting) fight.on = false;
            for (int i = 0; i < 2_000 && !(old.isTerminal() && next.isTerminal()); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            require(old.toSnapshot().state().equals("cancelled"), "the old plan ended as " + old.toSnapshot());
            require(next.toSnapshot().state().equals("succeeded"), "the new plan ended as " + next.toSnapshot());
            settle(f);
            List<String> lines = readable(f, told);
            require(lines.equals(List.of(CANCELLED.get(0), GATHERED)), "the player reads " + lines);
            List<String> ends = log(f).stream().filter(line -> line.startsWith("agentic")).toList();
            require(ends.size() == 2 && ends.stream().anyMatch(end -> end.startsWith("agentic do it DONE"))
                    && ends.stream().anyMatch(end -> end.startsWith("agentic do it REPLACED")), "the old one was replaced: " + ends);
        }
    }

    /** Another thread still saves the pause. */
    private static void aNewJobAsAFightBegins(String kind) throws Exception {
        try (var f = saved(false, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            var fight = new Fight(f);
            f.ticks(1);
            require(ticket(f).state() != TicketState.INTERRUPTION_ACTIVE, "the pause is not on record yet");
            goThere(f);
            requireLeftToTheNewJob(f, fight, false);
            requireOneEnd(f, kind, run, "CANCELLED", told, CANCELLED);
        }
    }

    /** The plan is accepted, and another thread still saves it. */
    private static void aNewJobBeforeTheFirstStep(String kind) throws Exception {
        try (var f = planned(false, kind.equals("mine_block") ? mine(3, kind) : plan(kind))) {
            require(f.controller.getUserTaskChain().getCurrentTask() == null, "no step yet");
            int told = f.owner.lines.size();
            var run = planRun(f);
            goThere(f);
            requireLeftToTheNewJob(f, null, false);
            requireOneEnd(f, kind, run, "CANCELLED", told, CANCELLED);
        }
    }

    /** The first step has ended, and another thread still saves that. */
    private static void aNewJobBetweenTwoSteps() throws Exception {
        String kind = "gather_loose_items";
        try (var f = running(planned(false, plan(kind, kind)))) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            for (int i = 0; i < 4_000 && f.controller.getUserTaskChain().getCurrentTask() != null; i++) {
                Thread.sleep(2);
                f.ticks(1);
            }
            require(f.controller.getUserTaskChain().getCurrentTask() == null, "the first step has ended " + ticket(f));
            goThere(f);
            requireLeftToTheNewJob(f, null, false);
            requireOneEnd(f, kind, run, "CANCELLED", told, List.of(GATHERED, CANCELLED.get(0)));
        }
    }

    private static void goThere(AutonomyFixture f) {
        f.controller.getBaritone().holdWhile(JOB_WAITS);
        f.controller.getUserTaskChain().runTask(f.controller,
                new com.player2.playerengine.tasks.movement.GetToBlockTask(new BlockPos(500, 64, 500)), () -> {});
    }

    /** The new job keeps the chain, its wait and the controls while the plan ends. */
    private static void requireLeftToTheNewJob(AutonomyFixture f, Fight fight, boolean done) throws Exception {
        Task job = f.controller.getUserTaskChain().getCurrentTask();
        require(job instanceof com.player2.playerengine.tasks.movement.GetToBlockTask, "the new job has the chain: " + job);
        if (fight != null) fight.on = false;
        var controls = f.controller.getBaritone().getInputOverrideHandler();
        int start = -1;
        List<Integer> released = new ArrayList<>();
        for (int i = 0; i < 100; i++) { // later the job itself notices that she doesn't move in this world
            controls.setInputForceState(Input.MOVE_LEFT, true);
            f.ticks(1);
            Thread.sleep(2);
            if (start < 0 && job.isActive()) start = i;
            // The job's own start drops the path before it, which releases the keys in this tick and the next one.
            if (!controls.isInputForcedDown(Input.MOVE_LEFT) && (start < 0 || i > start + 1)) released.add(i);
            Task now = f.controller.getUserTaskChain().getCurrentTask();
            require(now == job || done && now == null, "the plan stays away, but there is " + now);
        }
        if (done) return; // its own end clears the controls
        require(start >= 0 && released.isEmpty(), "the plan leaves the controls to the new job, which began in tick "
                + start + ", but releases them in " + released);
        require(field(f.controller.getBaritone(), "holdReason") == JOB_WAITS, "the plan leaves the new job's wait alone");
    }

    private static void aStopDuringAFight(String kind) throws Exception {
        try (var f = saved(false, kind)) {
            int told = f.owner.lines.size();
            var run = planRun(f);
            var fight = startFight(f);
            ownerStop(f);
            fight.on = false;
            settle(f);
            requireOneEnd(f, kind, run, "CANCELLED", told, STOP_ANSWER);
            requireStopped(f);
        }
    }

    /**
     * "stop; goto ...": the end of the old plan is still being saved when the new job is there. The stop is for the old
     * plan only. {@code again}: when the next stop comes, which is for the new job.
     */
    private static void aNewJobInTheMessageOfTheStop(String kind, boolean fighting, String again) throws Exception {
        try (var f = saved(false, kind)) {
            var run = planRun(f);
            var fight = fighting ? startFight(f) : null;
            int told = f.owner.lines.size();
            say(f, "stop that and go there", command("stop; goto 500 64 500"));
            f.controller.getBaritone().holdWhile(JOB_WAITS);
            if (again.equals("later")) {
                requireLeftToTheNewJob(f, fight, false);
                requireOneEnd(f, kind, run, "CANCELLED", told, List.of()); // the stop has its own answer
                require(f.controller.getUserTaskChain().getCurrentTask()
                        instanceof com.player2.playerengine.tasks.movement.GetToBlockTask
                        && f.controller.getTaskRunner().isActive(), "the new job goes on after the old plan's end " + log(f));
            }
            for (int i = 0; i < 2_000 && again.equals("as the old plan ends") && !run.isTerminal(); i++) {
                f.ticks(1); // then only its result is still being saved
                Thread.sleep(2);
            }
            ownerStop(f);
            settle(f);
            requireStopped(f);
        }
    }

    /** "stop" with a nod: that is no new job, so nothing goes on. */
    private static void aNodInTheMessageOfTheStop(String kind, boolean fighting) throws Exception {
        try (var f = saved(false, kind)) {
            var run = planRun(f);
            var fight = fighting ? startFight(f) : null;
            say(f, "stop that", command("stop; bodylang nod_head"));
            if (fighting) fight.on = false;
            requireTicket(f, TicketState.CANCELLED);
            settle(f);
            require(run.toSnapshot().state().equals("cancelled"), "the plan ended as " + run.toSnapshot());
            requireStopped(f);
        }
    }

    /** "Stop", then "follow me" a moment later. The old plan's end is still being saved, and she follows after it, too. */
    private static void aStateAfterTheStop(String kind, boolean fighting, CompanionDefaultState state) throws Exception {
        try (var f = savedWithoutAutonomy(kind)) {
            var run = planRun(f);
            var fight = fighting ? startFight(f) : null;
            ownerStop(f);
            take(f, state);
            require(!run.isTerminal(), "the plan's end is still being saved");
            if (fighting) fight.on = false;
            requireTicket(f, TicketState.CANCELLED);
            settle(f);
            require(f.controller.getUserTaskChain().getCurrentTask() == null, "nothing of the plan is left " + log(f));
            require(body(f) == ACTIVE.get(state) && f.controller.getTaskRunner().isActive(), state + " holds: " + body(f));
            ownerStop(f);
            settle(f);
            requireStopped(f);
        }
    }

    private static void aStateAndAJobAfterTheStop(String kind, boolean fighting) throws Exception {
        try (var f = savedWithoutAutonomy(kind)) {
            var fight = fighting ? startFight(f) : null;
            ownerStop(f);
            take(f, CompanionDefaultState.FOLLOW_OWNER);
            goThere(f);
            requireLeftToTheNewJob(f, fight, false);
            requireTicket(f, TicketState.CANCELLED);
            f.controller.getUserTaskChain().cancel(f.controller);
            f.ticks(5);
            require(body(f) == ACTIVE.get(CompanionDefaultState.FOLLOW_OWNER), "she follows after the job: " + body(f));
        }
    }

    /** Only what comes after the stop holds. */
    private static void aStateBeforeTheStop(String kind, boolean fighting) throws Exception {
        try (var f = savedWithoutAutonomy(kind)) {
            var fight = fighting ? startFight(f) : null;
            take(f, CompanionDefaultState.FOLLOW_OWNER);
            ownerStop(f);
            if (fighting) fight.on = false;
            requireTicket(f, TicketState.CANCELLED);
            settle(f);
            requireStopped(f);
        }
    }

    /** As the button in her screen does it. */
    private static void take(AutonomyFixture f, CompanionDefaultState state) {
        var result = f.controller.transitionDefaultState(state, "self_test", UUID.randomUUID());
        require(result.outcome() != com.player2.playerengine.state.CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                state + " is accepted: " + result);
    }

    /** The plan's first or next step is being saved when the stop comes. It must not begin any more. */
    private static void aStopBeforeAStep(String kind, boolean second, boolean newJob) throws Exception {
        try (var f = withoutAutonomy(second ? mine(3, "gather_loose_items", kind) : mine(3, kind))) {
            var run = planRun(f);
            if (second) {
                running(f);
                for (int i = 0; i < 4_000 && f.controller.getUserTaskChain().getCurrentTask() != null; i++) {
                    Thread.sleep(2);
                    f.ticks(1);
                }
            }
            require(f.controller.getUserTaskChain().getCurrentTask() == null, "no step yet");
            ownerStop(f);
            if (newJob) {
                goThere(f);
                requireLeftToTheNewJob(f, null, false);
            } else {
                settle(f);
                requireStopped(f);
            }
            requireTicket(f, TicketState.CANCELLED);
            require(run.toSnapshot().state().equals("cancelled"), "the plan ended as " + run.toSnapshot());
        }
    }

    /** The plan has ended, its result is still being saved, and she has a new job. Her first stop is for that job. */
    private static void theFirstStopIsForTheNewJob() throws Exception {
        try (var f = running(false, "gather_loose_items")) {
            var run = planRun(f);
            for (int i = 0; i < 4_000 && !run.isTerminal(); i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            require(TaskChainRecoveryRuntimeManager.hasSavedPlan(f.controller), "the result is still being saved");
            goThere(f);
            ownerStop(f);
            require(f.controller.getUserTaskChain().getCurrentTask() == null && !f.controller.getTaskRunner().isActive(),
                    "the stop doesn't wait for the old plan");
            settle(f);
            requireStopped(f);
        }
    }

    /** {@code chatclef off} ends a plan that waits for a fight like one that runs. Nothing of it is there after "on". */
    private static void chatOffEndsAPlan(String kind, boolean fighting) throws Exception {
        try (var f = savedWithoutAutonomy(kind)) {
            var run = planRun(f);
            var fight = fighting ? startFight(f) : null;
            f.controller.setChatClefEnabled(false);
            if (fighting) fight.on = false;
            requireTicket(f, TicketState.CANCELLED);
            settle(f);
            require(run.toSnapshot().state().equals("cancelled"), "the plan ended as " + run.toSnapshot());
            requireStopped(f);
            f.controller.setChatClefEnabled(true);
            f.controller.getTaskRunner().enable(); // as the next order does
            settle(f);
            require(f.controller.getUserTaskChain().getCurrentTask() == null
                    && !TaskChainRecoveryRuntimeManager.hasSavedPlan(f.controller), "the plan doesn't come back " + log(f));
        }
    }

    private static void requireStopped(AutonomyFixture f) {
        require(f.controller.getUserTaskChain().getCurrentTask() == null && !f.controller.getTaskRunner().isActive(),
                "the stop ends everything " + log(f));
    }

    /** A nod is no new job: the plan goes on after the fight. */
    private static void aGestureDuringAFight() throws Exception {
        try (var f = running(false, "gather_loose_items")) {
            var run = planRun(f);
            var fight = startFight(f);
            say(f, "nod", command("bodylang nod_head"));
            require(f.controller.getUserTaskChain().getCurrentTask()
                    instanceof com.player2.playerengine.tasks.movement.BodyLanguageTask, "she nods");
            int told = f.owner.lines.size();
            fight.on = false;
            requireSuccess(f, run, told, List.of(GATHERED));
        }
    }

    /** In a long fight she can come to think that she has nothing to do. The player's plan still goes first. */
    private static void aJobOfHerOwnDuringAFight() throws Exception {
        try (var f = running(false, "gather_loose_items")) {
            var run = planRun(f);
            var fight = startFight(f);
            var own = f.controller.currentAutonomyPulse().accept("goto 500 64 500", null, null, "A", 0L,
                    com.player2.playerengine.autonomy.AutonomyPulse.TurnKind.AUTONOMY);
            com.player2.playerengine.autonomy.AutonomyRun.inScope(own, () -> goThere(f));
            require(f.controller.getUserTaskChain().getCurrentTask()
                    instanceof com.player2.playerengine.tasks.movement.GetToBlockTask, "her own job is there");
            int told = f.owner.lines.size();
            fight.on = false;
            requireSuccess(f, run, told, List.of(GATHERED));
        }
    }

    /** A plan with a ticket whose first step runs. */
    private static AutonomyFixture saved(boolean own, String kind) throws Exception {
        return kind.equals("mine_block") ? mining(3) : running(own, kind);
    }

    /** The ticket ends first here and stops the running step itself, before anything else knows of the cancel. */
    private static void aTicketCancelEndsAPlan() throws Exception {
        String kind = "gather_loose_items";
        try (var f = running(false, kind)) {
            require(f.controller.getUserTaskChain().getCurrentTask() instanceof GatherLooseItemsTask, "the gather runs");
            int told = f.owner.lines.size();
            var run = planRun(f);
            require(TaskChainRecoveryRuntimeManager.cancelExisting(f.controller, "cancelled"), "the plan has a ticket");
            settle(f);
            requireOneEnd(f, kind, run, "CANCELLED", told, CANCELLED);
        }
    }

    /** Without a plan nobody reports an end that a new command causes, as for every other command. */
    private static void anotherJobReplacesAPickupCommand() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            say(f, "pick that up", command("pickup_drops"));
            f.ticks(2);
            require(f.controller.getUserTaskChain().getCurrentTask() instanceof GatherLooseItemsTask gather
                    && gather.isActive(), "the pickup runs " + log(f));
            int told = f.owner.lines.size();
            say(f, "go there instead", command("goto 500 64 500"));
            settle(f);
            require(readable(f, told).isEmpty(), "the player reads " + readable(f, told));
        }
    }

    /** The mining job tells the player why it ended. The search for the pickaxe inside it adds nothing. */
    private static void aMissingPickaxeIsOneLine(boolean planned) throws Exception {
        try (var f = planned ? planned(false, plan("mine_block").replace("\"args\":{}",
                "\"args\":{\"blockId\":\"minecraft:iron_ore\",\"maxBlocks\":1}")) : new AutonomyFixture()) {
            if (!planned) {
                meet(f);
                say(f, "get some iron", command("mine iron_ore 1"));
            }
            int told = f.owner.lines.size();
            Task climb = null;
            for (int i = 0; i < 400 && climb == null; i++) {
                if (f.controller.getUserTaskChain().getCurrentTask() instanceof MineBlockTask mine
                        && field(mine, "acquireChild") instanceof ToolAcquisitionTask tool) {
                    climb = (Task) field(tool, "climbChild");
                }
                if (climb == null) f.ticks(1);
                Thread.sleep(2);
            }
            require(climb != null, "she tries to make the pickaxe " + log(f) + readable(f, 0));
            climb.stop(); // how a try that found no way ends
            settle(f);
            if (planned) requireTicket(f, TicketState.FAILED);
            List<String> lines = readable(f, told);
            // Without the game's tags every ore asks for the best pickaxe.
            require(lines.equals(List.of("message.playerengine.mine.failed[block.minecraft.iron_ore,"
                    + " message.playerengine.mine.reason.no_diamond_pickaxe]")), "one line, the job's: " + lines);
        }
    }

    /** Her answer to a stop, in the languages that are kept up to date. */
    private static void theStopAnswerIsTranslated() throws Exception {
        for (String language : List.of("fr_fr", "es_es", "es_mx", "es_cl")) {
            try (var file = AgenticCancelSelfTest.class.getResourceAsStream(
                    "/assets/playerengine/lang/" + language + ".json")) {
                var texts = com.google.gson.JsonParser.parseReader(new java.io.InputStreamReader(file,
                        java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                for (String key : List.of("owner_stop_ack", "owner_stop_ack_delayed")) {
                    var text = texts.get("message.playerengine.agent." + key);
                    require(text != null && text.getAsString().split("%s", -1).length == 2, // her name, once
                            language + " " + key + ": " + text);
                }
            }
        }
    }

    /** The bot's ticket ended this way and its result was delivered, so no line can follow. */
    private static void requireTicket(AutonomyFixture f, TicketState state) throws Exception {
        for (int i = 0; i < 2_000 && !(ticket(f).state() == state
                && ticket(f).outboxAcknowledgement() == OutboxAcknowledgement.ACKNOWLEDGED); i++) {
            f.ticks(1);
            Thread.sleep(2); // another thread saves it
        }
        require(ticket(f).state() == state && ticket(f).outboxAcknowledgement() == OutboxAcknowledgement.ACKNOWLEDGED,
                "the ticket is " + ticket(f));
        f.ticks(5);
    }

    private static BoundedTicketView ticket(AutonomyFixture f) throws Exception {
        var tickets = tickets(f);
        require(tickets.size() == 1, "one ticket: " + tickets);
        return tickets.get(0);
    }

    private static List<BoundedTicketView> tickets(AutonomyFixture f) throws Exception {
        var access = ChainTicketCommands.class.getDeclaredField("runtimeAccess");
        access.setAccessible(true);
        return ((RuntimeAccess) access.get(null)).listBoundedTickets().stream()
                .filter(ticket -> ticket.botUuid().equals(f.controller.getEntity().getUUID())
                        && !ENDED.contains(ticket.operationId())).toList();
    }

    private static Object field(Object target, String name) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static AgenticRunRegistry.AgenticRunState planRun(AutonomyFixture f) {
        return AgenticRunRegistry.get(f.controller.getEntity().getUUID()).orElseThrow();
    }

    private static void requireOneEnd(AutonomyFixture f, String kind, AgenticRunRegistry.AgenticRunState run, String end,
            int told, List<String> expected) throws Exception {
        for (int i = 0; i < 2_000 && !run.isTerminal(); i++) {
            f.ticks(1);
            Thread.sleep(2); // the end of a ticket is saved by another thread
        }
        // The plan's own end, which the action log can hide: it calls every end after a stop a cancel.
        require(run.toSnapshot().state().equals("cancelled"), "the plan ended as " + run.toSnapshot());
        if (SAVED_PLANS.contains(kind)) requireTicket(f, TicketState.CANCELLED);
        List<String> lines = readable(f, told);
        require(lines.equals(expected), "the player reads " + lines + " instead of " + expected);
        List<String> ends = log(f).stream().filter(line -> line.startsWith("agentic")).toList();
        require(ends.size() == 1 && ends.get(0).startsWith("agentic do it " + end), "one end, " + end + ": " + ends);
    }

    private static String gathered(int items, String why) {
        return "message.playerengine.gather.done[" + items + ", message.playerengine.gather.reason." + why + "]";
    }

    /** What the player reads since line {@code from}: her name in front of a line hides the line's own text. */
    private static List<String> readable(AutonomyFixture f, int from) {
        List<String> lines = new ArrayList<>();
        for (Component line : f.owner.lines.subList(from, f.owner.lines.size())) {
            lines.add(text(line.getContents() instanceof TranslatableContents outer
                    && outer.getKey().equals("message.playerengine.agent.progress_prefix") ? outer.getArgs()[1] : line));
        }
        lines.removeIf(line -> line.endsWith("...") || DOING.stream().anyMatch(line::startsWith));
        return lines;
    }

    private static String text(Object part) {
        if (!(part instanceof Component line)) return String.valueOf(part);
        if (!(line.getContents() instanceof TranslatableContents key)) return line.getString();
        if (key.getArgs().length == 0) return key.getKey();
        List<String> args = new ArrayList<>();
        for (Object arg : key.getArgs()) args.add(text(arg));
        return key.getKey() + args;
    }

    /** A plan whose first step runs. */
    private static AutonomyFixture running(boolean own, String kind) throws Exception {
        return running(planned(own, plan(kind)));
    }

    private static AutonomyFixture running(AutonomyFixture f) throws Exception {
        try {
            for (int i = 0; i < 400 && !f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) {
                f.ticks(1);
                Thread.sleep(2); // a ticket is saved by another thread
            }
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "the step runs " + log(f));
            f.ticks(1);
            return f;
        } catch (Exception | AssertionError failure) {
            f.close();
            throw failure;
        }
    }

    private static AutonomyFixture savedWithoutAutonomy(String kind) throws Exception {
        var f = running(withoutAutonomy(mine(3, kind)));
        if (kind.equals("mine_block")) f.placeChest(new BlockPos(500, 64, 500));
        return f;
    }

    /** The planner has just answered with this plan, and autonomous mode is off. */
    private static AutonomyFixture withoutAutonomy(String plan) throws Exception {
        var f = new AutonomyFixture();
        try {
            meet(f);
            switchTo(f, false);
            release(f, plan(f, false, plan));
            return f;
        } catch (Exception | AssertionError failure) {
            f.close();
            throw failure;
        }
    }

    /** The planner has just answered with this plan. */
    private static AutonomyFixture planned(boolean own, String plan) throws Exception {
        var f = new AutonomyFixture();
        try {
            meet(f);
            release(f, plan(f, own, plan));
            return f;
        } catch (Exception | AssertionError failure) {
            f.close();
            throw failure;
        }
    }

    private static void settle(AutonomyFixture f) throws Exception {
        for (int i = 0; i < 6; i++) f.transport.script(EMPTY, false);
        for (int i = 0; i < 150; i++) {
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            if (f.conversation.isProcessingForSelfTest()) f.settle();
            if (i < 60) Thread.sleep(2);
        }
        require(log(f).stream().noneMatch(line -> line.equals("agentic do it RUNNING")), "the plan has ended " + log(f));
    }
}
