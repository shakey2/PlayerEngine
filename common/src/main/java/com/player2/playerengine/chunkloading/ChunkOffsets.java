package com.player2.playerengine.chunkloading;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * One table of chunk offsets, nearest first: ring by ring (the larger of |x| and |z|), inside a ring by distance.
 * So the first {@link #count count(r)} offsets are exactly the chunks of range r.
 */
public final class ChunkOffsets {
   /** Covers range 32 with its margin and the 40 chunks of {@code WorldScanner.repack}. */
   public static final int MAX_RADIUS = 40;

   private static final int[] X = new int[square(MAX_RADIUS)];
   private static final int[] Z = new int[square(MAX_RADIUS)];

   static {
      List<int[]> offsets = new ArrayList<>(X.length);
      for (int x = -MAX_RADIUS; x <= MAX_RADIUS; x++) {
         for (int z = -MAX_RADIUS; z <= MAX_RADIUS; z++) {
            offsets.add(new int[] {x, z});
         }
      }
      offsets.sort(Comparator.<int[]>comparingInt(o -> Math.max(Math.abs(o[0]), Math.abs(o[1])))
            .thenComparingInt(o -> o[0] * o[0] + o[1] * o[1])
            .thenComparingInt(o -> o[0])
            .thenComparingInt(o -> o[1]));
      for (int i = 0; i < X.length; i++) {
         X[i] = offsets.get(i)[0];
         Z[i] = offsets.get(i)[1];
      }
   }

   private ChunkOffsets() {
   }

   private static int square(int radius) {
      return (2 * radius + 1) * (2 * radius + 1);
   }

   /** The number of chunks of a range, (2r+1)², for 0 to {@link #MAX_RADIUS}. */
   public static int count(int radius) {
      if (radius < 0 || radius > MAX_RADIUS) {
         throw new IllegalArgumentException("chunk radius " + radius);
      }
      return square(radius);
   }

   public static int dx(int index) {
      return X[index];
   }

   public static int dz(int index) {
      return Z[index];
   }
}
