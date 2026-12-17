package com.player2.playerengine.retrieval;

import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.Prompts;

/**
 * Virtual meta-command for model-requested RAG deep search (B5.1).
 * Not registered in {@link CommandExecutor}.
 */
public final class RagDeepSearchCommands {

    public static final String META_COMMAND_ID = "rag_deepsearch";
    public static final String SAME_RUNNING_COMMAND_INSTRUCTION =
            "If agentStatus.taskStatus shows the same requested action already RUNNING, emit an empty command"
                    + " and let it continue; a different command remains the explicit replacement mechanism.";

    private RagDeepSearchCommands() {}

    public static boolean isMetaCommand(String commandLine, CommandExecutor executor) {
        if (commandLine == null || commandLine.isBlank() || executor == null) {
            return false;
        }
        String withPrefix = executor.isClientCommand(commandLine)
                ? commandLine
                : executor.getCommandPrefix() + commandLine;
        return isMetaCommandId(
                com.player2.playerengine.player2api.AgentSideEffects.firstCommandId(withPrefix, executor));
    }

    public static boolean isMetaCommandId(String commandId) {
        return commandId != null && META_COMMAND_ID.equalsIgnoreCase(commandId.trim());
    }

    /** Supplies the command field policy when deep-check rephrase is enabled. */
    public static String promptCommandFieldInstructions() {
        if (Prompts.isCompactAiNpcPromptEnabled()) {
            return "\"command\": \"Pick the best listed world command id, or use an empty string when no "
                    + "action is needed. Only if explicitly listed for this turn and no world command fits, "
                    + "use virtual `rag_deepsearch` to refresh instead of "
                    + "guessing; after refresh pick a listed world command. `idle` is compatibility-only; "
                    + "use `set_default_state IDLE` to wait persistently. Run one command at a time. "
                    + SAME_RUNNING_COMMAND_INSTRUCTION + "\",";
        }
        return ("""
                "command": "Pick the best listed world command id to achieve the goal, or use an empty string when no action is needed. \
                Only if explicitly listed for this turn and no world command fits, you may use the virtual command \
                `rag_deepsearch` (see below) to refresh the list — do not guess a poor fit. `idle` is compatibility-only; \
                use `set_default_state IDLE` to persistently wait. You can only run one command at a time.",
                """).replace(
                "You can only run one command at a time.",
                "You can only run one command at a time. " + SAME_RUNNING_COMMAND_INSTRUCTION);
    }

    public static String promptCommandFieldInstructionsDefault() {
        return ("""
                "command": "Decide the best way to achieve the goals using the valid commands listed below. \
                Use an empty string when no command is needed. `idle` is a deprecated compatibility no-op; use \
                `set_default_state IDLE` to persistently wait. You can only run one command at a time! \
                To replace the current foreground command, write the new one.",
                """).replace(
                "To replace the current foreground command, write the new one.",
                "To replace the current foreground command, write the new one. " + SAME_RUNNING_COMMAND_INSTRUCTION);
    }

    public static void appendPromptFooter(StringBuilder out) {
        if (Prompts.isCompactAiNpcPromptEnabled()) {
            out.append("rag_deepsearch: virtual, not a world action. Use only when no command above fits; ")
                    .append("the server may refresh within its budget/attempt limit. After refresh, choose a ")
                    .append("listed world command.\n");
            return;
        }
        out.append("rag_deepsearch: (virtual — not a world action) Request a refreshed command list when none of the ")
                .append("commands above can reasonably accomplish the user's current goal. ")
                .append("Use only if no listed command fits; do not use to stall when a listed command works. ")
                .append("Respond with JSON command \"rag_deepsearch\" and an optional short message; ")
                .append("the server will rerun retrieval if budget allows. On your next turn after refresh, ")
                .append("pick a listed world command id.\n\n");
    }
}
