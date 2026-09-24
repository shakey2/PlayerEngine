package com.player2.playerengine.tasks.farming;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.agentic.elliegps.FarmWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointSearchService;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable, generation-fenced hard protection derived from the authoritative EllieGPS farms. */
public final class RegisteredFarmProtectionSnapshot {
    private static final List<Direction> CARDINAL =
            List.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST);

    private final boolean available;
    private final long generation;
    private final Map<String, Set<Long>> protectedByDimension;
    private final Map<String, Map<Long, String>> owners;

    private RegisteredFarmProtectionSnapshot(
            boolean available, long generation, Map<String, Set<Long>> protectedByDimension,
            Map<String, Map<Long, String>> owners) {
        this.available = available;
        this.generation = generation;
        this.protectedByDimension = protectedByDimension;
        this.owners = owners;
    }

    public static RegisteredFarmProtectionSnapshot unavailable() {
        return new RegisteredFarmProtectionSnapshot(false, -1L, Map.of(), Map.of());
    }

    public static RegisteredFarmProtectionSnapshot fromRecords(
            long generation, List<WaypointRecord> records) {
        if (generation < 0 || records == null
                || records.size() > WaypointSearchService.MAX_AUTHORITATIVE_RECORDS) {
            return unavailable();
        }
        try {
            Map<String, Set<Long>> mutable = new HashMap<>();
            Map<String, Map<Long, String>> owners = new HashMap<>();
            for (WaypointRecord record : records) {
                if (record == null) {
                    return unavailable();
                }
                if (!WaypointTypes.FARM.equals(record.type)) {
                    continue;
                }
                BlockPos source = record.canonicalBlockPos();
                if (source == null || record.dimension == null
                        || !WaypointRecord.idFor(record.dimension, source).equals(record.id)) {
                    return unavailable();
                }
                FarmWaypointData data = record.farmData();
                if (data != null) {
                    if (data.isSugarCaneTrench()) {
                        add(mutable, owners, record.id, record.dimension, source, data.direction().orElseThrow());
                    } else if (!data.isSupportedVersion()) {
                        return unavailable();
                    }
                    continue;
                }
                if (!record.hasInvalidFarmData()) {
                    return unavailable();
                }
                JsonElement raw = record.invalidFarmRawData();
                if (raw == null || !raw.isJsonObject()) {
                    return unavailable();
                }
                JsonObject object = raw.getAsJsonObject();
                if (!object.has("dataVersion") || object.get("dataVersion").getAsInt() != 3
                        || !object.has("kind")
                        || !FarmWaypointData.SUGAR_CANE_KIND.equals(object.get("kind").getAsString())) {
                    return unavailable();
                }
                // A known v3 trench with corrupt direction/counts still owns every possible rotation.
                for (Direction direction : CARDINAL) {
                    add(mutable, owners, record.id, record.dimension, source, direction);
                }
            }
            Map<String, Set<Long>> frozen = new HashMap<>();
            mutable.forEach((dimension, cells) -> frozen.put(dimension, Set.copyOf(cells)));
            Map<String, Map<Long, String>> frozenOwners = new HashMap<>();
            owners.forEach((dimension, cells) -> frozenOwners.put(dimension, Map.copyOf(cells)));
            return new RegisteredFarmProtectionSnapshot(true, generation, Map.copyOf(frozen), Map.copyOf(frozenOwners));
        } catch (RuntimeException invalid) {
            return unavailable();
        }
    }

    private static void add(
            Map<String, Set<Long>> byDimension, Map<String, Map<Long, String>> owners,
            String waypointId, String dimension,
            BlockPos source, Direction direction) {
        Set<Long> cells = byDimension.computeIfAbsent(dimension, ignored -> new HashSet<>());
        for (BlockPos position : SugarCaneFarmGeometry.protectedColumns(source, direction)) {
            cells.add(position.asLong());
            owners.computeIfAbsent(dimension, ignored -> new HashMap<>()).merge(
                    position.asLong(), waypointId, (first, second) -> first.equals(second) ? first : "");
        }
    }

    public boolean availableAt(long authoritativeGeneration) {
        return available && generation == authoritativeGeneration;
    }

    public boolean contains(String dimension, BlockPos position) {
        Set<Long> cells = protectedByDimension.get(dimension);
        return cells != null && cells.contains(position.asLong());
    }

    public long generation() {
        return generation;
    }

    public boolean ownsExclusively(String waypointId, String dimension, BlockPos position) {
        Map<Long, String> cells = owners.get(dimension);
        return cells != null && waypointId.equals(cells.get(position.asLong()));
    }
}
