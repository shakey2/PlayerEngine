package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Nonblocking write-barrier seam supplied by the durable ticket owner.
 *
 * <p>A completed {@link WriteResult} means the mutation is durably acknowledged, not merely queued.
 * Implementations must never block the server thread while waiting for disk.
 */
public interface ClaimMutationSink {

    CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report);

    CompletionStage<WriteResult> createIntent(EffectIntent prepared);

    CompletionStage<WriteResult> advanceIntent(EffectIntent expected, EffectIntent next);

    default CompletionStage<WriteResult> prepareCreditIntent(CreditIntent prepared) {
        return CompletableFuture.completedFuture(
                new WriteResult(WriteStatus.REJECTED, "credit_intent_sink_unavailable"));
    }

    default CompletionStage<WriteResult> advanceCreditIntent(CreditIntent expected, CreditIntent next) {
        return CompletableFuture.completedFuture(
                new WriteResult(WriteStatus.REJECTED, "credit_intent_sink_unavailable"));
    }

    CompletionStage<WriteResult> replaceClaim(DesiredClaim expected, DesiredClaim next);

    /** Atomic terminal release; partial claim release must not be externally visible. */
    CompletionStage<WriteResult> replaceClaims(List<DesiredClaim> expected, List<DesiredClaim> next);

    /** True only for the named in-memory adapter used by framework-free unit fixtures. */
    default boolean detachedSynchronousFixture() {
        return false;
    }

    /**
     * Wraps an immediate in-memory fixture. Production wiring must provide a real asynchronous sink
     * whose futures complete only after the ticket store's durable write acknowledgement.
     */
    static ClaimMutationSink detachedFixture(DetachedSynchronousFixture fixture) {
        Objects.requireNonNull(fixture, "fixture");
        return new ClaimMutationSink() {
            @Override public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
                return completed(() -> fixture.persistReconciliation(report));
            }

            @Override public CompletionStage<WriteResult> createIntent(EffectIntent prepared) {
                return completed(() -> fixture.createIntent(prepared));
            }

            @Override public CompletionStage<WriteResult> advanceIntent(EffectIntent expected, EffectIntent next) {
                return completed(() -> fixture.advanceIntent(expected, next));
            }

            @Override public CompletionStage<WriteResult> prepareCreditIntent(CreditIntent prepared) {
                return completed(() -> fixture.prepareCreditIntent(prepared));
            }

            @Override public CompletionStage<WriteResult> advanceCreditIntent(
                    CreditIntent expected, CreditIntent next) {
                return completed(() -> fixture.advanceCreditIntent(expected, next));
            }

            @Override public CompletionStage<WriteResult> replaceClaim(DesiredClaim expected, DesiredClaim next) {
                return completed(() -> fixture.replaceClaim(expected, next));
            }

            @Override public CompletionStage<WriteResult> replaceClaims(
                    List<DesiredClaim> expected,
                    List<DesiredClaim> next
            ) {
                return completed(() -> fixture.replaceClaims(expected, next));
            }

            @Override public boolean detachedSynchronousFixture() {
                return true;
            }
        };
    }

    private static CompletionStage<WriteResult> completed(WriteCall call) {
        try {
            return CompletableFuture.completedFuture(
                    Objects.requireNonNull(call.invoke(), "detached fixture write result"));
        } catch (RuntimeException rejected) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "detached_fixture_rejected"));
        }
    }

    @FunctionalInterface
    interface WriteCall {
        WriteResult invoke();
    }

    interface DetachedSynchronousFixture {
        WriteResult persistReconciliation(ReconciliationReport report);

        WriteResult createIntent(EffectIntent prepared);

        WriteResult advanceIntent(EffectIntent expected, EffectIntent next);

        default WriteResult prepareCreditIntent(CreditIntent prepared) {
            return new WriteResult(WriteStatus.REJECTED, "credit_intent_fixture_unavailable");
        }

        default WriteResult advanceCreditIntent(CreditIntent expected, CreditIntent next) {
            return new WriteResult(WriteStatus.REJECTED, "credit_intent_fixture_unavailable");
        }

        WriteResult replaceClaim(DesiredClaim expected, DesiredClaim next);

        WriteResult replaceClaims(List<DesiredClaim> expected, List<DesiredClaim> next);
    }

    enum WriteStatus {
        STORED,
        STALE_REVISION,
        REJECTED
    }

    record WriteResult(WriteStatus status, String reasonToken) {
        public WriteResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "claim write reason");
        }

        public static WriteResult stored() {
            return new WriteResult(WriteStatus.STORED, "stored");
        }

        public boolean storedSuccessfully() {
            return status == WriteStatus.STORED;
        }
    }
}
