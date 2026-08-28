package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Namespace-neutral identity of one registry species. */
public record ResourceKey(
        String registryId,
        String resourceId,
        ComponentFingerprint componentFingerprint
) implements Comparable<ResourceKey> {

    public ResourceKey {
        registryId = RecoverySchema.requireNamespacedId(registryId, "registryId");
        resourceId = RecoverySchema.requireNamespacedId(resourceId, "resourceId");
        componentFingerprint = Objects.requireNonNull(componentFingerprint, "componentFingerprint");
    }

    public static ResourceKey simple(String registryId, String resourceId) {
        return new ResourceKey(registryId, resourceId, ComponentFingerprint.empty());
    }

    public int encodedSizeBytes() {
        return Integer.BYTES + registryId.getBytes(StandardCharsets.UTF_8).length
                + Integer.BYTES + resourceId.getBytes(StandardCharsets.UTF_8).length
                + componentFingerprint.encodedSizeBytes();
    }

    @Override
    public int compareTo(ResourceKey other) {
        int registry = registryId.compareTo(other.registryId);
        if (registry != 0) return registry;
        int resource = resourceId.compareTo(other.resourceId);
        if (resource != 0) return resource;
        return componentFingerprint.toString().compareTo(other.componentFingerprint.toString());
    }
}
