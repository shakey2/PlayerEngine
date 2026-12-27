package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandExecutor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The live command catalogue signal for a decision turn. {@code CanonicalCommandContracts#canonicalCommandSetHash()}
 * covers the static intents resource and never changes at runtime, so it is not used here. Taken once in the prelude
 * and once in the continuation, both on the server thread; any difference means the catalogue changed during the wait
 * and the turn falls back to today's prompt re-rendered against the current executor.
 */
public final class DecisionCatalogueStamp {
    private DecisionCatalogueStamp() {
    }

    /** SHA-256 over the UTF-8 names of {@code executor.allCommands()}, sorted with {@code String#compareTo}, joined by \n. */
    public static String liveCommandSetHash(CommandExecutor executor) {
        return liveCommandSetHash(liveCommandIds(executor));
    }

    public static String liveCommandSetHash(Collection<String> names) {
        List<String> sorted = names == null ? List.of() : new TreeSet<>(names).stream().toList();
        byte[] material = String.join("\n", sorted).getBytes(StandardCharsets.UTF_8);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(material));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Registered command names of the live executor (empty without an executor). */
    public static Set<String> liveCommandIds(CommandExecutor executor) {
        TreeSet<String> names = new TreeSet<>();
        if (executor != null) {
            executor.allCommands().stream().map(Command::getName).filter(Objects::nonNull).forEach(names::add);
        }
        return names;
    }
}
