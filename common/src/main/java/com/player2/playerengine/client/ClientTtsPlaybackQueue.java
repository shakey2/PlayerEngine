package com.player2.playerengine.client;

import com.player2.playerengine.util.ExecutorShutdown;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Client-owned FIFO for complete TTS messages.
 *
 * <p>The server may broadcast speech for several bots in quick succession. Keeping one message per
 * executor task preserves packet order across token lookup, chunk prefetch/playback, and completion
 * acknowledgements while still allowing the active message to prefetch its next chunk.
 */
public final class ClientTtsPlaybackQueue {
    private static final String DEFAULT_WORKER_NAME = "playerengine-tts-playback";

    private final String workerName;
    private final ExecutorService executor;

    public ClientTtsPlaybackQueue() {
        this(DEFAULT_WORKER_NAME);
    }

    ClientTtsPlaybackQueue(String workerName) {
        this.workerName = Objects.requireNonNull(workerName, "workerName");
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, workerName);
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Enqueue one complete message. Returns {@code false} after lifecycle shutdown so the caller can
     * release any server-side playback wait instead of silently dropping completion.
     */
    public boolean submit(Supplier<CompletableFuture<Void>> messagePlayback) {
        Objects.requireNonNull(messagePlayback, "messagePlayback");
        try {
            // Keep this worker occupied until the message's client-thread completion dispatch has
            // actually run. submit() also captures an unexpected task exception without killing
            // queue progress.
            executor.submit(() -> {
                CompletableFuture<Void> completion =
                        Objects.requireNonNull(messagePlayback.get(), "message completion");
                try {
                    completion.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException failedCompletion) {
                    // The message owner reports the bounded failure; the FIFO must still advance.
                }
            });
            return true;
        } catch (RejectedExecutionException rejected) {
            return false;
        }
    }

    /** Interrupt active work, discard pending messages, and wait only for the shared bounded timeout. */
    public void shutdown() {
        ExecutorShutdown.shutdownNowAwait(workerName, executor);
    }
}
