package com.player2.playerengine.chunkloading;

/** One companion's own switch and range; null means unset, so the global value is followed. */
public record CompanionChunkSettings(Boolean enabled, Integer range) {
   public static final CompanionChunkSettings UNSET = new CompanionChunkSettings(null, null);

   public boolean isUnset() {
      return this.enabled == null && this.range == null;
   }
}
