package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.player2api.utils.HttpApiException;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;

/** Transport evidence, not prompt selection. A failed or unknown committed send must never be resent. */
public sealed interface DecisionSendResult {
    /** The send fence never committed; no bytes or relay packet left this JVM. */
    record NotSent(DecisionOutcome reason) implements DecisionSendResult {
        public NotSent { Objects.requireNonNull(reason, "reason"); }
    }

    /**
     * The original response bytes, unparsed, for {@link DecisionReplyValidator#validateAndReconcile} only; never
     * expose them as error or model text. At most {@link #MAX_RETAINED_BYTES} are kept: one byte past the
     * 65,536-byte reply limit, so an over-limit reply stays recognisable without being retained.
     */
    record Answered(int status, byte[] body) implements DecisionSendResult {
        public static final int MAX_RETAINED_BYTES = DecisionReplyValidator.MAX_RESPONSE_BYTES + 1;

        public Answered {
            Objects.requireNonNull(body, "body");
            body = Arrays.copyOf(body, Math.min(body.length, MAX_RETAINED_BYTES));
        }

        @Override
        public byte[] body() { return body.clone(); }
    }

    record Failed(HttpApiException.FailureKind kind, int status,
                  @Nullable Integer retryAfterSeconds) implements DecisionSendResult {
        public Failed { Objects.requireNonNull(kind, "kind"); }
    }

    /** Possibly sent, with no authoritative usage yet. Keep the financial reservation. */
    record Unknown(DecisionOutcome reason) implements DecisionSendResult {
        public Unknown { Objects.requireNonNull(reason, "reason"); }
    }
}
