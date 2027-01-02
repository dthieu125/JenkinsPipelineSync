# Changelog

All notable changes to **Pipeline Script Sync** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## 4.1.0

- Download a ZIP named after the job and run the same PowerShell client on Windows or Linux. Use `setup.ps1` once and `sync.ps1` with optional switches in each folder.
- New admin setups automatically push script-only edits after validation and baseline checks. Select Review explicitly to require approval. Existing client installations retain their previous behavior.
- Review changes on the refreshed dashboard. Both review pages use **Apply script to this job**. Applied entries use retained history for side-by-side and unified comparisons, including direct pushes.
- Administrators can export an inline Jenkinsfile to a selected Jenkins agent. The agent receives a one-way copy over the Jenkins connection. No credentials or job configuration files are exported.

## 4.0.0

- Bring together job setup, the connections dashboard and the Windows client. See the Windows quick start in docs/USAGE.md.

## 3.5.0

- Support per-folder modes, VS Code conflict comparison, private paths and owner or administrator disconnect.

## 3.4.0

- Split full job exports into editable YAML and inline code. Review a configuration diff and reject stale updates.

## 3.3.0

- Run individual or nested Windows watchers with shared folder locks, status launchers and batched heartbeats.

## 3.2.0

- Add the job menu and a Windows bootstrap ZIP with a private, DPAPI-protected login.

## 3.1.0

- Track Windows job folders, device heartbeats and last reported status on Pipeline Sync.

## [Unreleased]

### 3.0.0 — Full job configuration

- Admins can download, edit, compare, apply and roll back a trusted job configuration from the Script Sync dashboard. Normal script synchronization remains separate.
- Job YAML supports inline Groovy and SCM definitions, string, text, boolean and choice parameters, plugin-specific XML and exact XML value mappings. Requires the Jenkins SnakeYAML API plugin.
- Review credentials, permissions and triggers before migrating a job. Export blocks known secret fields but cannot detect every custom value or literal in a script.

### 2.7.0 — Backup and restore

- Added per-job backups before configuration updates, previewed rollback and batch CLI backup and restore. A batch preflights all jobs but commits them individually.

### 2.6.0 — YAML and Git review

- Added YAML export and import, structured parameter editing and configuration diffs. A preview hash binds the submitted configuration to the job and its current state.

### 2.5.0 — Plugin checks

- Report plugin versions declared in XML. Stop on missing, inactive or older dependencies.

### 2.4.0 — Full XML transport

- Added administrator-only configuration export and preview-first import for standalone Pipeline jobs. Existing script-only endpoints retain their contracts.

## [2.3.0] - 2027-01-01

- Review pending and stale changes at the top of Script Sync. Search by job or folder and return from a diff with filters intact.
- CLI Watch stops on divergent files without a baseline. Pull protects local edits, supports explicit `--force`, and keeps `--out` separate from sync state.
- Watch requests `pull?job=…&ifHash=…` to skip unchanged script bodies. Older clients still receive full responses. Finite runs retain errors and conflicts across cycles.
- VS Code prioritizes the active file, blocks Pull on unsaved documents, offers Diff Preview on conflicts, and shows validation locations.

## [2.2.0] - 2026-12-24

Workflow expansion (Phase C): cross-platform CLI and VS Code extension, Git/PR review metadata, scoped authorization, web three-way merge, drift/snapshot detection, and CI helpers.

### Added

- Zero-dependency Node.js (>= 18) CLI `cli/scriptsync.js` with `cli/bin/scriptsync` (sh) and `cli/bin/scriptsync.cmd` wrappers, `cli/scriptsync.config.example.json`, and mock-server tests (`cli/tests/scriptsync.test.js`).
  - Commands: `init`, `enroll`, `jobs`, `status`, `pull`, `push`, `diff`, `report`, `watch`, `git-review`, `validate`, `export`, `import`, `history`, `rollback`, `merge`, `drift`, `snapshot`.
  - Exit codes: `0` success, `1` request/usage error, `2` drift/conflict/diff found.
  - Config resolves credentials from environment variables or a separate `0600` token file; `enroll` never stores the raw token in the config. `push` sends optional optimistic `baseHash`.
  - `watch` serializes cycles with a directory lock (`<stateDir>/locks/<name>.lock`) and stale-lock expiry; atomic file writes and last-synced hashes in the state file.
  - `git-review` creates/switches a branch, commits the mapped file, optionally pushes, then reports the change with branch/commit/PR metadata.
- Thin VS Code extension in `vscode-extension/` contributing **Script Sync: Pull**, **Push**, **Diff**, **Diff Preview** (`vscode.diff`), **Report Change**, and **Status** commands; no npm dependencies.
- Git/PR review metadata on pending changes: `branch`, `commitSha`, `pullRequestUrl`. `POST /report` validates them (branch <= 200 chars without control chars, commit SHA 7–64 hex chars, PR URL http(s) <= 512 chars); dashboard list/detail show metadata and link the PR.
- Scoped authorization for devices and Jenkins users:
  - `ScopeMatcher` supports `*`/blank (all jobs), exact job/folder (folder covers descendants), `folder/*`, `folder/**`, glob `*`/`**`/`?`; max 64 patterns of 256 chars, `/` separators only.
  - `SyncDevice` and `EnrollmentCode` store `scopes` (blank = legacy all-jobs). Dashboard enrollment form accepts comma-separated scopes; device table shows and edits scopes (`POST /script-sync-api/device/scope` and `POST /script-sync-api/deviceScope`, plus dashboard form `saveDeviceScope`).
  - Device API filters `GET /jobs` by scope and returns `403 FORBIDDEN` for out-of-scope `status`/`pull`/`report`.
  - Non-admin Jenkins users are authorized per item by Jenkins ACLs: `Item.READ` for `jobs`/`status`/`pull`, `Item.CONFIGURE` for `report`/`push`/`validate` (with `jobFullName`). Admin-only endpoints remain `ADMINISTER`-only.
- Server-side three-way merge (`MergeService`, line-based diff3 using `java-diff-utils`):
  - `GET /script-sync-api/merge?id=...` previews `base` (`oldScript`), `local` (`proposedScript`), and current remote script with conflict blocks (`base`, `local`, `remote` line arrays) and auto-merged preview.
  - `POST /script-sync-api/merge` with `{id, resolutions}` accepts `local`, `remote`, `both`, or `base` per conflict, validates the result, applies it, marks the change `APPLIED`, and records a history version with source `merge` (or returns `UNCHANGED` when the merged result equals remote).
  - Change detail page shows a three-way merge section for actionable changes with per-conflict selectors and **Resolve and apply** with CSRF.
  - Stale push keeps the reported `oldScript` as the merge base while still updating status/baseHash as before.
- Snapshots and drift detection:
  - `DriftAlert` model and persisted alerts; periodic `AsyncPeriodicWork` runs when `driftCheckIntervalMinutes` has elapsed since the last persisted check (default 15, range 1–1440).
  - `SyncService.runDriftCheck` scans inline jobs, seeds a first-sight `snapshot` history version, flags unrecorded Jenkins-side edits with deduplicated unacknowledged alerts (capped at 500), and records `snapshot` versions when requested.
  - `GET /script-sync-api/drift` (status/alerts), `POST /script-sync-api/drift` actions `check`, `snapshot`, `ack`, `settings`; dashboard **Snapshots and drift** section with Check now, Snapshot now, Acknowledge, and interval form.
- CI helpers and concurrency:
  - `POST /script-sync-api/validate` validates a script (admin, or item-scoped user with `Item.CONFIGURE` on `jobFullName`) without touching jobs.
  - Direct push (`{jobFullName, script, baseHash?}`) returns `409 CONFLICT` with `currentHash`/`expectedBaseHash` when the supplied `baseHash` is stale, without modifying the job.
  - CLI `diff`/`drift`/`drift --check`/`merge` preview return exit 2 for diffs/conflicts/drift; `export`/`import` support CI restore.
- New Java tests: `ScopeMatcherTest`, `MergeServiceTest`, `PhaseCScopeAuthorizationTest`, `PhaseCWorkflowTest`; `GeneratedCode` page shows job scope.
- `cli/` and `vscode-extension/` added to the repository; `.gitignore` now ignores `.scriptsync.json` and `.scriptsync/` local state/token files.

### Changed

- Plugin version bumped to **2.2.0**; Maven builds `pipeline-script-sync-2.2.0.hpi` and `dist/` keeps 1.0.0, 2.0.0, and 2.1.0 alongside 2.2.0.
- `POST /report` JSON keeps existing fields and adds `branch`, `commitSha`, `pullRequestUrl`.
- Dashboard lists/detail show Git/PR metadata, device scope editing, merge resolution, and drift/snapshot controls; job scope is displayed in the generated-code view.
- `GET /script-sync-api/jobs` for device actors includes `scope`; `POST /validate` maps `VALIDATION_FAILED` to `422` and `FORBIDDEN` to `403`.
- Pending change model, device/code models, and plugin XML gain optional fields with defaults so 2.0.0/2.1.0 XML loads unchanged.

### Security

- Device tokens remain limited to `jobs`, `status`, `pull`, `report`, now additionally restricted by job/folder scope; empty/absent scope preserves legacy all-jobs behavior.
- Non-admin Jenkins users gain no global authority: item-scoped `Item.READ`/`Item.CONFIGURE` checks run under the user's ACL; global operations (`export`, `import`, `history`, `rollback`, `dismiss`, `revoke`, `merge`, `drift`, device scope, dashboard) remain `ADMINISTER`-only.
- CLI never requires a raw token in config: credentials come from environment variables or a separate token file written with `0600` permissions where supported; `enroll` removes token fields from config before writing.
- Report metadata is validated (no control chars; http(s) PR URL only) before storage.
- Merge resolution, drift acknowledgement, snapshot, and settings require admin and CSRF on dashboard forms; validation failures never enter history and never mutate jobs.
- Existing 2.0.0/2.1.0 attribution, fail-closed validation, audit, and CSRF rules are unchanged.

### Upgrade notes

- Backward compatible with 2.1.0 plugin XML, watchers, and admin scripts; new model fields are optional and default to legacy behavior (all-jobs device scope, no drift alerts, no Git metadata).
- `dist/` keeps `pipeline-script-sync-1.0.0.hpi`, `pipeline-script-sync-2.0.0.hpi`, and `pipeline-script-sync-2.1.0.hpi` alongside `dist/pipeline-script-sync-2.2.0.hpi`.
- Manual verification on real Jenkins/Windows/VS Code for Phase C remains pending; automated Java tests and Node mock-server tests pass, and `node --check` validates the extension/CLI syntax.

## [2.1.0] - 2026-12-22

Inline pipeline management: export/import, validation, version history and rollback (Phase B).

### Added

- Admin-only inline export API (`GET /script-sync-api/export`, paged cursor) and import API (`POST /script-sync-api/import`, `dryRun`, `createMissing`, `skipValidation`) with unsupported-job reporting.
- `watcher/export.ps1`, `watcher/import.ps1`, shared `watcher/script-sync-cli.ps1`, and `watcher/config.admin.sample.json`; admin CLI tokens are read from environment variables only.
- Script validation (`ScriptValidator`: Groovy/CPS compile plus Declarative Pipeline validation, fail-closed when the Declarative plugin is missing) before push, direct push, import, and rollback.
- Durable per-job script history (`ScriptVersion`: baseline plus applied versions, configurable retention limits), `GET /script-sync-api/history`, and `POST /script-sync-api/rollback`.
- Dashboard **Version history** section with retention settings form, per-job history page with unified and side-by-side diffs, and rollback form with confirmation and CSRF.
- Admin `skipValidation` override in API (`?skipValidation=true`), change detail checkbox, history page rollback checkbox, and `import.ps1 -SkipValidation`.
- PowerShell parse checks and an export/import simulation harness under `watcher/tests/`.

### Changed

- API maps `VALIDATION_FAILED` to `422` and `ERROR` to `500`; push/direct-push/import/rollback validate and record history; pending changes are reconciled on import/rollback.
- Watcher version bumped to **2.1.0**; Maven builds `pipeline-script-sync-2.1.0.hpi` and `dist/` keeps 1.0.0 and 2.0.0 alongside 2.1.0.
- Dashboard change detail shows validation failures and keeps the change actionable until fixed or overridden.

### Security

- New endpoints (`export`, `import`, `history`, `rollback`) require admin auth; device tokens receive `403 FORBIDDEN`.
- History baseline actor is fixed `system`; applied versions record the authenticated admin actor; validation failures never enter history.
- Import only updates existing inline pipeline jobs; new jobs are created only with `createMissing` under an existing modifiable folder and default to sandbox `true`; non-pipeline and non-inline jobs are never overwritten.
- Scripts are never logged in full.

### Upgrade notes

- Backward compatible with 2.0.0 watchers and existing plugin XML; history storage and default retention limits (50 versions/job, 16 MiB total, 90 days) load automatically.
- `pipeline-model-definition` is optional at runtime but required for Declarative validation; without it validation fails closed unless an admin uses the override.
- `dist/` keeps 1.0.0 and 2.0.0 alongside `dist/pipeline-script-sync-2.1.0.hpi`.

## [2.0.0] - 2026-12-17

Device onboarding and safer first-run sync (Phase A).

### Added

- One-time device enrollment codes generated from **Manage Jenkins → Script Sync** (15-minute lifetime, single use, 160-bit Crockford Base32, hash-only storage).
- Per-device tokens (`pss_` + 32 random bytes, 256-bit, hash-only storage) returned once by `POST /script-sync-api/enroll` with `Cache-Control: no-store`.
- `watcher/setup.ps1` interactive Windows wizard: validates inputs, prompts for the code with `Read-Host -AsSecureString`, enrolls, tests the token, backs up existing config/token files, stores the token with Windows DPAPI in `<config>.token`, and writes the new-style config.
- Device authentication via the `X-Script-Sync-Token` header and a device-only endpoint set (`GET /jobs`, `GET /status`, `GET /pull`, `POST /report`; `push`, `dismiss`, and `revoke` return `403 FORBIDDEN`).
- `POST /script-sync-api/revoke` and a **Revoke** action in the dashboard device table (immediate revocation; `<config>.token` files and enrollment/revocation timestamps are shown as `ACTIVE`/`REVOKED`).
- **Device enrollment** section in the Script Sync dashboard with a one-time code page showing the code, expiry, Jenkins root URL, and copy-ready setup command.
- Recursive `WatchFolder` watching (`IncludeSubdirectories = $true`, reparse points skipped with one warning per session), relative-path job mapping (`team/app/deploy.groovy` → `team/app/deploy`), and root-only legacy flat `JobMap` keys.
- Safe first-run behavior: no first-run push, no job creation, seed on matching hash, report a pending change on differing hash, explicit skip logs for missing/non-inline jobs, and `-InitialPull` limited to files present at watcher startup.
- Enrollment failure throttle (10 failures per 60 seconds, `429 TOO_MANY_ATTEMPTS` with `Retry-After`).
- New Java tests: `DeviceEnrollmentTest`, `DeviceAuthApiTest`, and `SyncDashboardSetupUiTest`, plus the existing integration suite.

### Changed

- Plugin and watcher version bumped to **2.0.0**; Maven builds `pipeline-script-sync-2.0.0.hpi` and `build.ps1` adds it to `dist/` while preserving `dist/pipeline-script-sync-1.0.0.hpi`.
- Watcher supports two config styles: device-token style (`JenkinsUrl`, `WatchFolder`, `TokenFile`, optional `JobMap`, `DebounceMs`, `RescanSec`) and legacy admin style (`UserId`, `ApiTokenEnv`). When both are present, device auth is used and a warning notes the legacy fields are ignored.
- Watcher state version is `2.0.0`; state keys remain absolute paths so 1.0.0 state for root-level files is reused. Logs use relative paths, and skip/error lines are de-duplicated per file and reason per session.
- `FileSystemWatcher.Error` is handled: a buffer overflow schedules a full recursive rescan.
- `README.md` and `docs/USAGE.md` were restructured around device enrollment, recursive mapping, safe first run, the API auth matrix, and a separate legacy setup section.
- `watcher/config.sample.json` now uses the device-token style with a nested `JobMap` example.

### Security

- Only SHA-256 hashes of device tokens and enrollment codes are persisted; raw secrets never appear in the plugin XML, watcher config, state file, logs, or audit lines.
- Enrollment codes expire after 15 minutes and are single-use; failed attempts are throttled; error messages do not reveal which check failed.
- Device tokens are limited to reading pipeline scripts and reporting pending changes; they cannot push, dismiss, revoke, generate codes, or open the dashboard.
- Token and code hash comparisons use `MessageDigest.isEqual` over decoded bytes, and device lookup iterates active devices rather than using a hash-map lookup.
- Device token files are encrypted with Windows DPAPI (current user, current machine) and are not portable; the watcher fails closed with a clear error if decryption fails.
- `ScriptSyncCrumbExclusion` exempts `/script-sync-api/*` from browser CSRF crumbs; the API authenticates every request itself and mutating endpoints accept JSON only, while dashboard forms keep CSRF crumbs.
- Device names reject control characters; device revocation is persisted before the response is sent and re-checked before a device-triggered report mutation.
- `.gitignore` ignores watcher state files and timestamped config/token backups.

### Upgrade notes

- Existing 1.0.0 watcher configs (`UserId` + `ApiTokenEnv`) keep working with admin Basic auth; no device token is required.
- Existing endpoint response shapes and status codes for admin requests are unchanged.
- The watcher no longer pushes on first run. A first run with a local file that differs from Jenkins now creates a pending change for review instead of overwriting the job. Use `-InitialPull` only when Jenkins is authoritative for the files present at startup.
- To adopt device tokens, generate a code in **Manage Jenkins → Script Sync** and run `setup.ps1`; existing dashboard URLs and admin API automation remain compatible.

## [1.0.0] - 2026-12-16

First public release of the Jenkins plugin and PowerShell watcher.

### Added

- Jenkins plugin that tracks local Pipeline script edits as reviewable pending
  changes with side-by-side and unified diffs.
- **Manage Jenkins → Script Sync** dashboard with status filters, result
  alerts, expired-entry pruning, and admin-only access.
- **Push to Jenkins** and **Dismiss** actions with CSRF protection and
  result reporting on the change detail page.
- REST API under `/script-sync-api/*` for the watcher (`jobs`, `status`,
  `pull`, `report`, `push`, `dismiss`).
- Job-level **Script Sync (n)** badge action using actionable-change counts.
- Admin-only pending-changes banner injected on every Jenkins page.
- PowerShell watcher with debounce, periodic rescan, persisted state file,
  automatic pull of Jenkins-side edits, conflict detection, and one-shot
  VS Code diff opening per conflicting revision pair.
- Watcher support for `Deleted` and `Renamed` file events, UTF-8 request
  bodies, BOM-preserving pulls, retry reads for locked files, and cleanup of
  temporary conflict diff files.
- Versioned Maven and distribution artifacts:
  `pipeline-script-sync-1.0.0.hpi`.
- `CHANGELOG.md`, `LICENSE` (MIT), and expanded English/Vietnamese usage docs.

### Changed

- Script conflict hashes now use **SHA-256** over UTF-8 bytes on both Jenkins
  and the watcher, so non-ASCII content and CRLF line endings hash identically.
  Existing tracked changes created before 1.0.0 with MD5 hashes may transition
  to `STALE` after upgrade; review and re-report them if needed.
- Unified diffs are generated with `java-diff-utils`
  `UnifiedDiffUtils.generateUnifiedDiff` for correct hunk headers and edge-case
  handling.
- Side-by-side diff data is structured as raw text segments; Jelly escapes
  content exactly once, preventing HTML injection and double-escaping.
- Report and direct push share validation for empty/blank scripts, 1 MB script
  limit, job-name length, local-path/note length, and a 2 MB request-body cap.
- State transitions are guarded: `APPLIED`/`DISMISSED` entries are terminal and
  reject further push/dismiss attempts with `NOT_ACTIONABLE`.
- Re-reporting an actionable change refreshes `reportedAt`, returns `created`
  and `rebased` flags, and preserves `UNCHANGED` handling.
- Terminal entries drop stored script snapshots; pruning, trimming, and saves
  are batched once per operation, and persistence errors are surfaced to the
  caller instead of silently ignored.
- Mutating service operations are serialized and the internal change map is no
  longer exposed as a mutable reference.
- Watcher no longer overwrites local edits after reporting: pending proposals
  and dismissals are tracked separately from the known Jenkins base hash.
- Cron/watcher state is persisted next to the config file as
  `<config>.state.json`, and `-InitialPull` can seed local files from Jenkins
  instead of pushing local files on first start.
- Documentation covers all config fields, `/jenkins` context paths, API method
  and permission requirements, HTTPS warnings, dependency resolution, and
  sandbox behavior.

### Fixed

- Watcher overwriting local edits with the old Jenkins script after report or
  dismiss.
- Broken change-detail UI routing, missing side-by-side getter, missing
  Push/Dismiss handlers, missing CSRF crumbs, and action buttons shown for
  terminal changes.
- Missing `@Extension` on the per-job action factory.
- Double-escaped and potentially unsafe side-by-side diff HTML.
- Watcher conflict window spam and leaked temporary diff files.
- Watcher silent skips for non-inline jobs; now logged explicitly.
- Watcher restart risking unconditional overwrite of Jenkins scripts.
- Incorrect pending counts that included `APPLIED`/`DISMISSED` entries.
- Broken job/dashboard links under Jenkins context paths and unencoded job
  folder segments.
- Malformed JSON and oversized API requests returning HTTP 500 instead of
  400/413.
- API state mutation through GET requests; mutating endpoints now require POST
  and a JSON request body.
- `NOT_FOUND` API status now returns HTTP 404 and conflicts return 409.
- Missing project `LICENSE` file and stale unversioned distribution artifact.

### Security

- All API endpoints and review UI pages require Jenkins `ADMINISTER`
  permission.
- Browser POST actions include Jenkins CSRF crumb protection.
- Script content is escaped exactly once in the diff UI; regression tests
  cover raw `<script>` input.
- Watcher warns when a non-local Jenkins URL uses plain HTTP because the API
  token is sent with HTTP Basic auth.
- Pushing a script preserves the target job's existing sandbox setting. Review
  proposed changes carefully before pushing to a non-sandboxed Pipeline job.

[Unreleased]: https://github.com/dthieu125/JenkinsPipelineSync/compare/v2.0.0...HEAD
[2.0.0]: https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v2.0.0
[1.0.0]: https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v1.0.0
