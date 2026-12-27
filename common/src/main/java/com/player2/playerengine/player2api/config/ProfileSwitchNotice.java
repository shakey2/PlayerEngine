package com.player2.playerengine.player2api.config;

import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

/**
 * Delivers the one-time operator notice after a legacy {@code SWITCH_PROFILE} server config was converted
 * to stop-at-limit (see {@link LegacyProfileRoutingMigration}). Kept apart from the join handler so it can be
 * tested without a live server.
 */
public final class ProfileSwitchNotice {
    /** Translation key of the notice (player-facing, keyed in {@code en_us.json}). */
    public static final String NOTICE_KEY = "message.playerengine.budget.profile_switch_retired";

    private ProfileSwitchNotice() {
    }

    /**
     * Called when a player joins. {@code canManage} is true for a player who can manage the server config
     * (operator level 2 or the singleplayer owner). Returns true when the notice was sent. A joining player
     * who cannot manage the config changes nothing, so a manager who joins later still gets it.
     */
    public static boolean onJoin(boolean canManage, Consumer<Component> send) {
        synchronized (Player2ServerConfigHolder.class) {
            if (!canManage || !Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending()) {
                return false;
            }
            send.accept(Component.translatable(NOTICE_KEY).withStyle(ChatFormatting.YELLOW));
            Player2ServerConfigHolder.markProfileSwitchNoticeDelivered();
            return true;
        }
    }
}
