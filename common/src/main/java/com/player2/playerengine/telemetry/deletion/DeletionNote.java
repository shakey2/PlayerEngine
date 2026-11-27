package com.player2.playerengine.telemetry.deletion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.outbox.Outbox;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * A pending deletion note, {@code data/telemetry/deletion/<request_id>.json} (plan 13.2 step 1): the first durable
 * side effect of a deletion, written before anything is wiped, never wiped, never dropped by caps, and removed only
 * after the receiver's {@code 202} (and, for All instances, once the account-file date is saved).
 *
 * <p>{@code localOnly} (ZAR-656 R4): the local obligation of an All-instances request another instance made (the
 * account-file rule, owner change 1.7). It owns this instance's local wipe exactly like a pressed request (the same
 * phases, retries and re-enable gate) but is never sent, never shown as a request, and is retired as soon as its local
 * steps are durably done.
 */
public record DeletionNote(String requestId, String scope, String account, List<String> iids, Instant requestedAt,
                           @Nullable Instant localDoneAt, boolean accountFilePending, int attempts,
                           @Nullable Instant nextAttemptAt, @Nullable String lastStatus,
                           @Nullable Instant receivedLocalAt, boolean localOnly) {
    public static final String SCOPE_INSTANCE = "instance";
    public static final String SCOPE_ACCOUNT = "account";
    static final int MAX_NOTE_BYTES = 4096;

    public DeletionNote {
        iids = List.copyOf(iids);
    }

    public DeletionNote(String requestId, String scope, String account, List<String> iids, Instant requestedAt,
                        @Nullable Instant localDoneAt, boolean accountFilePending, int attempts,
                        @Nullable Instant nextAttemptAt, @Nullable String lastStatus, @Nullable Instant receivedLocalAt) {
        this(requestId, scope, account, iids, requestedAt, localDoneAt, accountFilePending, attempts, nextAttemptAt,
                lastStatus, receivedLocalAt, false);
    }

    public boolean received() {
        return receivedLocalAt != null;
    }

    public DeletionNote withLocalDone(Instant at, boolean accountFilePending) {
        return new DeletionNote(requestId, scope, account, iids, requestedAt, at, accountFilePending, attempts,
                nextAttemptAt, lastStatus, receivedLocalAt, localOnly);
    }

    public DeletionNote withAccountFilePending(boolean pending) {
        return new DeletionNote(requestId, scope, account, iids, requestedAt, localDoneAt, pending, attempts,
                nextAttemptAt, lastStatus, receivedLocalAt, localOnly);
    }

    public DeletionNote afterAttempt(String status, @Nullable Instant next) {
        return new DeletionNote(requestId, scope, account, iids, requestedAt, localDoneAt, accountFilePending,
                attempts + 1, next, status, receivedLocalAt, localOnly);
    }

    public DeletionNote withReceived(Instant at) {
        return new DeletionNote(requestId, scope, account, iids, requestedAt, localDoneAt, accountFilePending,
                attempts + 1, null, "202", at, localOnly);
    }

    public static Path file(Path deletionDir, String requestId) {
        return deletionDir.resolve(requestId + ".json");
    }

    /** Writes the note atomically (tmp + force + rename). False when the write failed: nothing else may happen then. */
    public boolean write(Path deletionDir) {
        try {
            Files.createDirectories(deletionDir);
        } catch (IOException | RuntimeException e) {
            return false;
        }
        byte[] bytes = toJson().toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= MAX_NOTE_BYTES && Outbox.writeAtomically(file(deletionDir, requestId), bytes);
    }

    JsonObject toJson() {
        JsonObject j = new JsonObject();
        j.addProperty("schema", 1);
        j.addProperty("request_id", requestId);
        j.addProperty("scope", scope);
        j.addProperty("account", account);
        JsonArray a = new JsonArray();
        iids.forEach(a::add);
        j.add("iids", a);
        j.addProperty("requested_at", TelemetryIds.formatInstant(requestedAt));
        j.addProperty("local_done_at", localDoneAt == null ? null : TelemetryIds.formatInstant(localDoneAt));
        j.addProperty("account_file_pending", accountFilePending);
        j.addProperty("attempts", attempts);
        j.addProperty("next_attempt_at", nextAttemptAt == null ? null : TelemetryIds.formatInstant(nextAttemptAt));
        j.addProperty("last_status", lastStatus);
        j.addProperty("received_local_at", receivedLocalAt == null ? null : TelemetryIds.formatInstant(receivedLocalAt));
        if (localOnly) {
            j.addProperty("local_only", true);
        }
        return j;
    }

    static @Nullable DeletionNote fromJson(JsonObject j) {
        try {
            String requestId = j.get("request_id").getAsString();
            String scope = j.get("scope").getAsString();
            String account = TelemetryIds.normalize(j.get("account").getAsString());
            Instant requested = TelemetryIds.parseInstant(j.get("requested_at").getAsString());
            if (!TelemetryIds.isUuid4(requestId) || account == null || requested == null
                    || !(SCOPE_INSTANCE.equals(scope) || SCOPE_ACCOUNT.equals(scope))) {
                return null;
            }
            List<String> iids = new ArrayList<>();
            if (j.has("iids") && j.get("iids").isJsonArray()) {
                for (JsonElement e : j.getAsJsonArray("iids")) {
                    if (TelemetryIds.isUuid4(e.getAsString()) && !iids.contains(e.getAsString())) {
                        iids.add(e.getAsString());
                    }
                }
            }
            return new DeletionNote(requestId, scope, account, iids, requested, instant(j, "local_done_at"),
                    j.has("account_file_pending") && j.get("account_file_pending").getAsBoolean(),
                    j.has("attempts") ? j.get("attempts").getAsInt() : 0, instant(j, "next_attempt_at"),
                    str(j, "last_status"), instant(j, "received_local_at"),
                    j.has("local_only") && j.get("local_only").isJsonPrimitive() && j.get("local_only").getAsBoolean());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Every readable note of this instance, oldest request first (unreadable notes are left on disk untouched). */
    public static List<DeletionNote> loadAll(Path deletionDir) {
        List<DeletionNote> out = new ArrayList<>();
        if (!Files.isDirectory(deletionDir, LinkOption.NOFOLLOW_LINKS)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(deletionDir, "*.json")) {
            for (Path p : ds) {
                try {
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.size(p) > MAX_NOTE_BYTES) {
                        continue;
                    }
                    JsonElement e = JsonParser.parseString(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                    DeletionNote n = e.isJsonObject() ? fromJson(e.getAsJsonObject()) : null;
                    if (n != null && p.getFileName().toString().equals(n.requestId() + ".json")) {
                        out.add(n);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // unreadable: kept, never dropped
                }
            }
        } catch (IOException ignored) {
            // lists as empty
        }
        out.sort(Comparator.comparing(DeletionNote::requestedAt).thenComparing(DeletionNote::requestId));
        return out;
    }

    private static @Nullable Instant instant(JsonObject j, String key) {
        return TelemetryIds.parseInstant(str(j, key));
    }

    private static @Nullable String str(JsonObject j, String key) {
        JsonElement e = j.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
