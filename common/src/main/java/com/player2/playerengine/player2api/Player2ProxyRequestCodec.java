package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.Player2RoutingHeaders;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

/**
 * Wire codec for the S2C Player2 proxy request ({@code playerengine:client_player2_proxy_request}).
 *
 * <p>The base fields stay exactly {@code UTF requestId, UTF clientId, UTF method, UTF endpoint, byteArray body}.
 * After them comes a version-tolerant trailer that older readers never parse:
 *
 * <pre>
 * varInt trailerLength (0..512)       // bytes that follow; readers skip what they do not understand
 *   varInt trailerVersion (= 1)
 *   UTF    featureKey                  // "" = none
 *   UTF    suggestedModel              // "" = none
 *   UTF    nonPatronSuggestion         // "" = same as suggestedModel; used only for the 402 account-switch resend
 *   ...future append-only fields
 * </pre>
 *
 * <p>Works on {@link FriendlyByteBuf} only, so the file is identical on 1.20.1 and 1.21.1. The response packet
 * is not changed and has no codec here. Any problem inside the trailer means "no routing headers"; the request
 * itself still runs as before.
 */
public final class Player2ProxyRequestCodec {
    private static final Logger LOGGER = LogManager.getLogger();

    /** Body and total encoded-size ceiling (the vanilla clientbound custom-payload limit). */
    public static final int MAX_PAYLOAD_BYTES = 1_048_576;
    public static final int MAX_TRAILER_BYTES = 512;
    public static final int TRAILER_VERSION = 1;
    /** Byte caps for the trailer strings: feature key 64 ASCII bytes, model ids 128 UTF-8 bytes. */
    static final int MAX_FEATURE_KEY_BYTES = 64;
    static final int MAX_MODEL_ID_BYTES = Player2RoutingHeaders.MAX_MODEL_ID_UTF8_BYTES;

    private Player2ProxyRequestCodec() {
    }

    /** One decoded (or to-be-encoded) proxy request. {@code routing} is empty when no usable trailer exists. */
    public record ProxyRequest(String requestId, String clientId, String method, String endpoint, byte[] body,
            Optional<ChatRequestRouting> routing) {
        public ProxyRequest {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(clientId, "clientId");
            method = method == null ? "GET" : method;
            endpoint = endpoint == null ? "" : endpoint;
            body = body == null ? new byte[0] : body;
            routing = routing == null ? Optional.empty() : routing;
        }
    }

    /** The base fields could not be read. {@link #requestId()} is set when the request id itself was read. */
    public static final class MalformedProxyRequestException extends RuntimeException {
        private final @Nullable String requestId;

        MalformedProxyRequestException(@Nullable String requestId, Throwable cause) {
            super("malformed Player2 proxy request", cause);
            this.requestId = requestId;
        }

        public @Nullable String requestId() {
            return requestId;
        }
    }

    /**
     * Writes the base fields and the trailer. The trailer carries routing only for
     * {@code POST /v1/chat/completions} with a routing present; otherwise {@code trailerLength = 0}.
     *
     * @return true when a routing trailer was written
     * @throws IllegalArgumentException when the body or the total encoded size exceeds {@link #MAX_PAYLOAD_BYTES}
     */
    public static boolean encodeRequest(FriendlyByteBuf buf, ProxyRequest request) {
        if (request.body().length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Player2 proxy request too large: " + request.body().length + " bytes");
        }
        int start = buf.writerIndex();
        buf.writeUtf(request.requestId());
        buf.writeUtf(request.clientId());
        buf.writeUtf(request.method());
        buf.writeUtf(request.endpoint());
        buf.writeByteArray(request.body());

        byte[] trailer = null;
        if (request.routing().isPresent() && Player2HTTPUtils.isRoutableChatRequest(request.method(), request.endpoint())) {
            trailer = encodeTrailer(request.routing().get());
        }
        if (trailer == null) {
            buf.writeVarInt(0);
        } else {
            buf.writeVarInt(trailer.length);
            buf.writeBytes(trailer);
        }

        int total = buf.writerIndex() - start;
        if (total > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Player2 proxy request too large: " + total + " bytes");
        }
        return trailer != null;
    }

    /** Trailer bytes (version, key, suggestion, non-patron suggestion), or null if they would exceed the cap. */
    private static @Nullable byte[] encodeTrailer(ChatRequestRouting routing) {
        FriendlyByteBuf trailer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            trailer.writeVarInt(TRAILER_VERSION);
            trailer.writeUtf(routing.featureKey());
            trailer.writeUtf(routing.suggestedModel() == null ? "" : routing.suggestedModel());
            trailer.writeUtf(routing.nonPatronSuggestion() == null ? "" : routing.nonPatronSuggestion());
            if (trailer.readableBytes() > MAX_TRAILER_BYTES) {
                LOGGER.warn("Player2 proxy routing trailer of {} bytes exceeds {}; sent without routing",
                        trailer.readableBytes(), MAX_TRAILER_BYTES);
                return null;
            }
            byte[] bytes = new byte[trailer.readableBytes()];
            trailer.readBytes(bytes);
            return bytes;
        } finally {
            trailer.release();
        }
    }

    /**
     * Reads the base fields as before, then the trailer if any bytes remain. A missing, empty or unusable
     * trailer, or a non-chat request, gives {@code routing = empty}; it never throws for trailer problems.
     *
     * @throws MalformedProxyRequestException when a base field cannot be read
     */
    public static ProxyRequest decodeRequest(FriendlyByteBuf buf) {
        String requestId = null;
        String clientId;
        String method;
        String endpoint;
        byte[] body;
        try {
            requestId = buf.readUtf();
            clientId = buf.readUtf();
            method = buf.readUtf();
            endpoint = buf.readUtf();
            body = buf.readByteArray(MAX_PAYLOAD_BYTES);
        } catch (RuntimeException e) {
            throw new MalformedProxyRequestException(requestId, e);
        }

        Optional<ChatRequestRouting> routing = decodeTrailer(buf);
        if (routing.isPresent() && !Player2HTTPUtils.isRoutableChatRequest(method, endpoint)) {
            LOGGER.debug("Client: Player2 proxy {} routing trailer ignored on a non-chat request", requestId);
            routing = Optional.empty();
        }
        return new ProxyRequest(requestId, clientId, method, endpoint, body, routing);
    }

    private static Optional<ChatRequestRouting> decodeTrailer(FriendlyByteBuf buf) {
        if (buf.readableBytes() == 0) {
            return Optional.empty();
        }
        try {
            int length = buf.readVarInt();
            if (length == 0) {
                return Optional.empty();
            }
            if (length < 0 || length > MAX_TRAILER_BYTES || length > buf.readableBytes()) {
                LOGGER.debug("Client: Player2 proxy routing trailer length {} unusable; no routing", length);
                return Optional.empty();
            }
            FriendlyByteBuf trailer = new FriendlyByteBuf(buf.readSlice(length));
            int version = trailer.readVarInt();
            if (version < 1) {
                LOGGER.debug("Client: Player2 proxy routing trailer version {} unusable; no routing", version);
                return Optional.empty();
            }
            // Version > 1 is read the same way: fields are append-only, the rest is skipped.
            String featureKey = readStrictUtf(trailer, MAX_FEATURE_KEY_BYTES);
            String suggestion = readStrictUtf(trailer, MAX_MODEL_ID_BYTES);
            String nonPatron = trailer.readableBytes() > 0 ? readStrictUtf(trailer, MAX_MODEL_ID_BYTES) : "";
            return ChatRequestRouting.fromWire(featureKey, suggestion, nonPatron);
        } catch (RuntimeException | CharacterCodingException e) {
            LOGGER.debug("Client: Player2 proxy routing trailer unreadable ({}); no routing",
                    e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Reads a {@code UTF} field (varInt byte length + UTF-8 bytes) with a byte cap and strict UTF-8 decoding:
     * an over-cap length, truncation or malformed UTF-8 throws.
     */
    private static String readStrictUtf(FriendlyByteBuf buf, int maxBytes) throws CharacterCodingException {
        int length = buf.readVarInt();
        if (length < 0 || length > maxBytes || length > buf.readableBytes()) {
            throw new IllegalStateException("trailer string length out of bounds");
        }
        byte[] bytes = new byte[length];
        buf.readBytes(bytes);
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }
}
