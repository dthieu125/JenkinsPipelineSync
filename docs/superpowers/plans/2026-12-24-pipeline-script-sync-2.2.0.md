# Pipeline Script Sync 2.2.0 — Phase C implementation plan

Spec: `docs/superpowers/specs/2026-12-24-pipeline-script-sync-2.2.0-design.md`

## Tasks

Status: all implementation tasks done in 2.2.0; manual checks on real Jenkins/browser/Windows/VS Code/CLI hosts remain pending (see `feature.md` and `docs/USAGE.md` section 7.8).

1. **Scoped model + matcher**: `ScopeMatcher`, `SyncDevice.scopes`,
   `EnrollmentCode.scopes`, `SyncActor` admin/scope fields, `SyncPermissions`.
   Tests: matcher patterns, legacy device all-scope.
2. **Scope enrollment/API/UI**: `SyncAuthService` scoped code/device edit, API
   filtering and 403s, dashboard scope form/column, `saveDeviceScope`.
   Tests: device scoped jobs/status/pull/report; non-admin `Item.CONFIGURE` user.
3. **Git/PR metadata**: `PendingChange` fields, report validation/storage, copy,
   JSON, dashboard display. Tests: metadata stored/validated.
4. **Three-way merge**: `MergeService`, merge preview/resolve service, API, web
   conflict UI, stale-push base preservation. Tests: clean merge, conflicts,
   resolution choices, validation and UI.
5. **Drift + snapshots**: `DriftAlert`, store persistence/snapshot copy,
   `SyncService.runDriftCheck`, periodic work, API, dashboard, settings.
   Tests: first-sight baseline, drift alert dedupe, ack, snapshot history.
6. **CI + concurrency**: `validate` API, direct push `baseHash` conflict,
   status code mapping. Tests: conflict 409 and matching base success.
7. **Node CLI + wrappers**: config/token/api/diff/lock/commands; tests with mock
   server + helper tests; PowerShell untouched.
8. **VS Code extension**: `package.json`, `extension.js`, README; `node --check`.
9. **Docs**: CHANGELOG 2.2.0, README diagram + Phase C usage, USAGE section,
   feature.md status, pending manual verification notes.
10. **Release**: bump pom to 2.2.0, full test run, build
    `dist/pipeline-script-sync-2.2.0.hpi` preserving older artifacts.
