package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Immutable closed protocol registry used by contract eligibility checks. */
public final class RecoveryProtocolRegistry {

    public static final String TYPED_CHECKPOINT_CODEC_ID = "playerengine:typed_checkpoint";
    public static final String LIVE_RECONCILER_ID = "playerengine:live_reconciler";
    public static final String INITIAL_STOCK_PROVIDER_ID = "playerengine:initial_stock_provider";

    private final Map<String, RecoveryProtocol> protocols;

    private RecoveryProtocolRegistry(Map<String, RecoveryProtocol> protocols) {
        this.protocols = Collections.unmodifiableMap(new LinkedHashMap<>(protocols));
    }

    public static Builder builder() { return new Builder(); }

    public static RecoveryProtocolRegistry standard() {
        return builder()
                .register(new RegistryResourceIdentityCodec())
                .register(new InventoryCustodyRecoveryProtocol())
                .register(new ContainerTransferRecoveryProtocol())
                .register(new RecipeTransformRecoveryProtocol())
                .register(new BlockHarvestRecoveryProtocol())
                .register(new ItemPickupRecoveryProtocol())
                .register(new BlockStateEffectRecoveryProtocol())
                .register(RecoveryProtocolDescriptor.simple(
                        TYPED_CHECKPOINT_CODEC_ID,
                        RecoveryProtocol.Capability.CHECKPOINT_CODEC,
                        "typed_checkpoint_v1"))
                .register(RecoveryProtocolDescriptor.simple(
                        LIVE_RECONCILER_ID,
                        RecoveryProtocol.Capability.RECONCILER,
                        "live_reconciler_v1"))
                .register(RecoveryProtocolDescriptor.simple(
                        INITIAL_STOCK_PROVIDER_ID,
                        RecoveryProtocol.Capability.RECOVERY_PROVIDER,
                        "initial_stock_v1"))
                .register(new RecoveryProtocolDescriptor(
                        SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                        SchematicBuildRecoveryContract.CODEC_VERSION,
                        Set.of(RecoveryProtocol.Capability.CHECKPOINT_CODEC,
                                RecoveryProtocol.Capability.RECONCILER),
                        new RecoveryProtocol.ProtocolSemantics(true, true, false, true,
                                "schematic_build_v1")))
                .freeze();
    }

    public boolean contains(String id, RecoveryProtocol.Capability capability) {
        RecoveryProtocol protocol = protocols.get(id);
        return protocol != null && protocol.capabilities().contains(capability);
    }

    public RecoveryProtocol require(String id, RecoveryProtocol.Capability capability) {
        RecoveryProtocol protocol = protocols.get(id);
        if (protocol == null || !protocol.capabilities().contains(capability)) {
            throw new IllegalArgumentException("unknown or incompatible recovery protocol");
        }
        return protocol;
    }

    public List<RecoveryProtocol> protocols() {
        return List.copyOf(protocols.values());
    }

    public static final class Builder {
        private final Map<String, RecoveryProtocol> protocols = new LinkedHashMap<>();
        private boolean frozen;

        public Builder register(RecoveryProtocol protocol) {
            if (frozen) throw new IllegalStateException("protocol registry is frozen");
            Objects.requireNonNull(protocol, "protocol");
            String id = RecoverySchema.requireNamespacedId(protocol.id(), "protocol.id");
            if (protocol.version() < 1) throw new IllegalArgumentException("protocol version invalid");
            if (!protocol.semantics().namespaceNeutral()) {
                throw new IllegalArgumentException("content-namespace-specific protocol rejected");
            }
            if (protocols.putIfAbsent(id, protocol) != null) {
                throw new IllegalArgumentException("duplicate recovery protocol");
            }
            return this;
        }

        public RecoveryProtocolRegistry freeze() {
            if (frozen) throw new IllegalStateException("protocol registry already frozen");
            frozen = true;
            List<Map.Entry<String, RecoveryProtocol>> sorted = new ArrayList<>(protocols.entrySet());
            sorted.sort(Map.Entry.comparingByKey());
            Map<String, RecoveryProtocol> canonical = new LinkedHashMap<>();
            for (Map.Entry<String, RecoveryProtocol> entry : sorted) canonical.put(entry.getKey(), entry.getValue());
            return new RecoveryProtocolRegistry(canonical);
        }
    }
}
