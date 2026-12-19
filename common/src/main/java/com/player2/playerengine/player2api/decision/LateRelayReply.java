package com.player2.playerengine.player2api.decision;

import org.jetbrains.annotations.Nullable;

/**
 * Bounded financial evidence from a decision reply (relay, on time or late, or the validator's own); no response
 * text is retained. A parser supplies nonnegative input usage with the echoed model id when it is a string, OR an
 * allowlisted not-sent code. No usage and no code means unknown. The echoed model is only compared with the
 * requested one; it is never logged or shown. Confirmed-not-sent reconciles to zero but does not return the
 * committed decision window slot.
 */
public record LateRelayReply(@Nullable Integer inputTokens, @Nullable String notSentCode,
                             @Nullable String echoedModel) {
    /** Longest echoed model id kept; longer ids are cut, which still never equals an allowlisted id. */
    public static final int MAX_MODEL_CHARS = 64;
    /** No usage and no code: the attempt stays unknown and charged. */
    public static final LateRelayReply UNKNOWN = new LateRelayReply(null, null, null);

    public LateRelayReply {
        if (inputTokens != null && inputTokens < 0) {
            throw new IllegalArgumentException("negative inputTokens");
        }
        if (inputTokens != null && notSentCode != null) {
            throw new IllegalArgumentException("conflicting relay evidence");
        }
        if (notSentCode != null && !notSentCode.equals(DecisionOutcome.EXPIRED_RELAY.code())) {
            throw new IllegalArgumentException("unknown relay not-sent code");
        }
        if (echoedModel != null && (inputTokens == null || echoedModel.length() > MAX_MODEL_CHARS)) {
            throw new IllegalArgumentException("invalid echoed model");
        }
    }

    /** Evidence without a model identity (a not-sent code, or usage whose reply echoed no model string). */
    public LateRelayReply(@Nullable Integer inputTokens, @Nullable String notSentCode) {
        this(inputTokens, notSentCode, null);
    }

    static String boundedModel(String model) {
        return model.length() <= MAX_MODEL_CHARS ? model : model.substring(0, MAX_MODEL_CHARS);
    }
}
