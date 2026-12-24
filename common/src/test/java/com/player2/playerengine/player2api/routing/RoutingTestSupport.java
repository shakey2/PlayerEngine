package com.player2.playerengine.player2api.routing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2PayerMode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.Consumer;

/** Shared helpers for the routing self-tests (plain {@code main} tests; no network, no game). */
final class RoutingTestSupport {

    private RoutingTestSupport() {
    }

    /** The 63 built-in rows from the plan's table: preset, feature, non-patron id, patron id. */
    static final String[][] EXPECTED_TABLE = {
            {"budget-a", "chat-and-personality", "gpt_6_luna", "gpt_6_luna"},
            {"budget-a", "doing-tasks", "gpt_6_luna", "gpt_6_luna"},
            {"budget-a", "planning-tasks", "gpt_6_luna", "gpt_6_luna"},
            {"budget-a", "summaries-and-labels", "gpt_6_luna", "gpt_6_luna"},
            {"budget-a", "long-term-memory", "gpt_6_luna", "gpt_6_luna"},
            {"budget-a", "finding-actions", "gpt_6_luna", "gpt_6_luna"},
            {"budget-a", "mod-knowledge", "gpt_6_luna", "gpt_6_luna"},
            {"budget-b", "chat-and-personality", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"budget-b", "doing-tasks", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"budget-b", "planning-tasks", "deepseek_v4_1_flash", "glm_5_3"},
            {"budget-b", "summaries-and-labels", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-b", "long-term-memory", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-b", "finding-actions", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-b", "mod-knowledge", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-c", "chat-and-personality", "gpt_6_luna", "gpt_6_luna"},
            {"budget-c", "doing-tasks", "gpt_6_luna", "gpt_6_luna"},
            {"budget-c", "planning-tasks", "gpt_6_luna", "glm_5_3"},
            {"budget-c", "summaries-and-labels", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-c", "long-term-memory", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-c", "finding-actions", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"budget-c", "mod-knowledge", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"balance-a", "chat-and-personality", "deepseek_v3_2", "deepseek_v3_2"},
            {"balance-a", "doing-tasks", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"balance-a", "planning-tasks", "deepseek_v3_2", "glm_5_3"},
            {"balance-a", "summaries-and-labels", "gpt_6_luna", "gpt_6_luna"},
            {"balance-a", "long-term-memory", "deepseek_v3_2", "glm_5_3"},
            {"balance-a", "finding-actions", "gpt_6_luna", "gpt_6_luna"},
            {"balance-a", "mod-knowledge", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"balance-b", "chat-and-personality", "deepseek_v3_2", "deepseek_v4_pro"},
            {"balance-b", "doing-tasks", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"balance-b", "planning-tasks", "deepseek_v3_2", "deepseek_v4_pro"},
            {"balance-b", "summaries-and-labels", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"balance-b", "long-term-memory", "deepseek_v4_1_flash", "glm_5_3"},
            {"balance-b", "finding-actions", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"balance-b", "mod-knowledge", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"balance-c", "chat-and-personality", "deepseek_v3_2", "deepseek_v3_2"},
            {"balance-c", "doing-tasks", "gpt_6_luna", "gpt_6_luna"},
            {"balance-c", "planning-tasks", "deepseek_v3_2", "deepseek_v4_pro"},
            {"balance-c", "summaries-and-labels", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"balance-c", "long-term-memory", "deepseek_v3_2", "glm_5_3"},
            {"balance-c", "finding-actions", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"balance-c", "mod-knowledge", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"performance-a", "chat-and-personality", "deepseek_v3_2", "glm_5_3"},
            {"performance-a", "doing-tasks", "deepseek_v4_1_flash", "deepseek_v4_pro"},
            {"performance-a", "planning-tasks", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-a", "summaries-and-labels", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"performance-a", "long-term-memory", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-a", "finding-actions", "deepseek_v4_1_flash", "deepseek_v4_1_flash"},
            {"performance-a", "mod-knowledge", "deepseek_v3_2", "glm_5_3"},
            {"performance-b", "chat-and-personality", "deepseek_v3_2", "claude-sonnet-5-5"},
            {"performance-b", "doing-tasks", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-b", "planning-tasks", "deepseek_v3_2", "gpt_6_1_sol"},
            {"performance-b", "summaries-and-labels", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"performance-b", "long-term-memory", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-b", "finding-actions", "deepseek_v4_1_flash", "mimo_v2_6_pro"},
            {"performance-b", "mod-knowledge", "deepseek_v4_1_flash", "deepseek_v4_pro"},
            {"performance-c", "chat-and-personality", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-c", "doing-tasks", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-c", "planning-tasks", "deepseek_v3_2", "gpt_6_1_sol"},
            {"performance-c", "summaries-and-labels", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"performance-c", "long-term-memory", "deepseek_v3_2", "deepseek_v4_pro"},
            {"performance-c", "finding-actions", "claude-haiku-5-5", "claude-haiku-5-5"},
            {"performance-c", "mod-knowledge", "claude-haiku-5-5", "glm_5_3"},
    };

    static final String[] ZONES = {"America/Los_Angeles", "Asia/Tokyo", "Europe/Berlin"};

    static final UUID PAYER = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void checkEquals(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected <" + expected + "> but was <" + actual + ">)");
        }
    }

    static BuiltinSuggestionData builtin() {
        try {
            return BuiltinSuggestionData.loadFromClasspath();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---------------------------------------------------------------- catalog fixture

    record CatalogModel(String id, String name, double price, boolean patronOnly, List<Provider> providers) {
    }

    record Provider(String id, String name, double price) {
    }

    static List<CatalogModel> catalog() {
        try (InputStream in = RoutingTestSupport.class.getClassLoader()
                .getResourceAsStream("player2/catalog-llm-2026-10-29.json")) {
            check(in != null, "catalog fixture missing from the test resources");
            JsonObject root = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            List<CatalogModel> out = new ArrayList<>();
            for (JsonElement element : root.getAsJsonArray("models")) {
                JsonObject model = element.getAsJsonObject();
                List<Provider> providers = new ArrayList<>();
                JsonArray array = model.getAsJsonArray("providers");
                for (JsonElement p : array) {
                    JsonObject provider = p.getAsJsonObject();
                    providers.add(new Provider(provider.get("id").getAsString(), provider.get("name").getAsString(),
                            provider.get("price").getAsDouble()));
                }
                out.add(new CatalogModel(model.get("id").getAsString(), model.get("name").getAsString(),
                        model.get("price").getAsDouble(), model.get("patron_only").getAsBoolean(), providers));
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---------------------------------------------------------------- files

    static Path tempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            // best effort: temp files only
        }
    }

    static Path write(Path file, String content) {
        return writeBytes(file, content.getBytes(StandardCharsets.UTF_8));
    }

    static Path writeBytes(Path file, byte[] content) {
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, content);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Relative name, size, mtime and content hash of every regular file below {@code dir}. */
    static List<String> fingerprint(Path dir) {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (var stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).sorted().forEach(p -> {
                try {
                    out.add(dir.relativize(p) + "|" + Files.size(p) + "|" + Files.getLastModifiedTime(p).toMillis()
                            + "|" + java.util.Arrays.hashCode(Files.readAllBytes(p)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /** A preset file body; a {@code null} argument leaves that field out. */
    static String presetJson(String name, String basedOn, String featuresJson) {
        StringBuilder out = new StringBuilder("{\"schemaVersion\": 1");
        if (name != null) {
            out.append(", \"name\": ").append(SurgeScheduleFile.jsonString(name));
        }
        if (basedOn != null) {
            out.append(", \"basedOn\": ").append(SurgeScheduleFile.jsonString(basedOn));
        }
        if (featuresJson != null) {
            out.append(", \"features\": ").append(featuresJson);
        }
        return out.append("}").toString();
    }

    // ---------------------------------------------------------------- contexts and zones

    static SuggestionContext ctx(UUID payer, boolean patron, String savedPreset, boolean surge) {
        return new SuggestionContext(payer, payer == null ? SuggestionContext.UNIDENTIFIED_PAYER_LABEL : "tester",
                Player2PayerMode.PROMPTER_PAYS, patron,
                savedPreset == null ? SuggestionContext.SERVER_DEFAULT : savedPreset, surge, false, true);
    }

    static Player2PayerResolution.ApiBillingContext storedTokenBilling(String user, UUID owner) {
        return new Player2PayerResolution.ApiBillingContext(null, user, owner);
    }

    static BudgetThresholds thresholds(int joulesRefreshSeconds) {
        return new BudgetThresholds() {
            @Override
            public int getSoftBudgetCallsPerWindow() {
                return 0;
            }

            @Override
            public int getHardBudgetCallsPerWindow() {
                return 0;
            }

            @Override
            public int getBudgetWindowMinutes() {
                return 60;
            }

            @Override
            public int getSoftJoulesThreshold() {
                return 0;
            }

            @Override
            public int getHardJoulesThreshold() {
                return 0;
            }

            @Override
            public int getJoulesRefreshIntervalSeconds() {
                return joulesRefreshSeconds;
            }
        };
    }

    /** Runs {@code body} once per non-UTC default zone, restoring the original default in a finally block. */
    static void underNonUtcZones(Consumer<String> body) {
        TimeZone original = TimeZone.getDefault();
        try {
            for (String zone : ZONES) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                check(!"UTC".equals(TimeZone.getDefault().getID()), "default zone must not be UTC");
                body.accept(zone);
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }

    static Instant at(String iso) {
        return Instant.parse(iso);
    }
}
