package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Typed completion envelope persisted with a schematic terminal ticket. */
public record SchematicBuildTruth(
        int schemaVersion, UUID operationId, UUID deliveryId, Status status,
        CauseCategory causeCategory, String reasonToken, OwnerCategory ownerCategory, Mode mode,
        String dimensionId, Coordinate origin, String rotationToken, ReviewedStructure structure,
        boolean mutationOccurred, int clearedCount, int placedCount, int scaffoldCount,
        int completedLogicalUnits, int totalLogicalUnits, List<String> residueTokens,
        List<String> degradationTokens, boolean repairEligible, RepairTarget repairTarget,
        WaitContext waitContext) {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int MAX_TOKENS = 64;
    public static final int MAX_TOKEN_CHARS = RecoverySchema.MAX_REASON_TOKEN_CHARS;
    public static final int MAX_IDENTITY_CHARS = 512;
    public static final int MAX_REASON_CHARS = 64;
    public static final int MAX_COORDINATE = 30_000_000;

    public SchematicBuildTruth(UUID operationId, UUID deliveryId, Status status, CauseCategory cause,
            String reason, OwnerCategory owner, Mode mode, String dimension, Coordinate origin,
            String rotation, ReviewedStructure structure, boolean mutated, int cleared, int placed,
            int scaffold, int completed, int total, List<String> residue, List<String> degradation,
            boolean repairEligible, RepairTarget repairTarget, WaitContext wait) {
        this(CURRENT_SCHEMA_VERSION, operationId, deliveryId, status, cause, reason, owner, mode,
                dimension, origin, rotation, structure, mutated, cleared, placed, scaffold,
                completed, total, residue, degradation, repairEligible, repairTarget, wait);
    }

    public SchematicBuildTruth {
        Objects.requireNonNull(operationId);
        Objects.requireNonNull(deliveryId);
        RecoveryIds.requireDistinct(RecoverySchema.class.getName(), operationId, deliveryId);
        Objects.requireNonNull(status);
        Objects.requireNonNull(causeCategory);
        Objects.requireNonNull(ownerCategory);
        Objects.requireNonNull(mode);
        Objects.requireNonNull(origin);
        Objects.requireNonNull(structure);
        Objects.requireNonNull(waitContext);
        reasonToken = token(reasonToken, MAX_REASON_CHARS);
        dimensionId = RecoverySchema.requireNamespacedId(dimensionId, dimensionId);
        rotationToken = token(rotationToken, MAX_IDENTITY_CHARS);
        if (schemaVersion != CURRENT_SCHEMA_VERSION) throw new IllegalArgumentException();
        if (clearedCount < 0 || placedCount < 0 || scaffoldCount < 0)
            throw new IllegalArgumentException();
        if (completedLogicalUnits < 0 || totalLogicalUnits < completedLogicalUnits)
            throw new IllegalArgumentException();
        if (!mutationOccurred && (clearedCount != 0 || placedCount != 0 || scaffoldCount != 0))
            throw new IllegalArgumentException();
        residueTokens = boundedTokens(residueTokens, "residueTokens");
        degradationTokens = boundedTokens(degradationTokens, "degradationTokens");
        if (repairEligible != (repairTarget != null)) throw new IllegalArgumentException();
    }
    public static SchematicBuildTruth fromLegacy(UUID operationId, Mode mode, Status status,
            String reasonToken, String dimensionId, Coordinate origin, String rotationToken,
            ReviewedStructure structure, int completed, int total, List<String> residue,
            List<String> degradation) {
        Objects.requireNonNull(residue);
        Objects.requireNonNull(degradation);
        boolean mutated = completed > 0 || !residue.isEmpty();
        return new SchematicBuildTruth(operationId,
                RecoveryIds.semanticId(SchematicBuildRecoveryContract.RECONCILER_ID, operationId.toString()),
                status, causeFor(status, reasonToken), reasonToken, ownerFor(reasonToken), mode, dimensionId, origin,
                rotationToken, structure, mutated, 0, completed, 0, completed, total, residue,
                degradation, false, null, waitFor(status, reasonToken));
    }

    /** Binds the envelope to the ticket's frozen exact-once completion receipt. */
    public SchematicBuildTruth withDeliveryId(UUID value) {
        Objects.requireNonNull(value, "deliveryId");
        if (deliveryId.equals(value)) return this;
        return new SchematicBuildTruth(schemaVersion, operationId, value, status, causeCategory,
                reasonToken, ownerCategory, mode, dimensionId, origin, rotationToken, structure,
                mutationOccurred, clearedCount, placedCount, scaffoldCount, completedLogicalUnits,
                totalLogicalUnits, residueTokens, degradationTokens, repairEligible, repairTarget,
                waitContext);
    }

    public static CauseCategory causeFor(Status status, String reasonToken) {
        Objects.requireNonNull(status, "status");
        String reason = reasonToken == null ? "" : reasonToken.toLowerCase(java.util.Locale.ROOT);
        if (reason.contains("catalog") || reason.contains("revision")) return CauseCategory.CATALOG;
        if (reason.contains("claim")) return CauseCategory.CLAIM;
        if (reason.contains("capacity")) return CauseCategory.CAPACITY;
        if (reason.contains("material") || reason.contains("inventory")
                || reason.contains("item_") || reason.contains("tool_")) return CauseCategory.MATERIAL;
        if (reason.contains("prestate") || reason.contains("closure")) return CauseCategory.PRESTATE;
        if (reason.contains("protected") || reason.contains("foreign")
                || reason.contains("lease") || reason.contains("conflict")) return CauseCategory.PROTECTION;
        if (reason.contains("chunk") || reason.contains("dimension")
                || status == Status.UNLOADED) return CauseCategory.UNLOADED;
        if (reason.contains("timeout") || reason.contains("deadline")
                || status == Status.TIMEOUT) return CauseCategory.TIMEOUT;
        if (reason.contains("replaced") || reason.contains("replacement")) {
            return CauseCategory.REPLACED;
        }
        if (reason.contains("disconnect")) return CauseCategory.DISCONNECTED;
        if (reason.contains("despawn")) return CauseCategory.DESPAWNED;
        if (reason.contains("runner_shutdown")) return CauseCategory.RUNNER_SHUTDOWN;
        if (reason.contains("scaffold") || reason.contains("support")
                || reason.contains("site") || reason.contains("placement")) return CauseCategory.SITE;
        return switch (status) {
            case SUCCESS -> CauseCategory.COMPLETE;
            case ALREADY_INTACT -> CauseCategory.ALREADY_INTACT;
            case PARTIAL -> CauseCategory.PARTIAL_PROGRESS;
            case RESOURCE_DEFICIT -> CauseCategory.MATERIAL;
            case FOREIGN_CONFLICT -> CauseCategory.PROTECTION;
            case UNSAFE -> CauseCategory.SITE;
            case UNLOADED -> CauseCategory.UNLOADED;
            case TIMEOUT -> CauseCategory.TIMEOUT;
            case CANCELLED -> CauseCategory.CANCELLED;
            case PERSISTENCE_FAILURE -> CauseCategory.PERSISTENCE;
            case UNSUPPORTED -> CauseCategory.UNSUPPORTED;
            case INTERNAL_FAILURE -> CauseCategory.INTERNAL;
        };
    }

    public static OwnerCategory ownerFor(String reasonToken) {
        String reason = reasonToken == null ? "" : reasonToken.toLowerCase(java.util.Locale.ROOT);
        if (reason.contains("operator_cancel") || reason.contains("cancelled_operator")
                || reason.contains("owner_cancel")) return OwnerCategory.OPERATOR;
        if (reason.contains("replaced") || reason.contains("replacement")) {
            return OwnerCategory.REPLACEMENT;
        }
        if (reason.contains("disconnect")) return OwnerCategory.OWNER_DISCONNECTED;
        if (reason.contains("despawn")) return OwnerCategory.OWNER_DESPAWNED;
        if (reason.contains("runner_shutdown")) return OwnerCategory.RUNNER_SHUTDOWN;
        if (reason.contains("retry_exhausted") || reason.contains("ticket")) return OwnerCategory.TICKET;
        if (reason.contains("internal") || reason.contains("context_unavailable")) {
            return OwnerCategory.SYSTEM;
        }
        return OwnerCategory.RUNNER;
    }

    public static WaitContext waitFor(Status status, String reasonToken) {
        return waitFor(status, reasonToken, 0L, 0L, status != Status.UNLOADED);
    }

    public static WaitContext waitFor(Status status, String reasonToken, long waitedTicks,
            long nextEligibleTick, boolean footprintLoaded) {
        if (status == Status.UNLOADED) {
            return new WaitContext(WaitContext.Kind.UNLOADED, reasonToken,
                    waitedTicks, nextEligibleTick, false);
        }
        if (status == Status.TIMEOUT) {
            return new WaitContext(WaitContext.Kind.WAITING, reasonToken,
                    waitedTicks, nextEligibleTick, footprintLoaded);
        }
        return new WaitContext(WaitContext.Kind.NONE, reasonToken,
                waitedTicks, nextEligibleTick, footprintLoaded);
    }

    private static List<String> boundedTokens(List<String> values, String field) {
        Objects.requireNonNull(values);
        if (values.size() > MAX_TOKENS) throw new IllegalArgumentException();
        java.util.ArrayList<String> copy = new java.util.ArrayList<>(values.size());
        for (String value : values) {
            String checked = RecoverySchema.requireAscii(value, 1, MAX_TOKEN_CHARS, field);
            if (!checked.matches("[A-Za-z0-9_.:/@-]+")) {
                throw new IllegalArgumentException(field + " has invalid characters");
            }
            copy.add(checked);
        }
        return List.copyOf(copy);
    }

    private static String token(String value, int maxChars) {
        return RecoverySchema.requireAscii(value, 1, maxChars, RecoverySchema.class.getName());
    }

    private static String reviewedText(String value, int maxChars, String field) {
        Objects.requireNonNull(value, field);
        String normalized = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC).strip();
        if (normalized.isEmpty() || normalized.length() > maxChars) {
            throw new IllegalArgumentException(field + " length out of bounds");
        }
        for (int offset = 0; offset < normalized.length();) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isISOControl(codePoint)
                    || ((Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint))
                    && codePoint != ' ')) {
                throw new IllegalArgumentException(field + " contains a control character");
            }
        }
        normalized = normalized.replaceAll(" +", " ");
        RecoverySchema.requireUtf8Bytes(normalized, maxChars * 4, field);
        return normalized;
    }

    public enum Status { SUCCESS, ALREADY_INTACT, PARTIAL, RESOURCE_DEFICIT, FOREIGN_CONFLICT, UNSAFE,
        UNLOADED, TIMEOUT, CANCELLED, PERSISTENCE_FAILURE, UNSUPPORTED, INTERNAL_FAILURE }
    public enum CauseCategory { COMPLETE, ALREADY_INTACT, PARTIAL_PROGRESS, CATALOG, SITE, CLAIM,
        CAPACITY, MATERIAL, PRESTATE, PROTECTION, UNLOADED, TIMEOUT, CANCELLED, REPLACED,
        DISCONNECTED, DESPAWNED, RUNNER_SHUTDOWN, PERSISTENCE, UNSUPPORTED, INTERNAL }
    public enum OwnerCategory { RUNNER, TICKET, OPERATOR, REPLACEMENT, OWNER_DISCONNECTED,
        OWNER_DESPAWNED, RUNNER_SHUTDOWN, SYSTEM }
    public enum Mode { NEW_BUILD, MANUAL_REPAIR }
    public record Coordinate(int x, int y, int z) {
        public Coordinate {
            if (Math.abs((long) x) > MAX_COORDINATE || Math.abs((long) y) > MAX_COORDINATE
                    || Math.abs((long) z) > MAX_COORDINATE) throw new IllegalArgumentException();
        }
    }
    public record ReviewedStructure(String canonicalName, String playerNameKey, String catalogRevision,
            String catalogGeneration, String payloadHash, String semanticFingerprint,
            String orientedFingerprint) {
        public ReviewedStructure {
            canonicalName = reviewedText(canonicalName, MAX_IDENTITY_CHARS, "canonicalName");
            playerNameKey = token(playerNameKey, MAX_IDENTITY_CHARS);
            catalogRevision = token(catalogRevision, MAX_IDENTITY_CHARS);
            catalogGeneration = token(catalogGeneration, MAX_IDENTITY_CHARS);
            payloadHash = token(payloadHash, MAX_IDENTITY_CHARS);
            semanticFingerprint = token(semanticFingerprint, MAX_IDENTITY_CHARS);
            orientedFingerprint = token(orientedFingerprint, MAX_IDENTITY_CHARS);
        }
    }
    public record RepairTarget(String selector, String dimensionId, Coordinate origin, String rotationToken) {
        public RepairTarget {
            selector = token(selector, MAX_IDENTITY_CHARS);
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, selector);
            Objects.requireNonNull(origin);
            rotationToken = token(rotationToken, MAX_IDENTITY_CHARS);
        }
    }
    public record WaitContext(Kind kind, String reasonToken, long waitedTicks, long nextEligibleTick,
            boolean footprintLoaded) {
        public WaitContext {
            Objects.requireNonNull(kind);
            reasonToken = token(reasonToken, MAX_REASON_CHARS);
            if (waitedTicks < 0 || nextEligibleTick < 0) throw new IllegalArgumentException();
        }
        public enum Kind { NONE, WAITING, UNLOADED }
    }
}
