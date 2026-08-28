package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Objects;

/** Bounded task-owned capture result; failures carry only a controlled reason token. */
public record LiveTaskCheckpointCapture<C>(Status status, C checkpoint, String reasonToken) {

    public LiveTaskCheckpointCapture {
        Objects.requireNonNull(status, "status");
        if (status == Status.CAPTURED) {
            Objects.requireNonNull(checkpoint, "checkpoint");
            if (reasonToken != null) {
                throw new IllegalArgumentException("captured checkpoint cannot carry a failure reason");
            }
        } else {
            if (checkpoint != null) {
                throw new IllegalArgumentException("failed checkpoint capture cannot carry state");
            }
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }
    }

    public static <C> LiveTaskCheckpointCapture<C> captured(C checkpoint) {
        return new LiveTaskCheckpointCapture<>(Status.CAPTURED, checkpoint, null);
    }

    public static <C> LiveTaskCheckpointCapture<C> failed(String reasonToken) {
        return new LiveTaskCheckpointCapture<>(Status.FAILED, null, reasonToken);
    }

    public enum Status { CAPTURED, FAILED }
}
