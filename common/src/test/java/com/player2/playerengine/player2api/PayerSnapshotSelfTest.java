package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.check;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.withIsolatedRoot;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.writeText;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import com.player2.playerengine.player2api.routing.SuggestionPick;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

/**
 * Decision 5: {@link Player2APIService#sendChatCompletionRequest} captures the billing once and uses that same
 * payer for every payer step: thresholds, the {@code /v1/joules} refresh (account and cache key), the Joules check,
 * the suggestion's settings and patron column, and the completion dispatch. The live billing is changed between
 * capture and refresh. No HTTP and no server: the part-0 seams {@code dispatch}, {@code resolveThresholds} and
 * {@code settingsWorldRoot} are overridden; the real settings reader, Joules cache, budget check and resolver run.
 */
public final class PayerSnapshotSelfTest {
    private static final UUID UUID_A = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final UUID UUID_B = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
    private static final Player2PayerResolution.ApiBillingContext A =
            new Player2PayerResolution.ApiBillingContext(null, "ownerA", UUID_A);
    private static final Player2PayerResolution.ApiBillingContext B =
            new Player2PayerResolution.ApiBillingContext(null, "ownerB", UUID_B);
    private static final String JOULES = "GET /v1/joules";
    private static final String CHAT = "POST /v1/chat/completions";
    private static final String HARD_STOP = "BUDGET_HARD_LIMIT:limit_reached";

    private PayerSnapshotSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("PayerSnapshotSelfTest: all checks passed");
    }

    public static void run() {
        RoutingSelfTestSupport.bootstrap();
        withIsolatedRoot(PayerSnapshotSelfTest::driftBetweenCaptureAndRefresh);
        withIsolatedRoot(PayerSnapshotSelfTest::independentPayerB);
        withIsolatedRoot(PayerSnapshotSelfTest::payerBDenied);
        withIsolatedRoot(PayerSnapshotSelfTest::driftDuringCompletionChangesNothing);
        withIsolatedRoot(PayerSnapshotSelfTest::noServerUsesDefaults);
    }

    /** Case 1: live billing switches from A to B inside the first dispatch (the Joules refresh). */
    private static void driftBetweenCaptureAndRefresh() throws Exception {
        Fixture f = new Fixture();
        f.joules.put(A.billingKey(), "{\"joules\":50000,\"patron_tier\":\"gold\"}");
        f.joules.put(B.billingKey(), "{\"joules\":0,\"patron_tier\":\"\"}");
        f.service.setActiveBillingContext(A);
        f.service.flipToOnFirstDispatch = B;

        f.service.sendChatCompletionRequest(body(), AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);

        check(f.service.calls.equals(List.of(JOULES + " " + A.billingKey(), CHAT + " " + A.billingKey())),
                "the Joules refresh and the completion must both use payer A: " + f.service.calls);
        check(f.service.billingOrFallback() == B, "fixture: live billing really changed to B before the refresh");
        check(JoulesCache.get(A.billingKey()).map(s -> s.joulesDisplay() == 50000 && s.isPatron()).orElse(false),
                "A's own balance and patron tier must be cached under A's key");
        check(JoulesCache.get(B.billingKey()).isEmpty(), "nothing may be cached under B's key");
        check(f.service.thresholdPayers.equals(List.of(A.billingKey())), "thresholds must be resolved for A only");
        SuggestionContext ctx = f.service.onlyContext();
        check(UUID_A.equals(ctx.payerUuid()) && "balance-b".equals(ctx.savedPresetId()) && !ctx.surgeRouting()
                        && ctx.confirmedPatron(),
                "the pick must use A's saved preset, A's surge setting (off) and A's patron status: " + ctx);
        ChatRequestRouting routing = f.service.onlyRouting();
        check("chat-and-personality".equals(routing.featureKey())
                        && "deepseek_v4_pro".equals(routing.suggestedModel())
                        && "deepseek_v3_2".equals(routing.effectiveNonPatronSuggestion()),
                "balance-b patron column for chat, with the non-patron choice kept for a 402 resend: " + routing);
    }

    /** Case 2: payer B on its own (allowed balance, no patron tier): B's settings and the non-patron column. */
    private static void independentPayerB() throws Exception {
        Fixture f = new Fixture();
        f.joules.put(B.billingKey(), "{\"joules\":50000,\"patron_tier\":\"\"}");
        f.service.setActiveBillingContext(B);

        f.service.sendChatCompletionRequest(body(), AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);

        check(f.service.calls.equals(List.of(JOULES + " " + B.billingKey(), CHAT + " " + B.billingKey())),
                "B's request must be billed and refreshed as B: " + f.service.calls);
        SuggestionContext ctx = f.service.onlyContext();
        check(UUID_B.equals(ctx.payerUuid()) && "budget-c".equals(ctx.savedPresetId()) && ctx.surgeRouting()
                        && !ctx.confirmedPatron(),
                "the pick must use B's saved preset (budget-c), surge on and the non-patron column: " + ctx);
        SuggestionPick pick = f.service.picks.get(0);
        check("budget-c".equals(pick.presetId()) && !pick.patronColumn(), "B's preset is the one used: " + pick);
        check("gpt_6_luna".equals(f.service.onlyRouting().suggestedModel()),
                "budget-c non-patron chat choice: " + f.service.onlyRouting());
    }

    /** Case 3: B with a zero balance under a positive hard limit stops before any pick or chat request. */
    private static void payerBDenied() {
        Fixture f = new Fixture();
        f.joules.put(B.billingKey(), "{\"joules\":0,\"patron_tier\":\"\"}");
        f.service.setActiveBillingContext(B);
        String failure = null;
        try {
            f.service.sendChatCompletionRequest(body(), AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);
        } catch (Exception e) {
            failure = e.getMessage();
        }
        check(HARD_STOP.equals(failure), "the existing hard-limit stop must apply: " + failure);
        check(f.service.picks.isEmpty() && f.service.contexts.isEmpty(), "no suggestion is resolved after a denial");
        check(f.service.calls.equals(List.of(JOULES + " " + B.billingKey())),
                "only the Joules refresh may be sent; no chat request: " + f.service.calls);
    }

    /** Case 4: switching the live billing during the completion dispatch changes nothing already decided. */
    private static void driftDuringCompletionChangesNothing() throws Exception {
        Fixture f = new Fixture();
        f.joules.put(A.billingKey(), "{\"joules\":50000,\"patron_tier\":\"gold\"}");
        f.service.setActiveBillingContext(A);
        f.service.flipToOnChatDispatch = B;

        Map<String, JsonElement> reply = f.service.sendChatCompletionRequest(body(), AiTaskClass.DECISION,
                Player2Feature.CHAT_AND_PERSONALITY);

        check(reply.containsKey("choices"), "the completion reply must be returned unchanged");
        check(f.service.calls.equals(List.of(JOULES + " " + A.billingKey(), CHAT + " " + A.billingKey())),
                "every step stays on A: " + f.service.calls);
        check(f.service.thresholdPayers.equals(List.of(A.billingKey())) && JoulesCache.get(B.billingKey()).isEmpty(),
                "no B threshold or Joules lookup after the fact");
        check("deepseek_v4_pro".equals(f.service.onlyRouting().suggestedModel())
                        && UUID_A.equals(f.service.onlyContext().payerUuid()),
                "the routing sent is A's: " + f.service.onlyRouting());
    }

    /** Case 5: no server (null world root): default settings (server default balance-a, surge on). */
    private static void noServerUsesDefaults() throws Exception {
        Fixture f = new Fixture();
        f.service.worldRoot = null;
        f.joules.put(A.billingKey(), "{\"joules\":50000,\"patron_tier\":\"gold\"}");
        f.service.setActiveBillingContext(A);

        f.service.sendChatCompletionRequest(body(), AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);

        SuggestionContext ctx = f.service.onlyContext();
        check(SuggestionContext.SERVER_DEFAULT.equals(ctx.savedPresetId()) && ctx.surgeRouting()
                        && !ctx.settingsUnreadable(),
                "no world root gives the default settings: " + ctx);
        check("balance-a".equals(f.service.picks.get(0).presetId()), "the server default balance-a is used");
        check("deepseek_v3_2".equals(f.service.onlyRouting().suggestedModel()),
                "balance-a chat choice: " + f.service.onlyRouting());
    }

    // ------------------------------------------------------------------------------------------------- fixture

    private static final class Fixture {
        final Map<String, String> joules = new HashMap<>();
        final CapturingService service;

        Fixture() {
            BudgetTracker.resetAll();
            JoulesCache.invalidateAll();
            check(ModelSuggestionStore.reload().state() == ModelSuggestionStore.State.READY,
                    "the built-in presets must load in the isolated root");
            Path world = RoutingSelfTestSupport.root().resolveSibling("payer-snapshot-world");
            writeText(Player2NpcPersistencePaths.userSettingsFile(world, UUID_A),
                    "{\"suggestionPreset\":\"balance-b\",\"surgeRouting\":false}");
            writeText(Player2NpcPersistencePaths.userSettingsFile(world, UUID_B),
                    "{\"suggestionPreset\":\"budget-c\",\"surgeRouting\":true}");
            check(Files.isRegularFile(Player2NpcPersistencePaths.userSettingsFile(world, UUID_A)),
                    "fixture: A's settings file sits at the real reader's path");
            service = new CapturingService(joules, world);
        }
    }

    /** Positive hard Joules limit (100) that 50000 passes and 0 fails; fresh patron window of one hour. */
    private static BudgetThresholds hardJoulesLimit() {
        return new BudgetThresholds() {
            @Override public int getSoftBudgetCallsPerWindow() { return 0; }
            @Override public int getHardBudgetCallsPerWindow() { return 0; }
            @Override public int getBudgetWindowMinutes() { return 60; }
            @Override public int getSoftJoulesThreshold() { return 0; }
            @Override public int getHardJoulesThreshold() { return 100; }
            @Override public int getJoulesRefreshIntervalSeconds() { return 3600; }
        };
    }

    private static final class CapturingService extends Player2APIService {
        final Map<String, String> joules;
        final List<String> calls = new ArrayList<>();
        final List<String> thresholdPayers = new ArrayList<>();
        final List<SuggestionContext> contexts = new ArrayList<>();
        final List<SuggestionPick> picks = new ArrayList<>();
        final List<ChatRequestRouting> routings = new ArrayList<>();
        @Nullable Path worldRoot;
        Player2PayerResolution.ApiBillingContext flipToOnFirstDispatch;
        Player2PayerResolution.ApiBillingContext flipToOnChatDispatch;

        CapturingService(Map<String, String> joules, Path worldRoot) {
            super(null, "payer-snapshot-self-test");
            this.joules = joules;
            this.worldRoot = worldRoot;
        }

        @Override
        Map<String, JsonElement> dispatch(Player2PayerResolution.ApiBillingContext billing, String method,
                String endpoint, JsonObject body, @Nullable ChatRequestRouting routing) {
            String call = method + " " + endpoint;
            calls.add(call + " " + billing.billingKey());
            if (flipToOnFirstDispatch != null) {
                setActiveBillingContext(flipToOnFirstDispatch);
                flipToOnFirstDispatch = null;
            }
            if (JOULES.equals(call)) {
                check(routing == null, "the Joules refresh carries no routing");
                return asMap(JsonParser.parseString(joules.get(billing.billingKey())).getAsJsonObject());
            }
            check(CHAT.equals(call), "only the Joules refresh and the chat completion are expected: " + call);
            if (flipToOnChatDispatch != null) {
                setActiveBillingContext(flipToOnChatDispatch);
            }
            routings.add(routing);
            JsonObject message = new JsonObject();
            message.addProperty("content", "{}");
            JsonObject choice = new JsonObject();
            choice.add("message", message);
            JsonArray choices = new JsonArray();
            choices.add(choice);
            Map<String, JsonElement> reply = new LinkedHashMap<>();
            reply.put("choices", choices);
            reply.put("model", new JsonPrimitive("selftest-model"));
            return reply;
        }

        @Override
        BudgetThresholds resolveThresholds(MinecraftServer server, Player2PayerResolution.ApiBillingContext billing) {
            thresholdPayers.add(billing.billingKey());
            return hardJoulesLimit();
        }

        @Override
        @Nullable Path settingsWorldRoot(Player2PayerResolution.ApiBillingContext billing) {
            return worldRoot;
        }

        @Override
        SuggestionPick pickSuggestion(Player2Feature feature, SuggestionContext context) {
            contexts.add(context);
            SuggestionPick pick = super.pickSuggestion(feature, context);
            picks.add(pick);
            return pick;
        }

        SuggestionContext onlyContext() {
            check(contexts.size() == 1, "exactly one suggestion pick: " + contexts.size());
            return contexts.get(0);
        }

        ChatRequestRouting onlyRouting() {
            check(routings.size() == 1 && routings.get(0) != null, "exactly one routed chat request");
            return routings.get(0);
        }

        private static Map<String, JsonElement> asMap(JsonObject object) {
            Map<String, JsonElement> map = new LinkedHashMap<>();
            object.entrySet().forEach(e -> map.put(e.getKey(), e.getValue()));
            return map;
        }
    }

    private static JsonObject body() {
        JsonObject body = new JsonObject();
        JsonArray messages = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "hello");
        messages.add(user);
        body.add("messages", messages);
        return body;
    }
}
