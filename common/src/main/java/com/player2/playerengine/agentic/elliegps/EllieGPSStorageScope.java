package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.state.CompanionCharacterId;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable identity of one EllieGPS authoritative dataset.
 *
 * <p>The global value is an explicit sentinel.  A scoped value always carries the authenticated
 * owner UUID and the validated character identity; no entity UUID or unchecked path text is
 * accepted here.</p>
 */
public final class EllieGPSStorageScope {
    private static final EllieGPSStorageScope GLOBAL = new EllieGPSStorageScope(null, null, true);

    private final UUID ownerUuid;
    private final CompanionCharacterId characterId;
    private final boolean global;
    private final int hash;

    private EllieGPSStorageScope(
            UUID ownerUuid,
            CompanionCharacterId characterId,
            boolean global) {
        this.ownerUuid = ownerUuid;
        this.characterId = characterId;
        this.global = global;
        this.hash = Objects.hash(global, ownerUuid, characterId);
    }

    /** Returns the single explicit legacy-global scope sentinel. */
    public static EllieGPSStorageScope global() {
        return GLOBAL;
    }

    /** Alias used by token/recovery callers. */
    public static EllieGPSStorageScope globalScope() {
        return GLOBAL;
    }

    /** Creates a validated owner-plus-character scope. */
    public static EllieGPSStorageScope scoped(UUID ownerUuid, CompanionCharacterId characterId) {
        return new EllieGPSStorageScope(
                Objects.requireNonNull(ownerUuid, "ownerUuid"),
                Objects.requireNonNull(characterId, "characterId"),
                false);
    }

    /** Convenience factory that applies the canonical character-id validation. */
    public static EllieGPSStorageScope scoped(UUID ownerUuid, String characterId) {
        return scoped(ownerUuid, CompanionCharacterId.of(characterId));
    }

    public boolean isGlobal() {
        return global;
    }

    public boolean isScoped() {
        return !global;
    }

    public UUID ownerUuid() {
        return ownerUuid;
    }

    public CompanionCharacterId characterId() {
        return characterId;
    }

    /**
     * Bounded, path-free diagnostic identity.  This is safe to place in ordinary local diagnostics;
     * it intentionally never includes file contents or an arbitrary path.
     */
    public String diagnosticLabel() {
        if (global) {
            return "global";
        }
        String character = characterId.value();
        if (character.length() > 64) {
            character = character.substring(0, 64);
        }
        return "scoped:" + ownerUuid.toString().toLowerCase(Locale.ROOT) + ":" + character;
    }

    /** Stable token used by durable recovery code; it contains only validated identity fields. */
    public String tokenLabel() {
        return diagnosticLabel();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof EllieGPSStorageScope that)) return false;
        return global == that.global
                && Objects.equals(ownerUuid, that.ownerUuid)
                && Objects.equals(characterId, that.characterId);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        return diagnosticLabel();
    }
}
