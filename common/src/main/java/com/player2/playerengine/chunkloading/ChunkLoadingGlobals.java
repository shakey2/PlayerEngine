package com.player2.playerengine.chunkloading;

import com.player2.playerengine.PlayerEngineSettings;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import dev.architectury.event.events.common.LifecycleEvent;

/**
 * The install-wide inputs of {@link ChunkLoadingPolicy}, from memory. The last published global values are kept
 * here so that they still apply to dormant companions, which have no controller to ask.
 */
public final class ChunkLoadingGlobals {
   private static final ChunkLoadingPolicy.Global UNPUBLISHED =
         new ChunkLoadingPolicy.Global(null, ChunkLoadingPolicy.DEFAULT_RANGE, false);

   private static volatile ChunkLoadingPolicy.Global current = UNPUBLISHED;
   private static boolean lifecycleRegistered;

   private ChunkLoadingGlobals() {
   }

   /**
    * Reads the saved global values when a server starts, so they apply before any companion has loaded (a
    * companion's screen shows them right after a restart), and forgets them when it stops. Registered once from
    * {@code PlayerEngine.onInitialize}.
    */
   public static synchronized void registerLifecycle() {
      if (lifecycleRegistered) {
         return;
      }
      LifecycleEvent.SERVER_STARTING.register(server -> {
         current = UNPUBLISHED;
         PlayerEngineSettings.load(ChunkLoadingGlobals::publish);
      });
      LifecycleEvent.SERVER_STOPPED.register(server -> current = UNPUBLISHED);
      lifecycleRegistered = true;
   }

   /** Takes the three chunk-loading values of newly loaded or saved settings; a null argument changes nothing. */
   public static void publish(PlayerEngineSettings settings) {
      if (settings != null) {
         current = new ChunkLoadingPolicy.Global(settings.getChunkLoadingEnabled(),
               settings.getChunkLoadingRange(), settings.isChunkLoadingGlobalOverride());
      }
   }

   /** The last published global values; the defaults before the first publication. */
   public static ChunkLoadingPolicy.Global current() {
      return current;
   }

   /** The server values as they are now; an operator's change needs no publication. */
   public static ChunkLoadingPolicy.Server server() {
      Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
      return new ChunkLoadingPolicy.Server(config.isServerOverridesChunkLoading(),
            config.isServerChunkLoadingEnabled(),
            ChunkLoadingPolicy.clampRange(config.getServerChunkLoadingMaxRange()));
   }

   /** What applies to a companion with these own values right now. */
   public static ChunkLoadingPolicy.Effective resolve(boolean dedicated, CompanionChunkSettings own) {
      return ChunkLoadingPolicy.resolve(dedicated, current(), server(), own);
   }
}
