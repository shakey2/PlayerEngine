package com.player2.playerengine.agentic.resume;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Canonical binary semantic encoding and SHA-256 hashing. */
public final class CanonicalSemanticHasher {

    private CanonicalSemanticHasher() {}

    public static String hash(List<StepRecoveryContract> steps, List<ResourceBinding> bindings) {
        byte[] bytes = encodeSemantic(steps, bindings);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public static byte[] encodeSemantic(
            List<StepRecoveryContract> steps,
            List<ResourceBinding> bindings
    ) {
        Objects.requireNonNull(steps, "steps");
        Objects.requireNonNull(bindings, "bindings");
        Writer writer = new Writer();
        writer.integer(RecoverySchema.SEMANTIC_CONTRACT_VERSION);
        List<StepRecoveryContract> sortedSteps = new ArrayList<>(steps);
        sortedSteps.sort(Comparator.comparingInt(StepRecoveryContract::order)
                .thenComparing(StepRecoveryContract::stepId));
        writer.integer(sortedSteps.size());
        for (StepRecoveryContract step : sortedSteps) writeStep(writer, step);
        List<ResourceBinding> sortedBindings = new ArrayList<>(bindings);
        sortedBindings.sort(Comparator.comparing(binding -> binding.bindingId().toString()));
        writer.integer(sortedBindings.size());
        for (ResourceBinding binding : sortedBindings) writeBinding(writer, binding);
        return writer.bytes();
    }

    public static int encodedTypedMapSize(Map<String, TypedValue> values) {
        Writer writer = new Writer();
        writeTypedMap(writer, values);
        return writer.bytes().length;
    }

    public static int encodedCheckpointSize(
            UUID checkpointId,
            int cursor,
            String activeStepId,
            RecoveryCheckpoint.Phase phase,
            UUID attemptId,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            String codecId,
            int codecVersion,
            Map<String, TypedValue> state,
            List<ResourceReceipt> receipts
    ) {
        int size = 16 + Integer.BYTES
                + Integer.BYTES + activeStepId.getBytes(StandardCharsets.UTF_8).length
                + Integer.BYTES + phase.name().getBytes(StandardCharsets.UTF_8).length
                + 16 + Long.BYTES + Long.BYTES
                + Integer.BYTES + codecId.getBytes(StandardCharsets.UTF_8).length
                + Integer.BYTES
                + encodedTypedMapSize(state)
                + Integer.BYTES;
        for (ResourceReceipt receipt : receipts) {
            size = Math.addExact(size, 16 + 16
                    + Integer.BYTES + receipt.stepId().getBytes(StandardCharsets.UTF_8).length
                    + Long.BYTES + receipt.payload().encodedSizeBytes());
        }
        return size;
    }

    private static void writeStep(Writer writer, StepRecoveryContract step) {
        writer.string(step.stepId());
        writer.integer(step.order());
        writer.string(step.kind());
        writer.integer(step.codecVersion());
        writeTypedMap(writer, step.canonicalArgs());
        List<ResourceClaim> claims = new ArrayList<>(step.inputs());
        claims.sort(Comparator.comparing(claim -> claim.demandId().toString()));
        writer.integer(claims.size());
        for (ResourceClaim claim : claims) writeClaim(writer, claim);
        List<ResourceEffect> effects = new ArrayList<>(step.outputs());
        effects.sort(Comparator.comparing(effect -> effect.effectId().toString()));
        writer.integer(effects.size());
        for (ResourceEffect effect : effects) writeEffect(writer, effect);
        List<WorldEffectContract> worldEffects = new ArrayList<>(step.worldEffects());
        worldEffects.sort(Comparator.comparing(effect -> effect.effectId().toString()));
        writer.integer(worldEffects.size());
        for (WorldEffectContract effect : worldEffects) writeWorldEffect(writer, effect);
        writer.string(step.replayClass().name());
        writer.integer(step.retry().maxAttempts());
        writer.integer(step.retry().maxConsecutiveNoProgressAttempts());
        writer.longValue(step.retry().initialBackoffTicks());
        writer.longValue(step.retry().maxBackoffTicks());
        writer.string(step.checkpointCodecId());
        writer.string(step.reconcilerId());
    }

    private static void writeTypedMap(Writer writer, Map<String, TypedValue> values) {
        Objects.requireNonNull(values, "values");
        List<Map.Entry<String, TypedValue>> entries = new ArrayList<>(values.entrySet());
        entries.sort(Map.Entry.comparingByKey());
        writer.integer(entries.size());
        for (Map.Entry<String, TypedValue> entry : entries) {
            writer.string(entry.getKey());
            writeTypedValue(writer, entry.getValue());
        }
    }

    private static void writeTypedValue(Writer writer, TypedValue value) {
        Objects.requireNonNull(value, "typed value");
        writer.string(value.typeTag());
        if (value instanceof TypedValue.TokenValue token) {
            writer.string(token.value());
        } else if (value instanceof TypedValue.ResourceValue resource) {
            writeResourceKey(writer, resource.value());
        } else if (value instanceof TypedValue.CountValue count) {
            writer.longValue(count.value());
        } else if (value instanceof TypedValue.BooleanValue flag) {
            writer.bool(flag.value());
        } else if (value instanceof TypedValue.CoordinateValue coordinate) {
            writer.string(coordinate.dimensionId());
            writer.integer(coordinate.x());
            writer.integer(coordinate.y());
            writer.integer(coordinate.z());
        } else if (value instanceof TypedValue.ResourceListValue list) {
            writer.integer(list.values().size());
            for (ResourceKey key : list.values()) writeResourceKey(writer, key);
        } else if (value instanceof TypedValue.DigestValue digest) {
            writer.string(digest.algorithm());
            writer.string(digest.digest());
        } else {
            throw new IllegalArgumentException("unknown typed value");
        }
    }

    private static void writeClaim(Writer writer, ResourceClaim claim) {
        writer.uuid(claim.demandId());
        writeSelector(writer, claim.selector());
        writer.longValue(claim.requiredUnits());
        writer.string(claim.kind().name());
        writeCustody(writer, claim.custody());
    }

    private static void writeEffect(Writer writer, ResourceEffect effect) {
        writer.uuid(effect.effectId());
        writer.uuid(effect.batchGroupId());
        writeSelector(writer, effect.selector());
        writeYield(writer, effect.yield());
        writer.longValue(effect.maxActionExecutions());
        writer.string(effect.liveVerifierId());
    }

    private static void writeWorldEffect(Writer writer, WorldEffectContract effect) {
        writer.uuid(effect.effectId());
        writer.string(effect.protocolId());
        writeTypedValue(writer, effect.target());
        writer.string(effect.expectedBeforeFingerprint());
        writer.string(effect.expectedAfterFingerprint());
        writer.integer(effect.maxExecutions());
        writer.string(effect.replayClass().name());
        writer.string(effect.liveVerifierId());
    }

    private static void writeBinding(Writer writer, ResourceBinding binding) {
        writer.uuid(binding.bindingId());
        writeSource(writer, binding.source());
        writer.string(binding.consumerStepId());
        writer.uuid(binding.consumerDemandId());
        writeSelector(writer, binding.compatibleSelector());
        writer.longValue(binding.maxAssignableUnits());
        writer.string(binding.kind().name());
    }

    private static void writeSource(Writer writer, SupplySource source) {
        if (source instanceof SupplySource.StepOutput step) {
            writer.string("step_output");
            writer.string(step.producerStepId());
            writer.uuid(step.producerEffectId());
        } else if (source instanceof SupplySource.InitialStock initial) {
            writer.string("initial_stock");
            writer.string(initial.sourceToken());
            writeCustody(writer, initial.custody());
            writer.string(initial.recoveryProviderId());
        } else if (source instanceof SupplySource.RecoveryProvider provider) {
            writer.string("recovery_provider");
            writer.string(provider.providerId());
        } else if (source instanceof SupplySource.ReusablePresence presence) {
            writer.string("reusable_presence");
            writer.string(presence.sourceToken());
            writeCustody(writer, presence.custody());
        } else {
            throw new IllegalArgumentException("unknown supply source");
        }
    }

    private static void writeSelector(Writer writer, ResourceSelector selector) {
        if (selector instanceof ResourceSelector.Exact exact) {
            writer.string("exact");
            writeResourceKey(writer, exact.key());
        } else if (selector instanceof ResourceSelector.Finite finite) {
            writer.string("finite");
            writer.integer(finite.species().size());
            for (ResourceKey key : finite.species()) writeResourceKey(writer, key);
        } else if (selector instanceof ResourceSelector.Tag tag) {
            writer.string("tag");
            writer.string(tag.registryId());
            writer.string(tag.tagId());
            writer.longValue(tag.resourceReloadEpoch());
            writer.string(tag.semanticFingerprint());
            writer.integer(tag.species().size());
            for (ResourceKey key : tag.species()) writeResourceKey(writer, key);
        } else {
            throw new IllegalArgumentException("unknown selector");
        }
    }

    private static void writeResourceKey(Writer writer, ResourceKey key) {
        writer.string(key.registryId());
        writer.string(key.resourceId());
        writer.integer(key.componentFingerprint().entries().size());
        for (ComponentFingerprint.Entry entry : key.componentFingerprint().entries()) {
            writer.string(entry.componentId());
            writer.string(entry.valueDigest());
        }
    }

    private static void writeCustody(Writer writer, CustodyContract custody) {
        writer.string(custody.protocolId());
        writer.string(custody.scope().name());
        writer.string(custody.ownership().name());
        writer.bool(custody.allowsSequentialSharing());
    }

    private static void writeYield(Writer writer, YieldContract yield) {
        if (yield instanceof YieldContract.FixedBatch fixed) {
            writer.string("fixed_batch");
            writer.longValue(fixed.unitsPerBatch());
        } else if (yield instanceof YieldContract.BoundedLiveTarget live) {
            writer.string("bounded_live_target");
            writer.longValue(live.maxTargetUnits());
            writer.integer(live.maxAttempts());
            writer.integer(live.maxWorldMutations());
            writer.longValue(live.minProgressPolicy().minimumUnits());
            writer.integer(live.minProgressPolicy().maxConsecutiveNoProgressAttempts());
        } else if (yield instanceof YieldContract.Presence) {
            writer.string("presence");
        } else {
            throw new IllegalArgumentException("unknown yield contract");
        }
    }

    private static final class Writer {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final DataOutputStream data = new DataOutputStream(bytes);

        void integer(int value) { write(() -> data.writeInt(value)); }
        void longValue(long value) { write(() -> data.writeLong(value)); }
        void bool(boolean value) { write(() -> data.writeBoolean(value)); }
        void uuid(UUID value) { longValue(value.getMostSignificantBits()); longValue(value.getLeastSignificantBits()); }
        void string(String value) {
            byte[] encoded = Objects.requireNonNull(value, "canonical string").getBytes(StandardCharsets.UTF_8);
            integer(encoded.length);
            write(() -> data.write(encoded));
        }
        byte[] bytes() { return bytes.toByteArray(); }
        private void write(IoAction action) {
            try { action.run(); } catch (IOException impossible) { throw new IllegalStateException(impossible); }
        }
    }

    @FunctionalInterface
    private interface IoAction { void run() throws IOException; }
}
