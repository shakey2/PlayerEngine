package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable exact-kind bridge registry. Duplicate ownership is always a startup error. */
public final class LiveTaskRecoveryBridgeRegistry {
    private final Map<String, LiveTaskRecoveryBridge> bridges;

    private LiveTaskRecoveryBridgeRegistry(Collection<? extends LiveTaskRecoveryBridge> values) {
        Objects.requireNonNull(values, "values");
        Map<String, LiveTaskRecoveryBridge> registered = new LinkedHashMap<>();
        for (LiveTaskRecoveryBridge bridge : values) {
            Objects.requireNonNull(bridge, "bridge");
            String kind = RecoverySchema.requireToken(bridge.stepKind(), "bridge step kind");
            if (registered.putIfAbsent(kind, bridge) != null) {
                throw new IllegalArgumentException("duplicate live-task recovery bridge: " + kind);
            }
        }
        bridges = Map.copyOf(registered);
    }

    public static LiveTaskRecoveryBridgeRegistry of(LiveTaskRecoveryBridge... bridges) {
        Objects.requireNonNull(bridges, "bridges");
        return new LiveTaskRecoveryBridgeRegistry(Arrays.asList(bridges));
    }

    public static LiveTaskRecoveryBridgeRegistry of(
            Collection<? extends LiveTaskRecoveryBridge> bridges) {
        return new LiveTaskRecoveryBridgeRegistry(bridges);
    }

    public Optional<LiveTaskRecoveryBridge> find(String stepKind) {
        return Optional.ofNullable(bridges.get(stepKind));
    }

    public Map<String, LiveTaskRecoveryBridge> entries() {
        return bridges;
    }
}
