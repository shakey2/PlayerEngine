package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.autonomy.AutonomyPolicy;
import com.player2.playerengine.autonomy.OwnerOverride;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.decision.DecisionEligibility;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Reads {@code user-settings.json} under the owner UUID directory (same layout as Player2NPC).
 * Re-reads from disk on each call so mode changes apply without reload.
 */
public final class Player2NpcOwnerSettingsReader {
    private static final Logger LOGGER = LogManager.getLogger();

    public static final String KEY_USER_LIST_MODE = "userListMode";
    public static final String KEY_BOT_LIST_MODE = "botListMode";
    public static final String KEY_AUTO_EQUIP_ARMOR = "autoEquipArmor";
    public static final String KEY_COMMAND_LANGUAGE = "commandLanguage";
    public static final String DEFAULT_COMMAND_LANGUAGE = "follow_minecraft";
    public static final String KEY_COMMAND_DECISIONS = "commandDecisions";
    public static final String DEFAULT_COMMAND_DECISIONS = "follow_server";
    private static final String INVALID_COMMAND_LANGUAGE = "__invalid_persisted_locale__";

    /** Plain key: the player's suggestion preset id, or {@code server_default}. */
    public static final String KEY_SUGGESTION_PRESET = SuggestionContext.KEY_SUGGESTION_PRESET;
    /** Plain key: the player's "avoid DeepSeek surge pricing" switch (boolean, default on). */
    public static final String KEY_SURGE_ROUTING = SuggestionContext.KEY_SURGE_ROUTING;
    /** Plain key: the player's model routing switch (boolean, default on). */
    public static final String KEY_MODEL_ROUTING = "modelRouting";
    /** The owner's autonomous-mode override (boolean). Written by Player2NPC together with the flip id. */
    public static final String KEY_AUTONOMOUS_MODE_OVERRIDE = "autonomousModeOverride";
    /** A new random id with every flip of the override; values and orders of older flips no longer count. */
    public static final String KEY_AUTONOMOUS_MODE_FLIP_ID = "autonomousModeFlipId";
    /** A routing-settings file larger than this is treated as unreadable. */
    private static final int MAX_ROUTING_SETTINGS_BYTES = 1 << 20;

    public enum ListMode {
        BLACKLIST,
        WHITELIST;

        static ListMode fromJson(String raw) {
            if (raw != null && raw.trim().equalsIgnoreCase("whitelist")) {
                return WHITELIST;
            }
            return BLACKLIST;
        }
    }

    private Player2NpcOwnerSettingsReader() {
    }

    public static ListMode userListMode(MinecraftServer server, UUID settingsOwnerUuid) {
        return load(server, settingsOwnerUuid).user;
    }

    public static ListMode botListMode(MinecraftServer server, UUID settingsOwnerUuid) {
        return load(server, settingsOwnerUuid).bot;
    }

    public static boolean autoEquipArmor(MinecraftServer server, UUID settingsOwnerUuid) {
        return isAutoEquipEnabled(server, settingsOwnerUuid);
    }

    /** Gates armor and main-hand weapon pickup auto-equip (persisted as {@code autoEquipArmor}). */
    public static boolean isAutoEquipEnabled(MinecraftServer server, UUID settingsOwnerUuid) {
        return load(server, settingsOwnerUuid).autoEquipArmor;
    }

    /** Returns the persisted policy token verbatim so the locale resolver can reject stale values. */
    public static String commandLanguage(MinecraftServer server, UUID settingsOwnerUuid) {
        return load(server, settingsOwnerUuid).commandLanguage;
    }

    /** Returns {@code off} only for an explicit opt-out; absent or invalid values follow the server switch. */
    public static String commandDecisions(MinecraftServer server, UUID settingsOwnerUuid) {
        return load(server, settingsOwnerUuid).commandDecisions;
    }

    /** Adapts the S3 gate's temporary settings interface to the persisted server and per-player controls. */
    public static DecisionEligibility.Settings decisionSettings(MinecraftServer server) {
        return new DecisionEligibility.Settings() {
            @Override
            public boolean enabled() {
                return server != null && Player2ServerConfigHolder.get().isEnableCommandDecisions();
            }

            @Override
            public boolean optedOut(UUID playerUuid) {
                return server == null || playerUuid != null && "off".equals(commandDecisions(server, playerUuid));
            }

            @Override
            public int callsPerWindow() {
                return Player2ServerConfigHolder.get().getDecisionCallsPerWindowClamped();
            }

            @Override
            public int maxInputTokens() {
                return Player2ServerConfigHolder.get().getDecisionMaxInputTokensClamped();
            }
        };
    }

    /**
     * The payer's routing settings, read by owner UUID from an explicit world root (no server needed, so a unit
     * test or a request without a server can use it). Re-read from disk on each call; the file is never rewritten.
     *
     * <ul>
     *   <li>No file: {@link SuggestionContext.RoutingSettings#defaults()}.</li>
     *   <li>{@code suggestionPreset}: missing, blank or not a string gives {@code server_default}; any other string
     *       is returned as written so status can say why it wasn't used.</li>
     *   <li>{@code surgeRouting}: a JSON boolean; missing or any other value gives {@code true}.</li>
     *   <li>{@code modelRouting}: off only for the JSON boolean {@code false}; missing or any other value is on.</li>
     *   <li>A file that can't be read, isn't valid JSON or isn't an object gives
     *       {@link SuggestionContext.RoutingSettings#unreadableDefaults()}, which has model routing off.</li>
     * </ul>
     */
    public static SuggestionContext.RoutingSettings routingSettings(Path worldRoot, UUID ownerUuid) {
        Path path = Player2NpcPersistencePaths.userSettingsFile(worldRoot, ownerUuid);
        if (!Files.exists(path)) {
            return SuggestionContext.RoutingSettings.defaults();
        }
        if (!Files.isRegularFile(path)) {
            LOGGER.warn("Routing settings at {} are not a regular file; no model is suggested.", path);
            return SuggestionContext.RoutingSettings.unreadableDefaults();
        }
        try (InputStream in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(MAX_ROUTING_SETTINGS_BYTES + 1);
            if (bytes.length > MAX_ROUTING_SETTINGS_BYTES) {
                throw new IOException("settings file too large");
            }
            JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                throw new IllegalStateException("settings root is not an object");
            }
            JsonObject root = parsed.getAsJsonObject();
            String preset = SuggestionContext.SERVER_DEFAULT;
            JsonElement presetElement = root.get(KEY_SUGGESTION_PRESET);
            if (presetElement != null && presetElement.isJsonPrimitive()
                    && presetElement.getAsJsonPrimitive().isString() && !presetElement.getAsString().isBlank()) {
                preset = presetElement.getAsString();
            }
            boolean surge = true;
            JsonElement surgeElement = root.get(KEY_SURGE_ROUTING);
            if (surgeElement != null && surgeElement.isJsonPrimitive()
                    && surgeElement.getAsJsonPrimitive().isBoolean()) {
                surge = surgeElement.getAsBoolean();
            }
            boolean modelRouting = true;
            JsonElement routingElement = root.get(KEY_MODEL_ROUTING);
            if (routingElement != null && routingElement.isJsonPrimitive()
                    && routingElement.getAsJsonPrimitive().isBoolean()) {
                modelRouting = routingElement.getAsBoolean();
            }
            return new SuggestionContext.RoutingSettings(preset, surge, false, modelRouting);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Failed reading routing settings at {}; no model is suggested.", path);
            return SuggestionContext.RoutingSettings.unreadableDefaults();
        }
    }

    /** Server wrapper: only takes the world path and delegates to {@link #routingSettings(Path, UUID)}. */
    public static SuggestionContext.RoutingSettings routingSettings(MinecraftServer server, UUID ownerUuid) {
        return routingSettings(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    /**
     * The autonomous-mode override, read on its own: a bad value of another key does not touch it. No file means never
     * saved. A file that isn't a readable JSON object (the case in which Player2NPC replaces it) or an override that
     * isn't a boolean is {@code unreadable}. A flip id that is missing or not a text reads as {@code initial}.
     */
    public static OwnerOverride autonomyOverride(Path worldRoot, UUID ownerUuid) {
        Path path = Player2NpcPersistencePaths.userSettingsFile(worldRoot, ownerUuid);
        if (Files.notExists(path)) {
            return new OwnerOverride(null, AutonomyPolicy.INITIAL_FLIP_ID, false);
        }
        try {
            if (Files.isRegularFile(path)) {
                JsonObject root = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8))
                        .getAsJsonObject();
                String flipId = AutonomyPolicy.INITIAL_FLIP_ID;
                JsonElement id = root.get(KEY_AUTONOMOUS_MODE_FLIP_ID);
                if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isString()) {
                    flipId = id.getAsString();
                }
                JsonElement value = root.get(KEY_AUTONOMOUS_MODE_OVERRIDE);
                if (value == null) {
                    return new OwnerOverride(null, flipId, false);
                }
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
                    return new OwnerOverride(value.getAsBoolean(), flipId, false);
                }
            }
        } catch (IOException | RuntimeException e) {
            // Falls through: unsure means off. The message below carries no file content.
        }
        LOGGER.warn("Autonomous-mode override at {} is unreadable; autonomous mode is off.", path);
        return new OwnerOverride(null, AutonomyPolicy.INITIAL_FLIP_ID, true);
    }

    private static final class Settings {
        final ListMode user;
        final ListMode bot;
        final boolean autoEquipArmor;
        final String commandLanguage;
        final String commandDecisions;

        Settings(ListMode user, ListMode bot, boolean autoEquipArmor, String commandLanguage,
                String commandDecisions) {
            this.user = user;
            this.bot = bot;
            this.autoEquipArmor = autoEquipArmor;
            this.commandLanguage = commandLanguage;
            this.commandDecisions = commandDecisions;
        }
    }

    private static Settings load(MinecraftServer server, UUID ownerUuid) {
        Path path = Player2NpcPersistencePaths.userSettingsFile(server, ownerUuid);
        if (!Files.exists(path)) {
            return new Settings(ListMode.BLACKLIST, ListMode.BLACKLIST, true, DEFAULT_COMMAND_LANGUAGE,
                    DEFAULT_COMMAND_DECISIONS);
        }
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            LOGGER.warn("owner_settings_command_decisions_unreadable");
            return new Settings(ListMode.BLACKLIST, ListMode.BLACKLIST, true, INVALID_COMMAND_LANGUAGE, "off");
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            String commandDecisions = readCommandDecisions(root);
            ListMode u = root.has(KEY_USER_LIST_MODE)
                    ? ListMode.fromJson(root.get(KEY_USER_LIST_MODE).getAsString())
                    : ListMode.BLACKLIST;
            ListMode b = root.has(KEY_BOT_LIST_MODE)
                    ? ListMode.fromJson(root.get(KEY_BOT_LIST_MODE).getAsString())
                    : ListMode.BLACKLIST;
            boolean autoEquip = !root.has(KEY_AUTO_EQUIP_ARMOR) || root.get(KEY_AUTO_EQUIP_ARMOR).getAsBoolean();
            String commandLanguage = root.has(KEY_COMMAND_LANGUAGE)
                    ? root.get(KEY_COMMAND_LANGUAGE).getAsString()
                    : DEFAULT_COMMAND_LANGUAGE;
            return new Settings(u, b, autoEquip, commandLanguage, commandDecisions);
        } catch (Exception e) {
            LOGGER.warn("owner_settings_other_fields_malformed");
            return new Settings(ListMode.BLACKLIST, ListMode.BLACKLIST, true, INVALID_COMMAND_LANGUAGE,
                    readCommandDecisions(path));
        }
    }

    private static String readCommandDecisions(JsonObject root) {
        if (!root.has(KEY_COMMAND_DECISIONS)) return DEFAULT_COMMAND_DECISIONS;
        if (!root.get(KEY_COMMAND_DECISIONS).isJsonPrimitive()
                || !root.getAsJsonPrimitive(KEY_COMMAND_DECISIONS).isString()) {
            LOGGER.warn("owner_settings_command_decisions_invalid");
            return "off";
        }
        String value = root.get(KEY_COMMAND_DECISIONS).getAsString();
        if ("off".equals(value) || DEFAULT_COMMAND_DECISIONS.equals(value)) return value;
        LOGGER.warn("owner_settings_command_decisions_invalid");
        return "off";
    }

    private static String readCommandDecisions(Path path) {
        try {
            JsonObject root = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
            return readCommandDecisions(root);
        } catch (Exception ignored) {
            LOGGER.warn("owner_settings_command_decisions_unreadable");
            return "off";
        }
    }

    /** Reads the persisted decision preference independently from unrelated owner settings. */
    public static String commandDecisions(Path path) {
        return readCommandDecisions(path);
    }
}
