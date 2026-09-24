package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore.ProtectionLevel;
import com.player2.playerengine.tasks.farming.RegisteredFarmExclusionSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Production registry/store/permit regressions; no legacy singleton or simulated authority. */
public final class EllieGPSFarmAuthoritySelfTest {
    private static final String OPERATION_ID = UUID.randomUUID().toString();
    private static final UUID BOT_ID = UUID.randomUUID();
    private static final String DIMENSION = "minecraft:overworld";
    private EllieGPSFarmAuthoritySelfTest() {}

    public static void runAll() throws Exception {
        actualRegistryIncludesUnrequestedScopesAndFencesPermits();
        corruptRootStaysUnavailableAcrossRestartAndUnrelatedWrite();
        duplicateFarmIdsAreQuarantinedInBothOrders();
        incompleteCompletedFarmIsRawInvalidButPreparedIsValid();
        persistenceFailureCannotRepublishOldAuthority();
        durableIntentFencesBotOperationAndInputPhase();
        scopeInventoryAndRetentionCapsFailClosed();
        poisonedScopeCannotBeErasedByAnotherPublication();
        retainedProtectionReferencesAlwaysDenyAfterClearAndReplacement();
        supportFootingsSurviveCrossScopeRestartAndQuarantine();
        remainingAuthorityBoundsFailClosed();
        upperHarvestIsTheOnlyNarrowUnsignedException();
    }

    private static void actualRegistryIncludesUnrequestedScopesAndFencesPermits() throws Exception {
        Path root = Files.createTempDirectory("cane-registry-authority-");
        EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(UUID.randomUUID(), "fixture");
        WaypointRecord remote = cane(100);
        writeRecords(Player2NpcPersistencePaths.ellieGpsStorageLocation(root, scope).authoritativeFile(), remote);
        EllieGPSRuntimeState runtime = null;
        try (AutoCloseable ignored = EllieGPSStore.overrideForTest(null)) {
            runtime = new EllieGPSRuntimeState(root);
            require(EllieGPSStore.get() == null, "fixture must exercise actual startup without legacy singleton");
            var registry = runtime.registry();
            EllieGPSAccess global = registry.global();
            var protection = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, runtime);
            require(registry.scopedHandleCount() == 0, "scope handle must remain lazy");
            require(protection.farmProjectionReady(), "actual runtime must be ready without the legacy singleton");
            BlockPos remoteTarget = remote.canonicalBlockPos().below();
            require(protection.protectionLevel(DIMENSION, remoteTarget) == ProtectionLevel.HARD,
                    "unrequested persisted scope must protect its source floor");
            var exclusion = RegisteredFarmExclusionSnapshot.capture(global, DIMENSION);
            require(exclusion.available() && exclusion.contains(remoteTarget), "global lease must exclude other scopes");

            WaypointRecord local = cane(0);
            require(committed(global.upsert(local)), "fixture farm must commit");
            BlockPos target = com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry.baseCells(local.canonicalBlockPos(), Direction.NORTH).get(0);
            var unsigned = new PlayerPlacedBlockStore.FarmMutationPermit(OPERATION_ID, local.id, DIMENSION,
                    local.canonicalBlockPos(), Direction.NORTH, "PLANT_BASE", target, "air", "stone", 1,
                    global.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(global, BOT_ID, unsigned), "ABSENT planting intent cannot grant air-to-stone or any planting");
            var permit = permit(global, local, target);
            require(protection.grantFarmMutationPermit(global, BOT_ID, permit), "exact access must grant own target");
            require(protection.allowsOwnedMutation(permit.operationId(), DIMENSION, target), "fresh permit must work");
            require(protection.isFarmProjectionOnly(global, local.id, DIMENSION,
                    local.canonicalBlockPos(), Direction.NORTH, target), "own projection must be distinguishable for planning");
            protection.add(DIMENSION, target);
            require(!protection.isFarmProjectionOnly(global, local.id, DIMENSION,
                    local.canonicalBlockPos(), Direction.NORTH, target), "planning must retain player placement");
            protection.remove(DIMENSION, target);
            require(protection.acquireHardLease("foreign-lease", DIMENSION, List.of(target), List.of(target)).acquired(),
                    "fixture foreign hard lease");
            require(!protection.allowsOwnedMutation(permit.operationId(), DIMENSION, target), "foreign hard lease blocks existing farm permit");
            require(!protection.isFarmProjectionOnly(global, local.id, DIMENSION, local.canonicalBlockPos(),
                    Direction.NORTH, target), "planning cannot hide independent hard lease");
            protection.releaseHardLease("foreign-lease");

            EllieGPSAccess scoped = registry.getOrLoad(scope);
            require(scoped != null && registry.scopedHandleCount() == 1, "lazy handle must reuse inspected store");
            require(!protection.grantFarmMutationPermit(scoped, BOT_ID, permit), "foreign scope cannot borrow an owner's permit");
            require(committed(scoped.upsert(local.copy())), "fixture overlapping farm in another scope");
            require(!protection.grantFarmMutationPermit(global, BOT_ID, permit(global, local, target)),
                    "foreign scope overlap blocks exact owner");
            require(committed(scoped.delete(local.id)), "remove overlapping fixture");
            permit = permit(global, local, target);
            protection.revokeFarmMutationPermit(permit.operationId());
            require(protection.grantFarmMutationPermit(global, BOT_ID, permit), "current union can grant after explicit conflicting farm delete");
            WaypointRecord expected = global.byId(local.id);
            WaypointRecord replacement = expected.copy();
            replacement.description = "durable prepared mutation intent";
            long generation = global.mutationGeneration();
            require(committed(global.updateCaneExpected(generation, expected, replacement)), "expected CAS must commit");
            require(!committed(global.updateCaneExpected(generation, expected, replacement)), "stale CAS must reject");
            require(!protection.allowsOwnedMutation(permit.operationId(), DIMENSION, target), "CAS must revoke old permit");
            var nextPermit = permit(global, replacement, target);
            protection.revokeFarmMutationPermit(permit.operationId());
            require(protection.grantFarmMutationPermit(global, BOT_ID, nextPermit), "new generation must grant");
            runtime.markScopedMigrationUnavailable();
            require(!protection.allowsOwnedMutation(nextPermit.operationId(), DIMENSION, target), "unavailability revokes");
            runtime.setScopedAvailability(EllieGPSRuntimeState.Availability.READY);
            require(!protection.allowsOwnedMutation(nextPermit.operationId(), DIMENSION, target), "restored readiness cannot revive permit");
            require(!exclusion.available(), "captured exclusions must become unavailable after publication changes");

            protection.revokeFarmMutationPermit(nextPermit.operationId());
            var finalPermit = permit(global, replacement, target);
            require(protection.grantFarmMutationPermit(global, BOT_ID, finalPermit), "fresh replacement permit");
            require(committed(global.delete(local.id)), "delete must commit");
            require(!protection.allowsOwnedMutation(finalPermit.operationId(), DIMENSION, target), "delete revokes");
            require(protection.protectionLevel(DIMENSION, remoteTarget) == ProtectionLevel.HARD, "delete preserves other scope");
            runtime.close();
            require(!protection.farmProjectionReady(), "closed lifecycle denies");
        } finally {
            if (runtime != null) runtime.close();
            deleteTree(root);
        }
    }

    private static void corruptRootStaysUnavailableAcrossRestartAndUnrelatedWrite() throws Exception {
        Path root = Files.createTempDirectory("cane-corrupt-root-");
        Path file = Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
        Files.createDirectories(file.getParent());
        String raw = "{broken";
        Files.writeString(file, raw);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                EllieGPSStore store = testStore(root, EllieGPSStore.productionPersistenceBackend());
                store.load();
                require(store.hasUntrustedFarmQuarantine() && !store.boundedSnapshot(10).available(), "corrupt root denies");
                store.consumeQuarantineNote();
                require(!committed(store.upsert(cane(0))), "unrelated upsert cannot overwrite uncertain root");
                require(raw.equals(Files.readString(file)), "corrupt source bytes must remain exact");
            }
            // Explicit stopped-server source repair is the only recovery in this fixture.
            writeRecords(file, cane(0));
            EllieGPSStore repaired = testStore(root, EllieGPSStore.productionPersistenceBackend());
            repaired.load();
            require(repaired.boundedSnapshot(10).available(), "explicit raw file repair restores availability");
        } finally { deleteTree(root); }
    }

    private static void duplicateFarmIdsAreQuarantinedInBothOrders() throws Exception {
        Path root = Files.createTempDirectory("cane-duplicate-id-");
        Path file = Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
        try {
            WaypointRecord farm = cane(0);
            JsonObject other = farm.toJson().getAsJsonObject();
            other.addProperty("type", "unknown");
            for (boolean farmFirst : List.of(true, false)) {
                JsonArray entries = new JsonArray();
                entries.add(farmFirst ? farm.toJson() : other.deepCopy());
                entries.add(farmFirst ? other.deepCopy() : farm.toJson());
                JsonObject document = document(entries);
                Files.createDirectories(file.getParent());
                Files.writeString(file, document.toString());
                var decoded = new EllieGPSMigrationDocumentCodec().decodeUtf8(document.toString());
                EllieGPSStore migrated = EllieGPSStore.fromMigrationDocument(root, decoded);
                require(migrated.hasUntrustedFarmQuarantine(), "migration must retain either-order conflict");
                EllieGPSStore store = testStore(root, EllieGPSStore.productionPersistenceBackend());
                store.load();
                require(store.all().isEmpty() && store.hasUntrustedFarmQuarantine(), "neither conflicting record is usable");
                require(committed(store.upsert(cane(50))), "unrelated save must preserve raw conflicts");
                EllieGPSStore reloaded = testStore(root, EllieGPSStore.productionPersistenceBackend());
                reloaded.load();
                require(reloaded.hasUntrustedFarmQuarantine(), "restart cannot erase duplicate-farm evidence");
                JsonArray retained = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonArray("waypoints");
                require(retained.size() == 3, "both raw conflicting entries must survive save");
            }
        } finally { deleteTree(root); }
    }

    private static void incompleteCompletedFarmIsRawInvalidButPreparedIsValid() {
        JsonObject raw = cane(0).toJson().getAsJsonObject();
        raw.getAsJsonObject("data").addProperty("supportCount", 17);
        raw.getAsJsonObject("data").addProperty("openSlots", 17);
        raw.addProperty("stale", false);
        WaypointRecord invalid = WaypointRecord.fromJson(raw);
        require(invalid != null && invalid.hasInvalidFarmData() && invalid.farmData() == null,
                "non-stale incomplete support capacity must be raw-invalid");
        require(invalid.copy().hasInvalidFarmData(), "raw-invalid completion must survive copy");
        raw.addProperty("stale", true);
        require(WaypointRecord.fromJson(raw).farmData() != null, "prepared partial supports remain usable");
        raw.addProperty("stale", false);
        raw.getAsJsonObject("data").addProperty("supportCount", 18);
        require(WaypointRecord.fromJson(raw).hasInvalidFarmData(), "completed living plus open must equal 18");
    }

    private static void persistenceFailureCannotRepublishOldAuthority() throws Exception {
        for (boolean afterWrite : List.of(false, true)) {
            Path root = Files.createTempDirectory("cane-commit-failure-");
            try {
                writeRecords(Player2NpcPersistencePaths.ellieGpsWaypointsFile(root), cane(0));
                boolean[] failed = {false};
                WaypointPersistenceBackend backend = (file, json) -> {
                    if (afterWrite) EllieGPSStore.productionPersistenceBackend().persist(file, json);
                    failed[0] = true;
                    throw new IOException("injected persistence boundary");
                };
                EllieGPSStore store = testStore(root, backend);
                store.load();
                EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root, store);
                try {
                    var authority = runtime.registry().farmAuthority();
                    require(authority.ready(), "fixture initial publication");
                    WaypointRecord replacement = cane(0);
                    replacement.description = "changed";
                    require(!committed(runtime.registry().global().upsert(replacement)) && failed[0], "injected commit must fail");
                    require(!authority.ready() && !runtime.registry().farmAuthority().ready(), "failure cannot publish stale authority");
                    require(!store.boundedSnapshot(10).available(), "uncertain durable state must deny reads for authority");
                } finally { runtime.close(); }
            } finally { deleteTree(root); }
        }
    }

    private static void poisonedScopeCannotBeErasedByAnotherPublication() throws Exception {
        Path root = Files.createTempDirectory("cane-poisoned-scope-");
        EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(UUID.randomUUID(), "poisoned");
        Path scopedFile = Player2NpcPersistencePaths.ellieGpsStorageLocation(root, scope).authoritativeFile();
        Files.createDirectories(scopedFile.getParent());
        Files.writeString(scopedFile, "{broken");
        try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
            require(!runtime.registry().farmAuthority().ready(), "unrequested corrupt scope denies union");
            require(committed(runtime.registry().global().upsert(cane(0))), "unrelated scope may persist safely");
            require(!runtime.registry().farmAuthority().ready(), "another scope publication must never erase poison");
            runtime.registry().getOrLoad(scope);
            require(!RegisteredFarmExclusionSnapshot.capture(runtime.registry().global(), DIMENSION).available(),
                    "scoped corruption reaches all-scope exclusion");
            require("{broken".equals(Files.readString(scopedFile)), "corrupt scope bytes stay retained");
        } finally { deleteTree(root); }
    }

    private static void durableIntentFencesBotOperationAndInputPhase() throws Exception {
        Path root = Files.createTempDirectory("cane-intent-authority-");
        try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
            EllieGPSAccess access = runtime.registry().global();
            WaypointRecord farm = cane(0);
            require(committed(access.upsert(farm)), "intent fixture farm");
            String operation = UUID.randomUUID().toString();
            require(committed(FarmWaypointService.beginCaneAttemptLedger(access, access.byId(farm.id),
                    access.mutationGeneration(), operation, BOT_ID.toString())), "intent fixture attempt ledger");
            String before = "air", after = "source-water";
            var intent = new FarmWaypointService.CaneMutationIntent(operation, BOT_ID.toString(), 1,
                    "PLACE_SOURCE", farm.canonicalBlockPos(),
                    com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter.digest(before),
                    com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter.digest(after), 1, false);
            require(committed(FarmWaypointService.writeCaneIntent(access, access.byId(farm.id),
                    access.mutationGeneration(), intent)), "PREPARED intent durable before input");
            var protection = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, runtime);
            var unissued = new PlayerPlacedBlockStore.FarmMutationPermit(operation, farm.id, DIMENSION,
                    farm.canonicalBlockPos(), Direction.NORTH, "PLACE_SOURCE", farm.canonicalBlockPos(),
                    before, after, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(access, BOT_ID, unissued), "PREPARED cannot issue input");
            require(committed(FarmWaypointService.writeCaneIntent(access, access.byId(farm.id),
                    access.mutationGeneration(), intent.issued())), "issued intent durable");
            var issued = new PlayerPlacedBlockStore.FarmMutationPermit(operation, farm.id, DIMENSION,
                    farm.canonicalBlockPos(), Direction.NORTH, "PLACE_SOURCE", farm.canonicalBlockPos(),
                    before, after, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(access, UUID.randomUUID(), issued), "old bot cannot borrow intent");
            var foreign = new PlayerPlacedBlockStore.FarmMutationPermit(UUID.randomUUID().toString(), farm.id, DIMENSION,
                    farm.canonicalBlockPos(), Direction.NORTH, "PLACE_SOURCE", farm.canonicalBlockPos(),
                    before, after, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(access, BOT_ID, foreign), "other operation cannot borrow intent");
            var wrongFingerprint = new PlayerPlacedBlockStore.FarmMutationPermit(operation, farm.id, DIMENSION,
                    farm.canonicalBlockPos(), Direction.NORTH, "PLACE_SOURCE", farm.canonicalBlockPos(),
                    before, "stone", 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(access, BOT_ID, wrongFingerprint), "issued intent rejects wrong after fingerprint");
            require(protection.grantFarmMutationPermit(access, BOT_ID, issued), "exact issued durable intent grants");
            require(committed(FarmWaypointService.settleCaneIntent(access, access.byId(farm.id),
                    access.mutationGeneration(), intent.issued())), "paired settlement removes exact intent");
            require(!protection.allowsOwnedMutation(operation, DIMENSION, farm.canonicalBlockPos()), "settlement revokes input permit");

            WaypointRecord malformed = access.byId(farm.id);
            JsonObject extras = malformed.farmData().extras();
            extras.add("caneMutationIntent", new JsonObject());
            malformed.data = FarmWaypointData.sugarCane(Direction.NORTH, 18, 18, List.of(), extras);
            require(committed(access.upsert(malformed)), "malformed persisted intent fixture");
            var rejected = new PlayerPlacedBlockStore.FarmMutationPermit(operation, farm.id, DIMENSION,
                    farm.canonicalBlockPos(), Direction.NORTH, "PLACE_SOURCE", farm.canonicalBlockPos(),
                    before, after, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(access, BOT_ID, rejected), "malformed pending is never absent");
        } finally { deleteTree(root); }
    }

    private static void scopeInventoryAndRetentionCapsFailClosed() throws Exception {
        Path root = Files.createTempDirectory("cane-inventory-bound-");
        try {
            UUID owner = UUID.randomUUID();
            for (int i = 0; i < EllieGPSStoreRegistry.MAX_FARM_AUTHORITY_SCOPES; i++) {
                Path file = Player2NpcPersistencePaths.ellieGpsStorageLocation(root,
                        EllieGPSStorageScope.scoped(owner, "fixture" + i)).authoritativeFile();
                writeRecords(file);
            }
            try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
                require(!runtime.registry().farmAuthority().ready(), "global plus scoped inventory over cap must deny");
            }
        } finally { deleteTree(root); }
        root = Files.createTempDirectory("cane-raw-bound-");
        try {
            JsonObject raw = cane(0).toJson().getAsJsonObject();
            raw.remove("id");
            JsonArray entries = new JsonArray();
            for (int i = 0; i <= EllieGPSStore.MAX_UNTRUSTED_FARM_ENTRIES; i++) entries.add(raw.deepCopy());
            Path file = Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
            Files.createDirectories(file.getParent());
            String source = document(entries).toString();
            Files.writeString(file, source);
            EllieGPSStore store = testStore(root, EllieGPSStore.productionPersistenceBackend());
            store.load();
            require(!store.boundedSnapshot(10).available() && !committed(store.upsert(cane(20))), "quarantine overflow denies writes");
            require(source.equals(Files.readString(file)), "overflow must preserve source bytes");
        } finally { deleteTree(root); }
    }

    private static void upperHarvestIsTheOnlyNarrowUnsignedException() throws Exception {
        Path root = Files.createTempDirectory("cane-upper-harvest-authority-");
        try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
            EllieGPSAccess access = runtime.registry().global();
            WaypointRecord farm = cane(0);
            farm.stale = false;
            require(committed(access.upsert(farm)), "completed harvest fixture");
            BlockPos base = com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry
                    .baseCells(farm.canonicalBlockPos(), Direction.NORTH).get(0);
            String caneFingerprint = com.player2.playerengine.tasks.farming.FarmSiteWorldView.caneActionFingerprint(
                    net.minecraft.world.level.block.Blocks.SUGAR_CANE.defaultBlockState());
            String airFingerprint = com.player2.playerengine.tasks.farming.FarmSiteWorldView.stateFingerprint(
                    net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
            var protection = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, runtime);
            var forged = new PlayerPlacedBlockStore.FarmMutationPermit(OPERATION_ID, farm.id, DIMENSION,
                    farm.canonicalBlockPos(), Direction.NORTH, "HARVEST_UPPER", base.above(),
                    caneFingerprint, "stone", 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
            require(!protection.grantFarmMutationPermit(access, BOT_ID, forged), "upper exception cannot substitute blocks");
            for (BlockPos forbiddenTarget : List.of(base, farm.canonicalBlockPos(), base.below(), base.below(2))) {
                var forbidden = new PlayerPlacedBlockStore.FarmMutationPermit(OPERATION_ID, farm.id, DIMENSION,
                        farm.canonicalBlockPos(), Direction.NORTH, "HARVEST_UPPER", forbiddenTarget,
                        caneFingerprint, airFingerprint, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
                require(!protection.grantFarmMutationPermit(access, BOT_ID, forbidden),
                        "harvest exception cannot break retained base, water, support or footing");
            }
            for (var state : List.of(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                    net.minecraft.world.level.block.Blocks.WATER.defaultBlockState(),
                    net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState())) {
                var nonCane = new PlayerPlacedBlockStore.FarmMutationPermit(OPERATION_ID, farm.id, DIMENSION,
                        farm.canonicalBlockPos(), Direction.NORTH, "HARVEST_UPPER", base.above(),
                        com.player2.playerengine.tasks.farming.FarmSiteWorldView.caneActionFingerprint(state),
                        airFingerprint, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
                require(!protection.grantFarmMutationPermit(access, BOT_ID, nonCane),
                        "canonical helper must not authorize a non-cane block family");
            }
            var caneStates = net.minecraft.world.level.block.Blocks.SUGAR_CANE.getStateDefinition().getPossibleStates();
            require(caneStates.size() > 1, "AGE-drift fixture must contain distinct production block states");
            for (var state : caneStates) {
                String atGrant = com.player2.playerengine.tasks.farming.FarmSiteWorldView.caneActionFingerprint(state);
                var upper = new PlayerPlacedBlockStore.FarmMutationPermit(OPERATION_ID, farm.id, DIMENSION,
                        farm.canonicalBlockPos(), Direction.NORTH, "HARVEST_UPPER", base.above(),
                        atGrant, airFingerprint, 1, access.mutationGeneration(), System.currentTimeMillis() + 60_000);
                require(protection.grantFarmMutationPermit(access, BOT_ID, upper),
                        "actual harvest caller fingerprint must grant at every cane AGE");
                for (var changedAge : caneStates) {
                    String atInput = com.player2.playerengine.tasks.farming.FarmSiteWorldView.caneActionFingerprint(changedAge);
                    require(protection.allowsFarmMutation(OPERATION_ID, DIMENSION, base.above(), atInput, 1, "HARVEST_UPPER"),
                            "natural AGE drift between grant and child input must preserve exact canonical receipt");
                }
                require(!protection.allowsFarmMutation(OPERATION_ID, DIMENSION, base.above(), airFingerprint, 1, "HARVEST_UPPER"),
                        "replacement by air must still invalidate the child receipt");
                require(!protection.allowsFarmMutation(OPERATION_ID, DIMENSION, base.above(), atGrant, 2, "HARVEST_UPPER"),
                        "AGE normalization must not relax receipt sequence");
                require(protection.revokeFarmMutationPermit(OPERATION_ID), "release exact upper fixture permit");
            }
        } finally { deleteTree(root); }
    }

    private static void retainedProtectionReferencesAlwaysDenyAfterClearAndReplacement() throws Exception {
        Path root = Files.createTempDirectory("cane-closed-protection-");
        try (EllieGPSRuntimeState first = new EllieGPSRuntimeState(root)) {
            var old = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, first);
            try (AutoCloseable original = PlayerPlacedBlockStore.overrideForFarmAuthoritySelfTest(old)) {
                BlockPos outside = new BlockPos(500, 70, 500);
                require(PlayerPlacedBlockStore.get() == old && old.farmProjectionReady()
                        && !old.isHardProtected(DIMENSION, outside), "bound singleton starts ready");
                old.clear();
                require(PlayerPlacedBlockStore.get() == null && !old.farmProjectionReady()
                        && old.isHardProtected(DIMENSION, outside), "cleared singleton reference remains hard-denied");
                old.acquireHardLease("after-close", DIMENSION, List.of(outside), List.of(outside));
                require(!old.allowsOwnedMutation("after-close", DIMENSION, outside), "post-close lease cannot bypass authority");
                first.close();
                try (EllieGPSRuntimeState replacement = new EllieGPSRuntimeState(root)) {
                    var current = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, replacement);
                    try (AutoCloseable installed = PlayerPlacedBlockStore.overrideForFarmAuthoritySelfTest(current)) {
                        require(current.farmProjectionReady() && !current.isHardProtected(DIMENSION, outside), "replacement has its own ready authority");
                        old.clear();
                        require(PlayerPlacedBlockStore.get() == current && old.isHardProtected(DIMENSION, outside)
                                && current.farmProjectionReady(), "old clear cannot detach the newer singleton or revive old authority");
                    }
                }
            }
        } finally { deleteTree(root); }
    }

    private static void supportFootingsSurviveCrossScopeRestartAndQuarantine() throws Exception {
        Path root = Files.createTempDirectory("cane-footing-restart-");
        try {
            var scope = EllieGPSStorageScope.scoped(UUID.randomUUID(), "footings");
            Path file = Player2NpcPersistencePaths.ellieGpsStorageLocation(root, scope).authoritativeFile();
            WaypointRecord farm = cane(100);
            writeRecords(file, farm);
            for (int restart = 0; restart < 2; restart++) {
                try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
                    var protection = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, runtime);
                    require(runtime.registry().scopedHandleCount() == 0, "footings protect before scope route requested");
                    for (BlockPos support : com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry.supportCells(
                            farm.canonicalBlockPos(), Direction.NORTH)) {
                        require(protection.isHardProtected(DIMENSION, support.below()),
                                "all side and both end-cap footings survive cross-scope restart");
                    }
                }
            }
            JsonObject invalid = farm.toJson().getAsJsonObject();
            invalid.getAsJsonObject("data").addProperty("direction", "SIDEWAYS");
            JsonArray entries = new JsonArray();
            entries.add(invalid);
            Files.writeString(file, document(entries).toString());
            try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
                var protection = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(root, runtime);
                require(protection.farmProjectionReady(), "bounded known-v3 quarantine remains protectable");
                for (Direction direction : List.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST)) {
                    for (BlockPos support : com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry.supportCells(
                            farm.canonicalBlockPos(), direction)) {
                        require(protection.isHardProtected(DIMENSION, support.below()), "raw-invalid rotation union includes every footing");
                    }
                }
            }
        } finally { deleteTree(root); }
    }

    private static void remainingAuthorityBoundsFailClosed() throws Exception {
        Path root = Files.createTempDirectory("cane-directory-entry-cap-");
        try {
            Path owners = Player2NpcPersistencePaths.ownersRoot(root);
            Files.createDirectories(owners);
            for (int i = 0; i <= EllieGPSStoreRegistry.MAX_SCOPE_DIRECTORY_ENTRIES; i++) {
                Files.createFile(owners.resolve("entry" + i));
            }
            try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
                require(!runtime.registry().farmAuthority().ready(), "directory enumeration exceeding production cap must deny");
            }
        } finally { deleteTree(root); }

        root = Files.createTempDirectory("cane-aggregate-byte-cap-");
        try {
            int bytesPerSource = (int) (EllieGPSStoreRegistry.MAX_AUTHORITY_SOURCE_BYTES / 5 + 1);
            require(bytesPerSource < EllieGPSStore.MAX_SOURCE_JSON_BYTES, "aggregate fixture must fit each source's cap");
            UUID owner = UUID.randomUUID();
            for (int i = 0; i < 5; i++) {
                Path file = Player2NpcPersistencePaths.ellieGpsStorageLocation(root,
                        EllieGPSStorageScope.scoped(owner, "bytes" + i)).authoritativeFile();
                writePaddedEmptySource(file, bytesPerSource);
            }
            try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
                require(!runtime.registry().farmAuthority().ready(), "individually valid sources over aggregate byte cap must deny");
            }
        } finally { deleteTree(root); }

        root = Files.createTempDirectory("cane-aggregate-record-cap-");
        try {
            int firstCount = WaypointSearchService.MAX_AUTHORITATIVE_RECORDS / 2;
            int secondCount = WaypointSearchService.MAX_AUTHORITATIVE_RECORDS - firstCount + 1;
            writeNonFarmRecords(Player2NpcPersistencePaths.ellieGpsWaypointsFile(root), 0, firstCount);
            var scope = EllieGPSStorageScope.scoped(UUID.randomUUID(), "records");
            writeNonFarmRecords(Player2NpcPersistencePaths.ellieGpsStorageLocation(root, scope).authoritativeFile(),
                    firstCount, secondCount);
            try (EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root)) {
                require(!runtime.registry().farmAuthority().ready(), "individually bounded stores over aggregate record cap must deny");
            }
        } finally { deleteTree(root); }

        root = Files.createTempDirectory("cane-raw-character-cap-");
        try {
            JsonObject untrusted = cane(0).toJson().getAsJsonObject();
            untrusted.remove("id");
            untrusted.addProperty("rawEvidence", "x".repeat(EllieGPSStore.MAX_UNTRUSTED_FARM_CHARS + 1));
            JsonArray entries = new JsonArray();
            entries.add(untrusted);
            Path file = Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
            Files.createDirectories(file.getParent());
            String raw = document(entries).toString();
            require(raw.length() < EllieGPSStore.MAX_SOURCE_JSON_BYTES, "raw-char fixture must fit source byte cap");
            Files.writeString(file, raw);
            EllieGPSStore store = testStore(root, EllieGPSStore.productionPersistenceBackend());
            store.load();
            require(!store.boundedSnapshot(10).available() && !committed(store.upsert(cane(50))),
                    "raw character cap must deny publication and mutation");
            require(raw.equals(Files.readString(file)), "raw character overflow preserves exact stopped-server repair source");
        } finally { deleteTree(root); }
    }

    private static void writePaddedEmptySource(Path file, int bytes) throws IOException {
        Files.createDirectories(file.getParent());
        String content = document(new JsonArray()).toString();
        String padding = " ".repeat(8192);
        try (var writer = Files.newBufferedWriter(file)) {
            writer.write(content);
            int remaining = bytes - content.length();
            while (remaining > 0) {
                int count = Math.min(padding.length(), remaining);
                writer.write(padding, 0, count);
                remaining -= count;
            }
        }
    }

    private static void writeNonFarmRecords(Path file, int start, int count) throws IOException {
        JsonArray entries = new JsonArray();
        for (int i = 0; i < count; i++) {
            WaypointRecord record = cane(start + i);
            record.type = "fixture";
            record.data = new JsonObject();
            entries.add(record.toJson());
        }
        Files.createDirectories(file.getParent());
        Files.writeString(file, document(entries).toString());
    }

    private static PlayerPlacedBlockStore.FarmMutationPermit permit(EllieGPSAccess access, WaypointRecord record, BlockPos target) {
        String before = com.player2.playerengine.tasks.farming.FarmSiteWorldView.stateFingerprint(
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        String after = com.player2.playerengine.tasks.farming.FarmSiteWorldView.stateFingerprint(
                net.minecraft.world.level.block.Blocks.SUGAR_CANE.defaultBlockState());
        var existing = FarmWaypointService.readCaneIntent(access.byId(record.id));
        if (existing.status() == FarmWaypointService.CaneIntentStatus.ABSENT) {
            require(committed(FarmWaypointService.beginCaneAttemptLedger(access, access.byId(record.id),
                    access.mutationGeneration(), OPERATION_ID, BOT_ID.toString())), "plant fixture attempt ledger");
            var intent = new FarmWaypointService.CaneMutationIntent(OPERATION_ID, BOT_ID.toString(), 1,
                    "PLANT_BASE", target,
                    com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter.digest(before),
                    com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter.digest(after), 1, false);
            require(committed(FarmWaypointService.writeCaneIntent(access, access.byId(record.id),
                    access.mutationGeneration(), intent)), "plant PREPARED intent fixture");
            require(committed(FarmWaypointService.writeCaneIntent(access, access.byId(record.id),
                    access.mutationGeneration(), intent.issued())), "plant INPUT_ISSUED intent fixture");
        }
        return new PlayerPlacedBlockStore.FarmMutationPermit(OPERATION_ID, record.id, DIMENSION,
                record.canonicalBlockPos(), Direction.NORTH, "PLANT_BASE", target, before, after, 1,
                access.mutationGeneration(), System.currentTimeMillis() + 60_000);
    }

    private static WaypointRecord cane(int x) {
        WaypointRecord record = new WaypointRecord();
        record.type = WaypointTypes.FARM;
        record.dimension = DIMENSION;
        record.pos = new int[]{x, 64, 0};
        record.id = WaypointRecord.idFor(DIMENSION, new BlockPos(x, 64, 0));
        record.description = "fixture";
        record.keywords = List.of();
        record.origin = WaypointRecord.ORIGIN_EXPLICIT_CREATE;
        record.stale = true;
        record.data = FarmWaypointData.sugarCane(Direction.NORTH, 18, 18, List.of(), new JsonObject());
        return record;
    }

    private static EllieGPSStore testStore(Path root, WaypointPersistenceBackend persistence) {
        WaypointIndexBackend index = new WaypointIndexBackend() {
            public boolean isHealthyFor(String token) { return true; }
            public WaypointIndexUpdateStatus synchronize(EllieGPSStore store) { return WaypointIndexUpdateStatus.INDEX_COMMITTED; }
            public List<com.player2.playerengine.retrieval.RetrievalHit> query(String query, int limit) { return List.of(); }
        };
        return new EllieGPSStore(root, persistence, index);
    }

    private static JsonObject document(JsonArray entries) {
        JsonObject document = new JsonObject();
        document.addProperty("schemaVersion", 1);
        document.add("waypoints", entries);
        return document;
    }

    private static void writeRecords(Path file, WaypointRecord... records) throws IOException {
        JsonArray entries = new JsonArray();
        for (WaypointRecord record : records) entries.add(record.toJson());
        Files.createDirectories(file.getParent());
        Files.writeString(file, document(entries).toString());
    }

    private static void deleteTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static boolean committed(WaypointMutationResult result) {
        return result.status() == WaypointMutationStatus.COMMITTED
                || result.status() == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
