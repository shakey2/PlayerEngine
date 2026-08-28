package com.player2.playerengine.retrieval.learning;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;
import com.player2.playerengine.retrieval.locale.UnicodeRetrievalTokenizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Strict locale-keyed learned storage; the legacy unscoped file is never read as data. */
public final class LearnedAliasStoreV2 {
    public static final int SCHEMA_VERSION = 2;
    public static final String FILE_NAME = "tool_learned_overrides_v2.json";
    public static final String LEGACY_FILE_NAME = "tool_learned_overrides.json";
    public static final String QUARANTINE_FILE_NAME = "tool_learned_overrides_v1_unscoped.quarantine.json";
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    public static final int MAX_PARTITIONS = 256;
    public static final int MAX_KEYWORDS_PER_PARTITION = 200;
    public static final int MAX_EXAMPLES_PER_PARTITION = 100;
    /** Preserves the existing per-tool caps: 200 keywords plus 100 examples. */
    public static final int MAX_TERMS_PER_PARTITION = 300;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private LearnedAliasStoreV2() {}

    /** Loads only v2.  If legacy data exists, moves it to the explicit quarantine filename first. */
    public static ReadResult load(Path ownerDirectory, UUID ownerUuid) {
        if (ownerDirectory == null || ownerUuid == null) return ReadResult.failure("PERSISTED_LOCALE_INVALID");
        Path v2 = ownerDirectory.resolve(FILE_NAME);
        Path legacy = ownerDirectory.resolve(LEGACY_FILE_NAME);
        if (Files.exists(legacy)) {
            quarantine(legacy, ownerDirectory.resolve(QUARANTINE_FILE_NAME));
            if (!Files.exists(v2)) {
                return ReadResult.failure(RetrievalFailureReason.LEARNED_LEGACY_QUARANTINED.code());
            }
        }
        if (!Files.isRegularFile(v2)) return ReadResult.empty(ownerUuid);
        try {
            if (Files.size(v2) > MAX_BYTES) return ReadResult.failure("PERSISTED_LOCALE_INVALID");
            return ReadResult.success(parse(Files.readString(v2, StandardCharsets.UTF_8), ownerUuid));
        } catch (IOException | RuntimeException invalid) {
            return ReadResult.failure("PERSISTED_LOCALE_INVALID");
        }
    }

    public static void writeAtomic(Path ownerDirectory, Data data) throws IOException {
        if (ownerDirectory == null || data == null) throw new IllegalArgumentException("v2 data required");
        Files.createDirectories(ownerDirectory);
        String json = encode(data);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IOException("learned data exceeds cap");
        Path target = ownerDirectory.resolve(FILE_NAME);
        Path temp = ownerDirectory.resolve(FILE_NAME + ".tmp");
        Files.writeString(temp, json, StandardCharsets.UTF_8);
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static int reset(Data data, String toolIdOrNull) {
        if (data == null) return 0;
        if (toolIdOrNull == null || toolIdOrNull.isBlank()) return data.partitions().size();
        int removed = 0;
        for (Partition partition : data.partitions()) if (partition.toolId().equals(toolIdOrNull)) removed++;
        return removed;
    }

    public static Data resetData(Data data, String toolIdOrNull) {
        if (data == null || toolIdOrNull == null || toolIdOrNull.isBlank()) {
            return data == null ? null : new Data(data.ownerUuid(), data.learnedRevision(), List.of());
        }
        return new Data(data.ownerUuid(), data.learnedRevision(), data.partitions().stream()
                .filter(partition -> !partition.toolId().equals(toolIdOrNull)).toList());
    }

    private static Data parse(String json, UUID ownerUuid) {
        JsonElement rootElement = JsonParser.parseString(json);
        if (!rootElement.isJsonObject()) throw new IllegalArgumentException("v2 root invalid");
        JsonObject root = rootElement.getAsJsonObject();
        exact(root, "schemaVersion", "ownerUuid", "learnedRevision", "partitions");
        if (root.get("schemaVersion").getAsInt() != SCHEMA_VERSION
                || !ownerUuid.toString().equals(root.get("ownerUuid").getAsString())) throw new IllegalArgumentException("v2 identity invalid");
        long revision = root.get("learnedRevision").getAsLong();
        if (revision < 0) throw new IllegalArgumentException("v2 revision invalid");
        JsonArray rows = root.getAsJsonArray("partitions");
        if (rows.size() > MAX_PARTITIONS) throw new IllegalArgumentException("v2 partition cap");
        ArrayList<Partition> partitions = new ArrayList<>();
        java.util.HashSet<String> identities = new java.util.HashSet<>();
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("v2 partition invalid");
            JsonObject row = element.getAsJsonObject();
            exact(row, "locale", "toolId", "keywords", "examples");
            String locale = SupportedCommandLocales.requireLocale(row.get("locale").getAsString());
            String toolId = row.get("toolId").getAsString();
            if (!CanonicalCommandContracts.isRetrievable(toolId)) throw new IllegalArgumentException("unknown learned tool");
            List<String> keywords = strings(row.getAsJsonArray("keywords"));
            List<String> examples = strings(row.getAsJsonArray("examples"));
            if (keywords.size() > MAX_KEYWORDS_PER_PARTITION
                    || examples.size() > MAX_EXAMPLES_PER_PARTITION
                    || keywords.size() + examples.size() > MAX_TERMS_PER_PARTITION) {
                throw new IllegalArgumentException("v2 term cap");
            }
            if (!identities.add(locale + "\n" + toolId)) {
                throw new IllegalArgumentException("v2 duplicate partition");
            }
            partitions.add(new Partition(locale, toolId, keywords, examples));
        }
        return new Data(ownerUuid, revision, partitions);
    }

    private static List<String> strings(JsonArray values) {
        if (values == null || values.size() > MAX_TERMS_PER_PARTITION) throw new IllegalArgumentException("v2 strings invalid");
        ArrayList<String> result = new ArrayList<>();
        for (JsonElement element : values) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("v2 string invalid");
            String value = element.getAsString();
            UnicodeRetrievalTokenizer.requireSafeUnicode(value);
            if (value.isBlank() || value.codePointCount(0, value.length()) > 160) throw new IllegalArgumentException("v2 string invalid");
            result.add(value);
        }
        return List.copyOf(new java.util.LinkedHashSet<>(result));
    }

    private static String encode(Data data) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("ownerUuid", data.ownerUuid().toString());
        root.addProperty("learnedRevision", data.learnedRevision());
        JsonArray rows = new JsonArray();
        data.partitions().stream().sorted(Comparator.comparing(Partition::locale).thenComparing(Partition::toolId)).forEach(partition -> {
            JsonObject row = new JsonObject();
            row.addProperty("locale", partition.locale());
            row.addProperty("toolId", partition.toolId());
            JsonArray keywords = new JsonArray(); partition.keywords().forEach(keywords::add); row.add("keywords", keywords);
            JsonArray examples = new JsonArray(); partition.examples().forEach(examples::add); row.add("examples", examples);
            rows.add(row);
        });
        root.add("partitions", rows);
        return GSON.toJson(root);
    }

    private static void exact(JsonObject object, String... names) {
        java.util.Set<String> expected = java.util.Set.of(names);
        if (!object.keySet().equals(expected)) throw new IllegalArgumentException("v2 unknown field");
    }

    private static void quarantine(Path source, Path target) {
        try {
            Files.createDirectories(target.getParent());
            if (!Files.exists(target)) {
                try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException unsupported) { Files.move(source, target); }
            }
        } catch (IOException ignored) {
            // A failed quarantine leaves the legacy file untouched and therefore still unloaded.
        }
    }

    public record Partition(String locale, String toolId, List<String> keywords, List<String> examples) {
        public Partition {
            locale = SupportedCommandLocales.requireLocale(locale);
            if (!CanonicalCommandContracts.isRetrievable(toolId)) {
                throw new IllegalArgumentException("invalid v2 partition identity");
            }
            keywords = List.copyOf(keywords == null ? List.of() : keywords);
            examples = List.copyOf(examples == null ? List.of() : examples);
        }

        public LearnedAliasIndex.Entry toIndexEntry(UUID ownerUuid) {
            ArrayList<String> phrases = new ArrayList<>(keywords); phrases.addAll(examples);
            return new LearnedAliasIndex.Entry(ownerUuid, locale, toolId, phrases);
        }
    }

    public record Data(UUID ownerUuid, long learnedRevision, List<Partition> partitions) {
        public Data {
            if (ownerUuid == null || learnedRevision < 0 || partitions == null) throw new IllegalArgumentException("invalid v2 data");
            if (partitions.size() > MAX_PARTITIONS) throw new IllegalArgumentException("v2 partition cap");
            java.util.HashSet<String> identities = new java.util.HashSet<>();
            for (Partition partition : partitions) {
                if (partition == null
                        || partition.keywords().size() > MAX_KEYWORDS_PER_PARTITION
                        || partition.examples().size() > MAX_EXAMPLES_PER_PARTITION
                        || partition.keywords().size() + partition.examples().size() > MAX_TERMS_PER_PARTITION
                        || !identities.add(partition.locale() + "\n" + partition.toolId())) {
                    throw new IllegalArgumentException("invalid v2 partition set");
                }
            }
            partitions = List.copyOf(partitions);
        }

        public LearnedAliasIndex toIndex(String locale) {
            String normalized = SupportedCommandLocales.requireLocale(locale);
            List<LearnedAliasIndex.Entry> entries = partitions.stream().filter(partition -> partition.locale().equals(normalized))
                    .map(partition -> partition.toIndexEntry(ownerUuid)).toList();
            return LearnedAliasIndex.create(ownerUuid, normalized, learnedRevision, entries);
        }
    }

    public record ReadResult(Data data, String reason) {
        public static ReadResult empty(UUID ownerUuid) { return new ReadResult(new Data(ownerUuid, 0, List.of()), "AVAILABLE"); }
        public static ReadResult success(Data data) { return new ReadResult(data, "AVAILABLE"); }
        public static ReadResult failure(String reason) { return new ReadResult(null, reason); }
        public boolean available() { return data != null && "AVAILABLE".equals(reason); }
    }
}
