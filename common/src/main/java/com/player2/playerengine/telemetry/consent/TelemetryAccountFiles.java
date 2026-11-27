package com.player2.playerengine.telemetry.consent;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.player2.playerengine.telemetry.TelemetryIds;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The per-computer account file (plan section 5.2, owner changes 1.4 and 1.5): one small file per Minecraft account,
 * outside every instance, holding only the account UUID and the date of its latest "All instances" deletion
 * request. Read at runtime start, before every upload pass, when the player turns usage data on and when the
 * Telemetry tab opens; written only by an All-instances deletion. Never sent: nothing in {@code telemetry/upload} or
 * {@code telemetry/bundle} may reference this class.
 *
 * <p>Production code gets the store only from {@link #forThisComputer()}; self-tests use the package-private
 * {@link #forTests(Path)}. No property, config file or command can redirect it.
 */
public final class TelemetryAccountFiles {
    public static final String FOLDER_NAME = "PlayerEngineTelemetry";
    private static final int MAX_FILE_BYTES = 256;
    private static final long LOCK_WAIT_MS = 2000L;
    private static final long LOCK_RETRY_MS = 25L;

    public enum State { OK, ABSENT, READ_FAILED, SAVE_FAILED }

    /** {@code allInstancesAt} is the file's date (OK only, may be null when the file holds just the UUID). */
    public record Result(State state, @Nullable Instant allInstancesAt) {
        public boolean failed() {
            return state == State.READ_FAILED || state == State.SAVE_FAILED;
        }
    }

    private final @Nullable Path folder;
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger creates = new AtomicInteger();
    private final AtomicInteger writes = new AtomicInteger();

    private TelemetryAccountFiles(@Nullable Path folder) {
        this.folder = folder;
    }

    /** The store of this computer; reads only {@code os.name}, {@code user.home} and three environment variables. */
    public static TelemetryAccountFiles forThisComputer() {
        Map<String, String> env = new HashMap<>();
        putIfPresent(env, "LOCALAPPDATA", System.getenv("LOCALAPPDATA"));
        putIfPresent(env, "USERPROFILE", System.getenv("USERPROFILE"));
        putIfPresent(env, "XDG_DATA_HOME", System.getenv("XDG_DATA_HOME"));
        return new TelemetryAccountFiles(folderFor(System.getProperty("os.name"), System.getProperty("user.home"), env));
    }

    /**
     * The OS account name, only for the scrubber's {@code <os-user>} rule (plan 6.5 item 2). Never stored or sent.
     * Kept here so this class stays the one place that reads system properties (plan 20).
     */
    public static @Nullable String osUserName() {
        return System.getProperty("user.name");
    }

    /** The home folder, only for the scrubber's {@code <home>} rule (plan 6.5 item 2). Never stored or sent. */
    public static @Nullable String userHome() {
        return System.getProperty("user.home");
    }

    /** Self-tests only (temp folders; never the real app-data folder). */
    static TelemetryAccountFiles forTests(Path tempRoot) {
        return new TelemetryAccountFiles(tempRoot);
    }

    /**
     * The folder per OS (plan 5.2): Windows {@code %LOCALAPPDATA%\PlayerEngineTelemetry} (fallback
     * {@code %USERPROFILE%\AppData\Local\...}); macOS {@code ~/Library/Application Support/...}; others
     * {@code $XDG_DATA_HOME/...} when absolute, else {@code ~/.local/share/...}. Null when no usable folder exists.
     */
    static @Nullable Path folderFor(@Nullable String osName, @Nullable String userHome, Map<String, String> env) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            String local = env.get("LOCALAPPDATA");
            if (isWindowsAbsolute(local)) {
                return Path.of(local, FOLDER_NAME);
            }
            String profile = env.get("USERPROFILE");
            if (isWindowsAbsolute(profile)) {
                return Path.of(profile, "AppData", "Local", FOLDER_NAME);
            }
            return null;
        }
        if (os.startsWith("mac") || os.contains("darwin")) {
            return isUnixAbsolute(userHome) ? Path.of(userHome, "Library", "Application Support", FOLDER_NAME) : null;
        }
        String xdg = env.get("XDG_DATA_HOME");
        if (isUnixAbsolute(xdg)) {
            return Path.of(xdg, FOLDER_NAME);
        }
        return isUnixAbsolute(userHome) ? Path.of(userHome, ".local", "share", FOLDER_NAME) : null;
    }

    /** {@code <folder>} in texts D and E; null when this computer has no usable folder (always a read failure). */
    public @Nullable Path folder() {
        return folder;
    }

    /** Reads the account's file; ABSENT when there is none (not an error). Never creates anything. */
    public Result read(String normalized) {
        reads.incrementAndGet();
        if (folder == null || normalized == null || !normalized.equals(TelemetryIds.normalize(normalized))) {
            return new Result(State.READ_FAILED, null);
        }
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(folder)) {
            return new Result(State.READ_FAILED, null);
        }
        return readFile(file(normalized), normalized);
    }

    /** Reads the file and, when absent, creates {@code {"uuid":...}} (turning usage data on, plan 5.2). */
    public Result readOrCreate(String normalized) {
        Result r = read(normalized);
        if (r.state() != State.ABSENT) {
            return r;
        }
        Result created = locked(normalized, () -> {
            Result current = readFile(file(normalized), normalized);
            if (current.state() != State.ABSENT) {
                return current;
            }
            writeContent(normalized, null);
            creates.incrementAndGet();
            return new Result(State.OK, null);
        });
        return created;
    }

    /** All-instances deletion (plan 13.2 step 3): {@code all_instances_at = max(existing, requestedAt)}. */
    public Result writeAllInstancesAt(String normalized, Instant requestedAt) {
        if (folder == null) {
            return new Result(State.SAVE_FAILED, null);
        }
        return locked(normalized, () -> {
            Result current = readFile(file(normalized), normalized);
            if (current.failed()) {
                return new Result(State.SAVE_FAILED, null);
            }
            Instant date = current.allInstancesAt() != null && current.allInstancesAt().isAfter(requestedAt)
                    ? current.allInstancesAt() : requestedAt;
            writeContent(normalized, date);
            writes.incrementAndGet();
            return new Result(State.OK, date);
        });
    }

    int readCount() {
        return reads.get();
    }

    int createCount() {
        return creates.get();
    }

    int writeCount() {
        return writes.get();
    }

    private Path file(String normalized) {
        return folder.resolve("account-" + normalized + ".json");
    }

    private interface LockedAction {
        Result run() throws IOException;
    }

    private Result locked(String normalized, LockedAction action) {
        if (folder == null) {
            return new Result(State.SAVE_FAILED, null);
        }
        try {
            Files.createDirectories(folder);
        } catch (IOException | RuntimeException e) {
            return new Result(State.SAVE_FAILED, null);
        }
        Path lockFile = folder.resolve("account-" + normalized + ".lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = null;
            long deadline = System.nanoTime() + LOCK_WAIT_MS * 1_000_000L;
            while (lock == null) {
                try {
                    lock = channel.tryLock();
                } catch (OverlappingFileLockException held) {
                    lock = null; // held by another store in this JVM (a second instance in a self-test)
                }
                if (lock == null) {
                    if (System.nanoTime() >= deadline) {
                        return new Result(State.SAVE_FAILED, null);
                    }
                    try {
                        Thread.sleep(LOCK_RETRY_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return new Result(State.SAVE_FAILED, null);
                    }
                }
            }
            try {
                return action.run();
            } finally {
                lock.release();
            }
        } catch (AtomicMoveNotSupportedException e) {
            return new Result(State.SAVE_FAILED, null);
        } catch (IOException | RuntimeException e) {
            return new Result(State.SAVE_FAILED, null);
        }
    }

    /** tmp (fixed name, only ever written under the lock) -> force -> atomic replace. */
    private void writeContent(String normalized, @Nullable Instant allInstancesAt) throws IOException {
        String json = allInstancesAt == null
                ? "{\"uuid\":\"" + normalized + "\"}"
                : "{\"uuid\":\"" + normalized + "\",\"all_instances_at\":\"" + TelemetryIds.formatInstant(allInstancesAt) + "\"}";
        Path target = file(normalized);
        Path tmp = folder.resolve("account-" + normalized + ".json.tmp");
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buf = ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        }
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static Result readFile(Path file, String normalized) {
        try {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                return new Result(State.ABSENT, null);
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) {
                return new Result(State.READ_FAILED, null);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length > MAX_FILE_BYTES) {
                return new Result(State.READ_FAILED, null);
            }
            JsonReader reader = new JsonReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
            reader.setLenient(false);
            JsonElement root = new Gson().getAdapter(JsonElement.class).read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT || root == null || !root.isJsonObject()) {
                return new Result(State.READ_FAILED, null);
            }
            JsonObject o = root.getAsJsonObject();
            for (String key : o.keySet()) {
                if (!key.equals("uuid") && !key.equals("all_instances_at")) {
                    return new Result(State.READ_FAILED, null);
                }
            }
            JsonElement uuid = o.get("uuid");
            if (uuid == null || !uuid.isJsonPrimitive() || !uuid.getAsJsonPrimitive().isString()
                    || !normalized.equals(uuid.getAsString())) {
                return new Result(State.READ_FAILED, null);
            }
            JsonElement date = o.get("all_instances_at");
            if (date == null) {
                return new Result(State.OK, null);
            }
            Instant at = date.isJsonPrimitive() && date.getAsJsonPrimitive().isString()
                    ? TelemetryIds.parseInstant(date.getAsString()) : null;
            return at == null ? new Result(State.READ_FAILED, null) : new Result(State.OK, at);
        } catch (IOException | RuntimeException e) {
            return new Result(State.READ_FAILED, null);
        }
    }

    private static boolean isWindowsAbsolute(@Nullable String s) {
        return s != null && (s.matches("^[A-Za-z]:[\\\\/].*") || s.startsWith("\\\\"));
    }

    private static boolean isUnixAbsolute(@Nullable String s) {
        return s != null && s.startsWith("/");
    }

    private static void putIfPresent(Map<String, String> env, String key, @Nullable String value) {
        if (value != null) {
            env.put(key, value);
        }
    }
}
