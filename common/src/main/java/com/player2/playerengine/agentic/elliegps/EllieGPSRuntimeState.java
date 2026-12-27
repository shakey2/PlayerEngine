package com.player2.playerengine.agentic.elliegps;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-lifecycle-owned EllieGPS runtime container.
 *
 * <p>Each instance has its own generation and registry.  Closing advances the generation before
 * clearing handles, making every previously captured access unusable even if a callback still holds
 * the Java object.</p>
 */
public final class EllieGPSRuntimeState implements AutoCloseable {
    public enum Availability {
        READY,
        SOURCE_UNAVAILABLE,
        MIGRATION_UNAVAILABLE
    }

    private static final AtomicLong NEXT_GENERATION = new AtomicLong(1L);
    private static final Map<MinecraftServer, EllieGPSRuntimeState> SERVER_STATES =
            new IdentityHashMap<>();

    private final Path worldRoot;
    private final long initialGeneration;
    private final EllieGPSStoreRegistry registry;
    private volatile long lifecycleGeneration;
    private volatile boolean closed;
    private volatile Availability globalAvailability = Availability.READY;
    private volatile Availability scopedAvailability = Availability.READY;

    public EllieGPSRuntimeState(Path worldRoot) {
        this(worldRoot, null);
    }

    /** Integration constructor for a migration-validated retained global store. */
    public EllieGPSRuntimeState(Path worldRoot, EllieGPSStore retainedGlobalStore) {
        this.worldRoot = Objects.requireNonNull(worldRoot, "worldRoot")
                .toAbsolutePath().normalize();
        this.initialGeneration = NEXT_GENERATION.getAndIncrement();
        this.lifecycleGeneration = initialGeneration;
        this.registry = new EllieGPSStoreRegistry(this.worldRoot, this, retainedGlobalStore);
    }

    /** Creates an explicitly unavailable state without reopening any persisted source file. */
    public static EllieGPSRuntimeState unavailable(Path worldRoot) {
        EllieGPSRuntimeState state = new EllieGPSRuntimeState(
                worldRoot, EllieGPSStore.fromMigrationDocument(
                        worldRoot, EllieGPSMigrationDocument.absent()));
        state.markGlobalUnavailable();
        state.markScopedMigrationUnavailable();
        return state;
    }

    /**
     * Returns the lifecycle container associated with one server object.
     *
     * <p>If startup wiring has not installed a prepared runtime yet, fail closed with an explicit
     * unavailable state.  A lookup must never reopen persistence or synthesize READY availability.</p>
     */
    public static EllieGPSRuntimeState forServer(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        synchronized (SERVER_STATES) {
            EllieGPSRuntimeState existing = SERVER_STATES.get(server);
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            EllieGPSRuntimeState created = EllieGPSRuntimeState.unavailable(
                    server.getWorldPath(LevelResource.ROOT));
            SERVER_STATES.put(server, created);
            return created;
        }
    }

    /** Installs a fully initialized lifecycle state after migration reaches a startup result. */
    public static void installForServer(MinecraftServer server, EllieGPSRuntimeState state) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(state, "state");
        synchronized (SERVER_STATES) {
            EllieGPSRuntimeState previous = SERVER_STATES.put(server, state);
            if (previous != null && previous != state) {
                previous.close();
            }
        }
    }

    public static void stopServer(MinecraftServer server) {
        if (server == null) return;
        EllieGPSRuntimeState state;
        synchronized (SERVER_STATES) {
            state = SERVER_STATES.remove(server);
        }
        if (state != null) {
            state.close();
        }
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public long lifecycleGeneration() {
        return lifecycleGeneration;
    }

    public long initialGeneration() {
        return initialGeneration;
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean isUsable(long capturedGeneration) {
        return !closed && capturedGeneration == lifecycleGeneration;
    }

    public EllieGPSStoreRegistry registry() {
        return registry;
    }

    public Availability globalAvailability() {
        return globalAvailability;
    }

    public Availability scopedAvailability() {
        return scopedAvailability;
    }

    public void setGlobalAvailability(Availability availability) {
        this.globalAvailability = Objects.requireNonNull(availability, "availability");
        registry.refreshFarmAuthority();
    }

    public void setScopedAvailability(Availability availability) {
        this.scopedAvailability = Objects.requireNonNull(availability, "availability");
        registry.refreshFarmAuthority();
    }

    public void markGlobalUnavailable() {
        setGlobalAvailability(Availability.SOURCE_UNAVAILABLE);
    }

    public void markScopedMigrationUnavailable() {
        setScopedAvailability(Availability.MIGRATION_UNAVAILABLE);
    }

    /** Marks closed/advances generation before clearing every route handle. */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        lifecycleGeneration = NEXT_GENERATION.getAndIncrement();
        registry.clearAll();
    }

    public void stop() {
        close();
    }

    public void shutdown() {
        close();
    }
}
