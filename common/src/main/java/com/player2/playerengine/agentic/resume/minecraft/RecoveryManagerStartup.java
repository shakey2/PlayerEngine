package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainTicketStore;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;

/** Owns the cold-start ticket load and the first retained-outbox recovery pass. */
final class RecoveryManagerStartup {
    private final CompletionStage<ChainTicketStore.StartupReport> completion;

    private RecoveryManagerStartup(CompletionStage<ChainTicketStore.StartupReport> completion) {
        this.completion = Objects.requireNonNull(completion, "completion");
    }

    static RecoveryManagerStartup begin(
            ChainTicketStore store,
            BooleanSupplier runtimeOpen,
            Runnable recoverRetainedOutboxes
    ) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(runtimeOpen, "runtimeOpen");
        Objects.requireNonNull(recoverRetainedOutboxes, "recoverRetainedOutboxes");
        CompletionStage<ChainTicketStore.StartupReport> completion = store.loadAtStartupAsync()
                .thenApply(report -> {
                    if (report.success() && runtimeOpen.getAsBoolean()) {
                        recoverRetainedOutboxes.run();
                    }
                    return report;
                });
        return new RecoveryManagerStartup(completion);
    }

    CompletionStage<ChainTicketStore.StartupReport> completion() {
        return completion;
    }

    Status status() {
        CompletableFuture<ChainTicketStore.StartupReport> future = completion.toCompletableFuture();
        if (!future.isDone()) return Status.LOADING;
        try {
            ChainTicketStore.StartupReport report = future.join();
            return report != null && report.success() ? Status.READY : Status.FAILED;
        } catch (CompletionException | java.util.concurrent.CancellationException failed) {
            return Status.FAILED;
        }
    }

    enum Status { LOADING, READY, FAILED }
}
