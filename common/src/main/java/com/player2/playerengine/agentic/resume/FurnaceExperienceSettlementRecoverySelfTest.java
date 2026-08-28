package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.UUID;

/** Pure recovery checks for legacy defaults, ordinal identity, and terminal receipt progression. */
public final class FurnaceExperienceSettlementRecoverySelfTest {
    private static final UUID OPERATION = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID EXECUTION = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID STEP_ATTEMPT = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID OUTPUT = UUID.fromString("00000000-0000-0000-0000-000000000004");
    private static final UUID RECEIPT = UUID.fromString("00000000-0000-0000-0000-000000000005");
    private static final String PAYLOAD_SHA =
            "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";

    private FurnaceExperienceSettlementRecoverySelfTest() {}

    public static void runAll() {
        require(List.of(FurnaceExperienceSettlementReceipt.Phase.values()).equals(List.of(
                        FurnaceExperienceSettlementReceipt.Phase.NOT_DUE,
                        FurnaceExperienceSettlementReceipt.Phase.INAPPLICABLE_NO_PORT,
                        FurnaceExperienceSettlementReceipt.Phase.ARMED,
                        FurnaceExperienceSettlementReceipt.Phase.NO_ITEM_EFFECT,
                        FurnaceExperienceSettlementReceipt.Phase.LEDGER_PRESERVED,
                        FurnaceExperienceSettlementReceipt.Phase.APPLIED,
                        FurnaceExperienceSettlementReceipt.Phase.RELEASED,
                        FurnaceExperienceSettlementReceipt.Phase.ZERO,
                        FurnaceExperienceSettlementReceipt.Phase.AMBIGUOUS)),
                "settlement phase vocabulary drifted");

        CreditIntent legacy = new CreditIntent(
                UUID.randomUUID(), OPERATION, EXECUTION, "smelt", STEP_ATTEMPT, OUTPUT, RECEIPT,
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1L,
                custody("source"), "minecraft:overworld", 10L, custody("target"),
                1L, 1L, 0L, digest(), CreditIntent.State.PREPARED, "",
                CustodyTransferJournal.none());
        require(legacy.withdrawalOrdinal() == 0L, "legacy ordinal did not default to zero");
        require(legacy.settlementReceipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.NOT_DUE,
                "legacy receipt did not default to NOT_DUE");

        UUID parent = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        UUID first = ClaimBackedReservationService.deriveWithdrawalId(parent, attempt, 0L, "intent");
        UUID retry = ClaimBackedReservationService.deriveWithdrawalId(parent, attempt, 0L, "intent");
        UUID second = ClaimBackedReservationService.deriveWithdrawalId(parent, attempt, 1L, "intent");
        require(first.equals(retry), "retry did not resume the prepared identity");
        require(!first.equals(second), "second withdrawal reused the first identity");

        CreditIntent armed = CreditIntent.prepared(
                UUID.randomUUID(), OPERATION, EXECUTION, "smelt", STEP_ATTEMPT, OUTPUT,
                UUID.randomUUID(), 4L, FurnaceExperienceSettlementReceipt.armed(),
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1L,
                custody("source"), "minecraft:overworld", 10L, custody("target"),
                1L, 1L, 0L, digest());
        require(armed.withdrawalOrdinal() == 4L, "prepared ordinal was not retained");
        CreditIntent applied = armed.withSettlementReceipt(
                FurnaceExperienceSettlementReceipt.applied());
        require(applied.settlementReceipt().phase() == FurnaceExperienceSettlementReceipt.Phase.APPLIED,
                "armed receipt did not advance to APPLIED");
        require(armed.withSettlementReceipt(FurnaceExperienceSettlementReceipt.inapplicableNoPort())
                        .settlementReceipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.INAPPLICABLE_NO_PORT,
                "armed receipt did not support the no-port terminal path");
        CreditIntent ambiguousArmed = armed.withSettlementReceipt(
                FurnaceExperienceSettlementReceipt.ambiguous());
        require(ambiguousArmed.state() == CreditIntent.State.PREPARED
                        && ambiguousArmed.settlementReceipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.AMBIGUOUS,
                "ambiguous ARMED receipt did not remain durable pending reconciliation");
        CustodyTransferJournal completeJournal = new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER,
                CustodyTransferJournal.Phase.DESTINATION_COMMITTED,
                UUID.randomUUID(), UUID.randomUUID(),
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1L,
                "fixture_payload_v1", "eA==", PAYLOAD_SHA, 1L, 0L,
                List.of(new CustodyTransferJournal.SlotPlan(
                        0, ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1L, 1L, PAYLOAD_SHA)),
                List.of(new CustodyTransferJournal.SlotPlan(
                        1, ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 0L, 1L, PAYLOAD_SHA)));
        expectFailure(() -> new CreditIntent(
                        UUID.randomUUID(), OPERATION, EXECUTION, "smelt", STEP_ATTEMPT, OUTPUT,
                        RECEIPT, ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1L,
                        custody("source"), "minecraft:overworld", 10L, custody("target"),
                        1L, 1L, 0L, digest(), CreditIntent.State.APPLIED, "applied",
                        completeJournal, 4L, FurnaceExperienceSettlementReceipt.armed()),
                "APPLIED credit accepted a non-terminal settlement receipt");
        expectFailure(() -> armed.withSettlementReceipt(
                FurnaceExperienceSettlementReceipt.notDue()),
                "armed receipt regressed to NOT_DUE");
        expectFailure(() -> new CreditIntent(
                UUID.randomUUID(), OPERATION, EXECUTION, "smelt", STEP_ATTEMPT, OUTPUT,
                RECEIPT, ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1L,
                custody("source"), "minecraft:overworld", 10L, custody("target"),
                1L, 1L, 0L, digest(), CreditIntent.State.PREPARED, "",
                CustodyTransferJournal.none(), -1L, FurnaceExperienceSettlementReceipt.armed()),
                "negative withdrawal ordinal accepted");

        FurnaceExperienceSettlementReceipt mismatched =
                FurnaceExperienceSettlementReceipt.applied();
        expectFailure(() -> new FurnaceExperienceSettlementReceipt(
                mismatched.phase(), FurnaceExperienceSettlementReceipt.Evidence.NONE),
                "phase accepted an unbounded/mismatched evidence token");
    }

    private static CustodyIdentity custody(String token) {
        return new CustodyIdentity("playerengine:test", CustodyContract.Scope.VANILLA_CONTAINER, token);
    }

    private static InventoryDigest digest() {
        return new InventoryDigest(0L, InventoryDigest.Freshness.FRESH,
                "0000000000000000000000000000000000000000000000000000000000000000",
                0, 0L, 0L);
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("FurnaceExperienceSettlementRecoverySelfTest: all checks passed");
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
