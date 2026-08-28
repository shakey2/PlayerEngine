package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.RetrievalFailureReason;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/** Environment-free checks for atomic manifest staging, failure isolation, and cache bounds. */
public final class ProductionLocaleCatalogLoaderSelfTest {
    private static final String PACK_ROOT = "data/playerengine/command_retrieval/v2/";

    private ProductionLocaleCatalogLoaderSelfTest() {}

    public static void runAll() {
        oneBadPackOneUnavailableStatus();
        badManifestOrCanonicalSetIsGlobalEnglish();
        malformedPackUtf8Rejected();
        if (ProductionLocaleCatalogLoader.cachedIndexCount() > 6) {
            throw new AssertionError("curated cache exceeds six entries");
        }
    }

    public static void malformedPackUtf8Rejected() {
        try {
            ProductionLocaleCatalogLoader.decodeUtf8Strict(new byte[] {(byte) 0xc3, (byte) 0x28});
            throw new AssertionError("malformed UTF-8 pack bytes were accepted");
        } catch (RuntimeException expected) {
            // Strict decoding fails before Gson can replace malformed bytes with U+FFFD.
        }
    }

    public static void oneBadPackOneUnavailableStatus() {
        ClassLoader parent = ProductionLocaleCatalogLoaderSelfTest.class.getClassLoader();
        String failedLocale = "fr_fr";
        String failedPath = PACK_ROOT + "locales/" + failedLocale + ".json";
        byte[] original = read(parent, failedPath);
        byte[] changed = java.util.Arrays.copyOf(original, original.length + 1);
        changed[changed.length - 1] = (byte) ' ';
        ProductionLocaleCatalogLoader.LoadResult result = ProductionLocaleCatalogLoader.load(
                new ResourceOverrideLoader(parent, Map.of(failedPath, changed)));
        if (result.statuses().size() != SupportedCommandLocales.nonEnglish().size()
                || result.indexes().size() != SupportedCommandLocales.nonEnglish().size() - 1
                || !result.anyAvailable()) {
            throw new AssertionError("one bad pack did not publish five valid siblings: indexes="
                    + result.indexes().keySet() + ", anyAvailable=" + result.anyAvailable()
                    + ", statuses=" + result.statuses().entrySet().stream()
                    .map(entry -> entry.getKey() + "=" + entry.getValue().reason())
                    .toList());
        }
        ProductionLocaleCatalogLoader.Status failed = result.status(failedLocale);
        if (failed == null || failed.available()
                || !RetrievalFailureReason.PACK_HASH_INVALID.code().equals(failed.reason())) {
            throw new AssertionError("bad pack did not receive an isolated hash status");
        }
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            if (!failedLocale.equals(locale) && !result.status(locale).available()) {
                throw new AssertionError("valid sibling was suppressed by bad pack: " + locale);
            }
        }
        CommandLocalePolicy.Resolution failedRequest = CommandLocalePolicy.resolve(
                UUID.randomUUID(), failedLocale, failedLocale, true, result, 0);
        CommandLocalePolicy.Resolution siblingRequest = CommandLocalePolicy.resolve(
                UUID.randomUUID(), "es_es", "es_es", true, result, 0);
        if (!"en_us".equals(failedRequest.activeLocale()) || !failedRequest.isFallback()
                || !"es_es".equals(siblingRequest.activeLocale()) || siblingRequest.isFallback()) {
            throw new AssertionError("pack-local failure did not remain locale-local");
        }
    }

    public static void badManifestOrCanonicalSetIsGlobalEnglish() {
        ClassLoader parent = ProductionLocaleCatalogLoaderSelfTest.class.getClassLoader();
        ProductionLocaleCatalogLoader.LoadResult malformed = ProductionLocaleCatalogLoader.load(
                new ResourceOverrideLoader(parent, Map.of(
                        ProductionLocaleCatalogLoader.MANIFEST_PATH,
                        "{}".getBytes(StandardCharsets.UTF_8))));
        assertGlobalFailure(malformed, RetrievalFailureReason.GLOBAL_MANIFEST_INVALID.code());

        String manifest = new String(read(parent, ProductionLocaleCatalogLoader.MANIFEST_PATH),
                StandardCharsets.UTF_8);
        String mismatched = manifest.replace(CanonicalCommandContracts.canonicalCommandSetHash(),
                "0000000000000000000000000000000000000000000000000000000000000000");
        if (manifest.equals(mismatched)) throw new AssertionError("canonical manifest fixture was not replaced");
        ProductionLocaleCatalogLoader.LoadResult mismatch = ProductionLocaleCatalogLoader.load(
                new ResourceOverrideLoader(parent, Map.of(
                        ProductionLocaleCatalogLoader.MANIFEST_PATH,
                        mismatched.getBytes(StandardCharsets.UTF_8))));
        assertGlobalFailure(mismatch, RetrievalFailureReason.GLOBAL_COMMAND_SET_MISMATCH.code());

        byte[] oversized = new byte[ProductionLocaleManifest.MAX_PACK_BYTES + 1];
        java.util.Arrays.fill(oversized, (byte) ' ');
        ProductionLocaleCatalogLoader.LoadResult tooLarge = ProductionLocaleCatalogLoader.load(
                new ResourceOverrideLoader(parent, Map.of(
                        ProductionLocaleCatalogLoader.MANIFEST_PATH, oversized)));
        assertGlobalFailure(tooLarge, RetrievalFailureReason.GLOBAL_MANIFEST_INVALID.code());
    }

    private static void assertGlobalFailure(ProductionLocaleCatalogLoader.LoadResult result, String reason) {
        if (result.anyAvailable() || !result.indexes().isEmpty()
                || result.statuses().size() != SupportedCommandLocales.nonEnglish().size()) {
            throw new AssertionError("global locale failure published a localized index");
        }
        for (ProductionLocaleCatalogLoader.Status status : result.statuses().values()) {
            if (status.available() || !reason.equals(status.reason())) {
                throw new AssertionError("global locale failure status mismatch: " + status);
            }
        }
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            CommandLocalePolicy.Resolution resolution = CommandLocalePolicy.resolve(
                    UUID.nameUUIDFromBytes((reason + locale).getBytes(StandardCharsets.UTF_8)),
                    locale, locale, true, result, 0);
            if (!"en_us".equals(resolution.activeLocale()) || !resolution.isFallback()
                    || !reason.equals(resolution.reason())) {
                throw new AssertionError("global failure did not bound request to English: " + locale);
            }
        }
    }

    static byte[] read(ClassLoader loader, String path) {
        try (InputStream input = loader.getResourceAsStream(path)) {
            if (input == null) throw new AssertionError("resource missing: " + path);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            input.transferTo(output);
            return output.toByteArray();
        } catch (IOException failure) {
            throw new AssertionError("resource read failed: " + path, failure);
        }
    }

    static final class ResourceOverrideLoader extends ClassLoader {
        private final Map<String, byte[]> overrides;

        ResourceOverrideLoader(ClassLoader parent, Map<String, byte[]> overrides) {
            super(parent);
            this.overrides = Map.copyOf(overrides);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] override = overrides.get(name);
            return override == null ? super.getResourceAsStream(name) : new ByteArrayInputStream(override);
        }
    }
}
