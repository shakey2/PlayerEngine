package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import org.jetbrains.annotations.Nullable;

/**
 * One distinct crash found at the next start (plan sections 6.3 and 6.4).
 *
 * @param contentHash    SHA-256 of the description line, the first exception line and its top 5 frames after
 *                       reduction; the runtime records it after the outbox item exists
 * @param crashMember    the reduced and scrubbed report (plain UTF-8, at most 384 KiB)
 * @param logSliceMember the {@code prev_log_unavailable} marker when the crashed run had no session spool (no earlier
 *                       run's log file is read, ZAR-676 R4-T1); {@code null} when its spool is carried by the recovered
 *                       bundle, or the run's grant changed during it
 * @param exceptionEvent the crash {@code $exception} event with {@code crash_kind}; {@code null} only when the record
 *                       package refuses to construct it (the runtime already skips a null event)
 * @param counts         {@code crash_kind}, {@code crash_n} (distinct crashes of this scan), {@code crash_dupes_n}
 *                       (duplicates of this crash, for example the client copy of an integrated-server crash),
 *                       {@code mod_count}, {@code read_capped}, {@code mod_list_capped}
 */
public record CrashFinding(String contentHash, byte[] crashMember, @Nullable byte[] logSliceMember,
                           @Nullable CandidateEvent exceptionEvent, JsonObject counts) {
}
