package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.check;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.serverConfigPath;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.withIsolatedRoot;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.writeText;

import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import java.util.UUID;

/**
 * Soft limits now stop every chat completion (plan "What replaces the budget profile switch"): a former
 * {@code SWITCH_PROFILE} config, once migrated, behaves like {@code HARD_STOP}; hard limits are unchanged. Drives
 * {@link Player2APIService#sendChatCompletionRequest} through {@link OfflineChatService} (fake {@code dispatch}
 * seam; no transport, no network) and counts only {@code POST /v1/chat/completions}: the Joules refresh
 * ({@code GET /v1/joules}) runs before the budget check and may be captured.
 *
 * <p>Not covered here: the {@code soft_limit_paused} notice to the payer (it needs a live {@code ServerPlayer});
 * that code is the unchanged {@code softLimitHardStop}. Depends on pieces B/C: an allowed request keeps its
 * original feature and suggestion (no relabel) - see {@link #allowedRequestRoutingUnchanged}.
 */
public final class BudgetSoftLimitStopSelfTest {
    private static final String SOFT_STOP = "BUDGET_HARD_LIMIT:soft_limit_hard_stop";
    private static final String HARD_STOP = "BUDGET_HARD_LIMIT:limit_reached";

    private BudgetSoftLimitStopSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("BudgetSoftLimitStopSelfTest: all checks passed");
    }

    public static void run() {
        RoutingSelfTestSupport.bootstrap();
        withIsolatedRoot(BudgetSoftLimitStopSelfTest::softLimitStopsAfterMigration);
        withIsolatedRoot(BudgetSoftLimitStopSelfTest::softLimitStopsForOtherConfigsToo);
        withIsolatedRoot(BudgetSoftLimitStopSelfTest::hardLimitUnchanged);
        withIsolatedRoot(BudgetSoftLimitStopSelfTest::joulesLimitsStopInBothOrders);
        withIsolatedRoot(BudgetSoftLimitStopSelfTest::allowedRequestRoutingUnchanged);
    }

    private static void loadConfig(String json) {
        writeText(serverConfigPath(), json);
        Player2ServerConfigHolder.load();
        BudgetTracker.resetAll();
        JoulesCache.invalidateAll();
    }

    private static OfflineChatService newService() {
        return OfflineChatService.storedTokenPayer(UUID.randomUUID());
    }

    private static void softLimitStopsAfterMigration() {
        loadConfig("{\"softBudgetCallsPerWindow\":2,\"hardBudgetCallsPerWindow\":5,\"budgetWindowMinutes\":60,"
                + "\"budgetFallbackBehavior\":\"SWITCH_PROFILE\",\"fallbackProfile\":\"cheap-profile\"}");
        check(Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending(), "fixture was a SWITCH_PROFILE config");
        OfflineChatService service = newService();
        for (int i = 1; i <= 2; i++) {
            check(service.sendChatExpectingFailure() == null, "request " + i + " is below the soft limit and is sent");
        }
        check(service.chatRequests() == 2, "two chat requests were sent before the soft limit");
        for (int i = 3; i <= 5; i++) {
            String failure = checkBudgetDenial(service);
            check(SOFT_STOP.equals(failure), "request " + i + " stops at the soft limit (got " + failure + ")");
        }
        check(service.chatRequests() == 2, "no chat-completion request is captured once the soft limit is hit");
        check(service.noProfileTraffic(), "no profile discovery traffic at the soft limit");
    }

    private static void softLimitStopsForOtherConfigsToo() {
        loadConfig("{\"softBudgetCallsPerWindow\":1,\"hardBudgetCallsPerWindow\":5,\"budgetWindowMinutes\":60,"
                + "\"budgetFallbackBehavior\":\"HARD_STOP\"}");
        OfflineChatService service = newService();
        check(service.sendChatExpectingFailure() == null, "first request is sent");
        check(SOFT_STOP.equals(service.sendChatExpectingFailure()), "a HARD_STOP config stops at the same place");
        check(service.chatRequests() == 1, "one chat request only");
        // a config that never had the legacy keys behaves identically
        loadConfig("{\"softBudgetCallsPerWindow\":1,\"hardBudgetCallsPerWindow\":5,\"budgetWindowMinutes\":60}");
        OfflineChatService plain = newService();
        check(plain.sendChatExpectingFailure() == null && SOFT_STOP.equals(plain.sendChatExpectingFailure())
                        && plain.chatRequests() == 1,
                "a config without legacy keys stops at the soft limit too");
    }

    private static void hardLimitUnchanged() {
        loadConfig("{\"softBudgetCallsPerWindow\":0,\"hardBudgetCallsPerWindow\":3,\"budgetWindowMinutes\":60,"
                + "\"budgetFallbackBehavior\":\"SWITCH_PROFILE\"}");
        OfflineChatService service = newService();
        for (int i = 1; i <= 3; i++) {
            check(service.sendChatExpectingFailure() == null, "request " + i + " is below the hard limit");
        }
        String failure = checkBudgetDenial(service);
        check(HARD_STOP.equals(failure), "the hard limit still ends with limit_reached (got " + failure + ")");
        check(service.chatRequests() == 3, "no chat request is sent past the hard limit");
    }

    /** Both Joules limits stop requests below their number, and the higher one is met first, whichever it is. */
    private static void joulesLimitsStopInBothOrders() {
        record Case(int soft, int hard, long balance, String stop) { }
        for (Case c : new Case[]{
                new Case(200, 100, 200, null), new Case(200, 100, 199, SOFT_STOP), new Case(200, 100, 100, SOFT_STOP),
                new Case(200, 100, 99, HARD_STOP), new Case(100, 200, 200, null), new Case(100, 200, 199, HARD_STOP),
                new Case(100, 200, 50, HARD_STOP), new Case(200, 0, 199, SOFT_STOP), new Case(0, 200, 199, HARD_STOP),
                new Case(0, 0, 0, null)}) {
            loadConfig("{\"softJoulesThreshold\":" + c.soft() + ",\"hardJoulesThreshold\":" + c.hard() + "}");
            OfflineChatService service = newService();
            service.joules = c.balance();
            String failure = service.sendChatExpectingFailure();
            check(java.util.Objects.equals(c.stop(), failure), c + " ended with " + failure);
            check(service.chatRequests() == (c.stop() == null ? 1 : 0), c + " sent " + service.chatRequests());
        }
        check("message.playerengine.budget.soft_limit_paused".equals(Player2APIService.softLimitNotice(true))
                && "message.playerengine.budget.soft_limit_joules".equals(Player2APIService.softLimitNotice(false)),
                "a budget reset is offered only where it helps");
    }

    private static String checkBudgetDenial(OfflineChatService service) {
        try {
            service.sendChat();
            throw new AssertionError("expected a local budget denial");
        } catch (Exception denial) {
            String signal = Player2FailureMessages.signalFor(denial);
            check("BUDGET_HARD_LIMIT".equals(signal), "local denial reaches autonomy as blocked");
            check(Player2FailureMessages.isFailureSignal(signal)
                    && Player2FailureMessages.modelFeedback(signal).contains("local budget limit"),
                    "ordinary turns receive local budget feedback");
            check("PLAYER2_FAILURE:request_failed".equals(
                    Player2FailureMessages.signalFor(new Exception(denial.getMessage()))),
                    "matching exception text alone cannot signal budget denial");
            return denial.getMessage();
        }
    }

    /**
     * Depends on pieces B (the service builds a routing per request) and C (the resolver picks the suggestion):
     * an allowed request is sent with the routing it was built with, and nothing at the soft limit relabels it.
     */
    private static void allowedRequestRoutingUnchanged() {
        loadConfig("{\"softBudgetCallsPerWindow\":3,\"hardBudgetCallsPerWindow\":9,\"budgetWindowMinutes\":60,"
                + "\"budgetFallbackBehavior\":\"SWITCH_PROFILE\"}");
        OfflineChatService service = newService();
        RoutingSelfTestSupport.dependsOn("WS-B/WS-C", "allowed requests carry feature key and suggestion", () -> {
            check(service.sendChatExpectingFailure() == null && service.sendChatExpectingFailure() == null,
                    "two allowed requests");
            check(service.chatRoutings.size() == 2, "two chat requests captured");
            for (ChatRequestRouting routing : service.chatRoutings) {
                check(routing != null, "a chat request carries a routing (feature key + suggestion)");
                check(routing.suggestedModel() != null, "a chat request carries a suggestion");
            }
            check(service.chatRoutings.get(0).equals(service.chatRoutings.get(1)),
                    "the same feature keeps the same routing; nothing relabels an allowed request");
        });
    }
}
