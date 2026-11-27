package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A reduced exception chain (the exception and at most two causes, at most 50 frames each) and the PostHog
 * {@code $exception} property shape of the plan's event list (section 10.2 and {@code contract/events-allowlist.json}):
 * {@code $exception_list} entries {@code {type, value, mechanism{handled, synthetic:false}, stacktrace{type:"raw",
 * frames[{platform:"custom", lang:"java", function, filename, lineno, module, in_app}]}}} and
 * {@code $exception_fingerprint}, the first 16 hex digits of the SHA-256 of the type and the top 5 in-app frames.
 *
 * <p>Frames come from the reduced throwable lines of the appender ({@code at class.method(file:line)}) or from a crash
 * report. An exception message is never kept for handled errors except the already redacted and scrubbed log line.
 */
final class ExceptionData {

    static final int MAX_ENTRIES = 3;
    static final int MAX_FRAMES = 50;
    static final int MAX_VALUE_CHARS = 512;
    static final int FINGERPRINT_FRAMES = 5;
    private static final String[] IN_APP_PREFIXES = {"com.player2.playerengine.", "com.goodbird.player2npc.",
            "baritone."};

    /** One stack frame in the PostHog shape. */
    record Frame(String function, String filename, int lineno, String module, boolean inApp) {
    }

    /** One exception of the chain. */
    record Exc(String type, String value, List<Frame> frames) {
    }

    private ExceptionData() {
    }

    /**
     * Parses {@code Exception: type} / {@code Caused by: type} header lines and {@code at ...} frame lines (as the
     * appender and the text scanner produce them) into at most three entries. The first entry's value is
     * {@code value}; causes have no value (their messages are never kept).
     */
    static List<Exc> fromThrowableLines(List<String> lines, String value) {
        List<Exc> out = new ArrayList<>(MAX_ENTRIES);
        String type = null;
        List<Frame> frames = new ArrayList<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.startsWith("Exception: ") || line.startsWith("Caused by: ")) {
                if (type != null && out.size() < MAX_ENTRIES) {
                    out.add(new Exc(type, out.isEmpty() ? value : "", frames));
                }
                type = line.substring(line.indexOf(": ") + 2).strip();
                frames = new ArrayList<>();
            } else if (line.startsWith("at ") && type != null && frames.size() < MAX_FRAMES) {
                Frame f = parseFrame(line.substring(3));
                if (f != null) {
                    frames.add(f);
                }
            }
        }
        if (type != null && out.size() < MAX_ENTRIES) {
            out.add(new Exc(type, out.isEmpty() ? value : "", frames));
        }
        return out;
    }

    /** {@code [module/]class.method(file[:line])}; null when it does not look like a frame. */
    static Frame parseFrame(String text) {
        String s = text.strip();
        int open = s.indexOf('(');
        int close = s.lastIndexOf(')');
        if (open <= 0 || close < open) {
            return null;
        }
        String call = s.substring(0, open);
        int slash = call.indexOf('/');
        if (slash > 0) {
            call = call.substring(slash + 1);
        }
        int dot = call.lastIndexOf('.');
        if (dot <= 0) {
            return null;
        }
        String cls = call.substring(0, dot);
        String method = call.substring(dot + 1);
        String location = s.substring(open + 1, close);
        String file = location;
        int line = 0;
        int colon = location.lastIndexOf(':');
        if (colon > 0) {
            file = location.substring(0, colon);
            try {
                line = Integer.parseInt(location.substring(colon + 1));
            } catch (NumberFormatException e) {
                file = location;
            }
        }
        return new Frame(cap(method, 256), cap(file, 256), line, cap(cls, 256), isInApp(cls));
    }

    static boolean isInApp(String className) {
        for (String p : IN_APP_PREFIXES) {
            if (className.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** First 16 hex digits of SHA-256 over the type and the top 5 in-app frames (the top 5 frames when none is in-app). */
    static String fingerprint(List<Exc> chain) {
        StringBuilder in = new StringBuilder();
        if (chain.isEmpty()) {
            return hash16("empty");
        }
        Exc first = chain.get(0);
        in.append(first.type());
        int n = 0;
        for (Frame f : first.frames()) {
            if (f.inApp() && n < FINGERPRINT_FRAMES) {
                in.append('\n').append(f.module()).append('.').append(f.function());
                n++;
            }
        }
        if (n == 0) {
            for (Frame f : first.frames()) {
                if (n < FINGERPRINT_FRAMES) {
                    in.append('\n').append(f.module()).append('.').append(f.function());
                    n++;
                }
            }
        }
        return hash16(in.toString());
    }

    static String hash16(String text) {
        byte[] d = CrashReportReducer.sha256().digest(text.getBytes(StandardCharsets.UTF_8));
        return CrashReportReducer.hex(d).substring(0, 16);
    }

    /** The {@code $exception_list} array. */
    static JsonArray toJsonList(List<Exc> chain, boolean handled) {
        JsonArray list = new JsonArray();
        for (Exc e : chain) {
            JsonObject o = new JsonObject();
            o.addProperty("type", cap(e.type(), 128));
            o.addProperty("value", cap(e.value(), MAX_VALUE_CHARS));
            JsonObject mech = new JsonObject();
            mech.addProperty("handled", handled);
            mech.addProperty("synthetic", false);
            o.add("mechanism", mech);
            JsonObject st = new JsonObject();
            st.addProperty("type", "raw");
            JsonArray frames = new JsonArray();
            for (Frame f : e.frames()) {
                JsonObject fo = new JsonObject();
                fo.addProperty("platform", "custom");
                fo.addProperty("lang", "java");
                fo.addProperty("function", f.function());
                fo.addProperty("filename", f.filename());
                fo.addProperty("lineno", f.lineno());
                fo.addProperty("module", f.module());
                fo.addProperty("in_app", f.inApp());
                frames.add(fo);
            }
            st.add("frames", frames);
            o.add("stacktrace", st);
            list.add(o);
        }
        return list;
    }

    /** The properties of an {@code $exception} event ({@code crashKind} only for a crash). */
    static JsonObject eventProperties(List<Exc> chain, boolean handled, String crashKind) {
        JsonObject p = new JsonObject();
        p.add("$exception_list", toJsonList(chain, handled));
        p.addProperty("$exception_fingerprint", fingerprint(chain));
        if (crashKind != null) {
            p.addProperty("crash_kind", crashKind);
        }
        return p;
    }

    /** Persistable form (spool state file). */
    static JsonArray toStateJson(List<Exc> chain) {
        return toJsonList(chain, true);
    }

    static List<Exc> fromStateJson(JsonArray list) {
        List<Exc> out = new ArrayList<>();
        for (var el : list) {
            JsonObject o = el.getAsJsonObject();
            List<Frame> frames = new ArrayList<>();
            for (var fe : o.getAsJsonObject("stacktrace").getAsJsonArray("frames")) {
                JsonObject fo = fe.getAsJsonObject();
                frames.add(new Frame(fo.get("function").getAsString(), fo.get("filename").getAsString(),
                        fo.get("lineno").getAsInt(), fo.get("module").getAsString(), fo.get("in_app").getAsBoolean()));
            }
            out.add(new Exc(o.get("type").getAsString(), o.get("value").getAsString(), frames));
        }
        return out;
    }
}
