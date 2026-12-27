package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.command;
import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.count;
import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.keys;
import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.log;
import static com.player2.playerengine.player2api.AutonomyFixture.EMPTY;
import static com.player2.playerengine.player2api.AutonomyFixture.await;
import static com.player2.playerengine.player2api.AutonomyFixture.require;
import static com.player2.playerengine.player2api.AutonomyFixture.set;

import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.AgenticPlannerPrompt;
import com.player2.playerengine.agentic.AgenticPlannerService;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.elliegps.WaypointIngestionPrompt;
import com.player2.playerengine.agentic.elliegps.WaypointIngestionService;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * The model calls inside a command, cases 18 and 40: how they are counted and who pays. A real {@code agentic} line runs
 * from the model's reply through the planner, the step tasks, the deposit hook and the waypoint store. Only a sign's
 * text is asked for, its block is not placed: the inert world has no block placing, so that step ends as "skipped".
 */
final class AutonomyInsideCalls {
    private static final BlockPos CHEST = new BlockPos(3, 64, 3);
    private static final String LIMIT_LINE = "message.playerengine.autonomy.call_limit";
    /** One command line with two plans: two signs, and one waypoint, as the second deposit changes nothing. */
    private static final String TWO_PLANS = "agentic store the dirt and label the chest; agentic label the chest again";
    private static final String ONE_PLAN = "agentic store the dirt and label the chest";
    private static final List<String> ALL = List.of("plan", "waypoint", "sign", "plan", "sign");
    private static final String PLAN = "{\"schemaVersion\":" + AgenticSchemas.PLAN_SCHEMA_VERSION
            + ",\"goalSummary\":\"store it\",\"steps\":["
            + "{\"id\":\"s1\",\"kind\":\"resolve_storage_chest\",\"args\":{}},"
            + "{\"id\":\"s2\",\"kind\":\"deposit_items\",\"args\":{\"itemids\":\"minecraft:dirt\"}},"
            + "{\"id\":\"s3\",\"kind\":\"label_chest\",\"args\":{}}]}";

    private AutonomyInsideCalls() {}

    // ---- 18: what counts ----

    /** Every call of an own command counts, and all of them are sent while there is room. */
    static void withRoomEachCallCounts() throws Exception {
        try (var f = stage()) {
            int before = AutonomyCommandsSelfTest.recentCalls(f);
            int from = f.chats().size();
            AutonomyCommandsSelfTest.turn(f, true, command(TWO_PLANS));
            finish(f);
            require(inside(f, from).equals(ALL), "18: all calls are sent " + inside(f, from));
            // Round 5: her own decision is two calls (her want, then the step).
            require(AutonomyCommandsSelfTest.recentCalls(f) == before + AutonomyPulse.OWN_DECISION_CALLS + ALL.size(),
                    "18: the message and its calls count, "
                    + AutonomyCommandsSelfTest.recentCalls(f));
            require(log(f).get(0).startsWith(TWO_PLANS + " DONE"), "18: " + log(f).get(0));
            require(count(f, LIMIT_LINE) == 0, "18: no limit line " + keys(f));
        }
    }

    /**
     * {calls already counted, with the message; the calls that are still sent}. Each command goes on with the plan, the
     * text or the description that needs no model and ends well, so nobody is told that it could not finish.
     */
    static void atTheLimitTheWorkGoesOnWithoutTheCall() throws Exception {
        record Case(String name, int free, List<String> sent) {}
        for (var limit : List.of(new Case("before the plan", 0, List.of()),
                new Case("before the waypoint", 1, List.of("plan")),
                new Case("before the first sign", 2, List.of("plan", "waypoint")))) {
            try (var f = stage()) {
                // Without a model the plan stores everything, so there is no sign it could put away.
                boolean planned = limit.free() > 0;
                String line = planned ? ONE_PLAN : "agentic store the dirt";
                if (!planned) f.body.inventory.setItem(0, ItemStack.EMPTY);
                use(f, AutonomyPulse.CALL_LIMIT - AutonomyPulse.OWN_DECISION_CALLS - limit.free());
                int from = f.chats().size();
                AutonomyCommandsSelfTest.turn(f, true, command(line));
                finish(f);
                require(inside(f, from).equals(limit.sent()), "18: " + limit.name() + " sent " + inside(f, from));
                require(AutonomyCommandsSelfTest.recentCalls(f) == AutonomyPulse.CALL_LIMIT, "18: " + limit.name() + " stays at the limit");
                require(log(f).get(0).startsWith(line + " DONE") && !log(f).get(0).contains("limit"),
                        "18: " + limit.name() + " ends well " + log(f).get(0));
                require(count(f, LIMIT_LINE) == 0, "18: " + limit.name() + ": it did finish " + keys(f));
            }
        }
    }

    /** A command that needs the plan does fail, and that is told once. */
    static void aCommandThatNeededTheCallFailsOnce() throws Exception {
        try (var f = stage()) {
            use(f, AutonomyPulse.CALL_LIMIT - AutonomyPulse.OWN_DECISION_CALLS);
            int from = f.chats().size();
            AutonomyCommandsSelfTest.turn(f, true, command("agentic build a farm"));
            finish(f);
            require(inside(f, from).isEmpty() && log(f).get(0).startsWith("agentic build a farm FAILED"), "18: " + log(f).get(0));
            require(count(f, LIMIT_LINE) == 1, "18: one line says why " + keys(f));
        }
    }

    /** A player's own work is neither counted nor refused, a later step of it is counted and still sent. */
    static void aPlayersWorkIsNeverRefused() throws Exception {
        for (boolean laterStep : new boolean[]{false, true}) {
            try (var f = stage()) {
                use(f, AutonomyPulse.CALL_LIMIT);
                if (laterStep) {
                    AutonomyCommandsSelfTest.say(f, "store the dirt", command("probe clean"));
                    f.conversation.clearTtsCooldown();
                }
                int counted = AutonomyCommandsSelfTest.recentCalls(f);
                int from = f.chats().size();
                if (laterStep) {
                    f.transport.script(command(TWO_PLANS), false);
                    f.advanceToRequest(from);
                    f.settle();
                } else {
                    AutonomyCommandsSelfTest.say(f, "store the dirt", command(TWO_PLANS));
                }
                f.conversation.clearTtsCooldown();
                require(f.isAutonomy(from) == laterStep, "18: the kind of turn");
                finish(f);
                String who = laterStep ? "a step of a request" : "a player's turn";
                require(inside(f, from).equals(ALL), "18: " + who + " at the limit sends " + inside(f, from));
                require(AutonomyCommandsSelfTest.recentCalls(f) == counted + (laterStep ? 1 + ALL.size() : 0),
                        "18: " + who + " counts " + (AutonomyCommandsSelfTest.recentCalls(f) - counted));
                require(log(f).get(0).startsWith(TWO_PLANS + " DONE") && count(f, LIMIT_LINE) == 0, "18: " + who + " " + log(f));
            }
        }
    }

    // ---- 40: who pays ----

    /** Somebody else speaks after the first plan was asked for; every call still bills the payer of the command's turn. */
    static void eachCallBillsTheTurnOfItsCommand() throws Exception {
        for (var mode : Player2PayerMode.values()) {
            for (String turn : List.of("own", "owner", "guest", "guest's next step")) {
                try (var f = stage()) {
                    payer(mode);
                    var guest = AutonomyCommandsSelfTest.guest(f);
                    boolean guests = turn.startsWith("guest");
                    int from = begin(f, turn, guest);
                    var other = guests ? f.owner : guest;
                    AutonomyCommandsSelfTest.asks(f, other, "how are you?", EMPTY);
                    String expected = payer(f, mode, guests ? guest : f.owner);
                    String now = payer(f, mode, other);
                    require(f.transport.billingOrFallback().billingKey().equals(now), "40: the other player's turn is current");
                    finish(f);
                    require(inside(f, from).equals(ALL), "40: " + turn + " sends " + inside(f, from));
                    for (var call : insideCalls(f, from)) {
                        require(call.billing().billingKey().equals(expected), "40: " + mode + ", " + turn + ": the "
                                + kind(call.body()) + " bills " + (call.billing().billingKey().equals(now) ? "the other player" : "a stranger"));
                    }
                }
            }
        }
    }

    /** The one description worker is still busy when the command ends, and another player has spoken since. */
    static void aLateDescriptionBillsAndCountsForItsCommand() throws Exception {
        for (var mode : Player2PayerMode.values()) {
            for (String turn : List.of("own", "guest", "guest's next step")) {
                var busy = new CountDownLatch(1);
                try (var f = stage()) {
                    payer(mode);
                    var guest = AutonomyCommandsSelfTest.guest(f);
                    worker(WaypointIngestionService.class, "INGESTION_EXECUTOR").submit(() -> busy.await(60, TimeUnit.SECONDS));
                    int from = begin(f, turn, guest);
                    work(f, false);
                    require(!inside(f, from).contains("waypoint") && f.pulse().openRun() == AutonomyRun.NONE, "40: the command has ended");
                    boolean guests = turn.startsWith("guest");
                    AutonomyCommandsSelfTest.asks(f, guests ? f.owner : guest, "how are you?", EMPTY);
                    int counted = AutonomyCommandsSelfTest.recentCalls(f);
                    busy.countDown();
                    idle(true);
                    var calls = insideCalls(f, from);
                    var last = calls.get(calls.size() - 1);
                    require(kind(last.body()).equals("waypoint"), "40: the late description " + inside(f, from));
                    require(last.billing().billingKey().equals(payer(f, mode, guests ? guest : f.owner)),
                            "40: " + mode + ", " + turn + ": the late description bills the payer of its command");
                    require(AutonomyCommandsSelfTest.recentCalls(f) == counted + (turn.equals("guest") ? 0 : 1),
                            "40: " + turn + ": the late description counts for its run");
                } finally {
                    busy.countDown();
                }
            }
        }
    }

    /** A run that was accepted with autonomy off takes the current payer, as before this plan. */
    static void aRunFromBeforeTheSwitchIsBilledAsBefore() throws Exception {
        try (var f = stage()) {
            payer(Player2PayerMode.PROMPTER_PAYS);
            var guest = AutonomyCommandsSelfTest.guest(f);
            AutonomyCommandsSelfTest.switchTo(f, false);
            int from = begin(f, "guest", guest);
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), true);
            AutonomyCommandsSelfTest.asks(f, f.owner, "how are you?", EMPTY);
            finish(f);
            var payers = insideCalls(f, from).stream().map(call -> call.billing().billingKey()).toList();
            String owner = f.owner.id.toString();
            require(payers.equals(List.of(guest.id.toString(), owner, owner, owner, owner)), "40: autonomy off stays as it was "
                    + payers.stream().map(owner::equals).toList());
        }
    }

    /** The payer rejoins (a new player object), or leaves: then nobody can be billed and the work goes on without a model. */
    static void thePayerRejoinsOrLeaves() throws Exception {
        for (boolean rejoins : new boolean[]{true, false}) {
            try (var f = stage()) {
                payer(Player2PayerMode.PROMPTER_PAYS);
                var guest = AutonomyCommandsSelfTest.guest(f);
                int from = begin(f, "guest", guest);
                f.server.people.online.removeIf(player -> player == guest);
                AutonomyFixture.Person back = null;
                if (rejoins) {
                    back = AutonomyFixture.allocate(AutonomyFixture.Person.class);
                    back.world = guest.world;
                    back.id = guest.id;
                    back.name = guest.name;
                    back.lines = guest.lines;
                    AutonomyFixture.position(back);
                    f.server.people.online.add(back);
                }
                finish(f);
                var calls = insideCalls(f, from);
                for (var call : calls.subList(1, calls.size())) {
                    require(rejoins ? call.billing().onlinePayer() == back : call.billing().billingKey() == null,
                            "40: the " + kind(call.body()) + (rejoins ? " goes to the player as they are now" : " bills nobody"));
                }
                require(log(f).get(0).startsWith(TWO_PLANS), "40: " + log(f).get(0));
                if (rejoins) require(calls.size() == ALL.size(), "40: after a rejoin all calls are sent");
            }
        }
    }

    // ---- The stage ----

    /** The companion stands at an empty chest with signs in its bag, and every model text is switched on. */
    private static AutonomyFixture stage() throws Exception {
        var f = new AutonomyFixture();
        try {
            AutonomyCommandsSelfTest.meet(f);
            AutonomyCommandsSelfTest.Probe.register(f);
            set(f.controller.getModSettings(), "agenticLabelUseModelText", true);
            f.body.inventory.setItem(0, new ItemStack(Items.OAK_SIGN, 4));
            AutonomyCommandsSelfTest.moveTo(f, CHEST.getX(), CHEST.getY(), CHEST.getZ());
            f.placeChest(CHEST);
            f.transport.answers = body -> switch (kind(body)) {
                case "plan" -> PLAN;
                case "sign" -> "Dirt";
                case "waypoint" -> "A chest for dirt.";
                default -> null;
            };
            return f;
        } catch (Exception | AssertionError failure) {
            f.close();
            throw failure;
        }
    }

    /** Which call inside a command this is, or "turn". */
    private static String kind(JsonObject body) {
        String system = body.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString();
        return system.startsWith(AgenticPlannerPrompt.systemPrompt().substring(0, 60)) ? "plan"
                : system.startsWith("You write very short Minecraft storage-chest sign labels") ? "sign"
                : system.startsWith(WaypointIngestionPrompt.systemPrompt()) ? "waypoint" : "turn";
    }

    private static List<OfflineChatService.CapturedRequest> insideCalls(AutonomyFixture f, int from) {
        var all = f.chats();
        return all.subList(from, all.size()).stream().filter(call -> !kind(call.body()).equals("turn")).toList();
    }

    private static List<String> inside(AutonomyFixture f, int from) {
        return insideCalls(f, from).stream().map(call -> kind(call.body())).toList();
    }

    /** Own instant commands until this many calls are in the window. */
    private static void use(AutonomyFixture f, int calls) throws Exception {
        // Own decisions of two calls each (round 5), then single counted calls to reach the number exactly.
        for (int i = 0; AutonomyCommandsSelfTest.recentCalls(f) + AutonomyPulse.OWN_DECISION_CALLS <= calls; i++) {
            f.transport.script(command("probe clean " + i), false);
            f.advanceToRequest(f.chats().size());
            f.settle();
            f.conversation.clearTtsCooldown();
        }
        while (AutonomyCommandsSelfTest.recentCalls(f) < calls) {
            require(f.pulse().tryCountCall(f.server.ticks), "18: one more counted call");
        }
        require(AutonomyCommandsSelfTest.recentCalls(f) == calls, "18: " + calls + " calls are used");
    }

    /** The command line in a turn of this kind, up to the request for its first plan; returns the index of that turn. */
    private static int begin(AutonomyFixture f, String turn, AutonomyFixture.Person guest) throws Exception {
        if (turn.equals("guest's next step")) AutonomyCommandsSelfTest.asks(f, guest, "store the dirt", command("probe clean"));
        int from = f.chats().size();
        switch (turn) {
            case "own" -> AutonomyCommandsSelfTest.turn(f, true, command(TWO_PLANS));
            case "owner" -> AutonomyCommandsSelfTest.asks(f, f.owner, "store the dirt", command(TWO_PLANS));
            case "guest" -> AutonomyCommandsSelfTest.asks(f, guest, "store the dirt", command(TWO_PLANS));
            default -> {
                f.transport.script(command(TWO_PLANS), false);
                f.advanceToRequest(from);
                f.settle();
                f.conversation.clearTtsCooldown();
            }
        }
        await(() -> inside(f, from).equals(List.of("plan")), "40: the first plan of " + turn);
        return from;
    }

    private static void payer(Player2PayerMode mode) {
        var config = Player2ServerConfigHolder.copyCurrent();
        config.setPayerMode(mode);
        require(Player2ServerConfigHolder.setAndSaveChecked(config), "payer config");
    }

    private static String payer(AutonomyFixture f, Player2PayerMode mode, AutonomyFixture.Person asked) {
        return (mode == Player2PayerMode.OWNER_PAYS_ALL ? f.owner : asked).id.toString();
    }

    private static void finish(AutonomyFixture f) throws Exception {
        work(f, true);
    }

    /** Tick by tick to the end of the command. Each tick waits for the workers, so the calls keep one order. */
    private static void work(AutonomyFixture f, boolean describe) throws Exception {
        for (int i = 0; i < 600; i++) {
            idle(describe);
            f.server.drain();
            if (log(f).stream().noneMatch(line -> line.startsWith("agentic") && line.contains("RUNNING"))) {
                idle(describe);
                f.server.drain();
                return;
            }
            f.ticks(1);
        }
        throw new AssertionError("the command never ended: " + log(f) + " " + f.controller.getUserTaskChain().getCurrentTask());
    }

    private static void idle(boolean describe) throws Exception {
        List<ExecutorService> workers = new ArrayList<>(List.of(worker(AgenticPlannerService.class, "PLANNER_EXECUTOR")));
        if (describe) workers.add(worker(WaypointIngestionService.class, "INGESTION_EXECUTOR"));
        for (var worker : workers) worker.submit(() -> { }).get(30, TimeUnit.SECONDS);
    }

    private static ExecutorService worker(Class<?> owner, String name) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return (ExecutorService) field.get(null);
    }
}
