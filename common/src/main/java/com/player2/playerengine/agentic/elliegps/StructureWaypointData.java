package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Bounded, versioned identity and lifecycle payload for a saved schematic structure.
 *
 * <p>The payload deliberately stores the catalog revision and both semantic and oriented
 * fingerprints.  A description is display/retrieval evidence only; it is never used as blueprint
 * authority.  Unknown members of a supported payload are retained so a later schema can round-trip
 * them without silently rewriting data it does not understand.  A future data version is retained
 * as an opaque object and is not eligible for mutation or indexing.</p>
 */
public final class StructureWaypointData {

    public static final int DATA_VERSION = 1;
    public static final int MAX_DESCRIPTION_CODE_POINTS = 160;
    public static final int MAX_CANONICAL_NAME_CODE_POINTS = 96;
    public static final int MAX_KEY_CHARS = 128;
    public static final int MAX_REASON_CHARS = 64;
    public static final int MAX_DIMENSION = 64;
    public static final int MAX_LOGICAL_UNITS = 65_536;
    public static final int MAX_COORDINATE = 30_000_000;

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern CATALOG_ID = Pattern.compile("[A-Za-z0-9_./:-]{1,128}");

    private final int dataVersion;
    private final String catalogId;
    private final int semanticRevision;
    private final String semanticFingerprintSha256;
    private final String orientedFingerprintSha256;
    private final String canonicalNameSnapshot;
    private final String playerNameKeySnapshot;
    private final String shortDescriptionSnapshot;
    private final String shortDescriptionKeySnapshot;
    private final String lastOperationId;
    private final OperationMode operationMode;
    private final Activity activity;
    private final int[] origin;
    private final int[] navigationAnchor;
    private final int[] boundsMin;
    private final int[] boundsMax;
    private final int[] dimensions;
    private final String cardinalRotation;
    private final int plannedLogicalUnitCount;
    private final int lastVerifiedCompleteUnitCount;
    private final long lastVerifiedGameTime;
    private final String lastObservedFingerprintSha256;
    private final String boundedTerminalReasonCode;
    private final JsonObject extras;
    private final JsonObject unsupportedRawSource;

    public StructureWaypointData(
            String catalogId,
            int semanticRevision,
            String semanticFingerprintSha256,
            String orientedFingerprintSha256,
            String canonicalNameSnapshot,
            String playerNameKeySnapshot,
            String shortDescriptionSnapshot,
            String shortDescriptionKeySnapshot,
            String lastOperationId,
            OperationMode operationMode,
            Activity activity,
            int[] origin,
            int[] navigationAnchor,
            int[] boundsMin,
            int[] boundsMax,
            int[] dimensions,
            String cardinalRotation,
            int plannedLogicalUnitCount,
            int lastVerifiedCompleteUnitCount,
            long lastVerifiedGameTime,
            String lastObservedFingerprintSha256,
            String boundedTerminalReasonCode) {
        this(
                DATA_VERSION,
                catalogId,
                semanticRevision,
                semanticFingerprintSha256,
                orientedFingerprintSha256,
                canonicalNameSnapshot,
                playerNameKeySnapshot,
                shortDescriptionSnapshot,
                shortDescriptionKeySnapshot,
                lastOperationId,
                operationMode,
                activity,
                origin,
                navigationAnchor,
                boundsMin,
                boundsMax,
                dimensions,
                cardinalRotation,
                plannedLogicalUnitCount,
                lastVerifiedCompleteUnitCount,
                lastVerifiedGameTime,
                lastObservedFingerprintSha256,
                boundedTerminalReasonCode,
                null,
                null,
                true);
    }

    private StructureWaypointData(
            int dataVersion,
            String catalogId,
            int semanticRevision,
            String semanticFingerprintSha256,
            String orientedFingerprintSha256,
            String canonicalNameSnapshot,
            String playerNameKeySnapshot,
            String shortDescriptionSnapshot,
            String shortDescriptionKeySnapshot,
            String lastOperationId,
            OperationMode operationMode,
            Activity activity,
            int[] origin,
            int[] navigationAnchor,
            int[] boundsMin,
            int[] boundsMax,
            int[] dimensions,
            String cardinalRotation,
            int plannedLogicalUnitCount,
            int lastVerifiedCompleteUnitCount,
            long lastVerifiedGameTime,
            String lastObservedFingerprintSha256,
            String boundedTerminalReasonCode,
            JsonObject extras,
            JsonObject unsupportedRawSource,
            boolean validate) {
        this.dataVersion = dataVersion;
        this.catalogId = checkedCatalogId(catalogId);
        if (semanticRevision < 1 || semanticRevision > 1_000_000) {
            throw new IllegalArgumentException("semantic revision is out of bounds");
        }
        this.semanticRevision = semanticRevision;
        this.semanticFingerprintSha256 = checkedHash(semanticFingerprintSha256, "semanticFingerprintSha256");
        this.orientedFingerprintSha256 = checkedHash(orientedFingerprintSha256, "orientedFingerprintSha256");
        this.canonicalNameSnapshot = checkedText(canonicalNameSnapshot, MAX_CANONICAL_NAME_CODE_POINTS,
                "canonicalNameSnapshot");
        this.playerNameKeySnapshot = checkedKey(playerNameKeySnapshot, "playerNameKeySnapshot");
        this.shortDescriptionSnapshot = checkedText(shortDescriptionSnapshot, MAX_DESCRIPTION_CODE_POINTS,
                "shortDescriptionSnapshot");
        this.shortDescriptionKeySnapshot = checkedKey(shortDescriptionKeySnapshot, "shortDescriptionKeySnapshot");
        this.lastOperationId = checkedToken(lastOperationId, "lastOperationId");
        this.operationMode = Objects.requireNonNull(operationMode, "operationMode");
        this.activity = Objects.requireNonNull(activity, "activity");
        this.origin = coordinates(origin, "origin");
        this.navigationAnchor = coordinates(navigationAnchor, "navigationAnchor");
        this.boundsMin = coordinates(boundsMin, "boundsMin");
        this.boundsMax = coordinates(boundsMax, "boundsMax");
        this.dimensions = dimensions(dimensions);
        this.cardinalRotation = checkedRotation(cardinalRotation);
        if (plannedLogicalUnitCount < 1 || plannedLogicalUnitCount > MAX_LOGICAL_UNITS) {
            throw new IllegalArgumentException("planned logical-unit count out of bounds");
        }
        if (lastVerifiedCompleteUnitCount < 0 || lastVerifiedCompleteUnitCount > plannedLogicalUnitCount) {
            throw new IllegalArgumentException("verified logical-unit count out of bounds");
        }
        if (lastVerifiedGameTime < 0L) {
            throw new IllegalArgumentException("last verified game time cannot be negative");
        }
        this.plannedLogicalUnitCount = plannedLogicalUnitCount;
        this.lastVerifiedCompleteUnitCount = lastVerifiedCompleteUnitCount;
        this.lastVerifiedGameTime = lastVerifiedGameTime;
        this.lastObservedFingerprintSha256 = checkedHash(lastObservedFingerprintSha256,
                "lastObservedFingerprintSha256");
        this.boundedTerminalReasonCode = checkedReason(boundedTerminalReasonCode);
        if (validate) {
            for (int i = 0; i < 3; i++) {
                if (boundsMax[i] < boundsMin[i]) {
                    throw new IllegalArgumentException("structure bounds are inverted");
                }
            }
            long cells = (long) dimensions[0] * dimensions[1] * dimensions[2];
            if (cells < 1L || cells > MAX_LOGICAL_UNITS) {
                throw new IllegalArgumentException("structure dimensions exceed the bounded contract");
            }
            long boundedWidth = (long) boundsMax[0] - boundsMin[0] + 1L;
            long boundedHeight = (long) boundsMax[1] - boundsMin[1] + 1L;
            long boundedDepth = (long) boundsMax[2] - boundsMin[2] + 1L;
            if (boundedWidth != dimensions[0]
                    || boundedHeight != dimensions[1]
                    || boundedDepth != dimensions[2]) {
                throw new IllegalArgumentException("structure bounds do not match dimensions");
            }
        }
        this.extras = extras == null ? new JsonObject() : extras.deepCopy();
        this.unsupportedRawSource = unsupportedRawSource == null ? null : unsupportedRawSource.deepCopy();
    }

    /** Creates a current payload while retaining unknown members from a prior supported record. */
    static StructureWaypointData current(
            StructureWaypointData prior,
            String shortDescriptionSnapshot,
            String shortDescriptionKeySnapshot,
            String lastOperationId,
            OperationMode operationMode,
            Activity activity,
            int lastVerifiedCompleteUnitCount,
            long lastVerifiedGameTime,
            String lastObservedFingerprintSha256,
            String boundedTerminalReasonCode) {
        Objects.requireNonNull(prior, "prior");
        return new StructureWaypointData(
                DATA_VERSION,
                prior.catalogId,
                prior.semanticRevision,
                prior.semanticFingerprintSha256,
                prior.orientedFingerprintSha256,
                prior.canonicalNameSnapshot,
                prior.playerNameKeySnapshot,
                shortDescriptionSnapshot,
                shortDescriptionKeySnapshot,
                lastOperationId,
                operationMode,
                activity,
                prior.origin,
                prior.navigationAnchor,
                prior.boundsMin,
                prior.boundsMax,
                prior.dimensions,
                prior.cardinalRotation,
                prior.plannedLogicalUnitCount,
                lastVerifiedCompleteUnitCount,
                lastVerifiedGameTime,
                lastObservedFingerprintSha256,
                boundedTerminalReasonCode,
                prior.extras,
                null,
                true);
    }

    public int dataVersion() { return dataVersion; }
    public String catalogId() { return catalogId; }
    public int semanticRevision() { return semanticRevision; }
    public String semanticFingerprintSha256() { return semanticFingerprintSha256; }
    public String orientedFingerprintSha256() { return orientedFingerprintSha256; }
    public String canonicalNameSnapshot() { return canonicalNameSnapshot; }
    public String playerNameKeySnapshot() { return playerNameKeySnapshot; }
    public String shortDescriptionSnapshot() { return shortDescriptionSnapshot; }
    public String shortDescriptionKeySnapshot() { return shortDescriptionKeySnapshot; }
    public String lastOperationId() { return lastOperationId; }
    public OperationMode operationMode() { return operationMode; }
    public Activity activity() { return activity; }
    public int[] origin() { return origin.clone(); }
    public int[] navigationAnchor() { return navigationAnchor.clone(); }
    public int[] boundsMin() { return boundsMin.clone(); }
    public int[] boundsMax() { return boundsMax.clone(); }
    public int[] dimensions() { return dimensions.clone(); }
    public String cardinalRotation() { return cardinalRotation; }
    public int plannedLogicalUnitCount() { return plannedLogicalUnitCount; }
    public int lastVerifiedCompleteUnitCount() { return lastVerifiedCompleteUnitCount; }
    public long lastVerifiedGameTime() { return lastVerifiedGameTime; }
    public String lastObservedFingerprintSha256() { return lastObservedFingerprintSha256; }
    public String boundedTerminalReasonCode() { return boundedTerminalReasonCode; }
    public JsonObject extras() { return extras.deepCopy(); }
    public boolean isSupportedVersion() { return dataVersion == DATA_VERSION && unsupportedRawSource == null; }

    /** Immutable identity fence used by the two guarded same-ID lifecycle transitions. */
    public boolean sameImmutableIdentity(StructureWaypointData other) {
        return other != null
                && catalogId.equals(other.catalogId)
                && semanticRevision == other.semanticRevision
                && semanticFingerprintSha256.equals(other.semanticFingerprintSha256)
                && orientedFingerprintSha256.equals(other.orientedFingerprintSha256)
                && canonicalNameSnapshot.equals(other.canonicalNameSnapshot)
                && playerNameKeySnapshot.equals(other.playerNameKeySnapshot)
                && java.util.Arrays.equals(origin, other.origin)
                && java.util.Arrays.equals(navigationAnchor, other.navigationAnchor)
                && java.util.Arrays.equals(boundsMin, other.boundsMin)
                && java.util.Arrays.equals(boundsMax, other.boundsMax)
                && java.util.Arrays.equals(dimensions, other.dimensions)
                && cardinalRotation.equals(other.cardinalRotation)
                && plannedLogicalUnitCount == other.plannedLogicalUnitCount;
    }

    public JsonObject toJson() {
        if (!isSupportedVersion() && unsupportedRawSource != null) return unsupportedRawSource.deepCopy();
        JsonObject out = extras.deepCopy();
        out.addProperty("dataVersion", dataVersion);
        out.addProperty("catalogId", catalogId);
        out.addProperty("semanticRevision", semanticRevision);
        out.addProperty("semanticFingerprintSha256", semanticFingerprintSha256);
        out.addProperty("orientedFingerprintSha256", orientedFingerprintSha256);
        out.addProperty("canonicalNameSnapshot", canonicalNameSnapshot);
        out.addProperty("playerNameKeySnapshot", playerNameKeySnapshot);
        out.addProperty("shortDescriptionSnapshot", shortDescriptionSnapshot);
        out.addProperty("shortDescriptionKeySnapshot", shortDescriptionKeySnapshot);
        out.addProperty("lastOperationId", lastOperationId);
        out.addProperty("operationMode", operationMode.name());
        out.addProperty("activity", activity.name());
        addCoordinates(out, "origin", origin);
        addCoordinates(out, "navigationAnchor", navigationAnchor);
        addCoordinates(out, "boundsMin", boundsMin);
        addCoordinates(out, "boundsMax", boundsMax);
        addCoordinates(out, "dimensions", dimensions);
        out.addProperty("cardinalRotation", cardinalRotation);
        out.addProperty("plannedLogicalUnitCount", plannedLogicalUnitCount);
        out.addProperty("lastVerifiedCompleteUnitCount", lastVerifiedCompleteUnitCount);
        out.addProperty("lastVerifiedGameTime", lastVerifiedGameTime);
        out.addProperty("lastObservedFingerprintSha256", lastObservedFingerprintSha256);
        out.addProperty("boundedTerminalReasonCode", boundedTerminalReasonCode);
        return out;
    }

    public StructureWaypointData copy() { return fromJson(toJson()); }

    public static StructureWaypointData fromJson(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("structure waypoint data must be a JSON object");
        }
        JsonObject source = element.getAsJsonObject().deepCopy();
        int version = requiredInt(source, "dataVersion");
        if (version != DATA_VERSION) {
            return opaque(source, version);
        }
        JsonObject extras = source.deepCopy();
        String[] known = {
                "dataVersion", "catalogId", "semanticRevision", "semanticFingerprintSha256",
                "orientedFingerprintSha256", "canonicalNameSnapshot", "playerNameKeySnapshot",
                "shortDescriptionSnapshot", "shortDescriptionKeySnapshot", "lastOperationId",
                "operationMode", "activity", "origin", "navigationAnchor", "boundsMin", "boundsMax",
                "dimensions", "cardinalRotation", "plannedLogicalUnitCount",
                "lastVerifiedCompleteUnitCount", "lastVerifiedGameTime", "lastObservedFingerprintSha256",
                "boundedTerminalReasonCode"};
        for (String field : known) extras.remove(field);
        return new StructureWaypointData(
                version,
                requiredString(source, "catalogId"),
                requiredInt(source, "semanticRevision"),
                requiredString(source, "semanticFingerprintSha256"),
                requiredString(source, "orientedFingerprintSha256"),
                requiredString(source, "canonicalNameSnapshot"),
                requiredString(source, "playerNameKeySnapshot"),
                requiredString(source, "shortDescriptionSnapshot"),
                requiredString(source, "shortDescriptionKeySnapshot"),
                requiredString(source, "lastOperationId"),
                enumValue(OperationMode.class, source, "operationMode"),
                enumValue(Activity.class, source, "activity"),
                requiredCoordinates(source, "origin"),
                requiredCoordinates(source, "navigationAnchor"),
                requiredCoordinates(source, "boundsMin"),
                requiredCoordinates(source, "boundsMax"),
                requiredCoordinates(source, "dimensions"),
                requiredString(source, "cardinalRotation"),
                requiredInt(source, "plannedLogicalUnitCount"),
                requiredInt(source, "lastVerifiedCompleteUnitCount"),
                requiredLong(source, "lastVerifiedGameTime"),
                requiredString(source, "lastObservedFingerprintSha256"),
                requiredString(source, "boundedTerminalReasonCode"),
                extras,
                null,
                true);
    }

    private static StructureWaypointData opaque(JsonObject source, int version) {
        return new StructureWaypointData(
                version, "future:structure", 1, zeroHash(), zeroHash(), "future structure",
                "label.playerengine.future_structure", "Future structure data",
                "label.playerengine.future_structure.description", "future", OperationMode.NEW_BUILD,
                Activity.INTERRUPTED, new int[] {0, 0, 0}, new int[] {0, 0, 0},
                new int[] {0, 0, 0}, new int[] {0, 0, 0}, new int[] {1, 1, 1}, "NORTH", 1, 0, 0L,
                zeroHash(), "future_data", new JsonObject(), source, false);
    }

    private static String zeroHash() { return "0000000000000000000000000000000000000000000000000000000000000000"; }

    private static int[] coordinates(int[] value, String field) {
        Objects.requireNonNull(value, field);
        if (value.length != 3) throw new IllegalArgumentException(field + " must contain exactly three coordinates");
        for (int coordinate : value) {
            if (Math.abs((long) coordinate) > MAX_COORDINATE) {
                throw new IllegalArgumentException(field + " coordinate is out of bounds");
            }
        }
        return value.clone();
    }

    private static int[] dimensions(int[] value) {
        int[] checked = coordinates(value, "dimensions");
        for (int coordinate : checked) {
            if (coordinate < 1 || coordinate > MAX_DIMENSION) throw new IllegalArgumentException("dimension out of bounds");
        }
        return checked;
    }

    private static String checkedHash(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!SHA256.matcher(value).matches()) throw new IllegalArgumentException(field + " must be a lowercase SHA-256 digest");
        return value;
    }

    private static String checkedToken(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!TOKEN.matcher(value).matches()) throw new IllegalArgumentException(field + " contains unsupported characters");
        return value;
    }

    private static String checkedCatalogId(String value) {
        Objects.requireNonNull(value, "catalogId");
        if (!CATALOG_ID.matcher(value).matches()) {
            throw new IllegalArgumentException("catalogId contains unsupported characters");
        }
        return value;
    }

    private static String checkedKey(String value, String field) {
        return checkedToken(value, field);
    }

    private static String checkedReason(String value) {
        Objects.requireNonNull(value, "boundedTerminalReasonCode");
        if (value.length() > MAX_REASON_CHARS || !TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException("bounded terminal reason is out of bounds");
        }
        return value;
    }

    private static String checkedRotation(String value) {
        Objects.requireNonNull(value, "cardinalRotation");
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "N", "NORTH" -> "NORTH";
            case "E", "EAST" -> "EAST";
            case "S", "SOUTH" -> "SOUTH";
            case "W", "WEST" -> "WEST";
            default -> throw new IllegalArgumentException("cardinal rotation must be cardinal");
        };
    }

    private static String checkedText(String value, int maxCodePoints, String field) {
        Objects.requireNonNull(value, field);
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC);
        if (normalized.isBlank() || normalized.codePointCount(0, normalized.length()) > maxCodePoints) {
            throw new IllegalArgumentException(field + " is blank or exceeds its cap");
        }
        return normalized;
    }

    private static int requiredInt(JsonObject object, String field) {
        try { return object.get(field).getAsInt(); }
        catch (RuntimeException failure) { throw new IllegalArgumentException("missing/invalid structure field: " + field); }
    }

    private static long requiredLong(JsonObject object, String field) {
        try { return object.get(field).getAsLong(); }
        catch (RuntimeException failure) { throw new IllegalArgumentException("missing/invalid structure field: " + field); }
    }

    private static String requiredString(JsonObject object, String field) {
        try { return object.get(field).getAsString(); }
        catch (RuntimeException failure) { throw new IllegalArgumentException("missing/invalid structure field: " + field); }
    }

    private static int[] requiredCoordinates(JsonObject object, String field) {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonArray() || element.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("missing/invalid structure coordinates: " + field);
        }
        int[] result = new int[3];
        try {
            for (int i = 0; i < 3; i++) result[i] = element.getAsJsonArray().get(i).getAsInt();
            return result;
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("invalid structure coordinates: " + field);
        }
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, JsonObject object, String field) {
        try { return Enum.valueOf(type, object.get(field).getAsString()); }
        catch (RuntimeException failure) { throw new IllegalArgumentException("invalid structure enum: " + field); }
    }

    private static void addCoordinates(JsonObject object, String field, int[] value) {
        JsonArray array = new JsonArray();
        for (int coordinate : value) array.add(coordinate);
        object.add(field, array);
    }

    public enum OperationMode { NEW_BUILD, MANUAL_REPAIR }

    public enum Activity { ACTIVE, INTERRUPTED, FAILED, CANCELLED, COMMIT_PENDING, COMPLETE }
}
