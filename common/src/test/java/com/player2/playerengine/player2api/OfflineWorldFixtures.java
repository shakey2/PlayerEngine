package com.player2.playerengine.player2api;

import com.mojang.authlib.GameProfile;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import sun.misc.Unsafe;

/**
 * Offline stand-ins for a dedicated server with online players, and a log listener. The game objects are allocated
 * without their constructors: only the world path, the player list and a player's name, UUID and server work.
 * Call after {@link RoutingSelfTestSupport#bootstrap()}.
 */
public final class OfflineWorldFixtures {

    private OfflineWorldFixtures() {
    }

    /** A dedicated server whose world folder is {@code worldRoot} and whose player list is {@code online}. */
    public static MinecraftServer server(Path worldRoot, List<ServerPlayer> online) {
        LevelStorageSource.LevelStorageAccess storage = allocate(LevelStorageSource.LevelStorageAccess.class);
        set(LevelStorageSource.LevelStorageAccess.class, storage, "levelDirectory",
                new LevelStorageSource.LevelDirectory(worldRoot));
        set(LevelStorageSource.LevelStorageAccess.class, storage, "resources", new HashMap<>());

        DedicatedPlayerList playerList = allocate(DedicatedPlayerList.class);
        set(PlayerList.class, playerList, "players", online);

        DedicatedServer server = allocate(DedicatedServer.class);
        set(MinecraftServer.class, server, "storageSource", storage);
        set(MinecraftServer.class, server, "playerList", playerList);
        if (!server.getWorldPath(LevelResource.ROOT).normalize().equals(worldRoot.normalize())) {
            throw new AssertionError("fixture: the server's world path is not the test world");
        }
        return server;
    }

    /** An online player on {@code server} ({@code null}: a player with a name and UUID only). */
    public static ServerPlayer player(MinecraftServer server, UUID uuid, String name) {
        ServerPlayer player = allocate(ServerPlayer.class);
        player.setUUID(uuid);
        set(Player.class, player, "gameProfile", new GameProfile(uuid, name));
        if (server != null) {
            ServerLevel level = allocate(ServerLevel.class);
            set(ServerLevel.class, level, "server", server);
            set(Entity.class, player, "level", level);
        }
        return player;
    }

    /** The translatable lines {@code /playerengine player2 suggestions status <player>} prints for {@code target}. */
    public static List<TranslatableContents> suggestionStatus(MinecraftServer server, ServerPlayer target) {
        RoutingSelfTestSupport.CapturingSource out = new RoutingSelfTestSupport.CapturingSource();
        CommandSourceStack stack = new CommandSourceStack(out, Vec3.ZERO, Vec2.ZERO, null, 2, "selftest",
                Component.literal("selftest"), server, null);
        SuggestionCommands.status(stack, target);
        List<TranslatableContents> lines = new ArrayList<>();
        for (Component message : out.messages()) {
            if (message.getContents() instanceof TranslatableContents translatable) {
                lines.add(translatable);
            }
        }
        return lines;
    }

    /** Everything the named loggers write, down to DEBUG, until closed. */
    public static final class LogCapture implements AutoCloseable {
        /** One written line: its level and formatted text. */
        public record Line(Level level, String text) {
        }

        private final List<Line> lines = new ArrayList<>();
        private final List<org.apache.logging.log4j.core.Logger> loggers = new ArrayList<>();
        private final AbstractAppender appender =
                new AbstractAppender("selftest-capture", null, null, false, Property.EMPTY_ARRAY) {
                    @Override
                    public void append(LogEvent event) {
                        synchronized (lines) {
                            lines.add(new Line(event.getLevel(), event.getMessage().getFormattedMessage()));
                        }
                    }
                };

        public LogCapture(Class<?>... sources) {
            appender.start();
            for (Class<?> source : Arrays.asList(sources)) {
                Configurator.setLevel(source.getName(), Level.DEBUG);
                org.apache.logging.log4j.core.Logger logger =
                        (org.apache.logging.log4j.core.Logger) LogManager.getLogger(source.getName());
                logger.addAppender(appender);
                loggers.add(logger);
            }
        }

        /** The lines written since the last call. */
        public List<Line> drain() {
            synchronized (lines) {
                List<Line> out = new ArrayList<>(lines);
                lines.clear();
                return out;
            }
        }

        @Override
        public void close() {
            loggers.forEach(logger -> logger.removeAppender(appender));
            appender.stop();
        }
    }

    private static <T> T allocate(Class<T> type) {
        try {
            return type.cast(unsafe().allocateInstance(type));
        } catch (InstantiationException e) {
            throw new AssertionError("fixture allocation failed for " + type.getSimpleName(), e);
        }
    }

    private static void set(Class<?> owner, Object target, String name, Object value) {
        try {
            Field field = owner.getDeclaredField(name);
            unsafe().putObject(target, unsafe().objectFieldOffset(field), value);
        } catch (NoSuchFieldException e) {
            throw new AssertionError("fixture field missing: " + owner.getSimpleName() + "." + name, e);
        }
    }

    private static Unsafe unsafe() {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Unsafe is not available", e);
        }
    }
}
