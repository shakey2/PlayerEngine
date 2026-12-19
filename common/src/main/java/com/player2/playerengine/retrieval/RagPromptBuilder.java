package com.player2.playerengine.retrieval;

import com.player2.playerengine.commands.base.Command;
import com.google.gson.JsonObject;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.Prompts;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Formats RAG retrieval hits into the {@code {{validCommands}}} block for NPC system prompts (B3).
 * Pure functions only — no IO, no Player2 API calls.
 */
public final class RagPromptBuilder {

    private static final Logger LOGGER = LogManager.getLogger(RagPromptBuilder.class);

    /** State-policy, compatibility, and control-flow commands exposed even when retrieval misses them. */
    public static final Set<String> ALWAYS_INCLUDE_IDS = Collections.unmodifiableSet(
            new LinkedHashSet<>(List.of("set_default_state", "idle", "stop", "bodylang")));

    /**
     * Companion commands exposed right after a retrieved command whose partner retrieval rarely ranks:
     * {@code get} only fills the NPC's own inventory, so a "get it for me" request needs {@code give} in the
     * same turn's list (and in the cached list its completion feedback reuses); a "bring me X" request that
     * ranks {@code give} keeps {@code get} available for the gather-then-hand-over path.
     */
    public static final Map<String, String> FOLLOW_UP_COMPANION_IDS = Map.of("get", "give", "give", "get");

    public static final int MAX_INJECTED_COMMANDS = 25;
    /**
     * Bounds the complete per-turn validCommands block, including controls, syntax and recovery. A decision subset
     * may grow up to the same turn's full list instead (see {@code decisionCeiling}).
     */
    public static final int MAX_VALID_COMMANDS_CHARS = 12_000;
    /** Additional request capacity belongs ONLY to the code-owned, JSON-escaped catalogue. */
    public static final int MAX_FULL_CATALOG_JSON_CHARS = 128 * 1024;
    private static final String RECOVERY_NOTICE =
            "Use only the listed commands. This shortlist does not guarantee a suitable action. "
            + "If none fits, ask for clarification; do not invent a command or claim completion.\n";
    private static final String BUDGET_NOTICE =
            "Some candidates or optional details were omitted to fit the command prompt budget.\n";
    private static final String CORE_ONLY_NOTICE =
            "No task command is exposed for this turn; the list contains core controls only.\n";
    /** Command-decision subset footer: every registered command stays usable, in detail or by name. */
    private static final String DECISION_NOTICE =
            "Use only the listed commands, in detail or by name. The ranking is advice; you choose. "
            + "If none fits, ask for clarification; do not invent a command or claim completion.\n";
    private static final String DECISION_NAME_INDEX_PREFIX = "Other commands (name only, ask if needed): ";
    private static final String DECISION_HINT_PREFIX = "Decision hint: ";
    /** Bounded, closed-template model hint (raw English); anything longer is replaced, never cut. */
    public static final int MAX_DECISION_HINT_CHARS = 200;
    private static final String DECISION_HINT_FALLBACK = "You choose; any listed command may be used.";

    /** The rendered command set is the authority used by active state, retry checks and caching. */
    public record RenderedPrompt(String block, List<RetrievalHit> hits, Set<String> toolIds,
                                 boolean budgetLimited) {
        public RenderedPrompt {
            hits = List.copyOf(hits);
            toolIds = Set.copyOf(toolIds);
        }
    }

    private static final Set<String> WARNED_MISSING_COMMANDS = new LinkedHashSet<>();
    private static final AtomicBoolean WARNED_DECISION_BUDGET = new AtomicBoolean();

    private RagPromptBuilder() {}

    /**
     * Allowance for text produced solely from the live executor. Retrieved metadata, user text and
     * status JSON cannot construct one. This object is never serialized or persisted.
     */
    public static final class FullCommandCatalog {
        private final String block;
        private final Set<String> toolIds;

        private FullCommandCatalog(String block, Set<String> toolIds) {
            this.block = block;
            this.toolIds = Set.copyOf(toolIds);
        }

        public String block() { return block; }
        public Set<String> toolIds() { return toolIds; }
    }

    /** No shortlist/count cap. Reject an oversized catalogue whole, never mid-syntax. */
    public static FullCommandCatalog renderFullCommandCatalog(CommandExecutor executor) {
        if (executor == null) return null;
        StringBuilder out = new StringBuilder();
        Set<String> ids = new LinkedHashSet<>();
        executor.allCommands().stream().sorted(Comparator.comparing(Command::getName)).forEach(command -> {
            appendLegacyLine(out, command);
            out.append("  syntax: ").append(command.getHelpRepresentation()).append('\n');
            appendPromptDetails(out, command);
            ids.add(command.getName());
        });
        if (ids.isEmpty()) return null;
        if (Player2ServerConfigHolder.get().isEnableDeepCheckRephrase()) {
            RagDeepSearchCommands.appendPromptFooter(out);
        }
        out.append("This is the full registered command list. Use only these commands. If none fits, "
                + "ask for clarification; do not invent a command or claim completion.\n");
        JsonObject field = new JsonObject();
        field.addProperty("validCommands", out.toString());
        if (field.toString().length() > MAX_FULL_CATALOG_JSON_CHARS) return null;
        return new FullCommandCatalog(out.toString(), ids);
    }

    /**
     * Builds the valid-commands text block: always-include ids first, then retrieval hits (deduped).
     *
     * @param registry           merged tool metadata for this owner/global retriever
     * @param hits               ranked retrieval hits (may be empty)
     * @param executor           live command registry for name/description
     * @param alwaysIncludeIds   ids to prepend (typically {@link #ALWAYS_INCLUDE_IDS})
     */
    public static String buildValidCommandsBlock(
            ToolMetadataRegistry registry,
            List<RetrievalHit> hits,
            CommandExecutor executor,
            Set<String> alwaysIncludeIds) {
        return renderValidCommands(registry, hits, executor, alwaysIncludeIds).block();
    }

    public static RenderedPrompt renderValidCommands(
            ToolMetadataRegistry registry,
            List<RetrievalHit> hits,
            CommandExecutor executor,
            Set<String> alwaysIncludeIds) {
        return render(registry, hits, executor, alwaysIncludeIds, null);
    }

    /**
     * Command-decision subset: the always-include ids and the ranked commands (with their follow-up partners) in
     * full, exactly as {@link #renderValidCommands} renders them, then a one-line name index of every other
     * registered command from the live executor and one bounded hint. Name-index ids are not part of
     * {@link RenderedPrompt#toolIds()}. The whole block stays within the larger of {@link #MAX_VALID_COMMANDS_CHARS}
     * and the full list the same turn would send.
     *
     * @param rankedHits ranked command ids as hits, in rank order (advisory; never executed from here)
     * @param hint       closed-template, raw-English model hint of at most {@link #MAX_DECISION_HINT_CHARS}
     */
    public static RenderedPrompt renderDecisionCommands(
            ToolMetadataRegistry registry,
            List<RetrievalHit> rankedHits,
            CommandExecutor executor,
            Set<String> alwaysIncludeIds,
            String hint) {
        String bounded = hint == null || hint.isBlank() || hint.length() > MAX_DECISION_HINT_CHARS
                ? DECISION_HINT_FALLBACK : hint;
        return render(registry, rankedHits, executor, alwaysIncludeIds, bounded);
    }

    private static RenderedPrompt render(
            ToolMetadataRegistry registry,
            List<RetrievalHit> hits,
            CommandExecutor executor,
            Set<String> alwaysIncludeIds,
            String decisionHint) {

        LinkedHashSet<String> orderedIds = new LinkedHashSet<>();
        if (alwaysIncludeIds != null) {
            for (String id : alwaysIncludeIds) {
                if (id != null && !id.isBlank()) {
                    orderedIds.add(id.trim());
                }
            }
        }
        if (hits != null) {
            for (RetrievalHit hit : hits) {
                if (hit != null && hit.toolId() != null && !hit.toolId().isBlank()) {
                    orderedIds.add(hit.toolId());
                    String companion = FOLLOW_UP_COMPANION_IDS.get(hit.toolId());
                    if (companion != null) {
                        orderedIds.add(companion);
                    }
                }
            }
        }

        StringBuilder footer = new StringBuilder();
        boolean includeDeepSearch = Player2ServerConfigHolder.get().isEnableDeepCheckRephrase();
        if (includeDeepSearch) {
            RagDeepSearchCommands.appendPromptFooter(footer);
        }
        int worldCommandLimit = MAX_INJECTED_COMMANDS - (includeDeepSearch ? 1 : 0);
        boolean decision = decisionHint != null;
        footer.append(decision ? DECISION_NOTICE : RECOVERY_NOTICE);
        int ceiling = decision ? decisionCeiling(executor) : MAX_VALID_COMMANDS_CHARS;
        int remaining = ceiling - footer.length()
                - BUDGET_NOTICE.length() - CORE_ONLY_NOTICE.length();
        String hintLine = "";
        if (decision) {
            // Reserve the index for every live command (an upper bound: a ranked command dropped for budget joins it).
            hintLine = DECISION_HINT_PREFIX + decisionHint + '\n';
            remaining -= hintLine.length() + nameIndexLine(liveIds(executor, Set.of())).length();
        }
        Map<String, String> essentialBlocks = new LinkedHashMap<>();
        boolean limited = false;
        for (String id : orderedIds) {
            Command command = executor == null ? null : executor.get(id);
            if (command == null) {
                warnMissingCommandOnce(id);
                continue;
            }
            StringBuilder essential = new StringBuilder();
            appendLegacyLine(essential, command);
            essential.append("  syntax: ").append(command.getHelpRepresentation()).append('\n');
            appendPromptDetails(essential, command);
            if (essentialBlocks.size() >= worldCommandLimit || essential.length() > remaining) {
                limited = true;
                continue;
            }
            essentialBlocks.put(id, essential.toString());
            remaining -= essential.length();
        }

        // Reserve every selected command's executable syntax before spending space on retrieval
        // metadata. An oversized optional block is dropped whole, never cut through syntax/text.
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : essentialBlocks.entrySet()) {
            out.append(entry.getValue());
            ToolDocument doc = registry == null ? null : registry.getDocument(entry.getKey());
            String optional = metadataBlock(doc);
            if (optional.length() <= remaining) {
                out.append(optional);
                remaining -= optional.length();
            } else {
                limited = true;
            }
        }
        List<RetrievalHit> renderedHits = hits == null ? List.of() : hits.stream()
                .filter(hit -> hit != null && essentialBlocks.containsKey(hit.toolId())).distinct().toList();
        if (decision) {
            out.append(nameIndexLine(liveIds(executor, essentialBlocks.keySet())));
            out.append(hintLine);
        }
        if (essentialBlocks.keySet().stream().allMatch(ALWAYS_INCLUDE_IDS::contains)) {
            out.append(CORE_ONLY_NOTICE);
        }
        if (limited) out.append(BUDGET_NOTICE);
        out.append(footer);
        if (decision && limited) warnDecisionDetailOmittedOnce(ceiling, essentialBlocks.size());
        return new RenderedPrompt(out.toString(), renderedHits, essentialBlocks.keySet(), limited);
    }

    /**
     * Decision subsets keep every detailed command's full {@link #renderValidCommands} detail. Their ceiling is the
     * larger of {@link #MAX_VALID_COMMANDS_CHARS} and the full list the same turn would send, never more.
     */
    private static int decisionCeiling(CommandExecutor executor) {
        FullCommandCatalog full = renderFullCommandCatalog(executor);
        return full == null ? MAX_VALID_COMMANDS_CHARS : Math.max(MAX_VALID_COMMANDS_CHARS, full.block().length());
    }

    /** Registered command names from the live executor, sorted, without {@code excluded}. */
    private static List<String> liveIds(CommandExecutor executor, Set<String> excluded) {
        if (executor == null) return List.of();
        return executor.allCommands().stream().map(Command::getName)
                .filter(name -> name != null && !excluded.contains(name)).sorted().distinct().toList();
    }

    private static String nameIndexLine(List<String> ids) {
        return ids.isEmpty() ? "" : DECISION_NAME_INDEX_PREFIX + String.join(", ", ids) + '\n';
    }

    /**
     * Stable hash of the tool id set used for a turn (always-include + hits), for prompt churn gating.
     */
    public static int toolIdSetHash(Set<String> alwaysIncludeIds, List<RetrievalHit> hits) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (alwaysIncludeIds != null) {
            ids.addAll(alwaysIncludeIds);
        }
        if (hits != null) {
            for (RetrievalHit h : hits) {
                if (h != null && h.toolId() != null) {
                    ids.add(h.toolId());
                }
            }
        }
        return ids.hashCode();
    }

    /**
     * Returns true if {@code text} has at least {@code minAlphanumericChars} characters after
     * lowercasing and stripping non-alphanumeric (matches BM25 tokenizer intent for goal gating).
     */
    public static boolean hasSubstantiveGoalText(String text, int minAlphanumericChars) {
        if (text == null || text.isBlank()) {
            return false;
        }
        int minimum = Math.max(1, minAlphanumericChars);
        return text.codePoints().filter(Character::isLetterOrDigit).limit(minimum).count() >= minimum;
    }

    private static String metadataBlock(ToolDocument doc) {
        if (doc == null) return "";
        StringBuilder out = new StringBuilder();
        if (!doc.whenToUse().isBlank()) {
            out.append("  whenToUse: ").append(doc.whenToUse()).append('\n');
        }
        if (!doc.examples().isEmpty()) {
            out.append("  examples: ").append(String.join("; ", doc.examples())).append('\n');
        }
        if (!doc.keywords().isEmpty()) {
            out.append("  keywords: ").append(String.join(", ", doc.keywords())).append('\n');
        }
        if (!Prompts.isCompactAiNpcPromptEnabled()) {
            out.append('\n');
        }
        return out.toString();
    }

    private static void appendLegacyLine(StringBuilder out, Command cmd) {
        out.append(cmd.getName()).append(": ");
        if (!Prompts.isCompactAiNpcPromptEnabled()) {
            int pad = 10 - cmd.getName().length();
            out.append(" ".repeat(Math.max(0, pad)));
        }
        out.append(cmd.getDescription()).append('\n');
    }

    private static void appendPromptDetails(StringBuilder out, Command cmd) {
        if (!Prompts.isCompactAiNpcPromptEnabled() && !"build".equals(cmd.getName())) {
            return;
        }
        String details = Prompts.commandPromptDetails(cmd);
        if (details != null && !details.isBlank()) {
            out.append("  ").append(details.trim()).append('\n');
        }
    }

    private static void warnDecisionDetailOmittedOnce(int ceiling, int detailed) {
        if (WARNED_DECISION_BUDGET.compareAndSet(false, true)) {
            LOGGER.warn("RAG prompt: decision subset omitted command detail to fit {} chars ({} detailed commands)",
                    ceiling, detailed);
        }
    }

    private static void warnMissingCommandOnce(String toolId) {
        synchronized (WARNED_MISSING_COMMANDS) {
            if (WARNED_MISSING_COMMANDS.add(toolId)) {
                LOGGER.warn("RAG prompt: tool id '{}' has metadata but no registered Command — skipped", toolId);
            }
        }
    }

    /** Clears warn-once state (tests). */
    static void clearWarnedMissingCommandsForTests() {
        synchronized (WARNED_MISSING_COMMANDS) {
            WARNED_MISSING_COMMANDS.clear();
        }
    }
}
