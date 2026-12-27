# Receiver HTTP contract (`tel/1`, deletion `tel-del/2`) — frozen 2026-11-22

`task_outcome` error rows may use the fixed lowercase stop reasons `invalid_argument`, `unknown_command`, `no_suitable_site`, `timeout`, `rejected` or `other`. `unrecognized_command` is the task type sentinel when no registered command ID is available; older records may contain `Unknown`, a null stop reason, or uppercase cancellation names and remain valid.

Source of truth for the receiving program (lane A), the game's uploader (lane D), the owner tools (lane B) and the
study extract server (lane C). Plan: `masterplan/user-telemetry-plan.md` §8.3–§8.4, §9, §13 (owner changes
2026-11-22 applied). Changing anything here needs a plan change first (see `README.md`).

General rules for every endpoint:
- HTTPS only in production; the game allows plain `http` only for `127.0.0.1`/`localhost` test receivers.
- Every answer body is JSON (`Content-Type: application/json`) ≤ 512 bytes, except `404` and `405`, which have no
  body. No answer ever contains a `player_id`, an `ikey`, a `distinct_id`, a B2 name or anything derived from
  `PID_KEY` (plan §4.1).
- Error bodies are `{"error":"<code>"}` with the codes listed below. The game reads at most 4 KiB of any answer and
  treats a non-JSON answer (for example Cloudflare error 1027 at the daily request limit) as "unknown, retry later".
- `Retry-After` is in seconds; for daily caps it points to the next 00:00 UTC.
- The receiver never logs request headers (they carry the raw account UUID) and never stores the UUID or the `iid`.
- Times are UTC ISO-8601 with milliseconds and `Z`.

## `POST /v1/bundle` — upload one bundle

Request headers (all required):

| Header | Value | Check |
|---|---|---|
| `Content-Type` | `application/gzip` | else `415 bad_content_type` |
| `Content-Length` | body length | missing → `411 length_required`; > 524,288 → `413 too_large` (before the body is read) |
| `X-Tel-Schema` | `tel/1` | else `422 bad_schema` |
| `X-Tel-Account` | the Minecraft account UUID | not a UUID after `N()` → `400 bad_account`; not version 4 → `403 account_not_eligible` |
| `X-Tel-Instance` | the instance send ID `iid` (UUIDv4) | invalid → `400 bad_instance` |
| `X-Tel-Bundle` | the bundle's `bundle_id` (UUIDv4); must equal the envelope's | invalid → `400 bad_bundle`; differs from the envelope → `422 bundle_mismatch` |
| `X-Tel-Envelope-Bytes` | compressed length of the first gzip member, 1–16,384 | else `400 bad_envelope_bytes` |
| `X-Tel-Sent-At` | time of this attempt (player clock) | not an instant → `400 bad_sent_at` |
| `X-Tel-Mod-Version` | PlayerEngine version (semver) | below `MIN_MOD_VERSION` → `426 mod_too_old` |
| `User-Agent` | `PlayerEngineTelemetry/<version>` | not checked |

Body: one multi-member gzip (plan §7.1); member 1 is the envelope (`tel-envelope.schema.json`), members 2…n the
payload files named in the envelope's member table.

Pipeline order (plan §9.2): header checks → per-isolate throttle → `player_id`/`ikey` derivation → **admission batch**
(deletion fence, per-player and global caps, guards, `inflight` row) → body read → envelope inflate and validation →
stale rule → B2 upload → **commit batch** → PostHog forward → answer.

| Status | Body | Meaning | Game action (plan §8.4) |
|---|---|---|---|
| `200` | `{"stored":true,"ph":"ok"}` | B2 holds the bundle; events forwarded | delete from outbox, copy to `sent/` |
| `200` | `{"stored":true,"ph":"pending"}` | B2 holds it; PostHog failed, the receiver retries | same |
| `200` | `{"stored":true,"ph":"quota"}` | B2 holds it; PostHog `quota_limited` dropped the events | same |
| `200` | `{"stored":true,"ph":"skipped"}` | B2 holds it; the receiver's own event budget is used up | same |
| `200` | `{"stored":true,"ph":"held"}` | B2 holds it; forward held by a deletion (`held_deletion` or `held_until_deletion`, plan §13.4; since 2026-11-23 `held_until_deletion` applies to both scopes) | same |
| `200` | `{"stored":true,"ph":"duplicate"}` | B2 holds it (another version of the same name); another request already forwards it | same |
| `200` | `{"stored":true,"ph":"none"}` | B2 holds it; no events to forward | same |
| `400` | `{"error":"bad_account"\|"bad_instance"\|"bad_bundle"\|"bad_envelope_bytes"\|"bad_sent_at"\|"bad_gzip"\|"private_value"}` | malformed request or a private value in the envelope | delete item, count `rejected` with the code |
| `403` | `{"error":"account_not_eligible"}` | offline (non-v4) UUID | delete item, turn the account's categories Off |
| `405` | — | method not allowed | treat as unknown (retry with backoff) |
| `410` | `{"error":"deleted"}` | re-send of a bundle covered by an active deletion (fence) | delete item; settings unchanged |
| `410` | `{"error":"stale"}` | `finalised_at` translated with this attempt's offset is > 35 days old | delete item |
| `411` | `{"error":"length_required"}` | no `Content-Length` | delete item, count `rejected` |
| `413` | `{"error":"too_large"\|"envelope_too_large"}` | body > 512 KiB, or envelope > 64 KiB expanded | delete item, count `rejected` |
| `415` | `{"error":"bad_content_type"}` | — | delete item, count `rejected` |
| `422` | `{"error":"<short code>"}` with codes `bad_schema`, `bad_json`, `too_deep`, `too_many_nodes`, `string_too_long`, `bad_key`, `too_many_events`, `unknown_event`, `unknown_property`, `bad_property`, `member_caps`, `bad_part`, `consent_too_old`, `bad_id`, `bundle_mismatch` | envelope invalid | delete item, count `rejected` with the code |
| `426` | `{"error":"mod_too_old"}` | mod version below the minimum | stop uploading until a mod update; delete outbox items |
| `429` | `{"error":"player_limit"}` + `Retry-After` | per-player day cap (12 attempts or 4 MiB) | keep; retry after `Retry-After` |
| `429` | `{"error":"throttled"}` + `Retry-After: 60` | per-isolate soft throttle | keep; retry later |
| `503` | `{"error":"capacity"}` + `Retry-After` | global caps, stored-bytes/upload-index/in-flight guards, B2 caps or storage full, B2 error, D1 unavailable | keep; retry after `Retry-After` |
| `5xx` other, timeout, non-JSON | — | unknown | keep; normal backoff |

## `POST /v1/deletion` — deletion request

Request headers: `Content-Type: application/json`; `Content-Length` ≤ 4,096; `X-Tel-Account` (as above);
`X-Tel-Sent-At`; `X-Tel-Mod-Version`. No `X-Tel-Instance`: a This-instance request lists its `iid`s in the body.

Body: `tel-deletion.schema.json` (`tel-del/2`):
`{"schema":"tel-del/2","request_id","scope":"instance"|"account","iids":[…],"requested_at","mod_version","test"}`.

Behaviour (plan §13.4): derive `pid` (and the `ikey`s for `scope:"instance"`); one D1 **deletion batch**, idempotent by
`request_id` (a repeat changes nothing); `scope:"instance"` with `iids: []` keeps no state. Per player ≤3 new requests
a day, globally ≤100 a day, ≤3,500 active deletions.

| Status | Body | Meaning | Game action |
|---|---|---|---|
| `202` | `{"received":true}` | the request is recorded (or was already); identical whether or not any data exists | delete the note; show B1 (instance) or B2 (account) |
| `400` | `{"error":"bad_account"\|"bad_json"\|"bad_body"}` | malformed | keep the note; retry after 24 h; count `rejected` |
| `403` | `{"error":"account_not_eligible"}` | offline UUID (nothing can exist for it) | does not happen from the game (the Delete button is disabled for offline accounts, plan §4.4); if it does, delete the note and show the offline-account notice — never B1/B2 |
| `411` / `413` / `415` | `{"error":"length_required"\|"too_large"\|"bad_content_type"}` | — | keep the note; retry after 24 h |
| `422` | `{"error":"bad_schema"\|"bad_scope"\|"bad_id"\|"too_many_iids"}` | invalid body | keep the note; retry after 24 h |
| `426` | `{"error":"mod_too_old"}` | — | keep the note; retry after a mod update (never dropped) |
| `429` | `{"error":"player_limit"}` + `Retry-After` | >3 requests today for this player | keep; retry after `Retry-After` |
| `503` | `{"error":"capacity"}` + `Retry-After` | global deletion cap, active-deletion cap, D1 unavailable | keep; retry after `Retry-After` |
| other / timeout / non-JSON | — | unknown | keep; retry at the next start or world exit (plan §13.2) |

There is **no** deletion-status endpoint (plan §13.2, §27 Q17): `GET /v1/deletion-status` answers `404`.

## `POST /admin/<name>` — owner tools only

Header `Authorization: Bearer <ADMIN_TOKEN>` (compared in constant time); wrong or missing → `401
{"error":"unauthorized"}`. Body and answer JSON ≤ 256 KiB. Unknown `<name>` → `404`. Every admin call counts as one
Workers request (plan §11.2 `ADMIN_REQ_DAY`).

**List paging (`uploads`, `deletions`):** every answer is one page. The receiver stops adding records before the answer
would pass 256 KiB and never splits a record (a deletion with its ≤16 waits is one record; a page holds at least one
record). `next` is an opaque cursor string, or `null` when there is no more. To get the next page, send the same
request again with `"cursor": "<next>"` added. The cursor is keyset-based (`uploads`: `received_at`, `file_name`,
`file_id`; `deletions`: `request_id`), so rows with the same time are never skipped or repeated. A bad or foreign
cursor → `400`. `limit` is a maximum, not a promise; callers loop until `next` is `null`.

| Name | Request body | Answer (`200`) | Used by |
|---|---|---|---|
| `stats` | `{}` | `{day, accepted_today, global_cap, bytes_today, stored_bytes_estimate, upload_rows, inflight_rows, pending_rows, held_rows, dead_rows, ph_day, ph_month, ph_exc_day, ph_exc_month, quota_flags, b2_unavailable_until, backup_through, backup_lag_files, backup_lag_days, retention_blocked, deletions_active, deletions_overdue, rejected_by_code, ph_ids_rows, ph_ids_idle, ph_ids_cap_skipped, restore_open}` (last four added 2026-11-23, ZAR-594) | `tel-stats` |
| `uploads` | `{"since": "<received_at>", "limit": ≤2000}` or `{"older_than": "<instant>", "limit": ≤2000}`, each with optional `"cursor"` | `{rows: [{file_name, file_id, player_id, ikey, bundle_id, kind, bytes, received_at, backed_up, covered_by, test}], next}` (ordered by `received_at`, `file_name`, `file_id`; `next` = cursor or `null`) | `tel-backup`, `tel-retention`, `tel-find` |
| `upload-rows-delete` | `{"rows": [{file_name, file_id}] ≤500, "confirmed": "deleted"\|"not_present"}` | `{deleted, bytes_released}` | `tel-retention` (after B2 deletion) |
| `backup-progress` | `{"verified": [{file_name, file_id}] ≤2000, "backup_through": "<received_at>"}` | `{updated}` | `tel-backup` |
| `deletions` | `{"state": "active"}`, optional `"cursor"`, optional `"limit": ≤500` | `{deletions: [{request_id, player_id, scope, ikeys, cutoff_recv, requested_at, state, wait_overflow, forwarded_n, fence_mode, fence_count, fence_until, b2_done_at, b2_listing_started_at, b2_listing_not_before, ph_state, ph_person_uuids, ph_ids_left, test, settle_bypass, waits: [{bundle_id, kind, since, resolved_at, outcome, file_name, file_id}]}], next}` (ordered by `request_id`; `next` = cursor or `null`; `kind` is `b2`, `ph` or, since 2026-11-23, `restore`; `outcome` of a `restore` wait is `committed`, `failed` or `expired`) | `tel-delete-job`, `tel-backup --restore`, `tel-reconcile` |
| `deletion-update` | `{"request_id", "fence_add": ["<fence_hash>"] ≤2048, "fence_mode", "b2_done_at", "b2_listing_started_at", "rows_delete": {"before_cutoff": true, "limit": ≤5000}, "ph_state", "ph_person_uuids", "release_held": true\|false, "ph_ids_delete": {"limit": ≤1000}}` (every field optional except `request_id`; `b2_done_at` requires `b2_listing_started_at`, 2026-11-23) | `{ok:true, rows_deleted, more_rows, released, ph_ids_deleted, more_ph_ids}`; `409 {"error":"restore_open"\|"listing_too_early"\|"ph_not_done"\|"ph_ids_open"}` (rules below) | `tel-delete-job` |
| `deletion-complete` | `{"request_id"}` | `{ok:true}`, or `409 {"error":"not_complete","missing":[…]}` when the completion rule (plan §13.5) does not hold according to D1 (`missing` may name `waits`, `b2`, `rows`, `ph`, `fence`, `ph_ids`) | `tel-delete-job` |
| `ph-ids` (2026-11-23) | `{"player_id": "<pid>"}` or `{"idle_before": "<instant>"}` (must be ≤ now − 367 days), optional `"cursor"`, optional `"limit": ≤2000` | `{rows: [{player_id, ikey, first_at, last_at}], next}` (ordered by `player_id`, `ikey`; keyset cursor on both) | `tel-delete-job` (All-instances list), `tel-retention --ph-persons`, `tel-find` |
| `ph-ids-delete` (2026-11-23) | `{"rows": [{player_id, ikey, last_at}] ≤1000}` | `{deleted, changed}` (a row is deleted only if its `last_at` still equals the sent value and is ≤ now − 367 days; otherwise counted in `changed` and kept) | `tel-retention --ph-persons` (after verified person erasure) |
| `ph-flush` | `{"limit": ≤40}` | `{attempted, ok, pending, dead, skipped, held}` | `tel-reconcile` |
| `ph-replay` | `{"bundle_ids": [] ≤40}` (envelopes read from B2 by the tool and sent along as `{bundle_id, batch}`) | `{forwarded, refused_by_deletion, skipped_budget}` | `tel-reconcile --replay` |
| `forwards` (2026-11-23; amended ZAR-653) | `{"states": ["<state>"] 1–10, unique}`, optional `"player_id"`, optional `"cursor"`, optional `"limit": ≤2000` | `{rows: [{bundle_id, player_id, ikey, received_at, state, ever_ok, attempts, next_at, claimed_at, live_attempt, file_name, file_id}], next}` (`claimed_at`: nullable claim time; `live_attempt`: 0/1, an upload attempt exists; ordered by `received_at`, `bundle_id`; keyset cursor on both; `file_name`/`file_id` = the bundle's oldest `uploads` row, `null` when none; never `batch_json` or a claim token) | `tel-reconcile` (replay selection), `tel-stats` |
| `restore-admit` (2026-11-23) | `{"rows": [{file_name, bundle_id, player_id, ikey, kind, bytes, received_at, test}] ≤100}` (values from the backup index) | `{rows: [{file_name, token}` or `{file_name, refused: "deleted"\|"expired"\|"exists"\|"capacity"}]}` (same order as the request) | `tel-reconcile --restore-upload` |
| `restore-commit` (2026-11-23) | `{"rows": [{file_name, token, file_id}` or `{file_name, token, failed: true}] ≤100}` | `{committed, covered, released}` | `tel-reconcile --restore-upload` |
| `stored-reconcile` (2026-11-23) | `{"listed_bytes": <integer ≥0>, "listing_started_at": "<instant>", "listing_finished_at": "<instant>"}` | `{previous, stored_bytes_estimate}` | `tel-retention` (monthly full listing) |
| `test-enroll` (2026-11-23) | `{"player_id": "<pid>"}` | `{ok:true, expires_at}`; `409 {"error":"not_fresh"}`; `503 {"error":"capacity"}` | `tel-live-check` (before its first upload) |

Admin answers on error: `400 {"error":"bad_request"}`, `401`, `404`, `409` (above), `503 {"error":"d1_unavailable"}`.

### Admin additions of 2026-11-23 (ZAR-592) — rules

Nothing here changes what is collected, kept or sent. Each admitted write counts against the D1 day budget like any
other admin write; the owner tools reserve the receiver-measured cost (`src/limits.js` `D1_WRITES`) before calling.

Claim metadata (ZAR-653): `live_attempt` means an **unexpired** inflight upload (`admitted_at > now - INFLIGHT_TTL`),
not an expired row awaiting sweep. A null-timestamp claim can be replayed only without a live attempt;
otherwise `claimed_at` must be at least `CLAIM_TTL` old. Replay recovers the selected stale claim to pending
and invalidates its old nonce in the same transaction before reclaiming the archive batch. During an open
deletion barrier, an uncovered stale claim instead becomes `held_until_deletion` with the exact archive batch,
subject to both global and per-player hold room and the batch byte limit. Without room it stays `claimed`
with its nonce intact, available for a later owner replay; it never becomes payload-less `pending`.
Covered rows remain fenced. Quota-dropped
selection waits until the receiver's quota flags expire. Admin capture requests allow 150 seconds in the owner client.

**`forwards`.** `states` uses the receiver's forward states: `pending`, `claimed`, `ok`, `quota_dropped`,
`skipped_budget`, `rejected`, `dead`, `held_deletion`, `held_until_deletion`, `restored`; any other value → `400`.
Paging works like `uploads` (§ list paging). It only reads; a replay still goes through `ph-replay` and its guards.

**Restore (`restore-admit`, then B2, then `restore-commit`).** For each row `restore-admit` refuses with
- `deleted` — an active deletion covers it (the same rule as upload admission: in the scope with
  `received_at < cutoff_recv`, or its bundle's fence hash), or (amendment of 2026-11-23) an active deletion in
  `fence_mode = 'time'` has the row's `ikey` in its scope, **whatever the row's `received_at`**. The backup index has
  no translated `finalised_at`, so the time fence cannot be checked exactly; the stale rule bounds it to ≥
  `received_at` − 35 days and a deletion is active for ≈32 days at most, so this refusal never lets a fenced bundle
  back. The backup copy of a post-cutoff row is kept; the tool may restore it after the deletion completes.
  `restore-commit` does not re-check the time fence (a reservation admitted earlier commits by the rules below);
- `expired` — `received_at` is older than the B2 retention (120 days), so retention would delete it at once;
- `exists` — an `uploads` row with this `file_name` exists (B2 still holds a version; nothing to restore);
- `capacity` — the stored-bytes or upload-row cap would be passed, or 100 restore reservations are open.

Otherwise it records a reservation (`token`, opaque, valid 24 h) and adds `bytes` to the stored-size estimate in the
same D1 batch. The tool then uploads the backed-up file **byte for byte** (receipt member included) under the same
`file_name` and file info (`pid`, `ikey`, `bundle`, `kind`, `recv`, `test`) with the `tel-restorer` key, and calls
`restore-commit`:
- `{file_name, token, file_id}` → inserts the `uploads` row with the original `received_at`, `backed_up = 1`, and a
  `forward` row in state `restored` when the bundle has none (never forwarded by itself; `ph-replay` may claim it
  under its normal guards). If a deletion that covers the row became active after admission, the row is stored with
  `covered_by` set, its forward row is `held_deletion` (never `restored`), it is counted in `covered`, and the
  deletion's `restore` wait for this token is resolved with the file name and id (the deletion job then deletes that
  exact version; rules of 2026-11-23 below). A repeat with the same token and `file_id` changes nothing and still
  counts as committed.
- `{file_name, token, failed: true}` → only when the B2 upload certainly did not happen; releases the reserved bytes
  (`released`). An unclear upload is never reported as failed: the tool checks the name's versions first.
- An unknown or expired token → `400`. A reservation not committed within 24 h is removed, and its bytes **stay**
  counted (B2 may hold the file); the monthly orphan audit removes any unindexed version and `stored-reconcile`
  corrects the estimate.

**`stored-reconcile`.** Allowed only after one complete listing of every version under both prefixes (`t1/`,
`test/`), with `listing_started_at` ≤ `listing_finished_at` ≤ now and `listing_started_at` not older than 24 h,
else `400`. The receiver sets the estimate so that it is **never below** the B2 total at the time of the answer
(for a complete listing): `listed_bytes` plus the bytes of every upload, in-flight reservation and restore
reservation admitted from `listing_started_at − INFLIGHT_TTL` (restore: `− 24 h`) on. It may be above the true total
by those bytes; it is never lowered below them.

**`test-enroll` and the settle bypass.** `test-enroll` registers a fresh test `player_id` (the live check's random
test UUID, §16.5). It answers `409 not_fresh` when any `inflight`, `name_bind`, `uploads`, `forward`, deletion or
enrollment row exists for that `player_id`, and `503 capacity` when 20 enrollments are open. An enrollment lasts 7
days and is removed by `deletion-complete` for that player or by expiry. If a bundle with envelope `test:false` is
committed for an enrolled `player_id`, the enrollment ends at once.

A deletion has `settle_bypass: true` only when **all** hold: the deletion's `test` is true, its `player_id` has an
open enrollment, and every `uploads` row of that player has `test = 1`. The public `test` field alone never gives a
bypass. With `settle_bypass`, `deletion-update` and `deletion-complete` skip only the **settle times**
(`B2_SETTLE` and `PH_INGEST_SETTLE` after the cutoff or a wait's end, and the 24 h gap before the second B2
listing); an open wait still blocks until it is resolved or expires by its normal TTL, and every other check stays. `/admin/deletions` reports `settle_bypass` so
the tools follow it; a tool never skips a settle time on its own.

### Additions of 2026-11-23 (ZAR-594): PostHog ID list, hold rule, restore deletion fence — rules

Plan: §9.2 step 9, §9.7, §12.4, §13.4, §13.5 (owner Q18 answer of 2026-11-23). Nothing here changes what is collected,
sent or asked (the shared-key header O-1 was rejected; see the last paragraph).

**PostHog ID list (`ph_ids`).** One D1 row per (`player_id`, `ikey`) whose `distinct_id` PostHog may hold data for.
- *Record before forwarding.* The commit batch (`/v1/bundle`), `restore-commit` and every forward claim (piggyback,
  `ph-flush`, `ph-replay`, release of held rows) upsert the pair's row **in the same D1 transaction** that creates or
  claims the forward row. `last_at` = receiver time of that commit or claim; an existing row is rewritten only when its
  `last_at` is older than the start of the current UTC day (so ≤1 write per pair per day). No forward of a bundle can
  start without its pair's row: if the upsert is refused by a cap (`PH_IDS_MAX` 850,000 rows, `PH_IDS_PER_PLAYER_MAX`
  32 pairs per player), the forward row is written `skipped_budget` instead of claimed or held, the bundle stays in
  B2, and `ph_ids_cap_skipped` counts it; a claim from `pending` is refused the same way.
- *Complete for "All instances".* The deletion job takes the list with `ph-ids {player_id}` (≤32 rows, one page) at
  its PostHog step. Every covered forward was claimed before the cutoff (claims of covered data never start after the
  deletion batch) or is a resolved `ph` wait, so its pair is in the list; post-cutoff forwards in the scope are held
  (next item). The job also unions the HogQL `distinct_id` lookup and the D1/backup-index ikeys; an ID found there but
  not in the list is included and reported as `ph_list_gap` (an alert, not an outcome).
- *Removal (not a history).* (a) `deletion-update` with `ph_ids_delete` deletes the scope's rows with
  `last_at < cutoff_recv`, only once the deletion's `ph_state` is `nothing_found`, `already_removed` or `completed`
  with a zero count (else `409 ph_not_done`); rows with later activity describe kept post-cutoff data and stay.
  `ph_ids_left` in `/admin/deletions` counts the scope's rows still to remove; `deletion-complete` requires 0.
  *Cleanup before release (amendment of 2026-11-23).* `release_held: true` is refused with `409 ph_ids_open` while
  `ph_ids_left > 0`; in one call with both fields, `ph_ids_delete` runs first and the release follows only if
  `ph_ids_left` is then 0. Reason: the once-a-day rewrite lets a same-UTC-day claim after c keep a `last_at < c`
  (for example with `settle_bypass`); with the barrier in the hold rule below no claim of S happens before cleanup,
  and after it every claim inserts a fresh row or touches one with `last_at ≥ c`.
  (b) `ph-ids-delete` removes idle rows (`last_at` ≥ 367 days old: PostHog's 1-year event retention from an event
  time ≤ forward time + 24 h, plus one day) only after `tel-retention --ph-persons` verified that PostHog holds no
  person for them. Nothing else removes a row; the list never records deletions.

**Hold rule, both scopes.** While deletion D (scope S, cutoff c) is active, a bundle whose `ikey` is in S (All: any
ikey of the player; This instance: D's ikeys) and whose admission is at or after c gets forward state
`held_until_deletion` with its exact batch (per player ≤200, then `dead`), whether D is `account` or `instance`
scope. Held rows are released to `pending` by `deletion-update {"release_held": true}` only after D's PostHog part is
done. In the normal This-instance case nothing is held (the instance's next send uses a new `iid`, so a new `ikey`
outside S); the hold matters when another installation still sends under an ikey in S (plan §5.2 copies) or a
restored folder brings an old `iid` back. A release, retry or replay never claims a row while any active deletion
covers it (`received_at < c` and in S → `held_deletion`), and never claims a held row before its deletion's PostHog
part is done. The deletion batch turns rows of S in `pending` **or `held_until_deletion`** (an earlier deletion's
held data) with `received_at < c` into `held_deletion`.
*Barrier (amendment of 2026-11-23).* "D's PostHog part is done" above means, for every claim and hold decision: D's
`ph_state` is `nothing_found`, `already_removed` or `completed` **and** no `ph_ids` row of S has `last_at < c`. Until
then no claim of a forward row whose `ikey` is in S starts, whatever its `received_at` and state (`pending`,
`restored`, `held_until_deletion`): a covered row becomes `held_deletion` as before; any other row stays in its state
(`ph-replay` counts it in `refused_by_deletion`, `ph-flush` in `held`), except that stale replay claims
are parked with their archive batch as specified above. A new commit in S gets
`held_until_deletion`.

**Restore deletion fence.** Restore reservations are tracked in D1 (`restore_reservations`: `token`, `file_name`,
`bundle_id`, `player_id`, `ikey`, `bytes`, `received_at`, `admitted_at`, `expires_at` = `admitted_at` + 24 h,
≤100 rows, all `open`). A row is removed when it is resolved (committed, failed or expired); a deletion's `restore`
wait keeps the outcome and `resolved_at` for as long as the deletion is active.
1. *Admission after c.* `restore-admit` refuses a row covered by an active deletion (`deleted`), as before.
2. *Open at c.* The deletion batch snapshots every `open` reservation in S with `received_at < c` as a
   `deletion_waits` row `kind = 'restore'`, `bundle_id` = the reservation's bundle, `attempt_id` = its token. These
   waits count toward the 16-wait cap. The deletion row also stores `restore_until` = the latest `expires_at` among
   them (null when none); on overflow `wait_overflow = 1` and the rules below use `restore_until` for the waits that
   did not fit.
3. *Resolution.* `restore-commit` with `file_id` → wait resolved `committed` with the file name and id (the job deletes
   that exact version); `failed: true` → resolved `failed` (no file); the 24 h expiry (piggyback or job sweep, in the
   same transaction that removes the reservation) → resolved `expired` (unclear: the tool may have written a version
   and not committed it). A commit after expiry is refused (`400`) and leaves at
   most an unindexed version, which the listing rule below finds. `tel-reconcile --restore-upload` never starts a B2
   upload later than `admitted_at + 23 h` and uses a ≤10-minute client timeout.
4. *Listing that may serve as deletion evidence.* `b2_listing_not_before` = the latest of c + `B2_SETTLE`, and, for
   every `restore` wait of D, its `resolved_at` + `B2_SETTLE` (`expired` waits: `expires_at` + `B2_SETTLE`; with
   overflow: `restore_until` + `B2_SETTLE`). `deletion-update` with
   `b2_done_at` is refused with `409 restore_open` while any `restore` wait of D is unresolved, and with
   `409 listing_too_early` when `b2_listing_started_at` (the start of the job's **second**, final zero listing over
   both prefixes) is before `b2_listing_not_before` or is not ≥24 h after the latest resolution or expiry of any of
   D's waits (all kinds). An attestation from an earlier listing can therefore never be accepted after a restore wait
   resolves. `rows_delete` keeps requiring an accepted `b2_done_at`.
5. *Completion.* `deletion-complete` additionally requires every `restore` wait resolved and no `open` reservation
   in S with `received_at < c`.
These rules apply with `settle_bypass` too, except that it skips the `B2_SETTLE` and 24 h parts (never an open wait).

**Owner item O-1 (shared-key detection) was rejected by the owner on 2026-11-23: it is not part of this contract; known limit in plan §5.2.**

## Headers the receiver adds to B2 uploads (for reference)

`X-Bz-File-Name` (URL-encoded name of plan §9.3), `Content-Type: application/gzip`, `X-Bz-Content-Sha1`, and file info
`X-Bz-Info-pid`, `X-Bz-Info-ikey`, `X-Bz-Info-bundle`, `X-Bz-Info-kind`, `X-Bz-Info-recv` (+ `X-Bz-Info-test: true`).
