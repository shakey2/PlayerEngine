package com.player2.playerengine.chunkloading;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.player2.playerengine.help.ArgNote;
import com.player2.playerengine.help.HelpEntry;
import com.player2.playerengine.help.HelpRegistry;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * {@code /playerengine chunks}: shows the chunks companions hold and vanilla's forced chunks, and removes forced ones.
 * It never touches a companion's hold. The root's requirement covers it, so it has none of its own.
 */
public final class ChunkLoadingCommands {
   /** Positions printed per line, so that a large area doesn't flood the chat; the total is always shown. */
   static final int MAX_LISTED = 100;

   private ChunkLoadingCommands() {
   }

   public static LiteralArgumentBuilder<CommandSourceStack> branch() {
      registerHelpEntries();
      return Commands.literal("chunks")
            .then(Commands.literal("list").executes(ctx -> list(ctx.getSource())))
            .then(Commands.literal("clear")
                  .then(Commands.literal("all").executes(ctx -> clearAll(ctx.getSource())))
                  .then(Commands.argument("chunkX", IntegerArgumentType.integer())
                        .then(Commands.argument("chunkZ", IntegerArgumentType.integer())
                              .executes(ctx -> clear(ctx.getSource(),
                                    IntegerArgumentType.getInteger(ctx, "chunkX"),
                                    IntegerArgumentType.getInteger(ctx, "chunkZ"))))));
   }

   private static void registerHelpEntries() {
      HelpRegistry.register(new HelpEntry("playerengine", "chunks list", "chunks list",
            "help.playerengine.chunks-list.short", "help.playerengine.chunks-list.long",
            List.of(), 2, "help.playerengine.chunks.perm", "diagnostics"));
      HelpRegistry.register(new HelpEntry("playerengine", "chunks clear", "chunks clear <chunkX> <chunkZ>",
            "help.playerengine.chunks-clear.short", "help.playerengine.chunks-clear.long",
            List.of(new ArgNote("chunkX, chunkZ", "help.playerengine.chunks-clear.arg.chunk")),
            2, "help.playerengine.chunks.perm", "diagnostics"));
      HelpRegistry.register(new HelpEntry("playerengine", "chunks clear all", "chunks clear all",
            "help.playerengine.chunks-clear-all.short", "help.playerengine.chunks-clear-all.long",
            List.of(), 2, "help.playerengine.chunks.perm", "diagnostics"));
   }

   private static int list(CommandSourceStack source) {
      boolean any = false;
      boolean anyForced = false;
      for (ServerLevel level : source.getServer().getAllLevels()) {
         Collection<ChunkPos> held = CompanionChunkHolds.heldChunks(level);
         Collection<ChunkPos> forced = forcedChunks(level);
         if (held.isEmpty() && forced.isEmpty()) {
            continue;
         }
         if (!any) {
            source.sendSuccess(() -> Component.translatable("command.playerengine.chunks.list_header")
                  .withStyle(ChatFormatting.GOLD), false);
            any = true;
         }
         source.sendSuccess(() -> Component.translatable("command.playerengine.chunks.list_dimension",
               dimension(level)).withStyle(ChatFormatting.YELLOW), false);
         if (!held.isEmpty()) {
            source.sendSuccess(() -> positions(Component.translatable("command.playerengine.chunks.list_held",
                  held.size(), listed(held)), held.size()), false);
         }
         if (!forced.isEmpty()) {
            anyForced = true;
            source.sendSuccess(() -> positions(Component.translatable("command.playerengine.chunks.list_forced",
                  forced.size(), listed(forced)), forced.size()), false);
         }
      }
      if (!any) {
         source.sendSuccess(() -> Component.translatable("command.playerengine.chunks.list_none"), false);
      } else if (anyForced) {
         source.sendSuccess(() -> Component.translatable("command.playerengine.chunks.list_origin_unknown")
               .withStyle(ChatFormatting.GRAY), false);
      }
      return 1;
   }

   private static int clear(CommandSourceStack source, int x, int z) {
      ServerLevel level = source.getLevel();
      // Look first: setChunkForced on a chunk that isn't forced cancels the pending save of an earlier removal.
      if (!level.getForcedChunks().contains(ChunkPos.asLong(x, z))) {
         source.sendFailure(Component.translatable("command.playerengine.chunks.not_forced", x, z, dimension(level)));
         return 0;
      }
      level.setChunkForced(x, z, false);
      source.sendSuccess(() -> Component.translatable("command.playerengine.chunks.cleared", x, z, dimension(level)), true);
      return 1;
   }

   private static int clearAll(CommandSourceStack source) {
      ServerLevel level = source.getLevel();
      // A copy: vanilla's set is a live view that each removal changes.
      List<ChunkPos> forced = forcedChunks(level);
      for (ChunkPos chunk : forced) {
         level.setChunkForced(chunk.x, chunk.z, false);
      }
      source.sendSuccess(() -> Component.translatable("command.playerengine.chunks.cleared_all",
            dimension(level), forced.size()), true);
      return forced.size();
   }

   private static List<ChunkPos> forcedChunks(ServerLevel level) {
      return level.getForcedChunks().longStream().mapToObj(ChunkPos::new).toList();
   }

   private static String dimension(ServerLevel level) {
      return level.dimension().location().toString();
   }

   private static String listed(Collection<ChunkPos> chunks) {
      return chunks.stream()
            .sorted(Comparator.<ChunkPos>comparingInt(chunk -> chunk.x).thenComparingInt(chunk -> chunk.z))
            .limit(MAX_LISTED)
            .map(ChunkPos::toString)
            .collect(Collectors.joining(" "));
   }

   private static Component positions(MutableComponent line, int total) {
      return total <= MAX_LISTED ? line : line.append(" ")
            .append(Component.translatable("command.playerengine.chunks.list_more", total - MAX_LISTED));
   }
}
