package com.player2.playerengine.agentic.resume;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Canonical, bounded contract for the one-step schematic build/repair executable.
 *
 * <p>The schematic payload is deliberately represented by digests and frozen site/policy values;
 * no path, raw NBT, or model text is accepted by this contract.  Claims remain ordinary
 * {@link StepRecoveryContract#inputs()} and are therefore covered by the normal ticket ledger.
 */
public final class SchematicBuildRecoveryContract {
    public static final String STEP_KIND = "schematic_build";
    public static final String CHECKPOINT_CODEC_ID = "playerengine:schematic_build";
    public static final String RECONCILER_ID = "playerengine:schematic_build";
    public static final String CHECKPOINT_GRANT_UNAVAILABLE_REASON =
            "schematic_checkpoint_grant_unavailable";
    public static final int CODEC_VERSION = 2;

    /** Catalog/runtime dimensions are intentionally narrower than the generic typed-value caps. */
    public static final int MAX_DIMENSION_AXIS = 128;
    public static final long MAX_VOLUME = 262_144L;

    /**
     * Only these states have enough durable evidence to be reconstructed after process loss.
     * PLAN_ACCEPTING, QUIESCING, HANDOFF_*, and INTERRUPTION_ACTIVE are same-process phases;
     * their in-memory owner/runner transaction is not a restart-safe checkpoint.
     */
    private static final Set<ChainTicketState> RESTART_REATTACH_STATES = Set.of(
            ChainTicketState.RUNNING,
            ChainTicketState.PENDING_CASH_IN,
            ChainTicketState.VALIDATING,
            ChainTicketState.WAITING_CONTEXT,
            ChainTicketState.RESUME_READY,
            ChainTicketState.RECOVERY_PLANNED,
            ChainTicketState.REACQUIRING,
            ChainTicketState.REPLAYING);

    private static final Set<ChainTicketState> SAME_PROCESS_ONLY_STATES = Set.of(
            ChainTicketState.PLAN_ACCEPTING,
            ChainTicketState.QUIESCING,
            ChainTicketState.HANDOFF_PREPARED,
            ChainTicketState.HANDOFF_OWNED,
            ChainTicketState.INTERRUPTION_ACTIVE);

    private static final Set<String> ARGUMENT_NAMES = Set.of(
            "mode", "catalog_generation", "payload_hash", "semantic_hash", "oriented_hash",
            "waypoint_id", "waypoint_type", "dimension", "origin", "rotation", "dimensions",
            "free_building", "ignore_build_reach", "reach", "allow_dirt_scaffold",
            "site_authority_digest");

    private SchematicBuildRecoveryContract() {}

    /** Frozen operation inputs used by both the live bridge and retained-ticket reattachment. */
    public record FrozenSpec(
            String mode,
            String catalogGeneration,
            String payloadHash,
            String semanticHash,
            String orientedHash,
            String waypointId,
            String waypointType,
            String dimensionId,
            TypedValue.CoordinateValue origin,
            String rotation,
            Dimensions dimensions,
            boolean freeBuilding,
            boolean ignoreBuildReach,
            int reach,
            boolean allowDirtScaffold,
            String siteAuthorityDigest
    ) {
        public FrozenSpec {
            mode = requireMode(mode);
            catalogGeneration = RecoverySchema.requireToken(catalogGeneration,
                    "schematic catalog generation");
            payloadHash = RecoverySchema.requireSha256(payloadHash, "schematic payload hash");
            semanticHash = RecoverySchema.requireSha256(semanticHash, "schematic semantic hash");
            orientedHash = RecoverySchema.requireSha256(orientedHash, "schematic oriented hash");
            waypointId = RecoverySchema.requireToken(waypointId, "schematic waypoint id");
            waypointType = RecoverySchema.requireToken(waypointType, "schematic waypoint type");
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "schematic dimension");
            Objects.requireNonNull(origin, "schematic origin");
            if (!dimensionId.equals(origin.dimensionId())) {
                throw new IllegalArgumentException("schematic origin dimension drift");
            }
            rotation = requireRotation(rotation);
            Objects.requireNonNull(dimensions, "schematic dimensions");
            if (reach < 0 || reach > 256) {
                throw new IllegalArgumentException("schematic reach out of bounds");
            }
            siteAuthorityDigest = RecoverySchema.requireSha256(
                    siteAuthorityDigest, "schematic site authority digest");
        }

        /** Deterministic typed argument map; exactly sixteen bounded fields are allowed. */
        public Map<String, TypedValue> canonicalArgs() {
            Map<String, TypedValue> values = new LinkedHashMap<>();
            values.put("mode", new TypedValue.TokenValue(mode));
            values.put("catalog_generation", new TypedValue.TokenValue(catalogGeneration));
            values.put("payload_hash", new TypedValue.DigestValue("sha256", payloadHash));
            values.put("semantic_hash", new TypedValue.DigestValue("sha256", semanticHash));
            values.put("oriented_hash", new TypedValue.DigestValue("sha256", orientedHash));
            values.put("waypoint_id", new TypedValue.TokenValue(waypointId));
            values.put("waypoint_type", new TypedValue.TokenValue(waypointType));
            values.put("dimension", new TypedValue.TokenValue(dimensionId));
            values.put("origin", origin);
            values.put("rotation", new TypedValue.TokenValue(rotation));
            values.put("dimensions", new TypedValue.TokenValue(dimensions.wireValue()));
            values.put("free_building", new TypedValue.BooleanValue(freeBuilding));
            values.put("ignore_build_reach", new TypedValue.BooleanValue(ignoreBuildReach));
            values.put("reach", new TypedValue.CountValue(reach));
            values.put("allow_dirt_scaffold", new TypedValue.BooleanValue(allowDirtScaffold));
            values.put("site_authority_digest",
                    new TypedValue.DigestValue("sha256", siteAuthorityDigest));
            return Map.copyOf(values);
        }

        /** Wire projection used to prove that a live plan did not drift from the durable contract. */
        public Map<String, String> canonicalWireArgs() {
            Map<String, String> values = new LinkedHashMap<>();
            canonicalArgs().forEach((key, value) -> values.put(key, wireValue(value)));
            return Map.copyOf(values);
        }

        public boolean matchesWireArgs(Map<String, String> args) {
            return args != null && canonicalWireArgs().equals(args);
        }

        public static FrozenSpec fromContract(StepRecoveryContract contract) {
            Objects.requireNonNull(contract, "contract");
            if (!STEP_KIND.equals(contract.kind())
                    || contract.codecVersion() != CODEC_VERSION
                    || !CHECKPOINT_CODEC_ID.equals(contract.checkpointCodecId())
                    || !RECONCILER_ID.equals(contract.reconcilerId())) {
                throw new IllegalArgumentException("schematic recovery contract identity mismatch");
            }
            Map<String, TypedValue> args = contract.canonicalArgs();
            if (!args.keySet().equals(ARGUMENT_NAMES)) {
                throw new IllegalArgumentException("schematic canonical argument set mismatch");
            }
            return new FrozenSpec(
                    token(args, "mode"),
                    token(args, "catalog_generation"),
                    digest(args, "payload_hash"),
                    digest(args, "semantic_hash"),
                    digest(args, "oriented_hash"),
                    token(args, "waypoint_id"),
                    token(args, "waypoint_type"),
                    token(args, "dimension"),
                    coordinate(args, "origin"),
                    token(args, "rotation"),
                    Dimensions.parse(token(args, "dimensions")),
                    bool(args, "free_building"),
                    bool(args, "ignore_build_reach"),
                    Math.toIntExact(count(args, "reach")),
                    bool(args, "allow_dirt_scaffold"),
                    digest(args, "site_authority_digest"));
        }

        public boolean matches(StepRecoveryContract contract) {
            try {
                return equals(fromContract(contract));
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    /** Checked positive schematic dimensions with a bounded volume. */
    public record Dimensions(int width, int height, int depth) {
        public Dimensions {
            if (width < 1 || height < 1 || depth < 1
                    || width > MAX_DIMENSION_AXIS || height > MAX_DIMENSION_AXIS
                    || depth > MAX_DIMENSION_AXIS) {
                throw new IllegalArgumentException("schematic dimensions out of bounds");
            }
            long volume = (long) width * (long) height * (long) depth;
            if (volume > MAX_VOLUME) throw new IllegalArgumentException("schematic volume out of bounds");
        }

        public String wireValue() {
            return width + "x" + height + "x" + depth;
        }

        public long volume() {
            return (long) width * (long) height * (long) depth;
        }

        static Dimensions parse(String value) {
            String checked = RecoverySchema.requireAscii(value, 5, 32, "schematic dimensions");
            String[] parts = checked.split("x", -1);
            if (parts.length != 3) throw new IllegalArgumentException("schematic dimensions malformed");
            try {
                return new Dimensions(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                        Integer.parseInt(parts[2]));
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("schematic dimensions malformed");
            }
        }
    }

    /** Builds one canonical step; callers supply ordinary resource claims/effects. */
    public static StepRecoveryContract step(
            String stepId,
            FrozenSpec frozen,
            java.util.List<ResourceClaim> inputs,
            java.util.List<ResourceEffect> outputs,
            java.util.List<WorldEffectContract> worldEffects,
            RetryContract retry
    ) {
        Objects.requireNonNull(frozen, "frozen");
        return new StepRecoveryContract(stepId, 0, STEP_KIND, CODEC_VERSION,
                frozen.canonicalArgs(), inputs, outputs, worldEffects,
                ReplayClass.RECEIPT_GUARDED, retry,
                CHECKPOINT_CODEC_ID, RECONCILER_ID);
    }

    /** Strict startup authentication; all non-schematic ticket semantics remain unchanged. */
    public static boolean isAuthenticated(ChainTicket ticket) {
        if (ticket == null || ticket.state().isTerminal()
                || ticket.state() == ChainTicketState.COMPLETING) return false;
        try {
            DurableChainSnapshot snapshot = ticket.plan().snapshot();
            if (snapshot.steps().size() != 1 || snapshot.steps().get(0).order() != 0) return false;
            FrozenSpec frozen = FrozenSpec.fromContract(snapshot.steps().get(0));
            if (!ticket.identity().dimensionId().equals(frozen.dimensionId())) return false;
            RecoveryCheckpoint current = ticket.checkpoint().current();
            if (current == null) return false;
            if (!current.activeStepId().equals(snapshot.steps().get(0).stepId())
                    || current.cursor() != 0
                    || !CHECKPOINT_CODEC_ID.equals(current.checkpointCodecId())
                    || current.checkpointCodecVersion() != CODEC_VERSION) return false;
            return ticket.checkpoint().originalResumeCursor() == 0
                    && ticket.checkpoint().originalResumeStepId().equals(snapshot.steps().get(0).stepId());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /**
     * Startup-only lifecycle fence.  Authentication proves the immutable contract, while this
     * allowlist proves the ticket was outside an in-memory handoff transaction when the process
     * stopped.  Callers must not turn a same-process-only state into a new callback owner.
     */
    public static boolean isRestartReattachEligible(ChainTicket ticket) {
        return isAuthenticated(ticket) && RESTART_REATTACH_STATES.contains(ticket.state());
    }

    public static boolean isSameProcessOnly(ChainTicket ticket) {
        return isAuthenticated(ticket) && SAME_PROCESS_ONLY_STATES.contains(ticket.state());
    }

    /** Exposed for executable fixtures without exposing a mutable set. */
    public static Set<ChainTicketState> restartReattachStates() {
        return RESTART_REATTACH_STATES;
    }

    public static Set<ChainTicketState> sameProcessOnlyStates() {
        return SAME_PROCESS_ONLY_STATES;
    }

    /** Exact owner/bot/world/dimension fence used before retained reattachment. */
    public static boolean matchesLiveIdentity(
            ChainTicket ticket,
            UUID ownerUuid,
            UUID botUuid,
            String worldId,
            String dimensionId
    ) {
        if (!isAuthenticated(ticket) || ownerUuid == null || botUuid == null
                || worldId == null || dimensionId == null) return false;
        try {
            FrozenSpec frozen = FrozenSpec.fromContract(ticket.plan().snapshot().steps().get(0));
            return ownerUuid.equals(ticket.identity().ownerUuid())
                    && botUuid.equals(ticket.identity().botUuid())
                    && worldId.equals(ticket.identity().worldId())
                    && dimensionId.equals(ticket.identity().dimensionId())
                    && dimensionId.equals(frozen.dimensionId());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Uses the original frozen hard deadline; it never renews a retained operation. */
    public static boolean beforeOriginalDeadline(ChainTicket ticket, long nowEpochMs) {
        return ticket != null
                && ticket.budget().absoluteHardDeadlineEpochMs() > nowEpochMs;
    }

    private static String requireMode(String value) {
        String checked = RecoverySchema.requireToken(value, "schematic mode");
        if (!"new_build".equals(checked) && !"manual_repair".equals(checked)) {
            throw new IllegalArgumentException("unsupported schematic mode");
        }
        return checked;
    }

    private static String requireRotation(String value) {
        String checked = RecoverySchema.requireToken(value, "schematic rotation");
        if (!Set.of("north", "east", "south", "west").contains(checked)) {
            throw new IllegalArgumentException("unsupported schematic rotation");
        }
        return checked;
    }

    private static String token(Map<String, TypedValue> values, String key) {
        TypedValue value = values.get(key);
        if (!(value instanceof TypedValue.TokenValue token)) {
            throw new IllegalArgumentException("schematic argument is not a token: " + key);
        }
        return token.value();
    }

    private static String wireValue(TypedValue value) {
        if (value instanceof TypedValue.TokenValue token) return token.value();
        if (value instanceof TypedValue.ResourceValue resource) return resource.value().resourceId();
        if (value instanceof TypedValue.CountValue count) return Long.toString(count.value());
        if (value instanceof TypedValue.BooleanValue bool) return Boolean.toString(bool.value());
        if (value instanceof TypedValue.ResourceListValue resources) {
            return resources.values().stream().map(ResourceKey::resourceId)
                    .collect(java.util.stream.Collectors.joining(","));
        }
        if (value instanceof TypedValue.CoordinateValue coordinate) {
            return coordinate.dimensionId() + ":" + coordinate.x() + ":"
                    + coordinate.y() + ":" + coordinate.z();
        }
        if (value instanceof TypedValue.DigestValue digest) return digest.digest();
        throw new IllegalArgumentException("unknown schematic typed argument");
    }

    private static String digest(Map<String, TypedValue> values, String key) {
        TypedValue value = values.get(key);
        if (!(value instanceof TypedValue.DigestValue digest)
                || !"sha256".equals(digest.algorithm())) {
            throw new IllegalArgumentException("schematic argument is not a sha256 digest: " + key);
        }
        return digest.digest();
    }

    private static TypedValue.CoordinateValue coordinate(Map<String, TypedValue> values, String key) {
        TypedValue value = values.get(key);
        if (!(value instanceof TypedValue.CoordinateValue coordinate)) {
            throw new IllegalArgumentException("schematic argument is not a coordinate: " + key);
        }
        return coordinate;
    }

    private static boolean bool(Map<String, TypedValue> values, String key) {
        TypedValue value = values.get(key);
        if (!(value instanceof TypedValue.BooleanValue bool)) {
            throw new IllegalArgumentException("schematic argument is not a boolean: " + key);
        }
        return bool.value();
    }

    private static long count(Map<String, TypedValue> values, String key) {
        TypedValue value = values.get(key);
        if (!(value instanceof TypedValue.CountValue count)) {
            throw new IllegalArgumentException("schematic argument is not a count: " + key);
        }
        return count.value();
    }
}
