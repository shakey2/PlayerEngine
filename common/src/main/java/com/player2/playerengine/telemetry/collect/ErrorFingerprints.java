package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Counts the mod-involving WARN and ERROR events of one session by fingerprint, for the {@code log_error_summary}
 * event ({@code top_fingerprints}: at most 5 of {@code {fp, n, logger}}) and for the one handled {@code $exception}
 * (the most frequent mod-involving ERROR that has a stack trace). Bounded: at most 256 fingerprints are tracked and the
 * exception data of at most 32 of them is kept; the total counts stay complete. Not thread-safe (telemetry thread).
 */
final class ErrorFingerprints {

    static final int MAX_ENTRIES = 256;
    static final int MAX_DATA_ENTRIES = 32;
    static final int TOP = 5;

    static final class Entry {
        final String fp;
        final String logger;
        long n;
        boolean error;
        List<ExceptionData.Exc> chain;

        Entry(String fp, String logger) {
            this.fp = fp;
            this.logger = logger.length() > 128 ? logger.substring(0, 128) : logger;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private int withData;

    /**
     * Notes one event and returns its entry, or null when the table is full and the fingerprint is new.
     *
     * @param template the message template (digits collapsed) for events without a stack trace
     */
    Entry note(String logger, int level, String template, List<String> throwableLines) {
        String fp;
        List<ExceptionData.Exc> chain = null;
        if (!throwableLines.isEmpty()) {
            chain = ExceptionData.fromThrowableLines(throwableLines, "");
            fp = chain.isEmpty() ? ExceptionData.hash16(logger + "|" + template) : ExceptionData.fingerprint(chain);
        } else {
            fp = ExceptionData.hash16(logger + "|" + template);
        }
        Entry e = entries.get(fp);
        if (e == null) {
            if (entries.size() >= MAX_ENTRIES) {
                return null;
            }
            e = new Entry(fp, logger == null ? "" : logger);
            entries.put(fp, e);
        }
        e.n++;
        if (level <= LogSelector.ERROR) {
            e.error = true;
        }
        return e;
    }

    /** Whether the exception data of this entry should be stored now (an error with a stack trace, a free slot). */
    boolean wantsData(Entry e, int level, List<String> throwableLines) {
        return e != null && e.chain == null && level <= LogSelector.ERROR && !throwableLines.isEmpty()
                && withData < MAX_DATA_ENTRIES;
    }

    void setData(Entry e, List<String> throwableLines, String value) {
        List<ExceptionData.Exc> chain = ExceptionData.fromThrowableLines(throwableLines, value);
        if (!chain.isEmpty()) {
            e.chain = chain;
            withData++;
        }
    }

    /** The five most frequent fingerprints, most frequent first. */
    List<Entry> top() {
        List<Entry> all = new ArrayList<>(entries.values());
        all.sort(Comparator.comparingLong((Entry e) -> e.n).reversed());
        return all.size() > TOP ? new ArrayList<>(all.subList(0, TOP)) : all;
    }

    /** The most frequent error with exception data, or null. */
    Entry bestHandled() {
        Entry best = null;
        for (Entry e : entries.values()) {
            if (e.chain != null && e.error && (best == null || e.n > best.n)) {
                best = e;
            }
        }
        return best;
    }

    JsonArray topJson() {
        JsonArray out = new JsonArray();
        for (Entry e : top()) {
            JsonObject o = new JsonObject();
            o.addProperty("fp", e.fp);
            o.addProperty("n", e.n);
            o.addProperty("logger", e.logger);
            out.add(o);
        }
        return out;
    }

    // ---- state file (recovery after a crash: the in-memory table is lost with the JVM) --------------------------

    JsonObject toStateJson() {
        JsonObject o = new JsonObject();
        JsonArray list = new JsonArray();
        List<Entry> all = new ArrayList<>(entries.values());
        all.sort(Comparator.comparingLong((Entry e) -> e.n).reversed());
        int dataKept = 0;
        for (Entry e : all) {
            if (list.size() >= 32) {
                break;
            }
            JsonObject j = new JsonObject();
            j.addProperty("fp", e.fp);
            j.addProperty("n", e.n);
            j.addProperty("logger", e.logger);
            j.addProperty("error", e.error);
            if (e.chain != null && dataKept < 8) {
                j.add("chain", ExceptionData.toStateJson(e.chain));
                dataKept++;
            }
            list.add(j);
        }
        o.add("entries", list);
        return o;
    }

    static ErrorFingerprints fromStateJson(JsonObject o) {
        ErrorFingerprints f = new ErrorFingerprints();
        if (o == null || !o.has("entries")) {
            return f;
        }
        for (var el : o.getAsJsonArray("entries")) {
            JsonObject j = el.getAsJsonObject();
            Entry e = new Entry(j.get("fp").getAsString(), j.get("logger").getAsString());
            e.n = j.get("n").getAsLong();
            e.error = j.get("error").getAsBoolean();
            if (j.has("chain")) {
                e.chain = ExceptionData.fromStateJson(j.getAsJsonArray("chain"));
                f.withData++;
            }
            f.entries.put(e.fp, e);
        }
        return f;
    }
}
