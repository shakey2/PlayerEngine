package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StepExecutionFixture;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.crafting.CraftMacroPlan;
import com.player2.playerengine.tasks.crafting.CraftMacroResourceTask;
import com.player2.playerengine.util.ItemTarget;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.item.Items;

/**
 * Offline command fixtures for {@code GetGiveFollowUpSelfTest} (M1). The production {@code call()} of
 * {@link GetCommand} and {@link GiveCommand} runs unchanged (parsing, requester capture, recipient resolution,
 * availability check and non-delivery report), as does {@link GetCommand#onGetComplete}'s step gate, and the
 * requester lookup reads the bound conversation's production state. Only the narrow seams are scripted: which
 * conversation is the bot's, which players are loaded, the owner, the tracked task run and the adapter's last
 * completed execution.
 */
public final class GetGiveFollowUpFixture {
    public static final String PARTIAL_REASON = "gathered 2 of 3 log; no more reachable trees nearby";
    public static final String FAILURE_REASON = "no reachable log found nearby";
    public static final String SUBSTITUTION_NOTE = "no oak trees nearby, so a spruce sign was crafted instead";

    /** {@code CANCELLED} is an operator stop; {@code SUBSTITUTED} a full success with a creation note only. */
    public enum GetOutcome { SUCCESS, PARTIAL, FAILURE, CANCELLED, SUBSTITUTED }

    /**
     * The scripted world for one command line: the bot's conversation (whose production
     * {@link AgentConversationData#getCommandRequester} names the player whose turn issued the line), the loaded
     * players and the owner.
     */
    public record World(AgentConversationData conversation, Set<String> loaded, String owner) {
        public String requester() {
            return conversation.getCommandRequester();
        }
    }

    private GetGiveFollowUpFixture() {}

    /** A {@code get} whose tracked step ends with {@code outcome}; player-channel lines go to {@code playerLines}. */
    public static Command scriptedGet(World world, GetOutcome outcome, List<String> playerLines)
            throws CommandException {
        return new GetCommand() {
            @Override
            AgentConversationData conversation(PlayerEngineController mod) {
                return world.conversation();
            }

            @Override
            void getItems(PlayerEngineController mod, GiveFollowUp followUp, ItemTarget... items) {
                // The tracked step has ended: the adapter's completion callback runs the production gate.
                this.onGetComplete(mod, scriptedTask(outcome), followUp);
            }

            @Override
            Optional<StepExecution> lastCompletedExecution(PlayerEngineController mod) {
                return Optional.of(execution(outcome));
            }

            @Override
            void reportPlayerProgress(PlayerEngineController mod, Component message) {
                playerLines.add(describe(message));
            }
        };
    }

    /**
     * A {@code give} that resolves and checks its recipient exactly like production; a started delivery is
     * recorded as {@code recipient item count} in {@code deliveries} and reported as fully delivered.
     */
    public static Command recordingGive(World world, List<String> deliveries, List<String> playerLines)
            throws CommandException {
        return new GiveCommand() {
            @Override
            AgentConversationData conversation(PlayerEngineController mod) {
                return world.conversation();
            }

            @Override
            String ownerName(PlayerEngineController mod) {
                return world.owner();
            }

            @Override
            boolean isPlayerLoaded(PlayerEngineController mod, String username) {
                return world.loaded().contains(username);
            }

            @Override
            List<String> loadedPlayerNames(PlayerEngineController mod) {
                return List.copyOf(new TreeSet<>(world.loaded()));
            }

            @Override
            void reportPlayer(PlayerEngineController mod, Component message) {
                playerLines.add(describe(message));
            }

            @Override
            void startDelivery(PlayerEngineController mod, String recipient, String item, ItemTarget target) {
                int count = target.getTargetCount();
                deliveries.add(recipient + " " + item + " " + count);
                this.finishWithInfo("item delivery completed: dropped " + count + " of " + count
                        + " requested items for " + recipient);
            }
        };
    }

    /** {@code key[arg, ...]} for a translatable player line. */
    public static String describe(Component message) {
        if (message.getContents() instanceof TranslatableContents translatable) {
            return translatable.getKey() + Arrays.toString(translatable.getArgs());
        }
        return message.getString();
    }

    private static StepExecution execution(GetOutcome outcome) {
        return switch (outcome) {
            case SUCCESS, PARTIAL, SUBSTITUTED -> StepExecutionFixture.terminal(
                    "get:logx3", "get_items", StepState.SUCCEEDED, "task_finished_normally");
            case FAILURE -> StepExecutionFixture.terminal(
                    "get:logx3", "get_items", StepState.FAILED, StopReason.FATAL.name() + ":task_stopped_without_finish");
            case CANCELLED -> StepExecutionFixture.terminal(
                    "get:logx3", "get_items", StepState.FAILED, StopReason.CANCELLED_OPERATOR.name() + ":stop");
        };
    }

    private static Task scriptedTask(GetOutcome outcome) {
        if (outcome == GetOutcome.SUBSTITUTED) {
            CraftMacroResourceTask macro = new CraftMacroResourceTask(new CraftMacroPlan(
                    new ItemTarget(Items.SPRUCE_SIGN, 1), Items.SPRUCE_SIGN, 1, List.of(), List.of(), false, null, null));
            macro.setCreationNote(SUBSTITUTION_NOTE);
            return macro;
        }
        ScriptedResource task = new ScriptedResource();
        if (outcome == GetOutcome.PARTIAL) task.recordReason(PARTIAL_REASON);
        if (outcome == GetOutcome.FAILURE) task.recordReason(FAILURE_REASON);
        return task;
    }

    private static final class ScriptedResource extends ResourceTask {
        private ScriptedResource() { super(Items.SPRUCE_LOG, 3); }
        private void recordReason(String reason) { recordFailureReason(reason); }
        @Override public boolean isFinished() { return true; }
        @Override protected boolean shouldAvoidPickingUp(PlayerEngineController mod) { return true; }
        @Override protected void onResourceStart(PlayerEngineController mod) { }
        @Override protected Task onResourceTick(PlayerEngineController mod) { return null; }
        @Override protected void onResourceStop(PlayerEngineController mod, Task other) { }
        @Override protected boolean isEqualResource(ResourceTask other) { return other == this; }
        @Override protected String toDebugStringName() { return "scripted get outcome"; }
    }
}
