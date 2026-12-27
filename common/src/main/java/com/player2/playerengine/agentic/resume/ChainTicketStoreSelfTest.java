package com.player2.playerengine.agentic.resume;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/** Pure R2 store/codec/fault suite. It intentionally uses direct acknowledgement execution. */
public final class ChainTicketStoreSelfTest {
    private static final long CREATED_EPOCH_MS = 1_700_000_000_000L;
    private static final long DEADLINE_EPOCH_MS = CREATED_EPOCH_MS + 3_600_000L;
    private static final long STARTUP_EPOCH_MS = CREATED_EPOCH_MS + 86_400_000L;

    private ChainTicketStoreSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        ChainTicketTransitionSelfTest.runAll();
        ChainTicketOwnershipSelfTest.runAll();
        codecIsStrictAndBounded();
        schematicTruthRoundTripsAndLegacyTicketsMigrate();
        r3ClaimsAndR4RecoveryRoundTripWithoutLoss();
        casRejectsStaleStateRevisionNonceAndDuplicateInterrupt();
        duplicateCashInProducesOneLease();
        writeFailureNeverPublishes();
        terminalClaimCasIsAdjacentFaultSafeAndStaleRejecting();
        startupDispositionAndQuarantineAreExact();
        capsAreHardRejections();
        terminalRetentionProtectsPendingOutbox();
        writesArePerTicketNotMonolithic();
        maximumTicketAsyncLatencyAndWriteAmplification();
    }

    private static void codecIsStrictAndBounded() throws Exception {
        ChainTicketCodec codec = new ChainTicketCodec();
        ChainTicket ticket = fixture(ChainTicketState.PLAN_ACCEPTING,
                UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        byte[] encoded = codec.encode(ticket);
        require(ticket.equals(codec.decode(encoded)), "ticket codec did not round-trip");

        String json = new String(encoded, StandardCharsets.UTF_8);
        expectCodecFailure(codec, (json.substring(0, json.length() - 1)
                + ",\"unknownExecutable\":true}").getBytes(StandardCharsets.UTF_8),
                ChainTicketCodec.Reason.UNKNOWN_EXECUTABLE_FIELD);
        expectCodecFailure(codec, json.replace("\"PLAN_ACCEPTING\"", "\"FUTURE_STATE\"")
                        .getBytes(StandardCharsets.UTF_8),
                ChainTicketCodec.Reason.MALFORMED_JSON, ChainTicketCodec.Reason.INVALID_RECORD);
        expectCodecFailure(codec, json.replace("\"_type\":\"token\"", "\"_type\":\"future\"")
                        .getBytes(StandardCharsets.UTF_8),
                ChainTicketCodec.Reason.MALFORMED_JSON);
        expectCodecFailure(codec, new byte[RecoverySchema.MAX_ENCODED_TICKET_BYTES + 1],
                ChainTicketCodec.Reason.OVERSIZED_RECORD);

        DesiredClaim claim = ticket.claims().desiredClaims().get(0);
        expectFailure(() -> new ChainTicket.ClaimGroup(List.of(claim, claim), List.of(), null,
                        "duplicate_test"),
                "duplicate claim identity was accepted");
    }

    private static void schematicTruthRoundTripsAndLegacyTicketsMigrate() throws Exception {
        ChainTicketCodec codec = new ChainTicketCodec();
        UUID operationId = UUID.randomUUID();
        ChainTicket base = fixture(ChainTicketState.SUCCEEDED, operationId,
                UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        UUID deliveryId = base.identity().completionReceiptId();
        SchematicBuildTruth truth = new SchematicBuildTruth(operationId, deliveryId,
                SchematicBuildTruth.Status.SUCCESS, SchematicBuildTruth.CauseCategory.COMPLETE,
                "fixture_terminal", SchematicBuildTruth.OwnerCategory.RUNNER,
                SchematicBuildTruth.Mode.NEW_BUILD, "minecraft:overworld",
                new SchematicBuildTruth.Coordinate(4, 64, 8), "none",
                new SchematicBuildTruth.ReviewedStructure("test_structure",
                        "schematic.test.name", "catalog_revision", "catalog_generation",
                        "1".repeat(64), "2".repeat(64), "3".repeat(64)),
                true, 1, 2, 1, 2, 2, List.of("residue_dirt"),
                List.of("cleanup_deferred"), true,
                new SchematicBuildTruth.RepairTarget("saved_target", "minecraft:overworld",
                        new SchematicBuildTruth.Coordinate(4, 64, 8), "none"),
                new SchematicBuildTruth.WaitContext(SchematicBuildTruth.WaitContext.Kind.NONE,
                        "none", 0L, 0L, true));
        ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                ChainTicketState.SUCCEEDED, truth.reasonToken(), STARTUP_EPOCH_MS, truth);
        ChainTicket.CompletionOutbox outbox = ChainTicket.CompletionOutbox.pending(
                deliveryId, "fixture_terminal", "fixture_terminal", List.of(), truth);
        ChainTicket withTruth = new ChainTicket(base.identity(), base.budget(), base.plan(),
                base.checkpoint(), base.claims(), base.recovery(), base.ownership(),
                ChainTicket.CompletionGroup.complete(operationId, outcome, outbox));
        byte[] encoded = codec.encode(withTruth);
        ChainTicket decoded = codec.decode(encoded);
        require(decoded.completion().terminalOutcome().truth().equals(truth),
                "schematic terminal truth did not round-trip");
        require(decoded.completion().outbox().truth().equals(truth),
                "outbox truth drifted from terminal truth");
        require(decoded.completion().outbox().receiptId().equals(truth.deliveryId())
                        && !truth.operationId().equals(truth.deliveryId()),
                "schematic delivery identity was not preserved distinctly");
        require(java.util.Arrays.equals(encoded, codec.encode(decoded)),
                "current truth ticket did not re-encode canonically");

        String currentJson = new String(codec.encode(base), StandardCharsets.UTF_8);
        for (int legacyVersion : List.of(1, 2)) {
            String legacyJson = currentJson.replaceFirst(
                    "\\\"schemaVersion\\\":" + RecoverySchema.TICKET_SCHEMA_VERSION,
                    "\\\"schemaVersion\\\":" + legacyVersion);
            ChainTicket migrated = codec.decode(legacyJson.getBytes(StandardCharsets.UTF_8));
            require(migrated.identity().schemaVersion() == RecoverySchema.TICKET_SCHEMA_VERSION,
                    "legacy ticket did not migrate to current schema");
            require(migrated.completion().terminalOutcome().truth() == null
                            && migrated.completion().outbox().truth() == null,
                    "legacy ticket invented schematic truth");
        }

        String truthJson = new String(encoded, StandardCharsets.UTF_8);
        expectCodecFailure(codec, truthJson.replaceFirst(
                        "\\\"schemaVersion\\\":1,\\\"operationId\\\"",
                        "\\\"schemaVersion\\\":1,\\\"unknownTruthField\\\":1,\\\"operationId\\\"")
                        .getBytes(StandardCharsets.UTF_8),
                ChainTicketCodec.Reason.UNKNOWN_EXECUTABLE_FIELD);
        expectCodecFailure(codec, truthJson.replaceFirst(
                        "\\\"clearedCount\\\":1", "\\\"clearedCount\\\":2")
                        .getBytes(StandardCharsets.UTF_8),
                ChainTicketCodec.Reason.INVALID_RECORD);
    }

    private static void r3ClaimsAndR4RecoveryRoundTripWithoutLoss() throws Exception {
        ChainTicket base = fixture(ChainTicketState.PLAN_ACCEPTING,
                UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        DesiredClaim desired = base.claims().desiredClaims().get(0);
        ResourceKey resource = desired.claim().selector().species().get(0);
        long observationEpoch = 17L;
        InventoryDigest digest = new InventoryDigest(observationEpoch, InventoryDigest.Freshness.FRESH,
                "0".repeat(64), 1, 1L, 0L);
        ReconciliationReport report = new ReconciliationReport(observationEpoch, List.of(), List.of(),
                List.of(new ClaimObservationStatus(desired.claimId(),
                        ClaimObservationStatus.State.SATISFIED, "fixture_satisfied")),
                List.of(), digest, ReconciliationReport.Freshness.FRESH);

        UUID actionId = UUID.randomUUID();
        RecoveryOverlay.ReacquireAction action = new RecoveryOverlay.ReacquireAction(
                actionId, base.operationId(), base.identity().executionId(), UUID.randomUUID(),
                UUID.randomUUID(), "playerengine:test_provider", "step_0", 0,
                desired.claim().selector(), 1L, DEADLINE_EPOCH_MS, 1_200L);
        RecoverySupplyPlan supplyPlan = new RecoverySupplyPlan(UUID.randomUUID(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of());
        RecoveryOverlay overlay = new RecoveryOverlay(UUID.randomUUID(), base.operationId(),
                base.identity().executionId(), base.identity().semanticPlanHash(), 0, 0, 2L,
                supplyPlan, List.of(),
                List.of(new RecoveryOverlay.Deficit(desired.claimId(), "step_0", 1L,
                        RecoveryOverlay.DeficitStatus.OUTSTANDING, "fixture_deficit")),
                List.of(action), 0, RecoveryOverlay.Phase.PLANNED);
        RecoveryProgressFingerprint fingerprint = RecoveryProgressFingerprint.create(
                base.identity().semanticPlanHash(), 0, 0, 0, Map.of(desired.claimId(), 1L),
                List.of(), 0L, Map.of(resource, 1L),
                Map.of(actionId, RecoveryProgressFingerprint.WorldVerification.VERIFIED));
        RecoveryRetryBudget retryBudget = new RecoveryRetryBudget(DEADLINE_EPOCH_MS, 1_200L, 1_200L,
                1, 1, 1,
                Map.of(new RecoveryRetryBudget.AttemptKey("step_0", "reacquire", "fixture_retry"), 1),
                List.of(fingerprint));
        ClaimAllocation.ResourceAmount authorized = new ClaimAllocation.ResourceAmount(resource, 1L);
        EffectIntent intent = EffectIntent.prepared(UUID.randomUUID(), base.operationId(), "step_0",
                base.checkpoint().current().attemptId(), desired, 1L, digest, List.of(authorized))
                .applied(List.of(authorized), "fixture_applied");
        ChainTicket rich = new ChainTicket(base.identity(), base.budget(), base.plan(), base.checkpoint(),
                new ChainTicket.ClaimGroup(List.of(desired), List.of(intent), report, "fixture_fresh"),
                new ChainTicket.RecoveryGroup(overlay, retryBudget, 20L, "fixture_planned"),
                base.ownership(), base.completion());

        ChainTicketCodec codec = new ChainTicketCodec();
        byte[] encoded = codec.encode(rich);
        require(rich.equals(codec.decode(encoded)), "R3/R4 ticket state did not round-trip without loss");
        expectFailure(() -> new ChainTicket.ClaimGroup(List.of(desired), List.of(intent, intent), report,
                        "duplicate_intent"),
                "duplicate effect intent identity was accepted");
        ArrayList<EffectIntent> oversizedIntents = new ArrayList<>();
        for (int index = 0; index <= RecoverySchema.MAX_RECEIPTS; index++) {
            oversizedIntents.add(EffectIntent.prepared(UUID.randomUUID(), base.operationId(), "step_0",
                    base.checkpoint().current().attemptId(), desired, 1L, digest, List.of(authorized)));
        }
        expectFailure(() -> new ChainTicket.ClaimGroup(List.of(desired), oversizedIntents, report,
                        "oversized_intents"),
                "oversized effect intent ledger was accepted");
        String json = new String(encoded, StandardCharsets.UTF_8);
        expectCodecFailure(codec, json.replace("\"_type\":\"reacquire\"", "\"_type\":\"future_action\"")
                        .getBytes(StandardCharsets.UTF_8),
                ChainTicketCodec.Reason.MALFORMED_JSON);
    }

    private static void casRejectsStaleStateRevisionNonceAndDuplicateInterrupt() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-cas-");
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            ChainTicket initial = fixture(ChainTicketState.PLAN_ACCEPTING,
                    UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            OperationMutationGate gate = new OperationMutationGate(initial.operationId());
            require(await(store.createAsync(initial, gate)).committed(), "initial ticket create failed");

            ChainTicketStore.ExpectedVersion exact = ChainTicketStore.ExpectedVersion.of(initial);
            require(await(store.compareAndSetAsync(initial.operationId(),
                    new ChainTicketStore.ExpectedVersion(ChainTicketState.RUNNING,
                            exact.recordRevision(), exact.recordNonce()),
                    (current, nonce) -> current.advanceState(ChainTicketState.RUNNING, nonce), gate)).status()
                    == TicketMutationResult.Status.STALE_STATE, "stale state CAS was not rejected");
            require(await(store.compareAndSetAsync(initial.operationId(),
                    new ChainTicketStore.ExpectedVersion(exact.state(), exact.recordRevision() + 1L,
                            exact.recordNonce()),
                    (current, nonce) -> current.advanceState(ChainTicketState.RUNNING, nonce), gate)).status()
                    == TicketMutationResult.Status.STALE_REVISION, "stale revision CAS was not rejected");
            require(await(store.compareAndSetAsync(initial.operationId(),
                    new ChainTicketStore.ExpectedVersion(exact.state(), exact.recordRevision(), UUID.randomUUID()),
                    (current, nonce) -> current.advanceState(ChainTicketState.RUNNING, nonce), gate)).status()
                    == TicketMutationResult.Status.STALE_NONCE, "stale nonce CAS was not rejected");

            TicketMutationResult runningResult = await(store.compareAndSetAsync(initial.operationId(), exact,
                    (current, nonce) -> current.advanceStateAndLease(ChainTicketState.RUNNING,
                            UUID.randomUUID(), DEADLINE_EPOCH_MS, nonce), gate));
            require(runningResult.committed(), "RUNNING transition failed");
            ChainTicket running = runningResult.publishedTicket();
            require(!running.recordNonce().equals(initial.recordNonce()), "CAS nonce did not rotate");

            ChainTicketStore.ExpectedVersion interruptExpected = ChainTicketStore.ExpectedVersion.of(running);
            TicketMutationResult first = await(store.compareAndSetAsync(initial.operationId(), interruptExpected,
                    (current, nonce) -> current.advanceState(ChainTicketState.QUIESCING, nonce), gate));
            TicketMutationResult duplicate = await(store.compareAndSetAsync(initial.operationId(), interruptExpected,
                    (current, nonce) -> current.advanceState(ChainTicketState.QUIESCING, nonce), gate));
            require(first.committed() && !duplicate.committed(), "duplicate interruption committed twice");
            require(store.get(initial.operationId()).orElseThrow().recordRevision()
                    == running.recordRevision() + 1L, "duplicate interruption advanced revision twice");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void terminalClaimCasIsAdjacentFaultSafeAndStaleRejecting() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-terminal-claims-");
        UUID operationId = UUID.randomUUID();
        RecoveryFaultInjector.OneShot faults = new RecoveryFaultInjector.OneShot(EnumSet.of(
                RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS,
                RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS));
        ChainTicket committed;
        try (ChainTicketStore store = store(root, faults, STARTUP_EPOCH_MS)) {
            ChainTicket orphaned = fixture(ChainTicketState.ORPHANED,
                    operationId, UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            OperationMutationGate gate = new OperationMutationGate(operationId);
            require(await(store.createAsync(orphaned, gate)).committed(),
                    "terminal claim fixture create failed");
            ChainTicket.ClaimGroup expectedClaims = orphaned.claims();
            ChainTicket.ClaimGroup releasedClaims = new ChainTicket.ClaimGroup(
                    expectedClaims.desiredClaims().stream().map(DesiredClaim::released).toList(),
                    expectedClaims.effectIntents(), expectedClaims.creditIntents(),
                    expectedClaims.lastReconciliation(), expectedClaims.reconciliationSummaryToken());

            ChainTicketStore.ExpectedVersion stale = new ChainTicketStore.ExpectedVersion(
                    orphaned.state(), orphaned.recordRevision() + 1L, orphaned.recordNonce());
            require(await(store.compareAndSetTerminalClaimsAsync(operationId, stale,
                    expectedClaims, releasedClaims, gate)).status()
                    == TicketMutationResult.Status.STALE_REVISION,
                    "terminal claim CAS accepted a stale revision");

            TicketMutationResult beforeFault = await(store.compareAndSetTerminalClaimsAsync(
                    operationId, ChainTicketStore.ExpectedVersion.of(orphaned),
                    expectedClaims, releasedClaims, gate));
            require(beforeFault.status() == TicketMutationResult.Status.INVALID_CANDIDATE,
                    "before-terminal-claim fault did not reject before persistence");
            require(store.get(operationId).orElseThrow().equals(orphaned),
                    "before-terminal-claim fault changed the published ticket");
            require(new ChainTicketCodec().decode(Files.readAllBytes(store.ticketFile(operationId)))
                            .equals(orphaned),
                    "before-terminal-claim fault changed the durable ticket");

            TicketMutationResult result = await(store.compareAndSetTerminalClaimsAsync(
                    operationId, ChainTicketStore.ExpectedVersion.of(orphaned),
                    expectedClaims, releasedClaims, gate));
            require(result.committed(), "terminal claim CAS did not commit after retry");
            require(faults.observed(RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS)
                            && faults.observed(RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS),
                    "terminal claim CAS fault boundaries were not both observed");
            committed = result.publishedTicket();
            require(committed.claims().equals(releasedClaims),
                    "terminal claim CAS did not publish the requested claim group");
            require(committed.state() == orphaned.state()
                            && committed.identity().equals(orphaned.identity())
                            && committed.budget().equals(orphaned.budget())
                            && committed.plan().equals(orphaned.plan())
                            && committed.checkpoint().equals(orphaned.checkpoint())
                            && committed.recovery().equals(orphaned.recovery())
                            && committed.completion().equals(orphaned.completion()),
                    "terminal claim CAS changed immutable task state");

            require(await(store.compareAndSetTerminalClaimsAsync(operationId,
                    ChainTicketStore.ExpectedVersion.of(orphaned), expectedClaims,
                    releasedClaims, gate)).status() == TicketMutationResult.Status.STALE_REVISION,
                    "committed terminal claim CAS accepted the pre-commit revision");
        }
        try (ChainTicketStore reopened = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            require(await(reopened.loadAtStartupAsync()).success(),
                    "terminal claim restart load failed");
            require(reopened.get(operationId).orElseThrow().equals(committed),
                    "after-terminal-claim fault hid the durable committed claim revision");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void duplicateCashInProducesOneLease() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-lease-");
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            ChainTicket pending = fixture(ChainTicketState.PENDING_CASH_IN,
                    UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            OperationMutationGate gate = new OperationMutationGate(pending.operationId());
            require(await(store.createAsync(pending, gate)).committed(), "pending ticket create failed");
            OperationExecutionRegistry owners = new OperationExecutionRegistry(RecoveryFaultInjector.NONE);
            TicketLeaseService leases = new TicketLeaseService(owners, RecoveryFaultInjector.NONE);
            UUID coordinator = UUID.randomUUID();
            ChainTicketStore.ExpectedVersion expected = ChainTicketStore.ExpectedVersion.of(pending);
            TicketMutationResult first = await(leases.acquireCashInAsync(store, pending.operationId(), expected,
                    coordinator, STARTUP_EPOCH_MS, 5_000L, gate));
            TicketMutationResult duplicate = await(leases.acquireCashInAsync(store, pending.operationId(), expected,
                    coordinator, STARTUP_EPOCH_MS, 5_000L, gate));
            require(first.committed() && !duplicate.committed(), "duplicate cash-in acquired two leases");
            ChainTicket leased = store.get(pending.operationId()).orElseThrow();
            require(leased.state() == ChainTicketState.VALIDATING
                    && coordinator.equals(leased.ownership().leaseOwner()), "cash-in lease was not authoritative");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void writeFailureNeverPublishes() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-fault-");
        RecoveryFaultInjector.OneShot fault = new RecoveryFaultInjector.OneShot(
                EnumSet.of(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE));
        try (ChainTicketStore store = store(root, fault, STARTUP_EPOCH_MS)) {
            ChainTicket ticket = fixture(ChainTicketState.PLAN_ACCEPTING,
                    UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            TicketMutationResult result = await(store.createAsync(ticket,
                    new OperationMutationGate(ticket.operationId())));
            require(result.status() == TicketMutationResult.Status.WRITE_FAILED,
                    "injected write failure did not return WRITE_FAILED");
            require(store.get(ticket.operationId()).isEmpty(), "failed candidate was published");
            require(!Files.exists(store.ticketFile(ticket.operationId())), "failed candidate reached disk");
            require(fault.observed(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE),
                    "write fault boundary was not observed");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void startupDispositionAndQuarantineAreExact() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-startup-");
        ChainTicketCodec codec = new ChainTicketCodec();
        Map<UUID, ChainTicketState> expected = new LinkedHashMap<>();
        Path tickets = ticketsRoot(root);
        Files.createDirectories(tickets);
        for (ChainTicketState state : ChainTicketState.values()) {
            UUID operation = UUID.randomUUID();
            ChainTicket ticket = fixture(state, operation, UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            Files.write(tickets.resolve(operation + ".json"), codec.encode(ticket));
            ChainTicketState target;
            if (state == ChainTicketState.PLAN_ACCEPTING) target = ChainTicketState.FAILED;
            else if (state == ChainTicketState.COMPLETING) target = ChainTicketState.SUCCEEDED;
            else if (state.isTerminal()) target = state;
            else target = ChainTicketState.ORPHANED;
            expected.put(operation, target);
        }

        UUID incompleteOperation = UUID.randomUUID();
        ChainTicket completing = fixture(ChainTicketState.COMPLETING, incompleteOperation,
                UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        ChainTicket incomplete = new ChainTicket(completing.identity(), completing.budget(), completing.plan(),
                completing.checkpoint(), completing.claims(), completing.recovery(), completing.ownership(),
                ChainTicket.CompletionGroup.empty());
        Files.write(tickets.resolve(incompleteOperation + ".json"), codec.encode(incomplete));
        expected.put(incompleteOperation, ChainTicketState.ORPHANED);

        UUID corruptOperation = UUID.randomUUID();
        Files.writeString(tickets.resolve(corruptOperation + ".json"), "{}", StandardCharsets.UTF_8);
        UUID unknownOperation = UUID.randomUUID();
        ChainTicket unknownBase = fixture(ChainTicketState.PLAN_ACCEPTING, unknownOperation,
                UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        String unknownJson = new String(codec.encode(unknownBase), StandardCharsets.UTF_8);
        Files.writeString(tickets.resolve(unknownOperation + ".json"),
                unknownJson.substring(0, unknownJson.length() - 1) + ",\"futureExecutable\":1}",
                StandardCharsets.UTF_8);
        UUID newerOperation = UUID.randomUUID();
        ChainTicket newerBase = fixture(ChainTicketState.PLAN_ACCEPTING, newerOperation,
                UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        String newerJson = new String(codec.encode(newerBase), StandardCharsets.UTF_8)
                .replaceFirst(
                        "\"schemaVersion\":" + RecoverySchema.TICKET_SCHEMA_VERSION,
                        "\"schemaVersion\":" + (RecoverySchema.TICKET_SCHEMA_VERSION + 1));
        Files.writeString(tickets.resolve(newerOperation + ".json"), newerJson, StandardCharsets.UTF_8);
        UUID oversizedOperation = UUID.randomUUID();
        Files.write(tickets.resolve(oversizedOperation + ".json"),
                new byte[RecoverySchema.MAX_ENCODED_TICKET_BYTES + 1]);
        UUID unsupportedOperation = UUID.randomUUID();
        ChainTicket unsupported = fixture(ChainTicketState.PLAN_ACCEPTING, unsupportedOperation,
                UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        Files.write(tickets.resolve(unsupportedOperation + ".json"), codec.encode(unsupported));

        UUID staleOperation = UUID.randomUUID();
        ChainTicket stale = fixture(ChainTicketState.PLAN_ACCEPTING, staleOperation,
                UUID.randomUUID(), STARTUP_EPOCH_MS, false);
        Path validTemp = tickets.resolve(staleOperation + ".json.tmp-" + UUID.randomUUID());
        Files.write(validTemp, codec.encode(stale));

        try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                RecoveryFaultInjector.NONE, () -> STARTUP_EPOCH_MS, "selftest",
                ticket -> ticket.operationId().equals(unsupportedOperation)
                        ? "unsupported_step_codec" : null)) {
            ChainTicketStore.StartupReport report = await(store.loadAtStartupAsync());
            require(report.success(), "startup scan failed");
            require(report.loadedTickets() == expected.size(), "startup loaded count mismatch: "
                    + report.loadedTickets() + " != " + expected.size());
            require(report.quarantinedTickets() == 5, "startup quarantine count mismatch");
            require(!Files.exists(validTemp), "validated stale temp was not discarded");
            expected.forEach((operation, state) -> require(
                    store.get(operation).map(ChainTicket::state).orElse(null) == state,
                    "startup disposition mismatch for " + operation));
            require(store.snapshot().stream().noneMatch(ticket -> ticket.state().isCashInLeaseable()),
                    "startup retained a cashable ticket");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void capsAreHardRejections() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-caps-");
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            UUID sharedBot = UUID.randomUUID();
            for (int i = 0; i < ChainTicketStore.MAX_NONTERMINAL_TICKETS_PER_BOT; i++) {
                ChainTicket ticket = fixture(ChainTicketState.PLAN_ACCEPTING,
                        UUID.randomUUID(), sharedBot, STARTUP_EPOCH_MS, false);
                require(await(store.createAsync(ticket, new OperationMutationGate(ticket.operationId()))).committed(),
                        "ticket before per-bot cap was rejected");
            }
            ChainTicket ninth = fixture(ChainTicketState.PLAN_ACCEPTING,
                    UUID.randomUUID(), sharedBot, STARTUP_EPOCH_MS, false);
            require(await(store.createAsync(ninth, new OperationMutationGate(ninth.operationId()))).status()
                    == TicketMutationResult.Status.BOT_TICKET_CAP, "per-bot cap was not enforced");

            int remaining = ChainTicketStore.MAX_TICKETS_PER_WORLD
                    - ChainTicketStore.MAX_NONTERMINAL_TICKETS_PER_BOT;
            for (int i = 0; i < remaining; i++) {
                ChainTicket ticket = fixture(ChainTicketState.PLAN_ACCEPTING,
                        UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
                require(await(store.createAsync(ticket, new OperationMutationGate(ticket.operationId()))).committed(),
                        "ticket before world cap was rejected");
            }
            ChainTicket overflow = fixture(ChainTicketState.PLAN_ACCEPTING,
                    UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            require(await(store.createAsync(overflow, new OperationMutationGate(overflow.operationId()))).status()
                    == TicketMutationResult.Status.WORLD_TICKET_CAP, "world cap was not enforced");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void terminalRetentionProtectsPendingOutbox() throws Exception {
        long oldCommit = STARTUP_EPOCH_MS - ChainTicketStore.TERMINAL_RETENTION_MS - 1L;
        Path root = Files.createTempDirectory("chain-ticket-r2-retention-");
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            ChainTicket pending = fixture(ChainTicketState.SUCCEEDED,
                    UUID.randomUUID(), UUID.randomUUID(), oldCommit, false);
            OperationMutationGate pendingGate = new OperationMutationGate(pending.operationId());
            require(await(store.createAsync(pending, pendingGate)).committed(), "pending terminal create failed");
            require(await(store.pruneAsync(pending.operationId(), ChainTicketStore.ExpectedVersion.of(pending),
                    STARTUP_EPOCH_MS, pendingGate)).status() == TicketMutationResult.Status.INVALID_CANDIDATE,
                    "pending outbox terminal was pruned");

            ChainTicket toAcknowledge = fixture(ChainTicketState.SUCCEEDED,
                    UUID.randomUUID(), UUID.randomUUID(), oldCommit, false);
            OperationMutationGate acknowledgedGate = new OperationMutationGate(toAcknowledge.operationId());
            require(await(store.createAsync(toAcknowledge, acknowledgedGate)).committed(),
                    "terminal for acknowledgement create failed");
            TicketMutationResult acknowledgement = await(store.acknowledgeOutboxAsync(
                    toAcknowledge.operationId(), ChainTicketStore.ExpectedVersion.of(toAcknowledge),
                    toAcknowledge.completion().outbox().receiptId(), acknowledgedGate));
            require(acknowledgement.committed()
                    && acknowledgement.publishedTicket().state() == ChainTicketState.SUCCEEDED
                    && acknowledgement.publishedTicket().completion().terminalOutcome()
                            .equals(toAcknowledge.completion().terminalOutcome()),
                    "outbox acknowledgement changed terminal outcome/state");
            ChainTicket acknowledged = acknowledgement.publishedTicket();
            TicketMutationResult duplicateAck = await(store.acknowledgeOutboxAsync(
                    acknowledged.operationId(), ChainTicketStore.ExpectedVersion.of(acknowledged),
                    acknowledged.completion().outbox().receiptId(), acknowledgedGate));
            require(duplicateAck.committed()
                    && duplicateAck.publishedTicket().recordRevision() == acknowledged.recordRevision(),
                    "duplicate outbox acknowledgement advanced the journal");
            TicketMutationResult pruned = await(store.pruneAsync(acknowledged.operationId(),
                    ChainTicketStore.ExpectedVersion.of(acknowledged), STARTUP_EPOCH_MS, acknowledgedGate));
            require(pruned.status() == TicketMutationResult.Status.PRUNED
                    && store.get(acknowledged.operationId()).isEmpty(), "eligible terminal was not pruned");
        } finally {
            deleteTempTree(root);
        }
    }

    private static void writesArePerTicketNotMonolithic() throws Exception {
        Path root = Files.createTempDirectory("chain-ticket-r2-shard-");
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            ChainTicket first = fixture(ChainTicketState.PLAN_ACCEPTING,
                    UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            ChainTicket second = fixture(ChainTicketState.PLAN_ACCEPTING,
                    UUID.randomUUID(), UUID.randomUUID(), STARTUP_EPOCH_MS, false);
            OperationMutationGate firstGate = new OperationMutationGate(first.operationId());
            require(await(store.createAsync(first, firstGate)).committed(), "first shard create failed");
            require(await(store.createAsync(second, new OperationMutationGate(second.operationId()))).committed(),
                    "second shard create failed");
            byte[] secondBefore = Files.readAllBytes(store.ticketFile(second.operationId()));
            TicketMutationResult revised = await(store.compareAndSetAsync(first.operationId(),
                    ChainTicketStore.ExpectedVersion.of(first),
                    (current, nonce) -> current.journalRevision(current.checkpoint(), current.claims(),
                            current.recovery(), nonce), firstGate));
            require(revised.committed(), "single-shard journal revision failed");
            require(java.util.Arrays.equals(secondBefore, Files.readAllBytes(store.ticketFile(second.operationId()))),
                    "one ticket write changed another ticket shard");
            require(!Files.exists(store.ticketsRoot().resolve("tickets.json")),
                    "monolithic tickets.json was created");
            try (var paths = Files.list(store.ticketsRoot())) {
                require(paths.filter(path -> path.getFileName().toString().endsWith(".json")).count() == 2L,
                        "per-ticket shard count mismatch");
            }
        } finally {
            deleteTempTree(root);
        }
    }

    /** Host-tolerant maximum-load guard for the server-thread enqueue and one-shard journal shape. */
    public static void maximumTicketAsyncLatencyAndWriteAmplification() throws Exception {
        final int candidateCount = 100;
        require(TicketWriteBarrier.MAX_QUEUE_DEPTH == 16,
                "ticket writer queue depth contract changed");
        require(TicketWriteBarrier.WRITE_TIMEOUT_MS == 5_000L,
                "ticket writer timeout contract changed");
        Path root = Files.createTempDirectory("chain-ticket-r2-max-load-");
        List<Long> enqueueNanos = new ArrayList<>();
        List<Long> persistenceNanos = new ArrayList<>();
        MaximumTicketCandidate calibrated = calibrateMaximumTicketCandidate(0);
        ChainTicketCodec benchmarkCodec = new ChainTicketCodec();
        require(calibrated.encodedBytes()
                        >= RecoverySchema.MAX_ENCODED_TICKET_BYTES - (8 * 1024),
                "maximum-load candidate is not near the 256 KiB codec limit");
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE, STARTUP_EPOCH_MS)) {
            for (int index = 0; index < candidateCount; index++) {
                ChainTicket ticket = index == 0 ? calibrated.ticket()
                        : maximumTicketCandidate(index, calibrated.boundaryCount(),
                        calibrated.receiptCount());
                require(benchmarkCodec.encode(ticket).length
                                >= RecoverySchema.MAX_ENCODED_TICKET_BYTES - (8 * 1024),
                        "maximum-load candidate is not near the codec limit at " + index);
                OperationMutationGate gate = new OperationMutationGate(ticket.operationId());
                long started = System.nanoTime();
                CompletionStage<TicketMutationResult> pending = store.createAsync(ticket, gate);
                long enqueued = System.nanoTime();
                TicketMutationResult result = await(pending);
                long persisted = System.nanoTime();
                require(result.committed(), "maximum-load ticket create failed at " + index);
                enqueueNanos.add(enqueued - started);
                persistenceNanos.add(persisted - started);
                try (var paths = Files.list(store.ticketsRoot())) {
                    long shards = paths.filter(path ->
                            path.getFileName().toString().endsWith(".json")).count();
                    require(shards == index + 1L,
                            "ticket create did not write exactly one new shard at " + index);
                }
                require(!Files.exists(store.ticketsRoot().resolve("tickets.json")),
                        "maximum-load write created a monolithic ticket file");
            }
            require(store.snapshot().size() == candidateCount,
                    "maximum-load snapshot count mismatch");
            require(percentile95(enqueueNanos) < TimeUnit.MILLISECONDS.toNanos(2L),
                    "server-thread enqueue p95 exceeded 2ms");
            require(enqueueNanos.stream().mapToLong(Long::longValue).max().orElseThrow()
                            <= TimeUnit.MILLISECONDS.toNanos(5L),
                    "server-thread enqueue maximum exceeded 5ms");
            require(percentile95(persistenceNanos) < TimeUnit.MILLISECONDS.toNanos(250L),
                    "end-to-end persistence p95 exceeded 250ms");
            require(persistenceNanos.stream().mapToLong(Long::longValue).max().orElseThrow()
                            <= TimeUnit.SECONDS.toNanos(2L),
                    "end-to-end persistence maximum exceeded 2s");
        } finally {
            deleteTempTree(root);
        }
    }

    private static long percentile95(List<Long> values) {
        require(!values.isEmpty(), "percentile sample is empty");
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int index = Math.max(0, (int) Math.ceil(sorted.size() * 0.95) - 1);
        return sorted.get(index);
    }

    private static MaximumTicketCandidate calibrateMaximumTicketCandidate(int seed) throws Exception {
        ChainTicketCodec codec = new ChainTicketCodec();
        List<StepBoundaryRecord> boundaries = new ArrayList<>();
        List<ResourceReceipt> receipts = new ArrayList<>();
        ChainTicket best = maximumTicketCandidate(seed, boundaries, receipts);
        int bestBytes = codec.encode(best).length;
        for (int index = 0; index < RecoverySchema.MAX_BOUNDARY_RECORDS; index++) {
            List<StepBoundaryRecord> next = new ArrayList<>(boundaries);
            next.add(maximumBoundary(index));
            try {
                ChainTicket candidate = maximumTicketCandidate(seed, next, receipts);
                int bytes = codec.encode(candidate).length;
                boundaries = next;
                best = candidate;
                bestBytes = bytes;
            } catch (ChainTicketCodec.CodecException | IllegalArgumentException atLimit) {
                break;
            }
        }
        for (int index = 0; index < RecoverySchema.MAX_RECEIPTS; index++) {
            List<ResourceReceipt> next = new ArrayList<>(receipts);
            next.add(maximumReceipt(index));
            try {
                ChainTicket candidate = maximumTicketCandidate(seed, boundaries, next);
                int bytes = codec.encode(candidate).length;
                receipts = next;
                best = candidate;
                bestBytes = bytes;
                if (bytes >= RecoverySchema.MAX_ENCODED_TICKET_BYTES - (8 * 1024)) break;
            } catch (ChainTicketCodec.CodecException | IllegalArgumentException atLimit) {
                break;
            }
        }
        return new MaximumTicketCandidate(best, boundaries.size(), receipts.size(), bestBytes);
    }

    private static ChainTicket maximumTicketCandidate(
            int seed, int boundaryCount, int receiptCount) {
        List<StepBoundaryRecord> boundaries = new ArrayList<>(boundaryCount);
        for (int index = 0; index < boundaryCount; index++) boundaries.add(maximumBoundary(index));
        List<ResourceReceipt> receipts = new ArrayList<>(receiptCount);
        for (int index = 0; index < receiptCount; index++) receipts.add(maximumReceipt(index));
        return maximumTicketCandidate(seed, boundaries, receipts);
    }

    private static ChainTicket maximumTicketCandidate(
            int seed,
            List<StepBoundaryRecord> boundaries,
            List<ResourceReceipt> receipts
    ) {
        UUID operationId = UUID.nameUUIDFromBytes(("maximum-operation-" + seed)
                .getBytes(StandardCharsets.UTF_8));
        UUID executionId = UUID.nameUUIDFromBytes(("maximum-execution-" + seed)
                .getBytes(StandardCharsets.UTF_8));
        UUID completionReceiptId = UUID.nameUUIDFromBytes(("maximum-completion-" + seed)
                .getBytes(StandardCharsets.UTF_8));
        List<StepRecoveryContract> steps = new ArrayList<>(RecoverySchema.MAX_STEPS);
        for (int index = 0; index < RecoverySchema.MAX_STEPS; index++) {
            steps.add(new StepRecoveryContract("step_" + index, index, "maximum_step", 1,
                    maximumTypedMap(), List.of(), List.of(), List.of(), ReplayClass.IDEMPOTENT,
                    RetryContract.none(), "playerengine:maximum_checkpoint",
                    "playerengine:maximum_reconciler"));
        }
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId,
                completionReceiptId, steps, List.of(), DEADLINE_EPOCH_MS, 1_200L);
        UUID attemptId = UUID.nameUUIDFromBytes(("maximum-attempt-" + seed)
                .getBytes(StandardCharsets.UTF_8));
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0, "step_0",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId, DEADLINE_EPOCH_MS, 1_200L,
                "playerengine:maximum_checkpoint", 1, maximumTypedMap(), List.of());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(),
                UUID.nameUUIDFromBytes(("maximum-bot-" + seed).getBytes(StandardCharsets.UTF_8)),
                UUID.nameUUIDFromBytes(("maximum-owner-" + seed).getBytes(StandardCharsets.UTF_8)),
                "minecraft:test_world", "minecraft:overworld", "maximum_benchmark", "test_authority");
        ChainTicket.CheckpointGroup checkpointGroup = new ChainTicket.CheckpointGroup(
                0, "step_0", boundaries.isEmpty() ? null : boundaries.get(boundaries.size() - 1),
                checkpoint, null, boundaries, receipts, List.of());
        return new ChainTicket(identity,
                new ChainTicket.BudgetGroup(CREATED_EPOCH_MS, 1L, DEADLINE_EPOCH_MS, 1_200L),
                new ChainTicket.PlanGroup(snapshot, 1L), checkpointGroup,
                new ChainTicket.ClaimGroup(List.of(), List.of(), List.of(), null, "maximum_fixture"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.PLAN_ACCEPTING, 0L, null,
                        UUID.randomUUID(), 0L, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
    }

    private static Map<String, TypedValue> maximumTypedMap() {
        Map<String, TypedValue> values = new LinkedHashMap<>();
        for (int index = 0; index < RecoverySchema.MAX_TYPED_ARGS_PER_STEP; index++) {
            values.put("arg_" + index, new TypedValue.TokenValue("x".repeat(96)));
        }
        return values;
    }

    private static StepBoundaryRecord maximumBoundary(int index) {
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), index,
                "step_" + index, RecoveryCheckpoint.Phase.COMPLETE, UUID.randomUUID(),
                DEADLINE_EPOCH_MS, 1_200L, "playerengine:maximum_checkpoint", 1,
                maximumTypedMap(), List.of());
        return new StepBoundaryRecord(UUID.randomUUID(), index, "step_" + index, index,
                StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE, checkpoint,
                String.format("%064x", index + 1L));
    }

    private static ResourceReceipt maximumReceipt(int index) {
        return new ResourceReceipt(UUID.randomUUID(), UUID.randomUUID(), "step_0", index,
                new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                        new TypedValue.CoordinateValue("minecraft:overworld", index, 64, -index),
                        "0".repeat(64), "f".repeat(64)));
    }

    private record MaximumTicketCandidate(
            ChainTicket ticket,
            int boundaryCount,
            int receiptCount,
            int encodedBytes
    ) {}

    public static ChainTicket fixture(
            ChainTicketState state,
            UUID operationId,
            UUID botUuid,
            long terminalCommittedEpochMs,
            boolean acknowledgedOutbox
    ) {
        UUID executionId = UUID.randomUUID();
        UUID completionReceiptId = UUID.randomUUID();
        UUID ownerUuid = UUID.randomUUID();
        ResourceClaim claim = new ResourceClaim(UUID.randomUUID(),
                new ResourceSelector.Exact(ResourceKey.simple("minecraft:item", "minecraft:cobblestone")),
                1L, ResourceClaim.ClaimKind.CONSUMPTIVE,
                new CustodyContract("playerengine:test_inventory", CustodyContract.Scope.OWNER_INVENTORY,
                        CustodyContract.Ownership.CONSUMED, false));
        StepRecoveryContract step = new StepRecoveryContract("step_0", 0, "test_step", 1,
                Map.of("mode", new TypedValue.TokenValue("fixture")), List.of(claim), List.of(), List.of(),
                ReplayClass.IDEMPOTENT, RetryContract.none(), "playerengine:test_checkpoint",
                "playerengine:test_reconciler");
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId,
                completionReceiptId, List.of(step), List.of(), DEADLINE_EPOCH_MS, 1_200L);
        UUID attemptId = UUID.randomUUID();
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0, "step_0",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId, DEADLINE_EPOCH_MS, 1_200L,
                "playerengine:test_checkpoint", 1, Map.of(), List.of());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), botUuid, ownerUuid, "minecraft:test_world", "minecraft:overworld",
                "test_origin", "test_authority");
        ChainTicket.BudgetGroup budget = new ChainTicket.BudgetGroup(
                CREATED_EPOCH_MS, 1L, DEADLINE_EPOCH_MS, 1_200L);
        ChainTicket.CheckpointGroup checkpointGroup = new ChainTicket.CheckpointGroup(
                0, "step_0", null, checkpoint,
                state == ChainTicketState.QUIESCING || state == ChainTicketState.HANDOFF_PREPARED
                        || state == ChainTicketState.HANDOFF_OWNED || state == ChainTicketState.INTERRUPTION_ACTIVE
                        || state == ChainTicketState.PENDING_CASH_IN ? ChainTicketState.RUNNING : null,
                List.of(), List.of(), List.of());
        ChainTicket.CompletionGroup completion;
        if (state == ChainTicketState.COMPLETING || state.isTerminal()) {
            ChainTicketState outcomeState = state == ChainTicketState.COMPLETING
                    ? ChainTicketState.SUCCEEDED : state;
            ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                    outcomeState, "fixture_terminal", terminalCommittedEpochMs);
            ChainTicket.CompletionOutbox outbox = ChainTicket.CompletionOutbox.pending(
                    completionReceiptId, "fixture_terminal");
            if (acknowledgedOutbox) outbox = outbox.acknowledged();
            completion = ChainTicket.CompletionGroup.complete(operationId, outcome, outbox);
        } else {
            completion = ChainTicket.CompletionGroup.empty();
        }
        UUID leaseOwner = state.isMutating() ? UUID.randomUUID() : null;
        long leaseExpiry = state.isMutating() ? DEADLINE_EPOCH_MS : 0L;
        DesiredClaim desiredClaim = DesiredClaim.live(claim, "step_0", 0, true,
                DesiredClaim.Mode.CONSUME, CustodyIdentity.of(claim.custody(), "fixture_custody"), List.of());
        return new ChainTicket(identity, budget, new ChainTicket.PlanGroup(snapshot, 1L), checkpointGroup,
                new ChainTicket.ClaimGroup(List.of(desiredClaim), List.of(), null, "fixture_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(state, 0L, leaseOwner, UUID.randomUUID(),
                        leaseExpiry, UUID.randomUUID()),
                completion);
    }

    private static ChainTicketStore store(
            Path root,
            RecoveryFaultInjector faults,
            long clockEpochMs
    ) {
        return new ChainTicketStore(root, Runnable::run, faults, () -> clockEpochMs, "selftest",
                ticket -> null);
    }

    private static Path ticketsRoot(Path worldRoot) {
        return worldRoot.resolve("player2npc").resolve("persistentdata").resolve("taskresume")
                .resolve("v1").resolve("tickets");
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10L, TimeUnit.SECONDS);
    }

    private static void expectCodecFailure(
            ChainTicketCodec codec,
            byte[] bytes,
            ChainTicketCodec.Reason... expectedReasons
    ) throws Exception {
        try {
            codec.decode(bytes);
            throw new AssertionError("invalid ticket decoded successfully");
        } catch (ChainTicketCodec.CodecException expected) {
            require(java.util.Arrays.asList(expectedReasons).contains(expected.reason()),
                    "unexpected codec reason " + expected.reason());
        }
    }

    private static void expectFailure(ThrowingRunnable action, String message) throws Exception {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void deleteTempTree(Path root) throws IOException {
        if (root == null || root.getFileName() == null
                || !root.getFileName().toString().startsWith("chain-ticket-r2-")) {
            throw new IOException("refusing to delete non-test path");
        }
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
