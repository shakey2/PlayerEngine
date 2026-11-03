package com.player2.playerengine.player2api.utils;

import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Who a Player2 token is for. The real transport needs the {@link Player}; fake transports use only the
 * UUID and name and never touch {@link #player()}.
 */
public record TokenSubject(UUID playerUuid, String playerName, @Nullable Player player) {

    public TokenSubject {
        Objects.requireNonNull(playerUuid, "playerUuid");
        Objects.requireNonNull(playerName, "playerName");
    }

    /** The only constructor production code uses. */
    public static TokenSubject of(Player player) {
        Objects.requireNonNull(player, "player");
        return new TokenSubject(player.getUUID(), player.getName().getString(), player);
    }
}
