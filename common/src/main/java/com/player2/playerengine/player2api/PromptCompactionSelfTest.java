package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.PlaceSignCommand;
import com.player2.playerengine.commands.SchematicBuildCommand;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.retrieval.RagDeepSearchCommands;
import com.player2.playerengine.retrieval.RagPromptBuilder;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Set;
import java.util.Optional;

/** Deterministic contract checks for the compact prompt and its exact legacy escape hatch. */
public final class PromptCompactionSelfTest {

    // Heartbeat round 1 (owner decision 2026-12-24): an own follow "ends after at most 2 minutes" in the follow rule.
    private static final String LEGACY_NO_COMMANDS_SHA256 =
            "032a470122d0bbe8f6928314cedd0bec3fd4554ba9bc74fc85b877516de25912";
    private static final String LEGACY_FULL_LIST_SHA256 =
            "e874936aaa2602ff071486b9f0aa6da1cfa067ee3532ab3cfd1c892795c0f98c";
    private static final String LEGACY_RAG_BLOCK_SHA256 =
            "9cf78beb33c8fd1aad43ecdb9a9ac39af3d82181a5989ae4689a93b0b51a62f4";
    private static final String LEGACY_DEEP_PROMPT_SHA256 =
            "69023b2b90777192d7452fe1f5a5cf7b96810d9d600ee36c80dd2929181295e1";
    private static final String LEGACY_DEEP_INSTRUCTION_SHA256 =
            "96a40c45d71abe7895f5aca453d35174fa53cb6bac8d8bf13ab6f0565036b44d";
    private static final String LEGACY_DEEP_FOOTER_SHA256 =
            "af17d652eede02ed6ba1f8c5cd851e22f4134eb611590fa7c21e4d2531bd40d0";

    private PromptCompactionSelfTest() {}

    public static void main(String[] args) throws CommandException {
        runAll();
    }

    public static void runAll() throws CommandException {
        WaypointPromptContextSelfTest.runAll();
        waypointRequestOnly();
        String priorProperty = System.getProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        boolean priorMood = config.isEnableCompanionMood();
        boolean priorDeepCheck = config.isEnableDeepCheckRephrase();
        try {
            Character fixture = new Character(
                    "fixture", "Luna", "Luna", "Hello", "Direct and helpful.", "", new String[0]);

            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, "true");
            config.setEnableDeepCheckRephrase(false);
            config.setEnableCompanionMood(false);
            String compactMoodOff = Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner");

            require(compactMoodOff.contains("Return ONLY one valid JSON object"), "compact JSON contract missing");
            requireValidResponseExample(compactMoodOff);
            require(compactMoodOff.contains("Provide step-by-step reasoning"), "reasoning clause was changed");
            require(compactMoodOff.contains("does not overwrite foreground work"), "empty-command rule missing");
            require(compactMoodOff.contains("These state commands must be sent alone"),
                    "state-command isolation rule missing");
            require(compactMoodOff.contains("Use `stop` to halt the task runner"), "stop rule missing");
            require(compactMoodOff.contains("same requested action already RUNNING"), "same-action rule missing");
            require(compactMoodOff.contains("issue its command in this reply")
                    && compactMoodOff.contains("current task status confirms it"), "action claims need evidence");
            String resume = Prompts.commandPromptDetails(new com.player2.playerengine.commands.SetupFarmCommand());
            require(resume.contains("setup_farm sugar_cane") && resume.contains("filling its own bucket"),
                    "the companion needs the resume command and its water capability");
            require(compactMoodOff.contains("desiredDefaultState is saved policy"), "observed-state rule missing");
            require(compactMoodOff.contains("[bl:greeting]") && compactMoodOff.contains("[bl:victory]"),
                    "body-language vocabulary missing");
            require(compactMoodOff.contains("never guess executable command arguments or item ids"),
                    "chat-only typo boundary missing");
            require(!compactMoodOff.contains("gameDebugMessages"), "dead debug field remains in compact prompt");
            require(!compactMoodOff.contains("currentMood") && !compactMoodOff.contains("`mood`"),
                    "mood instructions remain while disabled");
            require(!compactMoodOff.contains("Signs (place_sign)") && !compactMoodOff.contains("feet_block"),
                    "sign tutorial remains in stable compact base");
            require(compactMoodOff.equals(Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner")),
                    "unchanged compact inputs must produce a byte-stable prefix");

            config.setEnableCompanionMood(true);
            String compactMoodOn = Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner");
            require(compactMoodOn.contains("currentMood") && compactMoodOn.contains("memorable"),
                    "enabled mood contract missing");
            require(compactMoodOn.contains("neutral|happy|content|excited|curious|sad|anxious|angry|afraid|determined"),
                    "mood label schema changed");

            PlaceSignCommand placeSign = new PlaceSignCommand();
            String compactWithSign = Prompts.getAINPCSystemPrompt(fixture, List.of(placeSign), "Owner");
            require(compactWithSign.contains("Available commands"), "neutral command header missing");
            require(compactWithSign.contains("integer agentStatus feet_block/block_below_feet"),
                    "sign coordinate details missing");
            require(compactWithSign.contains("north|south|east|west|up|down"), "sign face values missing");
            require(compactWithSign.contains("ceiling support + down"), "hanging-sign ceiling rule missing");
            require(compactWithSign.contains("wall block at the plank row's same y"),
                    "hanging-sign wall rule missing");
            require(compactWithSign.contains("f0=\"two words\"") && compactWithSign.contains("f0=§aHi"),
                    "sign text grammar missing");

            Command shortCommand = new Command("go", "fixture command") {
                @Override
                protected void call(PlayerEngineController mod, ArgParser parser) {}
            };
            String compactCommandList = Prompts.getAINPCSystemPrompt(fixture, List.of(shortCommand), "Owner");
            require(compactCommandList.contains("go: fixture command"), "compact command line missing");
            require(!compactCommandList.contains("go:  fixture command"), "compact command padding remains");

            config.setEnableDeepCheckRephrase(true);
            String compactDeep = RagDeepSearchCommands.promptCommandFieldInstructions();
            StringBuilder compactFooter = new StringBuilder();
            RagDeepSearchCommands.appendPromptFooter(compactFooter);
            requireValidResponseExample(Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner"));
            require(compactDeep.contains("rag_deepsearch") && compactDeep.contains("same requested action already RUNNING")
                            && compactDeep.contains("Only if explicitly listed for this turn"),
                    "compact deep-search selection semantics missing");
            require(compactFooter.toString().contains("budget/attempt limit")
                            && compactFooter.toString().contains("choose a listed world command"),
                    "compact deep-search retry semantics missing");

            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, "false");
            config.setEnableCompanionMood(false);
            config.setEnableDeepCheckRephrase(false);
            String legacy = Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner");
            String legacyFull = Prompts.getAINPCSystemPrompt(fixture, List.of(shortCommand), "Owner");
            String legacyRag = Prompts.getAINPCSystemPromptWithValidCommandsBlock(
                    fixture, "go: fixture command\n", "Owner");
            require(legacy.equals(Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner")),
                    "unchanged legacy inputs must produce a byte-stable prefix");
            require(legacy.contains("General Instructions:"), "legacy profile missing");
            require(legacy.contains("gameDebugMessages") && legacy.contains("Signs (place_sign)"),
                    "legacy wording was not retained");
            require(legacy.contains("Mood: Your mood persists on its own"), "legacy mood wording changed");
            require(compactMoodOff.length() * 4 <= legacy.length() * 3,
                    "compact stable base did not shrink by at least 25%");

            config.setEnableDeepCheckRephrase(true);
            String legacyDeep = RagDeepSearchCommands.promptCommandFieldInstructions();
            StringBuilder legacyFooter = new StringBuilder();
            RagDeepSearchCommands.appendPromptFooter(legacyFooter);
            String legacyDeepPrompt = Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner");
            require(legacyDeep.contains("do not guess a poor fit")
                            && legacyDeep.contains("Only if explicitly listed for this turn")
                            && legacyFooter.toString().contains("Respond with JSON command \"rag_deepsearch\""),
                    "legacy deep-search wording was not retained");
            requireFingerprint(legacy, LEGACY_NO_COMMANDS_SHA256, "no-command prompt");
            requireFingerprint(legacyFull, LEGACY_FULL_LIST_SHA256, "full-list prompt");
            requireFingerprint(legacyRag, LEGACY_RAG_BLOCK_SHA256, "RAG-block prompt");
            requireFingerprint(legacyDeepPrompt, LEGACY_DEEP_PROMPT_SHA256, "deep prompt");
            requireFingerprint(legacyDeep, LEGACY_DEEP_INSTRUCTION_SHA256, "deep instruction");
            requireFingerprint(legacyFooter.toString(), LEGACY_DEEP_FOOTER_SHA256, "deep footer");

            requireBuildSyntaxOnFirstAttempt(fixture);

            int saved = legacy.length() - compactMoodOff.length();
            int percent = saved * 100 / legacy.length();
            System.out.println("PromptCompactionSelfTest: compact=" + compactMoodOff.length()
                    + " legacy=" + legacy.length() + " saved=" + saved + " (" + percent + "%)");
            System.out.println("PromptCompactionSelfTest legacy SHA-256: noCommands=" + sha256(legacy)
                    + " fullList=" + sha256(legacyFull)
                    + " ragBlock=" + sha256(legacyRag)
                    + " deepPrompt=" + sha256(legacyDeepPrompt)
                    + " deepInstruction=" + sha256(legacyDeep)
                    + " deepFooter=" + sha256(legacyFooter.toString()));
        } finally {
            config.setEnableCompanionMood(priorMood);
            config.setEnableDeepCheckRephrase(priorDeepCheck);
            if (priorProperty == null) {
                System.clearProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
            } else {
                System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, priorProperty);
            }
        }
    }

    private static void waypointRequestOnly() {
        ConversationHistory history = new ConversationHistory("system");
        history.addUserMessage(new Event.UserMessage("ok ellie, plant those sugarcane", "Ari")
                .getConversationHistoryString(), null);
        String before = history.getListJSON().toString();
        String report = "Saved farm data from EllieGPS\nfarm at 183 67 185 sugar_cane open=16";
        String commands = "plant_farm sugar_cane=N [x y z]";
        ConversationHistory request = history.copyThenWrapLatestWithStatus("world", "agent", null,
                Optional.empty(), Optional.of(commands), Optional.empty(), Optional.empty(),
                Optional.empty(), null, Optional.of(report));
        var messages = request.getCappedMessages("gps-self-test");
        var body = JsonParser.parseString(messages.get(messages.size() - 1).getAsJsonObject()
                .get("content").getAsString()).getAsJsonObject();
        require(report.equals(body.get("ellieGPS").getAsString())
                && commands.equals(body.get("validCommands").getAsString())
                && body.get("userMessage").getAsString().contains("plant those sugarcane"),
                "one player request carries the complete saved record, commands and goal");
        require(before.equals(history.getListJSON().toString()) && !messages.get(0).toString().contains("ellieGPS"),
                "GPS belongs only on the copy, never the persistent history or system prompt");
        ConversationHistory next = history.copyThenWrapLatestWithStatus("world", "agent", null,
                Optional.empty(), Optional.of(commands));
        require(!next.getListJSON().toString().contains("ellieGPS"), "ordinary turns inherit no GPS data");

        String oversized = report + "\nstorage at 180 66 193 " + "x".repeat(4000);
        String shortened = WaypointPromptContext.shorten(oversized, 180);
        require(shortened != null && shortened.contains(report) && !shortened.contains("180 66")
                && shortened.length() <= 180, "never split coordinates or drop the partial notice");
        JsonObject envelope = new JsonObject();
        envelope.addProperty("validCommands", commands);
        envelope.addProperty("ellieGPS", oversized);
        envelope.addProperty("agentStatus", "y".repeat(30000));
        var bounded = JsonParser.parseString(LogEgressGuard.cappedStatusEnvelope(envelope.toString(),
                "s".repeat(22100))).getAsJsonObject();
        require(commands.equals(bounded.get("validCommands").getAsString())
                && bounded.get("ellieGPS").getAsString().equals(shortened),
                "limited requests retain the complete command and whole saved rows");
    }

    private static void requireBuildSyntaxOnFirstAttempt(Character fixture) throws CommandException {
        SchematicBuildCommand build = new SchematicBuildCommand();
        CommandExecutor executor = new CommandExecutor(null);
        executor.registerNewCommand(build);
        require("build [x] [y] [z] [facing] [what]".equals(build.getHelpRepresentation()),
                "prompt syntax must match the registered build argument order");
        for (String compact : List.of("true", "false")) {
            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, compact);
            requireBuildSyntax(Prompts.getAINPCSystemPrompt(fixture, List.of(build), "Owner"));
            for (ToolMetadataRegistry registry : List.of(
                    ToolMetadataRegistry.create(SeedToolMetadata.retrievable()),
                    ToolMetadataRegistry.create(List.of()))) {
                requireBuildSyntax(RagPromptBuilder.buildValidCommandsBlock(
                        registry, List.of(), executor, Set.of("build")));
            }
            require(!Prompts.getAINPCSystemPromptNoCommandsBlock(fixture, "Owner")
                            .contains("Required syntax on the FIRST attempt: build"),
                    "build details must remain scoped to turns exposing build");
        }
    }

    private static void requireBuildSyntax(String prompt) {
        require(prompt.contains("build <x> <y> <z> <facing> \"<what>\"")
                        && prompt.contains("build 120 64 -30 north \"maximum level enchanting station\"")
                        && prompt.contains("absolute integer world origin")
                        && prompt.contains("north/east/south/west")
                        && prompt.contains("Keep x/y/z/facing unchanged on catalog retries")
                        && prompt.contains("old build \"<what>\" form is invalid"),
                "build syntax and example must reach the model before any failure, even without RAG metadata");
    }

    private static void requireValidResponseExample(String prompt) {
        int contract = prompt.indexOf("Return ONLY one valid JSON object");
        int start = prompt.indexOf('{', contract);
        int end = prompt.indexOf("\n}", start);
        require(contract >= 0 && start >= 0 && end > start, "response example bounds missing");
        JsonObject example = JsonParser.parseString(prompt.substring(start, end + 2)).getAsJsonObject();
        require(example.has("reason") && example.has("command") && example.has("message"),
                "response example fields missing");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void requireFingerprint(String actual, String expected, String surface) {
        String actualHash = sha256(actual);
        require(actualHash.equals(expected),
                "legacy " + surface + " drifted; rollback is no longer exact (actual SHA-256 " + actualHash + ")");
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
