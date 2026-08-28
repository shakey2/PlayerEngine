package com.player2.playerengine.retrieval.learning;

import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.retrieval.RagIndex;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolDocument;
import com.player2.playerengine.retrieval.overlay.OverlayEntry;
import com.player2.playerengine.retrieval.overlay.ToolOverlay;
import com.player2.playerengine.retrieval.overlay.ToolOverlayLoader;
import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;
import com.player2.playerengine.retrieval.locale.UnicodeRetrievalTokenizer;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

public final class AliasLearningService {

    private static final Logger LOGGER = LogManager.getLogger(AliasLearningService.class);
    private static final int MAX_KEYWORDS_PER_EVENT = 5;
    private static final int MAX_EXAMPLES_PER_EVENT = 3;
    private static final int MAX_LEARNED_KEYWORDS_PER_TOOL = 200;
    private static final int MAX_LEARNED_EXAMPLES_PER_TOOL = 100;

    private AliasLearningService() {}

    public static void registerPendingFromSuggestion(
            UUID ownerUuid,
            UUID botUuid,
            String utterance,
            AliasLearnSuggestion suggestion,
            String triggerReason,
            RetrievalTurnSnapshot retrievalSnapshot) {
        if (suggestion == null) {
            return;
        }
        String candidateId = UUID.randomUUID().toString().substring(0, 8);
        AliasLearningCandidate candidate = new AliasLearningCandidate(
                candidateId,
                ownerUuid,
                botUuid,
                utterance,
                suggestion.toolId(),
                suggestion.addKeywords(),
                suggestion.addExamples(),
                suggestion.confidence(),
                triggerReason,
                System.currentTimeMillis(),
                retrievalSnapshot);
        AliasLearningPendingStore.put(candidate);
    }

    public static void onCommandAccepted(
            MinecraftServer server,
            UUID ownerUuid,
            UUID botUuid,
            String acceptedCommandId,
            CommandExecutor commandExecutor) {
        Optional<AliasLearningCandidate> pending =
                AliasLearningPendingStore.findByBotAndTool(botUuid, acceptedCommandId);
        if (pending.isEmpty()) {
            return;
        }
        AliasLearningCandidate candidate = pending.get();
        AliasLearningPendingStore.remove(botUuid, acceptedCommandId, candidate.candidateId());
        if (ownerUuid == null || !ownerUuid.equals(candidate.ownerUuid())) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_OWNER_MISMATCH, null);
            return;
        }
        commitCandidate(server, candidate, acceptedCommandId, commandExecutor);
    }

    public static void onCommandRejected(
            MinecraftServer server,
            UUID ownerUuid,
            UUID botUuid,
            String toolId,
            String errMsg) {
        Optional<AliasLearningCandidate> pending = AliasLearningPendingStore.findByBotAndTool(botUuid, toolId);
        pending.ifPresent(c -> {
            AliasLearningPendingStore.remove(botUuid, toolId, c.candidateId());
            AliasLearningAudit.append(server, ownerUuid, botUuid, c.ownerUtterance(), toolId,
                    c.addKeywords(), c.addExamples(), c.confidence(), c.triggerReason(),
                    AliasLearningOutcome.SKIPPED_EXECUTION_ERROR, errMsg);
        });
    }

    private static synchronized void commitCandidate(
            MinecraftServer server,
            AliasLearningCandidate candidate,
            String acceptedCommandId,
            CommandExecutor commandExecutor) {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        if (!cfg.isEnableAliasLearning()) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_DISABLED, null);
            return;
        }
        if (!candidate.toolId().equals(acceptedCommandId)) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_COMMAND_MISMATCH, acceptedCommandId);
            return;
        }
        if (commandExecutor == null || commandExecutor.get(candidate.toolId()) == null) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_INVALID_TOOL, null);
            return;
        }
        RetrievalTurnSnapshot snapshot = candidate.retrievalSnapshot();
        if (!permitsLocalizedLearning(candidate.ownerUuid(), snapshot)) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.LEARNING_SUPPRESSED_FALLBACK, null);
            return;
        }

        Path ownerDirectory = Player2NpcPersistencePaths.ownerDirectory(server, candidate.ownerUuid());
        LearnedAliasStoreV2.ReadResult loaded = LearnedAliasStoreV2.load(ownerDirectory, candidate.ownerUuid());
        if (!loaded.available() || loaded.data().learnedRevision() != snapshot.learnedRevision()) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_STALE_REVISION, null);
            return;
        }

        LearnedAliasStoreV2.Data current = loaded.data();
        Set<String> existing = collectExistingKeywords(
                server, candidate.ownerUuid(), snapshot.activeRetrievalLocale(), candidate.toolId(), current);
        List<String> newKeywords = filterNew(candidate.addKeywords(), existing, MAX_KEYWORDS_PER_EVENT);
        List<String> newExamples = filterNewExamples(candidate.addExamples(), existing);

        if (newKeywords.isEmpty() && newExamples.isEmpty()) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_DUPLICATE, null);
            return;
        }

        LearnedAliasStoreV2.Partition previous = current.partitions().stream()
                .filter(partition -> partition.locale().equals(snapshot.activeRetrievalLocale())
                        && partition.toolId().equals(candidate.toolId()))
                .findFirst().orElse(new LearnedAliasStoreV2.Partition(
                        snapshot.activeRetrievalLocale(), candidate.toolId(), List.of(), List.of()));
        boolean createsPartition = current.partitions().stream().noneMatch(partition ->
                partition.locale().equals(snapshot.activeRetrievalLocale())
                        && partition.toolId().equals(candidate.toolId()));
        if (createsPartition && current.partitions().size() >= LearnedAliasStoreV2.MAX_PARTITIONS) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_CAP_REACHED, null);
            return;
        }
        int kwCap = MAX_LEARNED_KEYWORDS_PER_TOOL - previous.keywords().size();
        int exCap = MAX_LEARNED_EXAMPLES_PER_TOOL - previous.examples().size();
        if (kwCap <= 0 && exCap <= 0) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.SKIPPED_CAP_REACHED, null);
            return;
        }

        List<String> committedKeywords = newKeywords.subList(0, Math.min(newKeywords.size(), Math.max(0, kwCap)));
        List<String> committedExamples = newExamples.subList(0, Math.min(newExamples.size(), Math.max(0, exCap)));
        ArrayList<LearnedAliasStoreV2.Partition> partitions = new ArrayList<>();
        current.partitions().stream()
                .filter(partition -> !(partition.locale().equals(snapshot.activeRetrievalLocale())
                        && partition.toolId().equals(candidate.toolId())))
                .forEach(partitions::add);
        ArrayList<String> keywords = new ArrayList<>(previous.keywords());
        keywords.addAll(committedKeywords);
        ArrayList<String> examples = new ArrayList<>(previous.examples());
        examples.addAll(committedExamples);
        partitions.add(new LearnedAliasStoreV2.Partition(
                snapshot.activeRetrievalLocale(), candidate.toolId(), keywords, examples));
        LearnedAliasStoreV2.Data updated = new LearnedAliasStoreV2.Data(
                candidate.ownerUuid(), Math.addExact(current.learnedRevision(), 1L), partitions);
        try {
            LearnedAliasStoreV2.writeAtomic(ownerDirectory, updated);
        } catch (IOException writeFailure) {
            AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                    candidate.ownerUtterance(), candidate.toolId(), candidate.addKeywords(),
                    candidate.addExamples(), candidate.confidence(), candidate.triggerReason(),
                    AliasLearningOutcome.FAILED_WRITE, null);
            return;
        }

        RagIndex.invalidateOwner(candidate.ownerUuid());
        AliasLearningAudit.append(server, candidate.ownerUuid(), candidate.botUuid(),
                candidate.ownerUtterance(), candidate.toolId(), committedKeywords, committedExamples,
                Math.min(candidate.confidence(), 0.7), candidate.triggerReason(),
                AliasLearningOutcome.COMMITTED, null);
        LOGGER.info("[B5] committed learned aliases for tool={} owner={}", candidate.toolId(), candidate.ownerUuid());
    }

    /** Pure pre-I/O fence shared by production commits and fallback-isolation self-tests. */
    static boolean permitsLocalizedLearning(UUID ownerUuid, RetrievalTurnSnapshot snapshot) {
        return ownerUuid != null && snapshot != null
                && ownerUuid.equals(snapshot.ownerUuid())
                && snapshot.learningAllowed()
                && !snapshot.killSwitchState()
                && !snapshot.isEnglishFallback()
                && snapshot.activeRetrievalLocale().equals(snapshot.resolvedPreferenceLocale())
                && SupportedCommandLocales.isSupported(snapshot.activeRetrievalLocale());
    }

    private static Set<String> collectExistingKeywords(MinecraftServer server, UUID ownerUuid,
                                                       String locale, String toolId,
                                                       LearnedAliasStoreV2.Data learned) {
        Set<String> existing = new HashSet<>();
        ToolDocument seed = SeedToolMetadata.byId(toolId);
        if (seed != null) {
            seed.keywords().forEach(k -> existing.add(k.toLowerCase(Locale.ROOT)));
        }
        ToolOverlayLoader.loadGlobal().ifPresent(o -> addOverlayKeywords(existing, o, toolId));
        ToolOverlayLoader.loadPerOwner(server, ownerUuid).ifPresent(o -> addOverlayKeywords(existing, o, toolId));
        if (learned != null) learned.partitions().stream()
                .filter(partition -> partition.locale().equals(locale) && partition.toolId().equals(toolId))
                .forEach(partition -> {
                    partition.keywords().forEach(value -> existing.add(value.toLowerCase(Locale.ROOT)));
                    partition.examples().forEach(value -> existing.add(value.toLowerCase(Locale.ROOT)));
                });
        return existing;
    }

    private static void addOverlayKeywords(Set<String> existing, ToolOverlay overlay, String toolId) {
        OverlayEntry e = overlay.safeTools().get(toolId);
        if (e != null) {
            e.safeKeywords().forEach(k -> existing.add(k.toLowerCase(Locale.ROOT)));
        }
    }

    private static List<String> filterNew(List<String> tokens, Set<String> existing, int max) {
        List<String> out = new ArrayList<>();
        for (String t : tokens) {
            if (!safeLearnedPhrase(t)) continue;
            String lower = t.trim().toLowerCase(Locale.ROOT);
            if (!existing.add(lower)) continue;
            out.add(lower);
            if (out.size() >= max) break;
        }
        return out;
    }

    private static List<String> filterNewExamples(List<String> examples, Set<String> existing) {
        List<String> out = new ArrayList<>();
        for (String ex : examples) {
            if (!safeLearnedPhrase(ex)) continue;
            String trimmed = ex.trim();
            if (!existing.add(trimmed.toLowerCase(Locale.ROOT))) continue;
            out.add(trimmed);
            if (out.size() >= MAX_EXAMPLES_PER_EVENT) break;
        }
        return out;
    }

    private static boolean safeLearnedPhrase(String value) {
        if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > 160) return false;
        try {
            UnicodeRetrievalTokenizer.requireSafeUnicode(value);
            return true;
        } catch (RuntimeException unsafe) {
            return false;
        }
    }

    public static synchronized int resetLearned(MinecraftServer server, UUID ownerUuid, String toolIdOrNull) {
        Path ownersRoot = Player2NpcPersistencePaths.ownersRoot(
                server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT));
        if (!Files.isDirectory(ownersRoot)) {
            return 0;
        }
        int count = 0;
        try (Stream<Path> dirs = Files.list(ownersRoot)) {
            for (Path ownerDir : dirs.filter(Files::isDirectory).toList()) {
                UUID uuid;
                try {
                    uuid = UUID.fromString(ownerDir.getFileName().toString());
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (ownerUuid != null && !ownerUuid.equals(uuid)) {
                    continue;
                }
                count += resetOwnerLearned(server, uuid, toolIdOrNull);
            }
        } catch (IOException e) {
            LOGGER.warn("[B5] reset scan failed: {}", e.getMessage());
        }
        if (ownerUuid != null) {
            RagIndex.invalidateOwner(ownerUuid);
        } else {
            RagIndex.invalidateOwnerCache();
        }
        return count;
    }

    private static int resetOwnerLearned(MinecraftServer server, UUID ownerUuid, String toolIdOrNull) {
        Path ownerDirectory = Player2NpcPersistencePaths.ownerDirectory(server, ownerUuid);
        LearnedAliasStoreV2.ReadResult loaded = LearnedAliasStoreV2.load(ownerDirectory, ownerUuid);
        if (!loaded.available()) return 0;
        String normalizedTool = toolIdOrNull == null || toolIdOrNull.isBlank()
                ? null : toolIdOrNull.toLowerCase(Locale.ROOT);
        int removed = LearnedAliasStoreV2.reset(loaded.data(), normalizedTool);
        if (removed == 0) return 0;
        LearnedAliasStoreV2.Data reset = LearnedAliasStoreV2.resetData(loaded.data(), normalizedTool);
        LearnedAliasStoreV2.Data revised = new LearnedAliasStoreV2.Data(
                ownerUuid, Math.addExact(loaded.data().learnedRevision(), 1L), reset.partitions());
        try {
            LearnedAliasStoreV2.writeAtomic(ownerDirectory, revised);
            RagIndex.invalidateOwner(ownerUuid);
            return removed;
        } catch (IOException failure) {
            return 0;
        }
    }

    public static List<String> auditTail(MinecraftServer server, int limit) {
        Path file = Player2NpcPersistencePaths.learnAuditFile(server);
        if (!Files.exists(file)) {
            return List.of("No audit log at " + file);
        }
        List<String> lines = new ArrayList<>();
        int skipped = 0;
        try {
            List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
            int start = Math.max(0, all.size() - limit);
            for (int i = start; i < all.size(); i++) {
                String line = all.get(i).trim();
                if (line.isEmpty()) continue;
                try {
                    lines.add(formatAuditLine(line));
                } catch (Exception e) {
                    skipped++;
                }
            }
        } catch (IOException e) {
            return List.of("Failed to read audit: " + e.getMessage());
        }
        if (skipped > 0) {
            lines.add("(skipped " + skipped + " unreadable lines)");
        }
        return lines;
    }

    private static String formatAuditLine(String json) {
        com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        return String.format("[%s] %s owner=%s tool=%s kw=%s",
                o.has("outcome") ? o.get("outcome").getAsString() : "?",
                o.has("triggerReason") ? o.get("triggerReason").getAsString() : "",
                shortUuid(o, "ownerUuid"),
                o.has("toolId") ? o.get("toolId").getAsString() : "",
                o.has("keywords") ? o.get("keywords").toString() : "[]");
    }

    private static String shortUuid(com.google.gson.JsonObject o, String field) {
        if (!o.has(field)) return "";
        String u = o.get(field).getAsString();
        return u.length() > 8 ? u.substring(0, 8) + "…" : u;
    }
}
