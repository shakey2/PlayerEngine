package com.player2.playerengine.telemetry.deletion;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.outbox.Outbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Performs every account-scoped deletion of plan 13.3 (owner change 1.7): only files that exist for telemetry alone,
 * only the given account's, only in this instance. Each target is resolved with {@code toRealPath(NOFOLLOW_LINKS)} and
 * refused unless it is under {@code <gameDir>/playerengine/data/telemetry/} and outside {@code deletion/}; links are
 * never followed (a link is removed as a link, its target untouched).
 *
 * <p>Deleted for the account: {@code spool/<session_id>/} folders whose {@code session.json} names it (unreadable ->
 * deleted), {@code outbox/} pairs whose sidecar names it (unreadable sidecar -> deleted), {@code local/<acct8>-*}
 * (left only by the former "Keep on this computer" choice when a start-up sweep failed), its {@code sent/} copies
 * and {@code sent.jsonl} lines, {@code export/<timestamp>-<acct8>/} folders, and its entries in {@code state.json}
 * (including its {@code open_session}). Kept: everything else.
 */
public final class LocalTelemetryWiper {
    private final Outbox layout;
    private final Path root;

    public LocalTelemetryWiper(Outbox layout) {
        this.layout = layout;
        this.root = layout.root();
    }

    /**
     * Result of a verified wipe (ZAR-641 T03): {@code remaining} lists the account-owned telemetry paths that still
     * exist afterwards (relative to the telemetry root), and {@code stateSaved} whether {@code state.json} was saved.
     * {@link #complete()} is the local-wipe boundary of a deletion.
     */
    public record WipeResult(int removed, List<String> remaining, boolean stateSaved) {
        public WipeResult {
            remaining = List.copyOf(remaining);
        }

        public boolean complete() {
            return remaining.isEmpty() && stateSaved;
        }
    }

    /** Wipes the account's telemetry-only files; returns how many paths were removed. */
    public synchronized int wipeAccount(String account) {
        return wipe(account).removed();
    }

    /** Wipes the account's telemetry-only files, then re-scans and reports what is left (deletion step 2). */
    public synchronized WipeResult wipe(String account) {
        int removed = wipeOnce(account);
        boolean saved = lastStateSaved;
        return new WipeResult(removed, remaining(account), saved);
    }

    private boolean lastStateSaved = true;

    private int wipeOnce(String account) {
        lastStateSaved = true;
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int removed = 0;
        String acct8 = TelemetryIds.acct8(account);
        // spool/<session_id>/
        for (Path dir : children(layout.spoolDir())) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(dir)) {
                continue;
            }
            String owner = Files.isSymbolicLink(dir) ? null : accountOf(dir.resolve("session.json"));
            if (owner == null || owner.equals(account)) {
                removed += deleteTarget(dir);
            }
        }
        // outbox/<bundle_id>.tel.gz + .meta.json
        for (Path p : children(layout.outboxDir())) {
            String name = p.getFileName().toString();
            if (name.endsWith(".tel.gz")) {
                Path meta = p.resolveSibling(name.substring(0, name.length() - ".tel.gz".length()) + ".meta.json");
                if (!Files.exists(meta, LinkOption.NOFOLLOW_LINKS)) {
                    removed += deleteTarget(p); // a body without a sidecar has no known owner: telemetry-only, deleted
                }
                continue;
            }
            if (!name.endsWith(".meta.json")) {
                continue;
            }
            String owner = accountOf(p);
            if (owner == null || owner.equals(account)) {
                String id = name.substring(0, name.length() - ".meta.json".length());
                removed += deleteTarget(p);
                removed += deleteTarget(layout.outboxDir().resolve(id + ".tel.gz"));
            }
        }
        // local/<acct8>-<session_id>.json.gz: nothing writes local/ any more (telemetry-qa-plan D1, D3) and every start
        // sweeps it; kept for files a failed sweep left behind
        for (Path p : children(layout.localDir())) {
            if (p.getFileName().toString().startsWith(acct8 + "-")) {
                removed += deleteTarget(p);
            }
        }
        // sent/ copies + sent.jsonl lines
        List<JsonObject> keep = new ArrayList<>();
        boolean sentChanged = false;
        for (JsonObject line : layout.sentIndex()) {
            JsonElement a = line.get("account");
            String owner = a != null && a.isJsonPrimitive() ? TelemetryIds.normalize(a.getAsString()) : null;
            JsonElement id = line.get("bundle_id");
            if (owner == null || owner.equals(account)) {
                if (id != null && id.isJsonPrimitive() && TelemetryIds.isUuid4(id.getAsString())) {
                    removed += deleteTarget(layout.sentDir().resolve(id.getAsString() + ".tel.gz"));
                }
                sentChanged = true;
            } else {
                keep.add(line);
            }
        }
        if (sentChanged) {
            layout.writeSentIndex(keep);
        }
        // a copy no kept line names has no known owner: telemetry-only, deleted (as an outbox body without sidecar)
        java.util.Set<String> keptCopies = new java.util.HashSet<>();
        for (JsonObject line : keep) {
            JsonElement id = line.get("bundle_id");
            if (id != null && id.isJsonPrimitive()) {
                keptCopies.add(id.getAsString() + ".tel.gz");
            }
        }
        for (Path p : children(layout.sentDir())) {
            String name = p.getFileName().toString();
            if (name.endsWith(".tel.gz") && !keptCopies.contains(name)) {
                removed += deleteTarget(p);
            }
        }
        // export/<timestamp>-<acct8>/
        for (Path dir : children(layout.exportDir())) {
            if (dir.getFileName().toString().endsWith("-" + acct8)) {
                removed += deleteTarget(dir);
            }
        }
        // state.json entries of the account
        Outbox.State state = layout.state();
        boolean stateChanged = state.accounts.remove(account) != null;
        if (state.openSession != null) {
            JsonElement owner = state.openSession.get("account");
            if (owner != null && owner.isJsonPrimitive() && account.equals(TelemetryIds.normalize(owner.getAsString()))) {
                state.openSession = null;
                stateChanged = true;
            }
        }
        if (account.equals(state.lastAliveAccount)) {
            state.lastAliveAccount = null;
            stateChanged = true;
        }
        if (stateChanged) {
            lastStateSaved = layout.saveState();
        }
        return removed;
    }

    /** Account-owned (or ownerless) telemetry paths that still exist; empty after a complete wipe. */
    public synchronized List<String> remaining(String account) {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return out;
        }
        String acct8 = TelemetryIds.acct8(account);
        for (Path dir : children(layout.spoolDir())) {
            if (Files.isSymbolicLink(dir) || Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                String owner = Files.isSymbolicLink(dir) ? null : accountOf(dir.resolve("session.json"));
                if (owner == null || owner.equals(account)) {
                    out.add("spool/" + dir.getFileName());
                }
            }
        }
        for (Path p : children(layout.outboxDir())) {
            String name = p.getFileName().toString();
            if (name.endsWith(".meta.json")) {
                String owner = accountOf(p);
                if (owner == null || owner.equals(account)) {
                    out.add("outbox/" + name);
                }
            } else if (name.endsWith(".tel.gz")) {
                Path meta = p.resolveSibling(name.substring(0, name.length() - ".tel.gz".length()) + ".meta.json");
                if (!Files.exists(meta, LinkOption.NOFOLLOW_LINKS)) {
                    out.add("outbox/" + name);
                }
            }
        }
        for (Path p : children(layout.localDir())) {
            if (p.getFileName().toString().startsWith(acct8 + "-")) {
                out.add("local/" + p.getFileName());
            }
        }
        java.util.Set<String> listed = new java.util.HashSet<>();
        boolean ownLine = false;
        for (JsonObject line : layout.sentIndex()) {
            JsonElement a = line.get("account");
            String owner = a != null && a.isJsonPrimitive() ? TelemetryIds.normalize(a.getAsString()) : null;
            JsonElement id = line.get("bundle_id");
            if (owner == null || owner.equals(account)) {
                ownLine = true;
            } else if (id != null && id.isJsonPrimitive()) {
                listed.add(id.getAsString() + ".tel.gz");
            }
        }
        if (ownLine) {
            out.add("sent/sent.jsonl");
        }
        for (Path p : children(layout.sentDir())) {
            String name = p.getFileName().toString();
            if (name.endsWith(".tel.gz") && !listed.contains(name)) {
                out.add("sent/" + name); // the account's copy, or one no line owns
            }
        }
        for (Path dir : children(layout.exportDir())) {
            if (dir.getFileName().toString().endsWith("-" + acct8)) {
                out.add("export/" + dir.getFileName());
            }
        }
        return out;
    }

    /**
     * Deletes one target (file, link or folder tree) after the guard: under the telemetry root, not the root
     * itself, not inside {@code deletion/}. Returns the number of paths removed; 0 when refused or absent.
     */
    public int deleteTarget(Path target) {
        Path real;
        try {
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return 0;
            }
            real = target.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | SecurityException e) {
            return 0;
        }
        if (!isAllowed(real)) {
            return 0;
        }
        if (Files.isSymbolicLink(real) || !Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
            return delete(real) ? 1 : 0;
        }
        int[] n = {0};
        try {
            Files.walkFileTree(real, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isAllowed(file) && delete(file)) {
                        n[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (isAllowed(dir) && delete(dir)) {
                        n[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // what could be deleted is deleted; a replay retries
        }
        return n[0];
    }

    /** The guard: strictly under the real telemetry root and not inside {@code deletion/}. */
    public boolean isAllowed(Path candidate) {
        Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException | SecurityException e) {
            return false;
        }
        Path c = candidate.toAbsolutePath().normalize();
        Path parent = c.getParent();
        try {
            // resolve the parent folders (the last element may be a link, which is removed as a link)
            if (parent != null) {
                c = parent.toRealPath().resolve(c.getFileName());
            }
        } catch (IOException | SecurityException e) {
            return false;
        }
        Path deletion = realRoot.resolve("deletion");
        return c.startsWith(realRoot) && !c.equals(realRoot) && !c.startsWith(deletion);
    }

    private static boolean delete(Path p) {
        if (TelemetryFaults.deleteFails(p)) {
            return false;
        }
        try {
            return Files.deleteIfExists(p);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static List<Path> children(Path dir) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (!p.getFileName().toString().endsWith(".tmp")) {
                    out.add(p);
                }
            }
        } catch (IOException ignored) {
            // lists as empty
        }
        return out;
    }

    /** {@code N(u)} named by a {@code session.json} or sidecar; null when unreadable. */
    private static String accountOf(Path json) {
        try {
            if (!Files.isRegularFile(json, LinkOption.NOFOLLOW_LINKS) || Files.size(json) > 65536) {
                return null;
            }
            JsonElement e = JsonParser.parseString(new String(Files.readAllBytes(json), StandardCharsets.UTF_8));
            if (!e.isJsonObject()) {
                return null;
            }
            JsonElement a = e.getAsJsonObject().get("account");
            return a != null && a.isJsonPrimitive() ? TelemetryIds.normalize(a.getAsString()) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
