package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded, version-neutral recipe identity used by durable recovery checkpoints.
 * Minecraft recipe objects, holders, ingredients, and item stacks never cross this boundary.
 */
public record RecoveryRecipeEvidence(
        String recipeId,
        String recipeTypeId,
        List<IngredientVector> ingredients,
        List<OutputVector> outputs,
        long resourceReloadEpoch,
        Map<String, String> semanticParameters,
        String semanticFingerprint
) {

    public static final int MAX_RECIPE_VECTORS = 16;

    /**
     * Vanilla exposes no monotonic recipe-reload epoch. This value means "unavailable", not
     * "the first reload", and therefore never proves that persisted recipe evidence is current.
     *
     * <p>Before executable eligibility or reconciliation, callers carrying this sentinel MUST
     * re-enumerate the live recipe through the version access seam and require
     * {@link #matchesReenumeratedLiveEvidence(RecoveryRecipeEvidence)}. If live enumeration is
     * unavailable or ambiguous, they must fail closed. Do not replace this with an object identity,
     * map hash, or other unstable pseudo-counter.
     */
    public static final long RESOURCE_RELOAD_EPOCH_UNAVAILABLE = 0L;

    public RecoveryRecipeEvidence {
        recipeId = RecoverySchema.requireNamespacedId(recipeId, "recipeId");
        recipeTypeId = RecoverySchema.requireNamespacedId(recipeTypeId, "recipeTypeId");
        ingredients = sortedIngredients(ingredients);
        outputs = sortedOutputs(outputs);
        if (resourceReloadEpoch < 0L) {
            throw new IllegalArgumentException("resourceReloadEpoch must be non-negative");
        }
        semanticParameters = sortedParameters(semanticParameters);
        semanticFingerprint = RecoverySchema.requireSha256(
                semanticFingerprint, "semanticFingerprint");
        String expected = fingerprintOf(
                recipeId, recipeTypeId, ingredients, outputs, semanticParameters);
        if (!expected.equals(semanticFingerprint)) {
            throw new IllegalArgumentException("semantic recipe fingerprint does not match evidence");
        }
    }

    public static RecoveryRecipeEvidence create(
            String recipeId,
            String recipeTypeId,
            List<IngredientVector> ingredients,
            List<OutputVector> outputs,
            long resourceReloadEpoch,
            Map<String, String> semanticParameters
    ) {
        List<IngredientVector> checkedIngredients = sortedIngredients(ingredients);
        List<OutputVector> checkedOutputs = sortedOutputs(outputs);
        Map<String, String> checkedParameters = sortedParameters(semanticParameters);
        return new RecoveryRecipeEvidence(
                recipeId,
                recipeTypeId,
                checkedIngredients,
                checkedOutputs,
                resourceReloadEpoch,
                checkedParameters,
                fingerprintOf(recipeId, recipeTypeId, checkedIngredients,
                        checkedOutputs, checkedParameters));
    }

    /**
     * Validates freshly re-enumerated evidence. A known epoch mismatch rejects immediately; an
     * unavailable epoch receives no authority and still requires the complete semantic fingerprint.
     */
    public boolean matchesReenumeratedLiveEvidence(RecoveryRecipeEvidence liveEvidence) {
        if (liveEvidence == null) return false;
        boolean bothEpochsAvailable = resourceReloadEpoch != RESOURCE_RELOAD_EPOCH_UNAVAILABLE
                && liveEvidence.resourceReloadEpoch != RESOURCE_RELOAD_EPOCH_UNAVAILABLE;
        if (bothEpochsAvailable && resourceReloadEpoch != liveEvidence.resourceReloadEpoch) {
            return false;
        }
        return recipeId.equals(liveEvidence.recipeId)
                && recipeTypeId.equals(liveEvidence.recipeTypeId)
                && semanticFingerprint.equals(liveEvidence.semanticFingerprint);
    }

    public record IngredientVector(
            String role,
            int slot,
            List<String> acceptedItemIds,
            long units
    ) {
        public IngredientVector {
            role = RecoverySchema.requireToken(role, "ingredient role");
            if (slot < 0 || slot >= MAX_RECIPE_VECTORS) {
                throw new IllegalArgumentException("ingredient slot out of bounds");
            }
            acceptedItemIds = sortedIds(acceptedItemIds, "acceptedItemIds");
            RecoverySchema.requireUnits(units, "ingredient units");
            if (units == 0L) throw new IllegalArgumentException("ingredient units must be positive");
        }
    }

    public record OutputVector(String itemId, long units) {
        public OutputVector {
            itemId = RecoverySchema.requireNamespacedId(itemId, "output itemId");
            RecoverySchema.requireUnits(units, "output units");
            if (units == 0L) throw new IllegalArgumentException("output units must be positive");
        }
    }

    private static List<IngredientVector> sortedIngredients(List<IngredientVector> values) {
        Objects.requireNonNull(values, "ingredients");
        if (values.isEmpty() || values.size() > MAX_RECIPE_VECTORS) {
            throw new IllegalArgumentException("ingredient vector count out of bounds");
        }
        List<IngredientVector> result = new ArrayList<>(values);
        result.forEach(value -> Objects.requireNonNull(value, "ingredient vector"));
        result.sort(Comparator.comparingInt(IngredientVector::slot)
                .thenComparing(IngredientVector::role));
        for (int i = 1; i < result.size(); i++) {
            if (result.get(i - 1).slot() == result.get(i).slot()) {
                throw new IllegalArgumentException("duplicate ingredient slot");
            }
        }
        return List.copyOf(result);
    }

    private static List<OutputVector> sortedOutputs(List<OutputVector> values) {
        Objects.requireNonNull(values, "outputs");
        if (values.isEmpty() || values.size() > MAX_RECIPE_VECTORS) {
            throw new IllegalArgumentException("output vector count out of bounds");
        }
        List<OutputVector> result = new ArrayList<>(values);
        result.forEach(value -> Objects.requireNonNull(value, "output vector"));
        result.sort(Comparator.comparing(OutputVector::itemId));
        for (int i = 1; i < result.size(); i++) {
            if (result.get(i - 1).itemId().equals(result.get(i).itemId())) {
                throw new IllegalArgumentException("duplicate output item");
            }
        }
        return List.copyOf(result);
    }

    private static Map<String, String> sortedParameters(Map<String, String> values) {
        Objects.requireNonNull(values, "semanticParameters");
        if (values.size() > RecoverySchema.MAX_TYPED_ARGS_PER_STEP) {
            throw new IllegalArgumentException("semantic parameter count out of bounds");
        }
        Map<String, String> sorted = new LinkedHashMap<>();
        values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String key = RecoverySchema.requireToken(entry.getKey(), "semantic parameter key");
            String value = RecoverySchema.requireAscii(
                    entry.getValue(), 1, 128, "semantic parameter value");
            sorted.put(key, value);
        });
        return Collections.unmodifiableMap(sorted);
    }

    private static List<String> sortedIds(List<String> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.isEmpty() || values.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException(field + " size out of bounds");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            unique.add(RecoverySchema.requireNamespacedId(value, field + " member"));
        }
        if (unique.size() != values.size()) {
            throw new IllegalArgumentException(field + " contains duplicates");
        }
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return List.copyOf(sorted);
    }

    private static String fingerprintOf(
            String recipeId,
            String recipeTypeId,
            List<IngredientVector> ingredients,
            List<OutputVector> outputs,
            Map<String, String> parameters
    ) {
        StringBuilder canonical = new StringBuilder("playerengine:recovery_recipe:v1");
        append(canonical, RecoverySchema.requireNamespacedId(recipeId, "recipeId"));
        append(canonical, RecoverySchema.requireNamespacedId(recipeTypeId, "recipeTypeId"));
        for (IngredientVector ingredient : ingredients) {
            append(canonical, "ingredient");
            append(canonical, ingredient.role());
            append(canonical, Integer.toString(ingredient.slot()));
            append(canonical, Long.toString(ingredient.units()));
            for (String id : ingredient.acceptedItemIds()) append(canonical, id);
        }
        for (OutputVector output : outputs) {
            append(canonical, "output");
            append(canonical, output.itemId());
            append(canonical, Long.toString(output.units()));
        }
        parameters.forEach((key, value) -> {
            append(canonical, "parameter");
            append(canonical, key);
            append(canonical, value);
        });
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte part : digest) {
                result.append(String.format(Locale.ROOT, "%02x", part & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static void append(StringBuilder target, String value) {
        target.append('|').append(value.length()).append(':').append(value);
    }
}
