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
import java.util.OptionalLong;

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
 *   varLong sendWindowMs               // version 2 only: the decision send window in milliseconds
 *   ...future append-only fields
 * </pre>
 *
 * <p>Version 2 is written only when a send window is given (only the bounded decision relay gives one); its
 * routing fields are empty strings when there is no routing (an empty feature key means "no routing"). Chat
 * requests keep the version-1 trailer byte for byte.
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
    /** Version-1 fields followed by {@code varLong sendWindowMs}. */
    public static final int SEND_WINDOW_TRAILER_VERSION = 2;
    /** Byte caps for the trailer strings: feature key 64 ASCII bytes, model ids 128 UTF-8 bytes. */
    static final int MAX_FEATURE_KEY_BYTES = 64;
    static final int MAX_MODEL_ID_BYTES = Player2RoutingHeaders.MAX_MODEL_ID_UTF8_BYTES;

    private Player2ProxyRequestCodec() {
    }

    /**
     * One decoded (or to-be-encoded) proxy request. {@code routing} is empty when no usable trailer exists;
     * {@code sendWindowMs} is present only with a version-2 trailer (decision relay).
     */
    public record ProxyRequest(String requestId, String clientId, String method, String endpoint, byte[] body,
            Optional<ChatRequestRouting> routing, OptionalLong sendWindowMs) {
        public ProxyRequest {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(clientId, "clientId");
            method = method == null ? "GET" : method;
            endpoint = endpoint == null ? "" : endpoint;
            body = body == null ? new byte[0] : body;
            routing = routing == null ? Optional.empty() : routing;
            sendWindowMs = sendWindowMs == null ? OptionalLong.empty() : sendWindowMs;
            if (sendWindowMs.isPresent() && sendWindowMs.getAsLong() < 0) {
                throw new IllegalArgumentException("negative send window");
            }
        }

        public ProxyRequest(String requestId, String clientId, String method, String endpoint, byte[] body,
                Optional<ChatRequestRouting> routing) {
            this(requestId, clientId, method, endpoint, body, routing, OptionalLong.empty());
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
        boolean routingWritten = false;
        ChatRequestRouting routing = request.routing().isPresent()
                && Player2HTTPUtils.isRoutableChatRequest(request.method(), request.endpoint())
                ? request.routing().get() : null;
        if (request.sendWindowMs().isPresent()) {
            trailer = encodeSendWindowTrailer(routing, request.sendWindowMs().getAsLong());
            routingWritten = routing != null;
        } else if (routing != null) {
            trailer = encodeTrailer(routing);
            routingWritten = trailer != null;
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
        return routingWritten;
    }

    /** Version-2 trailer: the version-1 fields (empty strings without routing), then the send window. */
    private static byte[] encodeSendWindowTrailer(@Nullable ChatRequestRouting routing, long sendWindowMs) {
        FriendlyByteBuf trailer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            trailer.writeVarInt(SEND_WINDOW_TRAILER_VERSION);
            trailer.writeUtf(routing == null ? "" : routing.featureKey());
            trailer.writeUtf(routing == null || routing.suggestedModel() == null ? "" : routing.suggestedModel());
            trailer.writeUtf(routing == null || routing.nonPatronSuggestion() == null
                    ? "" : routing.nonPatronSuggestion());
            trailer.writeVarLong(sendWindowMs);
            if (trailer.readableBytes() > MAX_TRAILER_BYTES) {
                throw new IllegalArgumentException("Player2 proxy send-window trailer exceeds the cap");
            }
            byte[] bytes = new byte[trailer.readableBytes()];
            trailer.readBytes(bytes);
            return bytes;
        } finally {
            trailer.release();
        }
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

        DecodedTrailer trailer = decodeTrailer(buf);
        Optional<ChatRequestRouting> routing = trailer.routing();
        if (routing.isPresent() && !Player2HTTPUtils.isRoutableChatRequest(method, endpoint)) {
            LOGGER.debug("Client: Player2 proxy {} routing trailer ignored on a non-chat request", requestId);
            routing = Optional.empty();
        }
        return new ProxyRequest(requestId, clientId, method, endpoint, body, routing, trailer.sendWindowMs());
    }

    private record DecodedTrailer(Optional<ChatRequestRouting> routing, OptionalLong sendWindowMs) {
        static final DecodedTrailer NONE = new DecodedTrailer(Optional.empty(), OptionalLong.empty());
    }

    private static DecodedTrailer decodeTrailer(FriendlyByteBuf buf) {
        if (buf.readableBytes() == 0) {
            return DecodedTrailer.NONE;
        }
        try {
            int length = buf.readVarInt();
            if (length == 0) {
                return DecodedTrailer.NONE;
            }
            if (length < 0 || length > MAX_TRAILER_BYTES || length > buf.readableBytes()) {
                LOGGER.debug("Client: Player2 proxy routing trailer length {} unusable; no routing", length);
                return DecodedTrailer.NONE;
            }
            FriendlyByteBuf trailer = new FriendlyByteBuf(buf.readSlice(length));
            int version = trailer.readVarInt();
            if (version < 1) {
                LOGGER.debug("Client: Player2 proxy routing trailer version {} unusable; no routing", version);
                return DecodedTrailer.NONE;
            }
            // Version > 1 is read the same way: fields are append-only, the rest is skipped.
            String featureKey = readStrictUtf(trailer, MAX_FEATURE_KEY_BYTES);
            String suggestion = readStrictUtf(trailer, MAX_MODEL_ID_BYTES);
            String nonPatron = trailer.readableBytes() > 0 ? readStrictUtf(trailer, MAX_MODEL_ID_BYTES) : "";
            OptionalLong sendWindowMs = OptionalLong.empty();
            if (version >= SEND_WINDOW_TRAILER_VERSION && trailer.readableBytes() > 0) {
                long window = trailer.readVarLong();
                if (window >= 0) {
                    sendWindowMs = OptionalLong.of(window);
                }
            }
            // An empty feature key means "no routing" (version 2 without routing).
            Optional<ChatRequestRouting> routing = featureKey.isEmpty()
                    ? Optional.empty() : ChatRequestRouting.fromWire(featureKey, suggestion, nonPatron);
            return new DecodedTrailer(routing, sendWindowMs);
        } catch (RuntimeException | CharacterCodingException e) {
            LOGGER.debug("Client: Player2 proxy routing trailer unreadable ({}); no routing",
                    e.getClass().getSimpleName());
            return DecodedTrailer.NONE;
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
