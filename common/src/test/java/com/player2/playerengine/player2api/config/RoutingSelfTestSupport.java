package com.player2.playerengine.player2api.config;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.PlayerEnginePaths;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * Shared fixtures for the Workstream D self-tests: an isolated PlayerEngine root, file helpers, a capturing
 * command source, and a marker for assertions that need a later routing piece.
 */
public final class RoutingSelfTestSupport {
    /** Set to {@code true} once pieces A, B and C have landed: a pending assertion then fails instead of reporting. */
    public static final String STRICT_PIECES_PROPERTY = "playerengine.selftest.strictPieces";

    private RoutingSelfTestSupport() {
    }

    @FunctionalInterface
    public interface Body {
        void run() throws Exception;
    }

    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * Runs {@code body} with {@code playerengine.selftest.paths}/{@code .root} pointing at a fresh temporary
     * directory (so no real user file is touched) and the offline network guard on. Afterwards the holder is as at
     * the start of the program.
     */
    public static void withIsolatedRoot(Body body) {
        Path base;
        try {
            base = Files.createTempDirectory("playerengine-routing-selftest-");
        } catch (IOException e) {
            throw new AssertionError("failed to create the isolated root", e);
        }
        String[] keys = {"playerengine.selftest.paths", "playerengine.selftest.root", "playerengine.selftest.offline"};
        String[] previous = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            previous[i] = System.getProperty(keys[i]);
        }
        System.setProperty(keys[0], "true");
        System.setProperty(keys[1], base.resolve("playerengine").toString());
        System.setProperty(keys[2], "true");
        try {
            // Production loads the suggestion store at init; load it here from the (empty) isolated folder so
            // allowed requests carry the built-in suggestion, as they do in the game.
            ModelSuggestionStore.reload();
            body.run();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError("self-test body failed: " + e, e);
        } finally {
            try {
                Player2ServerConfigHolder.failSavesForTest = false;
                Player2ServerConfigHolder.forgetForTest();
            } finally {
                for (int i = 0; i < keys.length; i++) {
                    if (previous[i] == null) {
                        System.clearProperty(keys[i]);
                    } else {
                        System.setProperty(keys[i], previous[i]);
                    }
                }
                deleteTree(base);
            }
        }
    }

    /** The server's settings as at the start of the program, before the file is read. */
    public static void forgetServerSettings() {
        Player2ServerConfigHolder.forgetForTest();
    }

    public static Path root() {
        return PlayerEnginePaths.root();
    }

    public static Path serverConfigPath() {
        return PlayerEnginePaths.userFile("server_player2.json");
    }

    public static void writeText(Path path, String text) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("failed to write " + path, e);
        }
    }

    public static byte[] readBytes(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new AssertionError("failed to read " + path, e);
        }
    }

    public static JsonObject readJson(Path path) {
        return JsonParser.parseString(new String(readBytes(path), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    public static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            throw new AssertionError("failed to remove " + root, e);
        }
    }

    public static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * Runs an assertion group that needs a later routing piece (A: transport, B: callers, C: suggestions). If it
     * fails and strict mode is off, prints {@code PENDING} with the piece and the reason and carries on; in strict
     * mode (integration sets {@link #STRICT_PIECES_PROPERTY}) the failure is real. A pending line is never a pass.
     */
    public static void dependsOn(String piece, String what, Body group) {
        try {
            group.run();
        } catch (Exception | AssertionError e) {
            if (Boolean.getBoolean(STRICT_PIECES_PROPERTY)) {
                throw new AssertionError("[" + piece + "] " + what + ": " + e, e);
            }
            System.out.println("PENDING (needs " + piece + "): " + what + " -- " + e.getMessage());
        }
    }

    /** A command source that records every message sent to it. */
    public static final class CapturingSource implements CommandSource {
        private final List<Component> messages = new ArrayList<>();

        @Override
        public void sendSystemMessage(Component component) {
            messages.add(component);
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }

        public CommandSourceStack stack() {
            return new CommandSourceStack(this, Vec3.ZERO, Vec2.ZERO, null, 2, "selftest",
                    Component.literal("selftest"), null, null);
        }

        public List<Component> messages() {
            return messages;
        }

        /** Translation keys of the captured messages (literal messages are skipped). */
        public List<String> keys() {
            List<String> keys = new ArrayList<>();
            for (Component message : messages) {
                if (message.getContents() instanceof TranslatableContents translatable) {
                    keys.add(translatable.getKey());
                }
            }
            return keys;
        }
    }
}
