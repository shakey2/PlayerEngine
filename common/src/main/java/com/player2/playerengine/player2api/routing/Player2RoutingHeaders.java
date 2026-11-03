package com.player2.playerengine.player2api.routing;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Header names and value checks for Player2 resource routing (contract update §1–§2).
 *
 * <p>These headers are attached only to {@code POST /v1/chat/completions}; never as a default header.
 */
public final class Player2RoutingHeaders {
    public static final String RESOURCE = "player2-resource";
    public static final String SUGGESTED_MODEL = "player2-suggested-model";
    /** Feature keys: lowercase ASCII letters/digits and '-', 1–64 characters, starting with a letter or digit. */
    public static final Pattern FEATURE_KEY = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    /** Model ids are capped in UTF-8 bytes (not characters) so every valid pair fits the relay trailer. */
    public static final int MAX_MODEL_ID_UTF8_BYTES = 128;

    private Player2RoutingHeaders() {
    }

    /** True when {@code key} is non-null and matches {@link #FEATURE_KEY}. */
    public static boolean isValidFeatureKey(String key) {
        return key != null && FEATURE_KEY.matcher(key).matches();
    }

    /**
     * Non-empty, at most 128 UTF-8 bytes, and no code point that is an ISO control character or
     * whitespace ({@link Character#isISOControl}, {@link Character#isWhitespace},
     * {@link Character#isSpaceChar}). Unpaired surrogates are rejected because they cannot be encoded
     * as UTF-8. Ids are otherwise opaque (contract update §2): no fixed character set is enforced.
     */
    public static boolean isValidModelId(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        if (id.getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_ID_UTF8_BYTES) {
            return false;
        }
        int i = 0;
        while (i < id.length()) {
            int cp = id.codePointAt(i);
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                    || (Character.isBmpCodePoint(cp) && Character.isSurrogate((char) cp))) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }
}
