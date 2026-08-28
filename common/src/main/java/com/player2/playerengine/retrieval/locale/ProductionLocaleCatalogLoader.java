package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.RetrievalFailureReason;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Loads and publishes all reviewed schema-v2 locale indexes as one immutable startup result. */
public final class ProductionLocaleCatalogLoader {
    public static final String MANIFEST_PATH = "data/playerengine/command_retrieval/v2/manifest.json";
    private static final int MAX_CACHED_INDEXES = 6;
    private static final Map<CacheKey, LocalizedAliasIndex> CACHE =
            new LinkedHashMap<>(16, 0.75f, true);

    private ProductionLocaleCatalogLoader() {}

    public static LoadResult load() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return load(context == null ? ProductionLocaleCatalogLoader.class.getClassLoader() : context);
    }

    public static LoadResult load(ClassLoader loader) {
        if (loader == null) loader = ProductionLocaleCatalogLoader.class.getClassLoader();
        LinkedHashMap<String, Status> statuses = new LinkedHashMap<>();
        LinkedHashMap<String, LocalizedAliasIndex> indexes = new LinkedHashMap<>();
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            statuses.put(locale, new Status(locale, RetrievalFailureReason.GLOBAL_MANIFEST_INVALID.code(), "", null, ""));
        }
        ProductionLocaleManifest.Manifest manifest;
        try (InputStream input = loader.getResourceAsStream(MANIFEST_PATH)) {
            if (input == null) return new LoadResult(statuses, indexes, false, "GLOBAL_MANIFEST_INVALID");
            manifest = ProductionLocaleManifest.parse(input);
        } catch (RuntimeException | IOException invalidManifest) {
            return new LoadResult(statuses, indexes, false, "GLOBAL_MANIFEST_INVALID");
        }
        if (!CanonicalCommandContracts.canonicalCommandSetHash().equals(manifest.canonicalCommandSetHash())) {
            for (String locale : SupportedCommandLocales.nonEnglish()) {
                statuses.put(locale, new Status(locale, RetrievalFailureReason.GLOBAL_COMMAND_SET_MISMATCH.code(), "", null, ""));
            }
            return new LoadResult(statuses, indexes, false, "GLOBAL_COMMAND_SET_MISMATCH");
        }

        boolean anyAvailable = false;
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            ProductionLocaleManifest.Pack pack = manifest.packs().get(locale);
            if (pack == null) {
                statuses.put(locale, new Status(locale, RetrievalFailureReason.GLOBAL_MANIFEST_INVALID.code(), "", null, ""));
                continue;
            }
            try {
                String path = "data/playerengine/command_retrieval/v2/" + pack.path();
                byte[] bytes;
                try (InputStream input = loader.getResourceAsStream(path)) {
                    if (input == null) throw new LoaderFailure(RetrievalFailureReason.PACK_UNAVAILABLE.code());
                    bytes = readBounded(input);
                }
                String actualHash = sha256(bytes);
                if (!actualHash.equals(pack.sha256())) throw new LoaderFailure(RetrievalFailureReason.PACK_HASH_INVALID.code());
                RetrievalLocaleCatalog.V2Catalog catalog = RetrievalLocaleCatalog.parseV2(
                        decodeUtf8Strict(bytes), CanonicalCommandContracts.retrievableIds());
                if (!locale.equals(catalog.locale()) || !pack.resourceVersion().equals(catalog.resourceVersion())) {
                    throw new LoaderFailure(RetrievalFailureReason.PACK_SCHEMA_INVALID.code());
                }
                CacheKey key = new CacheKey(locale, actualHash, manifest.normalizationVersion(),
                        manifest.canonicalCommandSetHash());
                LocalizedAliasIndex index;
                synchronized (CACHE) {
                    index = CACHE.get(key);
                    if (index == null) {
                        index = LocalizedAliasIndex.build(catalog);
                        CACHE.put(key, index);
                        while (CACHE.size() > MAX_CACHED_INDEXES) CACHE.remove(CACHE.keySet().iterator().next());
                    }
                }
                indexes.put(locale, index);
                statuses.put(locale, new Status(locale, "AVAILABLE", actualHash, index, pack.resourceVersion()));
                anyAvailable = true;
            } catch (LoaderFailure failure) {
                statuses.put(locale, new Status(locale, failure.reason, pack.sha256(), null, pack.resourceVersion()));
            } catch (IOException failure) {
                statuses.put(locale, new Status(locale, RetrievalFailureReason.PACK_UNAVAILABLE.code(), pack.sha256(), null, pack.resourceVersion()));
            } catch (RetrievalLocaleCatalog.LocaleResourceException failure) {
                statuses.put(locale, new Status(locale, mapPackReason(failure.getMessage()), pack.sha256(), null, pack.resourceVersion()));
            } catch (RuntimeException failure) {
                statuses.put(locale, new Status(locale, RetrievalFailureReason.PACK_SCHEMA_INVALID.code(), pack.sha256(), null, pack.resourceVersion()));
            }
        }
        return new LoadResult(statuses, indexes, anyAvailable, "AVAILABLE");
    }

    private static String mapPackReason(String reason) {
        if (RetrievalFailureReason.isCode(reason)) return reason;
        if (reason != null && reason.contains("COLLISION")) return RetrievalFailureReason.PACK_COLLISION.code();
        if (reason != null && reason.contains("STALE")) return RetrievalFailureReason.PACK_STALE_INTENT.code();
        return RetrievalFailureReason.PACK_SCHEMA_INVALID.code();
    }

    private static byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > ProductionLocaleManifest.MAX_PACK_BYTES) throw new LoaderFailure("PACK_UNAVAILABLE");
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(String.format("%02x", value));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    static String decodeUtf8Strict(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException invalidUtf8) {
            throw new LoaderFailure(RetrievalFailureReason.PACK_SCHEMA_INVALID.code());
        }
    }

    public static int cachedIndexCount() {
        synchronized (CACHE) { return CACHE.size(); }
    }

    public record Status(String locale, String reason, String packSha256,
                         LocalizedAliasIndex index, String resourceVersion) {
        public boolean available() { return "AVAILABLE".equals(reason) && index != null; }
    }

    public record LoadResult(Map<String, Status> statuses,
                             Map<String, LocalizedAliasIndex> indexes,
                             boolean anyAvailable, String globalReason) {
        public LoadResult {
            statuses = Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
            indexes = Collections.unmodifiableMap(new LinkedHashMap<>(indexes));
            globalReason = globalReason == null ? "GLOBAL_MANIFEST_INVALID" : globalReason;
        }

        public Status status(String locale) {
            return statuses.get(SupportedCommandLocales.requireLocale(locale));
        }

        public LocalizedAliasIndex index(String locale) {
            return indexes.get(SupportedCommandLocales.requireLocale(locale));
        }
    }

    private record CacheKey(String locale, String packSha256, int normalizationVersion,
                             String canonicalCommandSetHash) {}
    private static final class LoaderFailure extends RuntimeException {
        private final String reason;
        private LoaderFailure(String reason) { this.reason = reason; }
    }
}
