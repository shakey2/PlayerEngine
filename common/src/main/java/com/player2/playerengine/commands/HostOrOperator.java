package com.player2.playerengine.commands;

import java.util.function.Predicate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * The one rule for owner and operator commands of both mods: a source with the permission level (the server console
 * included), or the player who hosts the world, also with cheats off. A dedicated server has no host
 * ({@code DedicatedServer.isSingleplayerOwner} is always false), so there only the level counts.
 */
public final class HostOrOperator {
   private HostOrOperator() {
   }

   public static boolean allows(CommandSourceStack source, int level) {
      return source.hasPermission(level) || isHost(source.getServer(), source.getPlayer());
   }

   /** The same rule for code that has a player and no command source. */
   public static boolean allows(MinecraftServer server, ServerPlayer player, int level) {
      return player != null && (player.hasPermissions(level) || isHost(server, player));
   }

   /** For {@code .requires(...)}. */
   public static Predicate<CommandSourceStack> requirement(int level) {
      return source -> allows(source, level);
   }

   /** True when the source passes only because its player hosts the world. */
   public static boolean onlyAsHost(CommandSourceStack source, int level) {
      return !source.hasPermission(level) && allows(source, level);
   }

   private static boolean isHost(MinecraftServer server, ServerPlayer player) {
      return server != null && player != null && server.isSingleplayerOwner(player.getGameProfile());
   }
}
