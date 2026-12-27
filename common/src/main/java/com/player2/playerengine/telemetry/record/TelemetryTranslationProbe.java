package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.Player2NpcOwnerSettingsReader;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.network.CommandLocaleHintStore;
import com.player2.playerengine.retrieval.locale.CommandLocalePolicy;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import com.player2.playerengine.telemetry.record.records.TranslationProbeRecord;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Client-side comparison of English and selected locale keys; values are never retained. */
public final class TelemetryTranslationProbe {
    private static final int MAX_KEYS = 50;
    /** The Telemetry tab's player texts (the release gate of plan 14.4 checks the same key set). */
    static final String CONSENT_KEY_PREFIX = "screen.player2npc.ui.telemetry.";
    static final String CONSENT_TAB_KEY = "screen.player2npc.ui.tab.telemetry";

    private TelemetryTranslationProbe() {
    }

    public static TelemetryRecord probe(ResourceManager resourceManager, String selectedLocale) {
        return languageProbe(resourceManager, selectedLocale).get(0);
    }

    /**
     * The host's retrieval preference resolved now (ZAR-656 R8): the locale a retrieval for the owner would use and
     * how it was chosen, from the same policy and owner setting the retrieval itself uses.
     */
    public record HostRetrieval(String locale, String resolution) {
        public static HostRetrieval of(CommandLocalePolicy.Resolution r) {
            String resolution = r.isFallback() ? "fallback_en" : r.followsMinecraft() ? "follow_minecraft" : "explicit";
            return new HostRetrieval(r.activeLocale(), resolution);
        }
    }

    /**
     * The retrieval preference of {@code owner} on a host this client runs (single player or LAN host), read on the
     * telemetry thread; null when the host is elsewhere (a remote server keeps its owners' settings to itself) or the
     * setting cannot be read. Nothing is inferred when it is null.
     */
    public static @Nullable HostRetrieval hostRetrieval(@Nullable MinecraftServer server, @Nullable UUID owner) {
        if (server == null || owner == null) {
            return null;
        }
        try {
            return HostRetrieval.of(CommandLocalePolicy.resolve(owner,
                    Player2NpcOwnerSettingsReader.commandLanguage(server, owner), CommandLocaleHintStore.get(owner),
                    Player2ServerConfigHolder.get().isLocalizedCommandAliasesEnabled(), 0L));
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    public static List<TelemetryRecord> languageProbe(ResourceManager resourceManager, String selectedLocale) {
        return languageProbe(resourceManager, selectedLocale, null);
    }

    /**
     * L3 and L1 together (plan 3, 14.4; ZAR-641 T14), run on the telemetry thread: the missing-key record, then the
     * language state. The state carries the host's retrieval preference when this client runs the host (R8); without
     * it (a remote server keeps its owners' command-language setting) both retrieval facts are {@code unavailable},
     * never a guess (ZAR-669 S4). It also says whether the game language has the telemetry consent texts translated:
     * every {@code en_us} key of the Telemetry tab is present in the selected locale. The build's release gate and the
     * no-fallback-copies gate make presence mean a reviewed translation.
     */
    public static List<TelemetryRecord> languageProbe(ResourceManager resourceManager, String selectedLocale,
                                                      @Nullable HostRetrieval host) {
        String locale = safeLocale(selectedLocale);
        if (resourceManager == null || locale == null) {
            return List.of(new TranslationProbeRecord(locale, 0, List.of(), Instant.now()),
                    languageState(locale, false, host));
        }
        Set<String> missing = new HashSet<>();
        boolean consentReviewed = false;
        for (String namespace : List.of("playerengine", "player2npc")) {
            Set<String> english = loadKeys(resourceManager, namespace, "en_us");
            Set<String> selected = loadKeys(resourceManager, namespace, locale);
            for (String key : english) {
                if (!selected.contains(key)) missing.add(key);
            }
            if ("player2npc".equals(namespace)) {
                consentReviewed = consentKeysPresent(english, selected);
            }
        }
        List<String> sorted = missing.stream().sorted().limit(MAX_KEYS).toList();
        return List.of(new TranslationProbeRecord(locale, missing.size(), sorted, Instant.now()),
                languageState(locale, consentReviewed, host));
    }

    static boolean consentKeysPresent(Set<String> english, Set<String> selected) {
        boolean any = false;
        for (String key : english) {
            if (key.startsWith(CONSENT_KEY_PREFIX) || key.equals(CONSENT_TAB_KEY)) {
                any = true;
                if (!selected.contains(key)) return false;
            }
        }
        return any;
    }

    static TelemetryRecord languageState(String locale, boolean consentReviewed) {
        return languageState(locale, consentReviewed, null);
    }

    static TelemetryRecord languageState(String locale, boolean consentReviewed, @Nullable HostRetrieval host) {
        if (host != null) {
            return SummaryContributionRecord.languageStateFromHost(locale, host.locale(), host.resolution(),
                    consentReviewed);
        }
        return SummaryContributionRecord.languageStateUnavailable(locale, consentReviewed);
    }

    private static Set<String> loadKeys(ResourceManager manager, String namespace, String locale) {
        String path = "lang/" + locale + ".json";
        Optional<Resource> resource;
        try {
            resource = manager.getResource(ResourceLocation.fromNamespaceAndPath(namespace, path));
        } catch (RuntimeException ignored) {
            return Set.of();
        }
        if (resource.isEmpty()) return Set.of();
        try (Reader reader = resource.get().openAsReader()) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (!parsed.isJsonObject()) return Set.of();
            JsonObject object = parsed.getAsJsonObject();
            Set<String> keys = new HashSet<>();
            for (String key : object.keySet()) {
                if (key.matches("[a-z0-9_.-]{1,128}")) keys.add(key);
            }
            return keys;
        } catch (Exception ignored) {
            return Set.of();
        }
    }

    private static String safeLocale(String locale) {
        if (locale != null && locale.matches("[a-z]{2,3}_[a-z0-9]{2,4}")) return locale;
        return null;
    }
}
