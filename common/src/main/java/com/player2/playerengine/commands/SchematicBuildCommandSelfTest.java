package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.schematics.SchematicCatalogService;
import com.player2.playerengine.schematics.SchematicLookupEpisode;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicScaffoldFeasibility;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.contents.TranslatableContents;

/** Query-bound and redaction fixtures for the reviewed build command. */
public final class SchematicBuildCommandSelfTest {
    /** Frozen to RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS; pinned in its package test. */
    private static final int FROZEN_MODEL_REASON_CAP = 384;

    private SchematicBuildCommandSelfTest() {}

    public static void runAll() {
        SchematicBuildCommand command;
        try {
            command = new SchematicBuildCommand();
            require("build [x] [y] [z] [facing] [what]".equals(command.getHelpRepresentation()),
                    "all exact build arguments must be registered without defaults");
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
                        && SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("never replace the noun")
                        && SchematicBuildCommand.LOOKUP_RETRY_GUIDANCE.contains("exact x/y/z/facing"),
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
        exactArgumentsUseTheRegisteredParser();
        retryFeedbackRetainsExactTarget();
        exhaustionFeedbackNamesTheLimitReached();
    }

    private static void exhaustionFeedbackNamesTheLimitReached() {
        SchematicLookupEpisode materialEpisode = new SchematicLookupEpisode();
        SchematicLookupEpisode.Attempt material = null;
        for (String request : List.of("spruce cabin", "stone cottage", "wooden hut", "small house")) {
            material = materialEpisode.begin(request);
        }
        require(material != null && material.finalAllowedSearch() && !material.totalAttemptCapReached(),
                "fixture must exhaust the material retries before the total attempt cap");
        TranslatableContents materialText = (TranslatableContents)
                SchematicBuildCommand.lookupExhaustionPlayerFeedback(material).getContents();
        require(materialText.getKey().equals("command.playerengine.build.retries_exhausted")
                        && materialText.getArgs().length == 0
                        && SchematicBuildCommand.lookupExhaustionModelFeedback(material).contains("three material retries"),
                "the fourth failed search must name the three material retries for both audiences");
        malformedArgumentsAfterMaterialCapStayExhausted(materialEpisode);

        SchematicLookupEpisode incompleteEpisode = new SchematicLookupEpisode();
        for (int i = 1; i < SchematicLookupEpisode.MAX_TOTAL_ATTEMPTS; i++) {
            incompleteEpisode.begin("");
        }
        SchematicLookupEpisode.Attempt finalSearch = incompleteEpisode.begin("spruce cabin");
        require(finalSearch.finalAllowedSearch() && finalSearch.totalAttemptCapReached()
                        && finalSearch.retriesUsed() == 0,
                "fixture must reach the total cap with material retries still unused");
        for (SchematicLookupEpisode.Attempt exhausted : List.of(
                finalSearch, incompleteEpisode.begin("spruce cabin"))) {
            TranslatableContents attemptText = (TranslatableContents)
                    SchematicBuildCommand.lookupExhaustionPlayerFeedback(exhausted).getContents();
            require(attemptText.getKey().equals("command.playerengine.build.automatic_attempts_exhausted")
                            && java.util.Arrays.equals(attemptText.getArgs(), new Object[]{8})
                            && SchematicBuildCommand.lookupExhaustionModelFeedback(exhausted).contains("8 of 8"),
                    "both final-search and exhausted paths must name eight incomplete attempts");
        }
    }

    private static void malformedArgumentsAfterMaterialCapStayExhausted(SchematicLookupEpisode episode) {
        try {
            SchematicBuildCommand command = new SchematicBuildCommand();
            java.lang.reflect.Field field = Command.class.getDeclaredField("parser");
            field.setAccessible(true);
            ArgParser parser = (ArgParser) field.get(command);
            parser.loadArgs("build 1 2 3 north", true);
            java.util.concurrent.atomic.AtomicReference<SchematicLookupEpisode.Attempt> exhausted =
                    new java.util.concurrent.atomic.AtomicReference<>();
            SchematicBuildCommand.BuildRequest parsed = SchematicBuildCommand.parseBuildRequestOrReportFailure(
                    parser, episode, exhausted::set,
                    invalid -> { throw new AssertionError("malformed retry reopened an exhausted material episode"); });
            require(parsed == null && exhausted.get() != null
                            && exhausted.get().decision() == SchematicLookupEpisode.Decision.EXHAUSTED
                            && !exhausted.get().totalAttemptCapReached()
                            && exhausted.get().totalAttemptsUsed() == 4,
                    "the registered parser failure must retain material exhaustion at four attempts");
            TranslatableContents playerText = (TranslatableContents)
                    SchematicBuildCommand.lookupExhaustionPlayerFeedback(exhausted.get()).getContents();
            require(playerText.getKey().equals("command.playerengine.build.retries_exhausted")
                            && SchematicBuildCommand.lookupExhaustionModelFeedback(exhausted.get())
                            .contains("stop issuing @build"),
                    "malformed arguments after exhaustion must retain stop guidance for both audiences");

            parser.loadArgs("build 1 2 3 north", true);
            java.util.concurrent.atomic.AtomicInteger invalidReports = new java.util.concurrent.atomic.AtomicInteger();
            require(SchematicBuildCommand.parseBuildRequestOrReportFailure(parser, new SchematicLookupEpisode(),
                            attempt -> { throw new AssertionError("fresh malformed arguments prematurely exhausted lookup"); },
                            invalid -> invalidReports.incrementAndGet()) == null && invalidReports.get() == 1,
                    "malformed arguments before either cap must keep the ordinary invalid-arguments route");
        } catch (Exception failure) {
            throw new AssertionError("malformed-after-material-cap parser regression", failure);
        }
    }

    private static void exactArgumentsUseTheRegisteredParser() {
        try {
            SchematicBuildCommand command = new SchematicBuildCommand();
            // Exercise the command's registered argument types and defaults, not a parallel parser fixture.
            java.lang.reflect.Field field = Command.class.getDeclaredField("parser");
            field.setAccessible(true);
            ArgParser parser = (ArgParser) field.get(command);
            for (String facing : List.of("north", "east", "south", "west")) {
                parser.loadArgs("build -71 -24 39 " + facing + " \"compact enchanting station\"", true);
                SchematicBuildCommand.BuildRequest request = SchematicBuildCommand.parseBuildRequest(parser);
                require(request.target().equals(new SchematicLookupEpisode.BuildTarget(-71, -24, 39, facing))
                                && "compact enchanting station".equals(request.what()),
                        "registered parser must retain exact signed coordinates, rotation, and unquoted what");
            }
            for (int boundary : List.of(-30_000_000, 30_000_000)) {
                parser.loadArgs("build " + boundary + " " + boundary + " " + boundary
                        + " north \"station\"", true);
                require(SchematicBuildCommand.parseBuildRequest(parser).target().equals(
                                new SchematicLookupEpisode.BuildTarget(boundary, boundary, boundary, "north")),
                        "registered parser must preserve the existing codec numeric boundaries");
            }
            for (String malformed : List.of(
                    "build \"enchanting station\"", "build 1 2 3 north", "build 1 2 3 \"station\"",
                    "build ~1 2 3 north \"station\"", "build 1 ~ 3 north \"station\"",
                    "build 1 2 ^ north \"station\"", "build 1.5 2 3 north \"station\"",
                    "build 2147483648 2 3 north \"station\"", "build 1 2 3 up \"station\"",
                    "build 30000001 2 3 north \"station\"", "build -30000001 2 3 north \"station\"",
                    "build 1 30000001 3 north \"station\"", "build 1 -30000001 3 north \"station\"",
                    "build 1 2 30000001 north \"station\"", "build 1 2 -30000001 north \"station\"",
                    "build 1 2 3 north station", "build 1 2 3 north \"unterminated",
                    "build 1 2 3 north \"station\" extra")) {
                parser.loadArgs(malformed, true);
                boolean rejected = false;
                try {
                    SchematicBuildCommand.parseBuildRequest(parser);
                } catch (CommandException expected) {
                    rejected = "invalid explicit build arguments".equals(expected.getMessage());
                }
                require(rejected, "malformed or missing exact arguments must reject without raw argument feedback");
            }
        } catch (Exception failure) {
            throw new AssertionError("exact build argument regression", failure);
        }
    }

    private static void retryFeedbackRetainsExactTarget() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        SchematicLookupEpisode.BuildTarget target = new SchematicLookupEpisode.BuildTarget(
                Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "north");
        SchematicLookupEpisode.Attempt first = episode.begin("enchanting station", target);
        String feedback = SchematicBuildCommand.noMatchLookupModelFeedback(
                SchematicCatalogService.MatchKind.NO_MATCH, first);
        requireLookupFeedback(feedback, target.commandPrefix(), "\"<what>\"");
        require(!feedback.contains("enchanting station"), "retry feedback must never retain the raw query");
        SchematicLookupEpisode.Attempt repeat = episode.begin("enchanting station!!!", target);
        requireLookupFeedback(SchematicBuildCommand.nonMaterialLookupModelFeedback(repeat), target.commandPrefix());
        requireLookupFeedback(SchematicBuildCommand.invalidLookupModelFeedback(episode.begin("", target)),
                target.commandPrefix());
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
        require(feedback.contains("@build ") && feedback.contains("\"<what>\"")
                        && feedback.contains("automatic attempt")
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
