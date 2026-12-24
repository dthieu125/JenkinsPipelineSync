# Pipeline Script Sync 2.2.0 — Phase C design

## Goal

Deliver the six Phase C directions from `feature.md` in one backward-compatible
2.2.0 release while preserving the 2.0.0/2.1.0 security model:

1. Cross-platform CLI (`cli/`) and minimal VS Code extension (`vscode-extension/`).
2. Git branch/commit/PR metadata attached to pending changes and shown in the dashboard.
3. Scoped device tokens (job/folder patterns) plus item-scoped Jenkins users for
   status/pull/report/push; scope management UI and enrollment scope capture.
4. Server-side three-way merge and web conflict resolution (base / local / remote).
5. Periodic snapshots and drift alerts for out-of-band Jenkins UI edits.
6. CI helpers, optimistic concurrency on direct push, and watcher locking.

All new persisted model fields are optional and XStream-friendly (no-arg
constructors, defaults for missing XML fields). Existing 2.1.0 state files load
unchanged.

## Security and compatibility invariants

- Device tokens still cannot push, dismiss, import, export, rollback, merge, or
  view history. They may only call `jobs`, `status`, `pull`, `report` within their
  scope; empty/absent scope keeps the legacy "all jobs" behavior.
- Non-admin Jenkins users keep no plugin authority unless Jenkins item ACLs grant
  them `Item.READ` (read endpoints) or `Item.CONFIGURE` (report and push). Global
  admin-only operations remain `ADMINISTER`-only.
- Admin-only dashboard pages remain behind `ADMINISTER`.
- Report attribution, CSRF exemptions, fail-closed validation, and rollback
  reconciliation semantics are unchanged.
- Direct push accepts an optional `baseHash`; when supplied and stale the server
  returns `409 CONFLICT` and does not touch the job.
- Existing tests must keep passing without edits to their assertions.

## 1. Cross-platform CLI and VS Code extension

`cli/scriptsync.js` is a zero-dependency Node.js (>=18) CLI with wrappers
`cli/bin/scriptsync` and `cli/bin/scriptsync.cmd`.

Commands:

- `init` / `enroll`: write JSON config and optionally exchange an enrollment code
  for a device token saved in a separate 0600 token file (never inside the config).
- `pull`, `push`, `diff`, `report`, `watch`: map Jenkins jobs to local files via
  config `jobs` mapping; atomic writes; state file stores last-synced hashes;
  push sends `baseHash` for optimistic concurrency; watch serializes cycles with
  a lock file.
- `git-review`: create/switch branch, commit the mapped file, optionally push the
  branch, then report the change with branch/commit/PR metadata.
- `validate`, `export`, `import`, `history`, `rollback`, `merge`, `drift`,
  `drift --ack`, `snapshot`.

Exit codes: `0` success, `1` request/usage error, `2` drift/conflict/diff found
(CI-friendly). Config supports env references (`tokenEnv`, `apiTokenEnv`,
`tokenFile`), never requires a raw token on disk.

VS Code extension is a thin `child_process` wrapper exposing Pull, Push, Diff,
Report and Status commands plus a diff preview using `vscode.diff`.

## 2. Git/PR review metadata

`PendingChange` gains `branch`, `commitSha`, `pullRequestUrl`. The report endpoint
accepts and validates them: branch <= 200 chars without control chars, commit SHA
7–64 hex chars, PR URL http(s) <= 512 chars. Dashboard list and detail show the
metadata and link the PR. `report` JSON keeps existing fields and adds the metadata.

## 3. Scoped authorization

- `ScopeMatcher` matches a job full name against patterns: empty or `*` = all;
  exact job/folder (folder also matches descendants); `folder/*`, `folder/**`;
  glob `*` (single segment), `**` (any), `?`.
- `SyncDevice` gets `scopes`; `EnrollmentCode` gets `scopes` copied to the enrolled
  device. Dashboard enrollment form accepts comma-separated scopes; device table
  shows and edits scopes (`POST saveDeviceScope`).
- Device API filters `/jobs`, rejects out-of-scope `status`/`pull` with 403, and
  `reportAs` returns `FORBIDDEN`.
- `SyncActor` gains an `admin` flag and scopes. `resolve` returns an admin actor,
  a device actor, or a non-admin authenticated Jenkins user actor. A new
  `SyncPermissions` helper centralizes item permission checks. API `jobs`, `status`,
  `pull`, `report`, `push` accept item-scoped users; write operations require
  `Item.CONFIGURE` on the target job. Device tokens remain limited to the four
  legacy endpoints.
- New admin APIs: `POST /script-sync-api/device/scope` (also dashboard form).

## 4. Three-way merge

`MergeService.merge(base, local, remote)` performs line-based diff3 using
`java-diff-utils` deltas from base to each side. Non-overlapping changes combine;
identical overlapping changes apply once; differing overlaps become conflict
blocks with base/local/remote line lists. `SyncService.mergePreview(changeId)`
reads base=`oldScript`, local=`proposedScript`, remote=current Jenkins script and
returns merged preview plus conflicts. `SyncService.resolveMerge(changeId,
resolutions, skipValidation)` rebuilds the script choosing `local`, `remote`,
`both` (local then remote), or `base` per conflict, validates, applies, marks the
change APPLIED, records history source `merge`, and reconciles others.

Stale push no longer discards the original base script: it keeps `oldScript` as
the reported base so merge preview remains meaningful (status and baseHash update
still match existing tests).

APIs: `GET /script-sync-api/merge?id=...` preview, `POST /script-sync-api/merge`
with `id` and `resolutions` array. Dashboard ChangeDetail shows a three-way section
for actionable changes when base != remote, with per-conflict selectors and a
"Resolve and apply" POST.

## 5. Snapshots and drift detection

`DriftAlert` model (id, jobFullName, expectedHash, actualHash, detectedAt,
acknowledgedAt, acknowledgedBy). `SyncService.runDriftCheck(actor, snapshot)` scans
all inline jobs: on first sight it records a `snapshot` history version; when the
current hash differs from the latest stored version it records a `snapshot`
version (when snapshot=true) and creates an alert unless an unacknowledged alert
with the same job+actualHash exists. `AsyncPeriodicWork` runs every minute and
executes when `driftCheckIntervalMinutes` has elapsed since the last persisted
check (default 15; range 1–1440).

APIs: `GET /script-sync-api/drift` (alerts + status), `POST /script-sync-api/drift`
(action `check|snapshot|ack`), admin only. Dashboard lists drift alerts with
Acknowledge, Check now, Snapshot now, and interval setting. CLI `drift`,
`drift --check`, `drift --ack`, `snapshot`.

## 6. CI integration and concurrency

- `POST /script-sync-api/validate` (admin or item-scoped user with `--job`) wraps
  `ScriptValidator` without touching jobs.
- Direct push `baseHash` mismatch returns `CONFLICT` (409) with `currentHash`.
- CLI `diff --check`, `drift` exit 2 on differences/drift; `export`/`import` give
  CI restore; config + lock file prevent concurrent watcher cycles on one
  workspace, and server optimistic concurrency prevents cross-workspace overwrite.
- CLI uses a lock directory (`<stateDir>/locks/<name>.lock`) with stale-lock
  expiry so multiple watchers can run in separate folders/states.

## Compatibility / tests

New Java tests cover scope matching/enforcement, merge, drift/snapshot, git
metadata, optimistic concurrency, item-scoped users and dashboard UI additions.
Node tests cover CLI helpers and commands against a local mock HTTP server.
Manual Jenkins/Windows/VS Code checks remain explicitly pending in docs.
