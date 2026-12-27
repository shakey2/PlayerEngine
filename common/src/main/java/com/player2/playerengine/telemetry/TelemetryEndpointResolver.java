package com.player2.playerengine.telemetry;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The one place the receiver address comes from (plan section 16.1): the jar's built-in address
 * {@link #BUILT_IN_RESOURCE} ({@code {"receiver_url": "...", "test_marker": true}}). A public release always uses it:
 * no file, server, system property, config key or command can send players' data anywhere else. Only a jar without a
 * built-in address, or one marked as test, reads {@code <gameDir>/playerengine/telemetry_receiver.json} (same format).
 *
 * <p>No address is ever written in source. Only {@code script-tools/build-staging.ps1} (staging receiver, marked as
 * test) and {@code script-tools/build-production.ps1} (production receiver) put the built-in file into the loader jars,
 * from an address file outside every repository (backlog M11). Any other build, and the self-test classpath, has none:
 * no address, no sending.
 */
public final class TelemetryEndpointResolver {
    /** Classpath resource the release build scripts add to the loader jars; absent in every other build. */
    public static final String BUILT_IN_RESOURCE = "/playerengine/telemetry_receiver_builtin.json";
    public static final String FILE_NAME = "telemetry_receiver.json";

    private static final int MAX_FILE_BYTES = 4096;
    private static final int MAX_URL_CHARS = 200;
    private static final Pattern IPV4 = Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$");

    public enum State { NONE, VALID, INVALID }

    /** {@code uri} is set only when {@code state} is VALID; {@code testMarker} marks bundles and deletions as test. */
    public record Endpoint(State state, @Nullable URI uri, boolean testMarker) {
        public boolean valid() {
            return state == State.VALID && uri != null;
        }

        public URI resolve(String path) {
            String base = uri.toString();
            if (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            return URI.create(base + path);
        }
    }

    private TelemetryEndpointResolver() {
    }

    /**
     * The jar's built-in address ({@link #builtIn()}). In a development or test build only, a present
     * {@code <playerengineRoot>/telemetry_receiver.json} wins over it, even when that file is invalid.
     */
    public static Endpoint resolve(Path playerengineRoot) {
        return resolve(playerengineRoot, builtIn());
    }

    /** {@link #resolve(Path)} with the built-in address given, so self-tests can check the rules without a release jar. */
    public static Endpoint resolve(Path playerengineRoot, Endpoint builtIn) {
        if (builtIn.state() != State.NONE && !builtIn.testMarker()) {
            return builtIn;
        }
        Path file = playerengineRoot.resolve(FILE_NAME);
        if (!Files.exists(file)) {
            return builtIn;
        }
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_FILE_BYTES) {
                return new Endpoint(State.INVALID, null, false);
            }
            return parse(Files.readAllBytes(file));
        } catch (IOException | RuntimeException e) {
            return new Endpoint(State.INVALID, null, false);
        }
    }

    /** The built-in address from {@link #BUILT_IN_RESOURCE}: NONE when the jar has none, INVALID when it can't be read. */
    public static Endpoint builtIn() {
        try (InputStream in = TelemetryEndpointResolver.class.getResourceAsStream(BUILT_IN_RESOURCE)) {
            if (in == null) {
                return new Endpoint(State.NONE, null, false);
            }
            byte[] bytes = in.readNBytes(MAX_FILE_BYTES + 1);
            return bytes.length > MAX_FILE_BYTES ? new Endpoint(State.INVALID, null, false) : parse(bytes);
        } catch (IOException | RuntimeException e) {
            return new Endpoint(State.INVALID, null, false);
        }
    }

    /** Parses one address file ({@code {"receiver_url": "...", "test_marker": true}}); an empty address is INVALID here. */
    public static Endpoint parse(byte[] json) {
        try {
            JsonElement root = JsonParser.parseString(new String(json, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) {
                return new Endpoint(State.INVALID, null, false);
            }
            JsonObject o = root.getAsJsonObject();
            JsonElement url = o.get("receiver_url");
            JsonElement marker = o.get("test_marker");
            boolean test = marker != null && marker.isJsonPrimitive() && marker.getAsJsonPrimitive().isBoolean()
                    && marker.getAsBoolean();
            if (url == null || !url.isJsonPrimitive() || !url.getAsJsonPrimitive().isString()) {
                return new Endpoint(State.INVALID, null, test);
            }
            Endpoint e = fromUrl(url.getAsString(), test);
            return e.state() == State.NONE ? new Endpoint(State.INVALID, null, test) : e;
        } catch (RuntimeException e) {
            return new Endpoint(State.INVALID, null, false);
        }
    }

    /** Validates one address: https only (plain http only for loopback), at most 200 chars, no credentials, no IP host except loopback. */
    public static Endpoint fromUrl(@Nullable String url, boolean testMarker) {
        if (url == null || url.isEmpty()) {
            return new Endpoint(State.NONE, null, testMarker);
        }
        if (url.length() > MAX_URL_CHARS || !url.equals(url.trim())) {
            return new Endpoint(State.INVALID, null, testMarker);
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return new Endpoint(State.INVALID, null, testMarker);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.isOpaque()) {
            return new Endpoint(State.INVALID, null, testMarker);
        }
        boolean loopback = host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]");
        boolean ipLiteral = IPV4.matcher(host).matches() || host.startsWith("[");
        if (ipLiteral && !loopback) {
            return new Endpoint(State.INVALID, null, testMarker);
        }
        if (!scheme.equals("https") && !(scheme.equals("http") && loopback)) {
            return new Endpoint(State.INVALID, null, testMarker);
        }
        return new Endpoint(State.VALID, uri, testMarker);
    }
}
