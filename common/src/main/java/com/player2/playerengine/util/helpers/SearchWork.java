package com.player2.playerengine.util.helpers;

/**
 * The two counts of a bounded search, palette tests and block reads. Each counts what is really done: one for every
 * block state looked up in the set of target blocks, plus one for every {@code BlockOptionalMeta} compared.
 */
public final class SearchWork {
   /** The most entries of a section palette; a larger one is the global palette, which is not tested. */
   public static final int PALETTE_MAX = 256;
   /** The blocks of one chunk section. */
   public static final int SECTION_BLOCKS = 4_096;

   private long paletteTests;
   private long blockReads;

   /** The most one palette check can cost with this many targets. */
   public static long maxPaletteCheck(int targets) {
      return PALETTE_MAX * (1L + targets);
   }

   /** The most one section read can cost with this many targets. */
   public static long maxSectionRead(int targets) {
      return SECTION_BLOCKS * (1L + targets);
   }

   /** One palette entry looked up in the set, with {@code compared} targets compared afterwards. */
   public void paletteTest(int compared) {
      this.paletteTests += 1L + compared;
   }

   /** One block looked up in the set, with {@code compared} targets compared afterwards. */
   public void blockRead(int compared) {
      this.blockReads += 1L + compared;
   }

   public long paletteTests() {
      return this.paletteTests;
   }

   public long blockReads() {
      return this.blockReads;
   }

   public long total() {
      return this.paletteTests + this.blockReads;
   }
}
