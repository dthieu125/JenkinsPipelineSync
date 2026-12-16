# Changelog

All notable changes to **Pipeline Script Sync** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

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

[Unreleased]: https://github.com/dthieu125/JenkinsPipelineSync/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v1.0.0
