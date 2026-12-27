package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Exact-once local authority release gate for a terminal schematic session.
 *
 * <p>Durable claim release is acknowledged first; the terminal outbox must then be persisted and
 * delivered (or durably marked undeliverable) before the registry lease is released.  Repeated
 * callbacks and outbox retries are harmless because the registry release is identity/idempotence
 * fenced by {@code authorityReleased}.
 */
public final class SchematicBuildTerminalLeaseGate {
    private final ClaimAuthorityRegistry registry;
    private final ClaimAuthorityRegistry.AuthorityLease lease;
    private final AtomicBoolean claimsReleased = new AtomicBoolean();
    private final AtomicBoolean outboxSettled = new AtomicBoolean();
    private final AtomicBoolean authorityReleased = new AtomicBoolean();

    public SchematicBuildTerminalLeaseGate(
            ClaimAuthorityRegistry registry,
            ClaimAuthorityRegistry.AuthorityLease lease
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.lease = Objects.requireNonNull(lease, "lease");
    }

    public boolean markClaimsReleased() {
        claimsReleased.set(true);
        return releaseIfReady();
    }

    public boolean claimsReleased() { return claimsReleased.get(); }

    /** Called only after the persisted terminal outbox reaches delivered/undeliverable state. */
    public boolean finishAfterOutbox() {
        outboxSettled.set(true);
        return releaseIfReady();
    }

    public boolean outboxSettled() { return outboxSettled.get(); }

    public boolean authorityReleased() { return authorityReleased.get(); }

    private boolean releaseIfReady() {
        if (!claimsReleased.get() || !outboxSettled.get()) return false;
        if (authorityReleased.compareAndSet(false, true)) registry.release(lease);
        return true;
    }
}
