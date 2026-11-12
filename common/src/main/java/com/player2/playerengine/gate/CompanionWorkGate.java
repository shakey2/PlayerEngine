package com.player2.playerengine.gate;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.Event;

import java.util.Collection;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The public places where an optional feature may hold back a companion's work or take a chat message first. Only
 * staging builds install such a feature (mod backlog M12: staging-only code never reaches the public build). With
 * nothing installed, every hook allows the work and does nothing, which is exactly how the engine behaves when no such
 * feature is active.
 */
public final class CompanionWorkGate {
    /** What happens to one chat message: delivered as usual, or consumed; {@code strippedBody} is left out of fan-out. */
    public record ChatAdmission(boolean consumed, UUID strippedBody) {
        public static final ChatAdmission DELIVER = new ChatAdmission(false, null);
        public static final ChatAdmission CONSUMED = new ChatAdmission(true, null);
    }

    /** The hooks; every default allows the work and does nothing. */
    public interface Hooks {
        default boolean allowsOrdinaryWork(AgentConversationData data) {
            return true;
        }

        default boolean allowsOrdinaryWork(PlayerEngineController mod) {
            return true;
        }

        default boolean allowsInFlightWork(AgentConversationData data) {
            return true;
        }

        default boolean allowsInFlightWork(PlayerEngineController mod) {
            return true;
        }

        /** True when the caller must stop because the message was handed to the server thread. */
        default boolean redispatchOnServerThread(Event.UserMessage msg, Runnable ingress) {
            return false;
        }

        /** True when the caller must stop because the message was handed to the server thread. */
        default boolean redispatchOnServerThread(Event.UserMessage msg, Collection<AgentConversationData> routed,
                                                 Runnable ingress) {
            return false;
        }

        /** True when {@link #admitChat} must run for chat on this thread. */
        default boolean admitsOnThisThread() {
            return false;
        }

        default ChatAdmission admitChat(Event.UserMessage msg, String instruction,
                                        Collection<AgentConversationData> addressed,
                                        Predicate<AgentConversationData> accessPassed,
                                        Collection<AgentConversationData> companions) {
            return ChatAdmission.DELIVER;
        }

        default void onServerTick() {
        }

        default void onBodyRemoved(UUID body) {
        }
    }

    private static final Hooks NONE = new Hooks() {
    };
    private static volatile Hooks hooks = NONE;

    private CompanionWorkGate() {
    }

    /** Installs the hooks of an optional feature (staging builds only); null restores the allow-all defaults. */
    public static void install(Hooks installed) {
        hooks = installed == null ? NONE : installed;
    }

    /** True while the allow-all defaults are in place. */
    public static boolean isDefault() {
        return hooks == NONE;
    }

    public static boolean allowsOrdinaryWork(AgentConversationData data) {
        return hooks.allowsOrdinaryWork(data);
    }

    public static boolean allowsOrdinaryWork(PlayerEngineController mod) {
        return hooks.allowsOrdinaryWork(mod);
    }

    public static boolean allowsInFlightWork(AgentConversationData data) {
        return hooks.allowsInFlightWork(data);
    }

    public static boolean allowsInFlightWork(PlayerEngineController mod) {
        return hooks.allowsInFlightWork(mod);
    }

    public static boolean redispatchOnServerThread(Event.UserMessage msg, Runnable ingress) {
        return hooks.redispatchOnServerThread(msg, ingress);
    }

    public static boolean redispatchOnServerThread(Event.UserMessage msg, Collection<AgentConversationData> routed,
                                                   Runnable ingress) {
        return hooks.redispatchOnServerThread(msg, routed, ingress);
    }

    public static boolean admitsOnThisThread() {
        return hooks.admitsOnThisThread();
    }

    public static ChatAdmission admitChat(Event.UserMessage msg, String instruction,
                                          Collection<AgentConversationData> addressed,
                                          Predicate<AgentConversationData> accessPassed,
                                          Collection<AgentConversationData> companions) {
        return hooks.admitChat(msg, instruction, addressed, accessPassed, companions);
    }

    public static void onServerTick() {
        hooks.onServerTick();
    }

    public static void onBodyRemoved(UUID body) {
        hooks.onBodyRemoved(body);
    }
}
