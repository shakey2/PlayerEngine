package com.player2.playerengine.containeraccess;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/** Framework-free checks for the resolver's non-loading single/double-chest chunk gate. */
public final class ContainerResolverSelfTest {

    private ContainerResolverSelfTest() {
    }

    public static void runAll() {
        loadedSingleChestChecksOnlyCanonicalChunk();
        loadedDoubleChestChecksBothChunks();
        unloadedCanonicalStopsBeforeSecondaryProbe();
        unloadedSecondaryStopsAtSecondaryGuard();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("ContainerResolverSelfTest: all checks passed");
    }

    private static void loadedSingleChestChecksOnlyCanonicalChunk() {
        BlockPos canonical = new BlockPos(4, 64, 8);
        List<ChunkPos> probes = new ArrayList<>();
        BlockPos missing = ContainerResolver.firstUnloadedChestPosition(
                canonical,
                null,
                chunk -> {
                    probes.add(chunk);
                    return true;
                });
        require(missing == null, "loaded single chest is not blocked by a nonexistent secondary");
        require(probes.equals(List.of(new ChunkPos(canonical))),
                "single chest probes only its canonical chunk");
    }

    private static void loadedDoubleChestChecksBothChunks() {
        BlockPos canonical = new BlockPos(15, 64, 8);
        BlockPos secondary = new BlockPos(16, 64, 8);
        Set<ChunkPos> loaded = Set.of(new ChunkPos(canonical), new ChunkPos(secondary));
        List<ChunkPos> probes = new ArrayList<>();
        BlockPos missing = ContainerResolver.firstUnloadedChestPosition(
                canonical,
                secondary,
                chunk -> {
                    probes.add(chunk);
                    return loaded.contains(chunk);
                });
        require(missing == null, "loaded double chest passes the two-half chunk gate");
        require(probes.equals(List.of(new ChunkPos(canonical), new ChunkPos(secondary))),
                "double chest checks canonical before secondary");
    }

    private static void unloadedCanonicalStopsBeforeSecondaryProbe() {
        BlockPos canonical = new BlockPos(15, 64, 8);
        BlockPos secondary = new BlockPos(16, 64, 8);
        List<ChunkPos> probes = new ArrayList<>();
        BlockPos missing = ContainerResolver.firstUnloadedChestPosition(
                canonical,
                secondary,
                chunk -> {
                    probes.add(chunk);
                    return false;
                });
        require(canonical.equals(missing), "unloaded canonical half reports the canonical position");
        require(probes.equals(List.of(new ChunkPos(canonical))),
                "unloaded canonical half never probes the secondary chunk");
    }

    private static void unloadedSecondaryStopsAtSecondaryGuard() {
        BlockPos canonical = new BlockPos(15, 64, 8);
        BlockPos secondary = new BlockPos(16, 64, 8);
        List<ChunkPos> probes = new ArrayList<>();
        BlockPos missing = ContainerResolver.firstUnloadedChestPosition(
                canonical,
                secondary,
                chunk -> {
                    probes.add(chunk);
                    return chunk.equals(new ChunkPos(canonical));
                });
        require(secondary.equals(missing), "unloaded secondary half reports the connected position");
        require(probes.equals(List.of(new ChunkPos(canonical), new ChunkPos(secondary))),
                "unloaded secondary half stops after the two non-loading chunk probes");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
