package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Closed, bounded values accepted in canonical recovery arguments/checkpoints. */
public sealed interface TypedValue permits TypedValue.TokenValue, TypedValue.ResourceValue,
        TypedValue.CountValue, TypedValue.BooleanValue, TypedValue.CoordinateValue,
        TypedValue.ResourceListValue, TypedValue.DigestValue {

    String typeTag();

    record TokenValue(String value) implements TypedValue {
        public TokenValue {
            value = RecoverySchema.requireAscii(value, 1, 128, "typed token");
        }
        @Override public String typeTag() { return "token"; }
    }

    record ResourceValue(ResourceKey value) implements TypedValue {
        public ResourceValue { Objects.requireNonNull(value, "value"); }
        @Override public String typeTag() { return "resource"; }
    }

    record CountValue(long value) implements TypedValue {
        public CountValue { RecoverySchema.requireUnits(value, "typed count"); }
        @Override public String typeTag() { return "count"; }
    }

    record BooleanValue(boolean value) implements TypedValue {
        @Override public String typeTag() { return "boolean"; }
    }

    /** Dimension is a key, so coordinates never carry a free-form world label. */
    record CoordinateValue(String dimensionId, int x, int y, int z) implements TypedValue {
        public CoordinateValue {
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "dimensionId");
        }
        @Override public String typeTag() { return "coordinate"; }
    }

    record ResourceListValue(List<ResourceKey> values) implements TypedValue {
        public ResourceListValue {
            Objects.requireNonNull(values, "values");
            if (values.isEmpty() || values.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
                throw new IllegalArgumentException("resource list size out of bounds");
            }
            List<ResourceKey> sorted = new ArrayList<>(values);
            sorted.sort(Comparator.naturalOrder());
            if (sorted.stream().distinct().count() != sorted.size()) {
                throw new IllegalArgumentException("duplicate resource list value");
            }
            values = List.copyOf(sorted);
        }
        @Override public String typeTag() { return "resource_list"; }
    }

    record DigestValue(String algorithm, String digest) implements TypedValue {
        public DigestValue {
            algorithm = RecoverySchema.requireToken(algorithm, "algorithm");
            if (!"sha256".equals(algorithm)) {
                throw new IllegalArgumentException("unknown digest algorithm");
            }
            digest = RecoverySchema.requireSha256(digest, "digest");
        }
        @Override public String typeTag() { return "digest"; }
    }
}
