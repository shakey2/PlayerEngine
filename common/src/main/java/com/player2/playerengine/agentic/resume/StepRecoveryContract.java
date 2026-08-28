package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable normalized per-step recovery contract. */
public record StepRecoveryContract(
        String stepId,
        int order,
        String kind,
        int codecVersion,
        Map<String, TypedValue> canonicalArgs,
        List<ResourceClaim> inputs,
        List<ResourceEffect> outputs,
        List<WorldEffectContract> worldEffects,
        ReplayClass replayClass,
        RetryContract retry,
        String checkpointCodecId,
        String reconcilerId
) {
    public StepRecoveryContract {
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        if (order < 0 || order >= RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("step order out of bounds");
        }
        kind = RecoverySchema.requireToken(kind, "step kind");
        if (codecVersion < 1) throw new IllegalArgumentException("step codec version invalid");
        canonicalArgs = normalizedArgs(canonicalArgs);
        inputs = sortedCopy(inputs, claim -> claim.demandId().toString(), "inputs");
        outputs = sortedCopy(outputs, effect -> effect.effectId().toString(), "outputs");
        worldEffects = sortedCopy(worldEffects, effect -> effect.effectId().toString(), "worldEffects");
        Objects.requireNonNull(replayClass, "replayClass");
        Objects.requireNonNull(retry, "retry");
        checkpointCodecId = RecoverySchema.requireNamespacedId(checkpointCodecId, "checkpointCodecId");
        reconcilerId = RecoverySchema.requireNamespacedId(reconcilerId, "reconcilerId");
    }

    private static Map<String, TypedValue> normalizedArgs(Map<String, TypedValue> values) {
        Objects.requireNonNull(values, "canonicalArgs");
        if (values.size() > RecoverySchema.MAX_TYPED_ARGS_PER_STEP) {
            throw new IllegalArgumentException("too many canonical arguments");
        }
        Map<String, TypedValue> sorted = new LinkedHashMap<>();
        values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String key = RecoverySchema.requireToken(entry.getKey(), "canonical argument name");
            if (sorted.put(key, Objects.requireNonNull(entry.getValue(), "canonical argument value")) != null) {
                throw new IllegalArgumentException("duplicate canonical argument");
            }
        });
        Map<String, TypedValue> immutable = Collections.unmodifiableMap(sorted);
        if (CanonicalSemanticHasher.encodedTypedMapSize(immutable)
                > RecoverySchema.MAX_CANONICAL_ARGS_BYTES_PER_STEP) {
            throw new IllegalArgumentException("canonical argument payload out of bounds");
        }
        return immutable;
    }

    private static <T> List<T> sortedCopy(List<T> values, java.util.function.Function<T, String> key, String field) {
        Objects.requireNonNull(values, field);
        List<T> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, field + " member"));
        sorted.sort(Comparator.comparing(key));
        return List.copyOf(sorted);
    }
}
