package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.player2api.Player2NpcPersistencePaths;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * One route-handle registry for one server/world lifecycle.
 *
 * <p>The legacy-global handle is created eagerly.  Scoped handles are loaded only on first request
 * and are cached by the immutable typed scope, ensuring that repeated resolves for the same owner and
 * character share both authoritative state and that handle's private derived index.</p>
 */
public final class EllieGPSStoreRegistry {
    private final Path worldRoot;
    private final EllieGPSRuntimeState runtime;
    private final Function<EllieGPSStorageLocation, WaypointIndexBackend> indexBackendFactory;
    private final Map<EllieGPSStorageScope, EllieGPSAccess> scopedHandles =
            new ConcurrentHashMap<>();
    private final EllieGPSAccess globalHandle;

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
            // The explicit constructor above intentionally avoids any static/global index state.
            store.load();
        }
        this.globalHandle = new EllieGPSAccess(scope, location, store, runtime);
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
    public EllieGPSAccess getOrLoad(EllieGPSStorageScope scope) {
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
        EllieGPSStore store = new EllieGPSStore(
                location,
                EllieGPSStore.productionPersistenceBackend(),
                Objects.requireNonNull(indexBackendFactory.apply(location), "scopedIndexBackend"));
        store.load();
        return new EllieGPSAccess(scope, location, store, runtime);
    }
}
