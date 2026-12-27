package com.player2.playerengine.schematics;

import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.CardinalRotation;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Dimensions;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Point;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprintValidator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** One fully reviewed immutable catalog row and its already-decoded launch-authority blueprint. */
public final class SchematicCatalogEntry {
    public enum Availability {
        BUILD_AND_REPAIR,
        REPAIR_ONLY
    }

    public record RevisionKey(
            String schematicId, int semanticRevision, String semanticFingerprintSha256) {
        public RevisionKey {
            schematicId = identifier(schematicId, "schematicId");
            if (semanticRevision <= 0) {
                throw new IllegalArgumentException("semanticRevision must be positive");
            }
            semanticFingerprintSha256 = sha256(
                    semanticFingerprintSha256, "semanticFingerprintSha256");
        }

        public String stableId() {
            return schematicId + "@" + semanticRevision + ":" + semanticFingerprintSha256;
        }
    }

    public record ShortDescriptions(String inProgress, String completed) {
        public ShortDescriptions {
            inProgress = prose(inProgress, "in-progress short description");
            completed = prose(completed, "completed short description");
        }
    }

    public record ShortDescriptionKeys(String inProgress, String completed) {
        public ShortDescriptionKeys {
            inProgress = translationKey(inProgress, "in-progress short-description key");
            completed = translationKey(completed, "completed short-description key");
        }
    }

    private final String schematicId;
    private final String familyId;
    private final String variantId;
    private final boolean defaultVariant;
    private final int semanticRevision;
    private final Availability availability;
    private final String canonicalName;
    private final String playerNameKey;
    private final String description;
    private final ShortDescriptions shortDescriptions;
    private final ShortDescriptionKeys shortDescriptionKeys;
    private final Dimensions dimensions;
    private final String front;
    private final Point navigationAnchor;
    private final List<Point> requiredAirCells;
    private final List<Point> actionClearanceCells;
    private final String resource;
    private final String payloadSha256;
    private final List<String> aliases;
    private final List<String> nonIntents;
    private final List<String> confusables;
    private final List<String> contentFacts;
    private final String semanticFingerprintSha256;
    private final Set<CardinalRotation> allowedRotations;
    private final SchematicBlueprint blueprint;
    private final RevisionKey revisionKey;
    private final Set<String> normalizedPositiveTerms;

    public SchematicCatalogEntry(
            String schematicId,
            String familyId,
            String variantId,
            boolean defaultVariant,
            int semanticRevision,
            Availability availability,
            String canonicalName,
            String playerNameKey,
            String description,
            ShortDescriptions shortDescriptions,
            ShortDescriptionKeys shortDescriptionKeys,
            Dimensions dimensions,
            String front,
            Point navigationAnchor,
            List<Point> requiredAirCells,
            List<Point> actionClearanceCells,
            String resource,
            String payloadSha256,
            List<String> aliases,
            List<String> nonIntents,
            List<String> confusables,
            List<String> contentFacts,
            String semanticFingerprintSha256,
            Set<CardinalRotation> allowedRotations,
            SchematicBlueprint blueprint) {
        this.schematicId = identifier(schematicId, "schematicId");
        this.familyId = identifier(familyId, "familyId");
        this.variantId = identifier(variantId, "variantId");
        this.defaultVariant = defaultVariant;
        if (semanticRevision <= 0) {
            throw new IllegalArgumentException("semanticRevision must be positive");
        }
        this.semanticRevision = semanticRevision;
        this.availability = Objects.requireNonNull(availability, "availability");
        this.canonicalName = prose(canonicalName, "canonicalName");
        this.playerNameKey = translationKey(playerNameKey, "playerNameKey");
        this.description = prose(description, "description");
        this.shortDescriptions = Objects.requireNonNull(shortDescriptions, "shortDescriptions");
        this.shortDescriptionKeys = Objects.requireNonNull(shortDescriptionKeys, "shortDescriptionKeys");
        this.dimensions = Objects.requireNonNull(dimensions, "dimensions");
        this.front = front(front);
        this.navigationAnchor = Objects.requireNonNull(navigationAnchor, "navigationAnchor");
        this.requiredAirCells = immutablePoints(requiredAirCells);
        this.actionClearanceCells = immutablePoints(actionClearanceCells);
        this.resource = resource(resource);
        this.payloadSha256 = sha256(payloadSha256, "payloadSha256");
        this.aliases = uniqueProse(aliases, "alias");
        this.nonIntents = uniqueProse(nonIntents, "non-intent");
        this.confusables = uniqueProse(confusables, "confusable");
        this.contentFacts = uniqueProse(contentFacts, "content fact");
        this.semanticFingerprintSha256 = sha256(
                semanticFingerprintSha256, "semanticFingerprintSha256");
        if (allowedRotations == null || allowedRotations.isEmpty()) {
            throw new IllegalArgumentException("allowedRotations is empty");
        }
        this.allowedRotations = Collections.unmodifiableSet(EnumSet.copyOf(allowedRotations));
        this.blueprint = SchematicBlueprintValidator.requireValid(
                Objects.requireNonNull(blueprint, "blueprint"));

        if (!dimensions.equals(blueprint.dimensions())
                || !navigationAnchor.equals(blueprint.navigationAnchor())
                || !this.requiredAirCells.equals(blueprint.requiredAirCells())
                || !this.actionClearanceCells.equals(blueprint.actionClearanceCells())) {
            throw new IllegalArgumentException("manifest geometry does not match decoded blueprint");
        }
        validateReviewedGeometry(blueprint, navigationAnchor,
                this.requiredAirCells, this.actionClearanceCells);
        String actualFingerprint = SchematicBlueprintCodec.semanticFingerprintSha256(blueprint);
        if (!this.semanticFingerprintSha256.equals(actualFingerprint)) {
            throw new IllegalArgumentException("manifest semantic fingerprint mismatch");
        }
        this.revisionKey = new RevisionKey(
                this.schematicId, this.semanticRevision, this.semanticFingerprintSha256);

        LinkedHashSet<String> positives = new LinkedHashSet<>();
        positives.add(normalizedMatchText(this.canonicalName));
        for (String alias : this.aliases) {
            positives.add(normalizedMatchText(alias));
        }
        this.normalizedPositiveTerms = Collections.unmodifiableSet(positives);
    }

    private static void validateReviewedGeometry(
            SchematicBlueprint blueprint,
            Point navigationAnchor,
            List<Point> requiredAir,
            List<Point> clearance) {
        if (blueprint.cells().isEmpty()
                || !requiredAir.contains(navigationAnchor)
                || !clearance.contains(navigationAnchor)) {
            throw new IllegalArgumentException("reviewed navigation geometry is incomplete");
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (SchematicBlueprint.Cell cell : blueprint.cells()) {
            minX = Math.min(minX, cell.position().x());
            minY = Math.min(minY, cell.position().y());
            minZ = Math.min(minZ, cell.position().z());
            maxX = Math.max(maxX, cell.position().x());
            maxY = Math.max(maxY, cell.position().y());
            maxZ = Math.max(maxZ, cell.position().z());
            boolean reachable = false;
            for (Point action : clearance) {
                long dx = (long) cell.position().x() - action.x();
                long dy = (long) cell.position().y() - action.y();
                long dz = (long) cell.position().z() - action.z();
                if (dx * dx + dy * dy + dz * dz <= 20L) {
                    reachable = true;
                    break;
                }
            }
            if (!reachable) {
                throw new IllegalArgumentException("reviewed cell lacks a normal-reach action target");
            }
        }
        ArrayList<Point> reviewedPoints = new ArrayList<>(requiredAir.size() + clearance.size());
        reviewedPoints.addAll(requiredAir);
        reviewedPoints.addAll(clearance);
        for (Point point : reviewedPoints) {
            if (point.x() < minX - 1 || point.x() > maxX + 1
                    || point.y() < minY || point.y() > maxY + 1
                    || point.z() < minZ - 1 || point.z() > maxZ + 1) {
                throw new IllegalArgumentException("reviewed geometry escapes bounded envelope");
            }
        }
    }

    public String schematicId() { return schematicId; }
    public String familyId() { return familyId; }
    public String variantId() { return variantId; }
    public boolean defaultVariant() { return defaultVariant; }
    public int semanticRevision() { return semanticRevision; }
    public Availability availability() { return availability; }
    public String canonicalName() { return canonicalName; }
    public String playerNameKey() { return playerNameKey; }
    public String description() { return description; }
    public ShortDescriptions shortDescriptions() { return shortDescriptions; }
    public ShortDescriptionKeys shortDescriptionKeys() { return shortDescriptionKeys; }
    public Dimensions dimensions() { return dimensions; }
    public String front() { return front; }
    public Point navigationAnchor() { return navigationAnchor; }
    public List<Point> requiredAirCells() { return requiredAirCells; }
    public List<Point> actionClearanceCells() { return actionClearanceCells; }
    public String resource() { return resource; }
    public String payloadSha256() { return payloadSha256; }
    public List<String> aliases() { return aliases; }
    public List<String> nonIntents() { return nonIntents; }
    public List<String> confusables() { return confusables; }
    public List<String> contentFacts() { return contentFacts; }
    public String semanticFingerprintSha256() { return semanticFingerprintSha256; }
    public Set<CardinalRotation> allowedRotations() { return allowedRotations; }
    public SchematicBlueprint blueprint() { return blueprint; }
    public RevisionKey revisionKey() { return revisionKey; }

    public boolean availableForNewBuild() {
        return availability == Availability.BUILD_AND_REPAIR;
    }

    public boolean exactPositiveMatch(String request) {
        return normalizedPositiveTerms.contains(normalizedMatchText(request));
    }

    public boolean exactNegativeOrConfusableMatch(String request) {
        String normalized = normalizedMatchText(request);
        return containsNormalized(nonIntents, normalized) || containsNormalized(confusables, normalized);
    }

    public Set<String> normalizedPositiveTerms() {
        return normalizedPositiveTerms;
    }

    private static boolean containsNormalized(List<String> values, String sought) {
        for (String value : values) {
            if (normalizedMatchText(value).equals(sought)) {
                return true;
            }
        }
        return false;
    }

    public static String normalizedMatchText(String value) {
        if (value == null) {
            return "";
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder();
        boolean pendingSpace = false;
        for (int offset = 0; offset < normalized.length();) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isLetterOrDigit(codePoint)) {
                if (pendingSpace && !result.isEmpty()) result.append(' ');
                result.appendCodePoint(codePoint);
                pendingSpace = false;
            } else {
                pendingSpace = !result.isEmpty();
            }
        }
        return result.toString();
    }

    private static List<Point> immutablePoints(List<Point> values) {
        if (values == null || values.isEmpty()) return List.of();
        return List.copyOf(values);
    }

    private static List<String> uniqueProse(List<String> values, String label) {
        if (values == null || values.isEmpty()) return List.of();
        ArrayList<String> copy = new ArrayList<>(values.size());
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            String safe = prose(value, label);
            if (!normalized.add(normalizedMatchText(safe))) {
                throw new IllegalArgumentException("duplicate normalized " + label);
            }
            copy.add(safe);
        }
        return List.copyOf(copy);
    }

    private static String identifier(String value, String label) {
        String normalized = required(value, label).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9_.-]+(?:/[a-z0-9_.-]+)*")) {
            throw new IllegalArgumentException("invalid " + label);
        }
        return normalized;
    }

    private static String translationKey(String value, String label) {
        String normalized = required(value, label);
        if (!normalized.matches("[a-z0-9_.-]+")) {
            throw new IllegalArgumentException("invalid " + label);
        }
        return normalized;
    }

    private static String resource(String value) {
        String normalized = required(value, "resource").toLowerCase(Locale.ROOT);
        if (!normalized.matches("playerengine:[a-z0-9_./-]+")) {
            throw new IllegalArgumentException("resource must be inside the playerengine namespace");
        }
        return normalized;
    }

    private static String front(String value) {
        String normalized = required(value, "front").toUpperCase(Locale.ROOT);
        if (!Set.of("+X", "-X", "+Z", "-Z").contains(normalized)) {
            throw new IllegalArgumentException("front must be cardinal");
        }
        return normalized;
    }

    private static String sha256(String value, String label) {
        String normalized = required(value, label).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid " + label);
        }
        return normalized;
    }

    private static String prose(String value, String label) {
        String normalized = required(value, label).replaceAll("\\s+", " ");
        if (normalized.length() > 512) {
            throw new IllegalArgumentException(label + " is too long");
        }
        return normalized;
    }

    private static String required(String value, String label) {
        if (value == null) throw new IllegalArgumentException(label + " is required");
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip();
        if (normalized.isEmpty()) throw new IllegalArgumentException(label + " is blank");
        return normalized;
    }
}
