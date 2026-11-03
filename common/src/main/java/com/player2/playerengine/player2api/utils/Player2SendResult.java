package com.player2.playerengine.player2api.utils;

import com.google.gson.JsonElement;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * A Player2 response plus the routing that was actually on the request that produced it (Codex round 1, F2).
 * After a changed-token 402 resend, {@code routingUsed} is the resend's routing. {@code null} means the
 * request carried no routing headers.
 */
public record Player2SendResult(Map<String, JsonElement> response, @Nullable ChatRequestRouting routingUsed) {
}
