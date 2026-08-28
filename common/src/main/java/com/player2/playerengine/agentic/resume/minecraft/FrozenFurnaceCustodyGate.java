package com.player2.playerengine.agentic.resume.minecraft;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Non-loading dimension/chunk gate that must clear before a frozen furnace destination is read. */
public final class FrozenFurnaceCustodyGate {

    private FrozenFurnaceCustodyGate() {}

    public static <T> Result<T> resolve(
            String frozenDimensionId,
            String currentDimensionId,
            BooleanSupplier chunkLoaded,
            Supplier<T> destinationReader
    ) {
        Objects.requireNonNull(frozenDimensionId, "frozenDimensionId");
        Objects.requireNonNull(currentDimensionId, "currentDimensionId");
        Objects.requireNonNull(chunkLoaded, "chunkLoaded");
        Objects.requireNonNull(destinationReader, "destinationReader");
        if (!frozenDimensionId.equals(currentDimensionId)) {
            return new Result<>(Status.WRONG_DIMENSION, null);
        }
        if (!chunkLoaded.getAsBoolean()) {
            return new Result<>(Status.CHUNK_UNLOADED, null);
        }
        T destination = destinationReader.get();
        return destination == null
                ? new Result<>(Status.DESTINATION_UNAVAILABLE, null)
                : new Result<>(Status.AVAILABLE, destination);
    }

    public enum Status {
        AVAILABLE,
        WRONG_DIMENSION,
        CHUNK_UNLOADED,
        DESTINATION_UNAVAILABLE
    }

    public record Result<T>(Status status, T destination) {
        public Result {
            Objects.requireNonNull(status, "status");
            if ((status == Status.AVAILABLE) != (destination != null)) {
                throw new IllegalArgumentException("furnace custody result/status mismatch");
            }
        }

        public boolean available() {
            return status == Status.AVAILABLE;
        }
    }
}
