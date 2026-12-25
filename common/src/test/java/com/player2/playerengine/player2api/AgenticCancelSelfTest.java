package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.*;
import static com.player2.playerengine.player2api.AutonomyFixture.EMPTY;
import static com.player2.playerengine.player2api.AutonomyFixture.require;

import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.resume.ChainResumeWorldRuntime;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryRetryBudget;
import com.player2.playerengine.agentic.resume.RecoverySupplyPlan;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.commands.ChainTicketCommands;
import com.player2.playerengine.commands.ChainTicketCommandService.BoundedTicketView;
import com.player2.playerengine.commands.ChainTicketCommandService.OutboxAcknowledgement;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeAccess;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.state.CompanionDefaultState;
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
    private static final List<String> CANCELLED = List.of("message.playerengine.recovery.cancelled");
    private static final List<String> STOP_ANSWER = List.of("message.playerengine.agent.owner_stop_ack[Ada]");
    private static final String GATHERED = "gathered 0 item(s): no eligible drops nearby";
    private static final String REPAIRED = "message.playerengine.recovery.repair_succeeded";
    /** The second line is the guard's own: there is nothing to scan in this empty world. */
    private static final List<String> GUARD_ANSWER = List.of("message.playerengine.autonomy.order_hero[Ada]",
            "message.playerengine.default_state.runtime.hero_scan_unavailable");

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
            f.controller.getUserTaskChain().runTask(f.controller,
                    new com.player2.playerengine.tasks.movement.GetToBlockTask(
                            new net.minecraft.core.BlockPos(500, 64, 500)), () -> {});
            settle(f);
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
        for (int i = 0; i < 4_000 && !run.isTerminal(); i++) {
            f.ticks(1);
            Thread.sleep(2);
        }
        requireTicket(f, TicketState.SUCCEEDED);
        settle(f);
        List<String> lines = readable(f, told);
        require(lines.equals(expected), "the player reads " + lines + " instead of " + expected);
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
            requireSuccess(f, run, told, List.of("gathered " + all + " item(s): gather complete"));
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
        forgetEarlierPauses(f);
        if (burnt != null) f.world.drops.remove(burnt);
        fight.on = false;
        for (int i = 0; i < 400 && !(f.controller.getUserTaskChain().getCurrentTask() instanceof GatherLooseItemsTask
                && f.controller.getUserTaskChain().hasActiveForegroundTask()); i++) {
            f.ticks(1);
            Thread.sleep(2);
        }
        require(f.controller.getUserTaskChain().getCurrentTask() instanceof GatherLooseItemsTask next && next != first,
                "a new task goes on " + ticket(f));
        f.ticks(2);
    }

    /**
     * The guard against endless repairs fails a plan when two pauses look alike. Without claims all of them do, however
     * much the step has done in between. That is not what these cases are about.
     */
    private static void forgetEarlierPauses(AutonomyFixture f) throws Exception {
        var budget = ((ChainTicketStore) field(TaskChainRecoveryRuntimeManager.forServer(f.server), "store"))
                .get(ticket(f).operationId()).orElseThrow().recovery().retryBudget();
        if (budget.recentFingerprints().isEmpty()) return; // the first one
        saveRecovery(f, current -> new ChainTicket.RecoveryGroup(current.recovery().overlay(), new RecoveryRetryBudget(
                budget.originalHardDeadlineEpochMs(), budget.originalActiveTickBudget(),
                budget.remainingActiveTickBudget(), budget.planStepCount(), budget.recoveryRounds(),
                budget.totalExecutions(), budget.transientAttempts(), List.of()),
                current.recovery().nextEligibleTick(), current.recovery().statusReasonToken()));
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

    /** Takes the body while it is on, as a fight does. */
    private static final class Fight extends TaskChain {
        private boolean on = true;

        private Fight(AutonomyFixture f) {
            super(f.controller.getTaskRunner());
        }

        @Override protected void onStop() {}
        @Override public void onInterrupt(TaskChain other) {}
        @Override protected void onTick() {}
        @Override public float getPriority() { return on ? 1_000 : Float.NEGATIVE_INFINITY; }
        @Override public boolean isActive() { return on; }
        @Override public String getName() { return "fight"; }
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
            requireOneEnd(f, kind, run, "", told, CANCELLED); // the action log cannot tell this end from a failure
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
            List<String> lines = new ArrayList<>(readable(f, told));
            lines.removeIf(line -> line.startsWith("mining ") || line.endsWith("...")); // what she is doing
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
        if (kind.equals("gather_loose_items")) requireTicket(f, TicketState.CANCELLED);
        List<String> lines = readable(f, told);
        require(lines.equals(expected), "the player reads " + lines + " instead of " + expected);
        List<String> ends = log(f).stream().filter(line -> line.startsWith("agentic")).toList();
        require(ends.size() == 1 && ends.get(0).startsWith("agentic do it " + end), "one end, " + end + ": " + ends);
    }

    /** What the player reads since line {@code from}: her name in front of a line hides the line's own text. */
    private static List<String> readable(AutonomyFixture f, int from) {
        List<String> lines = new ArrayList<>();
        for (Component line : f.owner.lines.subList(from, f.owner.lines.size())) {
            lines.add(text(line.getContents() instanceof TranslatableContents outer
                    && outer.getKey().equals("message.playerengine.agent.progress_prefix") ? outer.getArgs()[1] : line));
        }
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
