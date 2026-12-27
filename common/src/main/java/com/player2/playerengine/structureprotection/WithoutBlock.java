package com.player2.playerengine.structureprotection;

import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * The world as it would be with one block gone: a block can be asked whether it could stay there. The blocks come from
 * the caller, who may be the path search on its own thread, so nothing here loads a chunk.
 */
record WithoutBlock(BlockGetter blocks, Level level, BlockPos gone) implements LevelReader {
    @Override public BlockState getBlockState(BlockPos pos) {
        return gone.equals(pos) ? Blocks.AIR.defaultBlockState() : blocks.getBlockState(pos);
    }

    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override @Nullable public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override @Nullable public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) { return null; }
    @Override @Deprecated public boolean hasChunk(int x, int z) { return ChunkReadiness.isReady(level, x, z); }
    @Override public int getHeight(Heightmap.Types type, int x, int z) { return level.getHeight(type, x, z); }
    @Override public int getSkyDarken() { return level.getSkyDarken(); }
    @Override public BiomeManager getBiomeManager() { return level.getBiomeManager(); }
    @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { return level.getUncachedNoiseBiome(x, y, z); }
    @Override public boolean isClientSide() { return level.isClientSide(); }
    @Override @Deprecated public int getSeaLevel() { return level.getSeaLevel(); }
    @Override public DimensionType dimensionType() { return level.dimensionType(); }
    @Override public RegistryAccess registryAccess() { return level.registryAccess(); }
    @Override public FeatureFlagSet enabledFeatures() { return level.enabledFeatures(); }
    @Override public float getShade(Direction side, boolean shaded) { return level.getShade(side, shaded); }
    @Override public LevelLightEngine getLightEngine() { return level.getLightEngine(); }
    @Override public WorldBorder getWorldBorder() { return level.getWorldBorder(); }
    @Override public List<VoxelShape> getEntityCollisions(@Nullable Entity entity, AABB box) { return List.of(); }
    @Override public int getHeight() { return level.getHeight(); }
    @Override public int getMinBuildHeight() { return level.getMinBuildHeight(); }
}
