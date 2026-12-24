package com.player2.playerengine.autonomy;

/** The owner's override as read from disk. value is null when never saved. */
public record OwnerOverride(Boolean value, String flipId, boolean unreadable) {}
