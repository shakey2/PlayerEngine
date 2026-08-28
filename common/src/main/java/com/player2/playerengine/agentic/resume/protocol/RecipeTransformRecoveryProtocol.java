package com.player2.playerengine.agentic.resume.protocol;

import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Frozen RecipeManager-backed finite ingredient and fixed output vector. */
public final class RecipeTransformRecoveryProtocol implements RecoveryProtocol {
    public static final String ID = "playerengine:recipe_transform";

    @Override public String id() { return ID; }
    @Override public int version() { return RecoverySchema.INITIAL_CODEC_VERSION; }
    @Override public Set<Capability> capabilities() {
        return Set.of(Capability.TRANSFORM, Capability.RESOURCE_EFFECT, Capability.LIVE_VERIFIER);
    }
    @Override public ProtocolSemantics semantics() {
        return new ProtocolSemantics(true, true, true, true, "recipe_transform_v1");
    }

    public record RecipeDescriptor(
            String recipeId,
            String recipeTypeId,
            List<Ingredient> ingredients,
            List<FixedOutput> outputs,
            long resourceReloadEpoch,
            String semanticFingerprint
    ) {
        public RecipeDescriptor {
            recipeId = RecoverySchema.requireNamespacedId(recipeId, "recipeId");
            recipeTypeId = RecoverySchema.requireNamespacedId(recipeTypeId, "recipeTypeId");
            ingredients = sorted(ingredients, ingredient -> ingredient.selector().species().toString(), "ingredients");
            outputs = sorted(outputs, output -> output.selector().species().toString(), "outputs");
            if (ingredients.isEmpty() || outputs.isEmpty()) {
                throw new IllegalArgumentException("recipe vectors must be non-empty");
            }
            if (resourceReloadEpoch < 0L) throw new IllegalArgumentException("reload epoch invalid");
            semanticFingerprint = RecoverySchema.requireSha256(semanticFingerprint, "recipe fingerprint");
        }
    }

    public record Ingredient(ResourceSelector selector, long unitsPerBatch) {
        public Ingredient {
            Objects.requireNonNull(selector, "selector").requireBounded();
            RecoverySchema.requireUnits(unitsPerBatch, "ingredient units");
            if (unitsPerBatch == 0L) throw new IllegalArgumentException("ingredient units must be positive");
        }
    }

    public record FixedOutput(ResourceSelector selector, long unitsPerBatch) {
        public FixedOutput {
            Objects.requireNonNull(selector, "selector").requireBounded();
            RecoverySchema.requireUnits(unitsPerBatch, "output units");
            if (unitsPerBatch == 0L) throw new IllegalArgumentException("output units must be positive");
        }
    }

    private static <T> List<T> sorted(List<T> values, java.util.function.Function<T, String> key, String field) {
        Objects.requireNonNull(values, field);
        List<T> result = new ArrayList<>(values);
        result.forEach(value -> Objects.requireNonNull(value, field + " member"));
        result.sort(Comparator.comparing(key));
        return List.copyOf(result);
    }
}
