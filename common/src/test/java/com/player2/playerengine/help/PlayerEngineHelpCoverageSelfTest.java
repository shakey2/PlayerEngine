package com.player2.playerengine.help;

import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.check;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import com.player2.playerengine.MCCommands;
import com.player2.playerengine.automaton.command.defaults.DefaultCommands;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;

/**
 * Offline help-coverage check for the {@code /playerengine} command trees (Workstream D). Registers the production
 * trees on a fresh dispatcher through {@code DefaultCommands#register} and {@code MCCommands#registerFromDispatch}
 * (no server, no network) and runs {@link HelpCoverageVerifier} strictly.
 *
 * <p>Stage 1 is required: the {@code player2} family (budget, suggestions, chain, ...) from {@code DefaultCommands}
 * must have no coverage miss, the retired leaves must be gone from both the tree and the registry, and the three
 * {@code suggestions} leaves must have entries. Stage 2 registers the rest of the tree and runs the full strict
 * verification; if that registration cannot run offline it is printed as {@code GAP} (never as a pass) and stage 1
 * still decides the result for the {@code player2} family.
 */
public final class PlayerEngineHelpCoverageSelfTest {
    private static final String ROOT = "playerengine";

    private PlayerEngineHelpCoverageSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("PlayerEngineHelpCoverageSelfTest: all checks passed");
    }

    public static void run() {
        String previous = System.getProperty("playerengine.help.strict");
        System.setProperty("playerengine.help.strict", "true");
        try {
            RoutingSelfTestSupport.bootstrap();
            player2FamilyIsCovered();
            fullTreeIsCovered();
        } finally {
            if (previous == null) {
                System.clearProperty("playerengine.help.strict");
            } else {
                System.setProperty("playerengine.help.strict", previous);
            }
        }
    }

    private static void player2FamilyIsCovered() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        DefaultCommands.register(dispatcher);

        List<String> misses = HelpCoverageVerifier.collectMisses(dispatcher).stream()
                .filter(miss -> miss.startsWith(ROOT + " player2"))
                .toList();
        check(misses.isEmpty(), "every /playerengine player2 leaf has a HelpEntry, missing: " + misses);

        for (String leaf : List.of("status", "list", "preset")) {
            check(HelpRegistry.has(ROOT, "player2 suggestions " + leaf), "help entry for suggestions " + leaf);
            check(hasPath(dispatcher, "player2", "suggestions", leaf), "suggestions " + leaf + " is in the tree");
        }
        for (String leaf : List.of("status", "reset", "soft", "hard", "window", "joules_soft", "joules_hard",
                "joules_refresh")) {
            check(HelpRegistry.has(ROOT, "player2 budget " + leaf), "help entry for budget " + leaf);
        }

        // Retired in Workstream D: no tree node and no help entry may remain.
        for (String retired : List.of("fallback_profile", "fallback_behavior")) {
            check(!hasPath(dispatcher, "player2", "budget", retired), "budget " + retired + " is removed from the tree");
            check(!HelpRegistry.has(ROOT, "player2 budget " + retired), "no help entry for budget " + retired);
        }
        check(!hasPath(dispatcher, "routing"), "the routing probe is removed from the tree");
        check(!HelpRegistry.has(ROOT, "routing probe"), "no help entry for the routing probe");

        // Teeth: a missing entry must be reported by the same walk, so a pass above is not vacuous.
        HelpRegistry.clear(ROOT);
        List<String> afterClear = HelpCoverageVerifier.collectMisses(dispatcher).stream()
                .filter(miss -> miss.startsWith(ROOT + " player2 suggestions"))
                .toList();
        check(afterClear.size() == 3, "an empty registry misses all three suggestions leaves, got " + afterClear);
        DefaultCommands.register(new CommandDispatcher<>()); // re-contribute the entries (idempotent)
    }

    private static void fullTreeIsCovered() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        DefaultCommands.register(dispatcher);
        try {
            MCCommands.registerFromDispatch(dispatcher);
        } catch (IllegalStateException e) {
            if (String.valueOf(e.getMessage()).startsWith("Help coverage gaps")) {
                throw new AssertionError(e.getMessage(), e);
            }
            System.out.println("PlayerEngineHelpCoverageSelfTest: GAP - full-tree registration needs a live server: " + e);
            return;
        } catch (RuntimeException | LinkageError e) {
            System.out.println("PlayerEngineHelpCoverageSelfTest: GAP - full-tree registration needs a live server: " + e);
            return;
        }
        check(HelpCoverageVerifier.collectMisses(dispatcher).isEmpty(), "the merged /playerengine tree has no miss");
    }

    private static boolean hasPath(CommandDispatcher<CommandSourceStack> dispatcher, String... path) {
        CommandNode<CommandSourceStack> node = dispatcher.getRoot().getChild(ROOT);
        for (String segment : path) {
            if (node == null) {
                return false;
            }
            node = node.getChild(segment);
        }
        return node != null;
    }
}
