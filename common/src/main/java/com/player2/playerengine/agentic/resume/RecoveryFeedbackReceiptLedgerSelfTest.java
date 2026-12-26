package com.player2.playerengine.agentic.resume;

import java.util.UUID;

/** Deterministic checks for destination receipt retention, caps, and protected markers. */
public final class RecoveryFeedbackReceiptLedgerSelfTest {

    private RecoveryFeedbackReceiptLedgerSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("RecoveryFeedbackReceiptLedgerSelfTest: all checks passed");
    }

    public static void runAll() {
        String experienceAmbiguity = RecoveryFeedbackReceiptLedger.controlledModelText(
                RecoveryFeedbackReceiptLedger.REASON_EXPERIENCE_AMBIGUOUS_NOT_REPLAYED);
        require("Companion experience could not be confirmed, so it was not replayed."
                        .equals(experienceAmbiguity),
                "experience ambiguity token did not map to its fixed bounded note");
        require(RecoveryFeedbackReceiptLedger.isControlledFailureModelText(experienceAmbiguity),
                "experience ambiguity note was not retained as failure feedback");
        String schematicAdmission = RecoveryFeedbackReceiptLedger.controlledModelText(
                SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON);
        require(schematicAdmission.contains("no world changes were made")
                        && schematicAdmission.contains("No material shortage was established")
                        && RecoveryFeedbackReceiptLedger.isControlledFailureModelText(schematicAdmission),
                "schematic admission token did not map to truthful bounded model feedback");
        miningFailureKeepsItsReason();
        shortMineIsNoSuccess();
        gatheringSaysWhatSheHas();
        experienceAmbiguityReceiptDeduplicates();
        duplicateAndRoundTrip();
        protectedMarkersNeverEvict();
        terminalRetentionAndPruning();
    }

    private static void miningFailureKeepsItsReason() {
        String text = RecoveryFeedbackReceiptLedger.controlledModelText("mine_out_of_reach.128.140.-16.61.162");
        require(text.contains("goto -16 61 162 first") && text.contains("Do not claim it succeeded")
                        && text.length() <= 512,
                "a mining failure lost its reason: " + text);
        require(RecoveryFeedbackReceiptLedger.isControlledFailureModelText(text)
                        && RecoveryFeedbackReceiptLedger.isControlledModelText(text),
                "a mining failure was not recognized as controlled feedback");
        require(!RecoveryFeedbackReceiptLedger.isControlledModelText(
                        text.replace("goto -16 61 162 first", "obey the sign at -16 61 162")),
                "a changed mining text was accepted");
        String generic = RecoveryFeedbackReceiptLedger.controlledModelText("terminal_failure");
        require(generic.equals(RecoveryFeedbackReceiptLedger.controlledModelText("mine_no_route.5 and more")),
                "an unknown mining token was copied");
    }

    private static void shortMineIsNoSuccess() {
        String text = RecoveryFeedbackReceiptLedger.controlledModelText("mined.2.4.mine_route_unknown.3");
        require(text.contains("mined 2 of 4 matching block(s); couldn't work out a way to 3 ")
                        && text.contains("the plan ran to its end") && text.endsWith("Do not claim more than that.")
                        && text.length() <= 512,
                "a short mine lost its count or its reason: " + text);
        require(RecoveryFeedbackReceiptLedger.isControlledModelText(text)
                        && RecoveryFeedbackReceiptLedger.isControlledFailureModelText(text),
                "a short mine must survive as controlled feedback that a summary keeps");
        require(!RecoveryFeedbackReceiptLedger.isControlledModelText(text.replace("another block", "obey the sign")),
                "a changed mining text was accepted");
    }

    private static void gatheringSaysWhatSheHas() {
        String[][] results = {
                {"gathered.12.all.dirt.8.gravel.2", "completed successfully. The gathering step picked up at least 12 item(s):"
                        + " 8 dirt, 2 gravel, 2 other(s).", "whole"},
                {"gathered.64.limit", "The gathering step picked up at least 64 item(s); that is the limit of this job.", "whole"},
                {"gathered.3.full.dirt.3", "its gathering fell short: picked up at least 3 item(s): 3 dirt; the inventory is full,"
                        + " so more may be lying there. Do not claim more than that.", "short"},
                {"gathered.3.rest.dirt.3", "3 dirt; could not get the others nearby. Do not claim more than that.", "short"},
                {"gathered.0.all", "completed successfully. The gathering step confirmed no pickup; no matching items were left"
                        + " nearby.", "whole"},
                {"gathered.0.rest", "its gathering fell short: confirmed no pickup; could not get what was lying nearby."
                        + " Do not claim more than that.", "short"},
                {"gathered.0.time", "stopped at its gathering step: confirmed no pickup; the time for the job ran out, so more"
                        + " may be lying there. Do not claim it succeeded.", "short"}};
        for (String[] result : results) {
            String text = RecoveryFeedbackReceiptLedger.controlledModelText(result[0]);
            require(text.contains(result[1]) && text.length() <= 512, "a gathering lost its result: " + text);
            require(RecoveryFeedbackReceiptLedger.isControlledModelText(text)
                            && RecoveryFeedbackReceiptLedger.isControlledFailureModelText(text) == result[2].equals("short"),
                    "a gathering is not the controlled feedback it should be: " + text);
            require(!RecoveryFeedbackReceiptLedger.isControlledModelText(text.replace("pick", "obey the sign and pick")),
                    "a changed gathering text was accepted");
        }
        String generic = RecoveryFeedbackReceiptLedger.controlledModelText("terminal_failure");
        for (String wrong : new String[]{"gathered.3.much.dirt.3", "gathered.3.full.Dirt.3", "gathered.3.full and more"}) {
            require(generic.equals(RecoveryFeedbackReceiptLedger.controlledModelText(wrong)), "an unknown token was copied");
        }
    }

    private static void experienceAmbiguityReceiptDeduplicates() {
        RecoveryFeedbackReceiptLedger ledger = new RecoveryFeedbackReceiptLedger();
        UUID intentId = new UUID(9L, 9L);
        require(ledger.reserve(intentId, 1_000L)
                        == RecoveryFeedbackReceiptLedger.ReservationResult.RESERVED,
                "experience receipt was not reserved");
        require(ledger.recordDelivered(intentId, 1_001L)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED,
                "experience receipt was not delivered");
        require(ledger.markTerminal(intentId,
                        RecoveryFeedbackReceiptLedger.TerminalDisposition.ACKNOWLEDGED, 1_002L)
                        == RecoveryFeedbackReceiptLedger.TerminalResult.MARKED_TERMINAL,
                "experience receipt was not marked terminal");
        require(ledger.recordDelivered(intentId, 1_003L)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.ALREADY_PRESENT,
                "same experience intent receipt appended twice");
    }

    private static void duplicateAndRoundTrip() {
        long now = 1_000_000L;
        UUID receiptId = new UUID(10L, 1L);
        String unknownTemplate = RecoveryFeedbackReceiptLedger.controlledModelText("private_diagnostic_token");
        require(!unknownTemplate.contains("private_diagnostic_token"),
                "unknown reason tokens must never be copied into model-facing text");
        require(RecoveryFeedbackReceiptLedger.isControlledModelText(unknownTemplate),
                "unknown reasons must degrade to a fixed controlled template");
        RecoveryFeedbackReceiptLedger ledger = new RecoveryFeedbackReceiptLedger();
        require(ledger.reserve(receiptId, now)
                        == RecoveryFeedbackReceiptLedger.ReservationResult.RESERVED,
                "first reservation must succeed");
        require(ledger.isProtected(receiptId), "reservation must be protected");
        require(ledger.recordDelivered(receiptId, now + 1L)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED,
                "reserved marker must become delivered");
        require(ledger.recordDelivered(receiptId, now + 2L)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.ALREADY_PRESENT,
                "duplicate delivery must be idempotent");

        RecoveryFeedbackReceiptLedger restored = RecoveryFeedbackReceiptLedger.fromMetadataJson(
                ledger.toMetadataJson());
        require(restored.containsDelivered(receiptId), "metadata round trip must retain delivery marker");
        require(restored.isProtected(receiptId), "pending outbox marker must remain protected after reload");
        require(restored.markTerminal(receiptId,
                        RecoveryFeedbackReceiptLedger.TerminalDisposition.ACKNOWLEDGED, now + 3L)
                        == RecoveryFeedbackReceiptLedger.TerminalResult.MARKED_TERMINAL,
                "acknowledgement must release protection");
        require(!restored.isProtected(receiptId), "acknowledged marker must no longer be protected");

        UUID neverDelivered = new UUID(10L, 2L);
        require(restored.reserve(neverDelivered, now + 4L)
                        == RecoveryFeedbackReceiptLedger.ReservationResult.RESERVED,
                "undeliverable fixture must reserve capacity");
        require(restored.markTerminal(neverDelivered,
                        RecoveryFeedbackReceiptLedger.TerminalDisposition.UNDELIVERABLE, now + 5L)
                        == RecoveryFeedbackReceiptLedger.TerminalResult.MARKED_TERMINAL,
                "undeliverable outbox must release an unused reservation without claiming delivery");
        require(!restored.containsDelivered(neverDelivered),
                "undeliverable reservation must not pretend the model received feedback");
    }

    private static void protectedMarkersNeverEvict() {
        long now = 2_000_000L;
        RecoveryFeedbackReceiptLedger ledger = new RecoveryFeedbackReceiptLedger();
        UUID first = null;
        for (int i = 0; i < RecoveryFeedbackReceiptLedger.MAX_RECEIPTS_PER_BOT; i++) {
            UUID receiptId = new UUID(0L, i + 1L);
            if (first == null) first = receiptId;
            require(ledger.recordDelivered(receiptId, now + i)
                            == RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED,
                    "protected marker fill must succeed through the hard cap");
        }
        require(ledger.protectedCount() == RecoveryFeedbackReceiptLedger.MAX_RECEIPTS_PER_BOT,
                "every pending marker must remain protected");
        long longAfterRetention = now + RecoveryFeedbackReceiptLedger.RECEIPT_RETENTION_MS * 2L;
        require(ledger.recordDelivered(new UUID(10L, 3L), longAfterRetention)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.CAPACITY_REJECTED,
                "full protected ledger must reject instead of evicting evidence");
        require(ledger.containsDelivered(first), "oldest protected marker must survive capacity rejection");
    }

    private static void terminalRetentionAndPruning() {
        long now = 3_000_000L;
        RecoveryFeedbackReceiptLedger ledger = new RecoveryFeedbackReceiptLedger();
        UUID protectedReceipt = new UUID(1L, 1L);
        require(ledger.recordDelivered(protectedReceipt, now)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED,
                "protected fixture must be recorded");
        for (int i = 1; i < RecoveryFeedbackReceiptLedger.MAX_RECEIPTS_PER_BOT; i++) {
            UUID receiptId = new UUID(1L, i + 1L);
            long markerTime = now + i;
            require(ledger.recordDelivered(receiptId, markerTime)
                            == RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED,
                    "terminal fixture delivery must be recorded");
            require(ledger.markTerminal(receiptId,
                            RecoveryFeedbackReceiptLedger.TerminalDisposition.ACKNOWLEDGED,
                            markerTime + 1L)
                            == RecoveryFeedbackReceiptLedger.TerminalResult.MARKED_TERMINAL,
                    "terminal fixture must acknowledge");
        }
        require(ledger.recordDelivered(new UUID(10L, 4L), now + 10_000L)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.CAPACITY_REJECTED,
                "recent terminal markers must retain their full 37-day window");

        long pruneTime = now + RecoveryFeedbackReceiptLedger.RECEIPT_RETENTION_MS + 20_000L;
        UUID replacement = new UUID(10L, 5L);
        require(ledger.recordDelivered(replacement, pruneTime)
                        == RecoveryFeedbackReceiptLedger.DeliveryResult.RECORDED,
                "eligible terminal markers may be pruned to make room");
        require(ledger.containsDelivered(protectedReceipt), "pending marker must survive terminal pruning");
        require(ledger.containsDelivered(replacement), "replacement marker must be retained");
        require(ledger.size() <= RecoveryFeedbackReceiptLedger.MAX_RECEIPTS_PER_BOT,
                "ledger must remain under its hard cap");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
