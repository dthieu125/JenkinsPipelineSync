# Pipeline Script Sync 2.1.0 — Phase B Design (Export/Import, Validation, History and Rollback)

**Status:** Draft design for review.
**Date:** 2026-12-22
**Release:** Pipeline Script Sync 2.1.0, Phase B
**Scope contract:** This document is the complete scope for Phase B. Phase C features and the remaining Phase A manual verification are out of scope and listed under [Non-Goals](#non-goals).

---

## Goal

Release 2.1.0 turns Script Sync from a pending-change review tool into a complete inline-pipeline script management tool:

1. **Bootstrap export/import** all inline `WorkflowJob` scripts between Jenkins and a local folder (or a Git working tree) without hand-maintaining a `JobMap`.
2. **Validate scripts** before every apply/push/import/rollback, using Jenkins's Pipeline Declarative validation path when available and Groovy/CPS compilation for all scripts, with a hard block and an explicit admin-only override.
3. **Keep applied version history** per job with configurable retention limits and one-click rollback from the dashboard, including diff between versions.
4. **Keep the 2.0.0 security model** intact: device tokens stay read/report-only; all export/import/history/rollback operations are admin-only; anti-cross-actor attribution is preserved.

---

## Non-Goals

The following are explicitly out of scope for Phase B:

- Phase C: cross-platform CLI, VS Code extension, Git/PR review workflow, scoped permissions per job/folder, web 3-way merge, scheduled snapshots, CI drift detection.
- Phase A Task 29 manual matrix on a real Windows/Jenkins dev machine (still pending from 2.0.0).
- Creating Jenkins folders. Import never creates a folder; a missing parent folder is reported as unsupported.
- Importing or exporting jobs whose definition is not `CpsFlowDefinition` (Pipeline script from SCM or other definition types). Those are reported as unsupported.
- Exporting Jenkins job configuration, credentials, build history, or non-inline files.
- Deleting local `.groovy` files during export, or deleting Jenkins jobs during import/rollback.
- Changing the watcher's normal report/pull workflow or making the watcher push directly. Watcher `push` automation remains an explicit admin API call.
- Applying validation to `POST /report`. Reports only propose changes; validation blocks applying them.
- Script sandbox approval management. Existing job sandbox flags are preserved; new jobs default to sandbox `true`.
- History of pending reports that were never applied. Only applied versions and the first baseline are stored.
- A separate audit-log UI. Audit records continue to go to the Jenkins log.

---

## Context

### Existing code and behavior

- `PluginImpl` persists pending changes, devices, and the enrollment code through XStream. Old XML files load with null-safe defaults. `*NoSave` helpers mutate memory; callers save once per business operation.
- `SyncService` owns report/push/dismiss logic. `reportAs` keeps attribution idempotent per actor: a foreign actor reporting the same script gets the existing entry untouched. Mutations are serialized by `MUTATION_LOCK`; device reports re-check revocation under `DEVICE_LOCK`.
- `SyncService.applyScript` sets `new CpsFlowDefinition(script, isSandbox(job))` and saves the job. Inline jobs are `WorkflowJob` instances whose definition is `CpsFlowDefinition`. `CpsScmFlowDefinition` and other types return `UNSUPPORTED`.
- `ScriptSyncApi` is an `UnprotectedRootAction` at `/script-sync-api`. Authentication is admin first, device second. Device actors are allowed only on `jobs`, `status`, `pull`, and `report`. Existing mutating endpoints take `@POST` JSON bodies with a 2 MB cap; errors are JSON `{status, message}`. Error mapping does not yet know about validation failures.
- `SyncDashboard` is the admin-only `ManagementLink` at `/manage/script-sync/` with change detail, push/dismiss, device enrollment, and one-time code pages. Jelly views are `escape-by-default='true'`; browser forms include CSRF crumbs.
- `watcher/watcher.ps1` and `watcher/setup.ps1` are PowerShell 5.1 scripts. The watcher already implements config validation, DPAPI device tokens or legacy Basic auth, recursive reparse-point-safe enumeration, atomic state writes, and path-to-job mapping.
- `pipeline-script-sync/pom.xml` is at `<changelist>2.0.0</changelist>` with `workflow-job` and `workflow-cps` dependencies. `dist/` contains 1.0.0 and 2.0.0 HPIs that must be preserved.
- `workflow-cps` exposes `CpsFlowDefinition.DescriptorImpl.doCheckScriptCompile(Item, String)`, which compiles through `CpsGroovyShellFactory.forTrusted()` and reports `CpsFlowDefinitionValidator.CheckStatus` entries with message/status/line/column.
- Pipeline Declarative is provided by the optional `pipeline-model-definition` plugin. Its `/pipeline-model-converter/validate` endpoint runs `org.jenkinsci.plugins.pipeline.modeldefinition.parser.Converter.scriptToPipelineDef(String)`. The plugin is not currently a dependency of this plugin.

### Constraints

- Existing 2.0.0 admin and device behavior for `jobs`, `status`, `pull`, `report`, `dismiss`, `enroll`, and `revoke` must keep working. Valid `push` requests keep their response shape; invalid scripts now fail with `VALIDATION_FAILED`.
- Device tokens must never gain export/import/history/rollback access. Every new endpoint rejects device actors with `403 FORBIDDEN`.
- The raw admin API token is never accepted as a command-line parameter and is never printed or written by the new scripts. The token comes from the environment variable named by `ApiTokenEnv`.
- Export/import scripts must never send a device token. Admin Basic auth is required.
- Import never creates a folder, never overwrites a non-inline job, and never loses an existing job's sandbox flag.
- Validation must be fail-closed. A missing optional validator for a Declarative script is a validation failure unless the admin uses the explicit override.
- History must not grow without bound; all history mutation and pruning happens under the existing mutation serialization and in the same XStream save as the operation that produced it.
- History never attributes the baseline or an imported/applied version to an unauthenticated client field. The actor always comes from the authenticated admin or the fixed `system` baseline marker.

---

## Proposed Architecture

### Component overview

```
Jenkins
  ScriptSyncApi (/script-sync-api)
    -> SyncAuthService       (existing admin-first/device-second resolution)
    -> SyncService           (validation, push, import, export, history, rollback)
    -> ScriptValidator       (Groovy/CPS compile + optional Declarative validation)
    -> PluginImpl            (PendingChange + history + history limits + settings)
  SyncDashboard (/manage/script-sync)
    -> history list/page, version diff, rollback forms, history retention form
    -> existing changes, detail, devices, code pages
  Jelly views
    -> SyncDashboard/index.jelly
    -> SyncDashboard/ChangeDetail/index.jelly
    -> SyncDashboard/History/index.jelly
    -> SyncDashboard/GeneratedCode/index.jelly

Windows admin scripts
  watcher/script-sync-cli.ps1  (shared admin config/auth/HTTP helpers)
  watcher/export.ps1           -> GET /script-sync-api/export (paged) -> local folder + manifest
  watcher/import.ps1           -> recursive local folder -> POST /script-sync-api/import (per job)
  watcher/watcher.ps1          -> unchanged behavior; version string 2.1.0
```

### Authentication and authorization matrix

Authentication resolution is unchanged. All new endpoints are admin-only. `ScriptSyncApi` calls `resolveActor` and then the existing `requireAdmin` check before parsing the request; service methods also call `SyncService.checkAdminPermission()` as defense in depth for dashboard/internal callers.

| Endpoint | Method | Admin | Device | Notes |
|---|---|---|---|---|
| `/script-sync-api/export` | GET | allowed | `403 FORBIDDEN` | Paged inline job export; no state mutation |
| `/script-sync-api/import` | POST | allowed | `403 FORBIDDEN` | Single job; `skipValidation=true` admin override |
| `/script-sync-api/history` | GET | allowed | `403 FORBIDDEN` | Version metadata for one job |
| `/script-sync-api/rollback` | POST | allowed | `403 FORBIDDEN` | Creates a new applied version; `skipValidation=true` override |
| existing `jobs`, `status`, `pull`, `report` | GET/POST | allowed | allowed | unchanged |
| existing `push`, `dismiss`, `revoke` | POST | allowed | `403 FORBIDDEN` | `push` now validates by default |
| existing `enroll` | POST | unauthenticated by code | n/a | unchanged |

Dashboard pages and forms remain protected by `hudson.model.Hudson.ADMINISTER` through `l:layout permission`; forms keep CSRF crumbs. The REST API stays crumb-exempt under `/script-sync-api/`.

---

## Script Validation

### Validation result model

`ScriptValidator.validate(ScriptValidationRequest)` returns a value with:

- `valid` boolean;
- `skipped` boolean;
- `errors`: ordered list of `{message, line, column, source}` where line/column are `0` when unknown and `source` is `groovy-cps` or `declarative`;
- `declarative` boolean indicating whether Declarative validation ran.

Validation never executes the script. It only compiles/parses and runs model validation.

### Validation stages

1. **Input checks** already covered by `SyncService.validateJobAndScript`: required job/script, nonblank script, job name length, script length <= 1 MiB. These remain `ERROR`/`TOO_LARGE` and run before validation.
2. **Groovy/CPS compile** (always, for every candidate script that would be written):
   - Use a trusted `CpsGroovyShellFactory` shell configured with the CPS Groovy shell exactly like `CpsFlowDefinition.DescriptorImpl.doCheckScriptCompile` does, and compile the script with `parseClass`.
   - Catch `CompilationFailedException` and convert it with `CpsFlowDefinitionValidator.toCheckStatus(...)`; return every error message with line/column where available.
   - This catches syntax errors and invalid Groovy in both Scripted and Declarative scripts. It does not run the script and does not require an existing `Item`.
3. **Declarative model validation** (when the script is Declarative):
   - Detect a Declarative script by the presence of a top-level `pipeline` method call in the parsed Groovy AST (ignoring comments and strings). Scripts without a top-level `pipeline` call are Scripted Groovy and are validated by stage 2 only.
   - If `pipeline-model-definition` is installed, call its `Converter.scriptToPipelineDef(String)` through a small reflection-isolated helper. This is the same validation code path used by `/pipeline-model-converter/validate`; no loopback HTTP request, additional admin credentials, or CSRF handling is required.
   - A returned non-null model means Declarative validation passed. Exceptions (including `MultipleCompilationErrorsException`) are converted into validation errors; syntax errors from its error collector retain line/column where available. Model validation messages are included in order.
   - If the script is Declarative but `pipeline-model-definition` is not installed, validation fails closed with an error such as `Declarative Pipeline validation unavailable: install the Pipeline: Declarative plugin (pipeline-model-definition) or use the admin validation override.` This is reported as `VALIDATION_FAILED`.
   - The reflection helper must not load model-definition classes when the plugin is absent, so the plugin still starts and works on Jenkins installations without Pipeline: Declarative.

### Admin override

- REST: `?skipValidation=true` on `POST /push`, `POST /import`, and `POST /rollback`. Only the exact query value `true` (case-insensitive, trimmed) enables it. Device actors are already rejected with `403` before this check.
- Dashboard: a checkbox `skipValidation` on the Push and Rollback forms. It is an explicit admin override and is not shown to non-admin users (they cannot open the page).
- Scripts: `-SkipValidation` on `import.ps1`; export has no validation override.
- When skipped: validation is not invoked; the operation proceeds; the audit log includes `validationSkipped=true`; history records `validationSkipped=true`; successful responses include `"validationSkipped": true`. Input checks (blank/max length) still apply.
- When validation fails: no job change, no pending status change, no history entry, no new job, and no baseline capture from that attempt. Response is `VALIDATION_FAILED` with clear error details.

### Where validation runs

Validation runs before every operation that would write a script, after the target job/action is resolved and inside `MUTATION_LOCK` so the script cannot change between validation and apply:

- `push(changeId)` — validate the pending change's proposed script; on failure the change stays actionable and job is unchanged.
- `pushScript(jobFullName, script)` — validate the direct-push script. If the current script already has the same hash, return `UNCHANGED` without validation (no write happens).
- `import` — validate each candidate that would be updated or created. Unchanged, missing-without-create, and unsupported targets do not run validation.
- `rollback` — validate the target version's script. If the job already equals that version's hash, return `UNCHANGED` without validation and without adding a new history entry.
- Dry-run import validates candidates that would be updated/created (unless `-SkipValidation`), so operators see errors before applying.

---

## Export API and Export Script

### REST: `GET /script-sync-api/export`

Admin-only, read-only. Returns inline jobs in deterministic `jobFullName` ordinal order, paginated to keep individual responses manageable.

Query parameters:

- `limit`: optional integer, default `25`, minimum `1`, maximum `100`.
- `cursor`: optional opaque cursor returned by the previous page; omitted for the first page.

Response `200`:

```json
{
  "jobs": [
    {
      "jobFullName": "team/app/deploy",
      "sandbox": true,
      "scriptHash": "…sha256…",
      "script": "pipeline { ... }"
    }
  ],
  "nextCursor": "…opaque or null…",
  "totalInline": 12,
  "unsupported": [
    { "jobFullName": "team/app/scm-job", "definitionType": "scm" }
  ]
}
```

- `jobs` contains only `CpsFlowDefinition` jobs. Each entry also includes the Jenkins job URL.
- `unsupported` lists every non-inline `WorkflowJob` (`definitionType` is `scm` or another type), so bootstrap reports what was skipped. It is computed from all pipeline jobs, not only the current page. Non-`WorkflowJob` items are not part of this API.
- `nextCursor` is null on the last page; its content is server-generated (e.g. base64url of the last job name) and clients must not parse it. Invalid cursors return `400 BAD_REQUEST`.
- The endpoint does not mutate pending changes, history, or jobs. Export never captures baselines.

### Export script: `watcher/export.ps1`

PowerShell 5.1, `watcherVersion = '2.1.0'`. It uses the shared helper file `watcher/script-sync-cli.ps1` for admin connection resolution and HTTP calls.

Parameters:

| Parameter | Required | Behavior |
|---|---|---|
| `-JenkinsUrl` | No | Falls back to `JenkinsUrl` from `-Config` when provided. Absolute http/https URL including context path; trailing slash removed. |
| `-UserId` | No | Admin Jenkins user id. Falls back to `UserId` in `-Config`. |
| `-ApiTokenEnv` | No | Name of environment variable holding the admin API token; defaults to config `ApiTokenEnv`, else `JENKINS_API_TOKEN`. |
| `-Config` | No | Optional config file (`config.json` style) for `JenkinsUrl`, `UserId`, and `ApiTokenEnv`. Device-token fields (`TokenFile`) are ignored/rejected for export; export never uses a device token. |
| `-ExportFolder` | Yes | Destination folder. Created if missing. Resolved to an absolute path. |
| `-Force` | No | Overwrite an existing local `.groovy` file whose content differs. Without it, differing files are reported as conflicts and left untouched. |

Auth and URL rules match the watcher: Basic auth built from `UserId` and the environment variable; missing token env exits with a clear error; URLs with userinfo/query/fragment are rejected; non-local plain HTTP prints a warning; the token is never printed or written. If neither CLI nor config supplies `UserId`, exit with a message that export/import require an admin account, not a device token.

Behavior:

1. Create `-ExportFolder` if needed. Enumerate pages with `GET /script-sync-api/export` using Basic auth until `nextCursor` is null. A failed request aborts without writing a manifest.
2. Map each job full name to a relative `.groovy` path by default: `folder/sub/job` → `folder/sub/job.groovy`. Path segments are made Windows-safe and collision-free with a documented encoder (percent-encoding of path-unsafe characters, reserved-device-name guard, and a short hash suffix for overlong/non-encodable segments). Generated paths always stay under `ExportFolder`; export refuses any resolved path outside it.
3. For each job:
   - Missing target file: write script as UTF-8 without BOM atomically (temp file in destination folder then replace/move).
   - Existing file with identical bytes: leave unchanged.
   - Existing file with different bytes: without `-Force`, report `[conflict]` and skip; with `-Force`, back up the existing file to a sibling `<name>.bak-yyyyMMdd-HHmmss` (not matched as `.groovy`) and write atomically.
4. After all pages succeed, write `script-sync-export.json` at the export root atomically. It contains export version, timestamp, Jenkins URL, and entries `{file, jobFullName, sandbox, scriptHash}` for every exported job plus the unsupported list. The manifest records the source sandbox flag for operator visibility; import does not use it to weaken new-job sandbox default. Empty or stale local files not present in the export are never deleted.
5. Print a summary: exported/updated/unchanged/conflict counts, unsupported job names/reasons, manifest path, and conflict advice (`use -Force` or resolve manually). Exit 0 when all inline jobs are exported/unchanged; exit 1 on HTTP/auth/IO errors or unresolved conflicts.

---

## Import API and Import Script

### REST: `POST /script-sync-api/import`

Admin-only, JSON-only, `@POST`, existing 2 MB request body cap and JSON content-type checks. One job per request; scripts loop over files so a huge folder never hits the body cap.

Request body:

```json
{
  "jobFullName": "team/app/deploy",
  "script": "pipeline { ... }",
  "createMissing": false,
  "dryRun": false
}
```

`createMissing` and `dryRun` are optional booleans, default `false`. `jobFullName` and `script` are required and validated with the same limits as push. Query `?skipValidation=true` is the admin override.

### Target resolution and response table

The service resolves the request under `MUTATION_LOCK`:

- Existing `WorkflowJob` with `CpsFlowDefinition` → inline existing job.
- Existing item that is not a `WorkflowJob` → `UNSUPPORTED`, reason `not-pipeline`.
- Existing `WorkflowJob` whose definition is not inline (e.g. `CpsScmFlowDefinition`) → `UNSUPPORTED`, reason `non-inline`.
- Missing job and `createMissing=false` → skipped.
- Missing job and `createMissing=true` → look up the parent folder path (everything before the final `/`; root means Jenkins itself). The parent must exist and be a `ModifiableTopLevelItemGroup`; otherwise `UNSUPPORTED` with reason `parent-folder-not-found` or `parent-folder-not-modifiable`. Folders are never created. If the target leaf name already exists as a non-pipeline item, `UNSUPPORTED` reason `job-exists-not-pipeline`.

| Situation | `dryRun=true` | `dryRun=false` |
|---|---|---|
| Existing inline, same script hash | `200 DRY_RUN`, `action:"unchanged"` | `200 UNCHANGED` |
| Existing inline, different hash, validation passes | `200 DRY_RUN`, `action:"update"`, hashes/sandbox/validation info | `200 APPLIED`, `action:"updated"`, history version id |
| Existing inline, different hash, validation fails | `422 VALIDATION_FAILED` | `422 VALIDATION_FAILED`, no job/pending/history change |
| Missing, `createMissing=false` | `200 DRY_RUN`, `action:"skip"`, `reason:"job-not-found"` | `200 SKIPPED`, `reason:"job-not-found"` |
| Missing, `createMissing=true`, parent missing/not modifiable | `409 UNSUPPORTED`, reason | `409 UNSUPPORTED`, reason; no folder/job created |
| Existing non-pipeline or non-inline | `409 UNSUPPORTED`, reason | `409 UNSUPPORTED`, reason; unchanged |
| Missing, `createMissing=true`, parent valid, validation passes | `200 DRY_RUN`, `action:"create"`, `sandbox:true` | `200 APPLIED`, `action:"created"`, `sandbox:true`, history version id |
| Missing, `createMissing=true`, parent valid, validation fails | `422 VALIDATION_FAILED` | `422 VALIDATION_FAILED`, no job/history |
| Persistence failure after apply | n/a (dry-run never writes) | `500 ERROR`, memory/history rollback and best-effort job rollback/delete |

- Existing jobs always keep their current sandbox flag (`SyncService.isSandbox(job)`).
- New jobs are created as `WorkflowJob` under the existing parent with `CpsFlowDefinition(script, true)`, i.e. sandbox `true`, then saved. No job parameters, triggers, or other configuration are copied from any local metadata.
- On successful update or create, history records the applied version (source `import`) and pending changes are reconciled like a direct push: actionable entries whose `proposedHash` matches the applied hash become `APPLIED`; other actionable entries for that job become `STALE`.
- `dryRun=true` performs resolution and validation but never writes a job, pending change, history entry, baseline, or plugin XML.
- Response success body includes `status`, `action`, `jobFullName`, `oldHash` (when applicable), `newHash`, `sandbox`, `validationSkipped`, and `historyVersionId`.

### Import script: `watcher/import.ps1`

PowerShell 5.1, version `2.1.0`, uses the same admin connection helper as `export.ps1`.

Parameters:

| Parameter | Required | Behavior |
|---|---|---|
| `-SourceFolder` | Yes | Existing local folder to import recursively. Dashes/relative paths resolved to absolute. Reparse points (symlinks/junctions) are skipped with one warning per session. |
| `-JenkinsUrl`, `-UserId`, `-ApiTokenEnv`, `-Config` | No | Same admin connection and validation rules as `export.ps1`; device token config is rejected. |
| `-CreateMissing` | No | Sends `createMissing:true` to allow creating missing pipeline jobs when the parent folder exists. Without it missing jobs are skipped. |
| `-DryRun` | No | Sends `dryRun:true`; no Jenkins writes. |
| `-SkipValidation` | No | Adds `skipValidation=true` to every import request and prints a warning. Admin auth is still required. |

Behavior:

1. Recursively enumerate `.groovy` files without following reparse points, in deterministic relative-path ordinal order. Read each file as UTF-8 preserving exact text (no BOM stripping of content beyond decoding). If `script-sync-export.json` exists at the source root, read its `file → jobFullName` mapping for entries whose normalized file path is a real enumerated file inside the source folder; otherwise derive `folder/job` from the relative path without `.groovy`. Validate all relative paths stay inside the source root.
2. For each file, call `POST /script-sync-api/import` with UTF-8 JSON body `{jobFullName, script, createMissing, dryRun}` and optional `skipValidation=true`. Continue after per-file failures.
3. Print one clear line per file:
   - `[dry-run] update <job>`, `[dry-run] create <job>`, `[dry-run] unchanged <job>`, `[dry-run] skip <job> (job-not-found)`;
   - `[applied] updated <job>`, `[applied] created <job>`, `[unchanged] <job>`, `[skip] <job> (...)`, `[unsupported] <job> (<reason>)`, `[validation-failed] <job>: <errors>`, `[error] <job>: <message>`.
4. Print a final summary with counts and exit code:
   - Dry-run: exit 0 when every file was planned (`update`/`create`/`unchanged`/`skip`) and no validation/HTTP/IO error occurred; exit 1 on any validation failure, unsupported target, HTTP/network/auth error, or local read error.
   - Real import: exit 0 when every file is `applied` or `unchanged` (and no error); exit 1 if any file is validation-failed, unsupported, skipped-missing, HTTP/network/auth error, or local read error. Partial success is still reported file by file.

Errors from HTTP 422 are parsed as JSON (`errors[]`) and shown with line/column and message. The admin token is never printed.

---

## History and Rollback

### Data model

Add `ScriptVersion` (XStream-friendly, no-arg constructor, getters/setters):

| Field | Meaning |
|---|---|
| `id` | Random UUID, stable identifier for API/URLs/rollback |
| `jobFullName` | Full job name |
| `revision` | Per-job monotonically increasing revision number (baseline starts at 1) |
| `script` | Full script snapshot (for diff/rollback) |
| `scriptHash` | SHA-256 lowercase hex of `script` |
| `timestamp` | Epoch millis when this version was recorded/applied |
| `actor` | Jenkins admin user id for applied versions; fixed `system` for baseline |
| `source` | `baseline`, `push`, `direct-push`, `import`, or `rollback` |
| `validationSkipped` | Whether the admin override was used for this applied version |
| `rollbackOfVersionId` | Target version id for `rollback` entries, otherwise empty/null |

`PendingChange` remains unchanged. Pending `oldScript`/`proposedScript` are still dropped on terminal states; history is the durable snapshot store.

`PluginImpl` gains:

- `Map<String, List<ScriptVersion>> history` (initialized empty when absent; per-job lists kept oldest-to-newest or sorted by revision internally).
- Configurable limits persisted in the same XML:
  - `historyMaxVersionsPerJob` default `50`, allowed `1..500`;
  - `historyMaxTotalChars` default `16 * 1024 * 1024` (16 MiB), allowed `1 MiB..64 MiB`;
  - `historyRetentionDays` default `90`, allowed `1..3650`.

Old XML without these fields loads with defaults. Settings are changed from an admin-only dashboard form (and validated/saved under the mutation lock); invalid values are rejected with a clear message. Lowering a limit prunes immediately in the same save.

### When history is recorded

- **Baseline (`source=baseline`, `actor=system`)**: captured once per job the first time the job is encountered by a successful `report` (after the job is found inline) or before the first applied version (`push`, `direct-push`, `import`, `rollback`). It stores the current Jenkins script at discovery time. If the baseline already exists for the job, it is never duplicated or overwritten. Baseline capture is never attributed to the reporting actor/device.
- **Applied versions**:
  - `push` (pending change applied) → `source=push`, actor = authenticated admin id.
  - `pushScript` (direct push) → `source=direct-push`, actor = authenticated admin id.
  - `import` update/create → `source=import`, actor = authenticated admin id.
  - `rollback` → `source=rollback`, actor = authenticated admin id, `rollbackOfVersionId` = target version id.
- **Not recorded**: pending reports themselves (only baseline from first encounter), dismissed changes, dry-run requests, unchanged/no-op direct pushes, no-op imports, no-op rollbacks, unsupported/failed/validation-failed attempts.
- **Success condition**: a version is recorded only after the job write succeeded and is saved in the same `PluginImpl.save()` as pending reconciliation and status changes. If that save fails, in-memory history/pending changes are restored and the job write is rolled back where possible; the operation returns `500 ERROR` and no history version remains.

### Pruning and size limits

History pruning runs after every history add and after a settings change that lowers a limit:

1. Remove versions older than `historyRetentionDays` except always keep the newest version per job while that job has history (so recent history remains visible after an age window).
2. For each job, remove the oldest versions beyond `historyMaxVersionsPerJob`.
3. While total stored script characters across all history exceeds `historyMaxTotalChars`, remove the globally oldest version (by timestamp, then job name/revision) that is not the version just being added, until within limit. Since a single script is at most 1 MiB and the minimum limit is 1 MiB, the new version always fits once older entries are removed.
4. Removing a version removes it from API/dashboard/rollback; rollback to a pruned id returns `404 NOT_FOUND`.

Existing pending-change limits (`MAX_TRACKED_CHANGES`, `MAX_TOTAL_SCRIPT_CHARS`, terminal retention) remain unchanged and separate from history limits.

### Rollback flow

1. Admin clicks Rollback on a history version (with confirmation dialog) or calls `POST /script-sync-api/rollback`.
2. Under `MUTATION_LOCK`: find the version by id (404 if missing/pruned); if `jobFullName` was supplied and differs from the version's job, return 404; find the job (404 `JOB_NOT_FOUND` if missing); require inline definition (409 `UNSUPPORTED` otherwise).
3. If current script hash equals target version's hash, return `200 UNCHANGED` with no new history entry.
4. Validate the target script against the current job's sandbox flag unless admin `skipValidation=true`; failure returns `422 VALIDATION_FAILED` with no changes.
5. Ensure baseline exists if history was empty (normally already present), apply target script preserving the job's current sandbox flag, reconcile pending changes (matching proposed hash → `APPLIED`, other actionable → `STALE`), append a new `rollback` version with a new revision/id and `rollbackOfVersionId`, prune history, save the store once. If the store save fails, restore in-memory state and roll back the job to the previous script best-effort; return `500 ERROR`.
6. Audit log names admin, job, old/new hash, target version id, and whether validation was skipped. Old versions are never deleted by rollback itself; only pruning removes them.

### History REST endpoints

- `GET /script-sync-api/history?job=<fullName>` (admin only): returns `200` with `{jobFullName, jobExists, definitionType, versions:[...]}` newest first. Version metadata includes `id`, `revision`, `scriptHash`, `actor`, `timestamp`, `source`, `validationSkipped`, `rollbackOfVersionId`, `scriptChars`. If no history and the job does not exist, return `404 NOT_FOUND`; if history exists for a deleted job, `jobExists=false` and versions are still listed.
- `POST /script-sync-api/rollback` (admin only): body `{versionId, jobFullName?}`; query `?skipValidation=true`; returns `200 APPLIED` (with `historyVersionId`, `newHash`, `rolledBackTo`, `validationSkipped`) or `200 UNCHANGED`; errors `NOT_FOUND`/`JOB_NOT_FOUND` 404, `UNSUPPORTED` 409, `VALIDATION_FAILED` 422, `ERROR` 500. Body is JSON-only, capped at 2 MB, `@POST`.

---

## Jenkins Dashboard UI

All pages remain admin-only through `l:layout permission="hudson.model.Hudson.ADMINISTER"`, use existing `jenkins-*` and `script-sync-*` classes, and stay escape-by-default.

### Main dashboard (`SyncDashboard/index.jelly`)

- Keep existing enrollment, device table, filters, changes table, and actions unchanged.
- Add a **Version history** section near the changes area:
  - Admin-only retention settings form (`saveHistorySettings`) with inputs for `historyMaxVersionsPerJob`, `historyMaxTotalChars`, and `historyRetentionDays`, a short note of allowed ranges/defaults, CSRF crumb, and a Save button. Result/errors use the existing alert pattern.
  - Table of jobs with history (job name link to Jenkins job, number of retained versions, latest revision/source/actor/timestamp) and a **View history** link to `/manage/script-sync/history/?job=<url-encoded full name>`. Empty-state message when no history exists.
- Add `VALIDATION_FAILED` to the alert-class mapping (error style) and show validation error messages in redirect result banners.

### Job history page (`SyncDashboard/History/index.jelly`)

- URL: `/manage/script-sync/history/?job=<fullName>` (dashboard action/holder resolving `job` parameter). Missing/blank job parameter shows an error/empty state; deleted jobs show `jobExists=false` with a note that rollback requires the job to exist.
- Header: job name/current Jenkins link, current script hash, retention limits, Back to Script Sync.
- Compare controls: two `<select>` dropdowns (`from` and `to`) populated with retained versions (label `r<revision> <source> <actor> <timestamp>`) plus an option **Current Jenkins script** for comparison when the job is inline; default `from` = latest retained version, `to` = current script. Submitting renders a unified diff and side-by-side diff using `DiffService` and existing diff CSS. Changing selection uses a GET form so comparisons are bookmarkable; job/version ids are validated and escaped.
- Versions table (newest first): revision, source badge, actor, timestamp, short script hash with full hash `title`, validation-skipped badge when true, rollback target indicator, character count, and **Rollback** form for each retained version.
- Rollback form: `@POST`, hidden `versionId`, CSRF crumb, optional admin-only `skipValidation` checkbox, confirmation text naming job/version and warning that the current script will be replaced and a new history version recorded. On success redirect back to the history page with result banner; on validation failure show the error message clearly.
- Diff/rust: history snapshots are read from the store under synchronization; Jelly never emits raw script text unescaped.

### Change detail (`SyncDashboard/ChangeDetail/index.jelly`)

- Add optional `skipValidation` checkbox to the Push form (admin override; default off).
- When push fails validation, redirect back to the change detail with `result=VALIDATION_FAILED` and a readable message containing validation errors; the change remains actionable.
- Rollback history page and push detail both preserve existing CSRF crumb handling.

---

## REST API Status Codes and Compatibility

- Add `VALIDATION_FAILED` → HTTP `422` in API status mapping.
- Map `ERROR` (internal/persistence failure) to HTTP `500` consistently on the API, matching enroll/revoke behavior. `BAD_REQUEST` remains 400; existing successful status codes/shapes for admin and device flows remain compatible.
- New `414`/`415`/`413` body/content-type/size behavior reuses the existing `readJson` helper. New GET endpoints are read-only and admin-only.
- Existing 2.0.0 watcher clients continue to call `jobs`, `status`, `pull`, `report` with device tokens and `push`/`dismiss` with admin credentials. A 2.0.0 watcher can keep reporting invalid scripts; validation only blocks applying them. `push` by valid scripts remains `APPLIED`; invalid scripts return `422 VALIDATION_FAILED`.
- Existing `ScriptSyncApi` crumb exclusion, authentication order, device limits/revocation, and enrollment behavior are unchanged.
- Plugin XML compatibility: absent history/settings fields default as described; existing pending changes/devices/enrollment load unchanged. `PluginImpl.start()` logs history count. No migration step is required.
- Watcher version string becomes `2.1.0`; watcher config/state formats and existing 2.0.0 watcher behavior remain unchanged.

---

## Security and Audit

- Device tokens still authorize only `jobs`, `status`, `pull`, `report`; every new endpoint returns `403 FORBIDDEN` for devices even if a valid device token is present.
- Admin tokens are read from environment variables by the new scripts; they are never accepted as command-line values, written to disk, or logged. Config files with only a `TokenFile` are rejected for export/import.
- Export/import scripts validate URLs (no userinfo/query/fragment), warn on non-local plain HTTP, skip reparse points during import enumeration, reject path traversal/outside-root paths, and never delete local or Jenkins data implicitly.
- Import never creates folders or overwrites non-pipeline/non-inline jobs; new jobs use sandbox `true`.
- Dashboard forms keep CSRF crumbs; API stays JSON-only for mutations and crumb-exempt; Jelly escapes all job names, actors, errors, and script diffs.
- Baseline records use actor `system`, never the reporting device/user, preserving the 2.0.0 anti-cross-actor principle. Applied history actor is always the authenticated admin, never a request field.
- Audit log lines record actor, job, source, old/new hash, version id, and `validationSkipped`; scripts are never logged in full.

---

## Testing Strategy

### Java tests (JUnit 4 + `JenkinsRule`)

- `ScriptValidationTest`: valid Scripted Groovy passes; invalid Groovy returns `VALIDATION_FAILED` with line/column/message; valid and invalid Declarative scripts are validated through the optional Declarative plugin path when available (test dependency/plugin setup pinned compatibly with the existing workflow-cps version); missing Declarative plugin + Declarative-looking script fails closed with a clear message; `skipValidation` bypasses validation for admin only.
- `SyncServiceIntegrationTest` additions / `ValidationApiTest`: invalid pending push and invalid direct push return `VALIDATION_FAILED`/422, leave job and pending change untouched, and add no history; `?skipValidation=true` applies and marks `validationSkipped`; valid push/direct-push record baseline + applied version; report records only baseline (not proposed script); dismissed/no-op/unsupported attempts add no applied history; cross-actor report attribution remains unchanged; device actors get 403 on all new endpoints.
- `ExportImportTest` / API tests: export pagination/cursor/ordering includes inline scripts and unsupported metadata; admin-only enforcement; import update preserves sandbox and response/history; dry-run makes no writes and reports skip/update/create/unchanged; `createMissing` creates top-level and under existing `MockFolder` with sandbox true; missing parent folder is unsupported and no folder/job created; non-inline/non-pipeline targets unsupported; validation failures leave everything unchanged; `validationSkipped` works; unchanged import is idempotent; body content-type/size errors.
- `HistoryTest`: baseline captured once; per-job version cap, total-char cap, and age retention prune deterministically; settings validation and immediate prune; history API metadata and admin-only access; rollback applies target, preserves job sandbox, creates a new version, reconciles pending changes, validates target, handles no-op and missing/pruned ids; persistence save failure restores memory/pending/history and best-effort job state (using a deterministic test seam for save failure).
- `SyncDashboardSetupUiTest`/`HistoryUiTest`: dashboard shows history/settings controls, history page lists versions and renders diffs, rollback form includes CSRF crumb and confirmation, validation errors surface in the change detail alert, non-admin/device access remains denied.
- Persistence compatibility test: loading plugin XML without history/settings fields initializes defaults; XML contains no raw admin/device tokens.
- Existing 2.0.0 test suite must continue to pass.

### PowerShell scripts

- Parse `watcher/script-sync-cli.ps1`, `watcher/export.ps1`, `watcher/import.ps1`, and updated `watcher/watcher.ps1` with `[System.Management.Automation.Language.Parser]::ParseFile` under Windows PowerShell 5.1; zero syntax errors.
- Temporary script/API simulation where feasible: manifest/path mapping, safe filename encoding, conflict/`-Force` behavior, recursive enumeration skipping reparse points, dry-run/create/skip argument construction, admin config validation (reject device-only config), token env handling, and non-zero exit codes on validation/HTTP errors.
- Manual verification on a Jenkins dev instance (documented in the implementation plan, not claimed if not run): export to empty folder/Git workspace, dry-run import, real import, `-CreateMissing` with/without parent folder, validation failure + override, dashboard history/diff/rollback/settings, and device-token 403 checks.

---

## Release and Documentation

- Bump `pipeline-script-sync/pom.xml` `<changelist>` from `2.0.0` to `2.1.0`; update `watcher/watcher.ps1` version string and add `export.ps1`/`import.ps1` with `2.1.0` comments.
- Build `pipeline-script-sync-2.1.0.hpi` into `dist/` using `build.ps1`/Maven without deleting or overwriting `dist/pipeline-script-sync-1.0.0.hpi` or `dist/pipeline-script-sync-2.0.0.hpi`.
- Update `CHANGELOG.md` (2.1.0 section with added/changed/security/upgrade notes), `README.md`, `docs/USAGE.md` (new endpoints, validation/override, export/import scripts, history/rollback/settings, auth matrix), and `feature.md` (mark Phase B completed; keep Phase A Task 29 pending unless validated in a real environment).
- Run `mvn -B test` on `main` after implementation; verify all artifacts in `dist/` and working tree status before final reporting.
