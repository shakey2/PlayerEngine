package com.player2.playerengine.player2api.auth;

import com.player2.playerengine.player2api.OfflineWorldFixtures;
import com.player2.playerengine.player2api.OfflineWorldFixtures.LogCapture;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import com.player2.playerengine.player2api.utils.HTTPUtils;
import com.player2.playerengine.player2api.utils.LocalAPIDiscovery;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.entity.player.Player;
import org.apache.logging.log4j.Level;

/**
 * Repeated connection checks write a line only when something changes, and no line holds a key, a token or a link.
 * The returned values are unchanged. The "app" is a port file in a temporary folder and a loopback server.
 */
public final class ConnectionCheckLogSelfTest {
    private static final String CLIENT = "selftest-client";
    private static final String SECRET = "p2-secret-token-123";
    private static final String LINK = "https://player2.example/link?code=ABC";
    private static final int CHECKS = 100;

    private ConnectionCheckLogSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        java.io.PrintStream console = System.out;
        RoutingSelfTestSupport.bootstrap();
        System.setOut(console);
        Path dir = Files.createTempDirectory("pe-connection-check-");
        try (LogCapture auth = new LogCapture(AuthenticationManager.class);
                LogCapture discovery = new LogCapture(LocalAPIDiscovery.class)) {
            noApp(dir, auth, discovery);
            brokenPortFile(dir, auth, discovery);
            refusingApp(dir, auth, discovery);
            otherFailuresLogOnlyTheirType(auth);
            joinCheckLogsEveryTime(auth);
        } finally {
            try (var files = Files.walk(dir)) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
        System.out.println("ConnectionCheckLogSelfTest: all checks passed");
    }

    /** No port file: a repeated check writes nothing itself and discovery says it once. */
    private static void noApp(Path dir, LogCapture auth, LogCapture discovery) {
        AuthenticationManager manager = AuthenticationManager.getInstance();
        Player player = player("NoApp");
        Path missing = dir.resolve("missing.port");
        for (int i = 0; i < CHECKS; i++) {
            check(!manager.tryLocalAuth(player, CLIENT, false, app(missing)), "no app is not connected");
        }
        check(auth.drain().isEmpty(), "no app: AuthenticationManager writes nothing");
        List<LogCapture.Line> lines = discovery.drain();
        check(lines.size() == 1 && lines.get(0).level() == Level.DEBUG, "no app: one discovery line, got " + lines);
    }

    private static void brokenPortFile(Path dir, LogCapture auth, LogCapture discovery) throws IOException {
        AuthenticationManager manager = AuthenticationManager.getInstance();
        Player player = player("Broken");
        Path broken = Files.writeString(dir.resolve("broken.port"), SECRET);
        for (int i = 0; i < CHECKS; i++) {
            check(!manager.tryLocalAuth(player, CLIENT, false, app(broken)), "a broken port file is not connected");
            check(LocalAPIDiscovery.getLocalApiUrl(broken) == null, "a broken port file gives no address");
        }
        check(auth.drain().isEmpty(), "broken port file: AuthenticationManager writes nothing");
        List<LogCapture.Line> lines = discovery.drain();
        check(lines.size() == 1 && lines.get(0).level() == Level.WARN, "broken port file: one WARN, got " + lines);
        requireClean(lines);

        // The state changes, so the next state is written again, once.
        Path fixed = Files.writeString(dir.resolve("fixed.port"), "4315\n");
        for (int i = 0; i < CHECKS; i++) {
            check("http://127.0.0.1:4315".equals(LocalAPIDiscovery.getLocalApiUrl(fixed)), "address unchanged");
        }
        lines = discovery.drain();
        check(lines.size() == 1 && lines.get(0).level() == Level.DEBUG, "found app: one line, got " + lines);
        requireClean(lines);
        LocalAPIDiscovery.getLocalApiUrl(broken);
        check(discovery.drain().size() == 1, "broken again is news again");
    }

    /** A real request to a loopback app that refuses, with a token and a link in its reply. */
    private static void refusingApp(Path dir, LogCapture auth, LogCapture discovery) throws Exception {
        AtomicInteger status = new AtomicInteger(403);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] reply = (status.get() == 200 ? "{}" : "{\"error\": \"" + SECRET + " " + LINK + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        server.start();
        try {
            Path portFile = Files.writeString(dir.resolve("api.port"), "" + server.getAddress().getPort());
            AuthenticationManager manager = AuthenticationManager.getInstance();
            Player player = player("Refused");
            AuthenticationManager.LocalAuthRequest request = app(portFile);

            List<LogCapture.Line> lines = repeat(manager, player, request, auth);
            requireOneWarn(lines, "(HTTP 403)", "a refusing app");

            status.set(500);
            requireOneWarn(repeat(manager, player, request, auth), "(HTTP 500)", "a new reason");

            // A check that ends without an error forgets the player, so the old reason is news again.
            status.set(200);
            check(repeat(manager, player, request, auth).isEmpty(), "a clean check without a key writes nothing");
            status.set(500);
            requireOneWarn(repeat(manager, player, request, auth), "(HTTP 500)", "after a clean check");

            // State is per player and client id.
            requireOneWarn(repeat(manager, player("Other"), request, auth), "(HTTP 500)", "another player");

            AuthenticationManager.shutdownAndReset();
            requireOneWarn(repeat(manager, player, request, auth), "(HTTP 500)", "after a reset");
            discovery.drain();
        } finally {
            server.stop(0);
        }
    }

    private static void otherFailuresLogOnlyTheirType(LogCapture auth) {
        AuthenticationManager manager = AuthenticationManager.getInstance();
        List<LogCapture.Line> lines = repeat(manager, player("Odd"), clientId -> {
            throw new IOException("Server returned " + SECRET + " for URL: " + LINK);
        }, auth);
        requireOneWarn(lines, "IOException", "an unexpected failure");
    }

    /** {@code checkAuth} runs once per join and keeps its lines. */
    private static void joinCheckLogsEveryTime(LogCapture auth) {
        AuthenticationManager manager = AuthenticationManager.getInstance();
        Player player = player("Join");
        for (int i = 0; i < CHECKS; i++) {
            check(!manager.tryLocalAuth(player, CLIENT, true, clientId -> null), "no key is not connected");
        }
        List<LogCapture.Line> lines = auth.drain();
        check(lines.size() == CHECKS && lines.stream().allMatch(line -> line.level() == Level.INFO
                        && line.text().startsWith("Attempting local login check")),
                "the join check writes its start line each time, got " + lines.size());
        for (int i = 0; i < 3; i++) {
            manager.tryLocalAuth(player, CLIENT, true, clientId -> {
                throw new IOException("refused");
            });
        }
        check(auth.drain().stream().filter(line -> line.level() == Level.WARN).count() == 3,
                "the join check warns each time");
    }

    /** The request {@code hasApiConnection} makes, against the app named by {@code portFile}. */
    private static AuthenticationManager.LocalAuthRequest app(Path portFile) {
        return clientId -> {
            String url = LocalAPIDiscovery.getLocalApiUrl(portFile);
            if (url == null) {
                return null;
            }
            var response = HTTPUtils.sendRequest(url, "/v1/login/web/" + clientId, true, new JsonObject(), null);
            var key = response.get("p2Key");
            return key == null || key.isJsonNull() ? null : key.getAsString();
        };
    }

    private static List<LogCapture.Line> repeat(AuthenticationManager manager, Player player,
            AuthenticationManager.LocalAuthRequest request, LogCapture auth) {
        for (int i = 0; i < CHECKS; i++) {
            check(!manager.tryLocalAuth(player, CLIENT, false, request), "a failing check is not connected");
        }
        return auth.drain();
    }

    private static void requireOneWarn(List<LogCapture.Line> lines, String reason, String label) {
        check(lines.size() == 1 && lines.get(0).level() == Level.WARN && lines.get(0).text().contains(reason),
                label + ": one WARN naming " + reason + ", got " + lines);
        requireClean(lines);
    }

    private static void requireClean(List<LogCapture.Line> lines) {
        for (LogCapture.Line line : lines) {
            check(!line.text().contains(SECRET) && !line.text().contains("://"),
                    "no key, token or link in a line: " + line.text());
        }
    }

    private static Player player(String name) {
        return OfflineWorldFixtures.player(null, UUID.randomUUID(), name);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
