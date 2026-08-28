package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Closed finite selector model. Tags are accepted only with a frozen finite expansion. */
public sealed interface ResourceSelector permits ResourceSelector.Exact, ResourceSelector.Finite,
        ResourceSelector.Tag {

    List<ResourceKey> species();

    default boolean accepts(ResourceKey key) {
        return species().contains(Objects.requireNonNull(key, "key"));
    }

    default boolean isConcrete() {
        return species().size() == 1;
    }

    default int nestingDepth() {
        return this instanceof Tag ? 2 : 1;
    }

    default void requireBounded() {
        if (species().isEmpty() || species().size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("selector species count out of bounds");
        }
        if (nestingDepth() > RecoverySchema.MAX_SELECTOR_NESTING) {
            throw new IllegalArgumentException("selector nesting depth out of bounds");
        }
        int bytes = descriptorBytes();
        for (ResourceKey key : species()) bytes = Math.addExact(bytes, key.encodedSizeBytes());
        if (bytes > RecoverySchema.MAX_SELECTOR_BYTES) {
            throw new IllegalArgumentException("selector encoded size out of bounds");
        }
    }

    default int descriptorBytes() {
        return Integer.BYTES + 8 + Integer.BYTES;
    }

    static List<ResourceKey> intersection(ResourceSelector left, ResourceSelector right) {
        Objects.requireNonNull(left, "left");
        Objects.requireNonNull(right, "right");
        List<ResourceKey> result = new ArrayList<>();
        for (ResourceKey key : left.species()) {
            if (right.accepts(key)) result.add(key);
        }
        result.sort(Comparator.naturalOrder());
        return List.copyOf(result);
    }

    record Exact(ResourceKey key) implements ResourceSelector {
        public Exact { Objects.requireNonNull(key, "key"); }
        @Override public List<ResourceKey> species() { return List.of(key); }
        @Override public int descriptorBytes() { return Integer.BYTES + 5; }
    }

    record Finite(List<ResourceKey> species) implements ResourceSelector {
        public Finite {
            species = normalized(species, "finite selector");
            if (species.size() < 2) {
                throw new IllegalArgumentException("finite selector requires at least two species; use Exact");
            }
            requireSize(species);
        }
    }

    record Tag(
            String registryId,
            String tagId,
            List<ResourceKey> species,
            long resourceReloadEpoch,
            String semanticFingerprint
    ) implements ResourceSelector {
        public Tag {
            registryId = RecoverySchema.requireNamespacedId(registryId, "tag.registryId");
            tagId = RecoverySchema.requireNamespacedId(tagId, "tag.tagId");
            species = normalized(species, "tag expansion");
            requireSize(species);
            for (ResourceKey key : species) {
                if (!registryId.equals(key.registryId())) {
                    throw new IllegalArgumentException("tag expansion crosses registries");
                }
            }
            if (resourceReloadEpoch < 0L) {
                throw new IllegalArgumentException("resource reload epoch must be non-negative");
            }
            semanticFingerprint = RecoverySchema.requireSha256(semanticFingerprint, "tag fingerprint");
        }

        @Override public int descriptorBytes() {
            return Integer.BYTES + 3
                    + Integer.BYTES + registryId.getBytes(StandardCharsets.UTF_8).length
                    + Integer.BYTES + tagId.getBytes(StandardCharsets.UTF_8).length
                    + Long.BYTES
                    + Integer.BYTES + semanticFingerprint.length()
                    + Integer.BYTES;
        }
    }

    private static List<ResourceKey> normalized(List<ResourceKey> values, String field) {
        Objects.requireNonNull(values, field);
        List<ResourceKey> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        if (sorted.stream().distinct().count() != sorted.size()) {
            throw new IllegalArgumentException(field + " contains duplicate species");
        }
        return List.copyOf(sorted);
    }

    private static void requireSize(List<ResourceKey> values) {
        if (values.isEmpty() || values.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("selector species count out of bounds");
        }
    }
}
