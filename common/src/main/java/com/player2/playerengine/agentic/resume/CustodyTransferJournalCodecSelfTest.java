package com.player2.playerengine.agentic.resume;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** Deterministic coverage for both persisted custody-transfer intent directions. */
public final class CustodyTransferJournalCodecSelfTest {
    private CustodyTransferJournalCodecSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        bothIntentDirectionsRoundTripEveryBoundedField();
        missingLegacyJournalDefaultsToNoneButUnknownJournalFieldsFailClosed();
        oversizedPayloadIsRejectedBeforeEncoding();
    }

    private static void bothIntentDirectionsRoundTripEveryBoundedField() throws Exception {
        ChainTicket rich = transferTicket();
        ChainTicketCodec codec = new ChainTicketCodec();
        byte[] encoded = codec.encode(rich);
        require(codec.decode(encoded).equals(rich), "custody transfer journals did not round-trip");
        String json = new String(encoded, StandardCharsets.UTF_8);
        for (String field : List.of("protocol", "phase", "sourceReceiptId",
                "destinationReceiptId", "resource", "units", "payloadCodecId",
                "payloadBase64", "payloadSha256", "preSourceResourceUnits",
                "preDestinationResourceUnits", "sourceSlots", "destinationSlots",
                "sourceProgressSlots", "destinationEscrowSlots", "destinationProgressSlots",
                "destinationInstalledSlots", "furnaceOutputLock",
                "expectedOutputPayloadBase64", "expectedOutputPayloadSha256",
                "restoreOutputPayloadBase64", "restoreOutputPayloadSha256")) {
            require(json.contains("\"" + field + "\""),
                    "custody transfer codec omitted " + field);
        }
        require(json.contains("OWNER_TO_CONTAINER") && json.contains("CONTAINER_TO_OWNER"),
                "custody transfer codec omitted one protocol direction");
    }

    private static void missingLegacyJournalDefaultsToNoneButUnknownJournalFieldsFailClosed()
            throws Exception {
        ChainTicket rich = transferTicket();
        ChainTicketCodec codec = new ChainTicketCodec();
        JsonObject legacy = JsonParser.parseString(new String(codec.encode(rich), StandardCharsets.UTF_8))
                .getAsJsonObject();
        JsonObject claims = legacy.getAsJsonObject("claims");
        claims.getAsJsonArray("effectIntents").get(0).getAsJsonObject().remove("transferJournal");
        JsonObject legacyCredit = claims.getAsJsonArray("creditIntents").get(0).getAsJsonObject();
        legacyCredit.remove("transferJournal");
        legacyCredit.remove("withdrawalOrdinal");
        legacyCredit.remove("settlementReceipt");
        ChainTicket migrated = codec.decode(legacy.toString().getBytes(StandardCharsets.UTF_8));
        require(migrated.claims().effectIntents().get(0).transferJournal().protocol()
                        == CustodyTransferJournal.Protocol.NONE
                        && migrated.claims().creditIntents().get(0).transferJournal().protocol()
                        == CustodyTransferJournal.Protocol.NONE,
                "legacy intent did not receive an empty transfer journal");
        require(migrated.claims().creditIntents().get(0).withdrawalOrdinal() == 0L
                        && migrated.claims().creditIntents().get(0).settlementReceipt().phase()
                                == FurnaceExperienceSettlementReceipt.Phase.NOT_DUE,
                "legacy credit did not receive the zero-ordinal NOT_DUE settlement default");

        JsonObject legacyProgress = JsonParser.parseString(
                new String(codec.encode(rich), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject legacyJournal = legacyProgress.getAsJsonObject("claims")
                .getAsJsonArray("effectIntents").get(0).getAsJsonObject()
                .getAsJsonObject("transferJournal");
        legacyJournal.remove("sourceProgressSlots");
        legacyJournal.remove("destinationEscrowSlots");
        legacyJournal.remove("destinationProgressSlots");
        legacyJournal.remove("destinationInstalledSlots");
        legacyJournal.remove("furnaceOutputLock");
        CustodyTransferJournal migratedJournal = codec.decode(
                legacyProgress.toString().getBytes(StandardCharsets.UTF_8))
                .claims().effectIntents().get(0).transferJournal();
        require(!migratedJournal.complete()
                        && migratedJournal.sourceProgressSlots() == migratedJournal.sourceSlots().size()
                        && migratedJournal.destinationEscrowSlots()
                                == migratedJournal.destinationSlots().size()
                        && migratedJournal.destinationProgressSlots()
                                == migratedJournal.destinationSlots().size()
                        && migratedJournal.destinationInstalledSlots() == 0
                        && !migratedJournal.furnaceOutputLock().active(),
                "legacy committed journal synthesized a post-install receipt or output lock");

        JsonObject forged = JsonParser.parseString(new String(codec.encode(rich), StandardCharsets.UTF_8))
                .getAsJsonObject();
        forged.getAsJsonObject("claims").getAsJsonArray("effectIntents").get(0)
                .getAsJsonObject().getAsJsonObject("transferJournal")
                .addProperty("futureExecutableField", true);
        try {
            codec.decode(forged.toString().getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("unknown custody transfer field decoded successfully");
        } catch (ChainTicketCodec.CodecException expected) {
            require(expected.reason() == ChainTicketCodec.Reason.UNKNOWN_EXECUTABLE_FIELD,
                    "unknown custody transfer field produced the wrong codec reason");
        }
    }

    private static void oversizedPayloadIsRejectedBeforeEncoding() {
        try {
            transfer(CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER,
                    "A".repeat(CustodyTransferJournal.MAX_PAYLOAD_BASE64_CHARS + 1));
            throw new AssertionError("oversized custody payload was accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static ChainTicket transferTicket() {
        ChainTicket base = ChainTicketStoreSelfTest.fixture(ChainTicketState.PLAN_ACCEPTING,
                UUID.randomUUID(), UUID.randomUUID(), 1_700_000_086_400L, false);
        DesiredClaim claim = base.claims().desiredClaims().get(0);
        ResourceKey resource = claim.claim().selector().species().get(0);
        StepRecoveryContract originalStep = base.plan().snapshot().steps().get(0);
        ResourceEffect output = new ResourceEffect(UUID.randomUUID(), UUID.randomUUID(),
                claim.claim().selector(), new YieldContract.FixedBatch(1L), 1L,
                "playerengine:test_verifier");
        StepRecoveryContract step = new StepRecoveryContract(
                originalStep.stepId(), originalStep.order(), originalStep.kind(),
                originalStep.codecVersion(), originalStep.canonicalArgs(), originalStep.inputs(),
                List.of(output), originalStep.worldEffects(), originalStep.replayClass(),
                originalStep.retry(), originalStep.checkpointCodecId(), originalStep.reconcilerId());
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(
                base.operationId(), base.identity().executionId(),
                base.identity().completionReceiptId(), List.of(step), List.of(),
                base.budget().absoluteHardDeadlineEpochMs(),
                base.budget().originalActiveTickBudget());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                base.identity().schemaVersion(), base.operationId(), base.identity().executionId(),
                base.identity().completionReceiptId(), snapshot.semanticPlanHash(), base.botUuid(),
                base.identity().ownerUuid(), base.identity().worldId(), base.identity().dimensionId(),
                base.identity().interruptionOriginToken(), base.identity().interruptionAuthorityToken());
        InventoryDigest digest = new InventoryDigest(1L, InventoryDigest.Freshness.FRESH,
                "0".repeat(64), 1, 1L, 0L);
        CustodyTransferJournal effectJournal = transfer(
                CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER, "eA==");
        EffectIntent effect = EffectIntent.prepared(UUID.randomUUID(), base.operationId(),
                claim.consumerStepId(), base.checkpoint().current().attemptId(), claim, 1L,
                digest, List.of(new ClaimAllocation.ResourceAmount(resource, 1L)))
                .withTransferJournal(effectJournal);
        effect = effect.withTransferJournal(
                effect.transferJournal().acknowledgeFurnaceOutputLock());
        effect = effect.withTransferJournal(effect.transferJournal().acknowledgeNextSourceSlot());
        effect = effect.withTransferJournal(effect.transferJournal().advance(
                CustodyTransferJournal.Phase.SOURCE_REMOVED));
        effect = effect.withTransferJournal(
                effect.transferJournal().acknowledgeNextDestinationEscrow());
        effect = effect.withTransferJournal(effect.transferJournal().advance(
                CustodyTransferJournal.Phase.DESTINATION_COMMITTED));
        effect = effect.withTransferJournal(
                effect.transferJournal().authorizeNextDestinationInstall());
        CreditIntent credit = CreditIntent.prepared(UUID.randomUUID(), base.operationId(),
                base.identity().executionId(), claim.consumerStepId(),
                base.checkpoint().current().attemptId(), output.effectId(), UUID.randomUUID(),
                resource, 1L, claim.custodyIdentity(), "minecraft:overworld", 0L,
                claim.custodyIdentity(), 1L, 1L, 0L, digest)
                .withTransferJournal(transfer(
                        CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER, "eA=="));
        return new ChainTicket(identity, base.budget(), new ChainTicket.PlanGroup(snapshot, 1L),
                base.checkpoint(),
                new ChainTicket.ClaimGroup(List.of(claim), List.of(effect), List.of(credit),
                        base.claims().lastReconciliation(), "transfer_codec_fixture"),
                base.recovery(), base.ownership(), base.completion());
    }

    private static CustodyTransferJournal transfer(
            CustodyTransferJournal.Protocol protocol,
            String payload
    ) {
        ResourceKey resource = ResourceKey.simple("minecraft:item", "minecraft:cobblestone");
        return new CustodyTransferJournal(protocol, CustodyTransferJournal.Phase.PLANNED,
                UUID.randomUUID(), UUID.randomUUID(), resource, 1L,
                "item_stack_v1", payload, "b".repeat(64), 1L, 0L,
                List.of(new CustodyTransferJournal.SlotPlan(
                        0, resource, 1L, 1L, "c".repeat(64))),
                List.of(new CustodyTransferJournal.SlotPlan(
                        1, resource, 1L, 1L, "d".repeat(64))),
                0, 0, 0, 0,
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        UUID.randomUUID(), "", "", "", ""));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
