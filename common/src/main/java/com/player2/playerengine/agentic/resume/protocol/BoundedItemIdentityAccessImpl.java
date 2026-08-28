package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ComponentFingerprint;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Pure default normalizer; platform code supplies only already-observed bounded component values. */
public final class BoundedItemIdentityAccessImpl implements BoundedItemIdentityAccess {
    private final Set<String> allowedComponentIds;

    public BoundedItemIdentityAccessImpl(Set<String> allowedComponentIds) {
        Objects.requireNonNull(allowedComponentIds, "allowedComponentIds");
        if (allowedComponentIds.size() > RecoverySchema.MAX_COMPONENT_ENTRIES) {
            throw new IllegalArgumentException("component allowlist too large");
        }
        for (String id : allowedComponentIds) RecoverySchema.requireNamespacedId(id, "component allowlist id");
        this.allowedComponentIds = Set.copyOf(allowedComponentIds);
    }

    @Override
    public ResourceKey identify(String registryId, String resourceId, Map<String, String> observedComponents) {
        Objects.requireNonNull(observedComponents, "observedComponents");
        if (observedComponents.size() > RecoverySchema.MAX_COMPONENT_ENTRIES) {
            throw new IllegalArgumentException("too many observed components");
        }
        List<ComponentFingerprint.Entry> entries = new ArrayList<>();
        for (Map.Entry<String, String> entry : observedComponents.entrySet()) {
            String id = RecoverySchema.requireNamespacedId(entry.getKey(), "component id");
            if (!allowedComponentIds.contains(id)) {
                throw new IllegalArgumentException("opaque or unallowlisted component");
            }
            String value = Objects.requireNonNull(entry.getValue(), "component value");
            RecoverySchema.requireUtf8Bytes(value, 256, "component value");
            entries.add(new ComponentFingerprint.Entry(id, sha256(value)));
        }
        return new ResourceKey(registryId, resourceId, new ComponentFingerprint(entries));
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) hex.append(String.format("%02x", b & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
