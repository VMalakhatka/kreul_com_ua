# Durable Full-Card Synchronization

Contract v1, implementation verified locally 2026-10-23. Production deployment is
a separate operation. This replaces the WordPress full-catalogue HTTP wait; stock,
prices and supplier visibility settings are unchanged. See the [full-card hash and
shipping measurement contract](FOLIO_FULL_SYNC_SUPPLIER_HASH.md).

## API and Storage

All routes require `X-Auth-Token` matching `lavka.full-sync-token` from runtime
`LAVKA_FULL_SYNC_TOKEN`. If this dedicated value is unset/blank, existing deployments
fall back to `lavka.token` (`LAVKA_TOKEN`). When the dedicated value is set, only
that value authenticates these routes: it does not alter credentials of prices,
assembly, other Java controllers or outbound Java-to-Woo calls. Keep WordPress
Total Sync's existing `api_token`; configure Java to match it instead of rotating
the shared token. Both values unset disables this API (503 `JOB_API_NOT_CONFIGURED`);
missing/wrong credentials return 401 `UNAUTHORIZED`, including with the global
exception advice enabled. Responses are `Cache-Control: no-store`. Never log tokens.

- `GET /admin/sync/jobs/capabilities`: `protocol:1`, `persistent:true`,
  `maxChunkSize:100`, `activeJobId` (empty when none).
- `POST /admin/sync/jobs`: 202 with job state. Required request: canonical UUID
  `jobId`, UUID `lockToken`, `limit` 1..1000000, `pageSizeWoo` 1..100,
  `cursorAfter` (WordPress sends `!` initially), `dryRun`, `forceRefresh`.
- `GET /admin/sync/jobs/{id}`: state, or versioned 404 `JOB_NOT_FOUND`.
  Reading also wakes an idle job at a confirmed boundary, but never repeats an
  uncheckpointed chunk. Duplicate POST with exactly the same ID and payload is
  idempotent, including after completion. A changed payload is 400; a different
  active job is 409. Acceptance only persists intent; callback verification is
  performed by the background worker, never inside the POST response wait.
- `GET /admin/sync/jobs/{id}/chunks?after=0`: at most 100 durable chunk results,
  ordered by chunk number; paginate using the last returned number.

Flyway **V19** creates `lavka_full_sync_job` and `lavka_full_sync_chunk` in the
configured WordPress MariaDB datasource, not MSSQL. A unique nullable active slot
permits only one unresolved job. Results/history are retained; no automatic purge.
State JSON contains the private lease token; exports/backups need normal secret
handling. Public API excludes token, internal request and worker identity.

## Execution and Meaning of Counts

One Java worker scans existing Woo IDs once in bounded windows of up to 100,
then handles Folio additions in a separate pass of the same maximum size.
Writes are subdivided into batches of at most 25 items. The processed count
includes existing comparisons and proposed creations. A final checkpoint with
zero proposed creations can still be necessary. PAUSED_LIMIT indicates the
safety budget was reached before completion. Normal runs retain
hash-based skipping; force refresh ignores hashes. Dry run does not write products
or category descriptions; existing diff category-path resolution may create missing
categories, as in the legacy preview. Do not describe this as an entirely read-only
preview. The JSON counter `drafted` counts confirmed transitions to draft (planned
transitions in dry run). Restoring a card counts as an update. Existing historical
jobs retain the old meaning of this counter (permanent removal). No API field was
renamed. Label new results "Moved to draft". Counts are checkpointed chunks only; an uncertain final chunk may have
additional writes that are deliberately not claimed as confirmed progress.

Before each chunk Java confirms the same WordPress lease through authenticated
`POST /wp-json/wc/v3/lavka-full-sync/lease` (read-only callback; Woo REST key user
must have `manage_woocommerce`). A missing callback pauses at the saved boundary;
a subsequent poll resumes the same ID. A connection-scoped MariaDB named lock
also excludes workers in another JVM and the legacy synchronous full-sync routes.

Before work, `inFlight=true` is persisted. After all acknowledged writes, cursor,
counts and the complete chunk result are committed together. If this checkpoint
fails, no next chunk runs. Recovery first obtains the MariaDB worker lock; an
uncheckpointed chunk becomes `OUTCOME_UNKNOWN`, never an automatic replay.

| State | Meaning | Safe to release WordPress lock |
|---|---|---|
| QUEUED / RUNNING | Active or waiting at a confirmed chunk boundary | No |
| COMPLETED | Catalogue exhausted, no recorded errors | Yes |
| COMPLETED_WITH_ERRORS | Explicit item rejections, or a confirmed read/preparation failure | Yes |
| PAUSED_LIMIT | Safety budget reached; cursor saved, catalogue incomplete | Yes |
| OUTCOME_UNKNOWN | Missing checkpoint or uncertain Woo/category write response | No |

Normal product errors in a complete Woo batch response are recorded and other
chunks continue. Malformed/truncated receipts and write transport failures never
trigger batch retries or recursive splitting. Category POSTs inside diff and
description writes also bypass legacy automatic retries in this workflow.
`safeToRelease:true` is emitted only after Java has stopped issuing writes for
this job; WordPress validates job identity and request fields before unlocking.

## SKU matching and publication guard

Start a new durable job with the default cursor or "!" only. The worker scans Woo by
ascending product ID. W1 checkpoints carry the last ID, initial inventory fingerprint
and cumulative fingerprint of the ordered (ID, raw SKU) pairs. A skipped row, duplicate
identity or inventory drift fails the job before the creation pass. A1 checkpoints
advance within the complete sorted Folio SKU list, checking its fingerprint on resume.
The list of missing products can shrink without shifting that position. A final additions
pass is required even if every existing card was seen. Keep checkpoints opaque.
Drain active and paused jobs before upgrade or rollback. Never resume a legacy SKU
checkpoint under W1, or send W1/A1 to an older worker. Inspect prior writes and
create a fresh job after resolving a failed checkpoint. The standalone legacy diff
endpoint retains its old SKU semantics.

Only for identity,
leading/trailing spaces are trimmed and runs of spaces, tabs, CR/LF and NBSP
become one space. For example, Folio `ЯЯЖ-НАБОР НД №  7` updates the existing
Woo `ЯЯЖ-НАБОР НД № 7` by product ID without rewriting its SKU. Set № 8 remains
a separate item. Before proposing a creation, include products and variations
outside the current Woo page. Advance past the raw rows examined, even if all
of them are aliases that need no creation.

Do not infer identity when two source rows or two Woo IDs have the same match
key, or create a new card alongside a Woo SKU differing only by word boundaries.
Before planning a removal and again when building the outgoing batch, check the
entire Folio export source with spaces removed. For example, `AB12` and `AB 12`
are not auto-merged but their resemblance vetoes deletion. A failed read is not
evidence of absence. Re-read the Woo SKU and ID before preparing the draft;
there is no fallback to trash by SKU. A conflict stops the affected batch before product writes;
inspect the reported SKU (`FULL_SYNC_SKU_AMBIGUOUS` / `FULL_SYNC_DELETE_BLOCKED`).
No data migration or restoration of previously deleted Woo IDs is performed.

The Java writers send only `create` and `update`. The legacy diff name `toDelete`
means missing candidates, never permission to delete. When a published product
disappears, update only its ID, status and `_lavka_folio_auto_draft` marker
(`v1:<productId>:<FullSyncSku.key>`). If it returns, only a draft carrying that
exact marker is republished and the marker reset to `0`, even with an unchanged
hash. Other existing cards retain their publication status, including during
force refresh. Manual drafts are not claimed. A repeated absence is a no-op.
Read the status, identity, hash and marker again before the write. A change
vetoes the batch. Verify ID, status and marker in the Woo receipt. An uncertain
transition must be inspected, never retried automatically. The pre-write check
is not an atomic lock against edits inside WordPress during the HTTP call.

Before any withdrawal, compare the complete export key set to published Woo SKUs
and previous marked drafts across all pages. Empty sources, no common SKU,
ambiguous keys, or more missing products than `min(25, max(1, floor(managed/100)))`
block withdrawal. Inspect `FULL_SYNC_DRAFT_LIMIT_EXCEEDED` and restore source
coverage before retrying; previous automatic drafts count towards the limit.
This threshold detects large drops, not isolated omissions in a partial feed.
Do not roll back to a writer that treats missing SKUs as deletions. Suspend full
sync first and inspect marked IDs and any uncertain receipts.

If a job reports `READ_WOO_SKU_ALIASES` and MariaDB error 1270, check that
the Java query uses a UTF-8 NBSP literal rather than `CONVERT`. The latter
can conflict with the SKU column's collation inside `REPLACE` when the JDBC
connection uses a different collation. The fix requires no schema or SKU edits.
The regression test `FullSyncSkuAliasesMariaDbTest` uses temporary tables on
the same opt-in loopback database as `FullSyncJobMariaDbTest`.

## Rollout and Recovery

1. Obtain deployment approval and ensure old synchronous Java full sync has
   actually finished. Its old WordPress timeout is not proof of completion.
2. Back up database/code. Deploy WordPress Total Sync 0.2.0, its JS/CSS/translations
   and `lavka-ecosystem-lock.php` together first. Old Java then leaves jobs waiting
   for a compatible API without taking a protected lease.
3. Deploy Java with V19 and verify health, authenticated capabilities and callback
   credentials. Do not repair/rewrite old Flyway checksums as part of this task.
   If Total Sync uses a different token from the other Woo services, set only
   `LAVKA_FULL_SYNC_TOKEN` in the private production env and its local deploy source,
   then recreate the container. Preserve `LAVKA_TOKEN`, other env keys and all Woo
   options. Compare credentials without printing them. On failure restore the
   previous image/env; a restart alone does not reload Docker environment values.
4. Start an approved bounded job. Check matching ID, chunk history, cursor,
   terminal status and released lock. A real full run requires separate approval.
5. Keep recurring WordPress cron and recovery ticks enabled. A terminal failure
   does not remove the next daily/weekly schedule.

On HTTP loss: query the same ID. A never-acknowledged ID may be submitted again
only after protocol-v1 `JOB_NOT_FOUND`, with identical ID/payload. An acknowledged
job disappearing means inconsistent/restored state, not permission to restart.
`OUTCOME_UNKNOWN` has no automatic reset or replay endpoint: inspect Java/Woo logs,
last chunk and actual affected cards, confirm all involved writers have ended,
then perform an explicitly approved reconciliation/recovery. Never clear the lock
solely because its timestamp is old. This conservative hold is intentional.

Rollback is safe only after a confirmed terminal job and lease release. Keep V19
tables/history; do not drop them, replay an uncertain chunk, or roll back the MU
lease guard while a job is unresolved. Legacy endpoints remain compatibility-only,
not the recommended large-catalogue transport.

## Verification

For a preparation failure, `error` retains its existing protocol code. The first
entry in `errors` describes the attempted (1-based) chunk, its last confirmed
cursor (`after`, **not** an offending SKU), the operation, exception type and,
where available, application source location, SQLSTATE/vendor code or HTTP status.
This entry is kept even if earlier item errors filled the bounded history. In
Total Sync open the terminal log entry and its details; correlate the job UUID
with the Java log if needed. No SQL text, request/response body or connection
string is copied to WordPress. An explicit per-item rejection identifies the
sent create SKU or update/delete product ID, not another item in the batch.
Unknown write outcomes still require reconciliation; these diagnostics never
advance a cursor or initiate a retry.

`FullSyncJobServiceTest`, `SyncDurableChunkTest`, `FullSyncJobControllerTest`,
`WooUnitAttributeClientTest` and existing full-card/unit/hash tests cover
idempotency, safe recovery, auth, malformed receipts and non-retrying writes.
`FullSyncJobMariaDbTest` is opt-in with `-Dfullsync.test.mariadb.port=<local-port>`;
it uses only disposable `full_sync_job_test`, checks V19, transaction rollback,
one active slot and cross-connection worker exclusion. No live Folio/Woo writes
are needed for this test suite.
