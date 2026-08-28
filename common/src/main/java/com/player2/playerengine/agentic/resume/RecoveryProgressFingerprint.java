package com.player2.playerengine.agentic.resume;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Semantic recovery state. Attempt counters are deliberately excluded. */
public record RecoveryProgressFingerprint(
        String digest,
        String semanticPlanHash,
        int originalResumeTarget,
        int rewindFrontier,
        int recoveryCursor,
        Map<UUID, Long> deficitVector,
        List<String> closureStepIds,
        long verifiedPostconditionBitmap,
        Map<ResourceKey, Long> relevantLiveCounts,
        Map<UUID, WorldVerification> worldVerification
) {
    public RecoveryProgressFingerprint {
        digest = RecoverySchema.requireSha256(digest, "fingerprint digest");
        semanticPlanHash = RecoverySchema.requireSha256(semanticPlanHash, "semanticPlanHash");
        if (originalResumeTarget < 0 || originalResumeTarget > RecoverySchema.MAX_STEPS
                || rewindFrontier < 0 || rewindFrontier > originalResumeTarget
                || recoveryCursor < 0 || recoveryCursor > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("fingerprint cursor/frontier out of bounds");
        }
        deficitVector = sortedUuidLongMap(deficitVector, "deficitVector", RecoverySchema.MAX_CLAIMS);
        closureStepIds = sortedStepIds(closureStepIds);
        relevantLiveCounts = sortedResourceLongMap(relevantLiveCounts);
        worldVerification = sortedWorldMap(worldVerification);
        byte[] canonical = encode(semanticPlanHash, originalResumeTarget, rewindFrontier,
                recoveryCursor, deficitVector, closureStepIds, verifiedPostconditionBitmap,
                relevantLiveCounts, worldVerification);
        if (canonical.length > RecoverySchema.MAX_FINGERPRINT_BYTES) {
            throw new IllegalArgumentException("progress fingerprint exceeds encoded bound");
        }
        if (!digest.equals(sha256(canonical))) {
            throw new IllegalArgumentException("progress fingerprint digest mismatch");
        }
    }

    public static RecoveryProgressFingerprint create(
            String semanticPlanHash,
            int originalResumeTarget,
            int rewindFrontier,
            int recoveryCursor,
            Map<UUID, Long> deficitVector,
            List<String> closureStepIds,
            long verifiedPostconditionBitmap,
            Map<ResourceKey, Long> relevantLiveCounts,
            Map<UUID, WorldVerification> worldVerification
    ) {
        Map<UUID, Long> deficits = sortedUuidLongMap(deficitVector, "deficitVector", RecoverySchema.MAX_CLAIMS);
        List<String> closure = sortedStepIds(closureStepIds);
        Map<ResourceKey, Long> live = sortedResourceLongMap(relevantLiveCounts);
        Map<UUID, WorldVerification> world = sortedWorldMap(worldVerification);
        byte[] canonical = encode(RecoverySchema.requireSha256(semanticPlanHash, "semanticPlanHash"),
                originalResumeTarget, rewindFrontier, recoveryCursor, deficits, closure,
                verifiedPostconditionBitmap, live, world);
        if (canonical.length > RecoverySchema.MAX_FINGERPRINT_BYTES) {
            throw new IllegalArgumentException("progress fingerprint exceeds encoded bound");
        }
        return new RecoveryProgressFingerprint(sha256(canonical), semanticPlanHash,
                originalResumeTarget, rewindFrontier, recoveryCursor, deficits, closure,
                verifiedPostconditionBitmap, live, world);
    }

    /** Strict semantic progress; changing only an attempt ID/counter cannot satisfy this predicate. */
    public boolean isProgressAfter(RecoveryProgressFingerprint previous) {
        Objects.requireNonNull(previous, "previous");
        if (!semanticPlanHash.equals(previous.semanticPlanHash)
                || originalResumeTarget != previous.originalResumeTarget) {
            return false;
        }
        if (sumDeficits(deficitVector) < sumDeficits(previous.deficitVector)) return true;
        if (closureStepIds.size() < previous.closureStepIds.size()) return true;
        if ((verifiedPostconditionBitmap & ~previous.verifiedPostconditionBitmap) != 0L) return true;
        return recoveryCursor > previous.recoveryCursor;
    }

    private static long sumDeficits(Map<UUID, Long> values) {
        long total = 0L;
        for (long value : values.values()) {
            try {
                total = RecoverySchema.checkedAdd(total, value, "fingerprint deficit total");
            } catch (ArithmeticException overflow) {
                return Long.MAX_VALUE;
            }
        }
        return total;
    }

    private static byte[] encode(
            String planHash,
            int resumeTarget,
            int frontier,
            int cursor,
            Map<UUID, Long> deficits,
            List<String> closure,
            long postconditions,
            Map<ResourceKey, Long> live,
            Map<UUID, WorldVerification> world
    ) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writeString(out, planHash);
            out.writeInt(resumeTarget);
            out.writeInt(frontier);
            out.writeInt(cursor);
            out.writeInt(deficits.size());
            for (Map.Entry<UUID, Long> entry : deficits.entrySet()) {
                writeUuid(out, entry.getKey());
                out.writeLong(entry.getValue());
            }
            out.writeInt(closure.size());
            for (String stepId : closure) writeString(out, stepId);
            out.writeLong(postconditions);
            out.writeInt(live.size());
            for (Map.Entry<ResourceKey, Long> entry : live.entrySet()) {
                ResourceKey key = entry.getKey();
                writeString(out, key.registryId());
                writeString(out, key.resourceId());
                writeString(out, key.componentFingerprint().toString());
                out.writeLong(entry.getValue());
            }
            out.writeInt(world.size());
            for (Map.Entry<UUID, WorldVerification> entry : world.entrySet()) {
                writeUuid(out, entry.getKey());
                out.writeByte(entry.getValue().ordinal());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory fingerprint encoding failed", impossible);
        }
    }

    private static Map<UUID, Long> sortedUuidLongMap(Map<UUID, Long> values, String field, int max) {
        Objects.requireNonNull(values, field);
        if (values.size() > max) throw new IllegalArgumentException(field + " count out of bounds");
        List<Map.Entry<UUID, Long>> ordered = new ArrayList<>(values.entrySet());
        ordered.sort(Comparator.comparing(entry -> entry.getKey().toString()));
        Map<UUID, Long> result = new LinkedHashMap<>();
        for (Map.Entry<UUID, Long> entry : ordered) {
            UUID id = RecoveryIds.require(entry.getKey(), field + " key");
            long units = RecoverySchema.requireUnits(Objects.requireNonNull(entry.getValue(), field + " value"), field);
            if (units == 0L) throw new IllegalArgumentException(field + " omits zero entries");
            result.put(id, units);
        }
        return Collections.unmodifiableMap(result);
    }

    private static List<String> sortedStepIds(List<String> values) {
        Objects.requireNonNull(values, "closureStepIds");
        if (values.size() > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("closure step count out of bounds");
        }
        ArrayList<String> result = new ArrayList<>(values.size());
        for (String value : values) result.add(RecoverySchema.requireStepId(value, "closureStepId"));
        result.sort(String::compareTo);
        if (result.stream().distinct().count() != result.size()) {
            throw new IllegalArgumentException("duplicate closure step");
        }
        return List.copyOf(result);
    }

    private static Map<ResourceKey, Long> sortedResourceLongMap(Map<ResourceKey, Long> values) {
        Objects.requireNonNull(values, "relevantLiveCounts");
        if (values.size() > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException("live count species out of bounds");
        }
        List<Map.Entry<ResourceKey, Long>> ordered = new ArrayList<>(values.entrySet());
        ordered.sort(Map.Entry.comparingByKey());
        Map<ResourceKey, Long> result = new LinkedHashMap<>();
        for (Map.Entry<ResourceKey, Long> entry : ordered) {
            result.put(Objects.requireNonNull(entry.getKey(), "live resource key"),
                    RecoverySchema.requireUnits(Objects.requireNonNull(entry.getValue(), "live units"), "live units"));
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<UUID, WorldVerification> sortedWorldMap(Map<UUID, WorldVerification> values) {
        Objects.requireNonNull(values, "worldVerification");
        if (values.size() > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("world verification count out of bounds");
        }
        List<Map.Entry<UUID, WorldVerification>> ordered = new ArrayList<>(values.entrySet());
        ordered.sort(Comparator.comparing(entry -> entry.getKey().toString()));
        Map<UUID, WorldVerification> result = new LinkedHashMap<>();
        for (Map.Entry<UUID, WorldVerification> entry : ordered) {
            result.put(RecoveryIds.require(entry.getKey(), "world effect id"),
                    Objects.requireNonNull(entry.getValue(), "world verification"));
        }
        return Collections.unmodifiableMap(result);
    }

    private static String sha256(byte[] value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte part : digest) result.append(String.format("%02x", part & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static void writeUuid(DataOutputStream out, UUID value) throws IOException {
        out.writeLong(value.getMostSignificantBits());
        out.writeLong(value.getLeastSignificantBits());
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    public enum WorldVerification { VERIFIED, MISSING, UNKNOWN, AMBIGUOUS }
}
