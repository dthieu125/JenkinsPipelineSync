# Changelog

All notable changes to **Pipeline Script Sync** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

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
