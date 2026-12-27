package com.player2.playerengine.retrieval.locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.retrieval.CanonicalCommandContracts;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.text.Normalizer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Strict parser and deterministic policy helper for command-retrieval locale resources.
 *
 * <p>These resources are experiment data, not Minecraft UI translations and not learned aliases.
 * A malformed locale is rejected as one finite resource error; callers can keep other locales
 * available.</p>
 */
public final class RetrievalLocaleCatalog {
    /** Production contract version; the legacy experimental parser remains isolated at v1. */
    public static final int PRODUCTION_SCHEMA_VERSION = 2;
    public static final int V2_MAX_ALIASES_PER_COMMAND = 64;
    public static final int V2_MAX_GLOSSES_PER_COMMAND = 32;
    public static final int V2_MAX_SLOTS_PER_COMMAND = 32;
    public static final int V2_MAX_TERMS_PER_SLOT = 96;
    public static final int V2_MAX_CODE_POINTS_PER_STRING = 160;
    public static final int V2_MAX_STRINGS_PER_COMMAND = 2_048;
    public static final int V2_MAX_UTF8_BYTES_PER_COMMAND = 128 * 1024;
    public static final int V2_MAX_PACK_BYTES = 4 * 1024 * 1024;
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_COMMANDS = 256;
    public static final int MAX_ALIASES_PER_COMMAND = 64;
    public static final int MAX_GLOSSES_PER_COMMAND = 32;
    public static final int MAX_PARAMETER_TERMS_PER_COMMAND = 64;
    public static final int MAX_STRING_LENGTH = 512;

    private RetrievalLocaleCatalog() {}

    public static Catalog parse(String json, Set<String> knownCommandIds) {
        if (json == null) throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
        try {
            return parse(new java.io.ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), knownCommandIds);
        } catch (RuntimeException exception) {
            if (exception instanceof LocaleResourceException) throw exception;
            throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
        }
    }

    public static Catalog parse(InputStream input, Set<String> knownCommandIds) {
        if (input == null) throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
        Set<String> known = copyKnownIds(knownCommandIds);
        java.nio.charset.CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        try (Reader reader = new InputStreamReader(input, decoder)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (!parsed.isJsonObject()) throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
            JsonObject root = parsed.getAsJsonObject();
            int schema = requiredInt(root, "schemaVersion");
            if (schema != SCHEMA_VERSION) {
                throw new LocaleResourceException(schema > SCHEMA_VERSION ? "LOCALE_SCHEMA_NEWER" : "LOCALE_SCHEMA_UNSUPPORTED");
            }
            String locale = requireLocale(requiredString(root, "locale"));
            String resourceVersion = requiredString(root, "resourceVersion");
            if (!isFiniteToken(resourceVersion)) throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
            JsonArray rows = requiredArray(root, "commands");
            if (rows.size() > MAX_COMMANDS) throw new LocaleResourceException("LOCALE_COMMAND_CAP");
            LinkedHashMap<String, LocaleCommand> commands = new LinkedHashMap<>();
            for (JsonElement row : rows) {
                if (!row.isJsonObject()) throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
                JsonObject object = row.getAsJsonObject();
                String commandId = requiredToken(object, "commandId");
                if (!known.isEmpty() && !known.contains(commandId)) throw new LocaleResourceException("LOCALE_UNKNOWN_COMMAND");
                if (commands.containsKey(commandId)) throw new LocaleResourceException("LOCALE_DUPLICATE_COMMAND");
                List<String> aliases = strings(object, "aliases", MAX_ALIASES_PER_COMMAND, true);
                List<String> glosses = strings(object, "intentGlosses", MAX_GLOSSES_PER_COMMAND, false);
                Map<String, List<String>> parameterTerms = parameterTerms(object);
                String provenance = requiredToken(object, "provenance");
                int reviewVersion = requiredInt(object, "reviewVersion");
                if (reviewVersion < 1) throw new LocaleResourceException("LOCALE_REVIEW_VERSION");
                commands.put(commandId, new LocaleCommand(commandId, aliases, glosses, parameterTerms, provenance, reviewVersion));
            }
            String contentHash = sha256Hex(canonicalBytes(schema, locale, resourceVersion, commands));
            return new Catalog(schema, locale, resourceVersion, commands, contentHash);
        } catch (LocaleResourceException exception) {
            throw exception;
        } catch (IOException | RuntimeException exception) {
            throw new LocaleResourceException("LOCALE_RESOURCE_INVALID");
        }
    }

    /** Strict schema-v2 entry point used by the production contract lane. */
    public static V2Catalog parseV2(String json, Set<String> knownCommandIds) {
        if (json == null) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
        return parseV2(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), knownCommandIds);
    }

    /** Strict schema-v2 resource entry point; v1 experiment paths remain separate. */
    public static V2Catalog parseV2(InputStream input, Set<String> knownCommandIds) {
        Set<String> known = v2KnownIds(knownCommandIds);
        byte[] bytes = v2ReadBounded(input);
        try (Reader reader = new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))) {
            JsonElement rootElement = JsonParser.parseReader(reader);
            if (!rootElement.isJsonObject()) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
            JsonObject root = rootElement.getAsJsonObject();
            v2Exact(root, Set.of("schemaVersion", "locale", "resourceVersion", "commands"), "PACK_UNKNOWN_FIELD");
            int schema = v2PositiveInt(root, "schemaVersion");
            if (schema != PRODUCTION_SCHEMA_VERSION) throw new LocaleResourceException(schema > PRODUCTION_SCHEMA_VERSION ? "PACK_SCHEMA_NEWER" : "PACK_SCHEMA_INVALID");
            String locale = SupportedCommandLocales.requireLocale(v2String(root, "locale"));
            String resourceVersion = v2String(root, "resourceVersion");
            if (!resourceVersion.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
            JsonArray rows = v2Array(root, "commands");
            if (rows.size() == 0 || rows.size() > MAX_COMMANDS) throw new LocaleResourceException("PACK_CAP");
            CommandLocaleNormalizationProfiles.Profile profile = v2Profile(locale);
            LinkedHashMap<String, V2CommandRow> commands = new LinkedHashMap<>();
            LinkedHashMap<String, String> phraseOwners = new LinkedHashMap<>();
            for (JsonElement row : rows) {
                if (!row.isJsonObject()) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
                V2CommandRow command = v2Command(row.getAsJsonObject(), profile, phraseOwners);
                if (!known.contains(command.commandId())) throw new LocaleResourceException("PACK_UNKNOWN_COMMAND");
                if (commands.put(command.commandId(), command) != null) throw new LocaleResourceException("PACK_DUPLICATE_COMMAND");
            }
            if (!commands.keySet().equals(known)) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
            return new V2Catalog(schema, locale, resourceVersion, commands, v2SemanticHash(schema, locale, resourceVersion, commands));
        } catch (LocaleResourceException exception) { throw exception; }
        catch (IOException | RuntimeException exception) { throw new LocaleResourceException("PACK_SCHEMA_INVALID"); }
    }

    /** Strict schema-v2 resource entry point; v1 experiment paths remain separate. */
    public static V2Catalog loadV2(String locale, Set<String> knownCommandIds) {
        String normalized = SupportedCommandLocales.requireLocale(locale);
        String path = "data/playerengine/command_retrieval/v2/locales/" + normalized + ".json";
        try (InputStream input = RetrievalLocaleCatalog.class.getClassLoader().getResourceAsStream(path)) {
            if (input == null) throw new LocaleResourceException("PACK_UNAVAILABLE");
            V2Catalog catalog = parseV2(input, knownCommandIds);
            if (!normalized.equals(catalog.locale())) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
            return catalog;
        } catch (IOException exception) { throw new LocaleResourceException("PACK_UNAVAILABLE"); }
    }

    /**
     * Frozen locale policy. Explicit selection means exactly that locale plus English canonical
     * metadata. Auto means configured locale plus English, narrowed only by unique non-Latin script
     * evidence. Latin never guesses among French, Spanish, and German.
     */
    public static LocaleSelection resolvePolicy(String requestedLocale, String configuredLocale, String query,
                                                Set<String> authoredLocales) {
        String requested = requirePolicy(requestedLocale);
        String configured = requireLocale(configuredLocale);
        UnicodeRetrievalTokenizer.Tokenization tokenization = UnicodeRetrievalTokenizer.analyzeQuery(query);
        LinkedHashSet<String> locales = new LinkedHashSet<>();
        String policy;
        if (!"auto".equals(requested)) {
            locales.add(requested);
            policy = "EXPLICIT:" + requested;
        } else {
            locales.add(configured);
            policy = "AUTO_CONFIGURED:" + configured;
            String unique = uniqueScriptLocale(tokenization, authoredLocales == null ? Set.of() : authoredLocales);
            if (unique != null) {
                locales.clear();
                locales.add(unique);
                policy = "AUTO_SCRIPT:" + unique;
            }
        }
        locales.add("en_us");
        return new LocaleSelection(requested, configured, tokenization.scriptSet(), locales, policy);
    }

    private static String uniqueScriptLocale(UnicodeRetrievalTokenizer.Tokenization tokenization, Set<String> authoredLocales) {
        if (!tokenization.hasNonLatinScript()) return null;
        LinkedHashSet<String> matches = new LinkedHashSet<>();
        for (String locale : authoredLocales) {
            String normalized = locale == null ? "" : locale.toLowerCase(Locale.ROOT);
            String script = scriptBucket(normalized);
            if (script != null && tokenization.scripts().stream().anyMatch(value -> value.name().equals(script))) matches.add(normalized);
        }
        return matches.size() == 1 ? matches.iterator().next() : null;
    }

    public static String scriptBucket(String locale) {
        if (locale == null) return null;
        return switch (locale.toLowerCase(Locale.ROOT)) {
            case "ru_ru" -> "CYRILLIC";
            case "zh_cn" -> "HAN";
            case "ar_sa" -> "ARABIC";
            case "ja_jp" -> "HIRAGANA";
            case "ko_kr" -> "HANGUL";
            default -> "fr_fr".equals(locale) || "es_es".equals(locale) || "de_de".equals(locale) ? "LATIN" : null;
        };
    }

    private static byte[] canonicalBytes(int schema, String locale, String resourceVersion,
                                         Map<String, LocaleCommand> commands) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(schema).append('|').append(locale).append('|').append(resourceVersion).append('\n');
        commands.values().stream().sorted(Comparator.comparing(LocaleCommand::commandId)).forEach(command -> {
            canonical.append(command.commandId()).append('|')
                    .append(String.join("\u001f", command.aliases())).append('|')
                    .append(String.join("\u001f", command.intentGlosses())).append('|')
                    .append(command.provenance()).append('|').append(command.reviewVersion()).append('\n');
            command.parameterTerms().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                    canonical.append(entry.getKey()).append('=').append(String.join("\u001f", entry.getValue())).append('\n'));
        });
        return canonical.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, List<String>> parameterTerms(JsonObject object) {
        if (!object.has("parameterTerms") || object.get("parameterTerms").isJsonNull()) return Map.of();
        if (!object.get("parameterTerms").isJsonObject()) throw new LocaleResourceException("LOCALE_PARAMETER_TERMS");
        JsonObject terms = object.getAsJsonObject("parameterTerms");
        if (terms.size() > MAX_PARAMETER_TERMS_PER_COMMAND) throw new LocaleResourceException("LOCALE_PARAMETER_CAP");
        LinkedHashMap<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : terms.entrySet()) {
            if (!isFiniteToken(entry.getKey()) || !entry.getValue().isJsonArray()) {
                throw new LocaleResourceException("LOCALE_PARAMETER_TERMS");
            }
            result.put(entry.getKey(), strings(entry.getValue().getAsJsonArray(), MAX_ALIASES_PER_COMMAND));
        }
        return Collections.unmodifiableMap(result);
    }

    private static List<String> strings(JsonObject object, String key, int max, boolean required) {
        if (!object.has(key) || object.get(key).isJsonNull()) {
            if (required) throw new LocaleResourceException("LOCALE_FIELD_MISSING");
            return List.of();
        }
        if (!object.get(key).isJsonArray()) throw new LocaleResourceException("LOCALE_FIELD_INVALID");
        return strings(object.getAsJsonArray(key), max);
    }

    private static List<String> strings(JsonArray array, int max) {
        if (array.size() > max) throw new LocaleResourceException("LOCALE_ENTRY_CAP");
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (JsonElement element : array) {
            if (!element.isJsonPrimitive()) throw new LocaleResourceException("LOCALE_FIELD_INVALID");
            String value = element.getAsString();
            validateString(value);
            if (!values.add(value)) throw new LocaleResourceException("LOCALE_DUPLICATE_VALUE");
        }
        return List.copyOf(values);
    }

    private static Set<String> copyKnownIds(Set<String> ids) {
        if (ids == null || ids.isEmpty()) return Set.copyOf(com.player2.playerengine.retrieval.CanonicalCommandContracts.ids());
        LinkedHashSet<String> copy = new LinkedHashSet<>();
        for (String id : ids) {
            if (!isFiniteToken(id)) throw new LocaleResourceException("LOCALE_KNOWN_ID_INVALID");
            copy.add(id);
        }
        return Collections.unmodifiableSet(copy);
    }

    private static String requireLocale(String locale) {
        if (locale == null || !locale.toLowerCase(Locale.ROOT).matches("[a-z]{2}_[a-z]{2}")) {
            throw new LocaleResourceException("LOCALE_INVALID");
        }
        return locale.toLowerCase(Locale.ROOT);
    }

    private static String requirePolicy(String locale) {
        if ("auto".equalsIgnoreCase(locale)) return "auto";
        return requireLocale(locale);
    }

    private static String requiredString(JsonObject object, String key) {
        if (!object.has(key) || !object.get(key).isJsonPrimitive()) throw new LocaleResourceException("LOCALE_FIELD_MISSING");
        String value = object.get(key).getAsString();
        validateString(value);
        return value;
    }

    private static String requiredToken(JsonObject object, String key) {
        String value = requiredString(object, key);
        if (!isFiniteToken(value)) throw new LocaleResourceException("LOCALE_FIELD_INVALID");
        return value;
    }

    private static int requiredInt(JsonObject object, String key) {
        if (!object.has(key) || !object.get(key).isJsonPrimitive()) throw new LocaleResourceException("LOCALE_FIELD_MISSING");
        try { return object.get(key).getAsInt(); }
        catch (RuntimeException exception) { throw new LocaleResourceException("LOCALE_FIELD_INVALID"); }
    }

    private static JsonArray requiredArray(JsonObject object, String key) {
        if (!object.has(key) || !object.get(key).isJsonArray()) throw new LocaleResourceException("LOCALE_FIELD_MISSING");
        return object.getAsJsonArray(key);
    }

    private static void validateString(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_STRING_LENGTH
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                || value.codePoints().anyMatch(Character::isISOControl)
                || value.codePoints().anyMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)) {
            throw new LocaleResourceException("LOCALE_STRING_INVALID");
        }
    }

    private static boolean isFiniteToken(String value) {
        return value != null && !value.isBlank() && value.length() <= MAX_STRING_LENGTH
                && value.indexOf('\n') < 0 && value.indexOf('\r') < 0;
    }

    private static boolean isHash(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(String.format("%02x", value));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static Map<String, List<String>> immutableStringLists(Map<String, List<String>> source) {
        LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>();
        source.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> copy.put(entry.getKey(), List.copyOf(entry.getValue())));
        return Collections.unmodifiableMap(copy);
    }

    public record LocaleCommand(String commandId, List<String> aliases, List<String> intentGlosses,
                                Map<String, List<String>> parameterTerms, String provenance, int reviewVersion) {
        public LocaleCommand {
            if (!isFiniteToken(commandId) || aliases == null || intentGlosses == null
                    || parameterTerms == null || !isFiniteToken(provenance) || reviewVersion < 1) {
                throw new IllegalArgumentException("invalid locale command");
            }
            aliases = List.copyOf(aliases);
            intentGlosses = List.copyOf(intentGlosses);
            LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>();
            parameterTerms.forEach((key, value) -> copy.put(key, List.copyOf(value)));
            parameterTerms = Collections.unmodifiableMap(copy);
        }
    }

    public record Catalog(int schemaVersion, String locale, String resourceVersion,
                          Map<String, LocaleCommand> commands, String contentHash) {
        public Catalog {
            if (schemaVersion != SCHEMA_VERSION || !isFiniteToken(locale)
                    || !isFiniteToken(resourceVersion) || commands == null
                    || !isHash(contentHash)) throw new IllegalArgumentException("invalid locale catalog");
            LinkedHashMap<String, LocaleCommand> copy = new LinkedHashMap<>();
            commands.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> copy.put(entry.getKey(), entry.getValue()));
            commands = Collections.unmodifiableMap(copy);
        }

        public Map<String, List<String>> aliasMap() {
            LinkedHashMap<String, List<String>> values = new LinkedHashMap<>();
            commands.forEach((id, command) -> {
                LinkedHashSet<String> terms = new LinkedHashSet<>(command.aliases());
                command.parameterTerms().values().forEach(terms::addAll);
                values.put(id, List.copyOf(terms));
            });
            return Collections.unmodifiableMap(values);
        }

        public Map<String, List<String>> intentGlossMap() {
            LinkedHashMap<String, List<String>> values = new LinkedHashMap<>();
            commands.forEach((id, command) -> values.put(id, command.intentGlosses()));
            return Collections.unmodifiableMap(values);
        }

        public LegacyLocaleProjection toLegacyProjection() {
            return new LegacyLocaleProjection(schemaVersion, locale, contentHash, aliasMap(), intentGlossMap());
        }

        public Coverage coverage(Set<String> knownCommandIds) {
            LinkedHashSet<String> missing = new LinkedHashSet<>();
            if (knownCommandIds != null) {
                knownCommandIds.stream().sorted().forEach(id -> { if (!commands.containsKey(id)) missing.add(id); });
            }
            return new Coverage(commands.size(), missing);
        }
    }

    /** Value-only bridge for the frozen experiment; production code never imports experiment types. */
    public record LegacyLocaleProjection(int schemaVersion, String locale, String resourceHash,
                                         Map<String, List<String>> aliases,
                                         Map<String, List<String>> intentGlosses) {
        public LegacyLocaleProjection {
            if (schemaVersion != SCHEMA_VERSION || !isFiniteToken(locale) || !isHash(resourceHash)
                    || aliases == null || intentGlosses == null) {
                throw new IllegalArgumentException("invalid legacy locale projection");
            }
            aliases = immutableStringLists(aliases);
            intentGlosses = immutableStringLists(intentGlosses);
        }
    }

    public record Coverage(int authoredCommandCount, Set<String> missingCommandIds) {
        public Coverage {
            missingCommandIds = Collections.unmodifiableSet(new LinkedHashSet<>(missingCommandIds == null ? Set.of() : missingCommandIds));
        }
    }

    public record LocaleSelection(String requestedPolicy, String configuredLocale, String unicodeScriptSet,
                                  Set<String> localeIds, String policyCode) {
        public LocaleSelection {
            requestedPolicy = requestedPolicy == null ? "" : requestedPolicy;
            configuredLocale = configuredLocale == null ? "" : configuredLocale;
            unicodeScriptSet = unicodeScriptSet == null ? "" : unicodeScriptSet;
            localeIds = Collections.unmodifiableSet(new LinkedHashSet<>(localeIds == null ? Set.of() : localeIds));
            policyCode = policyCode == null ? "" : policyCode;
        }
    }

    // -------------------------------------------------------------------------
    // Production schema-v2 value contract (kept in this catalog authority class)
    // -------------------------------------------------------------------------

    private static final Set<String> V2_SLOT_IDS = Set.of("username", "dimension", "x", "y", "z",
            "container", "containerSlot", "botSlot", "item", "count", "target", "position",
            "structure", "block", "radius", "maxBlocks", "slot", "mode", "state", "action",
            "goal", "farm", "kind", "query", "what", "text", "request", "face", "facing");

    private static Set<String> v2KnownIds(Set<String> supplied) {
        LinkedHashSet<String> known = new LinkedHashSet<>();
        if (supplied != null) known.addAll(supplied);
        if (known.isEmpty()) known.addAll(CanonicalCommandContracts.ids());
        if (known.isEmpty()) throw new LocaleResourceException("PACK_COMMAND_SET_EMPTY");
        for (String id : known) if (id == null || !id.matches("[A-Za-z0-9_.-]{1,96}")) throw new LocaleResourceException("PACK_COMMAND_ID_INVALID");
        return Collections.unmodifiableSet(known);
    }

    private static V2CommandRow v2Command(JsonObject object, CommandLocaleNormalizationProfiles.Profile profile,
                                          Map<String, String> phraseOwners) {
        v2Exact(object, Set.of("commandId", "sourceIntentRevision", "canonicalContractHash", "aliases", "glosses", "slots", "reviewVersion", "provenance"), "PACK_COMMAND_UNKNOWN_FIELD");
        String id = v2Token(object, "commandId", 96);
        CanonicalCommandContracts.Intent canonical;
        try { canonical = CanonicalCommandContracts.require(id); }
        catch (RuntimeException exception) { throw new LocaleResourceException("PACK_UNKNOWN_COMMAND"); }
        int revision = v2PositiveInt(object, "sourceIntentRevision");
        String contractHash = v2Hash(object, "canonicalContractHash");
        if (revision != canonical.sourceIntentRevision() || !contractHash.equals(canonical.canonicalContractHash())) throw new LocaleResourceException("PACK_STALE_INTENT");
        JsonArray aliasesJson = v2Array(object, "aliases");
        JsonArray glossesJson = v2Array(object, "glosses");
        JsonArray slotsJson = v2Array(object, "slots");
        if (aliasesJson.size() == 0 || aliasesJson.size() > V2_MAX_ALIASES_PER_COMMAND || glossesJson.size() == 0
                || glossesJson.size() > V2_MAX_GLOSSES_PER_COMMAND || slotsJson.size() > V2_MAX_SLOTS_PER_COMMAND) throw new LocaleResourceException("PACK_CAP");
        int reviewVersion = v2PositiveInt(object, "reviewVersion");
        V2Provenance provenance = v2Provenance(object);
        ArrayList<V2Phrase> aliases = new ArrayList<>();
        ArrayList<V2Phrase> glosses = new ArrayList<>();
        ArrayList<V2Slot> slots = new ArrayList<>();
        LinkedHashSet<String> slotIds = new LinkedHashSet<>();
        int stringCount = 0; long utf8Bytes = 0;
        for (JsonElement value : aliasesJson) { V2Phrase phrase = v2Phrase(value, profile); v2Register(id, phrase, profile, phraseOwners); aliases.add(phrase); stringCount++; utf8Bytes += phrase.utf8Bytes(); }
        for (JsonElement value : glossesJson) { V2Phrase phrase = v2Phrase(value, profile); v2Register(id, phrase, profile, phraseOwners); glosses.add(phrase); stringCount++; utf8Bytes += phrase.utf8Bytes(); }
        for (JsonElement value : slotsJson) {
            V2Slot slot = v2Slot(value, profile, phraseOwners, id);
            if (!slotIds.add(slot.slotId())) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
            slots.add(slot); stringCount += slot.stringCount(); utf8Bytes += slot.utf8Bytes();
        }
        if (!slotIds.equals(new LinkedHashSet<>(canonical.canonicalSlots()))) {
            throw new LocaleResourceException("PACK_STALE_INTENT");
        }
        if (stringCount > V2_MAX_STRINGS_PER_COMMAND || utf8Bytes > V2_MAX_UTF8_BYTES_PER_COMMAND) throw new LocaleResourceException("PACK_COMMAND_CAP");
        return new V2CommandRow(id, revision, contractHash, aliases, glosses, slots, reviewVersion, provenance);
    }

    private static V2Phrase v2Phrase(JsonElement value, CommandLocaleNormalizationProfiles.Profile profile) {
        if (!value.isJsonObject()) throw new LocaleResourceException("PACK_PHRASE_INVALID");
        JsonObject object = value.getAsJsonObject();
        Set<String> keys = object.keySet();
        if (!keys.equals(Set.of("text", "matchForms")) && !keys.equals(Set.of("text", "matchForms", "scriptExceptionId"))) throw new LocaleResourceException("PACK_PHRASE_UNKNOWN_FIELD");
        String text = v2String(object, "text");
        if (profile.normalizePrimary(text).isBlank()) throw new LocaleResourceException("PACK_TEXT_INVALID");
        JsonArray formsJson = v2Array(object, "matchForms");
        if (formsJson.size() == 0) throw new LocaleResourceException("PACK_MATCH_FORMS_EMPTY");
        LinkedHashSet<String> forms = new LinkedHashSet<>();
        for (JsonElement element : formsJson) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) throw new LocaleResourceException("PACK_MATCH_FORM_INVALID");
            String form = element.getAsString();
            if (!profile.allowsMatchForm(form) || !forms.add(form)) throw new LocaleResourceException("PACK_MATCH_FORM_INVALID");
        }
        if (!forms.contains("PRIMARY")) throw new LocaleResourceException("PACK_PRIMARY_FORM_MISSING");
        String scriptExceptionId = null;
        if (object.has("scriptExceptionId")) {
            scriptExceptionId = v2String(object, "scriptExceptionId");
            if (!scriptExceptionId.matches("[a-z0-9][a-z0-9._-]{0,95}")) throw new LocaleResourceException("PACK_SCRIPT_EXCEPTION_INVALID");
            throw new LocaleResourceException("PACK_SCRIPT_EXCEPTION_UNREVIEWED");
        }
        return new V2Phrase(text, List.copyOf(forms), scriptExceptionId);
    }

    private static V2Slot v2Slot(JsonElement value, CommandLocaleNormalizationProfiles.Profile profile,
                                 Map<String, String> phraseOwners, String commandId) {
        if (!value.isJsonObject()) throw new LocaleResourceException("PACK_SLOT_INVALID");
        JsonObject object = value.getAsJsonObject();
        if (!object.keySet().equals(Set.of("slotId", "terms")) && !object.keySet().equals(Set.of("slotId", "omissionReason"))) throw new LocaleResourceException("PACK_SLOT_UNKNOWN_FIELD");
        String id = v2Token(object, "slotId", 96);
        if (!V2_SLOT_IDS.contains(id)) throw new LocaleResourceException("PACK_SLOT_ID_INVALID");
        if (object.has("terms")) {
            JsonArray terms = v2Array(object, "terms");
            if (terms.size() == 0 || terms.size() > V2_MAX_TERMS_PER_SLOT) throw new LocaleResourceException("PACK_SLOT_CAP");
            ArrayList<V2Phrase> values = new ArrayList<>();
            for (JsonElement term : terms) { V2Phrase phrase = v2Phrase(term, profile); v2Register(commandId, phrase, profile, phraseOwners); values.add(phrase); }
            return new V2Slot(id, values, null);
        }
        String reason = v2String(object, "omissionReason");
        if (v2Placeholder(reason)) throw new LocaleResourceException("PACK_PROVENANCE_INVALID");
        return new V2Slot(id, List.of(), reason);
    }

    private static V2Provenance v2Provenance(JsonObject object) {
        JsonElement value = object.get("provenance");
        if (value == null || !value.isJsonObject()) throw new LocaleResourceException("PACK_PROVENANCE_INVALID");
        JsonObject provenance = value.getAsJsonObject();
        v2Exact(provenance, Set.of("authoringId", "fluentReviewId", "blindBacktranslationId", "adjudicationId"), "PACK_PROVENANCE_FIELDS");
        return new V2Provenance(v2Artifact(provenance, "authoringId"), v2Artifact(provenance, "fluentReviewId"), v2Artifact(provenance, "blindBacktranslationId"), v2Artifact(provenance, "adjudicationId"));
    }

    private static String v2Artifact(JsonObject object, String key) {
        String value = v2String(object, key);
        if (v2Placeholder(value) || !value.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,159}")) throw new LocaleResourceException("PACK_PROVENANCE_INVALID");
        return value;
    }

    private static void v2Register(String commandId, V2Phrase phrase, CommandLocaleNormalizationProfiles.Profile profile,
                                   Map<String, String> phraseOwners) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        keys.add(profile.normalizePrimary(phrase.text()));
        keys.addAll(profile.derivedForms(phrase.text(), new LinkedHashSet<>(phrase.matchForms())));
        for (String key : keys) {
            String previous = phraseOwners.putIfAbsent(key, commandId);
            if (previous != null) throw new LocaleResourceException(previous.equals(commandId) ? "PACK_DUPLICATE_PHRASE" : "PACK_COLLISION");
        }
    }

    private static CommandLocaleNormalizationProfiles.Profile v2Profile(String locale) {
        for (CommandLocaleNormalizationProfiles.Profile profile : CommandLocaleNormalizationProfiles.all().values()) if (profile.locale().equals(locale)) return profile;
        throw new LocaleResourceException("PACK_SCHEMA_INVALID");
    }

    private static byte[] v2ReadBounded(InputStream input) {
        if (input == null) throw new LocaleResourceException("PACK_SCHEMA_INVALID");
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int total = 0; int read;
            while ((read = input.read(buffer)) >= 0) { total += read; if (total > V2_MAX_PACK_BYTES) throw new LocaleResourceException("PACK_UNAVAILABLE"); output.write(buffer, 0, read); }
            return output.toByteArray();
        } catch (LocaleResourceException exception) { throw exception; }
        catch (IOException exception) { throw new LocaleResourceException("PACK_UNAVAILABLE"); }
    }

    private static void v2Exact(JsonObject object, Set<String> expected, String code) { if (!object.keySet().equals(expected)) throw new LocaleResourceException(code); }
    private static JsonArray v2Array(JsonObject object, String key) { JsonElement value = object.get(key); if (value == null || !value.isJsonArray()) throw new LocaleResourceException("PACK_FIELD_INVALID"); return value.getAsJsonArray(); }
    private static String v2String(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new LocaleResourceException("PACK_FIELD_INVALID");
        String text = value.getAsString();
        if (text.isBlank() || text.codePointCount(0, text.length()) > V2_MAX_CODE_POINTS_PER_STRING || !Normalizer.isNormalized(text, Normalizer.Form.NFC)) throw new LocaleResourceException("PACK_TEXT_INVALID");
        try { UnicodeRetrievalTokenizer.requireSafeUnicode(text); } catch (RuntimeException exception) { throw new LocaleResourceException("PACK_TEXT_UNSAFE"); }
        return text.trim();
    }
    private static String v2Token(JsonObject object, String key, int max) { String value = v2String(object, key); if (value.codePointCount(0, value.length()) > max || !value.matches("[A-Za-z0-9_.-]{1," + max + "}")) throw new LocaleResourceException("PACK_TOKEN_INVALID"); return value; }
    private static int v2PositiveInt(JsonObject object, String key) { JsonElement value = object.get(key); if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new LocaleResourceException("PACK_INTEGER_INVALID"); String lexical = value.getAsJsonPrimitive().getAsString(); if (!lexical.matches("[1-9][0-9]*")) throw new LocaleResourceException("PACK_INTEGER_INVALID"); try { return Integer.parseInt(lexical); } catch (RuntimeException exception) { throw new LocaleResourceException("PACK_INTEGER_INVALID"); } }
    private static String v2Hash(JsonObject object, String key) { String value = v2String(object, key); if (!value.matches("[0-9a-f]{64}")) throw new LocaleResourceException("PACK_HASH_INVALID"); return value; }
    private static boolean v2Placeholder(String value) { String lower = value.toLowerCase(Locale.ROOT); return lower.contains("todo") || lower.contains("fixme") || lower.contains("placeholder") || lower.contains("diagnostic") || lower.contains("<artifact") || lower.contains("<review"); }

    private static String v2SemanticHash(int schema, String locale, String version, Map<String, V2CommandRow> commands) {
        StringBuilder value = new StringBuilder("playerengine-locale-pack-v2\n"); value.append(schema).append('|').append(locale).append('|').append(version).append('\n');
        commands.values().stream().sorted(Comparator.comparing(V2CommandRow::commandId)).forEach(command -> {
            value.append(command.commandId()).append('|').append(command.sourceIntentRevision()).append('|').append(command.canonicalContractHash()).append('|').append(command.reviewVersion()).append('\n');
            command.aliases().forEach(phrase -> v2AppendPhrase(value, phrase)); command.glosses().forEach(phrase -> v2AppendPhrase(value, phrase));
            command.slots().forEach(slot -> { value.append("slot|").append(slot.slotId()).append('|').append(slot.omissionReason()).append('\n'); slot.terms().forEach(phrase -> v2AppendPhrase(value, phrase)); });
            value.append(command.provenance().authoringId()).append('|').append(command.provenance().fluentReviewId()).append('|').append(command.provenance().blindBacktranslationId()).append('|').append(command.provenance().adjudicationId()).append('\n');
        });
        try { byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8)); StringBuilder hex = new StringBuilder(64); for (byte b : hash) hex.append(String.format("%02x", b)); return hex.toString(); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
    private static void v2AppendPhrase(StringBuilder value, V2Phrase phrase) { value.append("phrase|").append(phrase.text()).append('|').append(String.join(",", phrase.matchForms())).append('|').append(phrase.scriptExceptionId()).append('\n'); }

    public record V2Phrase(String text, List<String> matchForms, String scriptExceptionId) { public V2Phrase { if (text == null || matchForms == null || matchForms.isEmpty() || !matchForms.contains("PRIMARY")) throw new IllegalArgumentException("invalid phrase"); matchForms = List.copyOf(matchForms); } public int utf8Bytes() { return text.getBytes(StandardCharsets.UTF_8).length; } }
    public record V2Slot(String slotId, List<V2Phrase> terms, String omissionReason) { public V2Slot { if (slotId == null || !V2_SLOT_IDS.contains(slotId) || terms == null || (terms.isEmpty() == (omissionReason == null))) throw new IllegalArgumentException("invalid slot"); terms = List.copyOf(terms); } public int stringCount() { return terms.size() + (omissionReason == null ? 0 : 1); } public int utf8Bytes() { int size = omissionReason == null ? 0 : omissionReason.getBytes(StandardCharsets.UTF_8).length; for (V2Phrase term : terms) size += term.utf8Bytes(); return size; } }
    public record V2Provenance(String authoringId, String fluentReviewId, String blindBacktranslationId, String adjudicationId) {}
    public record V2CommandRow(String commandId, int sourceIntentRevision, String canonicalContractHash, List<V2Phrase> aliases, List<V2Phrase> glosses, List<V2Slot> slots, int reviewVersion, V2Provenance provenance) { public V2CommandRow { if (commandId == null || sourceIntentRevision < 1 || canonicalContractHash == null || aliases == null || aliases.isEmpty() || glosses == null || glosses.isEmpty() || slots == null || reviewVersion < 1 || provenance == null) throw new IllegalArgumentException("invalid command row"); aliases = List.copyOf(aliases); glosses = List.copyOf(glosses); slots = List.copyOf(slots); } }
    public record V2Catalog(int schemaVersion, String locale, String resourceVersion, Map<String, V2CommandRow> commands, String contentHash) { public V2Catalog { if (schemaVersion != PRODUCTION_SCHEMA_VERSION || !SupportedCommandLocales.isNonEnglish(locale) || resourceVersion == null || commands == null || contentHash == null || !contentHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("invalid v2 catalog"); LinkedHashMap<String, V2CommandRow> copy = new LinkedHashMap<>(); commands.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> copy.put(entry.getKey(), entry.getValue())); commands = Collections.unmodifiableMap(copy); } public Coverage coverage(Set<String> knownIds) { LinkedHashSet<String> missing = new LinkedHashSet<>(); if (knownIds != null) knownIds.stream().sorted().filter(id -> !commands.containsKey(id)).forEach(missing::add); return new Coverage(commands.size(), missing); } }
    public record V2Coverage(int authoredCommandCount, Set<String> missingCommandIds) { public V2Coverage { missingCommandIds = Collections.unmodifiableSet(new LinkedHashSet<>(missingCommandIds == null ? Set.of() : missingCommandIds)); } }

    public static final class LocaleResourceException extends IllegalArgumentException {
        public LocaleResourceException(String code) { super(code); }
    }
}
