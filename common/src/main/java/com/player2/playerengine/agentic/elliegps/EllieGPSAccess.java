package com.player2.playerengine.agentic.elliegps;

import net.minecraft.core.BlockPos;

import com.player2.playerengine.retrieval.RetrievalHit;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable operation lease for one EllieGPS route.
 *
 * <p>The lease captures the selected scope and lifecycle generation exactly once.  Every public
 * operation checks the owning runtime before touching authoritative or derived state, so callbacks
 * retained past server stop fail closed instead of resurrecting a handle.</p>
 */
public final class EllieGPSAccess {
    /** Typed stale-lease failure; the message is the bounded model-safe route phrase only. */
    public static final class RuntimeClosedException extends IllegalStateException {
        public RuntimeClosedException() {
            super(EllieGPSRouter.RouteReason.RUNTIME_CLOSED.modelPhrase());
        }

        public EllieGPSRouter.RouteReason reason() {
            return EllieGPSRouter.RouteReason.RUNTIME_CLOSED;
        }
    }
    private final EllieGPSStorageScope scope;
    private final EllieGPSStorageLocation location;
    private final EllieGPSStore store;
    private final EllieGPSRuntimeState runtime;
    private final long capturedGeneration;

    EllieGPSAccess(
            EllieGPSStorageScope scope,
            EllieGPSStorageLocation location,
            EllieGPSStore store,
            EllieGPSRuntimeState runtime) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.location = Objects.requireNonNull(location, "location");
        this.store = Objects.requireNonNull(store, "store");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.capturedGeneration = runtime.lifecycleGeneration();
    }

    public EllieGPSStorageScope scope() {
        return scope;
    }

    public EllieGPSStorageLocation location() {
        return location;
    }

    public long capturedGeneration() {
        return capturedGeneration;
    }

    public boolean isGlobal() {
        return scope.isGlobal();
    }

    /** True only while this lease can still touch its route. */
    public boolean isUsable() {
        return runtime.isUsable(capturedGeneration);
    }

    EllieGPSRuntimeState runtimeOwner() { return runtime; }
    EllieGPSStore authoritativeStore() { return store; }

    public EllieGPSStoreRegistry.FarmAuthority farmAuthority() {
        return isUsable() ? runtime.registry().farmAuthority() : null;
    }

    /** Verifies the captured lifecycle lease before a service performs a multi-call operation. */
    public void ensureUsable() {
        guard();
    }

    public WaypointMutationResult updateCaneExpected(
            long expectedGeneration, WaypointRecord expected, WaypointRecord replacement) {
        guard();
        return store.updateCaneExpected(expectedGeneration, expected, replacement);
    }

    public WaypointMutationResult upsert(WaypointRecord candidate) {
        guard();
        return store.upsert(candidate);
    }

    public WaypointMutationResult replace(String oldId, WaypointRecord candidate) {
        guard();
        return store.replace(oldId, candidate);
    }

    public WaypointMutationResult delete(String id) {
        guard();
        return store.delete(id);
    }

    /** Exact expected-projection/generation delete used by structure cleanup. */
    public EllieGPSStore.ExpectedDeleteResult deleteIfExpected(
            String id,
            WaypointRecord expected,
            long expectedGeneration) {
        guard();
        return store.deleteIfExpected(id, expected, expectedGeneration);
    }

    /** Proposal-bound exact deletion with a durable replay receipt. */
    public EllieGPSStore.ExpectedDeleteResult deleteIfExpected(
            UUID proposalId,
            String id,
            WaypointRecord expected,
            long expectedGeneration,
            String expectedRecordDigest) {
        guard();
        return store.deleteIfExpected(
                proposalId, id, expected, expectedGeneration, expectedRecordDigest);
    }

    public EllieGPSStore.ExpectedDeleteResult observeExpectedDelete(
            UUID proposalId,
            String waypointId,
            long expectedGeneration,
            String expectedRecordDigest) {
        guard();
        return store.observeExpectedDelete(
                proposalId, waypointId, expectedGeneration, expectedRecordDigest);
    }

    public boolean pruneExpectedDeleteReceipt(
            UUID proposalId,
            String waypointId,
            long expectedGeneration,
            String expectedRecordDigest) {
        guard();
        return store.pruneExpectedDeleteReceipt(
                proposalId, waypointId, expectedGeneration, expectedRecordDigest);
    }

    public WaypointMutationResult markStale(String id) {
        guard();
        return store.markStale(id);
    }

    /** Same-type structure progress compare-and-set; ordinary upsert remains type-fenced. */
    public WaypointMutationResult updateStructureProgress(
            String id,
            StructureWaypointData expectedIdentity,
            StructureWaypointData nextData) {
        guard();
        return store.updateStructureProgress(id, expectedIdentity, nextData);
    }

    /** The only access path for the two whitelisted structure lifecycle reclassifications. */
    public WaypointMutationResult reclassifyStructure(
            String id,
            String expectedType,
            StructureWaypointService.StructureIdentity expectedIdentity,
            StructureWaypointService.Transition transition,
            StructureWaypointData nextData) {
        guard();
        return store.reclassifyStructure(id, expectedType, expectedIdentity, transition, nextData);
    }

    public WaypointRecord byPosition(String dimensionId, BlockPos pos) {
        guard();
        return store.byPosition(dimensionId, pos);
    }

    public WaypointRecord byId(String id) {
        guard();
        return store.byId(id);
    }

    public boolean hasTypeAtPosition(String type, String dimensionId, BlockPos pos) {
        guard();
        return store.hasTypeAtPosition(type, dimensionId, pos);
    }

    public long mutationGeneration() {
        guard();
        return store.mutationGeneration();
    }

    public int recordCount() {
        guard();
        return store.recordCount();
    }

    public EllieGPSStore.BoundedSnapshot boundedSnapshot(int maxRecords) {
        guard();
        return store.boundedSnapshot(maxRecords);
    }

    public List<WaypointRecord> all() {
        guard();
        return store.all();
    }

    public List<WaypointRecord> publishedRecords() {
        guard();
        return store.publishedRecords();
    }

    public String versionToken() {
        guard();
        return store.versionToken();
    }

    public boolean isIndexHealthy() {
        guard();
        return store.isIndexHealthy();
    }

    public WaypointIndexUpdateStatus synchronizeIndex() {
        guard();
        return store.synchronizeIndex();
    }

    /** Checked retrieval query against this handle's private index. */
    public List<RetrievalHit> queryIndex(String query, int limit) {
        guard();
        try {
            return store.queryIndex(query, limit);
        } catch (Exception failure) {
            // Do not expose arbitrary exception text to callers or model-facing surfaces.
            throw new IllegalStateException("EllieGPS_INDEX_QUERY_FAILED");
        }
    }

    /** Concise alias used by search consumers. */
    public List<RetrievalHit> query(String query, int limit) {
        return queryIndex(query, limit);
    }

    /** Package-private lifecycle operation: clear authoritative memory without bypassing the guard. */
    void clearForLifecycle() {
        store.clear();
    }

    private void guard() {
        if (!runtime.isUsable(capturedGeneration)) {
            throw new RuntimeClosedException();
        }
    }
}
