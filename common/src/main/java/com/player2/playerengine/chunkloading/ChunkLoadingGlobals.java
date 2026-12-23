package com.player2.playerengine.chunkloading;

import com.player2.playerengine.PlayerEngineSettings;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;

/**
 * The install-wide inputs of {@link ChunkLoadingPolicy}, from memory. The last published global values are kept
 * here so that they still apply to dormant companions, which have no controller to ask.
 */
public final class ChunkLoadingGlobals {
   private static final ChunkLoadingPolicy.Global UNPUBLISHED =
         new ChunkLoadingPolicy.Global(null, ChunkLoadingPolicy.DEFAULT_RANGE, false);

   private static volatile ChunkLoadingPolicy.Global current = UNPUBLISHED;

   private ChunkLoadingGlobals() {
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
