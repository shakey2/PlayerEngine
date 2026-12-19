package com.player2.playerengine.player2api.network;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.Player2ClientApiBridge;
import com.player2.playerengine.player2api.network.TtsClientPreferenceStore;
import com.player2.playerengine.player2api.auth.TokenStorage;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.decision.CommandDecisionService;
import com.player2.playerengine.player2api.manager.ConversationManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Stops AI controllers when billing players disconnect per server policy.
 */
public final class Player2DisconnectHandler {
    private static final Logger LOGGER = LogManager.getLogger();

    private Player2DisconnectHandler() {
    }

    public static void onPlayerQuit(net.minecraft.world.entity.player.Player player) {
        if (!(player instanceof ServerPlayer leaving)) {
            return;
        }
        var cfg = Player2ServerConfigHolder.get();
        var leavingId = leaving.getUUID();
        TtsClientPreferenceStore.clear(leavingId);
        CommandLocaleHintStore.clear(leavingId);
        String leavingName = leaving.getName().getString();

        for (AgentConversationData data : ConversationManager.queueData.values()) {
            PlayerEngineController c = data.getMod();
            Player owner = c.getOwner();
            String ownerName = owner != null ? owner.getName().getString() : "";
            String initiator = data.getChainInitiatorUsername();

            boolean ownerDisconnected = owner != null && owner.getUUID().equals(leavingId);

            boolean stopForPrompter = initiator != null
                    && (cfg.isDedicatedClientProxy() || cfg.getPayerMode() == Player2PayerMode.PROMPTER_PAYS)
                    && initiator.equals(leavingName);

            boolean stopForOwner = cfg.getPayerMode() == Player2PayerMode.OWNER_PAYS_ALL
                    && ownerDisconnected
                    && !(cfg.isOwnerOfflineServerContinuation()
                    && !cfg.isDedicatedClientProxy()
                    && !TokenStorage.getToken(ownerName, c.getPlayer2APIService().getClientId()).isEmpty());

            if (stopForPrompter || stopForOwner) {
                LOGGER.info("Player2: stopping controller due to disconnect policy (entity={})",
                        c.getEntity().getUUID());
                data.resetSchematicLookupEpisode();
                // A turn waiting on a command decision ends without a chat call (this path does not invalidate it).
                CommandDecisionService.global().cancelFor(data.getUUID());
                c.stop(StopReason.CANCELLED_DISCONNECT);
                // Per-billing bucket replaced the old global lock: shut down the bucket keyed by
                // the disconnecting player so an in-flight proxy call doesn't pin the executor
                // for the full request timeout while the client is gone.
                ConversationManager.shutdownCompleterForBillingKey(leavingId.toString());
                Player2ClientApiBridge.cancelPendingForPlayer(leavingId);
            }
        }
    }
}
