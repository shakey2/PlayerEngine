package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.routing.SuggestionContext;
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
    private static final String INVALID_COMMAND_LANGUAGE = "__invalid_persisted_locale__";

    /** Plain key: the player's suggestion preset id, or {@code server_default}. */
    public static final String KEY_SUGGESTION_PRESET = SuggestionContext.KEY_SUGGESTION_PRESET;
    /** Plain key: the player's "avoid DeepSeek surge pricing" switch (boolean, default on). */
    public static final String KEY_SURGE_ROUTING = SuggestionContext.KEY_SURGE_ROUTING;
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

    /**
     * The payer's two routing settings, read by owner UUID from an explicit world root (no server needed, so a unit
     * test or a request without a server can use it). Re-read from disk on each call; the file is never rewritten.
     *
     * <ul>
     *   <li>No file: {@link SuggestionContext.RoutingSettings#defaults()}.</li>
     *   <li>{@code suggestionPreset}: missing, blank or not a string gives {@code server_default}; any other string
     *       is returned as written so status can say why it wasn't used.</li>
     *   <li>{@code surgeRouting}: a JSON boolean; missing or any other value gives {@code true}.</li>
     *   <li>A file that can't be read, isn't valid JSON or isn't an object gives
     *       {@link SuggestionContext.RoutingSettings#unreadableDefaults()}.</li>
     * </ul>
     */
    public static SuggestionContext.RoutingSettings routingSettings(Path worldRoot, UUID ownerUuid) {
        Path path = Player2NpcPersistencePaths.userSettingsFile(worldRoot, ownerUuid);
        if (!Files.exists(path)) {
            return SuggestionContext.RoutingSettings.defaults();
        }
        if (!Files.isRegularFile(path)) {
            LOGGER.warn("Routing settings at {} are not a regular file; using defaults.", path);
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
            return new SuggestionContext.RoutingSettings(preset, surge, false);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Failed reading routing settings at {}; using defaults.", path);
            return SuggestionContext.RoutingSettings.unreadableDefaults();
        }
    }

    /** Server wrapper: only takes the world path and delegates to {@link #routingSettings(Path, UUID)}. */
    public static SuggestionContext.RoutingSettings routingSettings(MinecraftServer server, UUID ownerUuid) {
        return routingSettings(server.getWorldPath(LevelResource.ROOT), ownerUuid);
    }

    private static final class Settings {
        final ListMode user;
        final ListMode bot;
        final boolean autoEquipArmor;
        final String commandLanguage;

        Settings(ListMode user, ListMode bot, boolean autoEquipArmor, String commandLanguage) {
            this.user = user;
            this.bot = bot;
            this.autoEquipArmor = autoEquipArmor;
            this.commandLanguage = commandLanguage;
        }
    }

    private static Settings load(MinecraftServer server, UUID ownerUuid) {
        Path path = Player2NpcPersistencePaths.userSettingsFile(server, ownerUuid);
        if (!Files.isRegularFile(path)) {
            return new Settings(ListMode.BLACKLIST, ListMode.BLACKLIST, true, DEFAULT_COMMAND_LANGUAGE);
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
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
            return new Settings(u, b, autoEquip, commandLanguage);
        } catch (Exception e) {
            LOGGER.warn("Failed reading user settings at {}", path, e);
            return new Settings(ListMode.BLACKLIST, ListMode.BLACKLIST, true, INVALID_COMMAND_LANGUAGE);
        }
    }
}
