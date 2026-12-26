package com.player2.playerengine.player2api.manager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.player2api.AiChatPermission;
import com.player2.playerengine.player2api.Character;
import com.player2.playerengine.player2api.Event;
import com.player2.playerengine.player2api.LLMCompleter;
import com.player2.playerengine.player2api.OwnerStopIntent;
import com.player2.playerengine.player2api.OwnerStopTargetResolution;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.AgentConversationData;
import dev.architectury.event.EventResult;
import dev.architectury.event.events.common.ChatEvent;
import dev.architectury.event.events.common.LifecycleEvent;
import com.player2.playerengine.player2api.decision.CommandDecisionService;
import com.player2.playerengine.player2api.decision.DecisionGate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import java.util.function.BiConsumer;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.BotBlacklistPolicy;
import com.player2.playerengine.player2api.CallByNameMentionRouter;
import com.player2.playerengine.player2api.UserBlacklistPolicy;
import com.player2.playerengine.player2api.utils.SttLogging;
import com.player2.playerengine.player2api.Event.UserMessage;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.status.StatusUtils;
import com.player2.playerengine.gate.CompanionWorkGate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import java.util.Collection;
import java.util.Set;
import java.util.Collections;
import java.util.HashSet;
import java.util.stream.Collectors;


public class ConversationManager {
    public static final Logger LOGGER = LogManager.getLogger();

    public static ConcurrentHashMap<UUID, AgentConversationData> queueData = new ConcurrentHashMap<>();
    public static final float messagePassingMaxDistance = 64; // let messages between entities pass iff <= this maximum
    private static boolean hasInit = false;

    public static void init() {
        if (!hasInit) {
            hasInit = true;
            // unused but need to keep this so subscribes to events
            // TODO: figure out what to do w. fabric here:
            ChatEvent.RECEIVED.register((player, component) -> {
                String message = component.plainCopy().getString();
                String sender = player.getName().getString();
                ConversationManager.onUserChatMessage(new UserMessage(
                        message, sender, false, player.getUUID()));
                return EventResult.pass();
            });
            // Command decisions: the real spend ledger reconciles late relay replies for the server session only.
            LifecycleEvent.SERVER_STARTED.register(server -> CommandDecisionService.global().onServerStarted());
            LifecycleEvent.SERVER_STOPPED.register(server -> CommandDecisionService.global().onServerStopped());
        }
    }

    /**
     * Per-billing-client LLM completers. One bucket per resolved billing key (online payer UUID
     * for PROMPTER_PAYS / OWNER_PAYS_ALL online, or "token:&lt;username&gt;" for stored-token mode).
     * A slow/busy client only blocks its own bucket — other buckets remain free to dispatch.
     */
    private static final ConcurrentHashMap<String, LLMCompleter> llmCompletersByBillingKey = new ConcurrentHashMap<>();

    /**
     * Extra completers (e.g. build-structure) that own their own lifecycle. Tracked separately so
     * shutdown can drain them without touching the main billing-bucket pool.
     */
    private static final CopyOnWriteArrayList<LLMCompleter> extraLLMCompleters = new CopyOnWriteArrayList<>();

    private static LLMCompleter getOrCreateCompleterForBillingKey(String billingKey) {
        return llmCompletersByBillingKey.computeIfAbsent(billingKey, k -> {
            LOGGER.info("ConversationManager: creating LLMCompleter bucket for billingKey={}", k);
            return new LLMCompleter();
        });
    }

    /** Extra completers (e.g. build-structure) register here; included in server shutdown. */
    public static void registerLLMCompleter(LLMCompleter completer) {
        if (completer != null && !extraLLMCompleters.contains(completer)) {
            extraLLMCompleters.add(completer);
        }
    }

    public static void unregisterLLMCompleter(LLMCompleter completer) {
        if (completer != null) {
            extraLLMCompleters.remove(completer);
        }
    }

    /**
     * Shuts down every registered completer (per-billing buckets + extras) and clears the maps so
     * the next session (e.g. integrated server restart in the same JVM) starts with fresh executors.
     * Buckets are lazily recreated on first dispatch.
     */
    public static void shutdownAndResetLLMCompleters() {
        for (LLMCompleter c : new ArrayList<>(llmCompletersByBillingKey.values())) {
            c.shutdown();
        }
        llmCompletersByBillingKey.clear();
        for (LLMCompleter c : new ArrayList<>(extraLLMCompleters)) {
            c.shutdown();
        }
        extraLLMCompleters.clear();
    }

    /**
     * Drop the bucket for a given billing key (e.g. on player disconnect under PROMPTER_PAYS).
     * The in-flight worker thread is shut down; new dispatch for that key will lazily build a
     * fresh bucket if/when the player rejoins.
     */
    public static void shutdownCompleterForBillingKey(String billingKey) {
        if (billingKey == null) {
            return;
        }
        LLMCompleter removed = llmCompletersByBillingKey.remove(billingKey);
        if (removed != null) {
            LOGGER.info("ConversationManager: shutting down LLMCompleter bucket for billingKey={}", billingKey);
            removed.shutdown();
        }
    }

    // ## Utils
    public static AgentConversationData getOrCreateEventQueueData(PlayerEngineController mod) {
        if (mod.isLifecycleClosed()) {
            // Delayed ingress for a permanently closed controller never recreates a live queue.
            AgentConversationData existing = queueData.get(mod.getPlayer().getUUID());
            if (existing != null && existing.getMod() == mod) {
                return existing;
            }
            AgentConversationData detached = new AgentConversationData(mod);
            detached.markLifecycleClosedDetached();
            return detached;
        }
        return queueData.computeIfAbsent(mod.getPlayer().getUUID(), k -> {
            LOGGER.info(
                    "EventQueueManager/getOrCreateEventQueueData: creating new queue data for entId={}",
                    mod.getPlayer().getStringUUID());
            return new AgentConversationData(mod);
        });
    }

    private static Stream<AgentConversationData> filterQueueData(Predicate<AgentConversationData> pred) {
        return queueData.values().stream().filter(pred);
    }

    private static Stream<AgentConversationData> getCloseDataByUUID(UUID sender) {
        return filterQueueData(data -> data.getDistance(sender) < messagePassingMaxDistance);
    }

    // ## Callbacks (need to register these externally)

    private static void maybeNotifyUserBlacklistCallByName(MinecraftServer server, String speakerName,
            HashSet<UUID> notifiedBotOwnerUuids, AgentConversationData blockedTarget) {
        if (server == null || speakerName == null || speakerName.isBlank()) {
            return;
        }
        Player owner = blockedTarget.getMod().getOwner();
        if (owner == null) {
            return;
        }
        UUID ownerUuid = owner.getUUID();
        if (!notifiedBotOwnerUuids.add(ownerUuid)) {
            return;
        }
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            if (sp.getGameProfile().getName().equalsIgnoreCase(speakerName.trim())) {
                sp.sendSystemMessage(Component.translatable("message.playerengine.blacklist.user_blocked"));
                return;
            }
        }
    }

    /**
     * Range check and server lookup of ordinary chat routing. Only headless self-tests (which have no world)
     * replace the live rules; production always uses {@link #LIVE_CHAT_ROUTING}.
     */
    public interface ChatRoutingRules {
        boolean isNearby(AgentConversationData data, String userName);

        MinecraftServer serverOf(List<AgentConversationData> nearby);

        /** Each player's own yes or no to AI chat; null only in self-tests that don't check it. */
        default AiChatPermission aiChatPermission() {
            return null;
        }
    }

    private static final ChatRoutingRules LIVE_CHAT_ROUTING = new ChatRoutingRules() {
        @Override
        public AiChatPermission aiChatPermission() {
            return AiChatPermission.live();
        }

        @Override
        public boolean isNearby(AgentConversationData data, String userName) {
            return isCloseToPlayer(data, userName);
        }

        @Override
        public MinecraftServer serverOf(List<AgentConversationData> nearby) {
            return nearby.stream()
                    .map(ConversationManager::serverOfBody)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }
    };

    /** Server of a companion's live body; null when it has no controller or no body (for example a despawn race). */
    private static MinecraftServer serverOfBody(AgentConversationData data) {
        PlayerEngineController mod = data == null ? null : data.getMod();
        LivingEntity body = mod == null ? null : mod.getPlayer();
        return body == null ? null : body.getServer();
    }

    private static volatile ChatRoutingRules chatRoutingRules = LIVE_CHAT_ROUTING;

    /** Headless self-test seam: the live rules themselves, for driving them with companions that have no body. */
    public static ChatRoutingRules liveChatRoutingForSelfTest() {
        return LIVE_CHAT_ROUTING;
    }

    /** Headless self-test seam; returns the previous rules. {@code null} restores the live rules. */
    public static ChatRoutingRules installChatRoutingRulesForSelfTest(ChatRoutingRules rules) {
        ChatRoutingRules previous = chatRoutingRules;
        chatRoutingRules = rules == null ? LIVE_CHAT_ROUTING : rules;
        return previous;
    }

    // register when a user sends a chat message
    public static void onUserChatMessage(UserMessage msg) {
        routeUserChat(msg, null);
    }

    /** A message that waited for the player's yes: only the companions it was meant for may still get it. */
    public static void deliverHeld(AiChatPermission.Held held) {
        routeUserChat(held.message(), held.audience());
    }

    private static void routeUserChat(UserMessage msg, Set<UUID> audience) {
        LOGGER.info("User message event={}", msg);
        // Work gate (staging-only feature): while a reservation is held, admission runs on the server thread before ordinary
        // stop handling, recipient fan-out, history and memory. Captured, busy and refused input stops here.
        // Off-thread input hops to the server thread only when it may concern a reservation; unrelated input keeps
        // its original path and order.
        if (CompanionWorkGate.redispatchOnServerThread(msg, () -> routeUserChat(msg, audience))) {
            return;
        }
        UUID captureStrippedBody = null;
        if (CompanionWorkGate.admitsOnThisThread()) {
            CompanionWorkGate.ChatAdmission admission = admitToCapture(msg);
            if (admission.consumed()) {
                return;
            }
            captureStrippedBody = admission.strippedBody();
        }
        ChatRoutingRules routing = chatRoutingRules;
        AiChatPermission permission = routing.aiChatPermission();
        if (handleAuthenticatedOwnerStop(msg)) {
            if (permission != null) {
                permission.forgetHeld(msg.authenticatedUserUuid());
            }
            return;
        }
        final UUID strippedBody = captureStrippedBody;
        boolean callByName = Player2ServerConfigHolder.get().isCallByNameChat();
        List<AgentConversationData> nearby = filterQueueData(d -> (strippedBody == null
                || !strippedBody.equals(d.getUUID())) && (audience == null || audience.contains(d.getUUID()))
                && routing.isNearby(d, msg.userName()))
                .collect(Collectors.toList());
        if (nearby.isEmpty()) {
            logMessageNotDelivered(msg, callByName, "no_nearby_companion", nearby, null);
            return;
        }
        // Work gate (staging-only feature) (off-to-arm race): a reservation taken while this off-thread input was being routed sends
        // it through server-thread capture admission instead of ordinary fan-out; nothing was delivered yet. So does a
        // reserved recipient that the live range rule routed but the last published snapshot missed (R2).
        if (CompanionWorkGate.redispatchOnServerThread(msg, nearby, () -> routeUserChat(msg, audience))) {
            return;
        }
        MinecraftServer server = routing.serverOf(nearby);
        if (!callByName) {
            List<AgentConversationData> recipients = new ArrayList<>();
            for (AgentConversationData data : nearby) {
                if (server != null && BotBlacklistPolicy.isBlocked(server, msg.userName(), data)) {
                    logMessageBlocked(msg, data.getName(), "bot_blacklist");
                    continue;
                }
                if (server != null && UserBlacklistPolicy.isBlocked(server, msg.userName(), data)) {
                    logMessageBlocked(msg, data.getName(), "user_blacklist");
                    continue;
                }
                recipients.add(data);
            }
            if (recipients.isEmpty()) {
                logMessageNotDelivered(msg, false, "all_nearby_blocked", nearby, null);
                return;
            }
            UserMessage heard = msg;
            if (permission != null) {
                CallByNameMentionRouter.ResolvedTargets named = CallByNameMentionRouter.resolveTargets(msg,
                        msg.userName(), recipients);
                boolean isNamed = !named.targets().isEmpty() && named.cleanedMessage() != null;
                AiChatPermission.Admission admission = permission.admit(msg, idsOf(recipients), true, isNamed,
                        System.currentTimeMillis());
                if (!admitted(admission, msg, server)) {
                    return;
                }
                if (admission.namedOnly()) {
                    recipients = List.copyOf(named.targets());
                    heard = named.cleanedMessage();
                }
            }
            for (AgentConversationData data : recipients) {
                data.onEvent(heard);
            }
            return;
        }

        CallByNameMentionRouter.ResolvedTargets resolved = CallByNameMentionRouter.resolveTargets(msg, msg.userName(),
                nearby);
        if (resolved == null || resolved.targets() == null || resolved.targets().isEmpty()) {
            logMessageNotDelivered(msg, true, "call_by_name_no_mention", nearby, resolved);
            return;
        }
        if (resolved.cleanedMessage() == null) {
            logMessageNotDelivered(msg, true, "call_by_name_cleaned_message_null", nearby, resolved);
            return;
        }
        HashSet<UUID> userBlacklistNotifiedOwners = new HashSet<>();
        List<AgentConversationData> recipients = new ArrayList<>();
        for (AgentConversationData data : resolved.targets()) {
            if (server != null && BotBlacklistPolicy.isBlocked(server, msg.userName(), data)) {
                logMessageBlocked(msg, data.getName(), "bot_blacklist");
                continue;
            }
            if (server != null && UserBlacklistPolicy.isBlocked(server, msg.userName(), data)) {
                maybeNotifyUserBlacklistCallByName(server, msg.userName(), userBlacklistNotifiedOwners, data);
                logMessageBlocked(msg, data.getName(), "user_blacklist");
                continue;
            }
            recipients.add(data);
        }
        if (recipients.isEmpty()) {
            logMessageNotDelivered(msg, true, "call_by_name_all_targets_blocked", nearby, resolved);
            return;
        }
        if (permission != null
                && !admitted(permission.admit(msg, idsOf(recipients), false, true, System.currentTimeMillis()), msg, server)) {
            return;
        }
        for (AgentConversationData data : recipients) {
            data.onEvent(resolved.cleanedMessage());
        }
    }

    private static Set<UUID> idsOf(List<AgentConversationData> companions) {
        return companions.stream().map(AgentConversationData::getUUID).collect(Collectors.toSet());
    }

    private static boolean admitted(AiChatPermission.Admission admission, UserMessage msg, MinecraftServer server) {
        if (admission.notice() != null && server != null) {
            // One task later, so it stands below the chat line it is about.
            server.tell(new TickTask(server.getTickCount(),
                    () -> notifyAuthenticatedOwner(msg.authenticatedUserUuid(), server, admission.notice())));
        }
        if (!admission.deliver()) {
            LOGGER.info("Chat: message not delivered to companion (reason=ai_chat_permission, user={}, asked={})",
                    msg.userName(), admission.notice() != null);
        }
        return admission.deliver();
    }

    /** Server thread. Tells the player what their AI chat answer is, with buttons to change it. */
    public static void showAiChatChoice(ServerPlayer player) {
        AgentSideEffects.broadcastChatToPlayer(player.getServer(), AiChatPermission.status(
                AiChatPermission.live().choice(player.getUUID()), !Player2ServerConfigHolder.get().isCallByNameChat()), player);
    }

    /** Server thread. The player's own answer; the message that waited for it goes on when it was a yes. */
    public static void chooseAiChat(ServerPlayer player, AiChatPermission.Choice choice) {
        AiChatPermission.Chosen chosen = AiChatPermission.live().choose(player.getUUID(), choice,
                !Player2ServerConfigHolder.get().isCallByNameChat(), System.currentTimeMillis());
        if (choice == AiChatPermission.Choice.OFF) {
            queueData.values().forEach(data -> data.dropQueuedMessagesFrom(player.getUUID()));
        }
        AgentSideEffects.broadcastChatToPlayer(player.getServer(), AiChatPermission.confirmation(choice), player);
        if (!chosen.saved()) {
            AgentSideEffects.broadcastChatToPlayer(player.getServer(), AiChatPermission.notSaved(), player);
        }
        if (chosen.held() != null) {
            deliverHeld(chosen.held());
        }
    }

    /**
     * Applies the same pure range, mention and blacklist rules as the ordinary path (without delivering) and asks
     * the capture gate whether this input belongs to the reserved companion.
     */
    private static CompanionWorkGate.ChatAdmission admitToCapture(UserMessage msg) {
        ChatRoutingRules routing = chatRoutingRules;
        boolean callByName = Player2ServerConfigHolder.get().isCallByNameChat();
        List<AgentConversationData> nearby = filterQueueData(d -> routing.isNearby(d, msg.userName()))
                .collect(Collectors.toList());
        Collection<AgentConversationData> addressed = nearby;
        String instruction = msg.message();
        if (callByName) {
            CallByNameMentionRouter.ResolvedTargets resolved = nearby.isEmpty() ? null
                    : CallByNameMentionRouter.resolveTargets(msg, msg.userName(), nearby);
            boolean usable = resolved != null && resolved.targets() != null && !resolved.targets().isEmpty()
                    && resolved.cleanedMessage() != null;
            addressed = usable ? resolved.targets() : List.of();
            if (usable) {
                instruction = resolved.cleanedMessage().message();
            }
        }
        MinecraftServer server = routing.serverOf(nearby);
        return CompanionWorkGate.admitChat(msg, instruction, addressed,
                data -> server == null || (!BotBlacklistPolicy.isBlocked(server, msg.userName(), data)
                        && !UserBlacklistPolicy.isBlocked(server, msg.userName(), data)),
                List.copyOf(queueData.values()));
    }

    private record StableCompanionKey(UUID ownerUuid, String characterId) {
    }

    /**
     * Emergency owner control is intentionally narrower than conversation routing: exact named stop
     * phrases may reach the owner's companion at any distance, while ordinary remote chat remains
     * range-gated. The authenticated UUID comes from the server chat/STT ingress, never from message text.
     */
    private static boolean handleAuthenticatedOwnerStop(UserMessage msg) {
        UUID ownerUuid = msg == null ? null : msg.authenticatedUserUuid();
        if (ownerUuid == null || msg.message() == null) {
            return false;
        }

        HashSet<StableCompanionKey> matchingKeys = new HashSet<>();
        for (AgentConversationData data : queueData.values()) {
            Character character = characterForOwner(data, ownerUuid);
            StableCompanionKey key = stableKey(ownerUuid, character);
            if (key != null && OwnerStopIntent.matches(msg.message(), character)) {
                matchingKeys.add(key);
            }
        }
        OwnerStopTargetResolution.Resolution resolution = OwnerStopTargetResolution.resolve(
                matchingKeys.stream().map(StableCompanionKey::characterId).toList());
        if (resolution.kind() == OwnerStopTargetResolution.Kind.NONE) {
            return false;
        }

        // Consume an ambiguous emergency phrase so it cannot fall through to proximity routing/the model.
        if (resolution.kind() == OwnerStopTargetResolution.Kind.AMBIGUOUS) {
            MinecraftServer server = null;
            for (AgentConversationData data : queueData.values()) {
                StableCompanionKey key = stableKeyForOwner(data, ownerUuid);
                if (key == null || !matchingKeys.contains(key)) {
                    continue;
                }
                data.deferInfo(new Event.InfoMessage(
                        "The owner's immediate stop request matched multiple companions with the same name, "
                                + "so no companion was stopped. Ask for an unambiguous companion name."));
                if (server == null && data.getMod().getPlayer() != null) {
                    server = data.getMod().getPlayer().getServer();
                }
            }
            notifyAuthenticatedOwner(ownerUuid, server,
                    Component.translatable("message.playerengine.agent.owner_stop_ambiguous"));
            LOGGER.warn("Authenticated owner stop was ambiguous across {} stable character ids; cancelled none",
                    matchingKeys.size());
            return true;
        }

        StableCompanionKey targetKey = new StableCompanionKey(ownerUuid, resolution.characterId());
        List<AgentConversationData> targets = new ArrayList<>();
        for (AgentConversationData data : queueData.values()) {
            if (targetKey.equals(stableKeyForOwner(data, ownerUuid))) {
                targets.add(data);
            }
        }
        if (targets.isEmpty()) {
            return false;
        }

        MinecraftServer server = null;
        String displayName = targets.get(0).getName();
        boolean requestStillDraining = false;
        for (AgentConversationData data : targets) {
            data.stopAutonomyByOwner();
            requestStillDraining |= data.cancelPendingModelActionsForOperatorStop();
            data.getMod().isStopping = true;
            com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.stopWaitingBuilds(data.getMod());
            data.getMod().stop();
            if (server == null && data.getMod().getPlayer() != null) {
                server = data.getMod().getPlayer().getServer();
            }
        }

        notifyAuthenticatedOwner(ownerUuid, server, requestStillDraining
                ? Component.translatable("message.playerengine.agent.owner_stop_ack_delayed", displayName)
                : Component.translatable("message.playerengine.agent.owner_stop_ack", displayName));
        LOGGER.info("Handled authenticated owner stop for stable character id={} controllers={}",
                targetKey.characterId(), targets.size());
        return true;
    }

    private static StableCompanionKey stableKeyForOwner(AgentConversationData data, UUID ownerUuid) {
        return stableKey(ownerUuid, characterForOwner(data, ownerUuid));
    }

    private static Character characterForOwner(AgentConversationData data, UUID ownerUuid) {
        if (data == null || ownerUuid == null) {
            return null;
        }
        try {
            return data.isOwner(ownerUuid) ? data.getCharacter() : null;
        } catch (RuntimeException staleData) {
            LOGGER.warn("Skipping stale companion while resolving authenticated owner stop: type={}",
                    staleData.getClass().getSimpleName());
            return null;
        }
    }

    private static StableCompanionKey stableKey(UUID ownerUuid, Character character) {
        if (character == null || character.id() == null || character.id().isBlank()) {
            return null;
        }
        return new StableCompanionKey(ownerUuid, character.id());
    }

    private static void notifyAuthenticatedOwner(UUID ownerUuid, MinecraftServer server, Component message) {
        if (ownerUuid == null || server == null || message == null) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (ownerUuid.equals(player.getUUID())) {
                AgentSideEffects.broadcastChatToPlayer(server, message, player);
                return;
            }
        }
    }

    private static void logMessageNotDelivered(UserMessage msg, boolean callByName, String reason,
            List<AgentConversationData> nearby, CallByNameMentionRouter.ResolvedTargets resolved) {
        String nearbyNames = nearby.stream().map(AgentConversationData::getName).collect(Collectors.joining(", "));
        String targetNames = resolved == null || resolved.targets() == null ? ""
                : resolved.targets().stream().map(AgentConversationData::getName).collect(Collectors.joining(", "));
        if (msg.fromVoice()) {
            LOGGER.warn(
                    "STT/voice: message not delivered to companion (reason={}, callByName={}, user={}, nearby=[{}], targets=[{}], preview=\"{}\"). "
                            + "If callByName is enabled, include the companion name (e.g. \"Lina, ...\") in speech.",
                    reason, callByName, msg.userName(), nearbyNames, targetNames, SttLogging.messagePreview(msg.message()));
        } else {
            LOGGER.warn(
                    "Chat: message not delivered to companion (reason={}, callByName={}, user={}, nearby=[{}], targets=[{}], preview=\"{}\")",
                    reason, callByName, msg.userName(), nearbyNames, targetNames, SttLogging.messagePreview(msg.message()));
        }
    }

    private static void logMessageBlocked(UserMessage msg, String companionName, String blockReason) {
        if (msg.fromVoice()) {
            LOGGER.warn("STT/voice: message blocked for companion={} (reason={}, user={}, preview=\"{}\")",
                    companionName, blockReason, msg.userName(), SttLogging.messagePreview(msg.message()));
        } else {
            LOGGER.debug("Chat: message blocked for companion={} (reason={}, user={})", companionName, blockReason,
                    msg.userName());
        }
    }

    // register when an AI character messages
    public static void onAICharacterMessage(Event.CharacterMessage msg, UUID senderId) {
        UUID sendingUUID = msg.sendingCharacterData().getUUID();
        if (msg.autonomyHop() >= 0) {
            List<AgentConversationData> nearby = getCloseDataByUUID(sendingUUID)
                    .filter(data -> !data.getUUID().equals(senderId)).toList();
            List<AgentConversationData> named = nearby.stream().filter(data -> namesCompanion(msg.message(), data)).toList();
            for (AgentConversationData data : nearby) {
                data.hearAutonomousPeer(msg, named.size() == 1 && named.get(0) == data);
            }
            return;
        }
        MinecraftServer server = msg.sendingCharacterData().getMod().getPlayer().getServer();
        String initiator = msg.originatingUserName();
        getCloseDataByUUID(sendingUUID).filter(data -> !(data.getUUID().equals(senderId)))
                .filter(data -> initiator == null || initiator.isBlank() || server == null
                        || (!BotBlacklistPolicy.isBlocked(server, initiator, data)
                                && !UserBlacklistPolicy.isBlocked(server, initiator, data)))
                .forEach(data -> {
                    LOGGER.info("onCharMsg/ msg={}, sender={}, running onCharMsg for ={}", msg.message(), senderId,
                            data.getName());
                    data.onAICharacterMessage(msg);
                });
    }

    private static void process(Consumer<Event.CharacterMessage> onCharacterEvent, BiConsumer<String, ServerPlayer> onErrEvent) {
        // Group ready candidates by billing key, then dispatch at most one per bucket so a slow
        // bucket doesn't starve the others. Within a bucket we still pick max(priority) to match
        // the previous head-of-line semantics.
        Map<String, AgentConversationData> bestPerBucket = new HashMap<>();
        for (AgentConversationData data : queueData.values()) {
            if ((data.getPriority() == 0 && !data.autonomyDue())
                    || data.getEntity() == null
                    || !data.getEntity().isAlive()
                    || data.getEntity().isRemoved()
                    || data.getMod().getOwner() == null) {
                continue;
            }
            Player2PayerResolution.ApiBillingContext billing = data.previewBilling();
            String billingKey = billing != null ? billing.billingKey() : null;
            if (billingKey == null) {
                // No usable billing — let AgentConversationData.process emit the standard "no billing" error.
                billingKey = "__no_billing__:" + data.getUUID();
            }
            AgentConversationData current = bestPerBucket.get(billingKey);
            if (current == null || data.hasRealTurnReady() && !current.hasRealTurnReady()
                    || data.hasRealTurnReady() && current.hasRealTurnReady() && data.getPriority() > current.getPriority()
                    || !data.hasRealTurnReady() && !current.hasRealTurnReady()
                            && data.autonomyDueSince() < current.autonomyDueSince()) {
                bestPerBucket.put(billingKey, data);
            }
        }
        for (Map.Entry<String, AgentConversationData> entry : bestPerBucket.entrySet()) {
            String billingKey = entry.getKey();
            AgentConversationData data = entry.getValue();
            LLMCompleter completer = getOrCreateCompleterForBillingKey(billingKey);
            if (isBucketBusy(completer, billingKey)) {
                continue; // bucket busy with prior in-flight call; other buckets keep moving.
            }
            Player owner = data.getMod().getOwner();
            MinecraftServer srv = owner != null ? owner.getServer() : null;
            ServerPlayer ownerServerPlayer = (srv != null) ? srv.getPlayerList().getPlayer(owner.getUUID()) : null;
            data.process(onCharacterEvent, errMsg -> onErrEvent.accept(errMsg, ownerServerPlayer), completer);
        }
    }

    /**
     * A billing bucket is busy while its completer has an active chat request or while a command decision for the
     * key holds its lease (plan §2.5): the waiting turn's chat request must find the completer free.
     */
    public static boolean isBucketBusy(LLMCompleter completer, String billingKey) {
        return !completer.isAvailible() || DecisionGate.leaseOpen(billingKey);
    }

    // side effects are here:
    public static void injectOnTick(MinecraftServer server) {
        queueData.forEach((k, v) -> {
            if(v.getMod().getPlayer().getServer() != server){
                despwnCompanion(k);
            }
        });
        // Command decisions (plan §1.5): a dimension change, or the switch going off, retires a companion's
        // decision facts; with the switch off no world state is read.
        queueData.values().forEach(AgentConversationData::observeDecisionContextBoundaries);
        queueData.values().forEach(data -> data.tickAutonomy(server.getTickCount()));

        Consumer<Event.CharacterMessage> onCharacterEvent = (data) -> {
            AgentSideEffects.onEntityMessage(server, data);
        };
        BiConsumer<String, ServerPlayer> onErrEvent = (errMsg, player) -> {
            AgentSideEffects.onError(server, errMsg, player);
        };

        // No global gate: each per-billing bucket gates only its own in-flight call, and per-bot
        // TTS pacing lives in AgentConversationData. Other bots continue to make progress while one
        // bucket waits on a slow client.
        process(onCharacterEvent, onErrEvent);
    }

    public static void sendGreeting(PlayerEngineController mod, Character character) {
        LOGGER.info("Sending greeting character={}", character);
        AgentConversationData data = getOrCreateEventQueueData(mod);
        data.onGreeting();
    }

    public static void sendReturnMessage(PlayerEngineController mod, Character character, String ownerName) {
        LOGGER.info("Sending return message character={} owner={}", character, ownerName);
        AgentConversationData data = getOrCreateEventQueueData(mod);
        data.autonomySpawned();
        data.onReturn(ownerName);
    }

    public static void sendDeathRevival(PlayerEngineController mod, Character character, String deathCause) {
        LOGGER.info("Sending death revival character={} cause={}", character, deathCause);
        AgentConversationData data = getOrCreateEventQueueData(mod);
        data.autonomySpawned();
        data.onDeathRevival(deathCause);
    }

    private static boolean namesCompanion(String text, AgentConversationData data) {
        if (text == null) return false;
        for (String name : new String[] {data.getCharacter().name(), data.getCharacter().shortName()}) {
            if (name != null && !name.isBlank() && java.util.regex.Pattern.compile(
                    "(?iu)(?<![\\p{L}\\p{N}_])" + java.util.regex.Pattern.quote(name) + "(?![\\p{L}\\p{N}_])")
                    .matcher(text).find()) return true;
        }
        return false;
    }

    public static void resetMemory(PlayerEngineController mod) {
        mod.getAIPersistantData().clearHistory();
    }

    private static boolean isCloseToPlayer(AgentConversationData data, String userName) {
        // Owner-bypass REMOVED (Workstream 4, decision 11a): the bot hears the owner only when within
        // messagePassingMaxDistance (<64) in the SAME dimension, exactly like any other player.
        // StatusUtils.getDistanceToUsername already scans only mod.getWorld().players() (the BOT's
        // dimension) and returns Float.MAX_VALUE for cross-dimension players, so dimension gating falls
        // out for free — no new code is needed; the bypass was the only escape from both checks.
        // Consequence (decision 11b): the owner can no longer prompt the bot via chat/voice from >64
        // blocks or another dimension. Event-driven recall/return/revival are unaffected (they do not
        // route through onUserChatMessage).
        LOGGER.info("Passing msg btw {} <-> {}", data.getName(), userName);
        PlayerEngineController mod = data.getMod();
        if (mod == null || mod.getPlayer() == null || mod.getWorld() == null) {
            // A companion without a live body (for example a despawn race) is in nobody's range.
            return false;
        }
        return StatusUtils.getDistanceToUsername(mod, userName) < messagePassingMaxDistance;
    }

    /**
     * Lookup-only: the live conversation owned by exactly this controller, or null. Never creates a queue and never
     * returns a newer occupant of the same entity UUID.
     */
    public static AgentConversationData lifecycleConversationFor(UUID entityUuid, PlayerEngineController expected) {
        if (entityUuid == null || expected == null) return null;
        AgentConversationData data = queueData.get(entityUuid);
        return data != null && data.getMod() == expected ? data : null;
    }

    /** After the final flush: removes the closed queue by identity only, so a successor's queue is kept. */
    public static boolean removeClosedConversation(UUID entityUuid, AgentConversationData closed) {
        return entityUuid != null && closed != null && queueData.remove(entityUuid, closed);
    }

    public static void despwnCompanion(UUID id) {
        AgentConversationData removed = queueData.remove(id);
        if (removed != null) {
            removed.resetForClear();
            CompanionWorkGate.onBodyRemoved(id);
        }
    }

    public static void syncQueueData(Collection<UUID> validUuids) {
        for (UUID id : new ArrayList<>(queueData.keySet())) {
            if (!validUuids.contains(id)) {
                despwnCompanion(id);
            }
        }
    } 

    public static Collection<AgentConversationData> getDataByOwner(UUID ownerId) {
        if (ownerId == null) return Collections.emptyList();
        return queueData.values().stream()
                .filter(data -> {
                    if (data == null || data.getMod() == null) return false;
                    Player owner = data.getMod().getOwner();
                    if(owner == null) return false;
                    LOGGER.info("getDataByOwner: ownerId={}, test={}", ownerId, owner.getUUID());
                    return owner != null && ownerId.equals(owner.getUUID());
                })
                .collect(Collectors.toList());
    }

    /** Summary of what {@link #clearPendingWork} drained, for operator feedback. */
    public record QueueClearSummary(int queuesCleared, int bucketsShutdown) {
    }

    /**
     * Flush every {@link AgentConversationData} event queue, reset per-bot greeting / in-flight
     * flags, and shut down all per-billing LLM completer buckets. Persisted conversation history
     * is preserved (this drains pending work, not memory). Lazy bucket reconstruction takes care
     * of the next dispatch.
     */
    public static QueueClearSummary clearPendingWork() {
        int queuesCleared = 0;
        for (AgentConversationData data : queueData.values()) {
            data.resetForClear();
            queuesCleared++;
        }
        int bucketsShutdown = llmCompletersByBillingKey.size();
        for (LLMCompleter c : new ArrayList<>(llmCompletersByBillingKey.values())) {
            c.shutdown();
        }
        llmCompletersByBillingKey.clear();
        LOGGER.info("ConversationManager.clearPendingWork: queuesCleared={} bucketsShutdown={}",
                queuesCleared, bucketsShutdown);
        return new QueueClearSummary(queuesCleared, bucketsShutdown);
    }

    /**
     * Scoped variant of {@link #clearPendingWork}: only touches conversations whose owner UUID
     * matches. Bucket shutdown is best-effort here — if the owner is also the billing key (e.g.
     * OWNER_PAYS_ALL online) we shut that bucket, otherwise we leave shared buckets alone.
     */
    public static QueueClearSummary clearPendingWorkFor(UUID ownerUuid) {
        if (ownerUuid == null) {
            return new QueueClearSummary(0, 0);
        }
        int queuesCleared = 0;
        HashSet<String> seenBillingKeys = new HashSet<>();
        for (AgentConversationData data : queueData.values()) {
            Player owner = data.getMod() != null ? data.getMod().getOwner() : null;
            if (owner == null || !ownerUuid.equals(owner.getUUID())) {
                continue;
            }
            try {
                Player2PayerResolution.ApiBillingContext billing = data.previewBilling();
                String billingKey = billing != null ? billing.billingKey() : null;
                if (billingKey != null) {
                    seenBillingKeys.add(billingKey);
                }
            } catch (Exception e) {
                LOGGER.warn("clearPendingWorkFor: previewBilling threw for owner={}, msg={}", ownerUuid, e.getMessage());
            }
            data.resetForClear();
            queuesCleared++;
        }
        int bucketsShutdown = 0;
        for (String billingKey : seenBillingKeys) {
            LLMCompleter removed = llmCompletersByBillingKey.remove(billingKey);
            if (removed != null) {
                removed.shutdown();
                bucketsShutdown++;
            }
        }
        LOGGER.info("ConversationManager.clearPendingWorkFor owner={}: queuesCleared={} bucketsShutdown={}",
                ownerUuid, queuesCleared, bucketsShutdown);
        return new QueueClearSummary(queuesCleared, bucketsShutdown);
    }
}
