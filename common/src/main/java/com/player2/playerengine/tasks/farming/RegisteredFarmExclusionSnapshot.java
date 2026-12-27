package com.player2.playerengine.tasks.farming;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.FarmWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointSearchService;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * Immutable, fail-closed snapshot of every registered farm's horizontal 9x9 footprint.
 * Stale and future-payload records remain exclusions: registration uncertainty may suppress a
 * source, but it may never authorize harvesting from a plot the bot has already recorded.
 */
public final class RegisteredFarmExclusionSnapshot {
    private static volatile CachedSnapshot cached;

    private final boolean available;
    private final List<BlockPos> centers;
    private final List<CaneFootprint> caneFootprints;
    private final com.player2.playerengine.agentic.elliegps.EllieGPSStoreRegistry.FarmAuthority authority;

    private RegisteredFarmExclusionSnapshot(
            boolean available, List<BlockPos> centers, List<CaneFootprint> caneFootprints) {
        this(available, centers, caneFootprints, null);
    }

    private RegisteredFarmExclusionSnapshot(boolean available, List<BlockPos> centers,
            List<CaneFootprint> caneFootprints,
            com.player2.playerengine.agentic.elliegps.EllieGPSStoreRegistry.FarmAuthority authority) {
        this.available = available;
        this.authority = authority;
        this.centers = List.copyOf(centers);
        this.caneFootprints = List.copyOf(caneFootprints);
    }

    public static RegisteredFarmExclusionSnapshot capture(String dimensionId) {
        return unavailable();
    }

    /** Captures a scope-aware exclusion snapshot from the caller's lease. */
    public static RegisteredFarmExclusionSnapshot capture(
            EllieGPSAccess access,
            String dimensionId) {
        if (access == null) {
            return unavailable();
        }
        try {
            long generation = access.mutationGeneration();
            var authority = access.farmAuthority();
            if (authority == null || !authority.ready()) return unavailable();
            CachedSnapshot current = cached;
            if (current != null
                    && current.access() == access
                    && current.generation() == generation
                    && current.snapshot().authority == authority
                    && current.snapshot().available()
                    && Objects.equals(current.dimensionId(), dimensionId)) {
                return current.snapshot();
            }
            var bounded = authority.boundedRecords();
            RegisteredFarmExclusionSnapshot snapshot =
                    !bounded.available() || !bounded.complete()
                            ? unavailable()
                            : fromRecords(dimensionId, bounded.records());
            if (access.mutationGeneration() != generation || !authority.ready()) {
                return unavailable();
            }
            snapshot = new RegisteredFarmExclusionSnapshot(snapshot.available, snapshot.centers, snapshot.caneFootprints, authority);
            cached = new CachedSnapshot(access, generation, dimensionId, snapshot);
            return snapshot;
        } catch (RuntimeException storeFailure) {
            return unavailable();
        }
    }

    static RegisteredFarmExclusionSnapshot fromRecords(
            String dimensionId,
            Iterable<WaypointRecord> records) {
        if (dimensionId == null || dimensionId.isBlank() || records == null) {
            return unavailable();
        }
        ArrayList<BlockPos> centers = new ArrayList<>();
        ArrayList<CaneFootprint> cane = new ArrayList<>();
        int inspected = 0;
        for (WaypointRecord record : records) {
            if (++inspected > WaypointSearchService.MAX_AUTHORITATIVE_RECORDS) {
                return unavailable();
            }
            if (record == null
                    || !WaypointTypes.FARM.equals(record.type)
                    || !dimensionId.equals(record.dimension)) {
                continue;
            }
            BlockPos center = record.canonicalBlockPos();
            if (center == null || !WaypointRecord.idFor(record.dimension, center).equals(record.id)) {
                return unavailable();
            }
            FarmWaypointData data = record.farmData();
            if (data != null && data.isSugarCaneTrench()) {
                cane.add(new CaneFootprint(center.immutable(), data.direction().orElseThrow()));
            } else if (data != null && data.isSupportedVersion()) {
                centers.add(center.immutable());
            } else if (record.hasInvalidFarmData()) {
                JsonElement raw = record.invalidFarmRawData();
                if (!isKnownCanePayload(raw)) {
                    return unavailable();
                }
                for (Direction direction : List.of(
                        Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST)) {
                    cane.add(new CaneFootprint(center.immutable(), direction));
                }
            } else {
                return unavailable();
            }
        }
        centers.sort((first, second) -> {
            int x = Integer.compare(first.getX(), second.getX());
            if (x != 0) {
                return x;
            }
            int y = Integer.compare(first.getY(), second.getY());
            return y != 0 ? y : Integer.compare(first.getZ(), second.getZ());
        });
        return new RegisteredFarmExclusionSnapshot(true, centers, cane);
    }

    public static RegisteredFarmExclusionSnapshot unavailable() {
        return new RegisteredFarmExclusionSnapshot(false, List.of(), List.of());
    }

    public boolean available() {
        return available && (authority == null || authority.ready());
    }

    public int footprintCount() {
        return centers.size() + caneFootprints.size();
    }

    /**
     * Horizontal membership deliberately ignores Y: a crop, chest, or supporting soil anywhere
     * over/under a registered 9x9 column is conservatively excluded as a world source.
     */
    public boolean contains(BlockPos position) {
        Objects.requireNonNull(position, "position");
        if (!available()) {
            return true;
        }
        for (BlockPos center : centers) {
            if (Math.abs(position.getX() - center.getX()) <= FarmPlotPolicy.HYDRATION_RADIUS
                    && Math.abs(position.getZ() - center.getZ()) <= FarmPlotPolicy.HYDRATION_RADIUS) {
                return true;
            }
        }
        for (CaneFootprint footprint : caneFootprints) {
            if (SugarCaneFarmGeometry.containsProtectedColumn(
                    footprint.source(), footprint.direction(), position)) {
                return true;
            }
        }
        return false;
    }

    List<BlockPos> centers() {
        return centers;
    }

    private static boolean isKnownCanePayload(JsonElement raw) {
        try {
            if (raw == null || !raw.isJsonObject()) {
                return false;
            }
            JsonObject object = raw.getAsJsonObject();
            return object.has("dataVersion") && object.get("dataVersion").getAsInt() == 3
                    && object.has("kind")
                    && FarmWaypointData.SUGAR_CANE_KIND.equals(object.get("kind").getAsString());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private record CaneFootprint(BlockPos source, Direction direction) {}

    private record CachedSnapshot(
            EllieGPSAccess access,
            long generation,
            String dimensionId,
            RegisteredFarmExclusionSnapshot snapshot) {
    }
}
