package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryProgressFingerprint;
import com.player2.playerengine.agentic.resume.ReplayClass;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.WorldEffectContract;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Pure regression checks for the live-evidence fold used by the Minecraft cash-in port. */
public final class CashInLiveReconciliationSelfTest {
    private CashInLiveReconciliationSelfTest() { }

    public static void runAll() {
        noDeficitRequiresLiveVerification();
        missingOutputRemainsUnverified();
        liveWorldEffectWithoutReceiptIsAmbiguous();
        unloadedEvidenceRequestsContextRetry();
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void noDeficitRequiresLiveVerification() {
        Fixture fixture = fixture();
        Fold fold = fold(fixture, new RecoveryOverlay.ReplayVerifiedRemainder(1L, 0L));
        require(fold.verified.contains(fixture.contract.stepId()),
                "fully live-verified completion was not retained");
        require(fold.world.get(fixture.worldEffectId)
                        == RecoveryProgressFingerprint.WorldVerification.VERIFIED,
                "live-verified world effect was not marked VERIFIED");
    }

    private static void missingOutputRemainsUnverified() {
        Fixture fixture = fixture();
        Fold fold = fold(fixture, new RecoveryOverlay.ConvertToDeficit(
                RecoveryIds.semanticId("playerengine:test_missing_output", "demand"),
                1L, "output_missing"));
        require(!fold.verified.contains(fixture.contract.stepId()),
                "missing output trusted a stale completed boundary");
        require(fold.world.get(fixture.worldEffectId)
                        == RecoveryProgressFingerprint.WorldVerification.MISSING,
                "missing output did not remain replay-visible");
    }

    private static void liveWorldEffectWithoutReceiptIsAmbiguous() {
        Fixture fixture = fixture();
        Fold fold = fold(fixture,
                new RecoveryOverlay.AmbiguityTerminal("effect_attribution_unknown"));
        require(fold.ambiguities.contains(fixture.worldEffectId),
                "unattributed live world effect was accepted");
        require(fold.world.get(fixture.worldEffectId)
                        == RecoveryProgressFingerprint.WorldVerification.AMBIGUOUS,
                "unattributed live world effect did not fail closed");
    }

    private static void unloadedEvidenceRequestsContextRetry() {
        var waiting = MinecraftChainResumeRuntimePort.StepLiveEvidence.waiting(
                "cash_in_chunk_unloaded");
        require(waiting.status() == MinecraftChainResumeRuntimePort.EvidenceStatus.WAITING_CONTEXT
                        && waiting.outcome() == null,
                "unloaded live evidence did not request WAITING_CONTEXT");
    }

    private static Fold fold(Fixture fixture, RecoveryOverlay.ActionOutcome outcome) {
        Set<String> verified = new HashSet<>();
        Set<UUID> ambiguities = new HashSet<>();
        Map<UUID, RecoveryProgressFingerprint.WorldVerification> world = new LinkedHashMap<>();
        MinecraftChainResumeRuntimePort.foldLiveEvidence(
                fixture.contract, fixture.checkpoint, true,
                MinecraftChainResumeRuntimePort.StepLiveEvidence.observed(outcome),
                verified, ambiguities, world);
        return new Fold(verified, ambiguities, world);
    }

    private static Fixture fixture() {
        UUID effectId = RecoveryIds.semanticId("playerengine:test_cash_in_world", "effect");
        StepRecoveryContract contract = new StepRecoveryContract(
                "step_0", 0, "setup_farm", 1, Map.of(), List.of(), List.of(),
                List.of(new WorldEffectContract(
                        effectId, "playerengine:test_world_protocol",
                        new TypedValue.CoordinateValue("minecraft:overworld", 4, 64, 4),
                        "a".repeat(64), "b".repeat(64), 1,
                        ReplayClass.IDEMPOTENT, "playerengine:test_world_verifier")),
                ReplayClass.IDEMPOTENT, RetryContract.none(),
                "playerengine:test_checkpoint", "playerengine:test_reconciler");
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                RecoveryIds.semanticId("playerengine:test_cash_in_checkpoint", "checkpoint"),
                0, contract.stepId(), RecoveryCheckpoint.Phase.COMPLETE,
                RecoveryIds.semanticId("playerengine:test_cash_in_attempt", "attempt"),
                10_000L, 100L, contract.checkpointCodecId(), contract.codecVersion(),
                Map.of(), List.of());
        return new Fixture(contract, checkpoint, effectId);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Fixture(
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            UUID worldEffectId
    ) { }

    private record Fold(
            Set<String> verified,
            Set<UUID> ambiguities,
            Map<UUID, RecoveryProgressFingerprint.WorldVerification> world
    ) { }
}
