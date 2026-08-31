package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.schematics.SchematicCatalogService;
import com.player2.playerengine.schematics.SchematicLookupEpisode;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicScaffoldFeasibility;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Query-bound and redaction fixtures for the reviewed build command. */
public final class SchematicBuildCommandSelfTest {
    /** Frozen to RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS; pinned in its package test. */
    private static final int FROZEN_MODEL_REASON_CAP = 384;

    private SchematicBuildCommandSelfTest() {}

    public static void runAll() {
        SchematicBuildCommand command;
        try {
            command = new SchematicBuildCommand();
            require("@build".equals(command.feedbackLabel("build private design text\nmore text")),
                    "build feedback label must never retain the natural-language slot");
            require(command.getDescription().contains("thing the player asked")
                            && command.getDescription().contains("exact structure noun/type")
                            && command.getDescription().contains("stated constraints")
                            && command.getDescription().contains("cannot replace the structure noun")
                            && command.getDescription().contains("catalog ID"),
                    "build description must keep the model's first what value grounded");
        } catch (Exception constructionFailure) {
            throw new AssertionError("build command must construct", constructionFailure);
        }
        require(!SchematicBuildCommand.validRequest(""), "blank build request must reject");
        require(SchematicBuildCommand.validRequest("compact enchanting station"),
                "bounded material request must be accepted");
        require(SchematicBuildCommand.validRequest("x".repeat(512)),
                "the frozen code-point boundary must be accepted");
        require(!SchematicBuildCommand.validRequest("x".repeat(513)),
                "a request over the frozen code-point boundary must reject");
        require(!SchematicBuildCommand.recoveryHardProtected(
                        PlayerPlacedBlockStore.ProtectionLevel.SOFT)
                        && !SchematicBuildCommand.recoveryHardProtected(
                        PlayerPlacedBlockStore.ProtectionLevel.NONE)
                        && SchematicBuildCommand.recoveryHardProtected(
                        PlayerPlacedBlockStore.ProtectionLevel.HARD),
                "recovery must keep SOFT remodelable while preserving HARD lease exclusion");
        require(SchematicBuildCommand.validRequest("😀".repeat(512)),
                "the exact UTF-8 byte boundary must be accepted");
        require(SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("structure noun/type")
                        && SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("stated constraints")
                        && SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("non-noun catalog terms")
                        && SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("room, alcove, design, layout")
                        && SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("dimensions cannot replace"),
                "model-only retry guidance must preserve structure identity and explicit constraints");
        require(!SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("private design text"),
                "model-only retry guidance must remain fixed and query-free");

        SchematicLookupEpisode invalidEpisode = new SchematicLookupEpisode();
        SchematicLookupEpisode.Attempt invalid = invalidEpisode.begin("");
        requireLookupFeedback(SchematicBuildCommand.invalidLookupModelFeedback(invalid),
                "automatic attempt 1 of 8 used");

        SchematicLookupEpisode nonMaterialEpisode = new SchematicLookupEpisode();
        nonMaterialEpisode.begin("enchanting station");
        SchematicLookupEpisode.Attempt nonMaterial = nonMaterialEpisode.begin("enchanting station!!!");
        requireLookupFeedback(SchematicBuildCommand.nonMaterialLookupModelFeedback(nonMaterial),
                "no material retry consumed", "automatic attempt 2 of 8 used",
                "3 material retries remain");

        SchematicLookupEpisode noMatchEpisode = new SchematicLookupEpisode();
        SchematicLookupEpisode.Attempt noMatch = noMatchEpisode.begin("enchanting station");
        requireLookupFeedback(SchematicBuildCommand.noMatchLookupModelFeedback(
                        SchematicCatalogService.MatchKind.NO_MATCH, noMatch),
                "no reviewed schematic uniquely matched", "0/3 retries used", "3 remain",
                "automatic attempt 1/8");
        requireLookupFeedback(SchematicBuildCommand.noMatchLookupModelFeedback(
                        SchematicCatalogService.MatchKind.AMBIGUOUS, noMatch),
                "more than one reviewed schematic matched", "0/3 retries used", "3 remain",
                "automatic attempt 1/8");

        String admissionReason =
                SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON;
        require(SchematicBuildCommand.isPreExecutionAdmissionFailure(admissionReason),
                "known pre-execution schematic admission stage was not classified");
        require(!SchematicBuildCommand.isPreExecutionAdmissionFailure("terminal_failure"),
                "generic terminal failure was misreported as a pre-execution admission failure");
        String admissionFeedback = SchematicBuildCommand.admissionModelFeedback(
                "build", admissionReason);
        require(admissionFeedback.contains(admissionReason)
                        && admissionFeedback.contains("no world changes were made")
                        && admissionFeedback.contains("did not establish a material shortage"),
                "typed schematic admission feedback was not truthful and bounded");
        terminalFailureUsesTypedOutcome();
        productionClaimsUseLiveInventoryCustodyProtocol();
    }

    private static void terminalFailureUsesTypedOutcome() {
        SchematicBuildOutcome failed = SchematicBuildOutcome.failure(
                UUID.fromString("11111111-2222-3333-4444-555555555556"),
                SchematicBuildTask.OperationMode.NEW_BUILD,
                SchematicBuildOutcome.Status.UNSAFE,
                "unsafe",
                "minecraft:overworld",
                new BlockPos(4, 70, -2),
                "north",
                "revision",
                0,
                1,
                List.of(),
                List.of(),
                List.of());
        require(!failed.successful(), "failed outcome fixture unexpectedly reported success");
        require(SchematicBuildCommand.terminalOutcomeForCallback(failed) == failed,
                "failed terminal outcome did not select typed completion feedback");
        require(SchematicBuildCommand.terminalOutcomeForCallback(null) == null,
                "null outcome did not retain the generic callback fallback");
    }

    private static void productionClaimsUseLiveInventoryCustodyProtocol() {
        List<ResourceClaim> claims = SchematicBuildCommand.productionClaims(
                UUID.fromString("11111111-2222-3333-4444-555555555555"),
                List.of(new SchematicBuildTask.MaterialDemand(
                        ResourceKey.simple("minecraft:item", "minecraft:oak_log"), 1)),
                SchematicScaffoldFeasibility.Plan.none(), false);
        require(claims.size() == 1, "production admission fixture must produce one material claim");
        CustodyContract custody = claims.get(0).custody();
        require(InventoryCustodyRecoveryProtocol.ID.equals(custody.protocolId()),
                "production admission claim must use the live inventory custody protocol");
        require(custody.scope() == CustodyContract.Scope.OWNER_INVENTORY
                        && custody.ownership() == CustodyContract.Ownership.CONSUMED,
                "production admission claim must retain owner-inventory consumption semantics");
    }

    private static void requireLookupFeedback(String feedback, String... requiredPhrases) {
        require(feedback.length() <= FROZEN_MODEL_REASON_CAP,
                "composed lookup feedback must fit the repeated-failure model cap");
        require(feedback.contains(SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE),
                "composed lookup feedback must retain the critical reword guidance");
        require(feedback.contains("@build what") && feedback.contains("automatic attempt")
                        && feedback.contains("catalog ID"),
                "composed lookup feedback must retain the exact-slot guidance and bounded attempt count");
        for (String phrase : requiredPhrases) {
            require(feedback.contains(phrase),
                    "composed lookup feedback must retain its retry counters: " + phrase);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
