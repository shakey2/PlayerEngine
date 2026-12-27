package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.player2api.Player2NpcPersistencePaths;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot;
import net.minecraft.core.BlockPos;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * One route-handle registry for one server/world lifecycle.
 *
 * <p>Persisted authoritative stores are inspected eagerly for all-scope farm protection. Scoped
 * route handles and derived index initialization remain lazy; each handle reuses the already
 * inspected store for its immutable owner/character scope.</p>
 */
public final class EllieGPSStoreRegistry {
    private final Path worldRoot;
    private final EllieGPSRuntimeState runtime;
    private final Function<EllieGPSStorageLocation, WaypointIndexBackend> indexBackendFactory;
    private final Map<EllieGPSStorageScope, EllieGPSAccess> scopedHandles =
            new ConcurrentHashMap<>();
    private final EllieGPSAccess globalHandle;
    public static final int MAX_FARM_AUTHORITY_SCOPES = 1024;
    public static final int MAX_SCOPE_DIRECTORY_ENTRIES = 16_384;
    public static final long MAX_AUTHORITY_SOURCE_BYTES = 64L * 1024 * 1024;
    private final Map<EllieGPSStorageScope, EllieGPSStore> authoritativeStores = new LinkedHashMap<>();
    private boolean inventoryComplete;
    private volatile FarmAuthority farmAuthority;

    public EllieGPSStoreRegistry(Path worldRoot, EllieGPSRuntimeState runtime) {
        this(worldRoot, runtime, null, ignored -> EllieGPSWaypointIndex.productionBackend());
    }

    /**
     * Integration/migration constructor for a global store built from retained validated content.
     * A null store uses the normal compatibility loader.
     */
    EllieGPSStoreRegistry(
            Path worldRoot,
            EllieGPSRuntimeState runtime,
            EllieGPSStore retainedGlobalStore) {
        this(worldRoot, runtime, retainedGlobalStore,
                ignored -> EllieGPSWaypointIndex.productionBackend());
    }

    /** Injectable index factory for deterministic isolation/self-test fixtures. */
    public EllieGPSStoreRegistry(
            Path worldRoot,
            EllieGPSRuntimeState runtime,
            Function<EllieGPSStorageLocation, WaypointIndexBackend> indexBackendFactory) {
        this(worldRoot, runtime, null, indexBackendFactory);
    }

    EllieGPSStoreRegistry(
            Path worldRoot,
            EllieGPSRuntimeState runtime,
            EllieGPSStore retainedGlobalStore,
            Function<EllieGPSStorageLocation, WaypointIndexBackend> indexBackendFactory) {
        this.worldRoot = Objects.requireNonNull(worldRoot, "worldRoot").toAbsolutePath().normalize();
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.indexBackendFactory = Objects.requireNonNull(indexBackendFactory, "indexBackendFactory");
        EllieGPSStorageScope scope = EllieGPSStorageScope.global();
        EllieGPSStorageLocation location =
                Player2NpcPersistencePaths.ellieGpsStorageLocation(this.worldRoot, scope);
        EllieGPSStore store = retainedGlobalStore == null
                ? new EllieGPSStore(
                        location,
                        EllieGPSStore.productionPersistenceBackend(),
                        Objects.requireNonNull(indexBackendFactory.apply(location), "globalIndexBackend"))
                : retainedGlobalStore;
        if (retainedGlobalStore == null) {
            // Do not even read a source behind an untrusted link. Its unpublished store denies.
            try {
                requireSafePath(location.authoritativeFile());
                store.load();
            } catch (IOException unsafe) {
                inventoryComplete = false;
            }
        }
        this.globalHandle = new EllieGPSAccess(scope, location, store, runtime);
        authoritativeStores.put(scope, store);
        store.onFarmPublication(this::refreshFarmAuthority);
        inventoryFarmScopes();
        refreshFarmAuthority();
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public EllieGPSAccess global() {
        return globalHandle;
    }

    /** Alias for lifecycle/integration callers. */
    public EllieGPSAccess globalHandle() {
        return globalHandle;
    }

    /** Returns a cached scoped handle, loading its authoritative file lazily on first request. */
    public synchronized EllieGPSAccess getOrLoad(EllieGPSStorageScope scope) {
        Objects.requireNonNull(scope, "scope");
        if (scope.isGlobal()) {
            return globalHandle;
        }
        if (runtime.isClosed()) {
            return null;
        }
        return scopedHandles.computeIfAbsent(scope, this::loadScopedHandle);
    }

    public EllieGPSAccess getOrCreate(EllieGPSStorageScope scope) {
        return getOrLoad(scope);
    }

    public EllieGPSAccess peek(EllieGPSStorageScope scope) {
        if (scope == null) return null;
        return scope.isGlobal() ? globalHandle : scopedHandles.get(scope);
    }

    public Optional<EllieGPSAccess> find(EllieGPSStorageScope scope) {
        return Optional.ofNullable(peek(scope));
    }

    public int scopedHandleCount() {
        return scopedHandles.size();
    }

    /** Clears all route memory after the runtime has invalidated captured generations. */
    void clearAll() {
        for (EllieGPSAccess access : scopedHandles.values()) {
            access.clearForLifecycle();
        }
        scopedHandles.clear();
        globalHandle.clearForLifecycle();
    }

    private EllieGPSAccess loadScopedHandle(EllieGPSStorageScope scope) {
        EllieGPSStorageLocation location =
                Player2NpcPersistencePaths.ellieGpsStorageLocation(worldRoot, scope);
        EllieGPSStore store = authoritativeStores.get(scope);
        if (store == null) {
            if (!inventoryComplete || authoritativeStores.size() >= MAX_FARM_AUTHORITY_SCOPES) {
                inventoryComplete = false;
                refreshFarmAuthority();
                return null;
            }
            try { requireSafePath(location.authoritativeFile()); }
            catch (IOException unsafe) {
                inventoryComplete = false;
                refreshFarmAuthority();
                return null;
            }
            store = createStore(location);
            authoritativeStores.put(scope, store);
            store.onFarmPublication(this::refreshFarmAuthority);
            refreshFarmAuthority();
        }
        return new EllieGPSAccess(scope, location, store, runtime);
    }

    private EllieGPSStore createStore(EllieGPSStorageLocation location) {
        EllieGPSStore store = new EllieGPSStore(location,
                EllieGPSStore.productionPersistenceBackend(),
                Objects.requireNonNull(indexBackendFactory.apply(location), "scopedIndexBackend"));
        store.load();
        return store;
    }

    /** Inspect only canonical owner/character directories; never follow symbolic links. */
    private void inventoryFarmScopes() {
        Path owners = Player2NpcPersistencePaths.ownersRoot(worldRoot);
        int inspected = 0;
        long sourceBytes = 0;
        long retainedRecords = authoritativeStores.get(EllieGPSStorageScope.global()).authorityRecordCount();
        try {
            if (retainedRecords > WaypointSearchService.MAX_AUTHORITATIVE_RECORDS) throw new IOException("record cap");
            requireSafePath(globalHandle.location().authoritativeFile());
            requireSafePath(owners);
            Path globalFile = globalHandle.location().authoritativeFile();
            if (Files.exists(globalFile)) sourceBytes = Files.size(globalFile);
            if (sourceBytes > MAX_AUTHORITY_SOURCE_BYTES) throw new IOException("authority byte cap");
            if (Files.notExists(owners)) { inventoryComplete = true; return; }
            try (var ownerDirs = Files.newDirectoryStream(owners)) {
                for (Path owner : ownerDirs) {
                    if (++inspected > MAX_SCOPE_DIRECTORY_ENTRIES) throw new IOException("scope inventory cap");
                    requireSafePath(owner);
                    if (!Files.isDirectory(owner, LinkOption.NOFOLLOW_LINKS)) continue;
                    UUID ownerId = UUID.fromString(owner.getFileName().toString());
                    if (!ownerId.toString().equals(owner.getFileName().toString())) throw new IOException("noncanonical owner");
                    try (var characters = Files.newDirectoryStream(owner)) {
                        for (Path character : characters) {
                            if (++inspected > MAX_SCOPE_DIRECTORY_ENTRIES) throw new IOException("scope inventory cap");
                            requireSafePath(character);
                            if (!Files.isDirectory(character, LinkOption.NOFOLLOW_LINKS)) continue;
                            EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(ownerId, character.getFileName().toString());
                            EllieGPSStorageLocation location = Player2NpcPersistencePaths.ellieGpsStorageLocation(worldRoot, scope);
                            requireSafePath(location.authoritativeFile());
                            if (Files.notExists(location.authoritativeFile())) continue;
                            if (authoritativeStores.size() >= MAX_FARM_AUTHORITY_SCOPES) throw new IOException("scope cap");
                            sourceBytes += Files.size(location.authoritativeFile());
                            if (sourceBytes > MAX_AUTHORITY_SOURCE_BYTES) throw new IOException("authority byte cap");
                            EllieGPSStore store = createStore(location);
                            authoritativeStores.put(scope, store);
                            store.onFarmPublication(this::refreshFarmAuthority);
                            retainedRecords += store.authorityRecordCount();
                            if (retainedRecords > WaypointSearchService.MAX_AUTHORITATIVE_RECORDS) throw new IOException("record cap");
                        }
                    }
                }
            }
            inventoryComplete = true;
        } catch (IOException | RuntimeException unavailable) {
            inventoryComplete = false;
        }
    }

    private void requireSafePath(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(worldRoot)) throw new IOException("scope outside world");
        for (Path cursor = normalized; cursor != null && cursor.startsWith(worldRoot); cursor = cursor.getParent()) {
            if (Files.isSymbolicLink(cursor)) throw new IOException("linked scope");
            if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)
                    && !Files.notExists(cursor, LinkOption.NOFOLLOW_LINKS)) throw new IOException("uninspectable scope");
        }
    }

    /** Read immutable store publications only: never take another store's mutation lock. */
    synchronized void refreshFarmAuthority() {
        ArrayList<StorePublication> entries = new ArrayList<>();
        authoritativeStores.forEach((scope, store) -> entries.add(new StorePublication(scope, store, store.farmProjection())));
        long count = 0;
        for (StorePublication entry : entries) count += entry.store().authorityRecordCount();
        farmAuthority = new FarmAuthority(runtime,
                inventoryComplete && count <= WaypointSearchService.MAX_AUTHORITATIVE_RECORDS, List.copyOf(entries));
    }

    public FarmAuthority farmAuthority() { return farmAuthority; }

    private record StorePublication(EllieGPSStorageScope scope, EllieGPSStore store,
                                    RegisteredFarmProtectionSnapshot projection) {}

    /** Object identity fences permits across every commit, availability change and lifecycle. */
    public static final class FarmAuthority {
        private final EllieGPSRuntimeState runtime;
        private final long lifecycle;
        private final boolean inspected;
        private final List<StorePublication> entries;

        private FarmAuthority(EllieGPSRuntimeState runtime, boolean inspected, List<StorePublication> entries) {
            this.runtime = runtime;
            this.lifecycle = runtime.lifecycleGeneration();
            this.inspected = inspected;
            this.entries = entries;
        }

        public boolean ready() {
            if (!inspected || runtime.registry() == null || runtime.registry().farmAuthority() != this
                    || !runtime.isUsable(lifecycle)
                    || runtime.globalAvailability() != EllieGPSRuntimeState.Availability.READY
                    || runtime.scopedAvailability() != EllieGPSRuntimeState.Availability.READY) return false;
            for (StorePublication entry : entries) {
                if (entry.store().farmProjection() != entry.projection()
                        || !entry.projection().availableAt(entry.store().mutationGeneration())) return false;
            }
            return runtime.registry().farmAuthority() == this && runtime.isUsable(lifecycle)
                    && runtime.globalAvailability() == EllieGPSRuntimeState.Availability.READY
                    && runtime.scopedAvailability() == EllieGPSRuntimeState.Availability.READY;
        }

        public boolean contains(String dimension, BlockPos position) {
            for (StorePublication entry : entries) if (entry.projection().contains(dimension, position)) return true;
            return false;
        }

        public boolean matches(EllieGPSAccess access) {
            if (access == null || !access.isUsable() || access.runtimeOwner() != runtime) return false;
            for (StorePublication entry : entries) {
                if (entry.scope().equals(access.scope()) && entry.store() == access.authoritativeStore()) return true;
            }
            return false;
        }

        public boolean allowsMutation(EllieGPSAccess access, String waypointId, String dimension, BlockPos target) {
            if (!ready() || !matches(access)) return false;
            boolean owned = false;
            for (StorePublication entry : entries) {
                if (entry.store() == access.authoritativeStore()) {
                    owned = entry.projection().ownsExclusively(waypointId, dimension, target);
                } else if (entry.projection().contains(dimension, target)) return false;
            }
            return owned;
        }

        public EllieGPSStore.BoundedSnapshot boundedRecords() {
            if (!ready()) return new EllieGPSStore.BoundedSnapshot(false, false, List.of());
            ArrayList<WaypointRecord> records = new ArrayList<>();
            for (StorePublication entry : entries) {
                var bounded = entry.store().boundedSnapshot(WaypointSearchService.MAX_AUTHORITATIVE_RECORDS - records.size());
                if (!bounded.available() || !bounded.complete()) return new EllieGPSStore.BoundedSnapshot(false, false, List.of());
                records.addAll(bounded.records());
            }
            return ready() ? new EllieGPSStore.BoundedSnapshot(true, true, List.copyOf(records))
                    : new EllieGPSStore.BoundedSnapshot(false, false, List.of());
        }
    }
}
