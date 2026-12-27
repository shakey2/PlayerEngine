package com.player2.playerengine.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.BudgetLimitChange;
import com.player2.playerengine.player2api.BudgetLimitChange.Result;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.player2api.PlayerBudgetConfigHolder;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.PlayerBudgetConfig;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Which spending limits can be saved, in {@code server_player2.json} and in a player's {@code player-budget.json}: no
 * saved limit is ever lost or switched off, and a save that fails says so.
 */
final class BudgetLimitChangeSelfTest {
    private static final String ERROR = "message.playerengine.budget.error.";

    static void runAll() {
        rule();
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::serverFileKeepsEveryPair);
        for (boolean shared : new boolean[]{true, false}) {
            RoutingSelfTestSupport.withIsolatedRoot(() -> commands(new Store(shared)));
            RoutingSelfTestSupport.withIsolatedRoot(() -> earlierPairs(new Store(shared)));
            RoutingSelfTestSupport.withIsolatedRoot(() -> failedSave(new Store(shared)));
        }
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::damagedPlayerFile);
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::unreadablePlayerFile);
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::readableAgainDuringChange);
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::valuesOutOfRange);
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::failedReload);
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::vanishedServerFile);
        RoutingSelfTestSupport.withIsolatedRoot(BudgetLimitChangeSelfTest::firstStart);
        for (boolean shared : new boolean[]{true, false}) {
            RoutingSelfTestSupport.withIsolatedRoot(() -> windows(new Store(shared)));
        }
        System.out.println("CommandAccessSelfTest: spending limits passed");
    }

    /** The commands against one of the two files, with an operator on a dedicated server. */
    private static final class Store {
        final boolean shared;
        final CommandDispatcher<CommandSourceStack> dispatcher = CommandAccessSelfTest.mergedTree();
        final CommandAccessTestHarness.TestServer server;
        final CommandAccessTestHarness.CapturingStack source;
        final CommandAccessTestHarness.TestPlayer player;
        final Path file;
        final Supplier<BudgetThresholds> limits;

        Store(boolean shared) throws Exception {
            this.shared = shared;
            server = CommandAccessTestHarness.server(true, false, dispatcher);
            server.worldRoot = RoutingSelfTestSupport.root().resolve("world");
            source = CommandAccessTestHarness.playerCase("operator", server, "Operator", 2).source();
            player = (CommandAccessTestHarness.TestPlayer) source.getPlayer();
            server.players.online = List.of(player);
            UUID id = player.getUUID();
            PlayerBudgetConfigHolder.invalidate(id); // the cache is per player, not per world
            file = shared ? RoutingSelfTestSupport.serverConfigPath() : Player2NpcPersistencePaths.playerBudgetFile(server, id);
            limits = shared ? Player2ServerConfigHolder::get : () -> PlayerBudgetConfigHolder.load(server, id);
            write(0, 0, 0, 0);
        }

        /** The file as an earlier version or an editor left it, read as after a restart. */
        void write(int softCalls, int hardCalls, int softJoules, int hardJoules) {
            RoutingSelfTestSupport.writeText(file, "{\"payerMode\":\"OWNER_PAYS_ALL\",\"softBudgetCallsPerWindow\":" + softCalls
                    + ",\"hardBudgetCallsPerWindow\":" + hardCalls + ",\"budgetWindowMinutes\":60,\"softJoulesThreshold\":" + softJoules
                    + ",\"hardJoulesThreshold\":" + hardJoules + ",\"joulesRefreshIntervalSeconds\":300}");
            if (!shared) {
                RoutingSelfTestSupport.writeText(RoutingSelfTestSupport.serverConfigPath(), "{\"payerMode\":\"PROMPTER_PAYS\"}");
            }
            reload();
        }

        void reload() {
            PlayerBudgetConfigHolder.invalidate(player.getUUID());
            Player2ServerConfigHolder.load();
        }

        /** The file is there but nobody can read or write it, as while another program holds it. */
        byte[] lock() throws Exception {
            byte[] content = Files.readAllBytes(file);
            Files.delete(file);
            Files.createDirectories(file.resolve("in the way"));
            return content;
        }

        void unlock(byte[] content) {
            try {
                Files.delete(file.resolve("in the way"));
                Files.delete(file);
                Files.write(file, content);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        /** Runs /playerengine player2 reload; true when it answered that the settings were read. */
        boolean reloadCommand() throws Exception {
            source.messages.clear();
            server.players.online = List.of(); // nobody to send the new settings to
            int result = dispatcher.execute("playerengine player2 reload", source);
            server.players.online = List.of(player);
            String key = source.messages.size() == 1 ? CommandAccessTestHarness.key(source.messages.get(0)) : null;
            check(("message.playerengine.config.reload_" + (result == 1 ? "success" : "failed")).equals(key), "reload returned " + result + " with " + key);
            return result == 1;
        }

        void inUse(String when, Integer... expected) {
            BudgetThresholds now = limits.get();
            List<Integer> actual = List.of(now.getSoftBudgetCallsPerWindow(), now.getHardBudgetCallsPerWindow(),
                    now.getSoftJoulesThreshold(), now.getHardJoulesThreshold());
            check(actual.equals(List.of(expected)), when + (shared ? ", shared: " : ", own: ") + actual);
        }

        /** Runs a budget command; null when it answered "saved", else the last part of the refusal's key. */
        String run(String command) throws Exception {
            source.messages.clear();
            int result = dispatcher.execute("playerengine player2 budget " + command, source);
            check(source.messages.size() == 1, command + " answers once: " + source.messages);
            String key = CommandAccessTestHarness.key(source.messages.get(0));
            check((result == 1) == "message.playerengine.budget.saved".equals(key), command + " returned " + result + " with " + key);
            check(result == 1 || key.startsWith(ERROR), command + " refused with " + key);
            return result == 1 ? null : key.substring(ERROR.length());
        }

        void expect(String when, int softCalls, int hardCalls, int softJoules, int hardJoules) {
            for (String where : new String[]{"in use", "after a restart"}) {
                inUse(when + ", " + where, softCalls, hardCalls, softJoules, hardJoules);
                RoutingSelfTestSupport.forgetServerSettings();
                reload();
            }
        }
    }

    private static void rule() {
        for (int[] pair : new int[][]{{0, 0}, {0, 5}, {5, 0}, {4, 5}}) {
            check(BudgetLimitChange.callsInOrder(pair[0], pair[1]) && BudgetLimitChange.joulesInOrder(pair[1], pair[0]),
                    "in order: " + Arrays.toString(pair));
        }
        for (int[] pair : new int[][]{{5, 5}, {6, 5}}) {
            check(!BudgetLimitChange.callsInOrder(pair[0], pair[1]) && !BudgetLimitChange.joulesInOrder(pair[1], pair[0]),
                    "not in order: " + Arrays.toString(pair));
        }
        PlayerBudgetConfig wrong = new PlayerBudgetConfig();
        wrong.setSoftJoulesThreshold(100);
        wrong.setHardJoulesThreshold(200);
        check(BudgetLimitChange.madeWrong(new PlayerBudgetConfig(), wrong) == Result.SOFT_JOULES_NOT_ABOVE_HARD, "made wrong");
        check(BudgetLimitChange.madeWrong(wrong, wrong.copy()) == Result.SAVED, "was wrong before");
    }

    /** Until now the soft Joules limit had to be the lower one; loading switched it off when it wasn't. */
    private static void serverFileKeepsEveryPair() throws Exception {
        Store store = new Store(true);
        for (int[] joules : new int[][]{{100, 200}, {200, 100}, {100, 100}, {100, 0}, {0, 100}}) {
            store.write(10, 40, joules[0], joules[1]);
            store.expect("loaded", 10, 40, joules[0], joules[1]);
            check(Player2ServerConfigHolder.saveChecked(), "other settings can be saved with " + Arrays.toString(joules));
            check(Player2ServerConfigHolder.setAndSaveChecked(Player2ServerConfigHolder.freshLoadResult().config()), "and by the menu");
            store.expect("saved", 10, 40, joules[0], joules[1]);
        }
    }

    private static void commands(Store store) throws Exception {
        check(store.run("joules_hard 100") == null && store.run("joules_soft 200") == null, "soft above hard");
        store.expect("soft above hard", 0, 0, 200, 100);
        check("soft_joules_not_above_hard".equals(store.run("joules_soft 100")), "the same number");
        check("soft_joules_not_above_hard".equals(store.run("joules_soft 50")), "soft below hard");
        check("soft_joules_not_above_hard".equals(store.run("joules_hard 200")), "hard up to soft");
        store.expect("refused", 0, 0, 200, 100);
        check(store.run("joules_hard 150") == null && store.run("joules_soft 0") == null && store.run("joules_hard 900") == null, "0 is off");
        store.expect("only hard", 0, 0, 0, 900);

        check(store.run("hard 40") == null && store.run("soft 10") == null, "calls: soft below hard");
        check("soft_calls_not_below_hard".equals(store.run("soft 40")), "calls: the same number");
        check("soft_calls_not_below_hard".equals(store.run("hard 5")), "calls: hard below soft");
        store.expect("calls refused, no limit switched off", 10, 40, 0, 900);
        check(store.run("window 30") == null && store.run("joules_refresh 120") == null, "the other numbers");
        check(store.limits.get().getBudgetWindowMinutes() == 30 && store.limits.get().getJoulesRefreshIntervalSeconds() == 120, "are saved");
        store.expect("all", 10, 40, 0, 900);
    }

    /** A pair saved in the old order keeps working and stands in nobody's way. */
    private static void earlierPairs(Store store) throws Exception {
        store.write(10, 40, 100, 200);
        check(store.run("soft 20") == null && store.run("window 30") == null && store.run("joules_refresh 90") == null, "other numbers");
        store.expect("the pair is kept", 20, 40, 100, 200);
        check(store.run("joules_hard 300") == null && store.run("joules_soft 150") == null, "either number, also a stricter one");
        store.expect("still in the old order", 20, 40, 150, 300);
        check(store.run("joules_soft 400") == null, "put in order");
        check("soft_joules_not_above_hard".equals(store.run("joules_soft 150")), "and from then on kept in order");
        store.expect("in order", 20, 40, 400, 300);
        if (!store.shared) {
            // The server's file never held such calls: loading it switches the soft limit off, as before.
            store.write(50, 40, 0, 0);
            check(store.run("joules_soft 7") == null && store.run("hard 30") == null, "calls in the wrong order");
            store.expect("calls are kept", 50, 30, 7, 0);
        }
    }

    private static void failedSave(Store store) throws Exception {
        store.write(10, 40, 200, 100);
        store.limits.get(); // read while the file is good
        byte[] before = Files.readAllBytes(store.file);
        Files.delete(store.file);
        Files.createDirectories(store.file.resolve("in the way"));
        for (String command : new String[]{"soft 20", "hard 41", "joules_soft 300", "joules_hard 50", "window 5", "joules_refresh 60"}) {
            check("save_failed".equals(store.run(command)), command + " can't be saved");
        }
        BudgetThresholds now = store.limits.get();
        check(now.getSoftBudgetCallsPerWindow() == 10 && now.getHardBudgetCallsPerWindow() == 40 && now.getSoftJoulesThreshold() == 200
                && now.getHardJoulesThreshold() == 100 && now.getBudgetWindowMinutes() == 60 && now.getJoulesRefreshIntervalSeconds() == 300,
                "the earlier limits stay in use");
        Files.delete(store.file.resolve("in the way"));
        Files.delete(store.file);
        Files.write(store.file, before);
        check(store.run("soft 20") == null, "saved once the file can be written");
        store.expect("only that number", 20, 40, 200, 100);
    }

    private static void damagedPlayerFile() throws Exception {
        Store store = new Store(false);
        byte[][] contents = {"{broken".getBytes(StandardCharsets.UTF_8), new byte[0], "null".getBytes(StandardCharsets.UTF_8),
                new byte[20], {'{', '"', (byte) 0xFF, '"', ':', '1', '}'}, "{\"hardJoulesThreshold\":\"many\"}".getBytes(StandardCharsets.UTF_8)};
        for (byte[] content : contents) {
            String label = new String(content, StandardCharsets.ISO_8859_1);
            for (Path old : kept(store)) Files.delete(old);
            Files.write(store.file, content);
            store.reload();
            store.player.messages.clear();
            store.server.players.online = List.of();
            check(store.limits.get().getHardJoulesThreshold() == 0 && store.player.messages.isEmpty(), "nobody to tell yet: " + label);
            store.server.players.online = List.of(store.player);
            store.limits.get();
            store.limits.get();
            List<Path> kept = kept(store);
            check(kept.size() == 1 && Arrays.equals(content, Files.readAllBytes(kept.get(0))), "kept as it was: " + label);
            check(store.player.messages.size() == 1, "told once: " + store.player.messages);
            Component told = store.player.messages.get(0);
            check("message.playerengine.budget.player_file_damaged".equals(CommandAccessTestHarness.key(told))
                    && ((TranslatableContents) told.getContents()).getArgs()[0].equals(kept.get(0).getFileName().toString()), "with the new name");
            check(store.run("joules_hard 70") == null, "a limit can be set again");
            store.expect("set again", 0, 0, 0, 70);
            check(kept(store).equals(kept) && store.player.messages.size() == 1, "the damaged file stays and is not told again");
        }
    }

    /** A file that is there but can't be read now is not "no limits": it is read again, and never replaced. */
    private static void unreadablePlayerFile() throws Exception {
        Store store = new Store(false);
        store.write(0, 40, 0, 100);
        byte[] before = Files.readAllBytes(store.file);
        Files.delete(store.file);
        Files.createDirectories(store.file);
        store.reload();
        store.limits.get();
        check("save_failed".equals(store.run("joules_hard 5")) && kept(store).isEmpty() && store.player.messages.isEmpty(), "nothing is replaced");
        Files.delete(store.file);
        Files.write(store.file, before);
        check(store.limits.get().getHardJoulesThreshold() == 100 && store.limits.get().getHardBudgetCallsPerWindow() == 40, "the limits are back");
    }

    /** A change that began while the file could not be read knows none of its limits, also when it ends later. */
    private static void readableAgainDuringChange() throws Exception {
        Store store = new Store(false);
        store.write(10, 40, 200, 100);
        byte[] before = store.lock();
        store.reload();
        Result result = BudgetLimitChange.own(store.server, store.player.getUUID(), limits -> {
            limits.setBudgetWindowMinutes(5);
            store.unlock(before);
        });
        check(result == Result.SAVE_FAILED && Arrays.equals(before, Files.readAllBytes(store.file)), "not saved, the file is untouched: " + result);
        store.expect("the limits are kept", 10, 40, 200, 100);
        check(store.run("window 5") == null, "the next try");
        store.expect("saved", 10, 40, 200, 100);
    }

    /** Numbers a hand-edited file can hold and no command or menu would take. */
    private static void valuesOutOfRange() throws Exception {
        Store store = new Store(false);
        String key = store.player.getUUID().toString();
        String odd = "{\"hardBudgetCallsPerWindow\":1,\"budgetWindowMinutes\":-1}";
        RoutingSelfTestSupport.writeText(store.file, odd);
        store.reload();
        BudgetThresholds now = store.limits.get();
        check(now.getBudgetWindowMinutes() == 60 && now.getHardBudgetCallsPerWindow() == 1, "the default window, the limit as saved");
        BudgetTracker.reset(key);
        check(BudgetTracker.checkAndRecord(key, now) == BudgetTracker.BudgetCheckResult.OK
                && BudgetTracker.checkAndRecord(key, now) == BudgetTracker.BudgetCheckResult.HARD_LIMIT, "the second call is stopped");
        BudgetTracker.reset(key);
        check(odd.equals(Files.readString(store.file)), "reading changes nothing in the file");
        RoutingSelfTestSupport.writeText(store.file, "{\"softBudgetCallsPerWindow\":-5,\"hardBudgetCallsPerWindow\":-1,\"budgetWindowMinutes\":9999,"
                + "\"softJoulesThreshold\":-100,\"hardJoulesThreshold\":-200,\"joulesRefreshIntervalSeconds\":-3}");
        store.reload();
        store.inUse("below zero is off", 0, 0, 0, 0);
        now = store.limits.get();
        check(now.getBudgetWindowMinutes() == 1440 && now.getJoulesRefreshIntervalSeconds() == 60, "as the commands would take them");
        store.write(10, 40, 100, 200);
        store.inUse("a pair from an earlier version", 10, 40, 100, 200);
    }

    /** /playerengine player2 reload while the file can't be read: the limits stay, and nothing is written over it. */
    private static void failedReload() throws Exception {
        Store store = new Store(true);
        store.write(10, 40, 200, 100);
        byte[] good = store.lock();
        check(!store.reloadCommand(), "a locked file");
        store.inUse("locked", 10, 40, 200, 100);
        store.unlock(good);
        check(store.run("window 5") == null, "a change once the file is free");
        store.expect("after a locked file", 10, 40, 200, 100);
        for (String damaged : new String[]{"{broken", "[]", "", "null"}) {
            store.write(10, 40, 200, 100);
            RoutingSelfTestSupport.writeText(store.file, damaged);
            check(!store.reloadCommand(), "damaged: " + damaged);
            store.inUse("damaged: " + damaged, 10, 40, 200, 100);
            check("save_failed".equals(store.run("window 5")) && damaged.equals(Files.readString(store.file)), "not written over: " + damaged);
            Files.write(store.file, good);
            check(store.reloadCommand() && store.run("window 5") == null, "repaired");
            store.expect("repaired", 10, 40, 200, 100);
        }
    }

    /** The file is gone while its settings are in use: whatever saves next writes those, not the defaults. */
    private static void vanishedServerFile() throws Exception {
        Store store = new Store(true);
        for (String next : new String[]{"command", "menu", "reload"}) {
            store.write(10, 40, 200, 100);
            Files.delete(store.file);
            check(switch (next) {
                case "command" -> store.run("window 5") == null;
                case "menu" -> Player2ServerConfigHolder.setAndSaveChecked(Player2ServerConfigHolder.freshLoadResult().config());
                default -> store.reloadCommand();
            }, "saved by the " + next);
            store.expect("the file was gone, " + next, 10, 40, 200, 100);
        }
    }

    private static void firstStart() throws Exception {
        Store store = new Store(true);
        Files.delete(store.file);
        RoutingSelfTestSupport.forgetServerSettings();
        check(Player2ServerConfigHolder.load() && Files.isRegularFile(store.file), "without a file, one with the defaults is written");
        store.expect("defaults", 0, 0, 0, 0);

        store.write(10, 40, 200, 100);
        byte[] good = store.lock();
        for (String first : new String[]{"command", "setting", "reload"}) {
            RoutingSelfTestSupport.forgetServerSettings();
            check(!Player2ServerConfigHolder.load() && !Player2ServerConfigHolder.saveChecked(), "the file can't be read at the start");
            store.inUse("the defaults stand in", 0, 0, 0, 0);
            store.unlock(good);
            check(switch (first) {
                case "command" -> BudgetLimitChange.shared(limits -> limits.setBudgetWindowMinutes(5)) == Result.SAVE_FAILED;
                case "setting" -> !Player2ServerConfigHolder.saveChecked();
                default -> store.reloadCommand();
            }, "the defaults are not saved, " + first);
            store.expect("the limits are back, " + first, 10, 40, 200, 100);
            check(store.run("window 5") == null, "the next try");
            store.expect("saved, " + first, 10, 40, 200, 100);
            store.lock();
        }
    }

    /** Who starts anew when a window is changed, and how much time the status gives each player. */
    private static void windows(Store store) throws Exception {
        String own = store.player.getUUID().toString();
        UUID otherId = UUID.nameUUIDFromBytes("other".getBytes(StandardCharsets.UTF_8));
        String other = otherId.toString();
        store.write(0, 3, 0, 0);
        PlayerBudgetConfig others = new PlayerBudgetConfig();
        others.setHardBudgetCallsPerWindow(3);
        others.setBudgetWindowMinutes(20);
        PlayerBudgetConfigHolder.invalidate(otherId);
        check(PlayerBudgetConfigHolder.save(store.server, otherId, PlayerBudgetConfigHolder.load(store.server, otherId), others), "another player's limits");
        BudgetTracker.resetAll();
        try {
            for (int i = 0; i < 2; i++) {
                BudgetTracker.checkAndRecord(own, store.limits.get());
                BudgetTracker.checkAndRecord(other, others);
            }
            check(BudgetTracker.reserveChatSlot(other, others).admitted(), "the other player's last call is reserved");
            check(store.run("window 10") == null, "the window");
            var left = BudgetTracker.statusSnapshot(others);
            check(!left.containsKey(own) && left.containsKey(other) != store.shared, "who starts anew: " + left.keySet());
            if (!store.shared) {
                check(left.get(other).callCount() == 2 && BudgetTracker.reservedSlots(other) == 1
                        && BudgetTracker.checkAndRecord(other, others) == BudgetTracker.BudgetCheckResult.HARD_LIMIT, "the other player is still stopped");
            }
            BudgetTracker.checkAndRecord(own, store.limits.get());
            BudgetTracker.checkAndRecord(other, others);
            store.source.messages.clear();
            check(store.dispatcher.execute("playerengine player2 budget status", store.source) == 1, "status");
            int seen = 0;
            for (Component line : store.source.messages) {
                if (!"message.playerengine.budget.status.call_window_entry".equals(CommandAccessTestHarness.key(line))) continue;
                Object[] args = ((TranslatableContents) line.getContents()).getArgs();
                long minutes = store.shared || own.equals(args[0]) ? 10 : 20;
                long seconds = ((Number) args[2]).longValue();
                check(seconds > minutes * 60 - 60 && seconds <= minutes * 60, args[0] + " has " + seconds + " seconds of " + minutes + " minutes");
                seen++;
            }
            check(seen == 2, "both players are listed: " + seen);
        } finally {
            BudgetTracker.resetAll();
            PlayerBudgetConfigHolder.invalidate(otherId);
        }
    }

    private static List<Path> kept(Store store) throws Exception {
        try (var files = Files.list(store.file.getParent())) {
            return files.filter(file -> file.getFileName().toString().startsWith("player-budget.json.corrupt-")).toList();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("Spending limits: " + message);
    }
}
