package com.player2.playerengine.player2api.utils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Everything a Player2 send needs from outside the mod. The only seam self-tests replace
 * ({@link Player2HTTPUtils#transport()}).
 */
public interface Player2Transport {
    /** Real: {@code AuthenticationManager.getInstance().authenticate(subject.player(), clientId).get()}. */
    String token(TokenSubject subject, String clientId) throws Exception;

    /** Real: {@code AuthenticationManager.getInstance().invalidateToken(subject.player(), clientId)}. */
    void invalidateToken(TokenSubject subject, String clientId);

    /** Real: {@code TokenStorage.getToken(username, clientId)}; {@code null} or empty when none is stored. */
    @Nullable String storedToken(String username, String clientId);

    /** Real: {@code LocalAPIDiscovery.getPreferredApiUrl(WEB_API_URL)} (local app, else Web API). */
    String baseUrl();

    /** Real: {@code HTTPUtils.sendRequest(baseUrl, endpoint, method, body, headers, readTimeoutMs)}. */
    Map<String, JsonElement> send(String baseUrl, String endpoint, String method, @Nullable JsonObject body,
            Map<String, String> headers, int readTimeoutMs) throws Exception;
}
