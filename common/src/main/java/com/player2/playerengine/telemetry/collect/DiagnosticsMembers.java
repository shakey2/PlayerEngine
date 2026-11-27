package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.record.CandidateEvent;

import java.util.List;

/**
 * What {@link DiagnosticsCollector#finishSession} hands to the bundle writer for one session.
 *
 * @param logExtractMember the {@code log_extract.txt} text (plain UTF-8, already within the compressed member cap; may
 *                         be empty)
 * @param counts           the session summary's diagnostics section: {@code log_lines_selected}, {@code log_cut},
 *                         {@code mod_warn_n}, {@code mod_error_n}, {@code unrelated_error_n}, {@code crash_n},
 *                         {@code crash_dupes_n}, {@code redacted_n}, {@code top_fingerprints}, plus
 *                         {@code extract_summary} (the bounds used: bytes read, lines kept and dropped, budgets hit)
 * @param events           {@code log_error_summary} (when a mod warning or error was seen) and the one handled
 *                         {@code $exception} (the most frequent mod-involving error with a stack trace); the runtime
 *                         drops the exception when its fingerprint was sent in the last 7 days
 */
public record DiagnosticsMembers(byte[] logExtractMember, JsonObject counts, List<CandidateEvent> events) {
}
