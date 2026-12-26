package com.player2.playerengine.commands;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.player2.playerengine.chunkloading.ChunkHoldLedger;
import com.player2.playerengine.chunkloading.CompanionChunkHolds;
import com.player2.playerengine.chunkloading.CompanionChunkSettings;
import com.player2.playerengine.chunkloading.TicketClock;
import com.player2.playerengine.help.HelpEntry;
import com.player2.playerengine.help.HelpRegistry;
import com.player2.playerengine.help.HelpRenderer;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.SystemReport;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.debugchart.SampleLogger;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ForcedChunksSavedData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** Offline command contexts only: constructors never start a server, world, or connection. */
final class CommandAccessTestHarness {
    static final String HOST = "WorldHost";

    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** {@code baselineLevel}: whose recorded tree the source must reach. The host reaches level 4 without cheats. */
    record SourceCase(String name, CapturingStack source, int baselineLevel, boolean host) {
        TestServer server() { return (TestServer) source.getServer(); }
    }

    static List<SourceCase> sources(CommandDispatcher<CommandSourceStack> dispatcher) throws Exception {
        TestServer singleplayer = server(false, false, dispatcher);
        TestServer lan = server(false, true, dispatcher);
        TestServer dedicated = server(true, false, dispatcher);
        return List.of(
                hostCase("singleplayer host", singleplayer),
                hostCase("LAN host (two players)", lan),
                playerCase("LAN guest", lan, "Guest", 0),
                playerCase("dedicated non-operator", dedicated, "Guest", 0),
                playerCase("dedicated named like host", dedicated, HOST, 0),
                playerCase("operator level 2", dedicated, "Operator", 2),
                playerCase("operator level 4", dedicated, "Operator4", 4),
                new SourceCase("console level 4", dedicated.console, 4, false));
    }

    static TestServer server(boolean dedicated, boolean published,
            CommandDispatcher<CommandSourceStack> dispatcher) throws Exception {
        TestServer server = allocate(TestServer.class);
        server.dedicated = dedicated;
        server.published = published;
        server.commands = allocate(TestCommands.class);
        server.commands.dispatcher = dispatcher;
        server.world = level(server, Level.OVERWORLD);
        server.nether = level(server, Level.NETHER);
        server.players = allocate(TestPlayers.class);
        List<ServerPlayer> online = new ArrayList<>();
        online.add(player(server, HOST, 0));
        if (published) online.add(player(server, "Guest", 0));
        server.players.online = List.copyOf(online);
        server.console = new CapturingStack(server, null, 4, "Server");
        return server;
    }

    private static TestLevel level(TestServer server, ResourceKey<Level> dimension) throws Exception {
        TestLevel level = allocate(TestLevel.class);
        level.server = server;
        level.key = dimension;
        level.saved = new ForcedChunksSavedData();
        level.forced = level.saved.getChunks();
        level.chunks = allocate(TestChunkSource.class);
        level.chunks.storage = new DimensionDataStorage(null, null, null);
        level.chunks.storage.set("chunks", level.saved); // the name ServerLevel uses; nothing is read from disk
        level.chunks.tickets = new HashSet<>();
        return level;
    }

    /** One companion with range 5 at this chunk. */
    static ChunkHoldLedger.Subject companion(String name, TestLevel level, int x, int z) {
        return new ChunkHoldLedger.Subject(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)), new UUID(0, 1),
                name, level, new Object(), new Object(), x, z, 5, true, ChunkHoldLedger.Presence.LIVE,
                CompanionChunkSettings.UNSET);
    }

    /**
     * Lets these companions take their holds through the server's real manager and ledger. Only the registry scan is
     * skipped, which needs live entities. No chunk ever gets ready here, so each companion stops at the ledger's limit
     * of pending chunks. End with {@code CompanionChunkHolds.serverStopping}.
     */
    static void hold(TestServer server, List<ChunkHoldLedger.Subject> companions) throws Exception {
        Field managers = CompanionChunkHolds.class.getDeclaredField("MANAGERS");
        managers.setAccessible(true);
        Constructor<?> constructor = Class.forName(CompanionChunkHolds.class.getName() + "$Manager")
                .getDeclaredConstructor(MinecraftServer.class);
        constructor.setAccessible(true);
        Object manager = constructor.newInstance(server);
        @SuppressWarnings("unchecked")
        Map<MinecraftServer, Object> byServer = (Map<MinecraftServer, Object>) managers.get(null);
        byServer.put(server, manager);
        Field field = manager.getClass().getDeclaredField("ledger");
        field.setAccessible(true);
        ChunkHoldLedger ledger = (ChunkHoldLedger) field.get(manager);
        for (int tick = 1; tick <= 10; tick++) {
            for (TestLevel level : server.levels()) level.chunks.clock++;
            ledger.tick(tick, companions);
        }
    }

    /** Cheats off: the host's own permission level is 0. */
    static SourceCase hostCase(String label, TestServer server) throws Exception {
        return new SourceCase(label, playerCase(label, server, HOST, 0).source(), 4, true);
    }

    static SourceCase playerCase(String label, TestServer server, String name, int level) throws Exception {
        TestPlayer player = player(server, name, level);
        return new SourceCase(label, new CapturingStack(server, player, level, name), level, false);
    }

    private static TestPlayer player(TestServer server, String name, int permission) throws Exception {
        TestPlayer player = allocate(TestPlayer.class);
        player.profile = new GameProfile(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)), name);
        player.permission = permission;
        player.messages = new ArrayList<>();
        player.world = server.world;
        return player;
    }

    /** Count executable nodes, including executable parents; keep argument names in each canonical path. */
    static List<String> reachable(CommandDispatcher<CommandSourceStack> dispatcher, CommandSourceStack source) {
        TreeSet<String> result = new TreeSet<>();
        walk(dispatcher.getRoot(), source, "", true, result);
        return List.copyOf(result);
    }

    private static void walk(CommandNode<CommandSourceStack> node, CommandSourceStack source,
            String parentPath, boolean ancestorsAllow, TreeSet<String> result) {
        // AND every ancestor requirement, rather than testing a leaf in isolation.
        boolean allowed = ancestorsAllow && node.canUse(source);
        String token = node instanceof ArgumentCommandNode<?, ?> ? "<" + node.getName() + ">" : node.getName();
        String path = token.isEmpty() ? parentPath : parentPath.isEmpty() ? token : parentPath + " " + token;
        if (allowed && node.getCommand() != null) result.add(path);
        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            walk(child, source, path, allowed, result);
        }
    }

    static void assertPaths(String label, List<String> expected, List<String> actual) {
        if (expected.equals(actual)) return;
        TreeSet<String> missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        TreeSet<String> unexpected = new TreeSet<>(actual);
        unexpected.removeAll(expected);
        throw new AssertionError(label + ": expected=" + expected.size() + ", actual=" + actual.size()
                + ", missing=" + missing.stream().limit(12).toList()
                + ", unexpected=" + unexpected.stream().limit(12).toList());
    }

    /**
     * {@code HelpRenderer.index} over all its pages must list exactly the entries whose command the walk reached, and
     * the host line first, for a host only.
     */
    static void assertHelp(String root, SourceCase source, List<String> reached) {
        TreeSet<String> expected = new TreeSet<>();
        for (String path : reached) {
            // Arguments aren't part of an entry's path; the --category chain is documented by its "rag retrieve".
            String command = path.substring(root.length()).replaceAll("<[^>]*>|--category", " ").trim().replaceAll(" +", " ");
            if (!command.isEmpty()) expected.add(command); // empty: the undocumented <command> relay
        }
        java.util.Map<String, String> pathByUsage = new java.util.HashMap<>();
        for (HelpEntry entry : HelpRegistry.entriesFor(root)) {
            if (pathByUsage.put(entry.usage(), entry.path()) != null) {
                throw new AssertionError("two help entries share the usage " + entry.usage());
            }
        }
        TreeSet<String> listed = new TreeSet<>();
        int pages = Math.max(1, (pathByUsage.size() + HelpRenderer.PAGE_SIZE - 1) / HelpRenderer.PAGE_SIZE);
        for (int page = 1; page <= pages; page++) {
            source.source().messages.clear();
            HelpRenderer.index(root, page, source.source());
            List<Component> lines = source.source().messages;
            long hostLines = lines.stream().filter(line -> "help.playerengine.host_access".equals(key(line))).count();
            if (hostLines != (source.host() ? 1 : 0)
                    || source.host() && !"help.playerengine.host_access".equals(key(lines.get(0)))) {
                throw new AssertionError(source.name() + ": " + hostLines + " host lines on page " + page + " of " + root);
            }
            for (Component line : lines) {
                if (line.getContents() instanceof PlainTextContents text && pathByUsage.containsKey(text.text())) {
                    listed.add(pathByUsage.get(text.text()));
                }
            }
        }
        source.source().messages.clear();
        assertPaths(source.name() + " help for " + root, List.copyOf(expected), List.copyOf(listed));
    }

    /** The translation key of a message, or null for other content. */
    static String key(Component message) {
        return message.getContents() instanceof TranslatableContents text ? text.getKey() : null;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    }

    /** Keeps every message, so that a test can read refusals and help lines. */
    static final class CapturingStack extends CommandSourceStack {
        final List<Component> messages = new ArrayList<>();
        CapturingStack(TestServer server, TestPlayer player, int permission, String name) {
            this(server, player, permission, name, server.world);
        }
        CapturingStack(TestServer server, ServerPlayer player, int permission, String name, TestLevel level) {
            super(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, permission, name,
                    Component.literal(name), server, player);
        }
        @Override public void sendSuccess(Supplier<Component> message, boolean broadcast) { messages.add(message.get()); }
        @Override public void sendFailure(Component message) { messages.add(message); }
        @Override public void sendSystemMessage(Component message) { messages.add(message); }
    }

    static final class TestPlayer extends ServerPlayer {
        GameProfile profile;
        List<Component> messages;
        int permission;
        TestLevel world;
        private TestPlayer() { super(null, null, null, null); }
        @Override protected int getPermissionLevel() { return permission; }
        @Override public GameProfile getGameProfile() { return profile; }
        @Override public UUID getUUID() { return profile.getId(); }
        @Override public void sendSystemMessage(Component message) { messages.add(message); }
        @Override public ServerLevel serverLevel() { return world; }
        @Override public ServerLevel level() { return world; }
    }

    static final class TestLevel extends ServerLevel {
        TestServer server;
        ResourceKey<Level> key;
        ForcedChunksSavedData saved;
        LongSet forced;
        TestChunkSource chunks;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
        @Override public ResourceKey<Level> dimension() { return key; }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        // Vanilla's own code reads and changes the saved list, and marks it for saving.
        @Override public boolean setChunkForced(int x, int z, boolean add) {
            if (add) throw new AssertionError("No command may force a chunk");
            return super.setChunkForced(x, z, false);
        }
    }

    /** Vanilla's saved data, and a record of the companion tickets in place of the distance manager. */
    static final class TestChunkSource extends ServerChunkCache implements TicketClock {
        DimensionDataStorage storage;
        Set<ChunkPos> tickets;
        long clock;
        private TestChunkSource() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public long playerengine$ticketClock() { return clock; }
        @Override public DimensionDataStorage getDataStorage() { return storage; }
        @Override public void updateChunkForced(ChunkPos pos, boolean add) { }
        @Override public <T> void addRegionTicket(TicketType<T> type, ChunkPos pos, int distance, T value) { tickets.add(pos); }
        @Override public <T> void removeRegionTicket(TicketType<T> type, ChunkPos pos, int distance, T value) { tickets.remove(pos); }
    }

    static final class TestCommands extends Commands {
        CommandDispatcher<CommandSourceStack> dispatcher;
        private TestCommands() { super(null, null); }
        @Override public CommandDispatcher<CommandSourceStack> getDispatcher() { return dispatcher; }
    }

    static final class TestPlayers extends PlayerList {
        List<ServerPlayer> online;
        private TestPlayers() { super(null, null, null, 2); }
        @Override public List<ServerPlayer> getPlayers() { return online; }
        @Override public ServerPlayer getPlayer(UUID id) {
            return online.stream().filter(player -> player.getUUID().equals(id)).findFirst().orElse(null);
        }
        @Override public int getPlayerCount() { return online.size(); }
    }

    static final class TestServer extends MinecraftServer {
        boolean dedicated;
        boolean published;
        TestCommands commands;
        TestLevel world;
        TestLevel nether;
        TestPlayers players;
        CapturingStack console;
        Path worldRoot;
        private TestServer() { super(null, null, null, null, null, null, null, null); }
        @Override public boolean isDedicatedServer() { return dedicated; }
        @Override public Iterable<ServerLevel> getAllLevels() { return List.of(world, nether); }
        List<TestLevel> levels() { return List.of(world, nether); }
        // Same name comparison as IntegratedServer; DedicatedServer always answers false.
        @Override public boolean isSingleplayerOwner(GameProfile profile) {
            return !dedicated && profile != null && HOST.equalsIgnoreCase(profile.getName());
        }
        @Override public boolean isPublished() { return published; }
        @Override public Path getWorldPath(LevelResource resource) { return worldRoot; }
        @Override public CommandSourceStack createCommandSourceStack() { return console; }
        @Override public Commands getCommands() { return commands; }
        @Override public PlayerList getPlayerList() { return players; }
        @Override public int getPlayerCount() { return players.getPlayerCount(); }
        @Override protected boolean initServer() { throw new AssertionError("No live server"); }
        @Override public int getOperatorUserPermissionLevel() { return 4; }
        @Override public int getFunctionCompilationLevel() { return 2; }
        @Override public boolean shouldRconBroadcast() { return false; }
        @Override protected SampleLogger getTickTimeLogger() { return null; }
        @Override public boolean isTickTimeLoggingEnabled() { return false; }
        @Override public SystemReport fillServerSystemReport(SystemReport report) { return report; }
        @Override public int getRateLimitPacketsPerSecond() { return 0; }
        @Override public boolean isEpollEnabled() { return false; }
        @Override public boolean isCommandBlockEnabled() { return false; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}

