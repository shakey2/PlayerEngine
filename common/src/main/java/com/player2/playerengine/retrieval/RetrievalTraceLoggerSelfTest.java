package com.player2.playerengine.retrieval;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** File-sink checks invoked by the existing RAG prompt regression suite. */
public final class RetrievalTraceLoggerSelfTest {
    private RetrievalTraceLoggerSelfTest() {}

    public static void runAll() {
        Path directory = null;
        String previousEnabled = System.getProperty("playerengine.selftest.paths");
        String previousRoot = System.getProperty("playerengine.selftest.root");
        try {
            directory = Files.createTempDirectory("playerengine-retrieval-trace-");
            Path file = directory.resolve("retrieval.jsonl");
            String exactQuery = "maria et mina couper du bois svp \"\\\n\t😀" + "q".repeat(25_000);
            RetrievalResult result = new RetrievalResult(List.of(new RetrievalHit("get", 0.2, 1, 2)),
                    new RetrievalConfidence(0.2, 0.1, 0.5, 1, false, false, "strong"));
            JsonObject row = RetrievalTraceLogger.row(new UUID(0, 1), new UUID(0, 2), 7,
                    exactQuery, 12, null, "first_pass", result, "REDUCED_SUBSET", Set.of("get", "stop"));
            require(RetrievalTraceLogger.append(file, row, RetrievalTraceLogger.MAX_FILE_BYTES), "append failed");
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            require(lines.size() == 1, "escaped query broke JSONL framing");
            JsonObject parsed = JsonParser.parseString(lines.get(0)).getAsJsonObject();
            Instant.parse(parsed.get("timestamp").getAsString());
            require(parsed.get("timestamp").getAsString().endsWith("Z"), "timestamp must use UTC");
            require(exactQuery.equals(parsed.get("query").getAsString())
                            && !parsed.get("queryTruncated").getAsBoolean()
                            && parsed.get("turn").getAsLong() == 7
                            && parsed.getAsJsonArray("hits").get(0).getAsJsonObject().get("toolId").getAsString().equals("get")
                            && parsed.getAsJsonArray("exposedIds").size() == 2
                            && parsed.get("confidenceReason").getAsString().equals("strong"),
                    "query/correlation/results were lost");
            JsonObject clipped = RetrievalTraceLogger.row(null, null, 8, "q".repeat(40_000), 12,
                    null, "oversized_query", null, "FULL_LIST", Set.of());
            require(clipped.get("queryTruncated").getAsBoolean()
                            && clipped.get("queryOriginalChars").getAsInt() == 40_000
                            && clipped.get("query").getAsString().length() == RetrievalTraceLogger.MAX_QUERY_CHARS,
                    "oversized diagnostic query was not explicitly bounded");
            int oneRecordLimit = (row.toString() + "\n").getBytes(StandardCharsets.UTF_8).length + 16;
            for (int i = 0; i < 6; i++) {
                require(RetrievalTraceLogger.append(file, row, oneRecordLimit), "rotation append failed");
            }
            try (var files = Files.list(directory)) {
                require(files.count() == 4, "rotation must retain current plus three backups");
            }
            for (int i = 0; i <= 3; i++) {
                Path rotated = i == 0 ? file : file.resolveSibling("retrieval.jsonl." + i);
                require(Files.size(rotated) <= oneRecordLimit, "rotation exceeded the size limit");
                JsonParser.parseString(Files.readString(rotated).trim());
            }
            Path blocked = directory.resolve("blocked");
            Files.writeString(blocked, "not a directory");
            require(!RetrievalTraceLogger.append(blocked.resolve("trace.jsonl"), row,
                    RetrievalTraceLogger.MAX_FILE_BYTES), "I/O failure was not isolated");
            System.setProperty("playerengine.selftest.paths", "true");
            System.setProperty("playerengine.selftest.root", blocked.toString());
            // Even public recording/path failure must not escape into command execution.
            RetrievalTraceLogger.record(null, null, 9, exactQuery, 12, null,
                    "disk_unavailable", result, "FULL_LIST", Set.of("get"));
            ToolRetrievalService broken = new ToolRetrievalService() {
                @Override public List<RetrievalHit> retrieve(String query, int topK) { throw new IllegalStateException(); }
                @Override public List<RetrievalHit> retrieve(String query, int topK, Set<String> filter) { throw new IllegalStateException(); }
                @Override public RetrievalResult retrieveWithConfidence(String query, int topK, Set<String> filter,
                        RetrievalConfidenceThresholds thresholds) { throw new IllegalStateException("private diagnostic sentinel"); }
                @Override public ToolMetadataRegistry getRegistry() { return null; }
            };
            RetrievalResult failed = RetrievalTraceLogger.trace(broken, null, null, 9)
                    .retrieveWithConfidence(exactQuery, 12, null, RetrievalConfidenceThresholds.defaults());
            require(failed.hits().isEmpty() && failed.confidence().weak()
                            && failed.confidence().reason().equals("retrieval_failed"),
                    "failure leaked diagnostics or prevented full fallback");
        } catch (IOException failure) {
            throw new AssertionError("Retrieval trace self-test I/O failed", failure);
        } finally {
            restore("playerengine.selftest.paths", previousEnabled);
            restore("playerengine.selftest.root", previousRoot);
            if (directory != null) {
                try (var paths = Files.walk(directory)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                } catch (IOException failure) {
                    throw new AssertionError("Retrieval trace self-test cleanup failed", failure);
                }
            }
        }
    }

    private static void restore(String property, String previous) {
        if (previous == null) System.clearProperty(property);
        else System.setProperty(property, previous);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
