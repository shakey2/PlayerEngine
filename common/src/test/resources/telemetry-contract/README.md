# Telemetry shared contract — frozen 2026-11-22 (plan WS0)

2026-11-22 clarification: depth cap and key pattern scope (ZAR-584); no collected field changed
2026-11-23 clarification: admin list paging (`cursor`/`next`, byte-bounded pages) and receipt `ph_state` meaning
(planned disposition) (ZAR-584); no collected field changed
2026-11-23 addition: admin `forwards`, `restore-admit`, `restore-commit`, `stored-reconcile`, `test-enroll`, and the
receiver-decided `settle_bypass` (ZAR-592; plan header note of 2026-11-23); no collected field changed
2026-11-23 addition (ZAR-594, owner Q18 answer): PostHog ID list (`ph_ids`, admin `ph-ids`, `ph-ids-delete`,
`deletion-update.ph_ids_delete`), `held_until_deletion` for both deletion scopes, restore deletion fence (`restore`
waits, `b2_listing_started_at`, `b2_listing_not_before`, `409 restore_open`/`listing_too_early`/`ph_not_done`), four
`stats` fields; shared-key header pending owner confirmation O-1 (not in force); no collected field changed
2026-11-23 amendment (ZAR-592 blockers): `restore-admit` refuses every row of a time-fence deletion's scope
(`deleted`); `ph_ids` cleanup before release (`409 ph_ids_open`) and the claim barrier in the hold rule; no collected
field changed

These files are the single shared contract between the game (PlayerEngine, Player2NPC), the receiving program, the
owner tools and the study setup. They implement `masterplan/user-telemetry-plan.md` with the owner changes of
2026-11-22 applied (plan §32).

`task_outcome` error rows may use the fixed lowercase stop reasons `invalid_argument`, `unknown_command`, `no_suitable_site`, `timeout`, `rejected` or `other`. `unrecognized_command` is the task type sentinel when no registered command ID is available; older records may contain `Unknown`, a null stop reason, or uppercase cancellation names and remain valid.

| File | What it fixes | Plan |
|---|---|---|
| `tel-envelope.schema.json` | `tel/1` envelope (first gzip member of every upload) | §7.1, §7.2, §9.2 |
| `tel-summary.schema.json` | `summary.json` member (`tel-summary/1`) | §3, §7.2, §10.2 |
| `tel-ai-call.schema.json` | one line of `ai_calls.jsonl` (`tel-ai-call/1`) | §3 A1, §6.7 |
| `tel-failure.schema.json` | one line of `failures.jsonl` (`tel-failure/1`) | §3 F1, F2, D3 |
| `tel-receipt.schema.json` | receipt member the receiver prepends (`tel-receipt/1`) | §7.1 |
| `tel-deletion.schema.json` | deletion request body (`tel-del/2`, two scopes) | §9.1, §13 |
| `events-allowlist.json` | PostHog events, their properties, types and caps; common properties | §10 |
| `id-vectors.json` | `N()`, eligibility, `player_id`, `ikey`, `distinct_id`, `fence_hash`, B2 names, fixed test key | §4.2, §4.3, §9.3 |
| `receiver-api.md` | every endpoint, header, body and status code, deletion and admin endpoints included | §8.4, §9, §13 |

Rules:
1. **Frozen.** No lane edits these files. A needed change goes to the orchestrator, who changes the plan first and
   then this folder, in one step, and tells every lane.
2. **Byte copy for the game.** PlayerEngine's self-tests read a byte-identical copy in
   `common/src/test/resources/telemetry-contract/` (made by lane D; checked by SHA-256 in
   `script-tools/check-telemetry-privacy.ps1`).
3. **Both sides test the same vectors:** `telemetry-receiver/test/contract.test.mjs` and `ids.test.mjs` (lane A) and
   `TelemetryIdsSelfTest` (lane D) must pass every entry of `id-vectors.json`; the receiver and the bundle writer
   validate sample envelopes and deletion bodies against the schemas.
4. **JSON Schema subset.** The schemas use only `type`, `enum`, `const`, `minimum`, `maximum`, `minItems`,
   `maxItems`, `uniqueItems`, `maxLength`, `pattern`, `items`, `properties`, `required`, `additionalProperties`,
   `maxProperties`, `propertyNames`, `oneOf`, `allOf`/`if`/`then`, `$ref` to local `$defs` — so a small validator
   without npm packages can check them. Keys starting with `requires_category`, `crash_bundle_only`, `description`
   are annotations.
5. **Never in any of these shapes:** the raw account UUID (headers only), the `iid` (headers and the deletion body
   only), names, paths, chat or any typed/spoken/model text.
