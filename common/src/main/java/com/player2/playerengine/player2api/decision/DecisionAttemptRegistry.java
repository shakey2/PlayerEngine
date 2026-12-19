package com.player2.playerengine.player2api.decision;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * At most one decision attempt per (bot, turn ticket). Attempt ids are
 * {@code sha256(serverInstanceId \n botUuid \n turnTicket \n jvmStartNanos)}, unique per JVM run, so ids never repeat
 * after a restart even though tickets do. Bounded LRU: {@link #MAX_BOTS} bots, {@link #MAX_TICKETS_PER_BOT} tickets
 * each. Nothing is persisted: turn state lives in memory, so a restart cannot replay the turn that minted an id.
 */
public final class DecisionAttemptRegistry {
    public static final int MAX_BOTS = 512;
    public static final int MAX_TICKETS_PER_BOT = 32;
    private static final long JVM_START_NANOS = System.nanoTime();

    private final String serverInstanceId;
    private final LinkedHashMap<UUID, LinkedHashMap<Long, String>> byBot =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, LinkedHashMap<Long, String>> eldest) {
                    return size() > MAX_BOTS;
                }
            };

    public DecisionAttemptRegistry() {
        this(UUID.randomUUID().toString());
    }

    public DecisionAttemptRegistry(String serverInstanceId) {
        this.serverInstanceId = serverInstanceId;
    }

    public synchronized boolean attempted(UUID botUuid, long turnTicket) {
        LinkedHashMap<Long, String> tickets = byBot.get(botUuid);
        return tickets != null && tickets.containsKey(turnTicket);
    }

    /** A fresh attempt id, or empty when this (bot, ticket) already had one (retries never decide again). */
    public synchronized Optional<String> mint(UUID botUuid, long turnTicket) {
        LinkedHashMap<Long, String> tickets = byBot.computeIfAbsent(botUuid, k -> new LinkedHashMap<>(8, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
                return size() > MAX_TICKETS_PER_BOT;
            }
        });
        if (tickets.containsKey(turnTicket)) {
            return Optional.empty();
        }
        String id = attemptId(serverInstanceId, botUuid, turnTicket, JVM_START_NANOS);
        tickets.put(turnTicket, id);
        return Optional.of(id);
    }

    public synchronized void clearSession() {
        byBot.clear();
    }

    static String attemptId(String serverInstanceId, UUID botUuid, long turnTicket, long jvmStartNanos) {
        String material = serverInstanceId + '\n' + botUuid + '\n' + turnTicket + '\n' + jvmStartNanos;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
