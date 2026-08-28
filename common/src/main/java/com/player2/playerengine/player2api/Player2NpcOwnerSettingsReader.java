package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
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
