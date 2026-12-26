package com.player2.playerengine.player2api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.commands.GetGiveFollowUpFixture;
import com.player2.playerengine.commands.GetGiveFollowUpFixture.GetOutcome;
import com.player2.playerengine.commands.GetGiveFollowUpFixture.World;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.retrieval.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * M1 OFFLINE evidence: a "get it for me" request ends with {@code give} to the player who asked. Runs the
 * production retrieval, prompt rendering and request envelope for the offered commands; the production
 * command executor, argument parsers, {@code GetCommand.call}/{@code onGetComplete} and {@code GiveCommand.call}
 * (only world lookups, the tracked task run and the adapter's last execution are scripted); the production turn
 * slice selector for who asked; and the production {@link AgentConversationData#onCommandFinish} formatting for
 * the feedback the AI receives. {@code requesterRoundTrip} chains the production turn start, frozen command
 * dispatch, captured completion callback, tagged feedback and next turn with the real requester lookup. The AI's
 * choices are scripted, so this is not evidence of the real model's behaviour (that is checked later in game).
 */
public final class GetGiveFollowUpSelfTest {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final int TOP_K = 12;
    private static final String FOR_PLAYER = "hey ellie get me 3 logs";
    private static final String FOR_ITSELF = "get yourself 3 logs for your own tools";
    private static final List<String> BRING_PROBES = List.of("bring me 3 logs", "hand me a sword");
    private static final String OWNER = "player1";
    private static final String OTHER_PLAYER = "Alex";
    private static final Set<String> BOTH_LOADED = Set.of(OWNER, OTHER_PLAYER);
    private static final Pattern GIVE_LINE = Pattern.compile("`(give [^`]+)`");
    private static final String NOT_NEARBY_KEY = "message.playerengine.give.recipient_not_nearby";

    private GetGiveFollowUpSelfTest() {}

    public static void main(String[] args) throws Exception {
        require(Boolean.getBoolean("playerengine.selftest.offline"), "Offline transport fence is required");
        Path output = args.length == 2 && "--report".equals(args[0])
                ? Path.of(args[1]) : Path.of("common/build/reports/m1-get-give/report.json");
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var config = Player2ServerConfigHolder.get();
        boolean priorDeep = config.isEnableDeepCheckRephrase();
        String priorCompact = System.getProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
        List<String> failures = new ArrayList<>();
        JsonObject report = new JsonObject();
        report.addProperty("label", "OFFLINE evidence (scripted task outcomes and AI choices; no model call)");
        try {
            config.setEnableDeepCheckRephrase(false);
            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, "true");
            CommandExecutor live = RagPromptStateTransitionSelfTest.liveCommands();
            ToolMetadataRegistry registry = ToolMetadataRegistry.create(SeedToolMetadata.retrievable());
            report.add("companionRule", companionRule(live, failures));
            JsonObject forPlayer = offered(FOR_PLAYER, registry, live);
            check(failures, forPlayer.get("getOffered").getAsBoolean() && forPlayer.get("giveOffered").getAsBoolean()
                    && forPlayer.get("giveOfferedOnFeedbackTurn").getAsBoolean(),
                    "get me 3 logs: get and give must be offered on the request and feedback turns");
            String giveBlock = forPlayer.get("giveBlock").getAsString();
            // The full-list fallback carries only description/syntax; a shortlist also carries seeded examples.
            check(failures, giveBlock.contains("the username comes first") && !giveBlock.contains("give iron_ingot 10 Steve")
                            && (!giveBlock.contains("examples:") || giveBlock.contains("give Steve iron_ingot 10")),
                    "transmitted give text must put the username first");
            report.add("offeredForPlayer", forPlayer);
            JsonObject forItself = offered(FOR_ITSELF, registry, live);
            check(failures, forItself.get("getOffered").getAsBoolean(), "collect-for-itself control must offer get");
            report.add("offeredForItselfControl", forItself);
            JsonArray bring = new JsonArray();
            for (String probe : BRING_PROBES) {
                JsonObject row = offered(probe, registry, live);
                check(failures, row.get("getOffered").getAsBoolean() && row.get("giveOffered").getAsBoolean()
                                && row.get("getOfferedOnFeedbackTurn").getAsBoolean(),
                        probe + ": get and give must both be offered");
                bring.add(row);
            }
            report.add("offeredBringProbes", bring);
            report.add("giveExamples", giveExamples(registry, failures));
            report.add("turnRequester", turnRequester(failures));
            report.add("requesterRoundTrip", requesterRoundTrip(failures));
            report.add("scenarios", scenarios(failures));
            report.add("defaultRecipient", defaultRecipient(failures));
        } finally {
            config.setEnableDeepCheckRephrase(priorDeep);
            if (priorCompact == null) System.clearProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
            else System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, priorCompact);
        }
        report.add("failures", JSON.toJsonTree(failures));
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.writeString(output, JSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        System.out.println("GetGiveFollowUpSelfTest (OFFLINE) failures=" + failures.size() + " report=" + output);
        require(failures.isEmpty(), "GetGiveFollowUpSelfTest failed: " + failures);
        System.out.println("GetGiveFollowUpSelfTest passed");
    }

    /** The renderer pairs get and give both ways, and adds neither to other commands. */
    private static JsonObject companionRule(CommandExecutor live, List<String> failures) {
        JsonObject out = new JsonObject();
        Set<String> withGet = RagPromptBuilder.renderValidCommands(null, List.of(new RetrievalHit("get", 1, 1, 1)),
                live, RagPromptBuilder.ALWAYS_INCLUDE_IDS).toolIds();
        Set<String> withoutGet = RagPromptBuilder.renderValidCommands(null,
                List.of(new RetrievalHit("deposit", 1, 1, 1)), live, RagPromptBuilder.ALWAYS_INCLUDE_IDS).toolIds();
        Set<String> giveOnly = RagPromptBuilder.renderValidCommands(null, List.of(new RetrievalHit("give", 1, 1, 1)),
                live, RagPromptBuilder.ALWAYS_INCLUDE_IDS).toolIds();
        check(failures, withGet.contains("give"), "a rendered get must bring give");
        check(failures, !withoutGet.contains("give") && !withoutGet.contains("get"),
                "give/get must not be added to unrelated commands");
        check(failures, giveOnly.contains("get"), "a rendered give must bring get (bring me / hand me)");
        out.add("hitsGet", JSON.toJsonTree(new TreeSet<>(withGet)));
        out.add("hitsDeposit", JSON.toJsonTree(new TreeSet<>(withoutGet)));
        out.add("hitsGive", JSON.toJsonTree(new TreeSet<>(giveOnly)));
        return out;
    }

    /** Commands the AI is offered for {@code query}: request turn and the cached feedback turn. */
    private static JsonObject offered(String query, ToolMetadataRegistry registry, CommandExecutor executor) {
        RetrievalTurnSnapshot turn = RetrievalTurnSnapshot.available(new UUID(0, 1088), "en_us", "en_us",
                RetrievalPromptCacheKey.EMPTY_HASH, CanonicalCommandContracts.canonicalCommandSetHash(), 0, false);
        ComposedToolRetriever retriever = new ComposedToolRetriever(ToolRetriever.buildInMemory(registry), null, null, turn);
        RetrievalResult result = retriever.retrieveWithConfidence(
                query, TOP_K, null, RetrievalConfidenceThresholds.defaults(), turn);
        RagPromptStateTransition state = RagPromptStateTransition.fromActiveResult(
                result, true, CanonicalCommandContracts.expectedLiveIds(), Set.of(), "m1_probe").render(registry, executor);
        String transmitted = transmitted(query, state);
        Set<String> exposed = commandIds(transmitted);
        require(exposed.equals(state.activePromptToolIds()), "rendered authority differs from transmitted commands");
        // The get completion turn has no user message: production reuses the cached shortlist.
        RagPromptStateTransition feedbackTurn = RagPromptStateTransition.fromCache(state.cachedRetrievalHits(),
                state.cachedValidCommandsBlock(), state.cachedPromptIdHash(), true, Set.of(), "cached_shortlist")
                .render(registry, executor);
        JsonObject out = new JsonObject();
        out.addProperty("query", query);
        out.add("hits", JSON.toJsonTree(result.hits().stream()
                .map(hit -> hit.toolId() + ":" + hit.score()).collect(Collectors.toList())));
        out.addProperty("weak", result.confidence().weak());
        out.addProperty("promptMode", state.mode().name());
        out.add("offeredCommands", JSON.toJsonTree(exposed));
        out.addProperty("getOffered", exposed.contains("get"));
        out.addProperty("giveOffered", exposed.contains("give"));
        out.addProperty("feedbackTurnMode", feedbackTurn.mode().name());
        out.addProperty("getOfferedOnFeedbackTurn", feedbackTurn.activePromptToolIds().contains("get"));
        out.addProperty("giveOfferedOnFeedbackTurn", feedbackTurn.activePromptToolIds().contains("give"));
        out.addProperty("getBlock", String.valueOf(commandBlock(transmitted, "get")));
        out.addProperty("giveBlock", String.valueOf(commandBlock(transmitted, "give")));
        return out;
    }

    /** The final request envelope the model receives, as in the frozen replay runner. */
    private static String transmitted(String query, RagPromptStateTransition state) {
        Character character = new Character("m1", "Ellie", "Ellie", "Hello", "Direct and helpful.", "", new String[0]);
        ConversationHistory history = new ConversationHistory(Prompts.getAINPCSystemPromptNoCommandsBlock(character, OWNER));
        history.addUserMessage(query, null);
        ConversationHistory wrapped = history.copyThenWrapLatestWithStatus(
                "{}", "{}", null, Optional.empty(), Optional.of(state.pendingValidCommandsBlock()),
                Optional.empty(), Optional.empty(), Optional.empty(), state.fullCatalog());
        JsonArray request = wrapped.getCappedMessages("offline M1 get/give probe");
        require(LogEgressGuard.retainsCommandBlock(request, state.pendingValidCommandsBlock()),
                "final message envelope lost commands");
        JsonObject tail = JsonParser.parseString(request.get(request.size() - 1).getAsJsonObject()
                .get("content").getAsString()).getAsJsonObject();
        return tail.get("validCommands").getAsString();
    }

    /** Every seeded give example parses with the username first through the real call(). */
    private static JsonArray giveExamples(ToolMetadataRegistry registry, List<String> failures) throws Exception {
        JsonArray out = new JsonArray();
        List<String> examples = new ArrayList<>(registry.getDocument("give").examples());
        examples.add("give iron_ingot 10 Steve");
        Set<String> loaded = new TreeSet<>(BOTH_LOADED);
        examples.forEach(example -> loaded.add(example.split(" ")[1]));
        for (String example : examples) {
            List<String> deliveries = new ArrayList<>();
            Outcome outcome = execute(example, GetGiveFollowUpFixture.recordingGive(
                    world(null, loaded, OWNER), deliveries, new ArrayList<>()));
            boolean seeded = !"give iron_ingot 10 Steve".equals(example);
            JsonObject row = new JsonObject();
            row.addProperty("line", example);
            row.addProperty("seeded", seeded);
            row.addProperty("parsed", deliveries.isEmpty() ? null : deliveries.get(0));
            row.addProperty("error", outcome.error);
            out.add(row);
            String firstArg = example.split(" ")[1];
            if (seeded) {
                check(failures, deliveries.size() == 1 && deliveries.get(0).startsWith(firstArg + " "),
                        "seeded give example must parse with the username first: " + example);
            } else {
                check(failures, deliveries.isEmpty() && outcome.error != null,
                        "the old player-last example must be rejected by the live parser");
            }
        }
        return out;
    }

    /**
     * Who asked, per turn, through the production slice selector: a player's message names them, command
     * feedback carries its command's separate requester, and a turn no player started names nobody, even when
     * its relay/billing origin (or the chain initiator) is an earlier requester.
     */
    private static JsonArray turnRequester(List<String> failures) {
        JsonArray out = new JsonArray();
        String getFeedback = "Command feedback: @get log 3 finished running.";
        Object[][] cases = {
                {"player message", new Event.UserMessage(FOR_PLAYER, OTHER_PLAYER), null, OTHER_PLAYER},
                {"get feedback tagged with its requester",
                        Event.InfoMessage.commandFeedbackTagged(getFeedback, OTHER_PLAYER, OTHER_PLAYER),
                        OWNER, OTHER_PLAYER},
                {"system-only command feedback relayed by an earlier requester",
                        Event.InfoMessage.commandFeedbackTagged(getFeedback, OTHER_PLAYER, null), OTHER_PLAYER, null},
                {"relay-only origin tag (no requester)", Event.InfoMessage.originTagged("Enchanting offer.", OTHER_PLAYER),
                        OTHER_PLAYER, null},
                {"untagged system note after an earlier request", new Event.InfoMessage("It is getting dark."),
                        OTHER_PLAYER, null},
                {"tagged note with no player", Event.InfoMessage.originTagged("Idle reminder.", null), OTHER_PLAYER, null}};
        for (Object[] c : cases) {
            Deque<Event> queue = new ArrayDeque<>(List.of((Event) c[1]));
            AgentConversationData.DispatchSlice slice = AgentConversationData.selectDispatchSlice(queue, (String) c[2]);
            String requester = AgentConversationData.turnRequester(slice);
            JsonObject row = new JsonObject();
            row.addProperty("case", (String) c[0]);
            row.addProperty("earlierChainInitiator", (String) c[2]);
            row.addProperty("relayInitiator", slice.relayInitiator());
            row.addProperty("turnRequester", requester);
            out.add(row);
            check(failures, java.util.Objects.equals(requester, c[3]), "turn requester: " + c[0]);
        }
        return out;
    }

    private static JsonArray scenarios(List<String> failures) throws Exception {
        JsonArray out = new JsonArray();
        World ownerAsks = world(OWNER, BOTH_LOADED, OWNER);
        World alexAsks = world(OTHER_PLAYER, BOTH_LOADED, OWNER);
        World alexLeft = world(OTHER_PLAYER, Set.of(OWNER), OWNER);
        // The incident: the owner asks for logs for themselves.
        out.add(scenario("owner_get_me_3_logs_success", FOR_PLAYER, "get log 3", ownerAsks, GetOutcome.SUCCESS,
                "suggested", ownerAsks, OWNER, failures));
        // The right player: a non-owner asks; the hand-over names them, not the owner.
        out.add(scenario("non_owner_get_me_3_logs_success", FOR_PLAYER, "get log 3", alexAsks, GetOutcome.SUCCESS,
                "suggested", alexAsks, OTHER_PLAYER, failures));
        out.add(scenario("non_owner_get_me_3_logs_partial", FOR_PLAYER, "get log 3", alexAsks, GetOutcome.PARTIAL,
                "give Alex log 2", alexAsks, OTHER_PLAYER, failures));
        out.add(scenario("non_owner_get_me_3_logs_failed", FOR_PLAYER, "get log 3", alexAsks, GetOutcome.FAILURE,
                null, null, null, failures));
        out.add(scenario("non_owner_get_me_3_logs_cancelled", FOR_PLAYER, "get log 3", alexAsks, GetOutcome.CANCELLED,
                null, null, null, failures));
        // A creation note alone (sign species substitution) is a full success, not a partial one.
        out.add(scenario("non_owner_get_sign_substituted", "get me an oak sign", "get oak_sign 1", alexAsks,
                GetOutcome.SUBSTITUTED, "give Alex spruce_sign 1", alexAsks, OTHER_PLAYER, failures));
        // The requester logs off before the hand-over: omitted and explicit username both keep the items.
        out.add(scenario("non_owner_left_then_give_without_username", FOR_PLAYER, "get log 3", alexAsks,
                GetOutcome.SUCCESS, "give log 3", alexLeft, null, failures));
        out.add(scenario("non_owner_left_then_give_named", FOR_PLAYER, "get log 3", alexAsks,
                GetOutcome.SUCCESS, "give Alex log 3", alexLeft, null, failures));
        // Control: the companion collects for itself; the scripted AI keeps the logs.
        out.add(scenario("collect_for_itself_control", FOR_ITSELF, "get log 3", ownerAsks, GetOutcome.SUCCESS,
                null, null, null, failures));
        return out;
    }

    /**
     * {@code aiGive} scripts the AI's next line ("suggested" follows the feedback's give line; null issues no
     * give); it runs in {@code giveWorld}. {@code expectedRecipient} null with a give asserts non-delivery.
     */
    private static JsonObject scenario(String id, String request, String getLine, World getWorld, GetOutcome outcome,
                                       String aiGive, World giveWorld, String expectedRecipient,
                                       List<String> failures) throws Exception {
        List<String> playerLines = new ArrayList<>();
        String requester = getWorld.requester();
        Outcome get = execute(getLine, GetGiveFollowUpFixture.scriptedGet(getWorld, outcome, playerLines));
        String feedback = feedback("@" + getLine, get);
        JsonObject row = new JsonObject();
        row.addProperty("id", id);
        row.addProperty("request", "User Message: [" + requester + "]: " + request);
        row.addProperty("aiCommand", getLine);
        row.addProperty("getOutcome", outcome.name());
        row.add("playerChatLines", JSON.toJsonTree(playerLines));
        row.addProperty("feedbackToAi", feedback);
        Matcher give = GIVE_LINE.matcher(feedback);
        String suggested = give.find() ? give.group(1) : null;
        row.addProperty("suggestedGiveLine", suggested);
        boolean itselfClause = feedback.contains("if you gathered it for your own use, keep it");
        switch (outcome) {
            case SUCCESS -> {
                check(failures, feedback.startsWith("Command feedback: @" + getLine + " finished running. Result: log x3 obtained")
                        && feedback.contains("nothing was handed to anyone") && itselfClause,
                        id + ": success feedback must say the logs are only in the NPC inventory");
                check(failures, ("give " + requester + " log 3").equals(suggested),
                        id + ": success feedback must name the requester's give line");
                check(failures, playerLines.isEmpty(), id + ": a clean success adds no player line");
            }
            case PARTIAL -> {
                check(failures, feedback.contains("finished running, but: " + GetGiveFollowUpFixture.PARTIAL_REASON)
                        && feedback.contains("give only what you actually have")
                        && ("give " + requester + " <item> <count>").equals(suggested),
                        id + ": partial feedback must keep the reason and the requester's give template");
                check(failures, playerLines.equals(List.of("message.playerengine.get.incomplete[]")),
                        id + ": the player reads in their language that something is missing: " + playerLines);
            }
            case SUBSTITUTED -> {
                check(failures, feedback.contains("finished running, but: " + GetGiveFollowUpFixture.SUBSTITUTION_NOTE)
                        && feedback.contains("the result is now in your own inventory") && itselfClause
                        && !feedback.contains("partial") && !feedback.contains("give only what you actually have")
                        && ("give " + requester + " <item> <count>").equals(suggested),
                        id + ": a creation note alone must carry the success text, not the partial text");
                check(failures, playerLines.isEmpty(),
                        id + ": the player got the substitution note when the crafting started: " + playerLines);
            }
            case FAILURE -> {
                check(failures, feedback.equals("Command feedback: @" + getLine + " FAILED. The error was "
                                + GetGiveFollowUpFixture.FAILURE_REASON + ".") && suggested == null,
                        id + ": failure feedback must be unchanged and must not suggest a give");
                check(failures, playerLines.equals(List.of("message.playerengine.get.failed[]")),
                        id + ": the player reads in their language that it failed: " + playerLines);
            }
            case CANCELLED -> check(failures, feedback.startsWith("Command feedback: @" + getLine + " finished running.")
                            && !feedback.contains("obtained") && !feedback.contains("in your own inventory")
                            && suggested == null && playerLines.isEmpty(),
                    id + ": a stopped get must not claim items or suggest a give");
        }
        List<String> deliveries = new ArrayList<>();
        if (aiGive != null) {
            // Scripted AI choice, run through the real GiveCommand.call in the hand-over world.
            String line = "suggested".equals(aiGive) ? suggested : aiGive;
            List<String> giveLines = new ArrayList<>();
            Outcome given = execute(line, GetGiveFollowUpFixture.recordingGive(giveWorld, deliveries, giveLines));
            String giveFeedback = feedback("@" + line, given);
            row.addProperty("scriptedAiGive", line);
            row.add("loadedAtGive", JSON.toJsonTree(new TreeSet<>(giveWorld.loaded())));
            row.add("givePlayerChatLines", JSON.toJsonTree(giveLines));
            row.addProperty("giveFeedbackToAi", giveFeedback);
            if (expectedRecipient != null) {
                check(failures, deliveries.size() == 1 && deliveries.get(0).startsWith(expectedRecipient + " "),
                        id + ": the give must go to " + expectedRecipient);
            } else {
                check(failures, deliveries.isEmpty(), id + ": nothing may be delivered (not to the owner either)");
                check(failures, giveFeedback.startsWith("Command feedback: @" + line + " FAILED. The error was give did not deliver: "
                                + requester + " is not nearby") && !giveFeedback.contains("completed"),
                        id + ": the AI must be told the give did not deliver");
                check(failures, giveLines.size() == 1 && giveLines.get(0).startsWith(NOT_NEARBY_KEY + "[" + requester + ", log]"),
                        id + ": the player must get the keyed non-delivery line");
            }
        }
        row.add("deliveries", JSON.toJsonTree(deliveries));
        return row;
    }

    /** Omitted usernames go to the player who asked (online or not), the owner only when nobody asked. */
    private static JsonArray defaultRecipient(List<String> failures) throws Exception {
        JsonArray out = new JsonArray();
        Object[][] cases = {
                {"requester non-owner loaded", OTHER_PLAYER, BOTH_LOADED, OWNER, OTHER_PLAYER},
                {"requester non-owner not loaded", OTHER_PLAYER, Set.of(OWNER), OWNER, null},
                {"no requester", null, BOTH_LOADED, OWNER, OWNER},
                {"requester owner", OWNER, Set.of(OWNER), OWNER, OWNER},
                {"no requester and no owner", null, BOTH_LOADED, null, null}};
        for (Object[] c : cases) {
            @SuppressWarnings("unchecked") Set<String> loaded = (Set<String>) c[2];
            List<String> deliveries = new ArrayList<>();
            List<String> playerLines = new ArrayList<>();
            Outcome outcome = execute("give log 3", GetGiveFollowUpFixture.recordingGive(
                    world((String) c[1], loaded, (String) c[3]), deliveries, playerLines));
            JsonObject row = new JsonObject();
            row.addProperty("case", (String) c[0]);
            row.addProperty("line", "give log 3");
            row.addProperty("delivered", deliveries.isEmpty() ? null : deliveries.get(0));
            row.addProperty("error", outcome.error);
            row.add("playerChatLines", JSON.toJsonTree(playerLines));
            out.add(row);
            if (c[4] != null) {
                check(failures, deliveries.equals(List.of(c[4] + " log 3")), "default recipient: " + c[0]);
            } else {
                check(failures, deliveries.isEmpty() && outcome.error != null, "default recipient must not deliver: " + c[0]);
            }
        }
        return out;
    }

    private record Outcome(boolean finished, String note, String error) {}

    /** Runs one line through the production command executor with the given command registered. */
    private static Outcome execute(String line, Command command) throws CommandException {
        CommandExecutor executor = new CommandExecutor(null) {
            @Override public String getCommandPrefix() { return "@"; }
        };
        executor.registerNewCommand(command);
        AtomicReference<Outcome> result = new AtomicReference<>();
        executor.execute("@" + line, () -> { },
                () -> result.compareAndSet(null, new Outcome(true, null, null)),
                note -> result.compareAndSet(null, new Outcome(true, note, null)),
                error -> result.compareAndSet(null, new Outcome(false, null, error.getMessage())));
        require(result.get() != null, "command did not resolve synchronously: " + line);
        return result.get();
    }

    /** The InfoMessage the production conversation queues for the AI after this command outcome. */
    private static String feedback(String label, Outcome outcome) throws Exception {
        AgentConversationData data = detachedConversation();
        data.onCommandFinish(outcome.finished
                ? new CommandExecutionStopReason.Finished(label, outcome.note)
                : new CommandExecutionStopReason.Error(label, outcome.error));
        Deque<Event> queue = queue(data);
        require(queue.size() == 1 && queue.peekLast() instanceof Event.InfoMessage, "expected one feedback message");
        return ((Event.InfoMessage) queue.peekLast()).message();
    }

    /** A fixture world whose bot conversation has {@code requester} frozen as the running line's requester. */
    private static World world(String requester, Set<String> loaded, String owner) {
        AgentConversationData data = detachedConversation();
        data.setCommandRequester(requester);
        return new World(data, loaded, owner);
    }

    private static AgentConversationData detachedConversation() {
        return new AgentConversationData(null) {
            @Override public UUID getUUID() { return new UUID(0, 1088); }
            @Override public String getName() { return "m1-fixture"; }
        };
    }

    @SuppressWarnings("unchecked")
    private static Deque<Event> queue(AgentConversationData data) throws ReflectiveOperationException {
        Field field = AgentConversationData.class.getDeclaredField("eventQueue");
        field.setAccessible(true);
        return (Deque<Event>) field.get(data);
    }

    // --- N1: the requester across the production turn -> dispatch -> callback -> feedback -> next turn path ---

    private static final String RELEASED = "m1 fixture: model turn answered";
    private static final String PARSE_FAILURE =
            com.player2.playerengine.player2api.utils.LlmJsonParseException.SENTINEL + ": model reply was not valid JSON";
    private static final String SYSTEM_NOTE = "It is getting dark.";

    private interface CommandFactory {
        Command create(World world) throws CommandException;
    }

    private record Turn(JsonObject row, AgentConversationData.ModelCommandDispatch dispatch) {}

    /**
     * One production turn: {@code beginTurn} selects and freezes the head slice, {@code updateChainInitiator}
     * runs as in {@code process()}, the AI's scripted {@code line} (null: no command) is dispatched like
     * {@code AgentSideEffects.onModelCommandListGenerated} (frozen dispatch, requester set right before the line
     * runs, terminal outcome to the captured callback) through the production executor and the real
     * {@code call()}, and the turn is released by {@code release} on the production model-error path.
     */
    private static Turn productionTurn(AgentConversationData data, String step, String line, CommandFactory command,
                                       String release) throws Exception {
        AgentConversationData.TurnStart turn = data.beginTurn();
        require(turn != null, step + ": no turn to start");
        data.updateChainInitiator(turn.slice());
        JsonObject row = new JsonObject();
        row.addProperty("step", step);
        row.addProperty("turnEvents", turn.events().toString());
        row.addProperty("relayOrigin", turn.origin().username());
        row.addProperty("turnRequester", turn.origin().requester());
        AgentConversationData.ModelCommandDispatch dispatch = null;
        if (line != null) {
            dispatch = data.captureModelCommandDispatch();
            data.setCommandRequester(dispatch.requester());
            Outcome outcome = execute(line, command.create(new World(data, BOTH_LOADED, OWNER)));
            dispatch.callback().accept(outcome.finished
                    ? new CommandExecutionStopReason.Finished("@" + line, outcome.note)
                    : new CommandExecutionStopReason.Error("@" + line, outcome.error));
            row.addProperty("aiCommand", line);
            row.addProperty("dispatchRequester", dispatch.requester());
        }
        data.handleModelErrorForTurn(turn.ticket(), turn.origin(), release, ignored -> { });
        Event head = queue(data).peekFirst();
        if (head instanceof Event.InfoMessage info) {
            row.addProperty("queuedForNextTurn", info.message());
            row.addProperty("queuedRelayOrigin", info.dispatchOriginUsername());
            row.addProperty("queuedRequester", info.commandRequester());
        }
        return new Turn(row, dispatch);
    }

    private static CommandFactory get(GetOutcome outcome) {
        return world -> GetGiveFollowUpFixture.scriptedGet(world, outcome, new ArrayList<>());
    }

    private static CommandFactory give(List<String> deliveries) {
        return world -> GetGiveFollowUpFixture.recordingGive(world, deliveries, new ArrayList<>());
    }

    private static JsonObject roundTripCase(String id, JsonArray steps, List<String> deliveries) {
        JsonObject row = new JsonObject();
        row.addProperty("id", id);
        row.add("turns", steps);
        row.add("deliveries", JSON.toJsonTree(deliveries));
        return row;
    }

    private static String str(JsonObject row, String key) {
        return row.has(key) && !row.get(key).isJsonNull() ? row.get(key).getAsString() : null;
    }

    /**
     * Reviewer N1: the requester stays the player of the turn that issued each command, apart from the relay
     * origin, across completion, error, retry and stop, with no requester lookup replaced.
     */
    private static JsonArray requesterRoundTrip(List<String> failures) throws Exception {
        JsonArray out = new JsonArray();
        String ownerGive = OWNER + " log 3";
        String alexGive = OTHER_PLAYER + " log 3";

        // 1. Alex spoke earlier; a system-only turn's command and its feedback must not bring Alex back.
        {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage("hi ellie", OTHER_PLAYER));
            steps.add(productionTurn(data, "Alex speaks; the AI only answers", null, null, RELEASED).row());
            data.onEvent(new Event.InfoMessage(SYSTEM_NOTE));
            JsonObject system = productionTurn(data, "system-only turn issues get", "get log 3",
                    get(GetOutcome.SUCCESS), RELEASED).row();
            steps.add(system);
            JsonObject next = productionTurn(data, "get feedback turn issues give without a username", "give log 3",
                    give(deliveries), RELEASED).row();
            steps.add(next);
            check(failures, OTHER_PLAYER.equals(str(system, "relayOrigin")) && str(system, "turnRequester") == null
                            && str(system, "dispatchRequester") == null,
                    "system-only turn: relay keeps Alex, requester is absent");
            check(failures, OTHER_PLAYER.equals(str(system, "queuedRelayOrigin")) && str(system, "queuedRequester") == null
                            && str(system, "queuedForNextTurn") != null
                            && !str(system, "queuedForNextTurn").contains("give " + OTHER_PLAYER),
                    "system-only get feedback: tagged with relay Alex but no requester, no give line for Alex");
            check(failures, str(next, "turnRequester") == null && deliveries.equals(List.of(ownerGive)),
                    "system-only command feedback then give without a username must go to the owner, never Alex");
            out.add(roundTripCase("system_only_command_after_non_owner_spoke", steps, deliveries));
        }

        // 2. A real Alex-origin chain still resolves to Alex; the completion stays one-shot.
        {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage(FOR_PLAYER, OTHER_PLAYER));
            Turn getTurn = productionTurn(data, "Alex asks; the AI issues get", "get log 3", get(GetOutcome.SUCCESS), RELEASED);
            steps.add(getTurn.row());
            JsonObject next = productionTurn(data, "get feedback turn issues give without a username", "give log 3",
                    give(deliveries), RELEASED).row();
            steps.add(next);
            int queued = queue(data).size();
            getTurn.dispatch().callback().accept(new CommandExecutionStopReason.Finished("@get log 3", null));
            check(failures, OTHER_PLAYER.equals(str(getTurn.row(), "queuedRequester"))
                            && String.valueOf(str(getTurn.row(), "queuedForNextTurn")).contains("`give " + OTHER_PLAYER + " log 3`"),
                    "Alex-origin get feedback must carry Alex as requester and name Alex's give line");
            check(failures, OTHER_PLAYER.equals(str(next, "turnRequester")) && deliveries.equals(List.of(alexGive)),
                    "Alex-origin feedback chain: give without a username must go to Alex");
            check(failures, queue(data).size() == queued, "a second completion of the same command must be ignored");
            out.add(roundTripCase("non_owner_origin_feedback_chain", steps, deliveries));
        }

        // 3a. Tagged-null feedback (no relay, no requester) after Alex spoke: owner.
        {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage("hi ellie", OTHER_PLAYER));
            steps.add(productionTurn(data, "Alex speaks; the AI only answers", null, null, RELEASED).row());
            data.onEvent(Event.InfoMessage.originTagged("Command feedback: @deposit finished running.", null));
            JsonObject next = productionTurn(data, "tagged-null feedback turn issues give without a username",
                    "give log 3", give(deliveries), RELEASED).row();
            steps.add(next);
            check(failures, str(next, "turnRequester") == null && deliveries.equals(List.of(ownerGive)),
                    "tagged-null feedback: give without a username must go to the owner");
            out.add(roundTripCase("tagged_null_feedback", steps, deliveries));
        }

        // 3b. Command error, then the retried command: the error feedback keeps Alex.
        {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage(FOR_PLAYER, OTHER_PLAYER));
            JsonObject failed = productionTurn(data, "Alex asks; get fails", "get log 3", get(GetOutcome.FAILURE),
                    RELEASED).row();
            steps.add(failed);
            JsonObject retried = productionTurn(data, "error feedback turn retries get", "get log 3",
                    get(GetOutcome.SUCCESS), RELEASED).row();
            steps.add(retried);
            JsonObject next = productionTurn(data, "get feedback turn issues give without a username", "give log 3",
                    give(deliveries), RELEASED).row();
            steps.add(next);
            check(failures, String.valueOf(str(failed, "queuedForNextTurn")).contains("FAILED")
                            && OTHER_PLAYER.equals(str(failed, "queuedRequester")),
                    "error feedback must carry Alex as requester");
            check(failures, OTHER_PLAYER.equals(str(retried, "turnRequester"))
                            && OTHER_PLAYER.equals(str(retried, "dispatchRequester")),
                    "the retried command must keep Alex as requester");
            check(failures, deliveries.equals(List.of(alexGive)), "error then retry: the give must go to Alex");
            out.add(roundTripCase("error_then_retry", steps, deliveries));
        }

        // 3c. Unparseable AI reply on Alex's turn: the parse-retry turn keeps Alex.
        {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage(FOR_PLAYER, OTHER_PLAYER));
            steps.add(productionTurn(data, "Alex asks; the AI reply cannot be parsed", null, null, PARSE_FAILURE).row());
            JsonObject retry = productionTurn(data, "parse-retry turn issues get", "get log 3",
                    get(GetOutcome.SUCCESS), RELEASED).row();
            steps.add(retry);
            steps.add(productionTurn(data, "get feedback turn issues give without a username", "give log 3",
                    give(deliveries), RELEASED).row());
            check(failures, OTHER_PLAYER.equals(str(retry, "turnRequester")) && deliveries.equals(List.of(alexGive)),
                    "parse retry of Alex's turn must keep Alex as requester");
            out.add(roundTripCase("parse_retry_player_turn", steps, deliveries));
        }

        // 3d. Unparseable AI reply on a system-only turn: the retry turn has no requester.
        {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage("hi ellie", OTHER_PLAYER));
            steps.add(productionTurn(data, "Alex speaks; the AI only answers", null, null, RELEASED).row());
            data.onEvent(new Event.InfoMessage(SYSTEM_NOTE));
            steps.add(productionTurn(data, "system-only turn; the AI reply cannot be parsed", null, null,
                    PARSE_FAILURE).row());
            JsonObject retry = productionTurn(data, "parse-retry turn issues give without a username", "give log 3",
                    give(deliveries), RELEASED).row();
            steps.add(retry);
            check(failures, str(retry, "turnRequester") == null && deliveries.equals(List.of(ownerGive)),
                    "parse retry of a system-only turn must have no requester (owner)");
            out.add(roundTripCase("parse_retry_system_turn", steps, deliveries));
        }

        // 3e/3f. Owner stop and reset while Alex's get runs: the requester and the late completion are dropped.
        for (boolean stop : new boolean[] {true, false}) {
            AgentConversationData data = detachedConversation();
            List<String> deliveries = new ArrayList<>();
            JsonArray steps = new JsonArray();
            data.onEvent(new Event.UserMessage(FOR_PLAYER, OTHER_PLAYER));
            AgentConversationData.TurnStart turn = data.beginTurn();
            data.updateChainInitiator(turn.slice());
            AgentConversationData.ModelCommandDispatch running = data.captureModelCommandDispatch();
            data.setCommandRequester(running.requester());
            boolean heldAlex = OTHER_PLAYER.equals(data.getCommandRequester());
            if (stop) data.cancelPendingModelActionsForOperatorStop();
            else data.resetForClear();
            boolean cleared = data.getCommandRequester() == null;
            running.callback().accept(new CommandExecutionStopReason.Finished("@get log 3", null));
            boolean staleDropped = queue(data).isEmpty();
            JsonObject interrupted = new JsonObject();
            interrupted.addProperty("step", "Alex asks; get is running when " + (stop ? "the owner stops" : "the conversation resets"));
            interrupted.addProperty("requesterHeldWhileRunning", heldAlex);
            interrupted.addProperty("requesterClearedAfter", cleared);
            interrupted.addProperty("lateCompletionDropped", staleDropped);
            steps.add(interrupted);
            data.onEvent(new Event.InfoMessage(SYSTEM_NOTE));
            JsonObject next = productionTurn(data, "later system-only turn issues give without a username", "give log 3",
                    give(deliveries), RELEASED).row();
            steps.add(next);
            check(failures, heldAlex && cleared && staleDropped && str(next, "turnRequester") == null
                            && deliveries.equals(List.of(ownerGive)),
                    (stop ? "owner stop" : "reset") + ": stale requester and late completion must be dropped");
            out.add(roundTripCase(stop ? "owner_stop_while_get_runs" : "reset_while_get_runs", steps, deliveries));
        }
        return out;
    }

    private static Set<String> commandIds(String block) {
        return block.lines().filter(line -> line.matches("[a-z0-9_.-]+: .*"))
                .map(line -> line.substring(0, line.indexOf(':'))).collect(Collectors.toCollection(TreeSet::new));
    }

    private static String commandBlock(String block, String id) {
        StringBuilder out = null;
        for (String line : block.split("\n", -1)) {
            if (line.matches("[a-z0-9_.-]+: .*")) {
                if (out != null) break;
                if (line.startsWith(id + ": ")) out = new StringBuilder();
            }
            if (out != null) out.append(line).append('\n');
        }
        return out == null ? null : out.toString();
    }

    private static void check(List<String> failures, boolean condition, String message) {
        if (!condition) failures.add(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
