package com.player2.playerengine.structureprotection;

import com.player2.playerengine.automaton.api.Settings;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.GlazedTerracottaBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

/**
 * Blocks that somebody must have made: planks, glass, bricks, a chest. {@link PlayerPlacedBlockStore} knows only what was
 * placed while the mod ran; these also give away an older house, a village or a ruin. No path breaks them. What she is
 * told to mine is no path.
 */
public final class MadeBlocks {
    /** The list, open to data packs. Blocks with a block entity and the shapes below count without being on it. */
    static final TagKey<Block> TAG = TagKey.create(Registries.BLOCK, ResourceLocation.tryParse("playerengine:made_by_somebody"));

    private record Known(Object resources, Set<Block> blocks) { }

    private static volatile Known known;

    private static final Direction[] SIDES = Direction.values();

    private MadeBlocks() { }

    /** All of them, looked up once after every loading of the data packs. Server thread; the set may go anywhere. */
    public static Set<Block> of(Level level) {
        Object resources = level.getServer() == null ? null : level.getServer().getResourceManager();
        Known last = known;
        if (last != null && last.resources == resources) return last.blocks;
        Set<Block> blocks = new ReferenceOpenHashSet<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            if (isMade(block, block.defaultBlockState())) blocks.add(block);
        }
        known = new Known(resources, blocks);
        return blocks;
    }

    private static boolean isMade(Block block, BlockState state) {
        return state.is(TAG) || state.hasBlockEntity()
                || block instanceof StairBlock || block instanceof SlabBlock || block instanceof WallBlock
                || block instanceof FenceBlock || block instanceof FenceGateBlock || block instanceof IronBarsBlock
                || block instanceof DoorBlock || block instanceof TrapDoorBlock || block instanceof BedBlock
                || block instanceof BaseRailBlock || block instanceof LanternBlock || block instanceof GlazedTerracottaBlock;
    }

    /** For material that she may have to take away again. */
    public static boolean isMadeItem(Settings settings, Level level, ItemStack stack) {
        return settings.respectStructuresEnabled.get() && stack.getItem() instanceof BlockItem item
                && of(level).contains(item.getBlock());
    }

    /** For a click that nobody aimed at this block. */
    public static boolean stays(Settings settings, Level level, BlockPos pos) {
        if (!settings.respectStructuresEnabled.get()) return false;
        Set<Block> made = of(level);
        return made.contains(level.getBlockState(pos).getBlock()) || carries(made, level, level, pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * Something of the list hangs on this block or stands on it, and would fall off without it: a torch, a ladder, a rail,
     * a door. Any thread.
     */
    public static boolean carries(Set<Block> made, BlockGetter blocks, Level level, int x, int y, int z) {
        BlockPos.MutableBlockPos beside = new BlockPos.MutableBlockPos();
        for (Direction side : SIDES) {
            BlockState state = blocks.getBlockState(beside.set(x + side.getStepX(), y + side.getStepY(), z + side.getStepZ()));
            if (made.contains(state.getBlock()) && (side == Direction.UP && fallsLater(state.getBlock())
                    || !staysWithout(state, new WithoutBlock(blocks, level, new BlockPos(x, y, z)), beside.immutable()))) return true;
        }
        return false;
    }

    /** An anvil, concrete powder, a scaffold: they say that they could stay, and fall some ticks later. */
    private static boolean fallsLater(Block block) {
        return block instanceof FallingBlock || block instanceof ScaffoldingBlock;
    }

    /** A block of another mod may want a real world here. Then it counts as one that would fall off, and the search goes on. */
    private static boolean staysWithout(BlockState state, WithoutBlock world, BlockPos pos) {
        try {
            return state.canSurvive(world, pos);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
