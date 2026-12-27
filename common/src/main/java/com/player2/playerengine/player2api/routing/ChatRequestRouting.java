package com.player2.playerengine.player2api.routing;

import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable routing for ONE chat-completion request: the feature key, the suggested model and the
 * captured non-patron suggestion (used only by the single HTTP 402 account-switch resend).
 *
 * <p>Passed by argument from the builder to the HTTP layer and into the relay packet; never stored on a
 * shared object, a ThreadLocal or a static.
 *
 * @param featureKey          must match {@link Player2RoutingHeaders#FEATURE_KEY}
 * @param suggestedModel      {@code null} only while the built-in suggestion data is unavailable (the one
 *                            exception to "three headers"); otherwise passes
 *                            {@link Player2RoutingHeaders#isValidModelId}
 * @param nonPatronSuggestion {@code null} means "same as {@code suggestedModel}"; must be {@code null}
 *                            when {@code suggestedModel} is {@code null}
 */
public record ChatRequestRouting(String featureKey, @Nullable String suggestedModel,
        @Nullable String nonPatronSuggestion) {

    public ChatRequestRouting {
        if (!Player2RoutingHeaders.isValidFeatureKey(featureKey)) {
            throw new IllegalArgumentException("invalid Player2 feature key");
        }
        if (suggestedModel != null && !Player2RoutingHeaders.isValidModelId(suggestedModel)) {
            throw new IllegalArgumentException("invalid suggested model id");
        }
        if (nonPatronSuggestion != null) {
            if (suggestedModel == null) {
                throw new IllegalArgumentException("non-patron suggestion without a suggestion");
            }
            if (!Player2RoutingHeaders.isValidModelId(nonPatronSuggestion)) {
                throw new IllegalArgumentException("invalid non-patron model id");
            }
        }
    }

    public static ChatRequestRouting of(Player2Feature feature, @Nullable String suggestedModel,
            @Nullable String nonPatronSuggestion) {
        if (feature == null) {
            throw new IllegalArgumentException("feature is required");
        }
        return new ChatRequestRouting(feature.key(), suggestedModel, nonPatronSuggestion);
    }

    /** The non-patron suggestion, or the suggestion itself when none was captured separately. */
    public @Nullable String effectiveNonPatronSuggestion() {
        return nonPatronSuggestion != null ? nonPatronSuggestion : suggestedModel;
    }

    /**
     * For the single 402 resend after an account switch: same key, the non-patron suggestion (review B5).
     * A routing with no suggestion (built-in data unavailable) returns itself unchanged.
     */
    public ChatRequestRouting forAccountSwitch() {
        if (suggestedModel == null || nonPatronSuggestion == null) {
            return this;
        }
        return new ChatRequestRouting(featureKey, nonPatronSuggestion, null);
    }

    /**
     * Lenient wire form for the proxy client: a bad key gives empty; a bad or empty suggestion drops both
     * suggestions; a bad non-patron suggestion also drops both (so the 402 resend can never carry an
     * unchecked patron-only id); an empty non-patron suggestion means "same as the suggestion".
     */
    public static Optional<ChatRequestRouting> fromWire(String featureKey, String suggestedModelOrEmpty,
            String nonPatronOrEmpty) {
        if (!Player2RoutingHeaders.isValidFeatureKey(featureKey)) {
            return Optional.empty();
        }
        String suggestion = suggestedModelOrEmpty == null || suggestedModelOrEmpty.isEmpty()
                ? null : suggestedModelOrEmpty;
        String nonPatron = nonPatronOrEmpty == null || nonPatronOrEmpty.isEmpty() ? null : nonPatronOrEmpty;
        if (suggestion == null || !Player2RoutingHeaders.isValidModelId(suggestion)
                || (nonPatron != null && !Player2RoutingHeaders.isValidModelId(nonPatron))) {
            return Optional.of(new ChatRequestRouting(featureKey, null, null));
        }
        return Optional.of(new ChatRequestRouting(featureKey, suggestion, nonPatron));
    }

    /** Unmodifiable; {@code player2-resource} always, {@code player2-suggested-model} when non-null. */
    public Map<String, String> headers() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(Player2RoutingHeaders.RESOURCE, featureKey);
        if (suggestedModel != null) {
            headers.put(Player2RoutingHeaders.SUGGESTED_MODEL, suggestedModel);
        }
        return Collections.unmodifiableMap(headers);
    }
}
