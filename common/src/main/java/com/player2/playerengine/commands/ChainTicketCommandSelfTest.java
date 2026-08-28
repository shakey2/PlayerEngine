package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.commands.ChainTicketCommandService.ActorContext;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionAssessment;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionBlocker;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionConfirmation;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionOutcome;
import com.player2.playerengine.commands.ChainTicketCommandService.BoundedTicketView;
import com.player2.playerengine.commands.ChainTicketCommandService.CancelOutcome;
import com.player2.playerengine.commands.ChainTicketCommandService.CancelRequest;
import com.player2.playerengine.commands.ChainTicketCommandService.CancelStatus;
import com.player2.playerengine.commands.ChainTicketCommandService.CommandReply;
import com.player2.playerengine.commands.ChainTicketCommandService.MessageArgument;
import com.player2.playerengine.commands.ChainTicketCommandService.NewLineage;
import com.player2.playerengine.commands.ChainTicketCommandService.OutboxAcknowledgement;
import com.player2.playerengine.commands.ChainTicketCommandService.OutcomeCode;
import com.player2.playerengine.commands.ChainTicketCommandService.OverrideAuditToken;
import com.player2.playerengine.commands.ChainTicketCommandService.OverrideAction;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssessment;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertion;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertionCode;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertionStatus;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotConfirmation;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotFailure;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotOutcome;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotPrecondition;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotPreconditionCode;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotResult;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotResultState;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeAccess;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeStartupState;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.commands.ChainTicketCommandService.TerminalReason;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Pure authorization/redaction/nonce/property tests for the recovery command surface. */
public final class ChainTicketCommandSelfTest {
    private static final UUID OWNER_A = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final UUID OWNER_B = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
    private static final UUID BOT_A = UUID.fromString("00000000-0000-0000-0000-0000000000c3");
    private static final UUID BOT_B = UUID.fromString("00000000-0000-0000-0000-0000000000d4");
    private static final UUID OP_A = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID OP_B = UUID.fromString("20000000-0000-0000-0000-000000000002");

    private ChainTicketCommandSelfTest() {}

    public static void main(String[] args) { runAll(); }

    public static void runAll() {
        startupPendingIsTypedUntilRuntimeIsReady();
        ownerOperatorAndConsoleVisibility();
        unauthorizedAccessAndCancelGateContract();
        offlineAndTerminalAdoptionExclusions();
        nonceExpiryAndReplayAreOneUse();
        inspectSurfaceIsStructurallyRedacted();
        testTreePropertyGateAndPilotAuthorization();
        fixtureIdsAreStableAndDistinct();
    }

    private static void startupPendingIsTypedUntilRuntimeIsReady() {
        Fixture fixture = fixture();
        fixture.runtime.startupState = RuntimeStartupState.STARTUP_PENDING;
        List<CommandReply> pending = List.of(
                fixture.service.list(actor(OWNER_A, 0)),
                fixture.service.inspect(actor(OWNER_A, 0), OP_A),
                fixture.service.prepareAdoption(actor(OWNER_A, 0), OP_A));
        for (CommandReply reply : pending) {
            check(!reply.success()
                            && reply.messages().get(0).key()
                            .equals("message.playerengine.recovery.startup_pending"),
                    "loading command did not return the typed startup-pending disposition");
        }
        fixture.runtime.startupState = RuntimeStartupState.READY;
        check(fixture.service.list(actor(OWNER_A, 0)).success(),
                "ready runtime remained stuck in startup-pending state");
    }

    private static void ownerOperatorAndConsoleVisibility() {
        Fixture fixture = fixture();
        CommandReply ownerList = fixture.service.list(actor(OWNER_A, 0));
        check(ownerList.success(), "owner list failed");
        check(replyContains(ownerList, OP_A.toString()), "owner cannot see own ticket");
        check(!replyContains(ownerList, OP_B.toString()), "owner can see another owner's ticket");

        CommandReply operatorList = fixture.service.list(actor(OWNER_A, 4));
        check(replyContains(operatorList, OP_A.toString()) && replyContains(operatorList, OP_B.toString()),
                "level-4 player did not receive all bounded tickets");
        check(fixture.runtime.audits.stream().anyMatch(audit -> audit.action() == OverrideAction.LIST_ALL),
                "level-4 list override was not audited");

        fixture.runtime.audits.clear();
        CommandReply consoleList = fixture.service.list(ActorContext.console());
        check(consoleList.success() && replyContains(consoleList, OP_B.toString()),
                "console did not receive all bounded tickets");
        check(fixture.runtime.audits.size() == 1
                        && fixture.runtime.audits.get(0).action() == OverrideAction.LIST_ALL,
                "console list override was not bounded/audited");

        fixture.runtime.audits.clear();
        check(fixture.service.inspect(actor(OWNER_A, 4), OP_B).success(), "operator inspect override failed");
        check(fixture.runtime.audits.size() == 1
                        && fixture.runtime.audits.get(0).action() == OverrideAction.INSPECT_ALL,
                "operator inspect override was not audited");
    }

    private static void unauthorizedAccessAndCancelGateContract() {
        Fixture fixture = fixture();
        check(!fixture.service.inspect(actor(OWNER_A, 0), OP_B).success(),
                "normal player inspected another owner's ticket");
        check(!fixture.service.cancel(actor(OWNER_A, 0), OP_B).success(),
                "normal player cancelled another owner's ticket");
        check(fixture.runtime.cancelRequests.isEmpty(), "unauthorized cancel reached runtime");

        CommandReply ownCancel = fixture.service.cancel(actor(OWNER_A, 0), OP_A);
        check(ownCancel.success(), "owner cancel failed");
        check(fixture.runtime.gateClosedBeforeCancel && fixture.runtime.cancelRequests.size() == 1,
                "cancel did not use gate-close-first runtime contract");

        fixture.runtime.gateClosedBeforeCancel = false;
        fixture.runtime.cancelRequests.clear();
        CommandReply consoleCancel = fixture.service.cancel(ActorContext.console(), OP_B);
        check(consoleCancel.success(), "console cancel override failed");
        check(fixture.runtime.cancelRequests.get(0).override(), "console cancel was not marked override");
        check(fixture.runtime.audits.stream().anyMatch(audit -> audit.action() == OverrideAction.CANCEL_ALL),
                "console cancel override was not audited");
    }

    private static void offlineAndTerminalAdoptionExclusions() {
        Fixture fixture = fixture();
        fixture.runtime.ownerOnline = false;
        CommandReply offline = fixture.service.prepareAdoption(actor(OWNER_A, 0), OP_A);
        check(!offline.success() && replyContainsNested(offline,
                        "message.playerengine.recovery.reason.owner_offline"),
                "offline-owner adoption was admitted");

        for (AdoptionBlocker blocker : List.of(
                AdoptionBlocker.OWNER_CANCELLED,
                AdoptionBlocker.OWNER_DISCONNECTED,
                AdoptionBlocker.OWNER_DESPAWNED,
                AdoptionBlocker.ORDERLY_SHUTDOWN,
                AdoptionBlocker.INCOMPATIBLE,
                AdoptionBlocker.AMBIGUOUS,
                AdoptionBlocker.NON_REPLAYABLE)) {
            Fixture blocked = fixture();
            blocked.runtime.tickets.put(OP_A, view(OP_A, OWNER_A, BOT_A, TicketState.ORPHANED, blocker));
            CommandReply result = blocked.service.prepareAdoption(actor(OWNER_A, 4), OP_A);
            check(!result.success() && replyContainsNested(result, blocker.playerKey()),
                    "terminal adoption exclusion admitted: " + blocker);
            check(blocked.runtime.prepareAdoptionCalls == 0,
                    "static terminal exclusion reached read-only prepare runtime: " + blocker);
        }

        Fixture console = fixture();
        check(!console.service.prepareAdoption(ActorContext.console(), OP_A).success(),
                "console adoption override was admitted");
        Fixture operator = fixture();
        check(!operator.service.prepareAdoption(actor(OWNER_B, 4), OP_A).success(),
                "level-4 non-owner adoption override was admitted");
    }

    private static void nonceExpiryAndReplayAreOneUse() {
        Fixture fixture = fixture();
        CommandReply prepared = fixture.service.prepareAdoption(actor(OWNER_A, 0), OP_A);
        check(prepared.success(), "adoption prepare failed");
        String expiredNonce = textArgument(prepared, 1);
        fixture.now[0] += RecoveryCommandNonceStore.NONCE_TTL_MILLIS;
        check(!fixture.service.confirmAdoption(actor(OWNER_A, 0), OP_A, expiredNonce).success(),
                "nonce remained valid at 60 seconds");
        check(fixture.runtime.confirmAdoptionCalls == 0, "expired nonce reached runtime confirmation");

        fixture.now[0] += 1L;
        CommandReply preparedAgain = fixture.service.prepareAdoption(actor(OWNER_A, 0), OP_A);
        String nonce = textArgument(preparedAgain, 1);
        CommandReply confirmed = fixture.service.confirmAdoption(actor(OWNER_A, 0), OP_A, nonce);
        check(confirmed.success() && fixture.runtime.confirmAdoptionCalls == 1,
                "valid adoption confirm did not create a new lineage");
        AdoptionConfirmation confirmation = fixture.runtime.lastAdoptionConfirmation;
        check(confirmation != null && confirmation.originalOperationId().equals(OP_A)
                        && confirmation.actor().actorId().equals(OWNER_A)
                        && confirmation.preparedRevision() == 7L
                        && confirmation.authorizedDeadlineEpochMs() > fixture.now[0],
                "adoption deadline was not bound to actor/original/revision nonce payload");
        check(!fixture.service.confirmAdoption(actor(OWNER_A, 0), OP_A, nonce).success(),
                "adoption nonce replay was admitted");
        check(fixture.runtime.confirmAdoptionCalls == 1, "replayed nonce reached runtime");
    }

    private static void inspectSurfaceIsStructurallyRedacted() {
        Fixture fixture = fixture();
        CommandReply inspect = fixture.service.inspect(actor(OWNER_A, 0), OP_A);
        check(inspect.success(), "owner inspect failed");
        for (String forbidden : List.of(
                "rawArgs", "checkpoint", "ticketJson", "inventory", "receiptPayload",
                "diagnostic_file", "exception_text", "history_text", "model_text")) {
            check(!replyContains(inspect, forbidden), "inspect leaked forbidden field: " + forbidden);
        }
        List<String> componentNames = Arrays.stream(BoundedTicketView.class.getRecordComponents())
                .map(RecordComponent::getName).toList();
        for (String forbiddenComponent : List.of(
                "rawArgs", "checkpoint", "ticketJson", "inventoryContents", "receipts",
                "logs", "exception", "history", "modelText")) {
            check(!componentNames.contains(forbiddenComponent),
                    "bounded view exposes forbidden component: " + forbiddenComponent);
        }
        check(inspect.messages().size() <= 64, "inspect output is unbounded");

        BoundedTicketView terminal = view(OP_A, OWNER_A, BOT_A, TicketState.FAILED,
                TerminalReason.DEADLINE_EXPIRED, OutboxAcknowledgement.UNDELIVERABLE,
                AdoptionBlocker.NON_REPLAYABLE);
        fixture.runtime.tickets.put(OP_A, terminal);
        CommandReply terminalInspect = fixture.service.inspect(actor(OWNER_A, 0), OP_A);
        check(replyContainsNested(terminalInspect,
                        "message.playerengine.recovery.tickets.inspect.terminal_reason.deadline_expired"),
                "inspect lost the controlled terminal reason");
        check(replyContainsNested(terminalInspect,
                        "message.playerengine.recovery.tickets.inspect.outbox_state.undeliverable"),
                "inspect collapsed the persisted UNDELIVERABLE outbox state");
        RecordComponent terminalComponent = Arrays.stream(BoundedTicketView.class.getRecordComponents())
                .filter(component -> component.getName().equals("terminalOrAmbiguityReason"))
                .findFirst().orElseThrow();
        check(terminalComponent.getType() == TerminalReason.class,
                "terminal reason is not structurally distinct from adoption blockers");
        check(Arrays.stream(TerminalReason.values()).map(TerminalReason::playerKey).distinct().count()
                        == TerminalReason.values().length,
                "terminal reason localization key collision");
        check(Arrays.stream(OutboxAcknowledgement.values())
                        .map(OutboxAcknowledgement::playerKey).distinct().count()
                        == OutboxAcknowledgement.values().length,
                "outbox-state localization key collision");
    }

    private static void testTreePropertyGateAndPilotAuthorization() {
        check(!RecoveryCommandPolicy.testHooksEnabled(null), "missing property enabled recovery-test");
        check(!RecoveryCommandPolicy.testHooksEnabled("false"), "false property enabled recovery-test");
        check(RecoveryCommandPolicy.testHooksEnabled("true"), "true property did not enable recovery-test");
        check(RecoveryCommandPolicy.leafPaths(false).equals(List.of(
                        "tasks tickets list",
                        "tasks tickets inspect",
                        "tasks tickets cancel",
                        "tasks tickets adopt prepare",
                        "tasks tickets adopt confirm")),
                "property-false command surface contains a recovery-test leaf");
        check(RecoveryCommandPolicy.leafPaths(true).equals(List.of(
                        "tasks tickets list",
                        "tasks tickets inspect",
                        "tasks tickets cancel",
                        "tasks tickets adopt prepare",
                        "tasks tickets adopt confirm",
                        "tasks recovery-test prepare",
                        "tasks recovery-test confirm")),
                "property-true command surface does not match the frozen leaf contract");

        Fixture disabled = fixture(false);
        check(!disabled.service.preparePilot(actor(OWNER_A, 4), PilotFixture.NO_DEFICIT).success(),
                "disabled recovery-test service admitted prepare");
        Fixture enabled = fixture(true);
        check(!enabled.service.preparePilot(actor(OWNER_A, 0), PilotFixture.NO_DEFICIT).success(),
                "normal player prepared a recovery pilot");
        CommandReply prepared = enabled.service.preparePilot(actor(OWNER_A, 4), PilotFixture.NO_DEFICIT);
        check(prepared.success(), "level-4 player could not prepare a recovery pilot");
        String nonce = textArgument(prepared, 1);
        CommandReply confirmed = enabled.service.confirmPilot(
                actor(OWNER_A, 4), PilotFixture.NO_DEFICIT, nonce);
        check(confirmed.success(), "level-4 pilot confirmation failed");
        check(confirmed.messages().stream().anyMatch(message ->
                        message.key().equals("message.playerengine.recovery.pilot.result.header")),
                "pilot confirmation did not render its bounded typed result");
        check(enabled.runtime.findPilotResult(enabled.runtime.lastPilotOperation).isPresent(),
                "pilot result did not survive simulated session cleanup");
        CommandReply inspected = enabled.service.inspect(
                actor(OWNER_A, 4), enabled.runtime.lastPilotOperation);
        check(inspected.success() && inspected.messages().stream().anyMatch(message ->
                        message.key().equals("message.playerengine.recovery.pilot.result.assertion")),
                "inspect did not expose the retained typed pilot assertion");
        check(!enabled.service.confirmPilot(actor(OWNER_A, 4), PilotFixture.NO_DEFICIT, nonce).success(),
                "pilot nonce replay was admitted");
        CommandReply expiring = enabled.service.preparePilot(
                actor(OWNER_A, 4), PilotFixture.GATHER);
        check(expiring.success(), "pilot expiry fixture could not be prepared");
        String expiringNonce = textArgument(expiring, 1);
        enabled.now[0] += RecoveryCommandNonceStore.NONCE_TTL_MILLIS + 1L;
        check(!enabled.service.confirmPilot(
                        actor(OWNER_A, 4), PilotFixture.GATHER, expiringNonce).success(),
                "expired pilot nonce was admitted");
    }

    private static void fixtureIdsAreStableAndDistinct() {
        check(RecoveryPilotFixtures.require("no-deficit") == PilotFixture.NO_DEFICIT,
                "no-deficit fixture lookup drifted");
        check(PilotFixture.NO_DEFICIT.fixtureId().equals("playerengine:recovery_test/no_deficit_v1"),
                "frozen fixture ID drifted");
        check(PilotFixture.MATERIAL_LOSS.fixtureId().equals("playerengine:recovery_test/material_loss_v1"),
                "material-loss fixture ID drifted");
        check(PilotFixture.GATHER.fixtureId().equals("playerengine:recovery_test/gather_v1"),
                "gather fixture ID drifted");
        check(PilotFixture.FARM.fixtureId().equals("playerengine:recovery_test/farm_v1"),
                "farm fixture ID drifted");
        check(Arrays.stream(PilotFixture.values()).map(PilotFixture::stableFixtureUuid).distinct().count()
                        == PilotFixture.values().length,
                "pilot stable UUID collision");
    }

    private static Fixture fixture() { return fixture(true); }

    private static Fixture fixture(boolean testHooksEnabled) {
        long[] now = { 1_000_000L };
        TestRuntime runtime = new TestRuntime(now);
        runtime.tickets.put(OP_A, view(OP_A, OWNER_A, BOT_A, TicketState.ORPHANED, AdoptionBlocker.NONE));
        runtime.tickets.put(OP_B, view(OP_B, OWNER_B, BOT_B, TicketState.WAITING_CONTEXT, AdoptionBlocker.NONE));
        ChainTicketCommandService service = new ChainTicketCommandService(
                runtime, new RecoveryCommandNonceStore(), () -> now[0], testHooksEnabled);
        return new Fixture(service, runtime, now);
    }

    private static BoundedTicketView view(
            UUID operationId,
            UUID owner,
            UUID bot,
            TicketState state,
            AdoptionBlocker blocker
    ) {
        return view(operationId, owner, bot, state, TerminalReason.NONE,
                OutboxAcknowledgement.PENDING, blocker);
    }

    private static BoundedTicketView view(
            UUID operationId,
            UUID owner,
            UUID bot,
            TicketState state,
            TerminalReason terminalReason,
            OutboxAcknowledgement outboxAcknowledgement,
            AdoptionBlocker blocker
    ) {
        return new BoundedTicketView(
                operationId, owner, bot, state,
                "active_step", "resume_step", "recoverable_interrupt",
                2, 4L, 1L,
                List.of(new ChainTicketCommandService.DeficitEntry("minecraft:oak_log", 1L)),
                "producer_step", List.of("producer_step"),
                List.of("playerengine:initial_stock_provider"),
                1, 1, 20L, 30_000L,
                terminalReason, outboxAcknowledgement, blocker);
    }

    private static ActorContext actor(UUID owner, int permission) {
        return ActorContext.player(owner, permission, "minecraft:overworld");
    }

    private static String textArgument(CommandReply reply, int index) {
        MessageArgument argument = reply.messages().get(reply.messages().size() - 1).arguments().get(index);
        if (argument instanceof MessageArgument.Text text) return text.value();
        throw new AssertionError("expected text argument");
    }

    private static boolean replyContains(CommandReply reply, String value) {
        for (ChainTicketCommandService.PlayerMessage message : reply.messages()) {
            if (message.key().contains(value)) return true;
            for (MessageArgument argument : message.arguments()) {
                if (argument instanceof MessageArgument.Text text && text.value().contains(value)) return true;
                if (argument instanceof MessageArgument.Nested nested
                        && nested.translationKey().contains(value)) return true;
            }
        }
        return false;
    }

    private static boolean replyContainsNested(CommandReply reply, String key) {
        return reply.messages().stream().flatMap(message -> message.arguments().stream())
                .anyMatch(argument -> argument instanceof MessageArgument.Nested nested
                        && nested.translationKey().equals(key));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Fixture(ChainTicketCommandService service, TestRuntime runtime, long[] now) {}

    private static final class TestRuntime implements RuntimeAccess {
        private final Map<UUID, BoundedTicketView> tickets = new HashMap<>();
        private final Map<UUID, PilotResult> pilotResults = new HashMap<>();
        private final List<OverrideAuditToken> audits = new ArrayList<>();
        private final List<CancelRequest> cancelRequests = new ArrayList<>();
        private final long[] now;
        private boolean ownerOnline = true;
        private boolean gateClosedBeforeCancel;
        private int prepareAdoptionCalls;
        private int confirmAdoptionCalls;
        private AdoptionConfirmation lastAdoptionConfirmation;
        private UUID lastPilotOperation;
        private RuntimeStartupState startupState = RuntimeStartupState.READY;

        private TestRuntime(long[] now) { this.now = now; }

        @Override public boolean available() { return startupState == RuntimeStartupState.READY; }
        @Override public RuntimeStartupState startupState() { return startupState; }
        @Override public List<BoundedTicketView> listBoundedTickets() { return List.copyOf(tickets.values()); }
        @Override public Optional<BoundedTicketView> findBoundedTicket(UUID operationId) {
            return Optional.ofNullable(tickets.get(operationId));
        }
        @Override public Optional<PilotResult> findPilotResult(UUID operationId) {
            return Optional.ofNullable(pilotResults.get(operationId));
        }
        @Override public void recordOverride(OverrideAuditToken auditToken) { audits.add(auditToken); }
        @Override public CancelOutcome cancelTerminalAfterGateClose(CancelRequest request) {
            gateClosedBeforeCancel = true;
            cancelRequests.add(request);
            return new CancelOutcome(CancelStatus.CANCELLED, TicketState.CANCELLED, OutcomeCode.OK);
        }
        @Override public AdoptionAssessment prepareAdoptionReadOnly(UUID operationId, ActorContext actor) {
            prepareAdoptionCalls++;
            BoundedTicketView ticket = tickets.get(operationId);
            return new AdoptionAssessment(
                    operationId, ticket.ownerUuid(), ownerOnline, true, true,
                    actor.worldId(), true, true, AdoptionBlocker.NONE, 7L, now[0] + 120_000L);
        }
        @Override public AdoptionOutcome confirmAdoptionNewLineage(AdoptionConfirmation confirmation) {
            confirmAdoptionCalls++;
            lastAdoptionConfirmation = confirmation;
            return new AdoptionOutcome(true, new NewLineage(
                    RecoveryIds.newOperationId(), RecoveryIds.newExecutionId(),
                    RecoveryIds.newAttemptId(), RecoveryIds.newCompletionReceiptId(),
                    confirmation.authorizedDeadlineEpochMs()), OutcomeCode.OK);
        }
        @Override public PilotAssessment preparePilotReadOnly(PilotFixture fixture, ActorContext actor) {
            return new PilotAssessment(true, List.of(
                    new PilotPrecondition(PilotPreconditionCode.FIXTURE_SUPPORTED, true),
                    new PilotPrecondition(PilotPreconditionCode.TEST_HOOK_AVAILABLE, true),
                    new PilotPrecondition(PilotPreconditionCode.WORLD_READY, true),
                    new PilotPrecondition(PilotPreconditionCode.STORE_CAPACITY, true)), 3L, OutcomeCode.OK);
        }
        @Override public PilotOutcome confirmPilot(PilotConfirmation confirmation) {
            lastPilotOperation = RecoveryIds.newOperationId();
            PilotResult result = new PilotResult(confirmation.fixture(), lastPilotOperation,
                    PilotResultState.ARMED, PilotFailure.NONE, List.of(new PilotAssertion(
                    PilotAssertionCode.HOOK_ONE_SHOT, PilotAssertionStatus.PENDING, 0L, 0L)));
            pilotResults.put(lastPilotOperation, result);
            tickets.put(lastPilotOperation, view(lastPilotOperation, OWNER_A, BOT_A,
                    TicketState.RUNNING, AdoptionBlocker.NONE));
            return new PilotOutcome(true, lastPilotOperation, result, OutcomeCode.OK);
        }
    }
}
