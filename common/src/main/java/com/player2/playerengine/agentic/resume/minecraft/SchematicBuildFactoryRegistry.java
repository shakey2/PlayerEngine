package com.player2.playerengine.agentic.resume.minecraft;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Server-start registry for executable schematic recovery factories.
 *
 * <p>The registry is deliberately identity-stable.  A command invocation may carry a stable
 * factory as a hint, but admission never installs or replaces a capturing lambda.  A new manager
 * created for a restarted server must receive the same registration during server startup before
 * retained tickets are scanned.
 */
public final class SchematicBuildFactoryRegistry {
    private final ConcurrentMap<SchematicBuildRecoveryTask.FactoryKey,
            RegisteredFactory> factories = new ConcurrentHashMap<>();

    @Deprecated
    public Registration register(
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory factory
    ) {
        // This compatibility/deprecated overload is intentionally non-authoritative.  A command
        // invocation must never be able to reserve the canonical key before the complete
        // server-start binding (child scheduler + reconstruction authority) is installed.
        // Returning an explicit status, rather than inserting an incomplete value and hoping a
        // later call upgrades it, also makes the race with startup registration fail closed.
        return register(key, factory, null);
    }

    /**
     * Registers all caller-supplied server-start capabilities needed for recovery.  The live
     * bridge mints its child executor internally after the exact checkpoint CAS; callers supply
     * only the stable factory and reconstruction authority.
     */
    public Registration register(
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory factory,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        key = Objects.requireNonNull(key, "factory key");
        factory = Objects.requireNonNull(factory, "factory");
        RegisteredFactory candidate = new RegisteredFactory(factory, reconstructionAuthority);
        if (!candidate.complete()) {
            return Registration.incomplete(key, candidate);
        }
        RegisteredFactory previous = factories.putIfAbsent(key, candidate);
        if (previous == null) return Registration.registered(key, candidate);
        if (previous.sameIdentity(candidate)) return Registration.alreadyRegistered(key, previous);
        return Registration.conflict(key, previous);
    }

    /**
     * Compatibility registration that also validates the server-owned keyed child executor.
     * The executor is intentionally not retained here: it is bound per exact admitted root by
     * the runtime, while this registry remains identity-stable for the factory and reconstruction
     * authority. The complete overload still rejects forged/incomplete placeholders before the
     * factory can reserve the key.
     */
    public Registration register(
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory factory,
            SchematicBuildKeyedStepExecutor keyedExecutor,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        key = Objects.requireNonNull(key, "factory key");
        factory = Objects.requireNonNull(factory, "factory");
        keyedExecutor = Objects.requireNonNull(keyedExecutor, "keyed executor");
        if (!keyedExecutor.isServerOwnedCapability()) {
            return Registration.incomplete(key,
                    new RegisteredFactory(factory, reconstructionAuthority));
        }
        return register(key, factory, reconstructionAuthority);
    }

    public Optional<SchematicBuildRecoveryTask.TaskFactory> find(
            SchematicBuildRecoveryTask.FactoryKey key
    ) {
        return findBinding(key).map(RegisteredFactory::taskFactory);
    }

    public Optional<RegisteredFactory> findBinding(
            SchematicBuildRecoveryTask.FactoryKey key
    ) {
        return Optional.ofNullable(factories.get(Objects.requireNonNull(key, "factory key")));
    }

    public boolean isRegistered(
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory factory
    ) {
        return find(key).orElse(null) == factory;
    }

    public int size() { return factories.size(); }

    public record RegisteredFactory(
            SchematicBuildRecoveryTask.TaskFactory taskFactory,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        public RegisteredFactory {
            Objects.requireNonNull(taskFactory, "registered factory");
        }

        public boolean complete() {
            return reconstructionAuthority != null;
        }

        private boolean sameIdentity(RegisteredFactory other) {
            return taskFactory == other.taskFactory
                    && reconstructionAuthority == other.reconstructionAuthority;
        }
    }

    public record Registration(
            Status status,
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory factory,
            Optional<SchematicBuildReconstructionAuthority> reconstructionAuthority
    ) {
        public Registration {
            Objects.requireNonNull(status, "registration status");
            Objects.requireNonNull(key, "registration key");
            Objects.requireNonNull(factory, "registration factory");
            reconstructionAuthority = Objects.requireNonNull(
                    reconstructionAuthority, "reconstruction authority");
        }

        static Registration registered(
            SchematicBuildRecoveryTask.FactoryKey key,
            RegisteredFactory factory) {
            return create(Status.REGISTERED, key, factory);
        }

        static Registration alreadyRegistered(
            SchematicBuildRecoveryTask.FactoryKey key,
            RegisteredFactory factory) {
            return create(Status.ALREADY_REGISTERED, key, factory);
        }

        static Registration conflict(
                SchematicBuildRecoveryTask.FactoryKey key,
                RegisteredFactory existing) {
            return create(Status.CONFLICT, key, existing);
        }

        static Registration incomplete(
                SchematicBuildRecoveryTask.FactoryKey key,
                RegisteredFactory candidate) {
            return create(Status.INCOMPLETE, key, candidate);
        }

        private static Registration create(Status status,
                                           SchematicBuildRecoveryTask.FactoryKey key,
                                           RegisteredFactory factory) {
            return new Registration(status, key, factory.taskFactory(),
                    Optional.ofNullable(factory.reconstructionAuthority()));
        }

        public boolean accepted() {
            return (status == Status.REGISTERED || status == Status.ALREADY_REGISTERED)
                    && reconstructionAuthority.isPresent();
        }
    }

    public enum Status { REGISTERED, ALREADY_REGISTERED, CONFLICT, INCOMPLETE }
}
