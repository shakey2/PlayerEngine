package com.player2.playerengine.chunkloading;

import com.player2.playerengine.agentic.elliegps.EllieGPSMigrationAtomicFiles;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.util.Debug;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

/**
 * Tells the first host or operator who joins a world, once per world, that chunk loading can cause lag. The record is
 * {@code chunk_loading_notice.json}; a world that has it never gets the notice again. Server thread only.
 */
public final class ChunkLoadingNotice {
   static final String NOTICE_KEY = "message.playerengine.chunk_loading.lag_notice";
   private static final String RECORD = "{\"schemaVersion\":1,\"shown\":true}";

   /** Servers that got the notice in this session, so that a failed save doesn't repeat it before a restart. */
   private static final Set<Object> NOTIFIED = Collections.newSetFromMap(new IdentityHashMap<>());

   private ChunkLoadingNotice() {
   }

   /**
    * Called when a player joins. {@code canManage} is true for the host and for operators; other players change
    * nothing, so a manager who joins later still gets the notice. Returns true when it was sent.
    */
   public static boolean onJoin(MinecraftServer server, boolean canManage, Consumer<Component> send) {
      return server != null && canManage
            && onJoin(server, Player2NpcPersistencePaths.chunkLoadingNoticeFile(server), true, send);
   }

   /** The same without a game: {@code server} is only an identity here. */
   static boolean onJoin(Object server, Path record, boolean canManage, Consumer<Component> send) {
      if (!canManage || NOTIFIED.contains(server) || Files.exists(record)) {
         return false;
      }
      send.accept(Component.translatable(NOTICE_KEY).withStyle(ChatFormatting.YELLOW));
      NOTIFIED.add(server);
      try {
         EllieGPSMigrationAtomicFiles.writeAtomically(record, RECORD.getBytes(StandardCharsets.UTF_8));
      } catch (IOException | RuntimeException failed) {
         Debug.logWarning("Chunk loading: could not save %s; the lag notice comes again after a restart", record);
      }
      return true;
   }

   /** One game can open several worlds, so the memory ends with the server. */
   static void serverStopping(Object server) {
      NOTIFIED.remove(server);
   }
}
