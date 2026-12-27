package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.PlayerEngineController;
import net.minecraft.server.MinecraftServer;

import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** Sole production policy seam for selecting an EllieGPS operation lease. */
public final class EllieGPSRouter {
    /** Frozen bounded reasons shared by player and model outcome formatters. */
    public enum RouteReason {
        IDENTITY_UNAVAILABLE(
                "message.playerengine.elliegps.character_identity_unavailable",
                "EllieGPS character-specific storage was unavailable because the companion owner or character identity was missing."),
        MIGRATION_UNAVAILABLE(
                "message.playerengine.elliegps.scoped_migration_unavailable",
                "EllieGPS character-specific storage was unavailable because the world migration did not complete."),
        SOURCE_UNAVAILABLE(
                "message.playerengine.elliegps.global_source_unavailable",
                "EllieGPS shared legacy storage was unavailable because its saved data could not be loaded."),
        RUNTIME_CLOSED(
                "message.playerengine.elliegps.runtime_closed",
                "The EllieGPS operation stopped because its server storage lease expired."),
        SCOPE_MISMATCH(
                "message.playerengine.elliegps.scope_mismatch",
                "EllieGPS recovery stopped because the saved owner and character scope no longer matched this companion.");

        private final String playerTranslationKey;
        private final String modelPhrase;

        RouteReason(String playerTranslationKey, String modelPhrase) {
            this.playerTranslationKey = playerTranslationKey;
            this.modelPhrase = modelPhrase;
        }

        public String playerTranslationKey() {
            return playerTranslationKey;
        }

        public String modelPhrase() {
            return modelPhrase;
        }
    }

    /** Typed result: exactly one access on success, otherwise one bounded reason. */
    public record RouteResult(EllieGPSAccess access, RouteReason reason) {
        public RouteResult {
            if ((access == null) == (reason == null)) {
                throw new IllegalArgumentException("route result must contain exactly one outcome");
            }
        }

        public boolean available() {
            return access != null;
        }

        public boolean unavailable() {
            return access == null;
        }

        public Optional<RouteReason> unavailableReason() {
            return Optional.ofNullable(reason);
        }

        public String modelPhrase() {
            return reason == null ? "" : reason.modelPhrase();
        }

        public String playerTranslationKey() {
            return reason == null ? "" : reason.playerTranslationKey();
        }
    }

    private final EllieGPSRuntimeState runtime;
    private final EllieGPSStoreRegistry registry;
    private final BooleanSupplier scopedMode;

    /** Production policy: read the resolving controller's live setting once per operation. */
    public EllieGPSRouter(EllieGPSRuntimeState runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.registry = runtime.registry();
        this.scopedMode = null;
    }

    /** Injects the live setting policy without coupling Lane A to the settings implementation. */
    public EllieGPSRouter(EllieGPSRuntimeState runtime, BooleanSupplier scopedMode) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.registry = runtime.registry();
        this.scopedMode = Objects.requireNonNull(scopedMode, "scopedMode");
    }

    public static EllieGPSRouter forServer(
            MinecraftServer server,
            BooleanSupplier scopedMode) {
        return new EllieGPSRouter(EllieGPSRuntimeState.forServer(server), scopedMode);
    }

    public static EllieGPSRouter forServer(MinecraftServer server) {
        return new EllieGPSRouter(EllieGPSRuntimeState.forServer(server));
    }

    public EllieGPSRuntimeState runtime() {
        return runtime;
    }

    public EllieGPSStoreRegistry registry() {
        return registry;
    }

    /** Resolves one lease, reading the mode policy exactly once. */
    public RouteResult resolve(PlayerEngineController controller) {
        if (runtime.isClosed()) {
            return unavailable(RouteReason.RUNTIME_CLOSED);
        }
        final boolean useScoped;
        try {
            useScoped = scopedMode != null
                    ? scopedMode.getAsBoolean()
                    : controller == null
                            || controller.getModSettings().getEllieGpsUseCharacterScopedStorage();
        } catch (RuntimeException ignored) {
            // A malformed settings provider fails closed to the safest default route policy.
            return unavailable(RouteReason.IDENTITY_UNAVAILABLE);
        }
        if (!useScoped) {
            return resolveScope(EllieGPSStorageScope.global());
        }
        if (controller == null
                || controller.getCompanionOwnerUuid() == null
                || controller.getCompanionCharacterId() == null) {
            return unavailable(RouteReason.IDENTITY_UNAVAILABLE);
        }
        EllieGPSStorageScope scope;
        try {
            scope = EllieGPSStorageScope.scoped(
                    controller.getCompanionOwnerUuid(),
                    controller.getCompanionCharacterId());
        } catch (RuntimeException invalidIdentity) {
            return unavailable(RouteReason.IDENTITY_UNAVAILABLE);
        }
        return resolveScope(scope);
    }

    /** Reacquires an exact persisted scope without consulting the current live toggle. */
    public RouteResult resolveScope(EllieGPSStorageScope scope) {
        if (runtime.isClosed()) {
            return unavailable(RouteReason.RUNTIME_CLOSED);
        }
        if (scope == null) {
            return unavailable(RouteReason.IDENTITY_UNAVAILABLE);
        }
        if (scope.isGlobal()) {
            if (runtime.globalAvailability() != EllieGPSRuntimeState.Availability.READY) {
                return unavailable(RouteReason.SOURCE_UNAVAILABLE);
            }
            EllieGPSAccess access = registry.global();
            return access == null ? unavailable(RouteReason.SOURCE_UNAVAILABLE) : new RouteResult(access, null);
        }
        if (runtime.scopedAvailability() != EllieGPSRuntimeState.Availability.READY) {
            return unavailable(RouteReason.MIGRATION_UNAVAILABLE);
        }
        EllieGPSAccess access;
        try {
            access = registry.getOrLoad(scope);
        } catch (RuntimeException invalidPath) {
            return unavailable(RouteReason.IDENTITY_UNAVAILABLE);
        }
        return access == null
                ? unavailable(RouteReason.MIGRATION_UNAVAILABLE)
                : new RouteResult(access, null);
    }

    public RouteResult resolveGlobal() {
        return resolveScope(EllieGPSStorageScope.global());
    }

    /** Returns the canonical scope represented by a controller, without consulting the mode toggle. */
    public Optional<EllieGPSStorageScope> scopeFor(PlayerEngineController controller) {
        if (controller == null
                || controller.getCompanionOwnerUuid() == null
                || controller.getCompanionCharacterId() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(EllieGPSStorageScope.scoped(
                    controller.getCompanionOwnerUuid(),
                    controller.getCompanionCharacterId()));
        } catch (RuntimeException invalidIdentity) {
            return Optional.empty();
        }
    }

    private static RouteResult unavailable(RouteReason reason) {
        return new RouteResult(null, Objects.requireNonNull(reason, "reason"));
    }
}
