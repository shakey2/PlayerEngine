package com.player2.playerengine.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.player2.playerengine.MCCommands;
import com.player2.playerengine.automaton.command.defaults.DefaultCommands;
import com.player2.playerengine.chunkloading.CompanionChunkHolds;
import com.player2.playerengine.help.HelpCoverageVerifier;
import com.player2.playerengine.help.HelpRegistry;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.ChunkPos;

/**
 * Who can use which {@code /playerengine} command. The baselines are the executable paths captured on 2026-12-22 from
 * the 1.21.1 command sources before the host rule; a player who is neither host nor operator must still reach exactly
 * those. Argument nodes remain in paths; executable parents are counted as well as terminal leaves.
 * No registration failure is skipped.
 */
public final class CommandAccessSelfTest {
    static final List<String> BASELINE_LEVEL_0 = List.of();
    static final List<String> BASELINE_LEVEL_2 = List.of(
            "playerengine <command>",
            "playerengine capability enrich",
            "playerengine capability enrich <limit>",
            "playerengine capability inspect <kind> <id>",
            "playerengine capability query <text>",
            "playerengine capability rebuild",
            "playerengine capability rebuild force",
            "playerengine capability status",
            "playerengine help",
            "playerengine help <command>",
            "playerengine help <page>",
            "playerengine memory status",
            "playerengine player2 budget hard <value>",
            "playerengine player2 budget joules_hard <value>",
            "playerengine player2 budget joules_refresh <seconds>",
            "playerengine player2 budget joules_soft <value>",
            "playerengine player2 budget reset",
            "playerengine player2 budget soft <value>",
            "playerengine player2 budget status",
            "playerengine player2 budget window <minutes>",
            "playerengine player2 call_by_name <value>",
            "playerengine player2 chain status",
            "playerengine player2 dedicated <value>",
            "playerengine player2 npc_max_spawn <value>",
            "playerengine player2 npc_max_stored_ids <value>",
            "playerengine player2 owner_offline_continue <value>",
            "playerengine player2 payer owner",
            "playerengine player2 payer prompter",
            "playerengine player2 reload",
            "playerengine player2 suggestions list",
            "playerengine player2 suggestions preset <id>",
            "playerengine player2 suggestions status",
            "playerengine player2 suggestions status <player>",
            "playerengine queue clear",
            "playerengine queue clear <player>",
            "playerengine rag audit tail",
            "playerengine rag audit tail <n>",
            "playerengine rag inspect <toolId>",
            "playerengine rag reload",
            "playerengine rag reset_learned",
            "playerengine rag reset_learned --all-owners",
            "playerengine rag reset_learned --all-owners <toolId>",
            "playerengine rag reset_learned <toolId>",
            "playerengine rag reset_learned <toolId> --all-owners",
            "playerengine rag retrieve --category <cat1> --category <cat2> --category <cat3> --category <cat4> --category <cat5> --category <cat6> --category <cat7> --category <cat8> <goal>",
            "playerengine rag retrieve <goal>",
            "playerengine relog",
            "playerengine resolve <item>",
            "playerengine resolve <item> <count>",
            "playerengine tasks tickets adopt <operation-id> confirm <nonce>",
            "playerengine tasks tickets adopt <operation-id> prepare",
            "playerengine tasks tickets cancel <operation-id>",
            "playerengine tasks tickets inspect <operation-id>",
            "playerengine tasks tickets list",
            "playerengine tpto <username>");
    // Without recovery hooks, the observed level-4 tree is identical to level 2.
    static final List<String> BASELINE_LEVEL_4 = BASELINE_LEVEL_2;
    static final List<String> BASELINE_LEVEL_4_WITH_RECOVERY_HOOKS = List.of(
            "playerengine <command>",
            "playerengine capability enrich",
            "playerengine capability enrich <limit>",
            "playerengine capability inspect <kind> <id>",
            "playerengine capability query <text>",
            "playerengine capability rebuild",
            "playerengine capability rebuild force",
            "playerengine capability status",
            "playerengine help",
            "playerengine help <command>",
            "playerengine help <page>",
            "playerengine memory status",
            "playerengine player2 budget hard <value>",
            "playerengine player2 budget joules_hard <value>",
            "playerengine player2 budget joules_refresh <seconds>",
            "playerengine player2 budget joules_soft <value>",
            "playerengine player2 budget reset",
            "playerengine player2 budget soft <value>",
            "playerengine player2 budget status",
            "playerengine player2 budget window <minutes>",
            "playerengine player2 call_by_name <value>",
            "playerengine player2 chain status",
            "playerengine player2 dedicated <value>",
            "playerengine player2 npc_max_spawn <value>",
            "playerengine player2 npc_max_stored_ids <value>",
            "playerengine player2 owner_offline_continue <value>",
            "playerengine player2 payer owner",
            "playerengine player2 payer prompter",
            "playerengine player2 reload",
            "playerengine player2 suggestions list",
            "playerengine player2 suggestions preset <id>",
            "playerengine player2 suggestions status",
            "playerengine player2 suggestions status <player>",
            "playerengine queue clear",
            "playerengine queue clear <player>",
            "playerengine rag audit tail",
            "playerengine rag audit tail <n>",
            "playerengine rag inspect <toolId>",
            "playerengine rag reload",
            "playerengine rag reset_learned",
            "playerengine rag reset_learned --all-owners",
            "playerengine rag reset_learned --all-owners <toolId>",
            "playerengine rag reset_learned <toolId>",
            "playerengine rag reset_learned <toolId> --all-owners",
            "playerengine rag retrieve --category <cat1> --category <cat2> --category <cat3> --category <cat4> --category <cat5> --category <cat6> --category <cat7> --category <cat8> <goal>",
            "playerengine rag retrieve <goal>",
            "playerengine relog",
            "playerengine resolve <item>",
            "playerengine resolve <item> <count>",
            "playerengine tasks recovery-test <scenario> confirm <nonce>",
            "playerengine tasks recovery-test <scenario> prepare",
            "playerengine tasks tickets adopt <operation-id> confirm <nonce>",
            "playerengine tasks tickets adopt <operation-id> prepare",
            "playerengine tasks tickets cancel <operation-id>",
            "playerengine tasks tickets inspect <operation-id>",
            "playerengine tasks tickets list",
            "playerengine tpto <username>");

    /** The only new leaves; whoever passes the root reaches them. */
    static final List<String> CHUNKS = List.of(
            "playerengine chunks clear <chunkX> <chunkZ>",
            "playerengine chunks clear all",
            "playerengine chunks list");

    private CommandAccessSelfTest() {}

    public static void main(String[] args) throws Exception {
        CommandAccessTestHarness.bootstrap();
        String key = RecoveryCommandPolicy.TEST_HOOKS_PROPERTY;
        String previous = System.getProperty(key);
        AssertionError failures = new AssertionError("Command access baselines");
        // Registration reads the production property. Restore it even if partial registration or a case fails.
        try {
            for (boolean hooks : new boolean[]{false, true}) {
                System.setProperty(key, Boolean.toString(hooks));
                try {
                    verifyTree(hooks);
                } catch (AssertionError failure) {
                    failures.addSuppressed(failure);
                }
            }
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
        if (failures.getSuppressed().length != 0) throw failures;
        playerOverload();
        ticketActors();
        chunksCommands();
        clearKeepsThePendingSave();
        chunksPerDimensionAndHolds();
        chunksClearHelpIsRequired();
        BudgetLimitChangeSelfTest.runAll();
        PlayerLineLanguagesSelfTest.runAll();
        System.out.println("CommandAccessSelfTest: passed");
    }

    static CommandDispatcher<CommandSourceStack> mergedTree() {
        HelpRegistry.clear("playerengine"); // entries of an earlier tree with other recovery hooks
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        DefaultCommands.register(dispatcher);
        MCCommands.registerFromDispatch(dispatcher);
        return dispatcher;
    }

    private static void verifyTree(boolean hooks) throws Exception {
        CommandDispatcher<CommandSourceStack> dispatcher = mergedTree();
        AssertionError failures = new AssertionError("Command access, recovery hooks=" + hooks);
        for (var source : CommandAccessTestHarness.sources(dispatcher)) {
            try {
                List<String> reached = CommandAccessTestHarness.reachable(dispatcher, source.source());
                System.out.printf("  hooks %s, %s: %d paths, baseline level %d has %d%n", hooks ? "on" : "off",
                        source.name(), reached.size(), source.baselineLevel(), baseline(source.baselineLevel(), hooks).size());
                CommandAccessTestHarness.assertPaths(source.name(), expected(source.baselineLevel(), hooks), reached);
                CommandAccessTestHarness.assertHelp("playerengine", source, reached);
            } catch (AssertionError failure) {
                failures.addSuppressed(failure);
            }
        }
        if (failures.getSuppressed().length != 0) throw failures;
    }

    private static List<String> expected(int level, boolean hooks) {
        TreeSet<String> paths = new TreeSet<>(baseline(level, hooks));
        if (level >= 2) paths.addAll(CHUNKS);
        return List.copyOf(paths);
    }

    static List<String> baseline(int level, boolean hooks) {
        return switch (level) {
            case 0 -> BASELINE_LEVEL_0;
            case 2 -> BASELINE_LEVEL_2;
            case 4 -> hooks ? BASELINE_LEVEL_4_WITH_RECOVERY_HOOKS : BASELINE_LEVEL_4;
            default -> throw new IllegalArgumentException("No recorded baseline for level " + level);
        };
    }

    /** The rule for code that has a player: the join handler and the hub's {@code canManageGlobal}. */
    private static void playerOverload() throws Exception {
        for (var source : CommandAccessTestHarness.sources(mergedTree())) {
            var player = source.source().getPlayer();
            if (player == null) continue;
            check(HostOrOperator.allows(source.server(), player, 2) == source.baselineLevel() >= 2,
                    "player overload for " + source.name());
            // Without a server, or without a player, only the level is left.
            check(HostOrOperator.allows(null, player, 2) == (source.baselineLevel() >= 2 && !source.host()),
                    "player overload without a server for " + source.name());
        }
        check(!HostOrOperator.allows(null, null, 2), "no player, no permission");
        var lan = CommandAccessTestHarness.server(false, true, null);
        var nobody = new CommandAccessTestHarness.CapturingStack(lan, null, 0, "Nobody");
        check(!HostOrOperator.allows(nobody, 2) && !HostOrOperator.onlyAsHost(nobody, 2),
                "a level-0 source without a player isn't the host");
    }

    private static void ticketActors() throws Exception {
        for (var source : CommandAccessTestHarness.sources(mergedTree())) {
            var actor = ChainTicketCommands.actor(source.source());
            check(actor != null, "ticket actor for " + source.name());
            check(actor.permissionLevel() == (source.baselineLevel() == 4 ? 4 : 0),
                    "ticket actor level for " + source.name() + ": " + actor.permissionLevel());
        }
    }

    /** The commands themselves, run by a host without cheats on vanilla's list. */
    private static void chunksCommands() throws Exception {
        var dispatcher = mergedTree();
        var server = CommandAccessTestHarness.server(false, false, dispatcher);
        var host = CommandAccessTestHarness.hostCase("singleplayer host", server).source();

        check(run(dispatcher, host, "list", 1).equals(List.of("command.playerengine.chunks.list_none")), "empty list");
        for (int i = 0; i < 103; i++) server.world.forced.add(ChunkPos.asLong(i - 50, -7));
        var lines = run(dispatcher, host, "list", 1);
        check(lines.equals(List.of("command.playerengine.chunks.list_header", "command.playerengine.chunks.list_dimension",
                "command.playerengine.chunks.list_forced", "command.playerengine.chunks.list_origin_unknown")),
                "forced chunks are listed: " + lines);
        Component forced = host.messages.get(2);
        var arguments = ((TranslatableContents) forced.getContents()).getArgs();
        String positions = (String) arguments[1];
        check(arguments[0].equals(103) && positions.startsWith("[-50, -7] [-49, -7]") && positions.endsWith("[49, -7]")
                && positions.split("] ").length == 100, "100 positions and the total: " + positions);
        check(forced.getSiblings().stream().anyMatch(
                more -> "command.playerengine.chunks.list_more".equals(CommandAccessTestHarness.key(more))), "the rest is counted");

        check(run(dispatcher, host, "clear -50 -7", 1).equals(List.of("command.playerengine.chunks.cleared")), "one cleared");
        check(run(dispatcher, host, "clear -50 -7", 0).equals(List.of("command.playerengine.chunks.not_forced")), "not forced");
        check(server.world.forced.size() == 102, "only one chunk was removed");
        check(run(dispatcher, host, "clear all", 102).equals(List.of("command.playerengine.chunks.cleared_all")), "all cleared");
        check(server.world.forced.isEmpty(), "nothing is forced any more");
        check(run(dispatcher, host, "clear all", 0).equals(List.of("command.playerengine.chunks.cleared_all")), "none left");
    }

    /** Vanilla's setChunkForced unmarks the list when nothing changed, which would lose an earlier removal. */
    private static void clearKeepsThePendingSave() throws Exception {
        var dispatcher = mergedTree();
        var server = CommandAccessTestHarness.server(false, false, dispatcher);
        var host = CommandAccessTestHarness.hostCase("singleplayer host", server).source();
        server.world.forced.add(ChunkPos.asLong(3, 4));
        check(!server.world.saved.isDirty(), "nothing to save yet");
        run(dispatcher, host, "clear 3 4", 1);
        check(server.world.saved.isDirty(), "a removal is marked for saving");
        check(run(dispatcher, host, "clear 5 6", 0).equals(List.of("command.playerengine.chunks.not_forced")), "not forced");
        check(server.world.saved.isDirty(), "clearing a chunk that isn't forced keeps the earlier removal marked for saving");
        run(dispatcher, host, "clear all", 0);
        check(server.world.saved.isDirty(), "clearing an empty list keeps the earlier removal marked for saving");
    }

    /** Two dimensions with held and forced chunks, one chunk in both groups, and the same coordinates in both lists. */
    private static void chunksPerDimensionAndHolds() throws Exception {
        var dispatcher = mergedTree();
        var server = CommandAccessTestHarness.server(false, false, dispatcher);
        var world = server.world;
        var nether = server.nether;
        var host = CommandAccessTestHarness.hostCase("singleplayer host", server).source();
        var hostInNether = new CommandAccessTestHarness.CapturingStack(server, host.getPlayer(), 0,
                CommandAccessTestHarness.HOST, nether);
        try {
            CommandAccessTestHarness.hold(server, List.of(
                    CommandAccessTestHarness.companion("first", world, 0, 0),
                    CommandAccessTestHarness.companion("second", world, 100, 0),
                    CommandAccessTestHarness.companion("third", nether, 40, 40)));
            Set<ChunkPos> worldHeld = Set.copyOf(world.chunks.tickets);
            Set<ChunkPos> netherHeld = Set.copyOf(nether.chunks.tickets);
            check(worldHeld.size() == 128 && netherHeld.size() == 64, "held: " + worldHeld.size() + ", " + netherHeld.size());
            check(worldHeld.contains(new ChunkPos(0, 0)) && netherHeld.contains(new ChunkPos(40, 40))
                    && !netherHeld.contains(new ChunkPos(0, 0)), "the companions' own chunks are held");
            force(world, 0, 0, 200, 200);
            force(nether, 0, 0, 40, 40, 7, 7);
            assertList(dispatcher, host, server, worldHeld, positions(0, 0, 200, 200), netherHeld, positions(0, 0, 40, 40, 7, 7));

            // [0, 0] is forced in both dimensions, [40, 40] is also held, [41, 40] is only held.
            check(run(dispatcher, hostInNether, "clear 0 0", 1).equals(List.of("command.playerengine.chunks.cleared")), "nether");
            check(run(dispatcher, hostInNether, "clear 40 40", 1).equals(List.of("command.playerengine.chunks.cleared")), "in both groups");
            check(run(dispatcher, hostInNether, "clear 41 40", 0).equals(List.of("command.playerengine.chunks.not_forced")), "only held");
            check(nether.saved.isDirty() && !world.saved.isDirty(), "only the nether's list changed");
            assertList(dispatcher, hostInNether, server, worldHeld, positions(0, 0, 200, 200), netherHeld, positions(7, 7));

            check(run(dispatcher, host, "clear all", 2).equals(List.of("command.playerengine.chunks.cleared_all")), "overworld");
            assertList(dispatcher, host, server, worldHeld, Set.of(), netherHeld, positions(7, 7));
            check(run(dispatcher, hostInNether, "clear all", 1).equals(List.of("command.playerengine.chunks.cleared_all")), "nether");
            assertList(dispatcher, host, server, worldHeld, Set.of(), netherHeld, Set.of());
        } finally {
            CompanionChunkHolds.serverStopping(server);
        }
    }

    /** Checks every line of {@code chunks list}, and that the companions' tickets are still the ones given. */
    private static void assertList(CommandDispatcher<CommandSourceStack> dispatcher,
            CommandAccessTestHarness.CapturingStack source, CommandAccessTestHarness.TestServer server,
            Set<ChunkPos> worldHeld, Set<ChunkPos> worldForced, Set<ChunkPos> netherHeld, Set<ChunkPos> netherForced) throws Exception {
        check(server.world.chunks.tickets.equals(worldHeld) && server.nether.chunks.tickets.equals(netherHeld),
                "the companions' tickets are unchanged");
        run(dispatcher, source, "list", 1);
        var lines = source.messages.iterator();
        expectLine(lines.next(), "list_header");
        expectLine(lines.next(), "list_dimension", "minecraft:overworld");
        expectGroup(lines.next(), "list_held", worldHeld);
        if (!worldForced.isEmpty()) expectGroup(lines.next(), "list_forced", worldForced);
        expectLine(lines.next(), "list_dimension", "minecraft:the_nether");
        expectGroup(lines.next(), "list_held", netherHeld);
        if (!netherForced.isEmpty()) expectGroup(lines.next(), "list_forced", netherForced);
        if (!worldForced.isEmpty() || !netherForced.isEmpty()) expectLine(lines.next(), "list_origin_unknown");
        check(!lines.hasNext(), "no further line");
    }

    private static Object[] expectLine(Component line, String key, Object... arguments) {
        check(("command.playerengine.chunks." + key).equals(CommandAccessTestHarness.key(line)),
                "expected " + key + ", got " + CommandAccessTestHarness.key(line));
        Object[] actual = ((TranslatableContents) line.getContents()).getArgs();
        check(arguments.length == 0 || Arrays.equals(arguments, actual), key + " says " + Arrays.toString(actual));
        return actual;
    }

    private static void expectGroup(Component line, String key, Set<ChunkPos> chunks) {
        Object[] arguments = expectLine(line, key);
        Set<String> expected = chunks.stream().map(ChunkPos::toString).collect(Collectors.toSet());
        List<String> listed = List.of(((String) arguments[1]).split("(?<=]) "));
        check(arguments[0].equals(chunks.size()) && listed.size() == Math.min(100, chunks.size())
                && new HashSet<>(listed).size() == listed.size() && expected.containsAll(listed),
                key + " with " + chunks.size() + " chunks says " + Arrays.toString(arguments));
        check(line.getSiblings().isEmpty() == (chunks.size() <= 100), key + " counts the rest");
    }

    private static void force(CommandAccessTestHarness.TestLevel level, int... coordinates) {
        positions(coordinates).forEach(chunk -> level.forced.add(chunk.toLong()));
    }

    private static Set<ChunkPos> positions(int... coordinates) {
        Set<ChunkPos> result = new HashSet<>();
        for (int i = 0; i < coordinates.length; i += 2) result.add(new ChunkPos(coordinates[i], coordinates[i + 1]));
        return result;
    }

    /** "chunks clear <x> <z>" ends two arguments below its literal, so the verifier must require its entry by name. */
    private static void chunksClearHelpIsRequired() {
        var dispatcher = mergedTree();
        var entries = HelpRegistry.entriesFor("playerengine");
        check(HelpCoverageVerifier.collectMisses(dispatcher).isEmpty(), "the complete tree has no help miss");
        try {
            HelpRegistry.clear("playerengine");
            entries.stream().filter(entry -> !entry.path().equals("chunks clear")).forEach(HelpRegistry::register);
            var misses = HelpCoverageVerifier.collectMisses(dispatcher);
            check(misses.equals(List.of("playerengine chunks clear")), "only the removed help entry is a miss: " + misses);
        } finally {
            HelpRegistry.clear("playerengine");
            entries.forEach(HelpRegistry::register);
        }
        check(HelpRegistry.entriesFor("playerengine").equals(entries)
                && HelpCoverageVerifier.collectMisses(dispatcher).isEmpty(), "the help entry is restored");
    }

    private static List<String> run(CommandDispatcher<CommandSourceStack> dispatcher,
            CommandAccessTestHarness.CapturingStack source, String command, int expectedResult) throws Exception {
        source.messages.clear();
        int result = dispatcher.execute("playerengine chunks " + command, source);
        check(result == expectedResult, "chunks " + command + " returned " + result);
        return source.messages.stream().map(CommandAccessTestHarness::key).toList();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("Command access: " + message);
    }
}

