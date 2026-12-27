package com.player2.playerengine.state;

import java.util.UUID;

/**
 * Pure once-set identity gate. Controller construction is provisional; only a canonical cross-mod
 * receipt may authorize persistence/binding for the constructor character ID.
 */
public final class CompanionDefaultStateAuthorization {
    public enum Decision {
        FIRST_AUTHORIZED,
        ALREADY_AUTHORIZED,
        REJECTED_INVALID_IDENTITY,
        REJECTED_CONFLICTING_IDENTITY,
        REJECTED_STOPPED;

        public boolean accepted() {
            return this == FIRST_AUTHORIZED || this == ALREADY_AUTHORIZED;
        }
    }

    private final CompanionCharacterId constructorCharacterId;
    private UUID authorizedOwnerUuid;
    private String authorizedOwnerName;
    private boolean stopped;

    public CompanionDefaultStateAuthorization(CompanionCharacterId constructorCharacterId) {
        this.constructorCharacterId = constructorCharacterId;
    }

    public synchronized Decision authorize(UUID authenticatedOwnerUuid, String stableOwnerName) {
        if (this.stopped) return Decision.REJECTED_STOPPED;
        if (this.constructorCharacterId == null || authenticatedOwnerUuid == null
                || !isValidStableOwnerName(stableOwnerName)) {
            return Decision.REJECTED_INVALID_IDENTITY;
        }
        if (this.authorizedOwnerUuid == null) {
            this.authorizedOwnerUuid = authenticatedOwnerUuid;
            this.authorizedOwnerName = stableOwnerName;
            return Decision.FIRST_AUTHORIZED;
        }
        return this.authorizedOwnerUuid.equals(authenticatedOwnerUuid)
                && this.authorizedOwnerName.equals(stableOwnerName)
                ? Decision.ALREADY_AUTHORIZED : Decision.REJECTED_CONFLICTING_IDENTITY;
    }

    public synchronized boolean bindingAuthorized() {
        return !this.stopped && this.authorizedOwnerUuid != null;
    }

    public synchronized void stop() {
        this.stopped = true;
    }

    private static boolean isValidStableOwnerName(String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) return false;
        int codePoints = value.codePointCount(0, value.length());
        if (codePoints > 64) return false;
        return value.codePoints().noneMatch(codePoint ->
                Character.isISOControl(codePoint) || codePoint == 0);
    }
}
