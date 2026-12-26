package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.PlayerEnginePaths;
import com.player2.playerengine.agentic.elliegps.EllieGPSMigrationAtomicFiles;
import com.player2.playerengine.player2api.manager.ConversationManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

/**
 * Each player's own answer to "may what I say to companions go to the AI?". Nothing a player types or says in voice
 * input reaches a companion's queue, history, memory or an AI request before that player said yes. The answer belongs
 * to the authenticated player: neither the companion's owner, nor the player who pays, nor a server setting can give it.
 *
 * <p>Kept per game folder or server in {@code <gameDir>/playerengine/ai_chat_permissions.json}. The message that
 * triggered the question is held in memory only and delivered when the player allows it in time.
 */
public final class AiChatPermission {
    private static final Logger LOGGER = LogManager.getLogger();
    public static final String FILE_NAME = "ai_chat_permissions.json";
    /** The command the question's buttons run; Player2NPC registers it for every player. */
    public static final String COMMAND = "/player2npc aichat";
    static final long HOLD_MS = 120_000L;
    static final long ASK_AGAIN_MS = 30_000L;
    static final long REMIND_AGAIN_MS = 300_000L;
    private static final int SCHEMA = 1;
    private static final String KEY = "message.playerengine.ai_chat.";

    public enum Choice {
        /** Only messages with a companion's name in them, also where companions listen to all nearby chat. */
        NAMED("named"),
        /** Everything companions can hear near the player. */
        ALL("all"),
        OFF("off");

        private final String id;

        Choice(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        static @Nullable Choice byId(String id) {
            for (Choice choice : values()) {
                if (choice.id.equals(id)) {
                    return choice;
                }
            }
            return null;
        }
    }

    /**
     * @param namedOnly deliver only to the companions the message names
     * @param notice what the player is told now, or null
     */
    public record Admission(boolean deliver, boolean namedOnly, @Nullable Component notice) {
        private static Admission refused(@Nullable Component notice) {
            return new Admission(false, false, notice);
        }
    }

    /** @param held the message that waited for this answer and may be delivered now, or null */
    public record Chosen(boolean saved, @Nullable Held held) {
    }

    /** @param audience the companions the message was meant for when it was said: nobody else may get it later */
    public record Held(Event.UserMessage message, Set<UUID> audience, long atMs) {
    }

    /** @param aboutNearbyChat given where companions listen to all nearby chat, so the player knew about that */
    private record Answer(Choice choice, boolean aboutNearbyChat, String chosenAt) {
    }

    private static final class Live {
        static final AiChatPermission INSTANCE = new AiChatPermission(PlayerEnginePaths.userFile(FILE_NAME));
    }

    private final Path file;
    private final Map<UUID, Answer> answers = new LinkedHashMap<>();
    private final Map<UUID, Held> held = new HashMap<>();
    private final Map<UUID, Long> lastAsked = new HashMap<>();
    private final Map<UUID, Long> lastReminded = new HashMap<>();
    private final Set<UUID> askedAboutNearbyChat = new HashSet<>();
    private boolean loaded;

    AiChatPermission(Path file) {
        this.file = file;
    }

    public static AiChatPermission live() {
        return Live.INSTANCE;
    }

    public synchronized @Nullable Choice choice(@Nullable UUID player) {
        load();
        Answer answer = player == null ? null : answers.get(player);
        return answer == null ? null : answer.choice();
    }

    /**
     * Whether this message may go on to the companions it was routed to.
     *
     * @param audience   the companions that would get it now
     * @param nearbyChat companions listen to all nearby chat here; false: only when they are named
     * @param named      the message names a companion
     */
    public synchronized Admission admit(Event.UserMessage message, Set<UUID> audience, boolean nearbyChat, boolean named,
            long nowMs) {
        UUID player = message.authenticatedUserUuid();
        if (player == null) {
            return Admission.refused(null);
        }
        load();
        Answer answer = answers.get(player);
        Choice choice = answer == null ? null : answer.choice();
        if (choice == Choice.ALL || choice == Choice.NAMED && named) {
            return new Admission(true, choice == Choice.NAMED, null);
        }
        if (choice == Choice.NAMED && answer.aboutNearbyChat()) {
            return Admission.refused(null);
        }
        if (choice == Choice.OFF) {
            if (!named || recently(lastReminded, player, nowMs, REMIND_AGAIN_MS)) {
                return Admission.refused(null);
            }
            lastReminded.put(player, nowMs);
            return Admission.refused(Component.translatable(KEY + "off_reminder", commandLink()));
        }
        held.put(player, new Held(message, Set.copyOf(audience), nowMs));
        // Ordinary chat near a companion asks once; naming one asks again after a while, or it would seem broken.
        boolean ask = named ? !recently(lastAsked, player, nowMs, ASK_AGAIN_MS) : askedAboutNearbyChat.add(player);
        if (!ask) {
            return Admission.refused(null);
        }
        lastAsked.put(player, nowMs);
        return Admission.refused(question(nearbyChat));
    }

    /** Saves the player's own answer. A failed save still counts until the game or server stops. */
    public synchronized Chosen choose(UUID player, Choice choice, boolean nearbyChat, long nowMs) {
        load();
        answers.put(player, new Answer(choice, nearbyChat, Instant.ofEpochMilli(nowMs).toString()));
        lastAsked.remove(player);
        lastReminded.remove(player);
        Held waiting = held.remove(player);
        boolean goesOn = waiting != null && choice != Choice.OFF && nowMs - waiting.atMs() <= HOLD_MS;
        return new Chosen(save(), goesOn ? waiting : null);
    }

    /** The player told their companion to stop: an order that still waits for the answer is over too. */
    public synchronized void forgetHeld(UUID player) {
        held.remove(player);
    }

    private static boolean recently(Map<UUID, Long> times, UUID player, long nowMs, long spanMs) {
        Long last = times.get(player);
        return last != null && nowMs - last >= 0 && nowMs - last < spanMs;
    }

    /** The question with its buttons. */
    static Component question(boolean nearbyChat) {
        return Component.empty()
                .append(Component.translatable(KEY + "title").withStyle(ChatFormatting.BOLD))
                .append("\n").append(nearbyChat
                        ? Component.translatable(KEY + "ask_nearby", (int) ConversationManager.messagePassingMaxDistance)
                        : Component.translatable(KEY + "ask_named"))
                .append("\n").append(Component.translatable(KEY + "remembers", commandLink()))
                .append("\n").append(buttons(nearbyChat));
    }

    /** What the player's answer means now, with the buttons to change it. */
    public static Component status(@Nullable Choice choice, boolean nearbyChat) {
        MutableComponent text = Component.empty()
                .append(Component.translatable(KEY + "state_" + (choice == null ? "unset" : choice.id())))
                .append("\n");
        return text.append(choice == null ? question(nearbyChat) : buttons(nearbyChat));
    }

    /** Shown right after the player answered. */
    public static Component confirmation(Choice choice) {
        return Component.empty().append(Component.translatable(KEY + "state_" + choice.id()))
                .append(" ").append(Component.translatable(KEY + "change", commandLink()));
    }

    private static Component buttons(boolean nearbyChat) {
        MutableComponent row = Component.empty();
        if (nearbyChat) {
            row.append(button("button_all", Choice.ALL, ChatFormatting.GREEN)).append(" ")
                    .append(button("button_named", Choice.NAMED, ChatFormatting.GREEN));
        } else {
            row.append(button("button_allow", Choice.NAMED, ChatFormatting.GREEN));
        }
        return row.append(" ").append(button("button_off", Choice.OFF, ChatFormatting.RED));
    }

    public static Component notSaved() {
        return Component.translatable(KEY + "not_saved").withStyle(ChatFormatting.YELLOW);
    }

    private static Component button(String key, Choice choice, ChatFormatting color) {
        return Component.literal("[").append(Component.translatable(KEY + key)).append("]")
                .withStyle(style -> style.withColor(color).withBold(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, COMMAND + " " + choice.id())));
    }

    private static Component commandLink() {
        return Component.literal(COMMAND).withStyle(style -> style.withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, COMMAND)));
    }

    private void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (!Files.exists(file)) {
            return;
        }
        try {
            JsonObject players = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonObject("players");
            for (Map.Entry<String, JsonElement> entry : players.entrySet()) {
                JsonObject saved = entry.getValue().getAsJsonObject();
                Choice choice = Choice.byId(saved.get("choice").getAsString());
                if (choice != null) {
                    answers.put(UUID.fromString(entry.getKey()), new Answer(choice,
                            saved.get("about_nearby_chat").getAsBoolean(), saved.get("chosen_at").getAsString()));
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // Unreadable means nobody has said yes: every player is asked again. The old file is kept beside it.
            answers.clear();
            LOGGER.warn("AI chat permissions could not be read ({}); players are asked again",
                    unreadable.getClass().getSimpleName());
            try {
                Files.copy(file, file.resolveSibling(FILE_NAME + ".unreadable"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException notKept) {
                LOGGER.warn("AI chat permissions: no copy of the unreadable file ({})", notKept.getClass().getSimpleName());
            }
        }
    }

    private boolean save() {
        JsonObject players = new JsonObject();
        answers.forEach((player, answer) -> {
            JsonObject saved = new JsonObject();
            saved.addProperty("choice", answer.choice().id());
            saved.addProperty("about_nearby_chat", answer.aboutNearbyChat());
            saved.addProperty("chosen_at", answer.chosenAt());
            players.add(player.toString(), saved);
        });
        JsonObject root = new JsonObject();
        root.addProperty("schema", SCHEMA);
        root.add("players", players);
        try {
            EllieGPSMigrationAtomicFiles.writeAtomically(file, root.toString().getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException | RuntimeException failed) {
            LOGGER.warn("AI chat permissions could not be saved ({})", failed.getClass().getSimpleName());
            try {
                // An older yes left on disk would come back after a restart: better ask everyone again.
                Files.deleteIfExists(file);
            } catch (IOException | RuntimeException kept) {
                LOGGER.warn("AI chat permissions: the older answers stay on disk ({})", kept.getClass().getSimpleName());
            }
            return false;
        }
    }
}
