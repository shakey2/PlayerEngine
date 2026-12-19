package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.player2api.Player2PayerResolution.ApiBillingContext;
import com.player2.playerengine.player2api.utils.HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendBound;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The production {@link DecisionTransport}: {@code Player2APIService#requestDecision} →
 * {@code Player2ApiDispatcher#routeDecision} → {@code POST /v1/decisions}, the only route a decision takes.
 * Runs on the decisions executor thread; its first step is fence check 2 (after dequeue).
 */
public final class Player2DecisionTransport implements DecisionTransport {
    private static final Object TEST_LOCK = new Object();
    private static volatile DecisionTransport installedTestTransport;

    private final Player2APIService service;

    public Player2DecisionTransport(Player2APIService service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    /** The installed test transport if any, else the production transport for {@code service}. */
    public static DecisionTransport forService(Player2APIService service) {
        DecisionTransport installed = installedTestTransport;
        return installed != null ? installed : new Player2DecisionTransport(service);
    }

    /** Restores the previous transport on {@link #close()}; closing twice is a no-op. */
    public interface TestTransportInstall extends AutoCloseable {
        @Override
        void close();
    }

    /** TEST ONLY. Replaces {@link #forService} until the handle is closed. Holds no data. */
    public static TestTransportInstall installTestTransport(DecisionTransport fake) {
        Objects.requireNonNull(fake, "fake");
        final DecisionTransport previous;
        synchronized (TEST_LOCK) {
            previous = installedTestTransport;
            installedTestTransport = fake;
        }
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                synchronized (TEST_LOCK) {
                    installedTestTransport = previous;
                }
            }
        };
    }

    @Override
    public DecisionSendResult send(ApiBillingContext billing, byte[] body, Player2SendBound bound,
            DecisionAttemptContext ctx) {
        Objects.requireNonNull(bound, "bound");
        // Fence check 2: the job may have waited in the executor queue past the deadline or been cancelled.
        if (bound.fence().state() != Player2SendBound.SendFence.State.OPEN || bound.remainingMs() < 1) {
            return new DecisionSendResult.NotSent(HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_QUEUED));
        }
        try {
            DecisionSendResult result = service.requestDecision(billing, body, bound, ctx);
            if (result != null) {
                return result;
            }
        } catch (RuntimeException unexpected) {
            // fall through: the closed result below, never a throw into the turn
        }
        if (bound.fence().state() == Player2SendBound.SendFence.State.COMMITTED) {
            return new DecisionSendResult.Unknown(DecisionOutcome.INTERNAL_ERROR);
        }
        bound.abort();
        return new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR);
    }
}
