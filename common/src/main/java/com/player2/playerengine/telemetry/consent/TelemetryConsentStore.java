package com.player2.playerengine.telemetry.consent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryIds;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * This instance's telemetry choices, per account (plan section 5.2): {@code <gameDir>/playerengine/telemetry_consent.json},
 * schema 2, written with tmp + force + atomic replace. Only the player, through the Telemetry tab, changes it; no
 * config key, command, server setting or packet can. A failed write keeps the previous choices in memory and on disk
 * and sets {@link #writeFailed()} ({@code status.consent_write_failed}).
 *
 * <p>The former "Keep on this computer" choice (telemetry-qa-plan D1, D2): a stored {@code local} reads as Off, and
 * the categories that held it are remembered (memory only) until {@link #rewriteRetiredModes} writes {@code "off"} for
 * them with the normal Off bookkeeping. This alone asks nobody again ({@code consent_version} is not touched).
 *
 * <p>Owner-question defaults live here as constants (plan section 27): {@link #DISCARD_UNSENT_ON_ACCOUNT_FILE_READ_FAILURE}
 * (Q19), {@link #PER_ACCOUNT_CHOICES} (Q20) and {@link #REENABLE_NOTICE_DAYS} (Q21).
 */
public final class TelemetryConsentStore {
    public static final String FILE_NAME = "telemetry_consent.json";
    /** {@code consent_version} (plan 4.5); bump when disclosures, categories, fields or recipients change materially. */
    public static final int CONSENT_VERSION = 1;
    /** Q19 default (a): an unreadable account file sets the choices Off and discards unsent data like any change to Off. */
    public static final boolean DISCARD_UNSENT_ON_ACCOUNT_FILE_READ_FAILURE = true;
    /** Q20 default (a): choices are kept per account inside the instance; false would share one entry per instance. */
    public static final boolean PER_ACCOUNT_CHOICES = true;
    /** Q21 default: text C precedes turning usage data on while the account file's date is at most this many days old. */
    public static final int REENABLE_NOTICE_DAYS = 60;

    static final int SCHEMA = 2;
    static final int MAX_PRIOR_IIDS = 8;
    private static final String SHARED_ENTRY_KEY = "instance";
    /** The stored value of the removed "Keep on this computer" choice; read only to retire it (telemetry-qa-plan D2). */
    static final String RETIRED_LOCAL_KEY = "local";

    /** The {@code consent_version} in which each category's disclosure last changed (new or changed -> starts Off). */
    private static final Map<TelemetryCategory, Integer> CHANGED_IN_VERSION = new EnumMap<>(TelemetryCategory.class);

    static {
        for (TelemetryCategory c : TelemetryCategory.values()) {
            CHANGED_IN_VERSION.put(c, 1);
        }
    }

    /** {@code last_deletion}: set after a confirmed request; cleared when the account turns usage data on again. */
    public record LastDeletion(String scope, Instant requestedAt, Instant receivedLocalAt) {}

    /**
     * One account's entry in this instance. Instances are copies; change them with {@link #commit}.
     *
     * <p>Consent generations (ZAR-641 revision contract, "Authority"): every committed change of a category advances
     * its {@code generation} (strictly increasing across the account's categories), and a change to Off also sets its
     * {@code off generation}. Records, spool partitions and diagnostics segments carry the generation they were
     * captured under: Send data is valid only while the category's generation is unchanged and still Send. Local
     * bookkeeping only; never sent.
     */
    public static final class Entry {
        public int consentVersion = CONSENT_VERSION;
        public final EnumMap<TelemetryCategory, TelemetryMode> categories = new EnumMap<>(TelemetryCategory.class);
        public final EnumMap<TelemetryCategory, Instant> changedAt = new EnumMap<>(TelemetryCategory.class);
        public final EnumMap<TelemetryCategory, Long> generations = new EnumMap<>(TelemetryCategory.class);
        public final EnumMap<TelemetryCategory, Long> offGenerations = new EnumMap<>(TelemetryCategory.class);
        public @Nullable Instant optInAt;
        public @Nullable String consentId;
        public @Nullable Instant consentAt;
        public @Nullable String iid;
        public final List<String> priorIids = new ArrayList<>();
        public @Nullable LastDeletion lastDeletion;

        public Entry() {
            for (TelemetryCategory c : TelemetryCategory.values()) {
                categories.put(c, TelemetryMode.OFF);
            }
        }

        public Entry copy() {
            Entry e = new Entry();
            e.consentVersion = consentVersion;
            e.categories.putAll(categories);
            e.changedAt.putAll(changedAt);
            e.generations.putAll(generations);
            e.offGenerations.putAll(offGenerations);
            e.optInAt = optInAt;
            e.consentId = consentId;
            e.consentAt = consentAt;
            e.iid = iid;
            e.priorIids.addAll(priorIids);
            e.lastDeletion = lastDeletion;
            return e;
        }

        public TelemetryMode mode(TelemetryCategory c) {
            return categories.getOrDefault(c, TelemetryMode.OFF);
        }

        public boolean anyOn() {
            for (TelemetryMode m : categories.values()) {
                if (m != TelemetryMode.OFF) {
                    return true;
                }
            }
            return false;
        }

        public boolean anySend() {
            return categories.containsValue(TelemetryMode.SEND);
        }

        public long generation(TelemetryCategory c) {
            return generations.getOrDefault(c, 0L);
        }

        public long offGeneration(TelemetryCategory c) {
            return offGenerations.getOrDefault(c, 0L);
        }

        /** Sets one category; a real change records {@code changed_at} and advances the generation(s). */
        public void set(TelemetryCategory c, TelemetryMode m, Instant now) {
            if (mode(c) == m) {
                return;
            }
            long g = nextGeneration();
            categories.put(c, m);
            changedAt.put(c, now);
            generations.put(c, g);
            if (m == TelemetryMode.OFF) {
                offGenerations.put(c, g);
            }
        }

        /**
         * Retires a former {@code local} choice of {@code c} (telemetry-qa-plan D2): like the Off branch of {@link #set}
         * ({@code changed_at}, a new generation that is also the off generation) but without its early return, because
         * parsing already made the category Off in memory.
         */
        public void retireToOff(TelemetryCategory c, Instant now) {
            long g = nextGeneration();
            categories.put(c, TelemetryMode.OFF);
            changedAt.put(c, now);
            generations.put(c, g);
            offGenerations.put(c, g);
        }

        private long nextGeneration() {
            long max = 0;
            for (long g : generations.values()) {
                max = Math.max(max, g);
            }
            for (long g : offGenerations.values()) {
                max = Math.max(max, g);
            }
            return max + 1;
        }

        /** Every category Off; for deletions and the account-file rule also clears {@code iid}, {@code prior_iids}, {@code opt_in_at}. */
        public void allOff(Instant now, boolean deletion) {
            for (TelemetryCategory c : TelemetryCategory.values()) {
                set(c, TelemetryMode.OFF, now);
            }
            if (deletion) {
                iid = null;
                priorIids.clear();
                optInAt = null;
                consentId = null;
                consentAt = null;
            }
        }
    }

    /** The settings file is small; a larger one is treated as unreadable (bounded read, T12). */
    static final long MAX_FILE_BYTES = 256 * 1024;

    private final Path file;
    private final String instanceCheck;
    private final Object writeLock = new Object();
    private final Map<String, Entry> accounts = new LinkedHashMap<>();
    /** Per entry key: the categories whose stored value was the retired {@code local} (memory only, never written). */
    private final Map<String, Set<TelemetryCategory>> retiredLocal = new LinkedHashMap<>();
    private boolean writeFailed;
    private boolean loadFailed;

    private TelemetryConsentStore(Path file, String instanceCheck) {
        this.file = file;
        this.instanceCheck = instanceCheck;
    }

    /** Reads the file if present (never writes). A moved or copied folder moves each {@code iid} to {@code prior_iids}. */
    public static TelemetryConsentStore load(Path playerengineRoot, String instanceCheck) {
        TelemetryConsentStore store = new TelemetryConsentStore(playerengineRoot.resolve(FILE_NAME), instanceCheck);
        store.readFile();
        return store;
    }

    public Path file() {
        return file;
    }

    /** Key of an account's entry ({@code N(u)}; one shared entry if {@link #PER_ACCOUNT_CHOICES} were false). */
    static String entryKey(String normalized) {
        return PER_ACCOUNT_CHOICES ? normalized : SHARED_ENTRY_KEY;
    }

    public synchronized Entry entry(String normalized) {
        Entry e = accounts.get(entryKey(normalized));
        return e == null ? new Entry() : e.copy();
    }

    public synchronized boolean hasEntry(String normalized) {
        return accounts.containsKey(entryKey(normalized));
    }

    public synchronized Map<TelemetryCategory, TelemetryMode> choices(String normalized) {
        return new EnumMap<>(entry(normalized).categories);
    }

    public synchronized TelemetryMode mode(String normalized, TelemetryCategory category) {
        Entry e = accounts.get(entryKey(normalized));
        return e == null ? TelemetryMode.OFF : e.mode(category);
    }

    /** The writer/recorder gate (plan 5.3): true when the category's current state is at least {@code required}. */
    public synchronized boolean allows(String normalized, TelemetryCategory category, TelemetryMode required) {
        return mode(normalized, category).atLeast(required) && required != TelemetryMode.OFF;
    }

    public synchronized boolean anyOn(String normalized) {
        Entry e = accounts.get(entryKey(normalized));
        return e != null && e.anyOn();
    }

    /** Accounts of this instance with any category not Off. */
    public synchronized Set<String> accountsWithAnyOn() {
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, Entry> e : accounts.entrySet()) {
            if (e.getValue().anyOn()) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** Categories that need a new choice after a {@code consent_version} bump (they start Off until chosen). */
    public synchronized Set<TelemetryCategory> needingNewChoice(String normalized) {
        Entry e = accounts.get(entryKey(normalized));
        if (e == null || e.consentVersion >= CONSENT_VERSION) {
            return Set.of();
        }
        Set<TelemetryCategory> out = EnumSet.noneOf(TelemetryCategory.class);
        for (TelemetryCategory c : TelemetryCategory.values()) {
            if (CHANGED_IN_VERSION.get(c) > e.consentVersion) {
                out.add(c);
            }
        }
        return Collections.unmodifiableSet(out);
    }

    /** True while a stored {@code local} choice still waits for {@link #rewriteRetiredModes}. */
    public synchronized boolean hasRetiredModes() {
        return !retiredLocal.isEmpty();
    }

    /**
     * Rewrites every remembered {@code local} choice (all accounts) as {@code "off"}: {@link Entry#retireToOff} per
     * category, then one atomic write ({@link #writeFile}). The remembered sets are cleared only after a successful
     * write. A failed write changes nothing: memory stays Off (fail closed) and the next start retries. Does not touch
     * {@code consent_version}. Returns true when the file was rewritten.
     */
    public boolean rewriteRetiredModes(Instant now) {
        synchronized (writeLock) {
            Map<String, Entry> next;
            Map<String, Set<TelemetryCategory>> retired;
            synchronized (this) {
                if (retiredLocal.isEmpty()) {
                    return false;
                }
                retired = new LinkedHashMap<>(retiredLocal);
                next = new LinkedHashMap<>();
                for (Map.Entry<String, Entry> a : accounts.entrySet()) {
                    Entry e = a.getValue().copy();
                    for (TelemetryCategory c : retired.getOrDefault(a.getKey(), Set.of())) {
                        if (e.mode(c) == TelemetryMode.OFF) { // never narrows a choice made since the load
                            e.retireToOff(c, now);
                        }
                    }
                    next.put(a.getKey(), e);
                }
            }
            boolean ok = writeFile(next);
            synchronized (this) {
                if (!ok) {
                    return false;
                }
                for (String key : retired.keySet()) {
                    Entry e = next.get(key);
                    if (e != null) {
                        accounts.put(key, e.copy());
                    }
                }
                retiredLocal.clear();
                return true;
            }
        }
    }

    public synchronized boolean writeFailed() {
        return writeFailed;
    }

    public synchronized boolean loadFailed() {
        return loadFailed;
    }

    /**
     * Writes the file with {@code entry} as the account's new entry. On success the in-memory copy is replaced; on
     * failure nothing changes and {@link #writeFailed()} is set (the recorder reads memory only after a good write).
     * The disk write runs outside the monitor the client-thread readers use, so a slow disk never blocks them (T12);
     * writers are serialized by their own lock (in practice only the telemetry thread writes).
     */
    public boolean commit(String normalized, Entry entry) {
        String key = entryKey(normalized);
        Entry copy = entry.copy();
        synchronized (writeLock) {
            Map<String, Entry> next;
            synchronized (this) {
                next = new LinkedHashMap<>(accounts);
            }
            next.put(key, copy);
            boolean ok = writeFile(next);
            synchronized (this) {
                if (!ok) {
                    writeFailed = true;
                    return false;
                }
                accounts.put(key, copy.copy());
                writeFailed = false;
                return true;
            }
        }
    }

    /** Memory-only change when the write fails but the change must still stop collection (deletion, account-file rule). */
    public synchronized void forceInMemory(String normalized, Entry entry) {
        accounts.put(entryKey(normalized), entry.copy());
    }

    private void readFile() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                throw new IOException("settings file too large");
            }
            JsonElement root = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            JsonObject o = root.getAsJsonObject();
            JsonObject accs = o.has("accounts") && o.get("accounts").isJsonObject()
                    ? o.getAsJsonObject("accounts") : new JsonObject();
            boolean moved = !instanceCheck.equals(string(o, "instance_check"));
            for (Map.Entry<String, JsonElement> a : accs.entrySet()) {
                String key = a.getKey();
                if (PER_ACCOUNT_CHOICES && TelemetryIds.normalize(key) == null || !a.getValue().isJsonObject()) {
                    continue;
                }
                Set<TelemetryCategory> retired = EnumSet.noneOf(TelemetryCategory.class);
                Entry e = parseEntry(a.getValue().getAsJsonObject(), retired);
                if (moved && e.iid != null) {
                    addPrior(e, e.iid);
                    e.iid = null;
                }
                String entryKey = PER_ACCOUNT_CHOICES ? TelemetryIds.normalize(key) : key;
                accounts.put(entryKey, e);
                if (!retired.isEmpty()) {
                    retiredLocal.put(entryKey, retired);
                }
            }
        } catch (IOException | RuntimeException e) {
            loadFailed = true;
            accounts.clear();
            retiredLocal.clear();
        }
    }

    static void addPrior(Entry e, String iid) {
        e.priorIids.remove(iid);
        e.priorIids.add(iid);
        while (e.priorIids.size() > MAX_PRIOR_IIDS) {
            e.priorIids.remove(0);
        }
    }

    /** {@code retired} receives the categories stored as the retired {@code local} (they parse to Off). */
    private static Entry parseEntry(JsonObject j, Set<TelemetryCategory> retired) {
        Entry e = new Entry();
        e.consentVersion = j.has("consent_version") && j.get("consent_version").isJsonPrimitive()
                ? j.get("consent_version").getAsInt() : CONSENT_VERSION;
        JsonObject cats = j.has("categories") && j.get("categories").isJsonObject() ? j.getAsJsonObject("categories") : null;
        JsonObject changed = j.has("changed_at") && j.get("changed_at").isJsonObject() ? j.getAsJsonObject("changed_at") : null;
        for (TelemetryCategory c : TelemetryCategory.values()) {
            String stored = cats == null ? null : string(cats, c.key());
            if (RETIRED_LOCAL_KEY.equals(stored)) {
                retired.add(c); // the former "Keep on this computer" choice: Off now, rewritten as "off" at start (D2)
            }
            TelemetryMode m = TelemetryMode.fromKey(stored);
            // A category whose disclosure changed after the version this entry was chosen under starts Off (plan 5.3).
            if (m == null || CHANGED_IN_VERSION.get(c) > e.consentVersion) {
                m = TelemetryMode.OFF;
            }
            e.categories.put(c, m);
            Instant at = changed == null ? null : TelemetryIds.parseInstant(string(changed, c.key()));
            if (at != null) {
                e.changedAt.put(c, at);
            }
        }
        JsonObject gens = j.has("generations") && j.get("generations").isJsonObject() ? j.getAsJsonObject("generations") : null;
        for (TelemetryCategory c : TelemetryCategory.values()) {
            JsonObject g = gens != null && gens.has(c.key()) && gens.get(c.key()).isJsonObject()
                    ? gens.getAsJsonObject(c.key()) : null;
            long gen = g == null ? 0 : nonNegative(g, "gen");
            long off = g == null ? 0 : Math.min(gen, nonNegative(g, "off"));
            if (gen > 0) {
                e.generations.put(c, gen);
            }
            if (off > 0) {
                e.offGenerations.put(c, off);
            }
        }
        e.optInAt = TelemetryIds.parseInstant(string(j, "opt_in_at"));
        e.consentId = TelemetryIds.isUuid4(string(j, "consent_id")) ? string(j, "consent_id") : null;
        e.consentAt = TelemetryIds.parseInstant(string(j, "consent_at"));
        e.iid = TelemetryIds.isUuid4(string(j, "iid")) ? string(j, "iid") : null;
        if (j.has("prior_iids") && j.get("prior_iids").isJsonArray()) {
            for (JsonElement p : j.getAsJsonArray("prior_iids")) {
                if (p.isJsonPrimitive() && TelemetryIds.isUuid4(p.getAsString())) {
                    addPrior(e, p.getAsString());
                }
            }
        }
        if (j.has("last_deletion") && j.get("last_deletion").isJsonObject()) {
            JsonObject d = j.getAsJsonObject("last_deletion");
            String scope = string(d, "scope");
            Instant req = TelemetryIds.parseInstant(string(d, "requested_at"));
            Instant rec = TelemetryIds.parseInstant(string(d, "received_local_at"));
            if (scope != null && req != null && rec != null) {
                e.lastDeletion = new LastDeletion(scope, req, rec);
            }
        }
        return e;
    }

    private boolean writeFile(Map<String, Entry> entries) {
        JsonObject root = new JsonObject();
        root.addProperty("schema", SCHEMA);
        root.addProperty("instance_check", instanceCheck);
        JsonObject accs = new JsonObject();
        for (Map.Entry<String, Entry> a : entries.entrySet()) {
            accs.add(a.getKey(), toJson(a.getValue()));
        }
        root.add("accounts", accs);
        Path tmp = file.resolveSibling(FILE_NAME + ".tmp");
        if (com.player2.playerengine.telemetry.TelemetryFaults.writeFails(file)) {
            return false;
        }
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(root.toString().getBytes(StandardCharsets.UTF_8));
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static JsonObject toJson(Entry e) {
        JsonObject j = new JsonObject();
        j.addProperty("consent_version", e.consentVersion);
        JsonObject cats = new JsonObject();
        JsonObject changed = new JsonObject();
        for (TelemetryCategory c : TelemetryCategory.values()) {
            cats.addProperty(c.key(), e.mode(c).key());
            Instant at = e.changedAt.get(c);
            if (at != null) {
                changed.addProperty(c.key(), TelemetryIds.formatInstant(at));
            }
        }
        j.add("categories", cats);
        j.add("changed_at", changed);
        JsonObject gens = new JsonObject();
        for (TelemetryCategory c : TelemetryCategory.values()) {
            if (e.generation(c) > 0) {
                JsonObject g = new JsonObject();
                g.addProperty("gen", e.generation(c));
                g.addProperty("off", e.offGeneration(c));
                gens.add(c.key(), g);
            }
        }
        j.add("generations", gens);
        j.add("opt_in_at", instantOrNull(e.optInAt));
        j.add("consent_id", e.consentId == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(e.consentId));
        j.add("consent_at", instantOrNull(e.consentAt));
        j.add("iid", e.iid == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(e.iid));
        JsonArray prior = new JsonArray();
        e.priorIids.forEach(prior::add);
        j.add("prior_iids", prior);
        if (e.lastDeletion == null) {
            j.add("last_deletion", JsonNull.INSTANCE);
        } else {
            JsonObject d = new JsonObject();
            d.addProperty("scope", e.lastDeletion.scope());
            d.addProperty("requested_at", TelemetryIds.formatInstant(e.lastDeletion.requestedAt()));
            d.addProperty("received_local_at", TelemetryIds.formatInstant(e.lastDeletion.receivedLocalAt()));
            j.add("last_deletion", d);
        }
        return j;
    }

    private static JsonElement instantOrNull(@Nullable Instant at) {
        return at == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(TelemetryIds.formatInstant(at));
    }

    private static long nonNegative(JsonObject o, String key) {
        JsonElement e = o.get(key);
        try {
            return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? Math.max(0, e.getAsLong()) : 0;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private static @Nullable String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }
}
