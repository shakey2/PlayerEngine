package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.tasks.agentic.GatherResultToken;
import com.player2.playerengine.tasks.agentic.MineFailureToken;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Serial durable/live state-machine coordinator for acceptance, handoff, cash-in, and completion. */
public final class ChainResumeCoordinator {
    private static final long CASH_IN_LEASE_MS = TicketLeaseService.MAX_LEASE_MS;
    /** Tries to capture the evidence of an ended step, one a tick. A deadline or a stop can't end the operation meanwhile. */
    static final int MAX_TERMINAL_CAPTURES = 600;

    private final UUID coordinatorId;
    private final ChainTicketStore store;
    private final ChainResumeRuntimePort port;
    private final ChainResumeRuntimeRegistry runtimes;
    private final OperationExecutionRegistry liveOwners;
    private final CompletionOwnerRegistry completionOwners;
    private final TicketLeaseService leases;
    private final RecoveryFaultInjector faults;
    private final ConcurrentHashMap<UUID, Boolean> acceptanceGuards = new ConcurrentHashMap<>();
    private volatile PreparedTaskHook preparedTaskHook;
    private volatile BiConsumer<UUID, ChainTicket.TerminalOutcome> terminalOutcomeObserver;
    /** Operations whose committed terminal outcome was published to the observer (removed with the runtime entry). */
    private final Set<UUID> terminalOutcomesObserved = ConcurrentHashMap.newKeySet();

    public ChainResumeCoordinator(
            UUID coordinatorId,
            ChainTicketStore store,
            ChainResumeRuntimePort port,
            ChainResumeRuntimeRegistry runtimes,
            OperationExecutionRegistry liveOwners,
            CompletionOwnerRegistry completionOwners,
            TicketLeaseService leases,
            RecoveryFaultInjector faults
    ) {
        this.coordinatorId = Objects.requireNonNull(coordinatorId, "coordinatorId");
        this.store = Objects.requireNonNull(store, "store");
        this.port = Objects.requireNonNull(port, "port");
        this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
        this.liveOwners = Objects.requireNonNull(liveOwners, "liveOwners");
        this.completionOwners = Objects.requireNonNull(completionOwners, "completionOwners");
        this.leases = Objects.requireNonNull(leases, "leases");
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    /** Installs the optional durable-before-task-install route binder after the world runtime is wired. */
    public void setPreparedTaskHook(PreparedTaskHook hook) {
        this.preparedTaskHook = Objects.requireNonNull(hook, "hook");
    }

    /**
     * Installs the observation-only terminal listener: it sees each operation's committed terminal outcome exactly
     * once, whether or not a physical root is still attached, before runtime cleanup and the terminal callback. It
     * cannot change the ticket, the cleanup or the callback; a listener failure is ignored.
     */
    public void setTerminalOutcomeObserver(BiConsumer<UUID, ChainTicket.TerminalOutcome> observer) {
        this.terminalOutcomeObserver = Objects.requireNonNull(observer, "observer");
    }

    /** Durable PLAN_ACCEPTING acknowledgement precedes every live installation and gate open. */
    public CompletionStage<Result> acceptAsync(
            ChainTicket accepting,
            Consumer<ChainTicket.TerminalOutcome> callback,
            long nowEpochMs
    ) {
        Objects.requireNonNull(accepting, "accepting");
        Objects.requireNonNull(callback, "callback");
        UUID operationId = accepting.operationId();
        if (accepting.state() != ChainTicketState.PLAN_ACCEPTING
                || nowEpochMs >= accepting.budget().absoluteHardDeadlineEpochMs()) {
            return completed(Result.rejected(operationId, "acceptance_not_eligible"));
        }
        if (acceptanceGuards.putIfAbsent(operationId, Boolean.TRUE) != null) {
            return completed(Result.busy(operationId));
        }
        OperationMutationGate gate = new OperationMutationGate(operationId);
        ChainResumeRuntimeRegistry.Entry entry = new ChainResumeRuntimeRegistry.Entry(
                operationId, accepting.identity().executionId(), gate);
        if (!runtimes.register(entry)
                || !completionOwners.registerInactive(accepting.ownership().completionOwnerKey(), callback)) {
            runtimes.remove(operationId, entry);
            acceptanceGuards.remove(operationId);
            return completed(Result.rejected(operationId, "acceptance_identity_in_use"));
        }
        if (!entry.tryBeginTransition()) {
            completionOwners.removeInactive(accepting.ownership().completionOwnerKey());
            runtimes.remove(operationId, entry);
            acceptanceGuards.remove(operationId);
            return completed(Result.busy(operationId));
        }
        CompletionStage<Result> stage = store.createAsync(accepting, gate).thenCompose(created -> {
            if (!created.committed()) {
                completionOwners.removeInactive(accepting.ownership().completionOwnerKey());
                runtimes.remove(operationId, entry);
                return completed(Result.fromMutation(created));
            }
            return startInitialAsync(entry, created.publishedTicket(), nowEpochMs);
        });
        return stage.whenComplete((ignored, failure) -> {
            acceptanceGuards.remove(operationId);
            entry.endTransition();
        });
    }

    /**
     * Rebuilds the original task on the same durable operation after schematic startup disposition.
     * This path deliberately performs no store create/adoption and requires the caller to have
     * already rebound the exact live session and durable claim authority in the runtime port.
     */
    public CompletionStage<Result> reattachOriginalAsync(
            ChainTicket retained,
            java.util.function.Consumer<ChainTicket.TerminalOutcome> callback,
            long nowEpochMs
    ) {
        Objects.requireNonNull(retained, "retained");
        Objects.requireNonNull(callback, "callback");
        ChainTicket current = store.get(retained.operationId()).orElse(null);
        if (current == null || !current.immutableFoundationEquals(retained)
                || current.state() != ChainTicketState.WAITING_CONTEXT) {
            return completed(Result.rejected(retained.operationId(), "reattach_not_eligible"));
        }
        if (!SchematicBuildRecoveryContract.isRestartReattachEligible(current)) {
            return completed(Result.rejected(retained.operationId(), "reattach_contract_not_authenticated"));
        }
        if (!SchematicBuildRecoveryContract.beforeOriginalDeadline(current, nowEpochMs)) {
            return expireRetainedAsync(current, nowEpochMs);
        }
        UUID operationId = retained.operationId();
        if (acceptanceGuards.putIfAbsent(operationId, Boolean.TRUE) != null) {
            return completed(Result.busy(operationId));
        }
        OperationMutationGate gate = new OperationMutationGate(operationId);
        ChainResumeRuntimeRegistry.Entry entry = new ChainResumeRuntimeRegistry.Entry(
                operationId, retained.identity().executionId(), gate);
        if (!runtimes.register(entry)
                || !completionOwners.registerInactive(retained.ownership().completionOwnerKey(), callback)) {
            runtimes.remove(operationId, entry);
            acceptanceGuards.remove(operationId);
            return completed(Result.rejected(operationId, "reattach_identity_in_use"));
        }
        UUID attemptId = retained.checkpoint().current() == null
                ? retained.recordNonce() : retained.checkpoint().current().attemptId();
        if (completionOwners.compareAndSet(retained.ownership().completionOwnerKey(),
                CompletionOwnerRegistry.OwnerState.INACTIVE,
                CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, attemptId)
                != CompletionOwnerRegistry.CasResult.CHANGED
                || completionOwners.compareAndSet(retained.ownership().completionOwnerKey(),
                CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                CompletionOwnerRegistry.OwnerState.TICKET_OWNED, attemptId)
                != CompletionOwnerRegistry.CasResult.CHANGED) {
            completionOwners.removeInactive(retained.ownership().completionOwnerKey());
            runtimes.remove(operationId, entry);
            acceptanceGuards.remove(operationId);
            return completed(Result.rejected(operationId, "reattach_callback_owner_invalid"));
        }
        long leaseExpiry = Math.min(retained.budget().absoluteHardDeadlineEpochMs(),
                Math.addExact(nowEpochMs, CASH_IN_LEASE_MS));
        CompletionStage<Result> stage = transitionAsync(retained, ChainTicketState.VALIDATING,
                    retained.checkpoint(), retained.claims(), retained.recovery(), coordinatorId,
                    leaseExpiry, retained.completion(), gate).thenCompose(validating -> {
                if (!validating.committed()) return completed(validating);
                return transitionAsync(validating.ticket(), ChainTicketState.RESUME_READY,
                        validating.ticket().checkpoint(), validating.ticket().claims(),
                        validating.ticket().recovery(), coordinatorId,
                        validating.ticket().ownership().leaseExpiryEpochMs(),
                        validating.ticket().completion(), gate);
            }).thenCompose(ready -> {
                if (!ready.committed()) return completed(ready);
                ChainResumeRuntimePort.Preparation preparation;
                try {
                    preparation = port.prepareOriginalResume(ready.ticket());
                } catch (RuntimeException failure) {
                    preparation = ChainResumeRuntimePort.Preparation.failed("resume_prepare_fault");
                }
                if (preparation.status() != ChainResumeRuntimePort.Status.OK) {
                    if ("schematic_material_authority_pending".equals(preparation.reasonToken())) {
                        String deferredReason = preparation.reasonToken();
                        return transitionAsync(ready.ticket(), ChainTicketState.WAITING_CONTEXT,
                                ready.ticket().checkpoint(), ready.ticket().claims(),
                                ready.ticket().recovery(), null, 0L,
                                ready.ticket().completion(), gate).thenApply(deferred -> {
                            cleanupReattachRegistration(entry, retained.ownership().completionOwnerKey(),
                                    attemptId);
                            return deferred.committed()
                                    ? Result.deferred(deferred.ticket(), deferredReason)
                                    : deferred;
                        });
                    }
                    return terminalAsync(entry, ready.ticket(), ChainTicketState.FAILED,
                            preparation.reasonToken(), nowEpochMs);
                }
                return installPreparedAsync(entry, ready.ticket(), preparation.task(),
                        ChainTicketState.RUNNING,
                        CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                        CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, nowEpochMs);
            });
        return stage.whenComplete((ignored, failure) -> {
            acceptanceGuards.remove(operationId);
            if (failure != null) cleanupReattachRegistration(entry,
                    retained.ownership().completionOwnerKey(), attemptId);
        });
    }

    /**
     * Durably settles a retained schematic whose original deadline has elapsed while no exact
     * owner/controller is available.  This path deliberately does not register a synthetic
     * callback owner: the persisted completion outbox is the settlement authority after restart,
     * and the normal outbox dispatcher will deliver it when its destination is available.
     */
    public CompletionStage<Result> expireRetainedAsync(ChainTicket retained, long nowEpochMs) {
        ChainTicket current = store.get(Objects.requireNonNull(retained, "retained").operationId()).orElse(null);
        if (current != null && nowEpochMs < current.budget().absoluteHardDeadlineEpochMs()) {
            return completed(Result.deferred(current, "deadline_not_reached"));
        }
        return settleRetainedAsync(retained, current, ChainTicketState.FAILED, "deadline_expired", nowEpochMs);
    }

    /** Settles a retained schematic in the same way when the player stops her before it went on. */
    public CompletionStage<Result> cancelRetainedAsync(ChainTicket retained, long nowEpochMs) {
        ChainTicket current = store.get(Objects.requireNonNull(retained, "retained").operationId()).orElse(null);
        return settleRetainedAsync(retained, current, ChainTicketState.CANCELLED, "cancelled", nowEpochMs);
    }

    private CompletionStage<Result> settleRetainedAsync(
            ChainTicket retained, ChainTicket current, ChainTicketState end, String reasonToken, long nowEpochMs) {
        if (current == null || !SchematicBuildRecoveryContract.isRestartReattachEligible(current)
                || !current.immutableFoundationEquals(retained)
                || current.state() != ChainTicketState.WAITING_CONTEXT) {
            return completed(Result.rejected(retained.operationId(), "retained_not_eligible"));
        }
        UUID operationId = current.operationId();
        if (acceptanceGuards.putIfAbsent(operationId, Boolean.TRUE) != null) {
            return completed(Result.busy(operationId));
        }
        OperationMutationGate gate = new OperationMutationGate(operationId);
        CompletionStage<Result> stage;
        try {
            stage = store.compareAndSetAsync(operationId, ChainTicketStore.ExpectedVersion.of(current),
                    (latest, nonce) -> latest.terminalize(
                            end, reasonToken, nowEpochMs,
                            latest.identity().completionReceiptId(), nonce), gate)
                    .thenApply(Result::fromMutation);
        } catch (RuntimeException failure) {
            acceptanceGuards.remove(operationId);
            return completed(Result.rejected(operationId, "retained_write_failed"));
        }
        return stage.handle((result, failure) -> failure == null
                        ? result : Result.rejected(operationId, "retained_write_ambiguous"))
                .whenComplete((ignored, failure) -> acceptanceGuards.remove(operationId));
    }

    private static String preparedTaskFailureReason(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        if (cause instanceof TicketWriteBarrier.ScopeBindingException binding) {
            return binding.reasonToken();
        }
        return "elliegps_scope_unavailable";
    }

    private CompletionStage<Result> handlePreparedTaskFailure(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            Throwable failure,
            long nowEpochMs) {
        String reason = preparedTaskFailureReason(failure);
        if ("elliegps_scope_unavailable".equals(reason)
                && (ticket.state() == ChainTicketState.RESUME_READY
                || ticket.state() == ChainTicketState.RECOVERY_PLANNED)) {
            if (nowEpochMs >= ticket.budget().absoluteHardDeadlineEpochMs()) {
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "hard_deadline_exhausted", nowEpochMs);
            }
            return waitForContextAsync(ticket, reason, entry.gate());
        }
        return terminalAsync(entry, ticket, ChainTicketState.FAILED, reason, nowEpochMs);
    }

    private static CompletionStage<ChainTicket> invokePreparedTaskHook(
            PreparedTaskHook hook,
            ChainTicket ticket,
            ChainResumeRuntimePort.PreparedTask task,
            OperationMutationGate gate) {
        try {
            return Objects.requireNonNull(
                    hook.beforeInstall(ticket, task, gate), "prepared-task hook result");
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @FunctionalInterface
    public interface PreparedTaskHook {
        CompletionStage<ChainTicket> beforeInstall(
                ChainTicket ticket, ChainResumeRuntimePort.PreparedTask task,
                OperationMutationGate gate);
    }

    private record PreparedTaskOutcome(ChainTicket ticket, Throwable failure) {}

    /** Ticks only the exact gated root and durably commits every boundary before another child opens. */
    public CompletionStage<Result> tickAsync(UUID operationId, long nowEpochMs) {
        return guarded(operationId, true, entry -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            OperationGatedTask root = entry.root();
            OperationExecutionRegistry.LiveOwner owner = entry.liveOwner();
            if (ticket == null || root == null || owner == null) {
                return completed(Result.rejected(operationId, "tick_not_eligible"));
            }
            ChainResumeRuntimeRegistry.ActiveTickJournal retained = entry.pendingActiveTickJournal();
            if (retained != null) {
                // Already-consumed ticks settle before deadline handling or any new physical tick.
                return journalRetainedActiveTicksAsync(entry, ticket, owner, retained, nowEpochMs);
            }
            if (!ticket.state().isMutating()) {
                return completed(Result.rejected(operationId, "tick_not_eligible"));
            }
            if (nowEpochMs >= ticket.budget().absoluteHardDeadlineEpochMs()) {
                root.closeAndQuiesce();
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "hard_deadline_exhausted", nowEpochMs);
            }
            if (ticket.recovery().retryBudget().remainingActiveTickBudget() == 0L) {
                root.closeAndQuiesce();
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "active_tick_budget_exhausted", nowEpochMs);
            }
            ChainResumeRuntimePort.TickResult tick = root.tick();
            if (tick.status() == ChainResumeRuntimePort.TickStatus.PAUSED) {
                return completed(Result.noChange(ticket, tick.reasonToken()));
            }
            if (tick.status() == ChainResumeRuntimePort.TickStatus.RUNNING) {
                if (tick.activeTicksConsumed() == 0L) {
                    return completed(Result.noChange(ticket, "running"));
                }
                root.closeAndHold();
                ChainResumeRuntimeRegistry.ActiveTickJournal pending = entry.retainActiveTickJournal(
                        tick.activeTicksConsumed(), nowEpochMs, root, owner);
                return journalRetainedActiveTicksAsync(entry, ticket, owner, pending, nowEpochMs);
            }
            if (tick.status().isTerminal()) {
                ChainTicketState terminal = switch (tick.status()) {
                    case TERMINAL_SUCCEEDED -> ChainTicketState.SUCCEEDED;
                    case TERMINAL_CANCELLED -> ChainTicketState.CANCELLED;
                    case TERMINAL_FAILED -> ChainTicketState.FAILED;
                    default -> throw new IllegalStateException("non-terminal tick status");
                };
                RecoveryRetryBudget.Update spent = ticket.recovery().retryBudget()
                        .spendActiveTicks(nowEpochMs, tick.activeTicksConsumed());
                if (!spent.allowed()) {
                    return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                            spent.status().name().toLowerCase(), nowEpochMs);
                }
                return settleTerminalAsync(entry, ticket, entry.retainTerminalSettlement(
                        terminal, normalizeTerminalReason(ticket, terminal, tick.reasonToken()),
                        nowEpochMs, tick));
            }
            return commitStepBoundaryAsync(entry, ticket, owner, tick, nowEpochMs);
        });
    }

    /** RUNNING/REPLAYING/REACQUIRING -> durable ticket ownership -> reaction. */
    public CompletionStage<Result> beginHandoffAsync(
            UUID operationId,
            String causeToken,
            String reactionKindToken,
            long nowEpochMs
    ) {
        RecoverySchema.requireToken(causeToken, "causeToken");
        RecoverySchema.requireToken(reactionKindToken, "reactionKindToken");
        return guarded(operationId, entry -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            OperationGatedTask root = entry.root();
            OperationExecutionRegistry.LiveOwner owner = entry.liveOwner();
            if (ticket == null || root == null || owner == null
                    || (ticket.state() != ChainTicketState.RUNNING
                    && ticket.state() != ChainTicketState.REPLAYING
                    && ticket.state() != ChainTicketState.REACQUIRING)) {
                return completed(Result.rejected(operationId, "handoff_not_eligible"));
            }
            root.closeAndQuiesce();
            ChainResumeRuntimePort.HandoffCapture capture;
            try {
                capture = port.captureHandoff(ticket, root.current(), causeToken);
            } catch (RuntimeException failure) {
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "handoff_capture_fault", nowEpochMs);
            }
            if (capture.status() != ChainResumeRuntimePort.Status.OK) {
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        capture.reasonToken(), nowEpochMs);
            }
            RecoveryRetryBudget.Update spent = spendCapturedActiveTicks(ticket.recovery().retryBudget(),
                    capture.checkpoint().current(), 0L, nowEpochMs);
            if (!spent.allowed()) {
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        spent.status().name().toLowerCase(), nowEpochMs);
            }
            ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(ticket.recovery().overlay(),
                    spent.budget(), ticket.recovery().nextEligibleTick(), ticket.recovery().statusReasonToken());
            return transitionAsync(ticket, ChainTicketState.QUIESCING, capture.checkpoint(),
                    ticket.claims(), recovery, ticket.ownership().leaseOwner(),
                    ticket.ownership().leaseExpiryEpochMs(), ticket.completion(), entry.gate())
                    .thenCompose(quiescing -> {
                        if (!quiescing.committed()) return completed(quiescing);
                        ChainTicket quiescingTicket = quiescing.ticket();
                        return transitionAsync(quiescingTicket, ChainTicketState.HANDOFF_PREPARED,
                                quiescingTicket.checkpoint(), quiescingTicket.claims(),
                                quiescingTicket.recovery(), quiescingTicket.ownership().leaseOwner(),
                                quiescingTicket.ownership().leaseExpiryEpochMs(),
                                quiescingTicket.completion(), entry.gate());
                    })
                    .thenCompose(prepared -> {
                        if (!prepared.committed()) return completed(prepared);
                        ChainTicket preparedTicket = prepared.ticket();
                        return transferCallbackToTicket(preparedTicket, owner.attemptId())
                                ? transitionAsync(preparedTicket, ChainTicketState.HANDOFF_OWNED,
                                        preparedTicket.checkpoint(), preparedTicket.claims(),
                                        preparedTicket.recovery(), preparedTicket.ownership().leaseOwner(),
                                        preparedTicket.ownership().leaseExpiryEpochMs(),
                                        preparedTicket.completion(), entry.gate())
                                : failedStage(operationId, "callback_handoff_failed");
                    })
                    .thenCompose(owned -> {
                        if (!owned.committed()) return completed(owned);
                        ChainTicket ownedTicket = owned.ticket();
                        if (!detachLive(entry, root, owner)) {
                            return terminalAsync(entry, ownedTicket, ChainTicketState.FAILED,
                                    "exact_root_detach_failed", nowEpochMs);
                        }
                        ChainResumeRuntimePort.ReactionInstall reaction;
                        try {
                            faults.at(RecoveryFaultInjector.Hook.BEFORE_REACTION_INSTALL,
                                    owner.attemptId());
                            reaction = port.installReaction(operationId, reactionKindToken);
                            if (reaction.status() == ChainResumeRuntimePort.Status.OK) {
                                entry.setReaction(reaction.reaction());
                            }
                            faults.at(RecoveryFaultInjector.Hook.AFTER_REACTION_INSTALL,
                                    owner.attemptId());
                        } catch (RecoveryFaultInjector.InjectedFault injected) {
                            return terminalAsync(entry, ownedTicket, ChainTicketState.FAILED,
                                    injectedReason(injected), nowEpochMs);
                        } catch (RuntimeException failure) {
                            return terminalAsync(entry, ownedTicket, ChainTicketState.FAILED,
                                    "reaction_install_fault", nowEpochMs);
                        }
                        if (reaction.status() != ChainResumeRuntimePort.Status.OK) {
                            return terminalAsync(entry, ownedTicket, ChainTicketState.FAILED,
                                    reaction.reasonToken(), nowEpochMs);
                        }
                        return transitionAsync(ownedTicket, ChainTicketState.INTERRUPTION_ACTIVE,
                                ownedTicket.checkpoint(), ownedTicket.claims(), ownedTicket.recovery(),
                                ownedTicket.ownership().leaseOwner(),
                                ownedTicket.ownership().leaseExpiryEpochMs(),
                                ownedTicket.completion(), entry.gate());
                    });
        });
    }

    /** Reaction termination is acknowledged before the leaseable PENDING_CASH_IN state is published. */
    public CompletionStage<Result> reactionCompletedAsync(UUID operationId) {
        return guarded(operationId, entry -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            ChainResumeRuntimePort.ReactionHandle reaction = entry.reaction();
            if (ticket == null || ticket.state() != ChainTicketState.INTERRUPTION_ACTIVE || reaction == null) {
                return completed(Result.rejected(operationId, "reaction_not_active"));
            }
            ChainResumeRuntimePort.PortResult stopped;
            try {
                faults.at(RecoveryFaultInjector.Hook.BEFORE_REACTION_TERMINAL,
                        ticket.checkpoint().current().attemptId());
                stopped = port.markReactionTerminal(reaction);
                faults.at(RecoveryFaultInjector.Hook.AFTER_REACTION_TERMINAL,
                        ticket.checkpoint().current().attemptId());
            } catch (RecoveryFaultInjector.InjectedFault injected) {
                return completed(Result.rejected(operationId, injectedReason(injected)));
            } catch (RuntimeException failure) {
                return completed(Result.rejected(operationId, "reaction_terminal_fault"));
            }
            if (!stopped.succeeded()) return completed(Result.rejected(operationId, stopped.reasonToken()));
            return transitionAsync(ticket, ChainTicketState.PENDING_CASH_IN,
                    ticket.checkpoint(), ticket.claims(), ticket.recovery(), null, 0L,
                    ticket.completion(), entry.gate()).thenApply(result -> {
                if (result.committed()) entry.takeReaction();
                return result;
            });
        });
    }

    /** Validates live state, plans bounded recovery, or restores the original target on the same ticket. */
    public CompletionStage<Result> cashInAsync(UUID operationId, long nowEpochMs) {
        return guarded(operationId, entry -> cashInGuardedAsync(entry, nowEpochMs));
    }

    public CompletionStage<Result> cancelAsync(UUID operationId, String reasonToken, long nowEpochMs) {
        RecoverySchema.requireToken(reasonToken, "reasonToken");
        return guarded(operationId, entry -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            return ticket == null ? completed(Result.rejected(operationId, "ticket_not_found"))
                    : terminalAsync(entry, ticket, ChainTicketState.CANCELLED, reasonToken, nowEpochMs);
        });
    }

    /** Completes a crash-visible immutable COMPLETING envelope without re-running any task. */
    public CompletionStage<Result> finalizeCompletingAsync(UUID operationId) {
        return guarded(operationId, true, entry -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            if (ticket == null || ticket.state() != ChainTicketState.COMPLETING
                    || !ticket.completion().isDurablyComplete()) {
                return completed(Result.rejected(operationId, "completing_not_finalizable"));
            }
            return finalizeCompletingEntryAsync(entry, ticket);
        });
    }

    /** Retries only same-process cleanup/callback after an already durable terminal transition. */
    public CompletionStage<Result> finalizeTerminalRuntimeAsync(UUID operationId) {
        return guarded(operationId, true, entry -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            return ticket == null || !ticket.state().isTerminal()
                    ? completed(Result.rejected(operationId, "terminal_not_finalizable"))
                    : finishCallbackAndOutbox(entry, Result.committed(ticket));
        });
    }

    private CompletionStage<Result> startInitialAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            long nowEpochMs
    ) {
        ChainResumeRuntimePort.Preparation preparation;
        try {
            preparation = port.prepareInitial(ticket);
        } catch (RuntimeException failure) {
            preparation = ChainResumeRuntimePort.Preparation.failed("initial_prepare_fault");
        }
        if (preparation.status() != ChainResumeRuntimePort.Status.OK) {
            UUID attemptId = ticket.checkpoint().current() == null
                    ? ticket.recordNonce() : ticket.checkpoint().current().attemptId();
            promoteInactiveForFailure(ticket, attemptId);
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    preparation.reasonToken(), nowEpochMs);
        }
        return installPreparedAsync(entry, ticket, preparation.task(), ChainTicketState.RUNNING,
                CompletionOwnerRegistry.OwnerState.INACTIVE, CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                nowEpochMs);
    }

    private CompletionStage<Result> installPreparedAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainResumeRuntimePort.PreparedTask task,
            ChainTicketState target,
            CompletionOwnerRegistry.OwnerState callbackFrom,
            CompletionOwnerRegistry.OwnerState callbackTo,
            long nowEpochMs
    ) {
        PreparedTaskHook hook = preparedTaskHook;
        if (hook == null) {
            return installPreparedBoundAsync(entry, ticket, task, target, callbackFrom,
                    callbackTo, nowEpochMs);
        }
        CompletionStage<ChainTicket> prepared;
        try {
            prepared = Objects.requireNonNull(
                    hook.beforeInstall(ticket, task, entry.gate()), "prepared-task hook result");
        } catch (RuntimeException failure) {
            return handlePreparedTaskFailure(entry, ticket, failure, nowEpochMs);
        }
        return prepared.handle(PreparedTaskOutcome::new).thenCompose(outcome ->
                outcome.failure() == null
                        ? installPreparedBoundAsync(entry, Objects.requireNonNull(
                                outcome.ticket(), "prepared-task ticket"), task, target,
                                callbackFrom, callbackTo, nowEpochMs)
                        : handlePreparedTaskFailure(entry, ticket, outcome.failure(), nowEpochMs));
    }

    private CompletionStage<Result> installPreparedBoundAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainResumeRuntimePort.PreparedTask task,
            ChainTicketState target,
            CompletionOwnerRegistry.OwnerState callbackFrom,
            CompletionOwnerRegistry.OwnerState callbackTo,
            long nowEpochMs
    ) {
        if (nowEpochMs >= ticket.budget().absoluteHardDeadlineEpochMs()) {
            promoteInitialInstallFailure(ticket, task.attemptId(), callbackFrom);
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    "hard_deadline_exhausted", nowEpochMs);
        }
        OperationExecutionRegistry.AcquireResult acquired = liveOwners.acquire(
                ticket.operationId(), ticket.identity().executionId(), task.attemptId());
        if (acquired.status() != OperationExecutionRegistry.AcquireStatus.ACQUIRED) {
            promoteInitialInstallFailure(ticket, task.attemptId(), callbackFrom);
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    "live_owner_acquire_failed", nowEpochMs);
        }
        OperationGatedTask root = new OperationGatedTask(ticket.operationId(),
                ticket.identity().executionId(), entry.gate(), port);
        if (!root.installPrepared(task)) {
            liveOwners.release(ticket.operationId(), acquired.owner().ownerToken(), task.attemptId());
            promoteInitialInstallFailure(ticket, task.attemptId(), callbackFrom);
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    "gated_root_prepare_failed", nowEpochMs);
        }
        entry.installRoot(root, acquired.owner());
        ChainTicket.CheckpointGroup checkpoint = withCurrent(ticket.checkpoint(), task.checkpoint());
        return transitionAsync(ticket, target, checkpoint, ticket.claims(), ticket.recovery(),
                acquired.owner().ownerToken(), ticket.budget().absoluteHardDeadlineEpochMs(),
                ticket.completion(), entry.gate()).thenCompose(committed -> {
            if (!committed.committed()) {
                promoteInitialInstallFailure(ticket, task.attemptId(), callbackFrom);
                if (!detachLive(entry, root, acquired.owner())) {
                    return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                            "running_transition_cleanup_failed", nowEpochMs);
                }
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "running_transition_failed", nowEpochMs);
            }
            ChainResumeRuntimePort.PortResult installed;
            boolean recoveredInstall = callbackFrom != CompletionOwnerRegistry.OwnerState.INACTIVE;
            try {
                if (recoveredInstall) {
                    faults.at(RecoveryFaultInjector.Hook.BEFORE_RECOVERED_TASK_INSTALL,
                            task.attemptId());
                }
                faults.at(RecoveryFaultInjector.Hook.BEFORE_GATED_ROOT_INSTALL, task.attemptId());
                installed = port.installGatedRoot(root);
                faults.at(RecoveryFaultInjector.Hook.AFTER_GATED_ROOT_INSTALL, task.attemptId());
                if (recoveredInstall) {
                    faults.at(RecoveryFaultInjector.Hook.AFTER_RECOVERED_TASK_INSTALL,
                            task.attemptId());
                }
            } catch (RecoveryFaultInjector.InjectedFault injected) {
                installed = ChainResumeRuntimePort.PortResult.failed(injectedReason(injected));
            } catch (RuntimeException failure) {
                installed = ChainResumeRuntimePort.PortResult.failed("root_install_fault");
            }
            ChainTicket installedTicket = store.get(ticket.operationId()).orElse(committed.ticket());
            if (!installed.succeeded()) {
                promoteInitialInstallFailure(installedTicket, task.attemptId(), callbackFrom);
                if (!detachLive(entry, root, acquired.owner())) {
                    return terminalAsync(entry, installedTicket, ChainTicketState.FAILED,
                            "root_install_cleanup_failed", nowEpochMs);
                }
                return terminalAsync(entry, installedTicket, refusalEnd(installed),
                        installed.reasonToken(), nowEpochMs);
            }
            boolean callbackOwned = callbackFrom == callbackTo
                    ? completionOwners.state(installedTicket.ownership().completionOwnerKey()) == callbackFrom
                    : completionOwners.compareAndSet(
                            installedTicket.ownership().completionOwnerKey(),
                            callbackFrom, callbackTo, task.attemptId())
                            == CompletionOwnerRegistry.CasResult.CHANGED;
            if (!callbackOwned) {
                promoteInitialInstallFailure(installedTicket, task.attemptId(), callbackFrom);
                if (!detachLive(entry, root, acquired.owner())) {
                    return terminalAsync(entry, installedTicket, ChainTicketState.FAILED,
                            "callback_owner_cleanup_failed", nowEpochMs);
                }
                return terminalAsync(entry, installedTicket, ChainTicketState.FAILED,
                        "callback_owner_cas_failed", nowEpochMs);
            }
            if (!root.open(installedTicket, acquired.owner(), nowEpochMs, faults)) {
                return terminalAsync(entry, installedTicket, ChainTicketState.FAILED,
                        "mutation_gate_open_failed", nowEpochMs);
            }
            return completed(Result.committed(installedTicket));
        });
    }

    /** A stop or another job that came before the step is no failure of the plan. */
    private static ChainTicketState refusalEnd(ChainResumeRuntimePort.PortResult refused) {
        return "cancelled".equals(refused.reasonToken()) ? ChainTicketState.CANCELLED : ChainTicketState.FAILED;
    }

    private CompletionStage<Result> journalActiveTicksAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            long consumed,
            long accountingEpochMs,
            long terminalEpochMs
    ) {
        RecoveryRetryBudget.Update spent = ticket.recovery().retryBudget()
                .spendActiveTicks(accountingEpochMs, consumed);
        if (!spent.allowed()) {
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    spent.status().name().toLowerCase(), terminalEpochMs);
        }
        RecoveryCheckpoint current = ticket.checkpoint().current();
        RecoveryCheckpoint reduced = copyCheckpoint(current,
                Math.subtractExact(current.remainingActiveTickBudget(), consumed));
        ChainTicket.CheckpointGroup checkpoint = withCurrent(ticket.checkpoint(), reduced);
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(ticket.recovery().overlay(),
                spent.budget(), ticket.recovery().nextEligibleTick(), ticket.recovery().statusReasonToken());
        return journalAsync(ticket, checkpoint, ticket.claims(), recovery, entry.gate());
    }

    /**
     * Persists an already-consumed active-tick delta exactly once. Retryable ticket-write races
     * retain the delta and keep the physical root closed; only the successful budget journal may
     * acknowledge the delta and reopen that exact root.
     */
    private CompletionStage<Result> journalRetainedActiveTicksAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            OperationExecutionRegistry.LiveOwner owner,
            ChainResumeRuntimeRegistry.ActiveTickJournal pending,
            long nowEpochMs
    ) {
        if (ticket.state() == ChainTicketState.COMPLETING
                && ticket.completion().isDurablyComplete()) {
            return finalizeCompletingEntryAsync(entry, ticket);
        }
        if (ticket.state().isTerminal()) {
            return finishCallbackAndOutbox(entry, Result.committed(ticket));
        }
        if (!ticket.state().isMutating()) {
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    "active_tick_journal_state_conflict", nowEpochMs);
        }
        if (pending.state() == ChainResumeRuntimeRegistry.ActiveTickJournalState.JOURNALED_PENDING_OPEN) {
            return reopenJournaledActiveTicksAsync(entry, owner, pending, nowEpochMs);
        }
        return journalActiveTicksAsync(entry, ticket, pending.consumed(),
                pending.consumedEpochMs(), nowEpochMs).thenCompose(result -> {
            // A budget/deadline terminal may have durably cleaned the runtime and its pending state.
            if (entry.pendingActiveTickJournal() != pending) return completed(result);
            if (!result.committed()) {
                ChainTicket latest = store.get(ticket.operationId()).orElse(null);
                if (retryableActiveTickJournal(result.reasonToken(), latest, entry, owner, pending)) {
                    return completed(Result.noChange(latest, "active_tick_journal_pending"));
                }
                return completed(result);
            }
            if (!result.ticket().state().isMutating()) return completed(result);
            ChainResumeRuntimeRegistry.ActiveTickJournal journaled =
                    entry.markActiveTickJournalDurable(pending);
            return reopenJournaledActiveTicksAsync(entry, owner, journaled, nowEpochMs);
        });
    }

    private CompletionStage<Result> reopenJournaledActiveTicksAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            OperationExecutionRegistry.LiveOwner owner,
            ChainResumeRuntimeRegistry.ActiveTickJournal journaled,
            long nowEpochMs
    ) {
        ChainTicket latest = store.get(entry.operationId()).orElse(null);
        if (latest == null) return completed(Result.rejected(entry.operationId(), "ticket_not_found"));
        if (latest.state() == ChainTicketState.COMPLETING
                && latest.completion().isDurablyComplete()) {
            return finalizeCompletingEntryAsync(entry, latest);
        }
        if (latest.state().isTerminal()) {
            return finishCallbackAndOutbox(entry, Result.committed(latest));
        }
        if (!latest.state().isMutating()) {
            return terminalAsync(entry, latest, ChainTicketState.FAILED,
                    "active_tick_journal_state_conflict", nowEpochMs);
        }
        if (nowEpochMs >= latest.budget().absoluteHardDeadlineEpochMs()) {
            return terminalAsync(entry, latest, ChainTicketState.FAILED,
                    "hard_deadline_exhausted", nowEpochMs);
        }
        if (latest.recovery().retryBudget().remainingActiveTickBudget() == 0L) {
            return terminalAsync(entry, latest, ChainTicketState.FAILED,
                    "active_tick_budget_exhausted", nowEpochMs);
        }
        OperationGatedTask root = entry.root();
        if (root != journaled.root() || entry.liveOwner() != owner
                || !latest.identity().executionId().equals(journaled.executionId())
                || !owner.attemptId().equals(journaled.attemptId())) {
            return terminalAsync(entry, latest, ChainTicketState.FAILED,
                    "runtime_identity_mismatch", nowEpochMs);
        }
        if (!root.open(latest, owner, nowEpochMs, faults)) {
            return terminalAsync(entry, latest, ChainTicketState.FAILED,
                    "mutation_gate_reopen_failed", nowEpochMs);
        }
        entry.clearActiveTickJournal(journaled);
        return completed(Result.committed(latest));
    }

    private static boolean retryableActiveTickJournal(
            String reasonToken,
            ChainTicket latest,
            ChainResumeRuntimeRegistry.Entry entry,
            OperationExecutionRegistry.LiveOwner owner,
            ChainResumeRuntimeRegistry.ActiveTickJournal pending
    ) {
        boolean retryableWriteRace = "write_barrier_busy".equals(reasonToken)
                || "write_queue_full".equals(reasonToken)
                || "stale_state".equals(reasonToken)
                || "stale_revision".equals(reasonToken)
                || "stale_nonce".equals(reasonToken);
        RecoveryCheckpoint current = latest == null ? null : latest.checkpoint().current();
        return retryableWriteRace
                && latest != null
                && latest.state().isMutating()
                && latest.identity().executionId().equals(entry.executionId())
                && current != null
                && current.attemptId().equals(owner.attemptId())
                && pending.root() == entry.root()
                && pending.attemptId().equals(owner.attemptId());
    }

    private CompletionStage<Result> commitStepBoundaryAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            OperationExecutionRegistry.LiveOwner owner,
            ChainResumeRuntimePort.TickResult tick,
            long nowEpochMs
    ) {
        RecoveryRetryBudget.Update spent = spendCapturedActiveTicks(ticket.recovery().retryBudget(),
                tick.boundary().checkpoint(), tick.activeTicksConsumed(), nowEpochMs);
        if (!spent.allowed()) {
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    spent.status().name().toLowerCase(), nowEpochMs);
        }
        if (ticket.state() == ChainTicketState.REACQUIRING || ticket.state() == ChainTicketState.REPLAYING) {
            RecoveryOverlay overlay = Objects.requireNonNull(ticket.recovery().overlay(), "recovery overlay")
                    .returnToValidating();
            ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(overlay, spent.budget(),
                    ticket.recovery().nextEligibleTick(), "recovery_action_complete");
            ChainTicket.CheckpointGroup checkpoint = appendBoundary(ticket.checkpoint(), tick.boundary(),
                    tick.boundary().checkpoint(), tick.receipts(), tick.frozenIdentityFingerprints());
            if (!detachLive(entry, entry.root(), owner)) {
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "exact_root_detach_failed", nowEpochMs);
            }
            return transitionAsync(ticket, ChainTicketState.VALIDATING, checkpoint, ticket.claims(), recovery,
                    coordinatorId, Math.min(ticket.budget().absoluteHardDeadlineEpochMs(),
                            Math.addExact(nowEpochMs, CASH_IN_LEASE_MS)),
                    ticket.completion(), entry.gate());
        }
        ChainResumeRuntimePort.PreparedTask next = tick.nextTask();
        if (next == null) {
            ChainResumeRuntimePort.TickResult terminalTick = new ChainResumeRuntimePort.TickResult(
                    ChainResumeRuntimePort.TickStatus.TERMINAL_SUCCEEDED, tick.operationId(),
                    tick.stepId(), tick.attemptId(), tick.boundary(), null, tick.activeTicksConsumed(),
                    tick.receipts(), tick.frozenIdentityFingerprints(), tick.reasonToken(),
                    tick.terminalTruth());
            return settleTerminalAsync(entry, ticket, entry.retainTerminalSettlement(
                    ChainTicketState.SUCCEEDED,
                    normalizeTerminalReason(ticket, ChainTicketState.SUCCEEDED, tick.reasonToken()),
                    nowEpochMs, terminalTick));
        }
        if (!ticket.operationId().equals(next.operationId())
                || !ticket.identity().executionId().equals(next.executionId())) {
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    "next_task_identity_mismatch", nowEpochMs);
        }
        ChainResumeRuntimePort.StepActivation preparedActivation;
        try {
            preparedActivation = Objects.requireNonNull(
                    port.stepActivation(ticket, next), "step activation");
        } catch (RuntimeException failure) {
            preparedActivation = ChainResumeRuntimePort.StepActivation.failed(
                    "step_activation_prepare_fault");
        }
        final ChainResumeRuntimePort.StepActivation activation = preparedActivation;
        if (activation.status() != ChainResumeRuntimePort.Status.OK) {
            return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                    activation.reasonToken(), nowEpochMs);
        }
        OperationGatedTask root = entry.root();
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(ticket.recovery().overlay(),
                spent.budget(), ticket.recovery().nextEligibleTick(), ticket.recovery().statusReasonToken());
        return store.compareAndSetAsync(ticket.operationId(), ChainTicketStore.ExpectedVersion.of(ticket),
                (current, nonce) -> stepActivationBoundaryRevision(current, tick.boundary(),
                        next.checkpoint(), tick.receipts(), tick.frozenIdentityFingerprints(),
                        activation.claims(), recovery, nonce), entry.gate())
                .thenApply(Result::fromMutation).thenCompose(result -> {
            if (!result.committed()) {
                return terminalAsync(entry, ticket, ChainTicketState.FAILED,
                        "next_boundary_write_failed", nowEpochMs);
            }
            PreparedTaskHook hook = preparedTaskHook;
            CompletionStage<ChainTicket> prepared = hook == null
                    ? CompletableFuture.completedFuture(result.ticket())
                    : invokePreparedTaskHook(hook, result.ticket(), next, entry.gate());
            return prepared.handle(PreparedTaskOutcome::new).thenCompose(outcome -> {
                if (outcome.failure() != null) {
                    return handlePreparedTaskFailure(
                            entry, result.ticket(), outcome.failure(), nowEpochMs);
                }
                ChainTicket activationTicket = Objects.requireNonNull(
                        outcome.ticket(), "prepared-task ticket");
                try {
                    faults.at(RecoveryFaultInjector.Hook.BEFORE_STEP_ACTIVATION_INSTALL,
                            next.attemptId());
                } catch (RecoveryFaultInjector.InjectedFault injected) {
                    return terminalAsync(entry, activationTicket, ChainTicketState.FAILED,
                            "step_activation_install_fault", nowEpochMs);
                }
                ChainResumeRuntimePort.PortResult installed;
                try {
                    installed = port.installStepActivation(activationTicket, next);
                } catch (RuntimeException failure) {
                    installed = ChainResumeRuntimePort.PortResult.failed(
                            "step_activation_install_fault");
                }
                if (!installed.succeeded()) {
                    return terminalAsync(entry, activationTicket, ChainTicketState.FAILED,
                            installed.reasonToken(), nowEpochMs);
                }
                try {
                    faults.at(RecoveryFaultInjector.Hook.AFTER_STEP_ACTIVATION_INSTALL,
                            next.attemptId());
                } catch (RecoveryFaultInjector.InjectedFault injected) {
                    return terminalAsync(entry, activationTicket, ChainTicketState.FAILED,
                            "step_activation_install_fault", nowEpochMs);
                }
                releaseLiveOwner(entry, root, owner);
                OperationExecutionRegistry.AcquireResult acquired = liveOwners.acquire(
                        activationTicket.operationId(), activationTicket.identity().executionId(),
                        next.attemptId());
                if (acquired.status() != OperationExecutionRegistry.AcquireStatus.ACQUIRED
                        || root == null || root.isDetached() || !root.installPrepared(next)) {
                    if (acquired.owner() != null) {
                        liveOwners.release(activationTicket.operationId(), acquired.owner().ownerToken(),
                                next.attemptId());
                    }
                    return terminalAsync(entry, activationTicket, ChainTicketState.FAILED,
                            "next_task_install_failed", nowEpochMs);
                }
                entry.installRoot(root, acquired.owner());
                ChainResumeRuntimePort.PortResult replaced;
                try {
                    replaced = port.replaceGatedRoot(root);
                } catch (RuntimeException failure) {
                    replaced = ChainResumeRuntimePort.PortResult.failed("next_root_replace_fault");
                }
                if (!replaced.succeeded()) {
                    releaseLiveOwner(entry, root, acquired.owner());
                    return terminalAsync(entry, activationTicket, refusalEnd(replaced),
                            replaced.reasonToken(), nowEpochMs);
                }
                if (!root.open(activationTicket, acquired.owner(), nowEpochMs, faults)) {
                    return terminalAsync(entry, activationTicket, ChainTicketState.FAILED,
                            "next_task_gate_open_failed", nowEpochMs);
                }
                return completed(Result.committed(activationTicket));
            });
        });
    }

    static ChainTicket stepActivationBoundaryRevision(
            ChainTicket source,
            StepBoundaryRecord boundary,
            RecoveryCheckpoint nextCheckpoint,
            List<ResourceReceipt> capturedReceipts,
            List<String> capturedFingerprints,
            ChainTicket.ClaimGroup activatedClaims,
            ChainTicket.RecoveryGroup recovery,
            UUID nextNonce
    ) {
        ChainTicket.CheckpointGroup checkpoint = appendBoundary(source.checkpoint(), boundary,
                nextCheckpoint, capturedReceipts, capturedFingerprints);
        return source.journalRevision(checkpoint, activatedClaims, recovery, nextNonce);
    }

    /** Retries bookkeeping only; a retained terminal result never polls or reopens its physical root. */
    private CompletionStage<Result> settleTerminalAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainResumeRuntimeRegistry.TerminalSettlement pending
    ) {
        if (ticket.state() == ChainTicketState.COMPLETING && ticket.completion().isDurablyComplete()) {
            return finalizeCompletingEntryAsync(entry, ticket);
        }
        if (ticket.state().isTerminal()) {
            return finishCallbackAndOutbox(entry, Result.committed(ticket));
        }
        if (pending.boundaryJournaled()) return commitTerminalAsync(entry, ticket, pending);
        ChainResumeRuntimePort.TickResult tick = pending.tick();
        if (tick.boundary() == null) {
            try {
                ChainResumeRuntimePort.TickResult captured = port.retryTerminalBoundary(
                        entry.root().current(), tick);
                if (captured != null && captured.boundary() != null) {
                    return settleTerminalAsync(entry, ticket, entry.retainTerminalBoundary(pending, captured));
                }
            } catch (RuntimeException unavailable) {
                // Counts as a missed capture.
            }
            return missedTerminalCaptureAsync(entry, ticket, pending);
        }
        RecoveryRetryBudget.Update spent = spendCapturedActiveTicks(ticket.recovery().retryBudget(),
                tick.boundary().checkpoint(), tick.activeTicksConsumed(), pending.completedEpochMs());
        if (!spent.allowed()) {
            return completed(Result.rejected(ticket.operationId(),
                    spent.status().name().toLowerCase()));
        }
        ChainTicket.CheckpointGroup nextCheckpoint = appendBoundary(
                ticket.checkpoint(), tick.boundary(), tick.boundary().checkpoint(),
                tick.receipts(), tick.frozenIdentityFingerprints());
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(ticket.recovery().overlay(),
                spent.budget(), ticket.recovery().nextEligibleTick(),
                ticket.recovery().statusReasonToken());
        if (isPreEffectSchematicTerminal(tick)) {
            if (!canCommitPreEffectFailure(ticket, tick)) {
                return completed(Result.noChange(ticket, "terminal_truth_reconciliation_pending"));
            }
            // Stage boundary/debit in memory; the first persisted terminal projection must already
            // own its immutable completion envelope. Retry results still report the durable source.
            return commitTerminalAsync(entry, ticket, pending, nextCheckpoint, recovery);
        }
        return journalAsync(ticket, nextCheckpoint, ticket.claims(), recovery, entry.gate())
                .thenCompose(journaled -> {
                    if (!journaled.committed()) return completed(journaled);
                    return commitTerminalAsync(entry, journaled.ticket(),
                            entry.markTerminalBoundaryDurable(pending));
                });
    }

    /** A build keeps its own record of how it ended and waits for it. Every other step has to end some time. */
    private CompletionStage<Result> missedTerminalCaptureAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainResumeRuntimeRegistry.TerminalSettlement pending
    ) {
        String unfit = port.unfitTerminalEvidence(entry.root().current());
        if (unfit == null && (pending.tick().terminalTruth() != null
                || entry.countMissedTerminalCapture() < MAX_TERMINAL_CAPTURES)) {
            return completed(Result.noChange(ticket, "terminal_checkpoint_capture_pending"));
        }
        return settleTerminalAsync(entry, ticket, entry.endWithoutTerminalBoundary(pending,
                normalizeTerminalReason(ticket, ChainTicketState.FAILED,
                        unfit == null ? "terminal_checkpoint_capture_failed" : unfit)));
    }

    private static boolean isPreEffectSchematicTerminal(ChainResumeRuntimePort.TickResult tick) {
        RecoveryCheckpoint checkpoint = tick.boundary().checkpoint();
        return tick.status() == ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED
                && tick.boundary().kind() == StepBoundaryRecord.BoundaryKind.BEFORE_STEP
                && checkpoint.phase() == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                && SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID.equals(checkpoint.checkpointCodecId())
                && new TypedValue.TokenValue("terminal").equals(
                        checkpoint.state().get("schematic_task_phase"));
    }

    private static boolean canCommitPreEffectFailure(
            ChainTicket ticket, ChainResumeRuntimePort.TickResult tick) {
        RecoveryCheckpoint current = ticket.checkpoint().current();
        RecoveryCheckpoint terminal = tick.boundary().checkpoint();
        SchematicBuildTruth truth = tick.terminalTruth();
        return SchematicBuildRecoveryContract.isAuthenticated(ticket)
                && current != null
                && ticket.operationId().equals(tick.operationId())
                && current.activeStepId().equals(tick.stepId())
                && current.attemptId().equals(tick.attemptId())
                && current.cursor() == terminal.cursor()
                && current.activeStepId().equals(terminal.activeStepId())
                && current.attemptId().equals(terminal.attemptId())
                && !SchematicMaterialAuthorityView.requiresPostClaimAuthority(current)
                && !SchematicMaterialAuthorityView.requiresPostClaimAuthority(terminal)
                && current.settledReceipts().isEmpty() && terminal.settledReceipts().isEmpty()
                && tick.receipts().isEmpty() && ticket.checkpoint().receiptLedger().isEmpty()
                && ticket.claims().effectIntents().isEmpty() && ticket.claims().creditIntents().isEmpty()
                && ticket.claims().desiredClaims().stream().allMatch(claim ->
                        claim.reconciledUnits() == 0L
                                && (claim.lifecycle() == DesiredClaim.DurableLifecycle.PLANNED
                                || claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE))
                && isNoEffectFailureTruth(truth)
                && ticket.operationId().equals(truth.operationId())
                && ticket.identity().completionReceiptId().equals(truth.deliveryId());
    }

    private static boolean isNoEffectFailureTruth(SchematicBuildTruth truth) {
        return truth != null && truthMatchesTerminal(ChainTicketState.FAILED, truth)
                && !truth.mutationOccurred() && truth.completedLogicalUnits() == 0
                && truth.clearedCount() == 0 && truth.placedCount() == 0 && truth.scaffoldCount() == 0;
    }

    private CompletionStage<Result> cashInGuardedAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            long nowEpochMs
    ) {
        ChainTicket current = store.get(entry.operationId()).orElse(null);
        if (current == null) return completed(Result.rejected(entry.operationId(), "ticket_not_found"));
        if (nowEpochMs >= current.budget().absoluteHardDeadlineEpochMs()) {
            return terminalAsync(entry, current, ChainTicketState.FAILED,
                    "hard_deadline_exhausted", nowEpochMs);
        }
        if (current.state() == ChainTicketState.RECOVERY_PLANNED) {
            return launchRecoveryActionAsync(entry, current, nowEpochMs);
        }
        CompletionStage<Result> leaseStage;
        if (current.state() == ChainTicketState.PENDING_CASH_IN) {
            long leaseDuration = Math.min(CASH_IN_LEASE_MS,
                    Math.subtractExact(current.budget().absoluteHardDeadlineEpochMs(), nowEpochMs));
            leaseStage = leases.acquireCashInAsync(store, current.operationId(),
                    ChainTicketStore.ExpectedVersion.of(current), coordinatorId, nowEpochMs,
                    leaseDuration, entry.gate()).thenApply(Result::fromMutation);
        } else if (current.state() == ChainTicketState.WAITING_CONTEXT) {
            leaseStage = transitionAsync(current, ChainTicketState.VALIDATING,
                    current.checkpoint(), current.claims(), current.recovery(), coordinatorId,
                    Math.min(current.budget().absoluteHardDeadlineEpochMs(),
                            Math.addExact(nowEpochMs, CASH_IN_LEASE_MS)),
                    current.completion(), entry.gate());
        } else if (current.state() == ChainTicketState.VALIDATING
                && coordinatorId.equals(current.ownership().leaseOwner())
                && current.ownership().leaseExpiryEpochMs() > nowEpochMs) {
            leaseStage = completed(Result.committed(current));
        } else {
            return completed(Result.rejected(current.operationId(), "cash_in_not_eligible"));
        }
        return leaseStage.thenCompose(leased -> {
            if (!leased.committed()) return completed(leased);
            ChainTicket validating = leased.ticket();
            if (completionOwners.state(validating.ownership().completionOwnerKey())
                    != CompletionOwnerRegistry.OwnerState.TICKET_OWNED
                    || liveOwners.hasOwner(validating.operationId())) {
                return terminalAsync(entry, validating, ChainTicketState.FAILED,
                        "cash_in_ownership_invalid", nowEpochMs);
            }
            ChainResumeRuntimePort.CashInObservation observation;
            try {
                observation = port.observeForCashIn(validating);
            } catch (RuntimeException failure) {
                return waitForContextAsync(validating, "cash_in_observation_fault", entry.gate());
            }
            if (observation.status() != ChainResumeRuntimePort.Status.OK
                    || !observation.reconciliationReport().authorizes(
                            observation.reconciliationReport().observationEpoch())) {
                String reason = observation.status() == ChainResumeRuntimePort.Status.OK
                        ? "stale_reconciliation" : observation.reasonToken();
                return waitForContextAsync(validating, reason, entry.gate());
            }
            ChainTicket.ClaimGroup claims = new ChainTicket.ClaimGroup(observation.desiredClaims(),
                    validating.claims().effectIntents(), validating.claims().creditIntents(),
                    observation.reconciliationReport(),
                    "cash_in_reconciled");
            long revision = validating.recovery().overlay() == null ? 0L
                    : Math.addExact(validating.recovery().overlay().supplyPlanRevision(), 1L);
            int progressCursor = validating.recovery().overlay() == null ? 0
                    : validating.recovery().overlay().actionCursor();
            RecoveryPlanner.Result planned = RecoveryPlanner.plan(new RecoveryPlanner.PlanningRequest(
                    validating.plan().snapshot(), validating.checkpoint().originalResumeCursor(), revision,
                    validating.recovery().retryBudget().remainingActiveTickBudget(), progressCursor,
                    observation.liveObservation(), observation.providers()));
            // The guard against endless repairs counts repairs only: two pauses with nothing to repair always look alike.
            RecoveryRetryBudget budget = validating.recovery().retryBudget();
            RecoveryRetryBudget.Update observed = planned.outcome() == RecoveryPlanner.Outcome.SATISFIED
                    ? budget.spendActiveTicks(nowEpochMs, 0L)
                    : budget.observe(planned.fingerprint(), nowEpochMs);
            if (!observed.allowed()) {
                return terminalAsync(entry, validating, ChainTicketState.FAILED,
                        observed.status().name().toLowerCase(), nowEpochMs);
            }
            return switch (planned.outcome()) {
                case SATISFIED -> resumeOriginalAsync(entry, validating, claims, observed.budget(), nowEpochMs);
                case PENDING_FORWARD_PRODUCTION -> waitForContextAsync(
                        replaceClaimsRecovery(validating, claims,
                                new ChainTicket.RecoveryGroup(planned.overlay(), observed.budget(),
                                        observation.nextEligibleTick(), planned.reason().token())),
                        planned.reason().token(), entry.gate());
                case BLOCKED -> terminalAsync(entry,
                        replaceClaimsRecovery(validating, claims,
                                new ChainTicket.RecoveryGroup(planned.overlay(), observed.budget(),
                                        observation.nextEligibleTick(), planned.reason().token())),
                        ChainTicketState.FAILED, planned.reason().token(), nowEpochMs);
                case RECOVERY_PLANNED -> planRecoveryAsync(entry, validating, claims, planned,
                        observed.budget(), observation.currentServerTick(), nowEpochMs);
            };
        });
    }

    private CompletionStage<Result> resumeOriginalAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket validating,
            ChainTicket.ClaimGroup claims,
            RecoveryRetryBudget budget,
            long nowEpochMs
    ) {
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(null, budget, 0L, "resume_ready");
        return transitionAsync(validating, ChainTicketState.RESUME_READY, validating.checkpoint(), claims,
                recovery, coordinatorId, validating.ownership().leaseExpiryEpochMs(),
                validating.completion(), entry.gate()).thenCompose(ready -> {
            if (!ready.committed()) return completed(ready);
            ChainResumeRuntimePort.Preparation preparation;
            try {
                preparation = port.prepareOriginalResume(ready.ticket());
            } catch (RuntimeException failure) {
                preparation = ChainResumeRuntimePort.Preparation.failed("resume_prepare_fault");
            }
            if (preparation.status() != ChainResumeRuntimePort.Status.OK) {
                return terminalAsync(entry, ready.ticket(), ChainTicketState.FAILED,
                        preparation.reasonToken(), nowEpochMs);
            }
            return installPreparedAsync(entry, ready.ticket(), preparation.task(), ChainTicketState.RUNNING,
                    CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                    CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, nowEpochMs);
        });
    }

    private CompletionStage<Result> planRecoveryAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket validating,
            ChainTicket.ClaimGroup claims,
            RecoveryPlanner.Result planned,
            RecoveryRetryBudget budget,
            long currentServerTick,
            long nowEpochMs
    ) {
        RecoveryRetryBudget.Update round = budget.beginRound(nowEpochMs);
        if (!round.allowed()) {
            return terminalAsync(entry, validating, ChainTicketState.FAILED,
                    round.status().name().toLowerCase(), nowEpochMs);
        }
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(planned.overlay(), round.budget(),
                currentServerTick, planned.reason().token());
        return transitionAsync(validating, ChainTicketState.RECOVERY_PLANNED,
                validating.checkpoint(), claims, recovery, coordinatorId,
                validating.ownership().leaseExpiryEpochMs(), validating.completion(), entry.gate());
    }

    private CompletionStage<Result> launchRecoveryActionAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket planned,
            long nowEpochMs
    ) {
        RecoveryOverlay overlay = planned.recovery().overlay();
        if (overlay == null || overlay.actionCursor() >= overlay.actions().size()) {
            return terminalAsync(entry, planned, ChainTicketState.FAILED,
                    "recovery_action_missing", nowEpochMs);
        }
        ChainResumeRuntimePort.CashInObservation clock;
        try {
            clock = port.observeForCashIn(planned);
        } catch (RuntimeException failure) {
            return completed(Result.deferred(planned, "recovery_clock_unavailable"));
        }
        if (clock.status() != ChainResumeRuntimePort.Status.OK
                || clock.currentServerTick() < planned.recovery().nextEligibleTick()) {
            return completed(Result.deferred(planned, "recovery_backoff_active"));
        }
        RecoveryOverlay.Action action = overlay.actions().get(overlay.actionCursor());
        RecoveryRetryBudget.Update execution = planned.recovery().retryBudget().beginExecution(
                new RecoveryRetryBudget.AttemptKey(actionStepId(action), "recovery_action",
                        planned.recovery().statusReasonToken()), nowEpochMs, 0L);
        if (!execution.allowed()) {
            return terminalAsync(entry, planned, ChainTicketState.FAILED,
                    execution.status().name().toLowerCase(), nowEpochMs);
        }
        ChainResumeRuntimePort.Preparation preparation;
        try {
            preparation = port.prepareRecovery(planned, action);
        } catch (RuntimeException failure) {
            preparation = ChainResumeRuntimePort.Preparation.failed("recovery_prepare_fault");
        }
        if (preparation.status() != ChainResumeRuntimePort.Status.OK) {
            return terminalAsync(entry, planned, ChainTicketState.FAILED,
                    preparation.reasonToken(), nowEpochMs);
        }
        RecoveryOverlay runningOverlay = overlay.beginCurrentAction();
        long nextTick = Math.addExact(clock.currentServerTick(), execution.backoffTicks());
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(runningOverlay,
                execution.budget(), nextTick, "recovery_action_running");
        ChainTicket staged = replaceClaimsRecovery(planned, planned.claims(), recovery);
        ChainTicketState target = action instanceof RecoveryOverlay.ReacquireAction
                ? ChainTicketState.REACQUIRING : ChainTicketState.REPLAYING;
        return installPreparedAsync(entry, staged, preparation.task(), target,
                CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                CompletionOwnerRegistry.OwnerState.TICKET_OWNED, nowEpochMs);
    }

    private CompletionStage<Result> terminalAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainTicketState target,
            String reasonToken,
            long nowEpochMs
    ) {
        if (ticket.state().isTerminal()) return completed(Result.noChange(ticket, "already_terminal"));
        if (!target.isTerminal() || target == ChainTicketState.QUARANTINED
                || target == ChainTicketState.ORPHANED) {
            return completed(Result.rejected(ticket.operationId(), "invalid_terminal_target"));
        }
        return settleTerminalAsync(entry, ticket, entry.retainTerminalSettlement(
                target, normalizeTerminalReason(ticket, target, reasonToken), nowEpochMs, null));
    }

    private CompletionStage<Result> commitTerminalAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainResumeRuntimeRegistry.TerminalSettlement pending
    ) {
        return commitTerminalAsync(entry, ticket, pending, ticket.checkpoint(), ticket.recovery());
    }

    private CompletionStage<Result> commitTerminalAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket,
            ChainResumeRuntimeRegistry.TerminalSettlement pending,
            ChainTicket.CheckpointGroup terminalCheckpoint,
            ChainTicket.RecoveryGroup terminalRecovery
    ) {
        ChainTicketState target = pending.target();
        String terminalReason = pending.reasonToken();
        long nowEpochMs = pending.completedEpochMs();
        SchematicBuildTruth expectedTruth = pending.tick() == null ? null : pending.tick().terminalTruth();
        SchematicBuildTruth capturedTruth = null;
        if (entry.root() != null) {
            entry.root().closeAndQuiesce();
            try {
                ChainResumeRuntimePort.TerminalTruthCapture capture = port.captureTerminalTruth(
                        entry.root(), target, terminalReason,
                        ticket.identity().completionReceiptId());
                if (capture.status() == ChainResumeRuntimePort.TerminalTruthStatus.RETRY) {
                    return completed(Result.noChange(ticket, capture.reasonToken()));
                }
                if (capture.status() == ChainResumeRuntimePort.TerminalTruthStatus.READY) {
                    capturedTruth = capture.truth();
                }
            } catch (RuntimeException unavailable) {
                return completed(Result.noChange(ticket, "terminal_truth_capture_failed"));
            }
        }
        if (expectedTruth != null && (capturedTruth == null
                || !ticket.operationId().equals(expectedTruth.operationId())
                || !ticket.identity().completionReceiptId().equals(expectedTruth.deliveryId())
                || !truthMatchesTerminal(target, expectedTruth))) {
            return completed(Result.noChange(ticket, "terminal_truth_identity_mismatch"));
        }
        if (capturedTruth != null && (!ticket.operationId().equals(capturedTruth.operationId())
                || !ticket.identity().completionReceiptId().equals(capturedTruth.deliveryId())
                || !truthMatchesTerminal(target, capturedTruth))) {
            return completed(Result.noChange(ticket, "terminal_truth_identity_mismatch"));
        }
        if (!pending.boundaryJournaled() && !isNoEffectFailureTruth(capturedTruth)) {
            return completed(Result.noChange(ticket, "terminal_truth_reconciliation_pending"));
        }
        final SchematicBuildTruth durableTruth = capturedTruth;
        final String modelReason = durableTruth == null ? terminalReason : durableTruth.reasonToken();
        // A mine that fell short is news for the model only: the player has the step's own line.
        final String durableReason = durableTruth == null && target == ChainTicketState.SUCCEEDED ? "succeeded" : modelReason;
        if (ticket.state() == ChainTicketState.RUNNING) {
            ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                    target, durableReason, nowEpochMs, durableTruth);
            ChainTicket.CompletionOutbox outbox = ChainTicket.CompletionOutbox.pending(
                    ticket.identity().completionReceiptId(), durableReason, modelReason, List.of(), durableTruth);
            ChainTicket.CompletionGroup completion = ChainTicket.CompletionGroup.complete(
                    ticket.operationId(), outcome, outbox);
            return transitionAsync(ticket, ChainTicketState.COMPLETING, terminalCheckpoint, ticket.claims(),
                    terminalRecovery, ticket.ownership().leaseOwner(),
                    ticket.ownership().leaseExpiryEpochMs(), completion, entry.gate()).thenCompose(completing -> {
                if (!completing.committed()) return completed(completing);
                if (!pending.boundaryJournaled()) entry.markTerminalBoundaryDurable(pending);
                return transitionAsync(completing.ticket(), target, completing.ticket().checkpoint(),
                        completing.ticket().claims(), completing.ticket().recovery(), null, 0L,
                        completing.ticket().completion(), entry.gate()).thenCompose(terminal ->
                                finishCallbackAndOutbox(entry, terminal));
            });
        }
        if (!ticket.state().canTransitionTo(target)) {
            return completed(Result.rejected(ticket.operationId(), "terminal_transition_invalid"));
        }
        return store.compareAndSetAsync(ticket.operationId(), ChainTicketStore.ExpectedVersion.of(ticket),
                (current, nonce) -> {
                    ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                            target, durableReason, nowEpochMs, durableTruth);
                    ChainTicket.CompletionOutbox outbox = ChainTicket.CompletionOutbox.pending(
                            current.identity().completionReceiptId(), durableReason, modelReason, List.of(),
                            durableTruth);
                    ChainTicket.CompletionGroup completion = ChainTicket.CompletionGroup.complete(
                            current.operationId(), outcome, outbox);
                    return new ChainTicket(current.identity(), current.budget(), current.plan(),
                            terminalCheckpoint, ticket.claims(), terminalRecovery,
                            current.ownership().advance(target, null, 0L, nonce), completion);
                }, entry.gate())
                .thenApply(Result::fromMutation)
                .thenCompose(terminal -> finishCallbackAndOutbox(entry, terminal));
    }

    private CompletionStage<Result> finalizeCompletingEntryAsync(
            ChainResumeRuntimeRegistry.Entry entry,
            ChainTicket ticket
    ) {
        ChainTicketState target = ticket.completion().terminalOutcome().terminalState();
        return transitionAsync(ticket, target, ticket.checkpoint(), ticket.claims(), ticket.recovery(),
                null, 0L, ticket.completion(), entry.gate())
                .thenCompose(terminal -> finishCallbackAndOutbox(entry, terminal));
    }

    private static String normalizeTerminalReason(
            ChainTicket ticket, ChainTicketState target, String reasonToken) {
        if (target == ChainTicketState.SUCCEEDED) {
            return MineFailureToken.isShort(reasonToken) || GatherResultToken.isToken(reasonToken) ? reasonToken : "succeeded";
        }
        String rawReason = reasonToken == null ? "" : reasonToken;
        String reason = rawReason.toLowerCase(java.util.Locale.ROOT);
        if (target == ChainTicketState.CANCELLED) {
            return switch (reason) {
                case "runner_shutdown", "owner_cancelled", "operator_cancelled",
                        "owner_disconnected", "owner_despawned", "replaced_terminal" -> reason;
                default -> "cancelled";
            };
        }
        return switch (reason) {
            case "hard_deadline_exhausted", "deadline_exhausted", "deadline_expired" ->
                    "deadline_expired";
            case "round_limit", "attempt_limit", "execution_limit",
                    "active_tick_budget_exhausted", "no_progress_repeat", "cycle_repeat",
                    "retry_exhausted", "recovery_exhausted", "recovery_attempts_exhausted" ->
                    "retry_exhausted";
            case "unsafe_replay", "unsupported_replay", "unsupported_recovery_contract",
                    "unsupported_executable", "live_recovery_bridge_missing",
                    "physical_task_factory_missing", "missing_provider", "missing_source",
                    "forward_invalid_edge", "dependency_cycle", "invalid_supply_plan" ->
                    "unsupported_replay";
            case SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON ->
                    SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON.equals(rawReason)
                            && SchematicBuildRecoveryContract.isAuthenticated(ticket)
                            && ticket.checkpoint().current() != null
                            && ticket.checkpoint().current().phase()
                            == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                    ? SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON
                    : "terminal_failure";
            case "ambiguous_effect", "irreversible_effect_ambiguous", "mine_receipt_ambiguous",
                    "mine_output_ambiguous", "smelt_recipe_drift", "smelt_input_ambiguous",
                    "smelt_output_ambiguous", "farm_center_drift", "farm_identity_drift",
                    "world_effect_identity_drift" -> "ambiguity";
            default -> MineFailureToken.modelText(rawReason).isPresent() || GatherResultToken.isFailure(rawReason)
                    ? rawReason : "terminal_failure";
        };
    }

    private static boolean truthMatchesTerminal(
            ChainTicketState target, SchematicBuildTruth truth) {
        return switch (target) {
            case SUCCEEDED -> truth.status() == SchematicBuildTruth.Status.SUCCESS
                    || truth.status() == SchematicBuildTruth.Status.ALREADY_INTACT;
            case CANCELLED -> truth.status() == SchematicBuildTruth.Status.CANCELLED;
            case FAILED -> truth.status() != SchematicBuildTruth.Status.SUCCESS
                    && truth.status() != SchematicBuildTruth.Status.ALREADY_INTACT
                    && truth.status() != SchematicBuildTruth.Status.CANCELLED;
            default -> false;
        };
    }

    private CompletionStage<Result> finishCallbackAndOutbox(
            ChainResumeRuntimeRegistry.Entry entry,
            Result terminal
    ) {
        if (!terminal.committed() || terminal.ticket() == null || !terminal.ticket().state().isTerminal()) {
            return completed(terminal);
        }
        ChainTicket ticket = terminal.ticket();
        observeTerminalOutcome(ticket);
        if (!cleanupRuntime(entry)) {
            return completed(Result.rejected(ticket.operationId(), "terminal_cleanup_pending"));
        }
        CompletionOwnerRegistry.OwnerState owner = completionOwners.state(
                ticket.ownership().completionOwnerKey());
        if (owner != CompletionOwnerRegistry.OwnerState.RUNNER_OWNED
                && owner != CompletionOwnerRegistry.OwnerState.TICKET_OWNED) {
            return completed(Result.rejected(ticket.operationId(), "terminal_callback_owner_invalid"));
        }
        CompletionOwnerRegistry.FireResult fired = completionOwners.fire(
                ticket.ownership().completionOwnerKey(), owner,
                ticket.completion().terminalOutcome(), ticket.checkpoint().current() == null
                        ? ticket.recordNonce() : ticket.checkpoint().current().attemptId());
        if (fired != CompletionOwnerRegistry.FireResult.FIRED
                && fired != CompletionOwnerRegistry.FireResult.FIRED_CALLBACK_FAILED
                && fired != CompletionOwnerRegistry.FireResult.ALREADY_FIRED) {
            return completed(Result.rejected(ticket.operationId(), "terminal_callback_failed"));
        }
        if (runtimes.remove(ticket.operationId(), entry)) {
            // No later settlement can reach this operation without its runtime entry.
            terminalOutcomesObserved.remove(ticket.operationId());
        }
        return completed(terminal);
    }

    /** Publishes a committed terminal outcome once per operation; retries and replays of the settlement do not. */
    private void observeTerminalOutcome(ChainTicket ticket) {
        BiConsumer<UUID, ChainTicket.TerminalOutcome> observer = terminalOutcomeObserver;
        ChainTicket.TerminalOutcome outcome = ticket.completion().terminalOutcome();
        if (observer == null || outcome == null || !terminalOutcomesObserved.add(ticket.operationId())) return;
        try {
            observer.accept(ticket.operationId(), outcome);
        } catch (RuntimeException ignored) { }
    }

    private CompletionStage<Result> waitForContextAsync(
            ChainTicket validating,
            String reasonToken,
            OperationMutationGate gate
    ) {
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(validating.recovery().overlay(),
                validating.recovery().retryBudget(), validating.recovery().nextEligibleTick(), reasonToken);
        return transitionAsync(validating, ChainTicketState.WAITING_CONTEXT,
                validating.checkpoint(), validating.claims(), recovery, null, 0L,
                validating.completion(), gate);
    }

    private CompletionStage<Result> transitionAsync(
            ChainTicket source,
            ChainTicketState target,
            ChainTicket.CheckpointGroup checkpoint,
            ChainTicket.ClaimGroup claims,
            ChainTicket.RecoveryGroup recovery,
            UUID leaseOwner,
            long leaseExpiry,
            ChainTicket.CompletionGroup completion,
            OperationMutationGate gate
    ) {
        return store.compareAndSetAsync(source.operationId(), ChainTicketStore.ExpectedVersion.of(source),
                (current, nonce) -> new ChainTicket(current.identity(), current.budget(), current.plan(),
                        checkpoint, claims, recovery,
                        current.ownership().advance(target, leaseOwner, leaseExpiry, nonce), completion), gate)
                .thenApply(Result::fromMutation);
    }

    private CompletionStage<Result> journalAsync(
            ChainTicket source,
            ChainTicket.CheckpointGroup checkpoint,
            ChainTicket.ClaimGroup claims,
            ChainTicket.RecoveryGroup recovery,
            OperationMutationGate gate
    ) {
        return store.compareAndSetAsync(source.operationId(), ChainTicketStore.ExpectedVersion.of(source),
                (current, nonce) -> current.journalRevision(checkpoint, claims, recovery, nonce), gate)
                .thenApply(Result::fromMutation);
    }

    private CompletionStage<Result> guarded(
            UUID operationId,
            java.util.function.Function<ChainResumeRuntimeRegistry.Entry, CompletionStage<Result>> action
    ) {
        return guarded(operationId, false, action);
    }

    private CompletionStage<Result> guarded(
            UUID operationId,
            boolean settleActiveTickJournal,
            java.util.function.Function<ChainResumeRuntimeRegistry.Entry, CompletionStage<Result>> action
    ) {
        Objects.requireNonNull(operationId, "operationId");
        ChainResumeRuntimeRegistry.Entry entry = runtimes.get(operationId).orElse(null);
        if (entry == null) return completed(Result.rejected(operationId, "runtime_not_found"));
        if (!entry.tryBeginTransition()) return completed(Result.busy(operationId));
        CompletionStage<Result> stage;
        try {
            ChainResumeRuntimeRegistry.TerminalSettlement terminal = entry.pendingTerminalSettlement();
            ChainResumeRuntimeRegistry.ActiveTickJournal pending = entry.pendingActiveTickJournal();
            if (terminal != null) {
                ChainTicket ticket = store.get(operationId).orElse(null);
                stage = ticket == null
                        ? completed(Result.rejected(operationId, "ticket_not_found"))
                        : settleTerminalAsync(entry, ticket, terminal);
            } else if (!settleActiveTickJournal && pending != null) {
                ChainTicket ticket = store.get(operationId).orElse(null);
                stage = ticket == null
                        ? completed(Result.rejected(operationId, "ticket_not_found"))
                        : completed(Result.noChange(ticket, "active_tick_journal_pending"));
            } else {
                stage = Objects.requireNonNull(action.apply(entry), "coordinator stage");
            }
        } catch (RuntimeException failure) {
            entry.endTransition();
            return completed(Result.rejected(operationId, "coordinator_fault"));
        }
        return stage.handle((result, failure) -> failure == null
                ? result : Result.rejected(operationId, "coordinator_async_fault"))
                .whenComplete((ignored, failure) -> entry.endTransition());
    }

    private boolean cleanupRuntime(ChainResumeRuntimeRegistry.Entry entry) {
        OperationGatedTask root = entry.root();
        OperationExecutionRegistry.LiveOwner owner = entry.liveOwner();
        if (root != null && owner != null && !terminateLive(entry, root, owner)) return false;
        ChainResumeRuntimePort.ReactionHandle reaction = entry.takeReaction();
        if (reaction != null) {
            try {
                ChainTicket ticket = store.get(entry.operationId()).orElse(null);
                UUID attemptId = ticket == null || ticket.checkpoint().current() == null
                        ? reaction.reactionId() : ticket.checkpoint().current().attemptId();
                faults.at(RecoveryFaultInjector.Hook.BEFORE_REACTION_TERMINAL, attemptId);
                if (!port.markReactionTerminal(reaction).succeeded()) return false;
                faults.at(RecoveryFaultInjector.Hook.AFTER_REACTION_TERMINAL, attemptId);
            } catch (RecoveryFaultInjector.InjectedFault | RuntimeException ignored) { return false; }
        }
        try {
            if (!port.clearDerivedAllocations(entry.operationId()).succeeded()) return false;
        } catch (RuntimeException ignored) { return false; }
        return true;
    }

    private void cleanupReattachRegistration(
            ChainResumeRuntimeRegistry.Entry entry,
            UUID completionOwnerKey,
            UUID attemptId
    ) {
        try {
            port.clearDerivedAllocations(entry.operationId());
        } catch (RuntimeException ignored) { }
        CompletionOwnerRegistry.OwnerState owner = completionOwners.state(completionOwnerKey);
        if (owner == CompletionOwnerRegistry.OwnerState.TICKET_OWNED) {
            completionOwners.compareAndSet(completionOwnerKey,
                    CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                    CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, attemptId);
            owner = completionOwners.state(completionOwnerKey);
        }
        if (owner == CompletionOwnerRegistry.OwnerState.RUNNER_OWNED) {
            completionOwners.compareAndSet(completionOwnerKey,
                    CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                    CompletionOwnerRegistry.OwnerState.INACTIVE, attemptId);
        }
        completionOwners.removeInactive(completionOwnerKey);
        runtimes.remove(entry.operationId(), entry);
    }

    private boolean terminateLive(
            ChainResumeRuntimeRegistry.Entry entry,
            OperationGatedTask root,
            OperationExecutionRegistry.LiveOwner owner
    ) {
        if (root == null || owner == null) return true;
        if (!root.isDetached()) {
            root.closeAndQuiesce();
            ChainResumeRuntimePort.PortResult detached;
            try {
                faults.at(RecoveryFaultInjector.Hook.BEFORE_GATED_ROOT_DETACH,
                        owner.attemptId());
                detached = port.terminateGatedRoot(root);
                faults.at(RecoveryFaultInjector.Hook.AFTER_GATED_ROOT_DETACH,
                        owner.attemptId());
            } catch (RecoveryFaultInjector.InjectedFault | RuntimeException ignored) { return false; }
            if (!detached.succeeded()) return false;
            root.markDetached();
        }
        if (liveOwners.release(entry.operationId(), owner.ownerToken(), owner.attemptId())
                != OperationExecutionRegistry.ReleaseResult.RELEASED) return false;
        entry.clearLiveRootAfterTerminal(root);
        return true;
    }

    private boolean detachLive(
            ChainResumeRuntimeRegistry.Entry entry,
            OperationGatedTask root,
            OperationExecutionRegistry.LiveOwner owner
    ) {
        if (root == null || owner == null) return true;
        if (!root.isDetached()) {
            root.closeAndQuiesce();
            ChainResumeRuntimePort.PortResult detached;
            try {
                faults.at(RecoveryFaultInjector.Hook.BEFORE_GATED_ROOT_DETACH,
                        owner.attemptId());
                detached = port.detachGatedRoot(root);
                faults.at(RecoveryFaultInjector.Hook.AFTER_GATED_ROOT_DETACH,
                        owner.attemptId());
            } catch (RecoveryFaultInjector.InjectedFault | RuntimeException ignored) { return false; }
            if (!detached.succeeded()) return false;
            root.markDetached();
        }
        if (liveOwners.release(entry.operationId(), owner.ownerToken(), owner.attemptId())
                != OperationExecutionRegistry.ReleaseResult.RELEASED) return false;
        entry.clearLiveRoot(root);
        return true;
    }

    private void releaseLiveOwner(
            ChainResumeRuntimeRegistry.Entry entry,
            OperationGatedTask root,
            OperationExecutionRegistry.LiveOwner owner
    ) {
        if (root == null || owner == null) return;
        liveOwners.release(entry.operationId(), owner.ownerToken(), owner.attemptId());
        entry.clearLiveRoot(root);
    }

    private boolean transferCallbackToTicket(ChainTicket ticket, UUID attemptId) {
        CompletionOwnerRegistry.OwnerState state = completionOwners.state(
                ticket.ownership().completionOwnerKey());
        if (state == CompletionOwnerRegistry.OwnerState.TICKET_OWNED) return true;
        return state == CompletionOwnerRegistry.OwnerState.RUNNER_OWNED
                && completionOwners.compareAndSet(ticket.ownership().completionOwnerKey(),
                        CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                        CompletionOwnerRegistry.OwnerState.TICKET_OWNED, attemptId)
                        == CompletionOwnerRegistry.CasResult.CHANGED;
    }

    private static String injectedReason(RecoveryFaultInjector.InjectedFault injected) {
        return injected.hook().name().toLowerCase(java.util.Locale.ROOT) + "_fault";
    }

    private void promoteInactiveForFailure(ChainTicket ticket, UUID attemptId) {
        completionOwners.compareAndSet(ticket.ownership().completionOwnerKey(),
                CompletionOwnerRegistry.OwnerState.INACTIVE,
                CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, attemptId);
    }

    private void promoteInitialInstallFailure(
            ChainTicket ticket,
            UUID attemptId,
            CompletionOwnerRegistry.OwnerState callbackFrom
    ) {
        if (callbackFrom == CompletionOwnerRegistry.OwnerState.INACTIVE) {
            promoteInactiveForFailure(ticket, attemptId);
        }
    }

    private static ChainTicket.CheckpointGroup withCurrent(
            ChainTicket.CheckpointGroup source,
            RecoveryCheckpoint current
    ) {
        return new ChainTicket.CheckpointGroup(source.originalResumeCursor(), source.originalResumeStepId(),
                source.lastStableBoundary(), current, source.suspendedExecutorState(), source.boundaryRecords(),
                source.receiptLedger(), source.frozenIdentityFingerprints());
    }

    private static ChainTicket.CheckpointGroup appendBoundary(
            ChainTicket.CheckpointGroup source,
            StepBoundaryRecord boundary,
            RecoveryCheckpoint current,
            List<ResourceReceipt> capturedReceipts,
            List<String> capturedFingerprints
    ) {
        ArrayList<StepBoundaryRecord> boundaries = new ArrayList<>(source.boundaryRecords());
        boundaries.add(boundary);
        java.util.LinkedHashSet<ResourceReceipt> receipts = new java.util.LinkedHashSet<>(source.receiptLedger());
        receipts.addAll(boundary.checkpoint().settledReceipts());
        receipts.addAll(capturedReceipts);
        java.util.LinkedHashSet<String> fingerprints = new java.util.LinkedHashSet<>(
                source.frozenIdentityFingerprints());
        fingerprints.addAll(capturedFingerprints);
        return new ChainTicket.CheckpointGroup(source.originalResumeCursor(), source.originalResumeStepId(),
                boundary, current, source.suspendedExecutorState(), boundaries, List.copyOf(receipts),
                List.copyOf(fingerprints));
    }

    private static RecoveryCheckpoint copyCheckpoint(RecoveryCheckpoint source, long remainingTicks) {
        return new RecoveryCheckpoint(source.checkpointId(), source.cursor(), source.activeStepId(),
                source.phase(), source.attemptId(), source.hardDeadlineEpochMs(), remainingTicks,
                source.checkpointCodecId(), source.checkpointCodecVersion(), source.state(),
                source.settledReceipts());
    }

    private static RecoveryRetryBudget.Update spendCapturedActiveTicks(
            RecoveryRetryBudget budget, RecoveryCheckpoint captured, long activeTicksConsumed, long nowEpochMs) {
        // The task and port count the same work independently. Keep the lower remaining budget;
        // adding both debits would charge the captured ticks twice.
        long capturedTicks = budget.remainingActiveTickBudget() - captured.remainingActiveTickBudget();
        return budget.spendActiveTicks(nowEpochMs, Math.max(activeTicksConsumed, capturedTicks));
    }

    private static ChainTicket replaceClaimsRecovery(
            ChainTicket source,
            ChainTicket.ClaimGroup claims,
            ChainTicket.RecoveryGroup recovery
    ) {
        return new ChainTicket(source.identity(), source.budget(), source.plan(), source.checkpoint(), claims,
                recovery, source.ownership(), source.completion());
    }

    private static String actionStepId(RecoveryOverlay.Action action) {
        return action instanceof RecoveryOverlay.ReplayAction replay
                ? replay.stepId() : ((RecoveryOverlay.ReacquireAction) action).consumerStepId();
    }

    private static CompletionStage<Result> failedStage(UUID operationId, String reasonToken) {
        return completed(Result.rejected(operationId, reasonToken));
    }

    private static CompletionStage<Result> completed(Result result) {
        return CompletableFuture.completedFuture(result);
    }

    public record Result(Status status, UUID operationId, ChainTicket ticket, String reasonToken) {
        public Result {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(operationId, "operationId");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if (ticket != null && !operationId.equals(ticket.operationId())) {
                throw new IllegalArgumentException("coordinator result operation mismatch");
            }
            if (status == Status.COMMITTED && ticket == null) {
                throw new IllegalArgumentException("committed coordinator result requires a ticket");
            }
        }

        public boolean committed() { return status == Status.COMMITTED; }

        public static Result fromMutation(TicketMutationResult mutation) {
            return mutation.committed()
                    ? committed(mutation.publishedTicket())
                    : rejected(mutation.operationId(), mutation.reasonToken());
        }

        public static Result committed(ChainTicket ticket) {
            return new Result(Status.COMMITTED, ticket.operationId(), ticket, "committed");
        }

        public static Result noChange(ChainTicket ticket, String reasonToken) {
            return new Result(Status.NO_CHANGE, ticket.operationId(), ticket, reasonToken);
        }

        public static Result deferred(ChainTicket ticket, String reasonToken) {
            return new Result(Status.DEFERRED, ticket.operationId(), ticket, reasonToken);
        }

        public static Result rejected(UUID operationId, String reasonToken) {
            return new Result(Status.REJECTED, operationId, null, reasonToken);
        }

        public static Result busy(UUID operationId) {
            return new Result(Status.BUSY, operationId, null, "transition_busy");
        }
    }

    public enum Status { COMMITTED, NO_CHANGE, DEFERRED, BUSY, REJECTED }
}
