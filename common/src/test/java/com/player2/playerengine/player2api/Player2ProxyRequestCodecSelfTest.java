package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.Player2Feature;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/**
 * Relay packet proof (validation matrix row 3): the version-tolerant request trailer across the four
 * old/new combinations, malformed and oversize trailers, size bounds, the unchanged response packet and the
 * once-per-session relay note. {@link #encodeRequestV0} / {@link #decodeRequestV0} are exact replicas of the
 * pre-trailer layout (they live here, not in the shipping codec).
 */
public final class Player2ProxyRequestCodecSelfTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final byte[] BODY = "{\"messages\":[]}".getBytes(StandardCharsets.UTF_8);

    private Player2ProxyRequestCodecSelfTest() {
    }

    public static void main(String[] args) {
        System.setProperty("playerengine.selftest.offline", "true");
        newToNewRoundTrip();
        newServerOldClient();
        oldServerNewClient();
        noRoutingWritesEmptyTrailer();
        laterTrailerVersionReadsV1Fields();
        trailerEndingAfterSuggestion();
        malformedTrailers();
        invalidValues();
        sizeBounds();
        nonChatTrailerDropped();
        totalSizeRefused();
        malformedBaseFields();
        responsePacketUnchanged();
        relayNoteOncePerSession();
        System.out.println("Player2ProxyRequestCodecSelfTest: PASS");
    }

    // ---------------------------------------------------------------- old/new combinations

    private static void newToNewRoundTrip() {
        ChatRequestRouting routing = ChatRequestRouting.of(Player2Feature.DOING_TASKS, "deepseek_v3_2", "glm_4_7");
        FriendlyByteBuf buf = buffer();
        require(Player2ProxyRequestCodec.encodeRequest(buf, request("req-a", "POST", CHAT, routing)),
                "trailer written");
        Player2ProxyRequestCodec.ProxyRequest decoded = Player2ProxyRequestCodec.decodeRequest(buf);
        requireBase(decoded, "req-a", "POST", CHAT, "new->new");
        require(decoded.routing().equals(Optional.of(routing)), "new->new keeps key, suggestion and non-patron");
        require(buf.readableBytes() == 0, "new decoder consumes the whole packet");
    }

    private static void newServerOldClient() {
        ChatRequestRouting routing = ChatRequestRouting.of(Player2Feature.CHAT_AND_PERSONALITY, "a_model", null);
        FriendlyByteBuf buf = buffer();
        Player2ProxyRequestCodec.encodeRequest(buf, request("req-b", "POST", CHAT, routing));
        V0Request old = decodeRequestV0(buf);
        require(old.requestId.equals("req-b") && old.clientId.equals("game-key") && old.method.equals("POST")
                && old.endpoint.equals(CHAT) && Arrays.equals(old.body, BODY), "old client reads base fields intact");
        require(buf.readableBytes() > 0, "the trailer stays unread by an old client");
    }

    private static void oldServerNewClient() {
        FriendlyByteBuf buf = buffer();
        encodeRequestV0(buf, "req-c", "game-key", "POST", CHAT, BODY);
        Player2ProxyRequestCodec.ProxyRequest decoded = Player2ProxyRequestCodec.decodeRequest(buf);
        requireBase(decoded, "req-c", "POST", CHAT, "old->new");
        require(decoded.routing().isEmpty(), "old server: no trailer means no routing");
    }

    private static void noRoutingWritesEmptyTrailer() {
        FriendlyByteBuf buf = buffer();
        require(!Player2ProxyRequestCodec.encodeRequest(buf, request("req-d", "POST", CHAT, null)),
                "no routing, no trailer");
        decodeRequestV0(buf);
        require(buf.readableBytes() == 1 && buf.readVarInt() == 0, "trailerLength = 0 when there is no routing");
    }

    private static void laterTrailerVersionReadsV1Fields() {
        FriendlyByteBuf trailer = buffer();
        trailer.writeVarInt(2);
        trailer.writeUtf("planning-tasks");
        trailer.writeUtf("kimi_k2_6");
        trailer.writeUtf("deepseek_v3_2");
        trailer.writeUtf("a future field");
        trailer.writeVarInt(12345);
        Player2ProxyRequestCodec.ProxyRequest decoded = decodeWithTrailer("POST", CHAT, bytes(trailer));
        require(decoded.routing().equals(Optional.of(new ChatRequestRouting("planning-tasks", "kimi_k2_6",
                "deepseek_v3_2"))), "version 2 trailer: v1 fields read, the rest skipped");
    }

    private static void trailerEndingAfterSuggestion() {
        FriendlyByteBuf trailer = buffer();
        trailer.writeVarInt(1);
        trailer.writeUtf("doing-tasks");
        trailer.writeUtf("a_model");
        Player2ProxyRequestCodec.ProxyRequest decoded = decodeWithTrailer("POST", CHAT, bytes(trailer));
        require(decoded.routing().equals(Optional.of(new ChatRequestRouting("doing-tasks", "a_model", null))),
                "a trailer ending after the suggestion means non-patron = suggestion");
    }

    // ---------------------------------------------------------------- malformed and invalid

    private static void malformedTrailers() {
        byte[] good = validTrailer("doing-tasks", "a_model", "b_model");

        // Truncated: the length promises more than the packet holds.
        FriendlyByteBuf truncated = baseOnly("POST", CHAT);
        truncated.writeVarInt(good.length);
        truncated.writeBytes(good, 0, good.length - 3);
        requireNoRouting(Player2ProxyRequestCodec.decodeRequest(truncated), "length > remaining");

        // Truncated inside: a string length runs past the trailer slice.
        FriendlyByteBuf inner = buffer();
        inner.writeVarInt(1);
        inner.writeUtf("doing-tasks");
        inner.writeVarInt(40);
        inner.writeBytes("short".getBytes(StandardCharsets.UTF_8));
        requireNoRouting(decodeWithTrailer("POST", CHAT, bytes(inner)), "truncated string inside the trailer");

        // Length over the 512-byte cap.
        FriendlyByteBuf oversize = baseOnly("POST", CHAT);
        oversize.writeVarInt(513);
        oversize.writeBytes(new byte[513]);
        requireNoRouting(Player2ProxyRequestCodec.decodeRequest(oversize), "length > 512");

        // Version 0.
        FriendlyByteBuf v0 = buffer();
        v0.writeVarInt(0);
        v0.writeUtf("doing-tasks");
        v0.writeUtf("a_model");
        requireNoRouting(decodeWithTrailer("POST", CHAT, bytes(v0)), "trailer version 0");

        // Bad UTF-8 in the suggestion.
        FriendlyByteBuf badUtf = buffer();
        badUtf.writeVarInt(1);
        badUtf.writeUtf("doing-tasks");
        badUtf.writeVarInt(2);
        badUtf.writeBytes(new byte[] {(byte) 0xC3, (byte) 0x28});
        requireNoRouting(decodeWithTrailer("POST", CHAT, bytes(badUtf)), "malformed UTF-8");

        // A broken varInt length.
        FriendlyByteBuf badVarInt = baseOnly("POST", CHAT);
        badVarInt.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 1});
        requireNoRouting(Player2ProxyRequestCodec.decodeRequest(badVarInt), "broken varInt length");
    }

    private static void invalidValues() {
        requireNoRouting(decodeWithTrailer("POST", CHAT, validTrailer("Bad_Key", "a_model", "")),
                "key violating FEATURE_KEY drops everything");
        requireFeatureOnly(decodeWithTrailer("POST", CHAT, validTrailer("doing-tasks", "bad\r\nmodel", "")),
                "suggestion with CR/LF");
        requireFeatureOnly(decodeWithTrailer("POST", CHAT, validTrailer("doing-tasks", "bad model", "")),
                "suggestion with a space");
        requireFeatureOnly(decodeWithTrailer("POST", CHAT, validTrailer("doing-tasks", "good_model", "bad\tid")),
                "bad non-patron suggestion drops both suggestions");
        requireFeatureOnly(decodeWithTrailer("POST", CHAT, validTrailer("doing-tasks", "", "")),
                "empty suggestion means feature only");
    }

    private static void sizeBounds() {
        String twoByte128 = "é".repeat(64);
        String twoByte130 = "é".repeat(65);
        String ascii128 = "m".repeat(128);
        String ascii129 = "m".repeat(129);
        require(twoByte128.getBytes(StandardCharsets.UTF_8).length == 128, "fixture: 64 two-byte chars = 128 bytes");

        require(routingOf(validTrailer("doing-tasks", twoByte128, "")).suggestedModel().equals(twoByte128),
                "128-byte two-byte id accepted");
        requireNotSuggested(decodeWithTrailer("POST", CHAT, validTrailer("doing-tasks", twoByte130, "")),
                "130-byte id rejected");
        require(routingOf(validTrailer("doing-tasks", ascii128, "")).suggestedModel().equals(ascii128),
                "128-byte ASCII id accepted");
        requireNotSuggested(decodeWithTrailer("POST", CHAT, validTrailer("doing-tasks", ascii129, "")),
                "129-byte ASCII id rejected");

        // The longest valid trailer: 64-byte key and two 128-byte ids = 326 bytes, inside the 512 cap.
        String key64 = "a" + "b".repeat(63);
        ChatRequestRouting longest = new ChatRequestRouting(key64, ascii128, twoByte128);
        FriendlyByteBuf buf = buffer();
        require(Player2ProxyRequestCodec.encodeRequest(buf, request("req-long", "POST", CHAT, longest)),
                "longest valid trailer is written");
        FriendlyByteBuf copy = new FriendlyByteBuf(buf.copy());
        decodeRequestV0(copy);
        require(copy.readVarInt() == 326, "longest valid trailer is 326 bytes");
        require(Player2ProxyRequestCodec.decodeRequest(buf).routing().equals(Optional.of(longest)),
                "longest valid trailer round-trips");
    }

    private static void nonChatTrailerDropped() {
        ChatRequestRouting routing = ChatRequestRouting.of(Player2Feature.DOING_TASKS, "a_model", null);
        FriendlyByteBuf encoded = buffer();
        require(!Player2ProxyRequestCodec.encodeRequest(encoded, request("req-e", "GET", "/v1/joules", routing)),
                "the encoder writes no trailer for a non-chat request");
        requireNoRouting(decodeWithTrailer("GET", "/v1/joules", validTrailer("doing-tasks", "a_model", "")),
                "the decoder drops a trailer on a non-chat request");
        requireNoRouting(decodeWithTrailer("GET", CHAT, validTrailer("doing-tasks", "a_model", "")),
                "the decoder drops a trailer on GET chat");
    }

    private static void totalSizeRefused() {
        ChatRequestRouting routing = ChatRequestRouting.of(Player2Feature.DOING_TASKS, "a_model", null);
        byte[] nearCap = new byte[Player2ProxyRequestCodec.MAX_PAYLOAD_BYTES - 8];
        requireIae(() -> Player2ProxyRequestCodec.encodeRequest(buffer(), new Player2ProxyRequestCodec.ProxyRequest(
                "req-big", "game-key", "POST", CHAT, nearCap, Optional.of(routing))), "total over 1 MiB");
        requireIae(() -> Player2ProxyRequestCodec.encodeRequest(buffer(), new Player2ProxyRequestCodec.ProxyRequest(
                "req-big", "game-key", "POST", CHAT, new byte[Player2ProxyRequestCodec.MAX_PAYLOAD_BYTES + 1],
                Optional.empty())), "body over 1 MiB");
    }

    private static void malformedBaseFields() {
        try {
            Player2ProxyRequestCodec.decodeRequest(buffer());
            throw new AssertionError("empty packet must fail");
        } catch (Player2ProxyRequestCodec.MalformedProxyRequestException e) {
            require(e.requestId() == null, "no request id read from an empty packet");
        }
        FriendlyByteBuf idOnly = buffer();
        idOnly.writeUtf("req-partial");
        try {
            Player2ProxyRequestCodec.decodeRequest(idOnly);
            throw new AssertionError("partial packet must fail");
        } catch (Player2ProxyRequestCodec.MalformedProxyRequestException e) {
            require("req-partial".equals(e.requestId()), "the request id is kept for a success=false answer");
        }
    }

    // ---------------------------------------------------------------- response packet and relay note

    private static void responsePacketUnchanged() {
        // Today's client layout: UTF requestId, boolean success, byteArray body. The server reader consumes
        // exactly that (an unknown request id returns before the player is touched).
        RegistryFriendlyByteBuf response = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        response.writeUtf("unknown-" + UUID.randomUUID());
        response.writeBoolean(true);
        response.writeByteArray("{\"model\":\"m\"}".getBytes(StandardCharsets.UTF_8));
        Player2ClientApiBridge.handleClientProxyResponse(response, null);
        require(response.readableBytes() == 0, "the server reads exactly requestId/success/body");
    }

    private static void relayNoteOncePerSession() {
        UUID alex = UUID.randomUUID();
        UUID sam = UUID.randomUUID();
        require(Player2ClientApiBridge.noteRelayTrailer(alex, "Alex"), "first relayed chat request logs the note");
        require(!Player2ClientApiBridge.noteRelayTrailer(alex, "Alex"), "second one does not");
        require(Player2ClientApiBridge.noteRelayTrailer(sam, "Sam"), "another player gets their own note");
        Player2ClientApiBridge.onPlayerQuit(alex);
        require(Player2ClientApiBridge.noteRelayTrailer(alex, "Alex"), "after quit the next one logs again");
        Player2ClientApiBridge.onServerStopped();
        require(Player2ClientApiBridge.noteRelayTrailer(sam, "Sam"), "server stop clears every note");
    }

    // ---------------------------------------------------------------- v0 replicas (pre-trailer layout)

    private record V0Request(String requestId, String clientId, String method, String endpoint, byte[] body) {
    }

    /** Exact replica of the old server writer ({@code Player2ClientApiBridge#sendJsonObject} before the trailer). */
    static void encodeRequestV0(FriendlyByteBuf buf, String requestId, String clientId, String method,
            String endpoint, byte[] body) {
        buf.writeUtf(requestId);
        buf.writeUtf(clientId);
        buf.writeUtf(method == null ? "GET" : method);
        buf.writeUtf(endpoint == null ? "" : endpoint);
        buf.writeByteArray(body);
    }

    /** Exact replica of the old client reader ({@code PlayerEngineClient} receiver before the trailer). */
    static V0Request decodeRequestV0(FriendlyByteBuf buf) {
        String requestId = buf.readUtf();
        String clientId = buf.readUtf();
        String method = buf.readUtf();
        String endpoint = buf.readUtf();
        byte[] payload = buf.readByteArray(Player2ProxyRequestCodec.MAX_PAYLOAD_BYTES);
        return new V0Request(requestId, clientId, method, endpoint, payload);
    }

    // ---------------------------------------------------------------- helpers

    private static FriendlyByteBuf buffer() {
        return new FriendlyByteBuf(Unpooled.buffer());
    }

    private static Player2ProxyRequestCodec.ProxyRequest request(String id, String method, String endpoint,
            ChatRequestRouting routing) {
        return new Player2ProxyRequestCodec.ProxyRequest(id, "game-key", method, endpoint, BODY,
                Optional.ofNullable(routing));
    }

    private static FriendlyByteBuf baseOnly(String method, String endpoint) {
        FriendlyByteBuf buf = buffer();
        encodeRequestV0(buf, "req-x", "game-key", method, endpoint, BODY);
        return buf;
    }

    private static Player2ProxyRequestCodec.ProxyRequest decodeWithTrailer(String method, String endpoint,
            byte[] trailer) {
        FriendlyByteBuf buf = baseOnly(method, endpoint);
        buf.writeVarInt(trailer.length);
        buf.writeBytes(trailer);
        return Player2ProxyRequestCodec.decodeRequest(buf);
    }

    private static byte[] validTrailer(String key, String suggestion, String nonPatron) {
        FriendlyByteBuf trailer = buffer();
        trailer.writeVarInt(1);
        trailer.writeUtf(key);
        trailer.writeUtf(suggestion);
        trailer.writeUtf(nonPatron);
        return bytes(trailer);
    }

    private static ChatRequestRouting routingOf(byte[] trailer) {
        return decodeWithTrailer("POST", CHAT, trailer).routing()
                .orElseThrow(() -> new AssertionError("expected routing"));
    }

    private static byte[] bytes(FriendlyByteBuf buf) {
        byte[] out = new byte[buf.readableBytes()];
        buf.readBytes(out);
        return out;
    }

    private static void requireBase(Player2ProxyRequestCodec.ProxyRequest decoded, String id, String method,
            String endpoint, String label) {
        require(decoded.requestId().equals(id) && decoded.clientId().equals("game-key")
                && decoded.method().equals(method) && decoded.endpoint().equals(endpoint)
                && Arrays.equals(decoded.body(), BODY), label + ": base fields intact");
    }

    private static void requireNoRouting(Player2ProxyRequestCodec.ProxyRequest decoded, String label) {
        require(decoded.routing().isEmpty(), label + ": expected no routing headers, got " + decoded.routing());
        require(Arrays.equals(decoded.body(), BODY), label + ": the request itself is intact");
    }

    private static void requireFeatureOnly(Player2ProxyRequestCodec.ProxyRequest decoded, String label) {
        require(decoded.routing().isPresent() && decoded.routing().get().suggestedModel() == null
                && decoded.routing().get().nonPatronSuggestion() == null, label + ": expected feature-only routing");
    }

    private static void requireNotSuggested(Player2ProxyRequestCodec.ProxyRequest decoded, String label) {
        require(decoded.routing().isEmpty() || decoded.routing().get().suggestedModel() == null,
                label + ": the suggestion must be dropped");
    }

    private static void requireIae(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(label + ": expected IllegalArgumentException");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
