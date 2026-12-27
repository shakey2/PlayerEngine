package com.player2.playerengine.structureprotection;

import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;

/** Framework-free checks for durable finalized-build protection. */
public final class PlayerPlacedBlockStoreSelfTest {

    private static final String DIMENSION = "minecraft:overworld";

    private PlayerPlacedBlockStoreSelfTest() {
    }

    public static void runAll() throws Exception {
        durableCommitExcludesScaffoldAndStorageAndIsIdempotent();
        failedCommitRetainsDirtyTruthForRetry();
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("PlayerPlacedBlockStoreSelfTest: all checks passed");
    }

    private static void durableCommitExcludesScaffoldAndStorageAndIsIdempotent() throws Exception {
        Path worldRoot = Files.createTempDirectory("playerplaced-durable");
        try {
            PlayerPlacedBlockStore store = PlayerPlacedBlockStore.forSelfTest(worldRoot);
            BlockPos finalCell = new BlockPos(1, 64, 1);
            BlockPos scaffold = new BlockPos(2, 64, 1);
            BlockPos storage = new BlockPos(3, 64, 1);
            List<BlockPos> finalCells = List.of(finalCell, scaffold, storage);

            store.commitFinalizedBuildDurably(
                    DIMENSION, finalCells, List.of(scaffold), List.of(storage));
            require(store.size() == 1, "only one final cell should be retained");
            require(store.protectionLevel(DIMENSION, finalCell)
                            == PlayerPlacedBlockStore.ProtectionLevel.SOFT,
                    "final cell must be soft protected");
            require(store.protectionLevel(DIMENSION, scaffold)
                            == PlayerPlacedBlockStore.ProtectionLevel.NONE,
                    "scaffold must remain unprotected");
            require(store.protectionLevel(DIMENSION, storage)
                            == PlayerPlacedBlockStore.ProtectionLevel.NONE,
                    "temporary storage must remain unprotected");

            Path file = Player2NpcPersistencePaths.playerPlacedFile(worldRoot, DIMENSION);
            String firstPersist = Files.readString(file);
            require(firstPersist.contains(Long.toString(finalCell.asLong())),
                    "durable return must imply the final cell is on disk");

            store.commitFinalizedBuildDurably(
                    DIMENSION, finalCells, List.of(scaffold), List.of(storage));
            require(store.size() == 1, "repeating a durable commit must be idempotent");
            require(Files.readString(file).contains(Long.toString(finalCell.asLong())),
                    "idempotent retry must preserve the durable cell");
        } finally {
            deleteRecursively(worldRoot);
        }
    }

    private static void failedCommitRetainsDirtyTruthForRetry() throws Exception {
        Path worldRoot = Files.createTempFile("playerplaced-blocked", ".root");
        try {
            PlayerPlacedBlockStore store = PlayerPlacedBlockStore.forSelfTest(worldRoot);
            BlockPos finalCell = new BlockPos(9, 70, 9);
            expectThrows(() -> store.commitFinalizedBuildDurably(
                    DIMENSION, List.of(finalCell), List.of(), List.of()),
                    "a failed durable write must be surfaced");
            require(store.protectionLevel(DIMENSION, finalCell)
                            == PlayerPlacedBlockStore.ProtectionLevel.SOFT,
                    "failed persistence must retain the in-memory soft protection");

            Files.delete(worldRoot);
            Files.createDirectory(worldRoot);
            // The cell already exists, so this proves the failed bucket stayed dirty and the
            // set-idempotent retry still crossed the durable fence.
            store.commitFinalizedBuildDurably(
                    DIMENSION, List.of(finalCell), List.of(), List.of());
            require(Files.exists(Player2NpcPersistencePaths.playerPlacedFile(worldRoot, DIMENSION)),
                    "retry after a persistence fault must write the retained cell");
        } finally {
            deleteRecursively(worldRoot);
        }
    }

    private static void expectThrows(Runnable action, String message) {
        try {
            action.run();
        } catch (PlayerPlacedBlockStore.DurableFinalizedBuildCommitException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
