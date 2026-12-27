package com.player2.playerengine.telemetry.bundle;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryIds;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Writes one upload body (plan 7.1, 7.2): a multi-member gzip whose member 1 is the envelope and members 2..n are
 * payload files, each starting with {@code #~ TEL-FILE name=<name> schema=<schema> bytes=<expanded>}. Every member
 * is held to its expanded, compressed and line caps (stopping at the compressed cap - 4 KiB with a cut marker for
 * text members), the envelope to 64 KiB / 16 KiB / 2,000 nodes / 24 events (lowest-priority events dropped first),
 * and the whole body to 512 KiB compressed.
 */
public final class BundleWriter {
    public static final int BODY_COMPRESSED_CAP = 512 * 1024;
    public static final int BODY_EXPANDED_CAP = 4 * 1024 * 1024;
    public static final int ENVELOPE_COMPRESSED_CAP = 16 * 1024;
    public static final int ENVELOPE_EXPANDED_CAP = 64 * 1024;
    public static final int ENVELOPE_MAX_NODES = 2000;
    static final int MARGIN = 4096;

    /** Caps of one member (plan 7.2); {@code lines} 0 = no line cap. */
    public record Caps(int expanded, int compressed, int lines) {}

    public static final Caps SUMMARY = new Caps(64 * 1024, 16 * 1024, 0);
    public static final Caps AI_CALLS = new Caps(512 * 1024, 64 * 1024, 1500);
    public static final Caps FAILURES = new Caps(64 * 1024, 16 * 1024, 300);
    public static final Caps LOG_EXTRACT = new Caps(2 * 1024 * 1024, 256 * 1024, 20000);
    public static final Caps CRASH = new Caps(384 * 1024, 64 * 1024, 0);
    public static final Caps JEV = new Caps(256 * 1024, 32 * 1024, 200);

    /** One finished payload member: its gzip bytes and the member-table facts (sha256 of the expanded content). */
    public record Member(String name, String schema, byte[] gz, int compressedBytes, int expandedBytes, String sha256,
                         boolean cut) {}

    /** The finished body; {@code envelopeBytes} is the {@code X-Tel-Envelope-Bytes} header value. */
    public record Built(byte[] body, int envelopeBytes, JsonObject envelope, List<EventBuilder.Candidate> events) {}

    private BundleWriter() {
    }

    /** A single JSON document member (summary.json); never cut (the summary builder keeps it within caps). */
    public static Member jsonMember(String name, String schema, JsonObject json, Caps caps) {
        byte[] content = json.toString().getBytes(StandardCharsets.UTF_8);
        if (content.length > caps.expanded()) {
            JsonObject stub = new JsonObject();
            stub.addProperty("schema", schema);
            stub.addProperty("truncated", true);
            content = stub.toString().getBytes(StandardCharsets.UTF_8);
        }
        return member(name, schema, content, false);
    }

    /**
     * A JSONL member of records (ai_calls, failures, jev): at most {@code caps.lines()} records, dropping first the
     * oldest records that {@code dropFirst} accepts (e.g. successful calls), then the oldest; then the same rule
     * until it fits the compressed cap - 4 KiB. No marker line (counts stay complete in the summary).
     */
    public static Member recordsMember(String name, String schema, List<JsonObject> records, Caps caps,
                                       Predicate<JsonObject> dropFirst) {
        int max = caps.lines() > 0 ? Math.min(caps.lines(), records.size()) : records.size();
        for (int round = 0; round < 12; round++) {
            List<JsonObject> kept = keepNewest(records, max, dropFirst);
            byte[] content = joinJson(kept, caps.expanded());
            Member m = member(name, schema, content, kept.size() < records.size());
            if (m.compressedBytes() <= caps.compressed() - MARGIN || kept.isEmpty()) {
                return m;
            }
            max = Math.max(0, Math.min(kept.size() - 1,
                    (int) (kept.size() * (double) (caps.compressed() - MARGIN) / m.compressedBytes() * 0.95)));
        }
        return member(name, schema, new byte[0], true);
    }

    /**
     * A text member (log extract, crash report) from bytes a collector produced. Accepts plain text, or a gzip
     * member (header line included or not), and re-writes it under the caps, keeping the first lines and appending
     * {@code #~ CUT reason=bundle_cap kept_lines=<n> dropped_lines=<m>} when anything was cut.
     */
    public static Member textMember(String name, String schema, byte[] produced, Caps caps) {
        byte[] content = produced;
        if (produced.length >= 2 && (produced[0] & 0xff) == 0x1f && (produced[1] & 0xff) == 0x8b) {
            content = inflate(produced, caps.expanded() + 4096);
        }
        String text = new String(content, StandardCharsets.UTF_8);
        if (text.startsWith("#~ TEL-FILE ")) {
            int nl = text.indexOf('\n');
            text = nl < 0 ? "" : text.substring(nl + 1);
        }
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return linesMember(name, schema, lines, caps);
    }

    static Member linesMember(String name, String schema, List<String> lines, Caps caps) {
        int total = lines.size();
        int keep = caps.lines() > 0 ? Math.min(caps.lines(), total) : total;
        // expanded cap (leave room for the marker)
        long bytes = 0;
        for (int i = 0; i < keep; i++) {
            bytes += lines.get(i).getBytes(StandardCharsets.UTF_8).length + 1;
            if (bytes > caps.expanded() - 256) {
                keep = i;
                break;
            }
        }
        for (int round = 0; round < 12; round++) {
            byte[] content = joinLines(lines, keep, total);
            Member m = member(name, schema, content, keep < total);
            if (m.compressedBytes() <= caps.compressed() - MARGIN || keep == 0) {
                return m;
            }
            keep = Math.max(0, Math.min(keep - 1,
                    (int) (keep * (double) (caps.compressed() - MARGIN) / m.compressedBytes() * 0.95)));
        }
        return member(name, schema, joinLines(lines, 0, total), true);
    }

    /**
     * Assembles the body. The envelope's member table is filled from {@code members}; events are dropped
     * lowest-priority first until the envelope fits its caps. If the whole body would exceed 512 KiB compressed,
     * the largest member is dropped (cannot happen within the member caps; a guard).
     */
    public static Built build(Envelope envelope, List<Member> members, List<EventBuilder.Candidate> events) {
        List<Member> ms = new ArrayList<>(members);
        List<EventBuilder.Candidate> evs = EventBuilder.select(events, envelope.kind);
        while (true) {
            List<EventBuilder.Candidate> trial = new ArrayList<>(evs);
            JsonObject json;
            byte[] envGz;
            while (true) {
                List<JsonObject> evJson = new ArrayList<>();
                trial.forEach(c -> evJson.add(c.event()));
                json = envelope.toJson(ms, evJson);
                byte[] expanded = json.toString().getBytes(StandardCharsets.UTF_8);
                envGz = gzip(expanded);
                boolean fits = expanded.length <= ENVELOPE_EXPANDED_CAP && envGz.length <= ENVELOPE_COMPRESSED_CAP
                        && Envelope.nodes(json) <= ENVELOPE_MAX_NODES;
                if (fits || trial.isEmpty()) {
                    break;
                }
                trial.remove(lowestPriority(trial));
            }
            int total = envGz.length;
            long expandedTotal = json.toString().length();
            for (Member m : ms) {
                total += m.gz().length;
                expandedTotal += m.expandedBytes();
            }
            if ((total <= BODY_COMPRESSED_CAP && expandedTotal <= BODY_EXPANDED_CAP) || ms.isEmpty()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream(total);
                body.writeBytes(envGz);
                for (Member m : ms) {
                    body.writeBytes(m.gz());
                }
                return new Built(body.toByteArray(), envGz.length, json, trial);
            }
            Member largest = ms.get(0);
            for (Member m : ms) {
                if (m.gz().length > largest.gz().length) {
                    largest = m;
                }
            }
            ms.remove(largest);
        }
    }

    private static int lowestPriority(List<EventBuilder.Candidate> events) {
        int idx = 0;
        for (int i = 1; i < events.size(); i++) {
            if (events.get(i).priority() < events.get(idx).priority()) {
                idx = i;
            }
        }
        return idx;
    }

    static Member member(String name, String schema, byte[] content, boolean cut) {
        String header = "#~ TEL-FILE name=" + name + " schema=" + schema + " bytes=" + content.length + "\n";
        byte[] h = header.getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[h.length + content.length];
        System.arraycopy(h, 0, all, 0, h.length);
        System.arraycopy(content, 0, all, h.length, content.length);
        byte[] gz = gzip(all);
        return new Member(name, schema, gz, gz.length, content.length, TelemetryIds.sha256Hex(content), cut);
    }

    private static List<JsonObject> keepNewest(List<JsonObject> records, int max, Predicate<JsonObject> dropFirst) {
        List<JsonObject> kept = new ArrayList<>(records);
        int excess = kept.size() - max;
        for (int i = 0; i < kept.size() && excess > 0; ) {
            if (dropFirst.test(kept.get(i))) {
                kept.remove(i);
                excess--;
            } else {
                i++;
            }
        }
        while (excess-- > 0 && !kept.isEmpty()) {
            kept.remove(0);
        }
        return kept;
    }

    private static byte[] joinJson(List<JsonObject> records, int expandedCap) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (JsonObject r : records) {
            byte[] line = (r.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            if (out.size() + line.length > expandedCap) {
                break;
            }
            out.writeBytes(line);
        }
        return out.toByteArray();
    }

    private static byte[] joinLines(List<String> lines, int keep, int total) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < keep; i++) {
            b.append(lines.get(i)).append('\n');
        }
        if (keep < total) {
            b.append("#~ CUT reason=bundle_cap kept_lines=").append(keep)
                    .append(" dropped_lines=").append(total - keep).append('\n');
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** One gzip member. */
    public static byte[] gzip(byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, bytes.length / 4));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /** Inflates (multi-member) gzip bytes up to {@code cap} expanded bytes. */
    public static byte[] inflate(byte[] gz, int cap) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < cap) {
                out.write(buf, 0, Math.min(n, cap - out.size()));
            }
        } catch (IOException e) {
            // what could be read is used
        }
        return out.toByteArray();
    }
}
