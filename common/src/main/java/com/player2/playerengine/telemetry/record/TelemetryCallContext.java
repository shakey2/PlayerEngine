package com.player2.playerengine.telemetry.record;

import com.player2.playerengine.player2api.AiTaskClass;
import com.player2.playerengine.player2api.routing.Player2Feature;

import java.util.UUID;

/** Per-dispatch metadata. It deliberately has no request text, payload, headers, or response content. */
public final class TelemetryCallContext implements AutoCloseable {
    public enum CallKind { CHAT, EMBEDDING }

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();

    private final State previous;
    private boolean closed;

    private TelemetryCallContext(State next) {
        previous = CURRENT.get();
        CURRENT.set(next);
    }

    public static TelemetryCallContext openChat(AiTaskClass taskClass, Player2Feature feature, UUID subjectUuid) {
        return new TelemetryCallContext(new State(CallKind.CHAT, taskClass, feature, subjectUuid));
    }

    public static TelemetryCallContext openEmbedding(UUID subjectUuid) {
        return new TelemetryCallContext(new State(CallKind.EMBEDDING, null, null, subjectUuid));
    }

    public static TelemetryCallContext withSubject(UUID subjectUuid) {
        State current = CURRENT.get();
        return new TelemetryCallContext(new State(current == null ? null : current.kind(),
                current == null ? null : current.taskClass(), current == null ? null : current.feature(), subjectUuid));
    }

    public static State current() {
        return CURRENT.get();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }

    public record State(CallKind kind, AiTaskClass taskClass, Player2Feature feature, UUID subjectUuid) {
    }
}
