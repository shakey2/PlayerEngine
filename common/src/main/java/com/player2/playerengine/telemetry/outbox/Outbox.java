package com.player2.playerengine.telemetry.outbox;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/**
 * The local telemetry layout of one instance (plan 8.1) under {@code <gameDir>/playerengine/data/telemetry/}: outbox
 * items with sidecars, {@code sent/}, {@code local/}, {@code export/}, spool folders, {@code state.json}, and the
 * bounds and drop order of plan 8.5. Everything is written tmp + force + atomic rename, so a JVM exit leaves either
 * the old or the new file. Deletion notes ({@code deletion/}) are written by {@code DeletionNote}; this class only
 * removes a confirmed note and stale tmp files there. Account-scoped wiping is {@code LocalTelemetryWiper}'s.
 */
public final class Outbox {
    public static final long MAX_TOTAL_BYTES = 8L << 20;
    public static final int MAX_FILES = 24;
    public static final Duration MAX_AGE = Duration.ofDays(30);
    public static final int MAX_ATTEMPTS = 8;
    public static final long LOCAL_MAX_BYTES = 8L << 20;
    public static final int SENT_MAX_ITEMS = 5;
    public static final long SENT_MAX_BYTES = (5L << 20) / 2;
    public static final int EXPORT_MAX_FOLDERS = 3;
    public static final long EXPORT_MAX_BYTES = 16L << 20;
    public static final int SPOOL_MAX_FOLDERS = 3;
    public static final Duration STALE_TMP_AGE = Duration.ofHours(1);
    public static final int MAX_CRASH_HASHES = 64;

    private static final DateTimeFormatter EXPORT_STAMP =
            DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final Path root;
    private @Nullable State state;

    public Outbox(Path telemetryRoot) {
        this.root = telemetryRoot.toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    public Path outboxDir() {
        return root.resolve("outbox");
    }

    public Path spoolDir() {
        return root.resolve("spool");
    }

    public Path deletionDir() {
        return root.resolve("deletion");
    }

    public Path localDir() {
        return root.resolve("local");
    }

    public Path sentDir() {
        return root.resolve("sent");
    }

    public Path exportDir() {
        return root.resolve("export");
    }

    public Path stateFile() {
        return root.resolve("state.json");
    }

    // ---- outbox items -------------------------------------------------------------------------------------------

    /** Readable items, oldest first. */
    public synchronized List<OutboxItem> items() {
        List<OutboxItem> out = new ArrayList<>();
        Path dir = outboxDir();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.meta.json")) {
            for (Path meta : ds) {
                OutboxItem item = readMeta(meta);
                if (item != null && Files.exists(body(item))) {
                    out.add(item);
                }
            }
        } catch (IOException ignored) {
            // an unreadable folder lists as empty
        }
        out.sort(Comparator.comparing(OutboxItem::createdAt).thenComparing(OutboxItem::bundleId));
        return out;
    }

    public Path body(OutboxItem item) {
        return outboxDir().resolve(item.bundleId() + ".tel.gz");
    }

    public Path meta(OutboxItem item) {
        return outboxDir().resolve(item.bundleId() + ".meta.json");
    }

    public byte[] readBody(OutboxItem item) throws IOException {
        return Files.readAllBytes(body(item));
    }

    /** Item made for this session, if any (finalisation done; recovery must not build a second bundle). */
    public synchronized @Nullable OutboxItem findBySession(String sessionId, String kind) {
        for (OutboxItem i : items()) {
            if (i.sessionId().equals(sessionId) && i.kind().equals(kind)) {
                return i;
            }
        }
        return null;
    }

    /** Result of {@link #add}: whether the item was stored and how many older items were dropped for it. */
    public record AddResult(boolean stored, int dropped) {}

    /**
     * Stores a new item: body first, then the sidecar (an item exists once its sidecar exists). Before that, drops
     * in the order of plan 8.5 until the new item fits: (1) items past 30 days or 8 attempts, (2) oldest
     * session/recovered, (3) oldest crash. Each actual drop counts {@code dropped_unsent} for its account.
     * Eviction is bounded (ZAR-641 T11): a victim that cannot be removed is skipped, never chosen again; when no
     * removable victim is left the new item is refused ({@code stored=false}) and the caller keeps its source.
     *
     * <p>Capacity is physical (ZAR-656 R6): every bundle id with any file still in {@code outbox/} counts as a file
     * and every body still there counts its real size, items or not. A removal frees capacity only once its files are
     * really gone, so a body that could not be deleted never makes room on paper. Leftover files that belong to no
     * readable item (a body without its sidecar, a sidecar without its body, an interrupted write) are reclaimed
     * first; they are not items, so they are not counted as dropped.
     */
    public synchronized AddResult add(OutboxItem item, byte[] body, Instant now) {
        if (body.length > MAX_TOTAL_BYTES) {
            return new AddResult(false, 0);
        }
        int dropped = dropWhere(items(), i -> expired(i, now), now);
        Set<String> stuck = new java.util.HashSet<>();
        boolean orphansTried = false;
        while (!fits(usage(), body.length)) {
            if (!orphansTried) {
                orphansTried = true;
                removeOrphans();
                continue;
            }
            List<OutboxItem> current = items();
            OutboxItem victim = null;
            for (OutboxItem i : current) {
                if (!i.isCrash() && !stuck.contains(i.bundleId())) {
                    victim = i;
                    break;
                }
            }
            if (victim == null) {
                for (OutboxItem i : current) {
                    if (!stuck.contains(i.bundleId())) {
                        victim = i;
                        break;
                    }
                }
            }
            if (victim == null) {
                return new AddResult(false, dropped); // capacity cannot be reclaimed: refused, nothing written
            }
            stuck.add(victim.bundleId()); // chosen once: a victim whose files stay is never tried again (bounded)
            if (removeItem(victim)) {
                countDropped(victim.account());
                dropped++;
                if (Files.exists(meta(victim), LinkOption.NOFOLLOW_LINKS) && !fits(usage(), body.length)) {
                    // its data is gone but a file stayed: the disk is refusing deletes, so no further item is
                    // dropped for room that may not come; refused now, the leftover is reclaimed first next time
                    return new AddResult(false, dropped);
                }
            }
        }
        try {
            Files.createDirectories(outboxDir());
            OutboxItem stored = item.withBytes(body.length);
            if (!writeAtomically(body(stored), body)
                    || !writeAtomically(meta(stored), stored.toJson().toString().getBytes(StandardCharsets.UTF_8))) {
                deleteQuietly(body(stored)); // a half-written item is no item; a body left behind still counts
                return new AddResult(false, dropped);
            }
        } catch (IOException e) {
            return new AddResult(false, dropped);
        }
        return new AddResult(true, dropped);
    }

    /** Physical use of {@code outbox/}: bundle ids with any file present, and the bytes of the bodies present. */
    public record Usage(int files, long bytes) {}

    /** What {@code outbox/} holds on disk right now (R6): the capacity bound counts this, not the readable items. */
    public synchronized Usage usage() {
        Set<String> ids = new java.util.HashSet<>();
        long bytes = 0;
        for (Path p : listFiles(outboxDir(), "*")) {
            String id = bundleIdOf(p.getFileName().toString());
            if (id == null) {
                continue; // not a file this layout writes
            }
            ids.add(id);
            if (isBodyFile(p.getFileName().toString())) {
                bytes += size(p);
            }
        }
        return new Usage(ids.size(), bytes);
    }

    private static boolean fits(Usage u, long newBytes) {
        return u.files() + 1 <= MAX_FILES && u.bytes() + newBytes <= MAX_TOTAL_BYTES;
    }

    /** The bundle id of an outbox file ({@code <id>.tel.gz}, {@code <id>.meta.json}, or either with {@code .tmp}). */
    private static @Nullable String bundleIdOf(String name) {
        String base = name.endsWith(".tmp") ? name.substring(0, name.length() - ".tmp".length()) : name;
        if (base.endsWith(".tel.gz")) {
            return base.substring(0, base.length() - ".tel.gz".length());
        }
        if (base.endsWith(".meta.json")) {
            return base.substring(0, base.length() - ".meta.json".length());
        }
        return null;
    }

    private static boolean isBodyFile(String name) {
        return name.endsWith(".tel.gz") || name.endsWith(".tel.gz.tmp");
    }

    /** Deletes outbox files that belong to no readable item; what cannot be deleted keeps counting (R6). */
    private void removeOrphans() {
        Set<String> live = new java.util.HashSet<>();
        for (OutboxItem i : items()) {
            live.add(i.bundleId());
        }
        for (Path p : listFiles(outboxDir(), "*")) {
            String id = bundleIdOf(p.getFileName().toString());
            if (id != null && !live.contains(id)) {
                deleteQuietly(p);
            }
        }
    }

    public static boolean expired(OutboxItem i, Instant now) {
        return i.attempts() >= MAX_ATTEMPTS || i.createdAt().plus(MAX_AGE).isBefore(now);
    }

    private int dropWhere(List<OutboxItem> items, Predicate<OutboxItem> p, Instant now) {
        int n = 0;
        for (OutboxItem i : items) {
            if (p.test(i) && removeItem(i)) {
                countDropped(i.account());
                n++;
            }
        }
        return n;
    }

    /** Drops items past 30 days or 8 attempts (counted as {@code dropped_unsent}). */
    public synchronized int dropExpired(Instant now) {
        return dropWhere(items(), i -> expired(i, now), now);
    }

    public synchronized boolean update(OutboxItem item) {
        return writeAtomically(meta(item), item.toJson().toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Removes an item: the body (its data) first, then the sidecar (ZAR-656 R6). True when the body is gone: the
     * item can no longer be listed or sent and its bytes are free; a sidecar that could not be deleted then stays as
     * a small leftover that still counts as a file until it is gone. False when the body could not be deleted: the
     * item is left whole (its own authority still decides whether it may ever be sent) and nothing was freed.
     */
    public synchronized boolean removeItem(OutboxItem item) {
        Path body = body(item);
        deleteQuietly(body);
        if (Files.exists(body, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        deleteQuietly(meta(item));
        return true;
    }

    /** Removes every item matching {@code p}; returns how many were removed. Consent revocation (plan 5.3) uses this; not counted as dropped. */
    public synchronized int removeIf(Predicate<OutboxItem> p) {
        int n = 0;
        for (OutboxItem i : items()) {
            if (p.test(i) && removeItem(i)) {
                n++;
            }
        }
        return n;
    }

    /** A {@code 200}: copy to {@code sent/} (last 5, at most 2.5 MiB, index {@code sent.jsonl}), then remove from the outbox. */
    public synchronized void markSent(OutboxItem item, Instant now) {
        try {
            Files.createDirectories(sentDir());
            Path copy = sentDir().resolve(item.bundleId() + ".tel.gz");
            Files.copy(body(item), copy, StandardCopyOption.REPLACE_EXISTING);
            JsonObject line = new JsonObject();
            line.addProperty("account", item.account());
            line.addProperty("bundle_id", item.bundleId());
            line.addProperty("session_id", item.sessionId());
            line.addProperty("kind", item.kind());
            line.addProperty("created_at", TelemetryIds.formatInstant(item.createdAt()));
            line.addProperty("sent_at", TelemetryIds.formatInstant(now));
            line.addProperty("bytes", item.bytes());
            JsonArray cats = new JsonArray();
            item.categories().forEach(c -> cats.add(c.key()));
            line.add("categories", cats);
            List<JsonObject> lines = sentIndex();
            lines.add(line);
            trimSent(lines);
        } catch (IOException ignored) {
            // the copy is a convenience for viewing; the bundle was stored by the receiver either way
        }
        removeItem(item);
        State s = state();
        AccountState a = s.account(item.account());
        a.lastSentAt = now;
        // the seven-day suppression ledger advances only on stored:true (ZAR-641 T16)
        for (String fp : item.fingerprints()) {
            a.sentFingerprints.put(fp, now);
        }
        saveState();
    }

    /** True when a waiting item of the account already carries this handled-error fingerprint (pending suppression). */
    public synchronized boolean fingerprintPending(String account, String fingerprint) {
        for (OutboxItem i : items()) {
            if (i.account().equals(account) && i.fingerprints().contains(fingerprint)) {
                return true;
            }
        }
        return false;
    }

    /** True when {@code sent.jsonl} lists the bundle: the receiver stored it, so it is never sent again (R5). */
    public synchronized boolean sentListed(String bundleId) {
        for (JsonObject l : sentIndex()) {
            if (bundleId.equals(str(l, "bundle_id"))) {
                return true;
            }
        }
        return false;
    }

    /** True when the session's bundle was already stored: waiting in the outbox or listed as sent. */
    public synchronized boolean sessionStored(String sessionId) {
        if (findBySession(sessionId, OutboxItem.KIND_SESSION) != null
                || findBySession(sessionId, OutboxItem.KIND_RECOVERED) != null) {
            return true;
        }
        for (JsonObject l : sentIndex()) {
            if (sessionId.equals(str(l, "session_id"))) {
                return true;
            }
        }
        return false;
    }

    /** The {@code sent.jsonl} lines, oldest first. */
    public synchronized List<JsonObject> sentIndex() {
        List<JsonObject> out = new ArrayList<>();
        Path index = sentDir().resolve("sent.jsonl");
        if (!Files.exists(index)) {
            return out;
        }
        try {
            for (String l : Files.readAllLines(index, StandardCharsets.UTF_8)) {
                try {
                    JsonElement e = JsonParser.parseString(l);
                    if (e.isJsonObject()) {
                        out.add(e.getAsJsonObject());
                    }
                } catch (RuntimeException ignored) {
                    // a broken line is dropped at the next rewrite
                }
            }
        } catch (IOException ignored) {
            // unreadable index lists as empty
        }
        return out;
    }

    /** Rewrites {@code sent.jsonl} with {@code lines}, keeping the newest 5 within 2.5 MiB, and deletes copies not listed. */
    public synchronized void writeSentIndex(List<JsonObject> lines) {
        trimSent(new ArrayList<>(lines));
    }

    private void trimSent(List<JsonObject> lines) {
        while (lines.size() > SENT_MAX_ITEMS) {
            lines.remove(0);
        }
        long total = 0;
        for (JsonObject l : lines) {
            total += l.has("bytes") ? l.get("bytes").getAsLong() : 0;
        }
        while (total > SENT_MAX_BYTES && !lines.isEmpty()) {
            JsonObject first = lines.remove(0);
            total -= first.has("bytes") ? first.get("bytes").getAsLong() : 0;
        }
        StringBuilder b = new StringBuilder();
        Set<String> keep = new java.util.HashSet<>();
        for (JsonObject l : lines) {
            b.append(l).append('\n');
            keep.add(l.get("bundle_id").getAsString() + ".tel.gz");
        }
        try {
            Files.createDirectories(sentDir());
            writeAtomically(sentDir().resolve("sent.jsonl"), b.toString().getBytes(StandardCharsets.UTF_8));
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(sentDir(), "*.tel.gz")) {
                for (Path p : ds) {
                    if (!keep.contains(p.getFileName().toString())) {
                        deleteQuietly(p);
                    }
                }
            }
        } catch (IOException ignored) {
            // retried at the next send
        }
    }

    // ---- local ("Keep on this computer") ------------------------------------------------------------------------

    /** Writes {@code local/<acct8>-<session_id>.json.gz}, then keeps {@code local/} within 8 MiB, oldest first. */
    public synchronized boolean writeLocal(String account, String sessionId, byte[] gz) {
        try {
            Files.createDirectories(localDir());
            if (!writeAtomically(localFile(account, sessionId), gz)) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        List<Path> files = listFiles(localDir(), "*.json.gz");
        files.sort(Comparator.comparing(Outbox::mtime));
        long total = 0;
        for (Path p : files) {
            total += size(p);
        }
        for (Path p : files) {
            if (total <= LOCAL_MAX_BYTES) {
                break;
            }
            total -= size(p);
            deleteQuietly(p);
        }
        return true;
    }

    public Path localFile(String account, String name) {
        return localDir().resolve(TelemetryIds.acct8(account) + "-" + name + ".json.gz");
    }

    public List<Path> localFiles(String account) {
        List<Path> out = listFiles(localDir(), TelemetryIds.acct8(account) + "-*.json.gz");
        out.sort(Comparator.comparing(Outbox::mtime));
        return out;
    }

    // ---- spool --------------------------------------------------------------------------------------------------

    public Path spool(String sessionId) {
        return spoolDir().resolve(sessionId);
    }

    /**
     * Creates {@code spool/<session_id>/} and its {@code session.json} ({@code N(u)}, {@code iid}, session facts).
     * Keeps at most 3 spool folders: older folders other than {@code keepSessionId} are removed first.
     */
    public synchronized boolean createSpool(String sessionId, JsonObject sessionJson, @Nullable String keepSessionId) {
        try {
            Files.createDirectories(spoolDir());
            List<Path> folders = listDirs(spoolDir());
            folders.sort(Comparator.comparing(Outbox::mtime));
            int n = folders.size();
            for (Path f : folders) {
                if (n < SPOOL_MAX_FOLDERS) {
                    break;
                }
                String name = f.getFileName().toString();
                if (!name.equals(keepSessionId)) {
                    deleteTree(f);
                    n--;
                }
            }
            Files.createDirectories(spool(sessionId));
            return writeAtomically(spool(sessionId).resolve("session.json"),
                    sessionJson.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
    }

    public synchronized boolean writeSpoolFile(String sessionId, String name, byte[] bytes) {
        Path dir = spool(sessionId);
        return Files.isDirectory(dir) && writeAtomically(dir.resolve(name), bytes);
    }

    public synchronized @Nullable JsonObject readSpoolJson(String sessionId, String name) {
        Path p = spool(sessionId).resolve(name);
        try {
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            JsonElement e = JsonParser.parseString(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public synchronized void deleteSpool(String sessionId) {
        Path dir = spool(sessionId);
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            deleteTree(dir);
        }
    }

    /** Creates {@code spool/<session_id>/<name>/} (a diagnostics segment folder); false when it cannot be created. */
    public synchronized boolean createSpoolSubdir(String sessionId, String name) {
        Path dir = spool(sessionId);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            Files.createDirectories(dir.resolve(name));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Sub-folder names of {@code spool/<session_id>/} starting with {@code prefix}, sorted. */
    public synchronized List<String> spoolSubdirs(String sessionId, String prefix) {
        List<String> out = new ArrayList<>();
        for (Path p : listDirs(spool(sessionId))) {
            String n = p.getFileName().toString();
            if (n.startsWith(prefix)) {
                out.add(n);
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    /** Deletes {@code spool/<session_id>/<name>/}; true when it is gone. */
    public synchronized boolean deleteSpoolSubdir(String sessionId, String name) {
        Path dir = spool(sessionId).resolve(name);
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            deleteTree(dir);
        }
        return !Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
    }

    /** Deletes one file of a spool folder; true when it is gone. */
    public synchronized boolean deleteSpoolFile(String sessionId, String name) {
        Path p = spool(sessionId).resolve(name);
        deleteQuietly(p);
        return !Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    public synchronized List<String> spoolSessions() {
        List<String> out = new ArrayList<>();
        for (Path p : listDirs(spoolDir())) {
            out.add(p.getFileName().toString());
        }
        return out;
    }

    // ---- deletion notes (written by DeletionNote) --------------------------------------------------------------

    /** Removes a confirmed note; refuses anything that is not a direct child of {@code deletion/}. */
    public boolean deleteNote(Path note) {
        Path n = note.toAbsolutePath().normalize();
        if (!deletionDir().equals(n.getParent()) || !n.getFileName().toString().endsWith(".json")) {
            return false;
        }
        return deleteQuietly(n);
    }

    // ---- state.json ---------------------------------------------------------------------------------------------

    /** Per-account part of {@code state.json}. */
    public static final class AccountState {
        public final Map<String, Instant> sentFingerprints = new LinkedHashMap<>();
        public int droppedUnsent;
        public int droppedRecords;
        public int rejected;
        public @Nullable String lastRejectCode;
        public @Nullable Instant lastSentAt;
    }

    /**
     * {@code state.json}: instance fields plus per-account entries (plan 8.1, 6.3). The Diagnostics grants (ZAR-656
     * R1) are the authority of crash data found at the next start: the grant this run started under, the latest grant
     * of the run (saved at every alive mark and consent change), and when the run ended; {@code runTag} is the run tag
     * of the run that recorded them (ZAR-673 T1): only a crash report whose whole file carries exactly that tag is that
     * run's (no earlier run's log file is read, ZAR-676 R4-T1). {@code authorityUntil} is the start of the first later
     * run, after which that authority covers nothing
     * (ZAR-669 S1, kept as extra safety); opaque to this class. Never sent.
     */
    public static final class State {
        public @Nullable JsonObject openSession;
        public @Nullable Instant gameStartedAt;
        public @Nullable Instant lastAliveAt;
        public @Nullable String lastAliveAccount;
        public boolean diagnosticsOnAtLastAlive;
        public @Nullable JsonObject diagGrant;
        public @Nullable JsonObject runDiagGrant;
        public @Nullable String runTag;
        public @Nullable Instant runEndedAt;
        public @Nullable Instant authorityUntil;
        public final List<String> crashHashes = new ArrayList<>();
        public @Nullable String modTooOldVersion;
        public final Map<String, AccountState> accounts = new LinkedHashMap<>();

        public AccountState account(String normalized) {
            return accounts.computeIfAbsent(normalized, k -> new AccountState());
        }

        public void addCrashHash(String hash) {
            crashHashes.remove(hash);
            crashHashes.add(hash);
            while (crashHashes.size() > MAX_CRASH_HASHES) {
                crashHashes.remove(0);
            }
        }
    }

    public synchronized boolean stateExists() {
        return Files.exists(stateFile());
    }

    /** The in-memory state (read once from disk; an unreadable file starts empty). */
    public synchronized State state() {
        if (state == null) {
            state = readState();
        }
        return state;
    }

    /** Re-reads {@code state.json} from disk (after another writer, e.g. the wiper, changed it). */
    public synchronized void reloadState() {
        state = null;
    }

    public synchronized boolean saveState() {
        State s = state();
        JsonObject j = new JsonObject();
        j.addProperty("schema", 1);
        j.add("open_session", s.openSession);
        j.addProperty("game_started_at", s.gameStartedAt == null ? null : TelemetryIds.formatInstant(s.gameStartedAt));
        j.addProperty("last_alive_at", s.lastAliveAt == null ? null : TelemetryIds.formatInstant(s.lastAliveAt));
        j.addProperty("last_alive_account", s.lastAliveAccount);
        j.addProperty("diagnostics_on_at_last_alive", s.diagnosticsOnAtLastAlive);
        j.add("diag_grant", s.diagGrant);
        j.add("diag_grant_run_start", s.runDiagGrant);
        j.addProperty("run_tag", s.runTag);
        j.addProperty("run_ended_at", s.runEndedAt == null ? null : TelemetryIds.formatInstant(s.runEndedAt));
        j.addProperty("authority_until", s.authorityUntil == null ? null : TelemetryIds.formatInstant(s.authorityUntil));
        JsonArray hashes = new JsonArray();
        s.crashHashes.forEach(hashes::add);
        j.add("crash_hashes", hashes);
        j.addProperty("mod_too_old_version", s.modTooOldVersion);
        JsonObject accs = new JsonObject();
        for (Map.Entry<String, AccountState> e : s.accounts.entrySet()) {
            AccountState a = e.getValue();
            JsonObject aj = new JsonObject();
            JsonObject fps = new JsonObject();
            a.sentFingerprints.forEach((k, v) -> fps.addProperty(k, TelemetryIds.formatInstant(v)));
            aj.add("sent_fingerprints", fps);
            aj.addProperty("dropped_unsent", a.droppedUnsent);
            aj.addProperty("dropped_records", a.droppedRecords);
            aj.addProperty("rejected", a.rejected);
            aj.addProperty("last_reject_code", a.lastRejectCode);
            aj.addProperty("last_sent_at", a.lastSentAt == null ? null : TelemetryIds.formatInstant(a.lastSentAt));
            accs.add(e.getKey(), aj);
        }
        j.add("accounts", accs);
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            return false;
        }
        return writeAtomically(stateFile(), j.toString().getBytes(StandardCharsets.UTF_8));
    }

    private State readState() {
        State s = new State();
        Path f = stateFile();
        if (!Files.exists(f)) {
            return s;
        }
        try {
            JsonObject j = JsonParser.parseString(new String(Files.readAllBytes(f), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            s.openSession = j.has("open_session") && j.get("open_session").isJsonObject()
                    ? j.getAsJsonObject("open_session") : null;
            s.gameStartedAt = TelemetryIds.parseInstant(str(j, "game_started_at"));
            s.lastAliveAt = TelemetryIds.parseInstant(str(j, "last_alive_at"));
            s.lastAliveAccount = TelemetryIds.normalize(str(j, "last_alive_account"));
            s.diagnosticsOnAtLastAlive = j.has("diagnostics_on_at_last_alive")
                    && j.get("diagnostics_on_at_last_alive").getAsBoolean();
            s.diagGrant = j.has("diag_grant") && j.get("diag_grant").isJsonObject() ? j.getAsJsonObject("diag_grant") : null;
            s.runDiagGrant = j.has("diag_grant_run_start") && j.get("diag_grant_run_start").isJsonObject()
                    ? j.getAsJsonObject("diag_grant_run_start") : null;
            String tag = str(j, "run_tag");
            s.runTag = tag != null && tag.matches("[0-9a-f]{32}") ? tag : null;
            s.runEndedAt = TelemetryIds.parseInstant(str(j, "run_ended_at"));
            s.authorityUntil = TelemetryIds.parseInstant(str(j, "authority_until"));
            if (j.has("crash_hashes") && j.get("crash_hashes").isJsonArray()) {
                for (JsonElement e : j.getAsJsonArray("crash_hashes")) {
                    s.addCrashHash(e.getAsString());
                }
            }
            s.modTooOldVersion = str(j, "mod_too_old_version");
            if (j.has("accounts") && j.get("accounts").isJsonObject()) {
                for (Map.Entry<String, JsonElement> e : j.getAsJsonObject("accounts").entrySet()) {
                    String n = TelemetryIds.normalize(e.getKey());
                    if (n == null || !e.getValue().isJsonObject()) {
                        continue;
                    }
                    JsonObject aj = e.getValue().getAsJsonObject();
                    AccountState a = s.account(n);
                    if (aj.has("sent_fingerprints") && aj.get("sent_fingerprints").isJsonObject()) {
                        for (Map.Entry<String, JsonElement> fp : aj.getAsJsonObject("sent_fingerprints").entrySet()) {
                            Instant at = TelemetryIds.parseInstant(fp.getValue().getAsString());
                            if (at != null) {
                                a.sentFingerprints.put(fp.getKey(), at);
                            }
                        }
                    }
                    a.droppedUnsent = intOr(aj, "dropped_unsent");
                    a.droppedRecords = intOr(aj, "dropped_records");
                    a.rejected = intOr(aj, "rejected");
                    a.lastRejectCode = str(aj, "last_reject_code");
                    a.lastSentAt = TelemetryIds.parseInstant(str(aj, "last_sent_at"));
                }
            }
        } catch (IOException | RuntimeException e) {
            return new State();
        }
        return s;
    }

    private void countDropped(String account) {
        state().account(account).droppedUnsent++;
        saveState();
    }

    // ---- crash authority boundary (ZAR-669 S1) -------------------------------------------------------------------

    private static final String AUTHORITY_VOID_PREFIX = "authority-void-";

    private Path authorityVoidFile(Instant lastAliveAt) {
        return root.resolve(AUTHORITY_VOID_PREFIX + lastAliveAt.toEpochMilli());
    }

    /**
     * Voids the crash authority recorded with {@code lastAliveAt} when its boundary could not be saved into
     * {@code state.json}: an empty marker next to it, so a failed boundary never leaves the authority in force (fail
     * closed). True when the marker is on disk. It names only a time; nothing personal is written.
     */
    public synchronized boolean voidAuthority(Instant lastAliveAt) {
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            return false;
        }
        return writeAtomically(authorityVoidFile(lastAliveAt), new byte[0]);
    }

    /** True when the crash authority recorded with {@code lastAliveAt} was voided. */
    public synchronized boolean authorityVoided(Instant lastAliveAt) {
        return Files.exists(authorityVoidFile(lastAliveAt), LinkOption.NOFOLLOW_LINKS);
    }

    /** Removes the markers of authorities no longer recorded; call only once a newer authority is on disk. */
    public synchronized void clearAuthorityVoids(@Nullable Instant kept) {
        String keep = kept == null ? null : AUTHORITY_VOID_PREFIX + kept.toEpochMilli();
        for (Path p : listFiles(root, AUTHORITY_VOID_PREFIX + "*")) {
            if (!p.getFileName().toString().equals(keep)) {
                deleteQuietly(p);
            }
        }
    }

    // ---- export ("Export a readable copy") ----------------------------------------------------------------------

    /** Result of {@link #export}. */
    public record Export(boolean ok, @Nullable Path folder, boolean truncated) {}

    /**
     * Writes {@code export/<timestamp>-<acct8>/}: a decompressed copy of the account's outbox items, {@code local/}
     * files and {@code sent/} copies, at most 16 MiB expanded (then a note file and stop); keeps at most 3 exports.
     */
    public synchronized Export export(String account, Instant now) {
        Path folder = exportDir().resolve(EXPORT_STAMP.format(now) + "-" + TelemetryIds.acct8(account));
        long[] budget = {EXPORT_MAX_BYTES};
        boolean truncated = false;
        try {
            Files.createDirectories(folder);
            for (OutboxItem i : items()) {
                if (i.account().equals(account) && !truncated) {
                    truncated = !copyExpanded(body(i), folder.resolve("waiting-" + i.kind() + "-" + i.bundleId() + ".txt"), budget);
                }
            }
            for (Path p : localFiles(account)) {
                if (!truncated) {
                    String name = p.getFileName().toString().replace(".json.gz", ".json");
                    truncated = !copyExpanded(p, folder.resolve("local-" + name), budget);
                }
            }
            for (JsonObject l : sentIndex()) {
                if (!truncated && account.equals(str(l, "account"))) {
                    Path copy = sentDir().resolve(str(l, "bundle_id") + ".tel.gz");
                    if (Files.exists(copy)) {
                        truncated = !copyExpanded(copy, folder.resolve("sent-" + str(l, "kind") + "-" + str(l, "bundle_id") + ".txt"), budget);
                    }
                }
            }
            if (truncated) {
                writeAtomically(folder.resolve("export_truncated.json"),
                        ("{\"truncated\":true,\"cap_bytes\":" + EXPORT_MAX_BYTES + "}").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            return new Export(false, null, truncated);
        }
        List<Path> exports = listDirs(exportDir());
        exports.sort(Comparator.comparing(p -> p.getFileName().toString()));
        while (exports.size() > EXPORT_MAX_FOLDERS) {
            Path oldest = exports.remove(0);
            if (!oldest.equals(folder)) {
                deleteTree(oldest);
            }
        }
        return new Export(true, folder, truncated);
    }

    /** Expands a (multi-member) gzip file into {@code target} within the remaining budget; false when the budget ran out. */
    private static boolean copyExpanded(Path gz, Path target, long[] budget) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean complete = true;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(gz))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > budget[0]) {
                    out.write(buf, 0, (int) Math.max(0, budget[0] - out.size()));
                    complete = false;
                    break;
                }
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            // a damaged file exports what could be read
        }
        budget[0] -= out.size();
        writeAtomically(target, out.toByteArray());
        return complete;
    }

    // ---- startup cleanup ----------------------------------------------------------------------------------------

    /**
     * At runtime start (only when telemetry runs): deletes stale {@code *.tmp} older than 1 h in {@code outbox/},
     * {@code spool/} and {@code deletion/}; orphan bodies/sidecars older than 1 h; exports and local files older
     * than 30 days; and outbox items past 30 days or 8 attempts (counted).
     */
    public synchronized void startupCleanup(Instant now) {
        Instant staleBefore = now.minus(STALE_TMP_AGE);
        for (Path dir : List.of(outboxDir(), spoolDir(), deletionDir())) {
            deleteStaleTmp(dir, staleBefore);
        }
        for (Path p : listFiles(outboxDir(), "*")) {
            String name = p.getFileName().toString();
            if (mtime(p).isAfter(staleBefore)) {
                continue;
            }
            if (name.endsWith(".tel.gz")) {
                Path meta = p.resolveSibling(name.substring(0, name.length() - ".tel.gz".length()) + ".meta.json");
                if (!Files.exists(meta) || readMeta(meta) == null) {
                    deleteQuietly(meta);
                    deleteQuietly(p);
                }
            } else if (name.endsWith(".meta.json")) {
                Path body = p.resolveSibling(name.substring(0, name.length() - ".meta.json".length()) + ".tel.gz");
                if (!Files.exists(body)) {
                    deleteQuietly(p);
                }
            }
        }
        Instant ageLimit = now.minus(MAX_AGE);
        for (Path p : listDirs(exportDir())) {
            if (mtime(p).isBefore(ageLimit)) {
                deleteTree(p);
            }
        }
        for (Path p : listFiles(localDir(), "*.json.gz")) {
            if (mtime(p).isBefore(ageLimit)) {
                deleteQuietly(p);
            }
        }
        dropExpired(now);
    }

    private void deleteStaleTmp(Path dir, Instant staleBefore) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && file.getFileName().toString().endsWith(".tmp")
                            && attrs.lastModifiedTime().toInstant().isBefore(staleBefore)) {
                        deleteQuietly(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // retried at the next start
        }
    }

    // ---- file helpers -------------------------------------------------------------------------------------------

    /** tmp (sibling {@code <name>.tmp}) -> {@code force} -> atomic replace. False on any failure. */
    public static boolean writeAtomically(Path target, byte[] bytes) {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        if (TelemetryFaults.writeFails(target)) {
            return false;
        }
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Deletes a folder tree under this layout's root without following links. */
    void deleteTree(Path dir) {
        Path d = dir.toAbsolutePath().normalize();
        if (!d.startsWith(root) || d.equals(root)) {
            return;
        }
        try {
            Files.walkFileTree(d, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    deleteQuietly(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path sub, IOException exc) {
                    deleteQuietly(sub);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // best effort; retried at the next start
        }
    }

    private static boolean deleteQuietly(Path p) {
        if (TelemetryFaults.deleteFails(p)) {
            return false;
        }
        try {
            return Files.deleteIfExists(p);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private @Nullable OutboxItem readMeta(Path meta) {
        try {
            if (!Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS) || Files.size(meta) > 16384) {
                return null;
            }
            JsonElement e = JsonParser.parseString(new String(Files.readAllBytes(meta), StandardCharsets.UTF_8));
            OutboxItem item = e.isJsonObject() ? OutboxItem.fromJson(e.getAsJsonObject()) : null;
            String expected = meta.getFileName().toString().replace(".meta.json", "");
            return item != null && item.bundleId().equals(expected) ? item : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static List<Path> listFiles(Path dir, String glob) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.add(p);
                }
            }
        } catch (IOException ignored) {
            // lists as empty
        }
        return out;
    }

    static List<Path> listDirs(Path dir) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.add(p);
                }
            }
        } catch (IOException ignored) {
            // lists as empty
        }
        return out;
    }

    static Instant mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toInstant();
        } catch (IOException e) {
            return Instant.EPOCH;
        }
    }

    static long size(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static int intOr(JsonObject j, String key) {
        JsonElement e = j.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsInt() : 0;
    }

    private static @Nullable String str(JsonObject j, String key) {
        JsonElement e = j.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    /** Category keys of a sent-index line. */
    public static Set<TelemetryCategory> categoriesOf(JsonObject line) {
        Set<TelemetryCategory> out = EnumSet.noneOf(TelemetryCategory.class);
        if (line.has("categories") && line.get("categories").isJsonArray()) {
            for (JsonElement e : line.getAsJsonArray("categories")) {
                TelemetryCategory c = TelemetryCategory.fromKey(e.getAsString());
                if (c != null) {
                    out.add(c);
                }
            }
        }
        return out;
    }
}
