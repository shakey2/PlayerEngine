package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Task-local, non-throwing signal that asks the durable runtime to perform a normal handoff. */
public interface RecoverableTaskInterruptSource {
    String TEST_RECOVERABLE_INTERRUPT = "test_recoverable_interrupt";

    Optional<Signal> pendingRecoverableInterrupt();

    record Signal(
            String causeToken,
            UUID attemptId,
            RecoveryFaultInjector.Hook hook
    ) {
        public Signal {
            if (!TEST_RECOVERABLE_INTERRUPT.equals(causeToken)) {
                throw new IllegalArgumentException("unsupported recoverable interrupt cause");
            }
            attemptId = Objects.requireNonNull(attemptId, "attemptId");
            hook = Objects.requireNonNull(hook, "hook");
        }
    }
}
