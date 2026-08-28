package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Allowlisted, bounded component identity; never an arbitrary component/NBT dump. */
public record ComponentFingerprint(List<Entry> entries) {

    public ComponentFingerprint {
        Objects.requireNonNull(entries, "entries");
        if (entries.size() > RecoverySchema.MAX_COMPONENT_ENTRIES) {
            throw new IllegalArgumentException("too many component fingerprint entries");
        }
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(Entry::componentId));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).componentId().equals(sorted.get(i).componentId())) {
                throw new IllegalArgumentException("duplicate component fingerprint entry");
            }
        }
        int bytes = Integer.BYTES;
        for (Entry entry : sorted) {
            bytes = Math.addExact(bytes,
                    Integer.BYTES + entry.componentId().getBytes(StandardCharsets.UTF_8).length);
            bytes = Math.addExact(bytes,
                    Integer.BYTES + entry.valueDigest().getBytes(StandardCharsets.UTF_8).length);
        }
        if (bytes > RecoverySchema.MAX_COMPONENT_BYTES) {
            throw new IllegalArgumentException("component fingerprint encoded size out of bounds");
        }
        entries = List.copyOf(sorted);
    }

    public static ComponentFingerprint empty() {
        return new ComponentFingerprint(List.of());
    }

    public int encodedSizeBytes() {
        int bytes = Integer.BYTES;
        for (Entry entry : entries) {
            bytes = Math.addExact(bytes,
                    Integer.BYTES + entry.componentId().getBytes(StandardCharsets.UTF_8).length);
            bytes = Math.addExact(bytes,
                    Integer.BYTES + entry.valueDigest().getBytes(StandardCharsets.UTF_8).length);
        }
        return bytes;
    }

    public record Entry(String componentId, String valueDigest) {
        public Entry {
            componentId = RecoverySchema.requireNamespacedId(componentId, "componentId");
            valueDigest = RecoverySchema.requireSha256(valueDigest, "valueDigest");
        }
    }
}
