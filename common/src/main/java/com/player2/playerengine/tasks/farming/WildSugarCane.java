package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** One loaded-only search per acquisition round. Checkpoints hold coordinates, never chunks or worlds. */
final class WildSugarCane {
    static final int RADIUS = 32;
    private static final int MAX_HEIGHT = 4;
    private static final int PROBES_PER_TICK = 24;
    private static final int CELLS_PER_TICK = 512;
    private static final int[] BANK_HEIGHTS = {0, 1, -1};
    private final BlockPos origin;
    private final BlockPos farm;
    private final List<BlockPos> sections;
    private final TreeSet<BlockPos> bases;
    private int section;
    private int cell;

    WildSugarCane(BlockPos origin, BlockPos farm) {
        this.origin = origin.immutable();
        this.farm = farm.immutable();
        Set<BlockPos> covered = new LinkedHashSet<>();
        cover(covered, origin);
        cover(covered, farm);
        sections = List.copyOf(covered);
        bases = new TreeSet<>(Comparator.comparingDouble((BlockPos at) -> at.distSqr(this.origin))
                .thenComparingLong(BlockPos::asLong));
    }

    private static void cover(Set<BlockPos> sections, BlockPos center) {
        for (int x = (center.getX() - RADIUS) >> 4; x <= (center.getX() + RADIUS) >> 4; x++)
            for (int z = (center.getZ() - RADIUS) >> 4; z <= (center.getZ() + RADIUS) >> 4; z++)
                for (int y = (center.getY() - RADIUS) >> 4; y <= (center.getY() + RADIUS) >> 4; y++)
                    sections.add(new BlockPos(x, y, z));
    }

    boolean advance(ServerLevel level) {
        return advance(key -> {
            LevelChunk chunk = level.getChunkSource().getChunkNow(key.getX(), key.getZ());
            int index = level.getSectionIndex(key.getY() << 4);
            if (chunk == null || index < 0 || index >= chunk.getSections().length) return null;
            LevelChunkSection blocks = chunk.getSections()[index];
            if (blocks == null || blocks.hasOnlyAir() || !blocks.maybeHas(s -> s.is(Blocks.SUGAR_CANE))) return null;
            return i -> blocks.getBlockState(i & 15, i >> 8, (i >> 4) & 15).is(Blocks.SUGAR_CANE);
        }, at -> level.getBlockState(at).is(Blocks.SUGAR_CANE));
    }

    boolean advance(Function<BlockPos, IntPredicate> lookup, Predicate<BlockPos> cane) {
        int budget = CELLS_PER_TICK;
        for (int probes = 0; section < sections.size() && probes < PROBES_PER_TICK && budget > 0; probes++) {
            BlockPos key = sections.get(section);
            IntPredicate matches = lookup.apply(key);
            if (matches != null) {
                while (cell < 4096 && budget > 0) {
                    int i = cell++;
                    budget--;
                    if (!matches.test(i)) continue;
                    BlockPos pos = new BlockPos((key.getX() << 4) + (i & 15), (key.getY() << 4) + (i >> 8),
                            (key.getZ() << 4) + ((i >> 4) & 15));
                    if (!cane.test(pos.below()) && cane.test(pos.above())) remember(pos);
                }
                if (cell < 4096) return false;
            }
            section++;
            cell = 0;
        }
        return section == sections.size();
    }

    void remember(BlockPos base) {
        if (Math.min(base.distSqr(origin), base.distSqr(farm)) <= RADIUS * RADIUS) {
            bases.add(base.immutable());
            if (bases.size() > PlantableSourcePlanner.MAX_SCANNER_VISITS) bases.pollLast();
        }
    }

    // Each position receives its own receipt. Breaking the middle first would drop an unchecked top.
    List<BlockPos> upperGrowth(Predicate<BlockPos> cane, Predicate<BlockPos> denied) {
        List<BlockPos> result = new ArrayList<>();
        for (BlockPos base : bases) {
            if (denied.test(base) || denied.test(base.below()) || !cane.test(base) || cane.test(base.below())) continue;
            int height = 1;
            while (height <= MAX_HEIGHT && cane.test(base.above(height))) height++;
            if (height > MAX_HEIGHT) continue;
            for (int i = height - 1; i > 0; i--) {
                BlockPos target = base.above(i);
                if (denied.test(target)) break;
                result.add(target);
                if (result.size() >= PlantableSourcePlanner.MAX_SCANNER_VISITS) return List.copyOf(result);
            }
        }
        return List.copyOf(result);
    }

    /** Recheck the whole supporting column including the base immediately before each click. */
    static BlockPos liveBase(BlockPos top, Predicate<BlockPos> cane, Predicate<BlockPos> denied) {
        if (!cane.test(top) || cane.test(top.above()) || !cane.test(top.below()) || denied.test(top)) return null;
        BlockPos base = top;
        for (int height = 1; cane.test(base.below()); height++) {
            if (height >= MAX_HEIGHT) return null;
            base = base.below();
            if (denied.test(base)) return null;
        }
        return denied.test(base.below()) ? null : base;
    }

    static boolean safeBank(PlayerEngineController controller, BlockPos at) {
        return FarmStanceNavigation.safeCaneBank(controller, at)
                || FarmStanceNavigation.caneBedStance(controller, at) == FarmStanceNavigation.CaneBedStance.OPEN;
    }

    static BlockPos stance(PlayerEngineController controller, BlockPos top, Set<BlockPos> missed) {
        var level = controller.getWorld();
        var store = PlayerPlacedBlockStore.get();
        if (store == null || !ChunkReadiness.isReady(level, top)) return null;
        String dimension = level.dimension().location().toString();
        Predicate<BlockPos> protectedAt = at -> store.contains(dimension, at);
        BlockPos base = liveBase(top, at -> level.getBlockState(at).is(Blocks.SUGAR_CANE), protectedAt);
        if (base == null) return null;
        var aim = FarmStanceNavigation.CaneReach.live(controller);
        List<BlockPos> feet = new ArrayList<>();
        for (int dx = -aim.radius(); dx <= aim.radius(); dx++)
            for (int dz = -aim.radius(); dz <= aim.radius(); dz++)
                for (int dy : BANK_HEIGHTS) {
                    BlockPos at = base.offset(dx, dy, dz);
                    if ((dx != 0 || dz != 0) && !missed.contains(at)) feet.add(at);
                }
        feet.sort(Comparator.comparingDouble((BlockPos at) -> at.distSqr(aim.current()))
                .thenComparingDouble(at -> at.distSqr(base)));
        for (BlockPos at : feet) {
            if (aim.loaded().test(at) && safeBank(controller, at)
                    && !protectedAt.test(at.below()) && !protectedAt.test(at) && !protectedAt.test(at.above())
                    && aim.upperPoint(at, top).isPresent()) return at;
        }
        return null;
    }
}
