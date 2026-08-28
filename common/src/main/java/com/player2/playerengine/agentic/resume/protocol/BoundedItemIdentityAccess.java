package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ResourceKey;
import java.util.Map;

/** Narrow version access seam for normalizing allowlisted item components. */
public interface BoundedItemIdentityAccess {
    ResourceKey identify(String registryId, String resourceId, Map<String, String> observedComponents);
}
