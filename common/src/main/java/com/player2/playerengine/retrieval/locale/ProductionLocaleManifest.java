package com.player2.playerengine.retrieval.locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict schema-v2 manifest/pack identity records. */
public final class ProductionLocaleManifest {
    public static final int MAX_PACK_BYTES = 4 * 1024 * 1024;
    private static final Set<String> ROOT_FIELDS = Set.of(
            "schemaVersion", "normalizationVersion", "canonicalCommandSetHash", "packs");
    private static final Set<String> PACK_FIELDS = Set.of(
            "locale", "path", "resourceVersion", "sha256", "reviewBundleId", "normalizationProfileId");

    private ProductionLocaleManifest() {}

    public static Manifest parse(String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_PACK_BYTES) {
            throw new ManifestException("GLOBAL_MANIFEST_INVALID");
        }
        try {
            JsonElement root = JsonParser.parseString(json);
            return parse(root);
        } catch (ManifestException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new ManifestException("GLOBAL_MANIFEST_INVALID");
        }
    }

    public static Manifest parse(InputStream input) {
        if (input == null) throw new ManifestException("GLOBAL_MANIFEST_INVALID");
        try {
            byte[] bytes = input.readNBytes(MAX_PACK_BYTES + 1);
            if (bytes.length > MAX_PACK_BYTES) throw new ManifestException("GLOBAL_MANIFEST_INVALID");
            try (Reader reader = new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))) {
                return parse(JsonParser.parseReader(reader));
            }
        } catch (ManifestException exception) {
            throw exception;
        } catch (IOException | RuntimeException exception) {
            throw new ManifestException("GLOBAL_MANIFEST_INVALID");
        }
    }

    private static Manifest parse(JsonElement root) {
        if (root == null || !root.isJsonObject()) throw new ManifestException("GLOBAL_MANIFEST_INVALID");
        JsonObject object = root.getAsJsonObject();
        requireExactFields(object, ROOT_FIELDS, "GLOBAL_MANIFEST_UNKNOWN_FIELD");
        int schema = requiredInt(object, "schemaVersion");
        if (schema != SupportedCommandLocales.SCHEMA_VERSION) {
            throw new ManifestException(schema > SupportedCommandLocales.SCHEMA_VERSION
                    ? "GLOBAL_MANIFEST_SCHEMA_NEWER" : "GLOBAL_MANIFEST_SCHEMA_UNSUPPORTED");
        }
        int normalizationVersion = requiredInt(object, "normalizationVersion");
        if (normalizationVersion != SupportedCommandLocales.NORMALIZATION_VERSION) {
            throw new ManifestException("GLOBAL_MANIFEST_NORMALIZATION_UNSUPPORTED");
        }
        String canonicalHash = requiredHash(object, "canonicalCommandSetHash");
        JsonArray packs = requiredArray(object, "packs");
        if (packs.size() != SupportedCommandLocales.nonEnglish().size()) {
            throw new ManifestException("GLOBAL_MANIFEST_PACK_SET");
        }
        LinkedHashMap<String, Pack> byLocale = new LinkedHashMap<>();
        for (JsonElement element : packs) {
            if (!element.isJsonObject()) throw new ManifestException("GLOBAL_MANIFEST_PACK_INVALID");
            Pack pack = parsePack(element.getAsJsonObject());
            if (byLocale.put(pack.locale(), pack) != null) throw new ManifestException("GLOBAL_MANIFEST_PACK_DUPLICATE");
        }
        if (!byLocale.keySet().equals(SupportedCommandLocales.nonEnglish())) {
            throw new ManifestException("GLOBAL_MANIFEST_PACK_SET");
        }
        return new Manifest(schema, normalizationVersion, canonicalHash, byLocale);
    }

    private static Pack parsePack(JsonObject object) {
        requireExactFields(object, PACK_FIELDS, "GLOBAL_MANIFEST_PACK_UNKNOWN_FIELD");
        String locale = SupportedCommandLocales.requireLocale(requiredString(object, "locale"));
        if (SupportedCommandLocales.EN_US.equals(locale)) throw new ManifestException("GLOBAL_MANIFEST_ENGLISH_PACK");
        String path = requiredString(object, "path");
        if (!path.equals("locales/" + locale + ".json") || path.startsWith("/") || path.contains("..")
                || path.contains("\\") || path.indexOf('\0') >= 0) {
            throw new ManifestException("GLOBAL_MANIFEST_PATH_INVALID");
        }
        String resourceVersion = requiredString(object, "resourceVersion");
        if (!resourceVersion.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
            throw new ManifestException("GLOBAL_MANIFEST_RESOURCE_VERSION");
        }
        String sha256 = requiredHash(object, "sha256");
        String reviewBundleId = requiredString(object, "reviewBundleId");
        if (containsPlaceholder(reviewBundleId)) throw new ManifestException("GLOBAL_MANIFEST_REVIEW_ID");
        String profileId = requiredString(object, "normalizationProfileId");
        CommandLocaleNormalizationProfiles.requireForLocale(locale, profileId);
        return new Pack(locale, path, resourceVersion, sha256, reviewBundleId, profileId);
    }

    private static void requireExactFields(JsonObject object, Set<String> expected, String code) {
        if (!object.keySet().equals(expected)) throw new ManifestException(code);
    }

    private static String requiredString(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new ManifestException("GLOBAL_MANIFEST_FIELD_INVALID");
        }
        String text = value.getAsString();
        UnicodeRetrievalTokenizer.requireSafeUnicode(text);
        if (text.isBlank() || text.codePointCount(0, text.length()) > 160) {
            throw new ManifestException("GLOBAL_MANIFEST_FIELD_INVALID");
        }
        return text;
    }

    private static String requiredHash(JsonObject object, String key) {
        String value = requiredString(object, key);
        if (!value.matches("[0-9a-f]{64}")) throw new ManifestException("GLOBAL_MANIFEST_HASH_INVALID");
        return value;
    }

    private static int requiredInt(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new ManifestException("GLOBAL_MANIFEST_FIELD_INVALID");
        }
        try {
            String lexical = element.getAsJsonPrimitive().getAsString();
            if (!lexical.matches("[0-9]+")) throw new NumberFormatException();
            return Integer.parseInt(lexical);
        } catch (RuntimeException exception) {
            throw new ManifestException("GLOBAL_MANIFEST_FIELD_INVALID");
        }
    }

    private static JsonArray requiredArray(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonArray()) throw new ManifestException("GLOBAL_MANIFEST_FIELD_INVALID");
        return element.getAsJsonArray();
    }

    private static boolean containsPlaceholder(String value) {
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("todo") || lower.contains("fixme") || lower.contains("placeholder")
                || lower.contains("diagnostic") || lower.contains("example") || lower.contains("<")
                || lower.contains(">") || lower.contains("pending");
    }

    public record Pack(String locale, String path, String resourceVersion, String sha256,
                       String reviewBundleId, String normalizationProfileId) {
        public Pack {
            locale = SupportedCommandLocales.requireLocale(locale);
            if (!path.equals("locales/" + locale + ".json") || !resourceVersion.matches("[0-9]+\\.[0-9]+\\.[0-9]+")
                    || !sha256.matches("[0-9a-f]{64}") || reviewBundleId.isBlank()
                    || containsPlaceholder(reviewBundleId)) throw new IllegalArgumentException("invalid locale pack identity");
            CommandLocaleNormalizationProfiles.requireForLocale(locale, normalizationProfileId);
        }
    }

    public record Manifest(int schemaVersion, int normalizationVersion, String canonicalCommandSetHash,
                           Map<String, Pack> packs) {
        public Manifest {
            if (schemaVersion != SupportedCommandLocales.SCHEMA_VERSION
                    || normalizationVersion != SupportedCommandLocales.NORMALIZATION_VERSION
                    || !canonicalCommandSetHash.matches("[0-9a-f]{64}") || packs == null
                    || !packs.keySet().equals(SupportedCommandLocales.nonEnglish())) {
                throw new IllegalArgumentException("invalid locale manifest");
            }
            LinkedHashMap<String, Pack> copy = new LinkedHashMap<>();
            for (String locale : SupportedCommandLocales.nonEnglish()) {
                copy.put(locale, packs.get(locale));
            }
            if (copy.values().stream().anyMatch(java.util.Objects::isNull)) throw new IllegalArgumentException("incomplete locale manifest");
            packs = Collections.unmodifiableMap(copy);
        }
    }

    public static final class ManifestException extends IllegalArgumentException {
        public ManifestException(String code) { super(code); }
    }
}
