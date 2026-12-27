package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** Production waypoint CAS and parser checks for durable pre-input cane intents. */
public final class CaneMutationIntentSelfTest {
    private static final String DIMENSION = "minecraft:overworld";
    private static final String DIGEST_BEFORE = "1".repeat(64);
    private static final String DIGEST_AFTER = "2".repeat(64);

    private CaneMutationIntentSelfTest() {}

    public static void runAll() throws Exception {
        Path root = Files.createTempDirectory("cane-intent");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(
                UUID.fromString("00000000-0000-0000-0000-0000000000a1"), "cane-test");
        try {
            EllieGPSAccess access = runtime.registry().getOrLoad(scope);
            BlockPos source = new BlockPos(10, 64, 10);
            WaypointMutationResult prepared = FarmWaypointService.registerPrepared(access,
                    FarmWaypointObservation.sugarCane(
                            DIMENSION, source, Direction.NORTH, 18, 18, List.of(), 0),
                    WaypointRecord.ORIGIN_BOT_PLACED);
            require(committed(prepared), "prepared waypoint did not persist");
            WaypointRecord record = access.byPosition(DIMENSION, source);
            require(FarmWaypointService.readCaneIntent(record).status()
                            == FarmWaypointService.CaneIntentStatus.ABSENT,
                    "fresh prepared waypoint has unexpected intent");
            WaypointMutationResult begun = FarmWaypointService.beginCaneAttemptLedger(
                    access, record, access.mutationGeneration(),
                    "00000000-0000-0000-0000-0000000000b1",
                    "00000000-0000-0000-0000-0000000000c1");
            require(committed(begun), "fresh prepared waypoint did not persist attempt budget");
            record = begun.current();
            var pending = new FarmWaypointService.CaneMutationIntent(
                    "00000000-0000-0000-0000-0000000000b1",
                    "00000000-0000-0000-0000-0000000000c1",
                    1, "PLACE_SOURCE", source, DIGEST_BEFORE, DIGEST_AFTER, 1, false);
            require(!committed(FarmWaypointService.writeCaneIntent(
                    access, record, access.mutationGeneration(), pending.issued())),
                    "INPUT_ISSUED bypassed PREPARED");
            long generation = access.mutationGeneration();
            WaypointMutationResult written = FarmWaypointService.writeCaneIntent(
                    access, record, generation, pending);
            require(committed(written), "PREPARED intent was not committed");
            require(FarmWaypointService.readCaneIntent(written.current()).intent().equals(pending),
                    "committed intent did not round trip");
            require(!committed(FarmWaypointService.writeCaneIntent(
                    access, record, generation, pending.issued())),
                    "stale generation overwrote pending intent");
            record = written.current();
            WaypointMutationResult issued = FarmWaypointService.writeCaneIntent(
                    access, record, access.mutationGeneration(), pending.issued());
            require(committed(issued), "INPUT_ISSUED fence was not committed");
            require(FarmWaypointService.readCaneIntent(issued.current()).intent().inputIssued(),
                    "issued phase was lost");
            WaypointMutationResult advanced = FarmWaypointService.advanceCaneAttemptLedger(
                    access, issued.current(), access.mutationGeneration(), pending.operationId(),
                    pending.botId(), source, 0);
            int sourceSlot = com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry
                    .scanEnvelope(source, Direction.NORTH).indexOf(source);
            require(committed(advanced) && sourceSlot >= 0
                            && FarmWaypointService.readCaneAttemptLedger(advanced.current())
                                    .ledger().attemptsAt(sourceSlot) == 1,
                    "physical source attempt did not advance durable budget");
            require(!committed(FarmWaypointService.advanceCaneAttemptLedger(
                    access, issued.current(), access.mutationGeneration(), pending.operationId(),
                    pending.botId(), source, 0)),
                    "old waypoint generation replayed physical attempt");
            WaypointMutationResult second = FarmWaypointService.advanceCaneAttemptLedger(
                    access, advanced.current(), access.mutationGeneration(), pending.operationId(),
                    pending.botId(), source, 0);
            WaypointMutationResult third = FarmWaypointService.advanceCaneAttemptLedger(
                    access, second.current(), access.mutationGeneration(), pending.operationId(),
                    pending.botId(), source, 0);
            require(committed(second) && committed(third)
                            && FarmWaypointService.readCaneAttemptLedger(third.current())
                                    .ledger().attemptsAt(sourceSlot) == 3,
                    "third physical attempt did not consume the last slot budget");
            require(!committed(FarmWaypointService.advanceCaneAttemptLedger(
                    access, third.current(), access.mutationGeneration(), pending.operationId(),
                    pending.botId(), source, 0)),
                    "fourth physical attempt exceeded the per-target budget");
            WaypointRecord nonStalePending = third.current().copy();
            nonStalePending.stale = false;
            require(FarmWaypointService.readCaneIntent(nonStalePending).status()
                            == FarmWaypointService.CaneIntentStatus.MALFORMED,
                    "completed waypoint accepted a pending intent");
            require(!committed(FarmWaypointService.writeCaneIntent(
                    access, nonStalePending, access.mutationGeneration(), pending.issued())),
                    "completed waypoint rewrote a pending intent");
            runtime.close();
            runtime = new EllieGPSRuntimeState(root);
            access = runtime.registry().getOrLoad(scope);
            record = access.byPosition(DIMENSION, source);
            require(FarmWaypointService.readCaneIntent(record).intent().equals(pending.issued()),
                    "restart lost durable intent identity and receipt baseline");
            require(FarmWaypointService.readCaneAttemptLedger(record).ledger()
                            .attemptsAt(sourceSlot) == 3,
                    "restart reset the consumed physical attempt budget");
            WaypointMutationResult settled = FarmWaypointService.settleCaneIntent(
                    access, record, access.mutationGeneration(), pending.issued());
            require(committed(settled)
                            && FarmWaypointService.readCaneIntent(settled.current()).status()
                            == FarmWaypointService.CaneIntentStatus.ABSENT,
                    "paired receipt settlement did not remove exact intent");
            WaypointMutationResult completed = FarmWaypointService.registerOrRefresh(access,
                    FarmWaypointObservation.sugarCane(
                            DIMENSION, source, Direction.NORTH, 18, 18, List.of(), 0),
                    WaypointRecord.ORIGIN_BOT_PLACED);
            require(committed(completed) && !completed.current().stale,
                    "settled cane farm did not complete");
            WaypointMutationResult rollover = FarmWaypointService.beginCaneAttemptLedger(
                    access, completed.current(), access.mutationGeneration(),
                    "00000000-0000-0000-0000-0000000000b2",
                    "00000000-0000-0000-0000-0000000000c1");
            require(committed(rollover) && FarmWaypointService.readCaneAttemptLedger(
                    rollover.current()).ledger().attemptsAt(sourceSlot) == 0,
                    "completed no-pending farm did not start a new operation budget");
            WaypointMutationResult repair = FarmWaypointService.prepareCaneRepair(
                    access, rollover.current(), access.mutationGeneration());
            require(committed(repair) && repair.current().stale
                            && repair.current().id.equals(completed.current().id),
                    "repair did not retain the same protected waypoint identity");
            require(!committed(FarmWaypointService.beginCaneAttemptLedger(
                    access, repair.current(), access.mutationGeneration(),
                    "00000000-0000-0000-0000-0000000000b3",
                    "00000000-0000-0000-0000-0000000000c1")),
                    "stale prior-owner budget was reset by a new operation");
            require(!committed(FarmWaypointService.prepareCaneRepair(
                    access, completed.current(), access.mutationGeneration())),
                    "stale repair accepted a completed-record replay");
            JsonObject badExtras = settled.current().farmData().extras();
            badExtras.addProperty("caneMutationIntent", "corrupt");
            WaypointRecord malformed = settled.current().copy();
            FarmWaypointData data = malformed.farmData();
            malformed.data = FarmWaypointData.sugarCane(data.direction().orElseThrow(),
                    data.supportCount().orElseThrow(), data.openSlots().orElseThrow(),
                    data.crops(), badExtras);
            require(FarmWaypointService.readCaneIntent(malformed).status()
                            == FarmWaypointService.CaneIntentStatus.MALFORMED,
                    "malformed pending intent was treated as absent");
            require(!committed(FarmWaypointService.writeCaneIntent(
                    access, malformed, access.mutationGeneration(), pending)),
                    "malformed pending intent was overwritten");
        } finally {
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static boolean committed(WaypointMutationResult result) {
        return result != null && switch (result.status()) {
            case COMMITTED, COMMITTED_INDEX_DEGRADED, NO_CHANGE, NO_CHANGE_INDEX_DEGRADED -> true;
            default -> false;
        };
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
