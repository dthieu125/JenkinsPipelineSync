# Jenkins Pipeline Script Sync

Sync Jenkins Pipeline scripts between **Jenkins** and **local files**:

- **Local watcher** (pure PowerShell, no extra installs) watches a folder of `.groovy` pipeline scripts with `FileSystemWatcher`.
- Edit a file locally → the watcher **reports the diff to Jenkins** for review.
- Jenkins admins see an **admin-only banner** on every page and a **Manage Jenkins → Script Sync** dashboard with side-by-side diffs and **Push / Dismiss** actions. A **Script Sync** badge also appears on jobs that have actionable changes.
- Edit a script on Jenkins → the watcher **pulls** the change into the local file automatically.
- If both sides changed → **conflict**: the watcher opens a VS Code diff (`code --diff`) for manual resolution (once per conflicting revision pair).

A prebuilt, versioned plugin is included at [`dist/pipeline-script-sync-2.1.0.hpi`](dist/pipeline-script-sync-2.1.0.hpi) — install it directly without building. [`dist/pipeline-script-sync-2.0.0.hpi`](dist/pipeline-script-sync-2.0.0.hpi) and [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi) remain in the repository for older installations. See [`CHANGELOG.md`](CHANGELOG.md) for release notes.

**New in 2.1.0 (Phase B):**
- Export/import all inline Pipeline jobs with `watcher/export.ps1` and `watcher/import.ps1` (recursive folder layout, manifest, `-DryRun`, `-CreateMissing`, `-Force`, `-SkipValidation`).
- Script validation before push/import/rollback, with an admin `skipValidation` override.
- Per-job version history with dashboard page, unified/side-by-side diffs, confirmed rollback, and configurable retention settings.
- Full details: [CHANGELOG 2.1.0](CHANGELOG.md#210---2026-12-22) and [docs/USAGE.md](docs/USAGE.md).

---

## How it works

```text
                         JENKINS CONTROLLER (plugin 2.1.0)
  +----------------------------------------------------------------------------------+
  |  REST API  /script-sync-api/*                                                    |
  |    Admin (session or Basic user:API_TOKEN):                                      |
  |      jobs  status  pull  report  push  dismiss  enroll  revoke                    |
  |      export  import  history  rollback                                          |
  |    Device (X-Script-Sync-Token: pss_...):                                        |
  |      jobs  status  pull  report   (everything else -> 403 FORBIDDEN)              |
  |                                                                                  |
  |  SyncService                                                                     |
  |    report  --> PendingChange (PENDING / STALE / APPLIED / DISMISSED)             |
  |    push / direct-push / import / rollback                                        |
  |       |--> ScriptValidator: Groovy/CPS compile + Declarative model check         |
  |       |       fail -> 422 VALIDATION_FAILED (nothing applied, no history)        |
  |       |       admin override skipValidation=true / checkbox / -SkipValidation   |
  |       |--> apply script to CpsFlowDefinition (sandbox setting preserved)         |
  |       |--> reconcile pending changes for that job                                |
  |       +--> ScriptVersion history per job                                        |
  |              baseline (system) + applied push/import/rollback + prune            |
  |                                                                                  |
  |  Dashboard  /manage/script-sync/  (+ /history/?job=...)                          |
  |    device enroll/revoke | diff review | push/dismiss | history settings          |
  |    per-job history: select versions, unified/side-by-side diff, rollback+confirm  |
  |                                                                                  |
  |  Persistence: $JENKINS_HOME/plugins/pipeline-script-sync.xml                    |
  |    pending changes, devices, enrollment code hash, history, history settings     |
  +----------------------------------------------------------------------------------+
        ^                                  ^                              ^
        | device token                     | admin Basic auth             | admin Basic auth
        | (X-Script-Sync-Token)            | JENKINS_API_TOKEN env        | JENKINS_API_TOKEN env
        | HTTPS recommended                |                              |
        |                                  |                              |
  +-----+----------------+     +-----------+-----------------+    +-------+----------------------+
  | watcher/setup.ps1    |     | watcher/watcher.ps1         |    | watcher/export.ps1           |
  | one-time enroll code |     | watches WatchFolder         |    | GET /export (paged)          |
  | writes config.json   |     | local .groovy files         |    | writes .groovy tree +        |
  | DPAPI token file     |     | report / pull / conflict    |    | script-sync-export.json      |
  | (not portable)       |     | (VS Code diff on conflict)  |    | (conflicts need -Force backup)
  +----------------------+     +-----------------------------+    | watcher/import.ps1           |
                                                                  | POST /import (dryRun,        |
                                                                  | createMissing, skipValidation)
                                                                  +------------------------------+
```

### End-to-end flows

1. **One-time device setup.** Admin opens **Manage Jenkins → Script Sync**, generates a one-time enrollment code, and runs `watcher/setup.ps1`. The wizard posts the code to `/script-sync-api/enroll`, receives a device token once, encrypts it with Windows DPAPI into `<config>.token`, and writes `config.json`. Existing 1.0.0 configs with `UserId` + `ApiTokenEnv` still work (legacy Basic auth).
2. **Local edit → review → apply.** `watcher.ps1` detects a local `.groovy` edit and calls `POST /report`. Jenkins creates/refreshes a `PendingChange` for review. Admin opens the dashboard change detail (side-by-side + unified diff) and clicks **Push to Jenkins** (or API `POST /push`) or **Dismiss**. Push validates the script first; valid scripts are applied, pending changes reconciled, and a history version recorded. Errors show `VALIDATION_FAILED` and leave the change actionable.
3. **Jenkins-side edit → local pull.** If Jenkins changes first, the watcher detects the hash difference and calls `GET /pull`, then updates the local file (keeping its UTF-8 BOM). Watcher never silently overwrites a differing local edit.
4. **Conflict.** If both local and Jenkins scripts changed, the watcher marks a conflict and opens `code --diff` once per revision pair for manual resolution. It does not push automatically.
5. **Bulk export/import.** `export.ps1` pages through `GET /export`, writes all inline jobs as nested `.groovy` files plus `script-sync-export.json`, and reports non-inline jobs as `unsupported`. `import.ps1` walks a source folder, applies the manifest mapping (or derives job names from relative paths), optionally checks `-DryRun`, and sends each file to `POST /import`. Only existing inline jobs update by default; `-CreateMissing` creates missing jobs only inside existing folders with sandbox `true`.
6. **History and rollback.** Every successful push/import/rollback records a `ScriptVersion` (actor = authenticated admin). Report records only one `baseline` snapshot (`actor=system`) per job. Admin opens `/manage/script-sync/history/?job=<job>` to compare any two versions or a version vs current Jenkins script, and rolls back with confirmation + CSRF. Rollback validates, applies, reconciles pending changes, and records a new `rollback` version referencing the target. Retention settings (default 50 versions/job, 16 MiB total, 90 days) prune old versions.
7. **Security boundary.** Devices can only read/report (`jobs`, `status`, `pull`, `report`); admin-only endpoints and the dashboard require `ADMINISTER`. Tokens/codes stored as SHA-256 hashes only; raw tokens never logged or written to plugin XML.

---

## Repository layout

```
pipeline-script-sync/            # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync-2.1.0.hpi # Prebuilt 2.1.0 plugin artifact (current)
  pipeline-script-sync-2.0.0.hpi # Prebuilt 2.0.0 plugin artifact
  pipeline-script-sync-1.0.0.hpi # Prebuilt 1.0.0 plugin artifact (legacy installations)
watcher/
  setup.ps1                      # Device enrollment wizard (PowerShell 5.1+)
  watcher.ps1                    # Local file watcher (PowerShell 5.1+)
  export.ps1                     # Admin export of inline Pipeline scripts (2.1.0)
  import.ps1                     # Admin import of inline Pipeline scripts (2.1.0)
  script-sync-cli.ps1            # Shared admin connection/HTTP/path helpers (2.1.0)
  config.sample.json             # Sample 2.0.0 device-token watcher configuration
  config.admin.sample.json       # Sample admin CLI configuration for export/import
build.ps1 / build.bat            # Build scripts for the plugin
docs/USAGE.md                    # Vietnamese usage guide
CHANGELOG.md                     # Release history
LICENSE                          # MIT license
README.md                        # This guide (English)
```

---

## 1. Install the plugin on Jenkins

### Option A — Install the prebuilt artifact (no build required)

1. Download [`dist/pipeline-script-sync-2.1.0.hpi`](dist/pipeline-script-sync-2.1.0.hpi).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose `pipeline-script-sync-2.1.0.hpi`, and restart Jenkins if asked.
3. Older installations can still install `dist/pipeline-script-sync-2.0.0.hpi` or `dist/pipeline-script-sync-1.0.0.hpi`; 2.1.0 keeps existing endpoints and plugin XML compatible.
4. Requirements:
   - Jenkins **≥ 2.479.3**
   - The plugin depends on `workflow-job`, `workflow-cps`, and their Jenkins plugin dependencies. Jenkins normally resolves/installs them automatically from the Update Center when needed.

### Option B — Build from source

Requirements: **JDK 17+** and **Maven 3.9+** on `PATH` (or `JAVA_HOME` / `MAVEN_HOME` set).

**Windows:**

```powershell
.\build.bat
# or
.\build.ps1
# skip tests:
.\build.ps1 -SkipTests
```

**PowerShell (any OS with PowerShell):**

```powershell
.\build.ps1
```

**Directly with Maven:**

```powershell
cd pipeline-script-sync
mvn -B clean package
```

The build produces versioned artifacts:

- `pipeline-script-sync/target/pipeline-script-sync-2.1.0.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync-2.1.0.hpi` — copied automatically by `build.ps1` / `build.bat`
- `dist/pipeline-script-sync-1.0.0.hpi` and `dist/pipeline-script-sync-2.0.0.hpi` are kept unchanged; the build never deletes older artifacts in `dist/`.

> The version comes from `pipeline-script-sync/pom.xml` (`<changelist>`). `build.ps1` / `build.bat` accepts `-SkipTests`, `-NoClean`, and `-NoDist`. Pass `-NoDist` if you do not want the build to update the file in `dist/`.
>
> If you have an optional local toolchain helper `%USERPROFILE%\tools\env.ps1`, `build.ps1` loads it when `java` or `mvn` is not already on `PATH`. It is not required and is not part of this repository.

### Quick dev server

```powershell
cd pipeline-script-sync
mvn hpi:run
```

Jenkins starts at `http://localhost:8080/jenkins/` (no admin password in dev mode). Note the `/jenkins` context path from `pom.xml`.

---

## 2. Enroll a device and configure the watcher

Device tokens are the recommended setup. A token lets the watcher read pipeline scripts and report pending changes, but not push, dismiss, revoke, or manage enrollment. Admin actions stay in Jenkins.

### 2.1 Generate a one-time enrollment code

1. Sign in to Jenkins as an administrator.
2. Open **Manage Jenkins → Script Sync**.
3. In the **Device enrollment** section, click **Generate enrollment code**.
4. Copy the code from the one-time page. It is 32 Crockford Base32 characters shown in eight groups of four, expires after **15 minutes**, can be used once, and generating a new code invalidates the previous code. Jenkins never stores the raw code, only its SHA-256 hash.

### 2.2 Run the setup wizard

On the Windows workstation, from the repository root:

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"
```

The wizard prompts for:

- the watch folder (must already exist and contain your `.groovy` files),
- the device name (default `%COMPUTERNAME`),
- the enrollment code (typed interactively; never passed on the command line or saved to disk).

Optional parameters: `-WatchFolder`, `-DeviceName`, `-Config` (defaults to `config.json` next to `setup.ps1`), and `-Force` (replace an existing config without the confirmation prompt; a backup is still written).

The wizard validates the inputs, posts `{code, deviceName}` to `/script-sync-api/enroll`, tests the new token against `GET /script-sync-api/jobs`, backs up any existing config/token as `<name>.bak-yyyyMMdd-HHmmss`, encrypts the token with Windows DPAPI (current user, current machine), writes `<config>.token`, and writes a new-style config:

```json
{
  "JenkinsUrl": "http://localhost:8080/jenkins",
  "WatchFolder": "C:\\work\\pipeline-scripts",
  "TokenFile": "config.json.token",
  "JobMap": {
    "team/app/deploy.groovy": "team/app/deploy",
    "deploy.groovy": "folder/deploy-job"
  },
  "DebounceMs": 2000,
  "RescanSec": 30
}
```

`TokenFile` is written as a path relative to the config file, so the config and token can move together; an absolute path is also accepted. If a config already exists, the wizard asks `The config file exists. Replace it? A backup will be saved beside it [y/N]` before enrolling; answering anything other than `y` or `yes` exits without creating a device. Existing `JobMap` is copied, and `DebounceMs`/`RescanSec` are copied only when they are valid integers in the allowed ranges; legacy `UserId` and `ApiTokenEnv` fields are not. A non-local plain-HTTP URL prints a warning because the token travels in a header. Use HTTPS in production.

### 2.3 Config fields

| Field | Required | Description |
|---|---|---|
| `JenkinsUrl` | Yes | Jenkins base URL **including context path** if Jenkins is deployed under one (for example `http://localhost:8080/jenkins`). |
| `WatchFolder` | Yes | Folder containing `.groovy` pipeline scripts. Subfolders are watched recursively. Must exist at startup. |
| `TokenFile` | Yes (device style) | DPAPI-protected token file created by `setup.ps1`. A relative path is resolved next to the config file. |
| `JobMap` | No | Optional map from relative path to Jenkins job full name. Keys accept `\` or `/`, are matched case-insensitively, and may include or omit `.groovy`. |
| `DebounceMs` | No | Wait time after an edit before syncing, in milliseconds (default `2000`). |
| `RescanSec` | No | Periodic two-way rescan interval in seconds (default `30`). The watcher backs off up to 300 seconds when Jenkins API calls fail. |
| `UserId` | Legacy | Jenkins user id used with `ApiTokenEnv` when `TokenFile` is absent. |
| `ApiTokenEnv` | Legacy | Name of the environment variable holding a Jenkins API token (default `JENKINS_API_TOKEN`). |

### 2.4 Token file and DPAPI notes

- The token file contains DPAPI-encrypted ciphertext, not `pss_...` plaintext. It is bound to the current Windows user on this machine and is **not portable**. Copying it to another user or machine produces a clear `cannot be decrypted` error; run `setup.ps1` again on that machine.
- Keep the token file out of shared and cloud-synced folders. Do not copy or commit it: `.gitignore` ignores `*.token` files and, for the default `watcher/config.json`, its state file and timestamped config/token backups. Custom `-Config` paths and their backups are not covered automatically.
- Optional hardening: restrict NTFS access with `icacls` (adjust the path to your config folder):

  ```powershell
  icacls "$env:USERPROFILE\pipeline-sync\config.json.token" /inheritance:r /grant:r "$($env:USERNAME):(R,W)"
  ```

- If a device is lost or a workstation is rebuilt, open **Manage Jenkins → Script Sync** and click **Revoke** next to the device; its token stops working on the next request. The row becomes `REVOKED` (retained for audit and purged only when the 100-device limit is reached). Re-enroll the workstation with a new code.

### 2.5 Start the watcher

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config .\watcher\config.json
```

The watcher prints its auth mode (`device token` or `legacy Basic`), watch folder, state file, and token file path (never the token). Its state is stored next to the config as `<config>.state.json`.

### 2.6 Recursive watching and mapping

The watcher walks `WatchFolder` recursively (skipping directory junctions and symbolic links, logged once per session), and `FileSystemWatcher` watches subdirectories too. A file's job name is its relative path with `/` separators and without `.groovy`:

- `deploy.groovy` → `deploy`
- `team/app/deploy.groovy` → `team/app/deploy`

`JobMap` overrides the derived name. Lookup is case-insensitive:

1. Relative path with extension, for example `team/app/deploy.groovy`.
2. Relative path without extension, for example `team/app/deploy`.
3. For files directly in `WatchFolder` only, the legacy flat key (`deploy.groovy` or `deploy`).
4. Otherwise the derived relative path without extension.

A flat legacy key is never applied to a nested file. A one-time `[map]` line is printed per file per session when the resolved job differs from the file base name.

### 2.7 First run and `-InitialPull`

The watcher never calls `POST /script-sync-api/push`, never creates a Jenkins job, and never overwrites either side on first contact. For a local file with no saved state:

| Situation | Watcher action |
|---|---|
| Mapped job does not exist (`404`) | `[skip] job '...' does not exist on Jenkins; not creating it.`; state stays empty and rescans re-check. |
| Job is not inline | `[skip] job '...' is not inline`; state stays empty and rescans re-check. |
| Job exists, same script hash | `[seed] '...' already matches job '...'; no action.` and the hash is saved. |
| Job exists, different script hash | `[report] '<relative path>' -> job '<job>'; waiting for review (id=...)`; a pending change is reported for review and neither file changes. |
| Job exists, `-InitialPull` is set, file was present at startup | `[pull] initial sync ...`; the remote script overwrites the local file while preserving its UTF-8 BOM, and the hash is saved. |
| Job exists, `-InitialPull` is set, file was created after startup | Normal first-contact rules above; the new file is never overwritten. |

After first contact, the two-way state machine applies:

| Local file | Jenkins script | Watcher action |
|---|---|---|
| Changed | Unchanged | `[report]` — registers a pending change for review on Jenkins |
| Unchanged | Changed | `[pull]` — updates the local file from Jenkins |
| Changed | Changed | `[conflict]` — opens `code --diff` in VS Code for manual resolution (once per revision pair) |
| Same | Same | Nothing to do |

Additional watcher behavior:

- After reporting a local edit, the watcher waits for Jenkins review and **never pulls over the local edit** while the proposed change is pending.
- If a pending change is dismissed on Jenkins, the watcher keeps the local file and stops reporting that same local revision until you edit it again.
- Empty `.groovy` files are skipped with `[skip]`; non-inline jobs are skipped with the explicit skip line above. Skip lines are de-duplicated per file and reason per session.
- `Deleted` and `Renamed` events are reconciled; state keys remain absolute paths, so 1.0.0 state for root-level files is reused. Conflict temp files are created under `%TEMP%\pipeline-script-sync`, cleaned on exit, and old files are purged after a day.
- If `FileSystemWatcher` reports a buffer overflow, the watcher logs `[warn] watcher buffer overflow; scheduling a full rescan` and performs a full recursive rescan on the next loop iteration.
- If a device token is revoked or invalid, the watcher logs a one-time `[auth] device token rejected ...` hint, keeps running with backoff, and uses a new token only after you re-run `setup.ps1` and restart the watcher.

The watcher requires Windows PowerShell 5.1+.

### 2.8 Legacy setup (Jenkins user + API token)

Existing 1.0.0 configurations with `UserId` and `ApiTokenEnv` keep working; no device token is required. The Jenkins user must have **ADMINISTER** permission.

1. Create an API token in Jenkins: avatar → **Security** → **Add new token** → name it `script-sync`.
2. Store it in an environment variable and open a new terminal:

   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```
3. Use a config without `TokenFile`:

   ```json
   {
     "JenkinsUrl": "http://localhost:8080/jenkins",
     "UserId": "admin",
     "ApiTokenEnv": "JENKINS_API_TOKEN",
     "WatchFolder": "C:\\work\\pipeline-scripts",
     "JobMap": {
       "deploy.groovy": "folder/deploy-job"
     },
     "DebounceMs": 2000,
     "RescanSec": 30
   }
   ```

   If both `TokenFile` and `UserId` are present, device authentication is used and the watcher warns that the legacy fields are ignored. Legacy configs still get the recursive watcher, relative-path mapping, and safe first run without pushing.

The watcher warns if a non-local URL uses plain HTTP because the API token travels in the `Authorization` header. To move a legacy setup to a device token, run `setup.ps1`, then revoke the old device (if any) or delete the old API token in Jenkins.

### 2.9 Export/import inline jobs and history (2.1.0)

Admins can bootstrap every inline Pipeline script from Jenkins into a local folder, edit them with normal file tooling, and import them back. These scripts use admin Basic auth only (never a device token): set `JENKINS_API_TOKEN` in the environment and pass the admin user id.

```powershell
$env:JENKINS_API_TOKEN = '<admin-api-token>'
powershell -ExecutionPolicy Bypass -File .\watcher\export.ps1 `
  -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
  -ExportFolder C:\work\pipeline-scripts
powershell -ExecutionPolicy Bypass -File .\watcher\import.ps1 `
  -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
  -SourceFolder C:\work\pipeline-scripts -DryRun
powershell -ExecutionPolicy Bypass -File .\watcher\import.ps1 `
  -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
  -SourceFolder C:\work\pipeline-scripts -CreateMissing
```

- `export.ps1` writes nested `.groovy` files mirroring folders plus `script-sync-export.json` (mapping, sandbox flag, hash, unsupported jobs). Existing differing files are conflicts (exit 1) unless `-Force`, which first writes a `.bak-<timestamp>` copy.
- `import.ps1` updates existing inline jobs only; `-CreateMissing` creates new jobs in existing folders with sandbox `true`. Jobs are skipped unless created; existing sandbox flags are preserved. `-DryRun` reports planned actions without changing Jenkins.
- Invalid scripts are rejected with `422 VALIDATION_FAILED` (line/column/message) before applying. Admins can override with `-SkipValidation` or `skipValidation=true` (use with care). Missing `pipeline-model-definition` makes Declarative validation fail closed.
- Applied versions are stored per job (baseline + push/direct-push/import/rollback). Open **Manage Jenkins → Script Sync → Version history** on a job row (or `/manage/script-sync/history/?job=<job>`) to compare unified/side-by-side diffs and rollback with confirmation. Retention defaults: 50 versions/job, 16 MiB total, 90 days; change them in the dashboard **Version history** settings form.
- Full API, status tables, validation rules, retention ranges, and script exit codes are documented in [`docs/USAGE.md`](docs/USAGE.md).

---

## 3. Review workflow on Jenkins

1. Edit `deploy.groovy` in `WatchFolder` → the watcher prints `[report]` → Jenkins shows a red banner (to admins): *"N local pipeline script change(s) awaiting review"*.
2. Open **Manage Jenkins → Script Sync**. Each row shows the job, status (`PENDING` / `STALE` / `APPLIED` / `DISMISSED`), reporter, formatted time, local file and a **View diff** link. You can filter by status and prune expired terminal entries.
3. Click **View diff** to inspect the side-by-side diff and unified diff, then click **Push to Jenkins** or **Dismiss**. Both actions require confirmation, use a CSRF crumb, and show the result (`APPLIED`, `STALE`, `NOT_ACTIONABLE`, `VALIDATION_FAILED`, `ERROR`, `DISMISSED`, ...) on the page.
4. **Push is rejected safely (`STALE`)** if the Jenkins script changed after the change was reported — the diff is recomputed against the latest script so neither side silently loses changes.
5. **Validation runs before apply.** Invalid Groovy/CPS or Declarative scripts return `422 VALIDATION_FAILED` with line/column details, stay actionable, and are not recorded in history. Admins can tick **Skip script validation (admin override)** on the change detail when they intentionally need to bypass validation.
6. Successful pushes record a `ScriptVersion` (`actor` = authenticated admin) and reconcile pending changes; the dashboard's **Version history** section links each job to `/manage/script-sync/history/?job=<job>` for diffs and rollback.
7. Action buttons are hidden once a change is terminal (`APPLIED` / `DISMISSED`). Jobs with actionable changes show a **Script Sync (n)** action link next to the job name.

> **Sandbox note:** Pushing a script keeps the target job's existing `CpsFlowDefinition` sandbox setting. If a job is configured as non-sandboxed (trusted), pushing a script means that script will run without sandbox on the next build. Restrict `ADMINISTER` and API tokens carefully and review diffs before pushing.

---

## 4. REST API

Base path: `/script-sync-api`

Two credential types are accepted:

- **Admin:** Jenkins session or HTTP Basic auth with a Jenkins user and API token. Admin requests can reach every endpoint (including 2.1.0 `export`, `import`, `history`, `rollback`).
- **Device token:** `X-Script-Sync-Token: pss_...` header returned once by `/script-sync-api/enroll`. Device tokens can only call `GET /jobs`, `GET /status`, `GET /pull`, and `POST /report`; all other endpoints (`push`, `dismiss`, `revoke`, `export`, `import`, `history`, `rollback`) return `403 FORBIDDEN`.

`POST /script-sync-api/enroll` is unauthenticated by design; the one-time enrollment code is the credential. No other endpoint accepts anonymous access; requests with neither an admin session/Basic auth nor a valid device header keep Jenkins's `403` response. Admin authentication wins when both are present.

| Endpoint | Method | Auth | Body / Query | Response |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Admin or device | – | List of pipeline jobs with `scriptHash`, `definitionType`, `actionableChanges`, and actionable `pendingChanges` count |
| `/script-sync-api/status?job=X` | GET | Admin or device | `job` | Hash, `definitionType`, actionable change count, and `actionableChanges` for one job |
| `/script-sync-api/pull?job=X` | GET | Admin or device | `job` | Current inline script of the job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | Admin or device | JSON `{jobFullName, script, localPath?, note?}` | `REPORTED` or `UNCHANGED` + unified diff; device reports set `reportedBy` to `device:<name>` |
| `/script-sync-api/enroll` | POST | One-time code | JSON `{code, deviceName}` | `200 ENROLLED` with `deviceId`, `deviceName`, `token`, `createdAt`; the token is shown once |
| `/script-sync-api/revoke` | POST | Admin only | JSON `{deviceId}` | `REVOKED` with `alreadyRevoked`, or `404 DEVICE_NOT_FOUND` |
| `/script-sync-api/push` | POST | Admin only | JSON `{id}` or `{jobFullName, script}`, optional `?skipValidation=true` | `APPLIED`, `STALE`, `UNCHANGED`, or an error status (`422 VALIDATION_FAILED`); device tokens get `403 FORBIDDEN` |
| `/script-sync-api/dismiss` | POST | Admin only | JSON `{id}` | `DISMISSED`; device tokens get `403 FORBIDDEN` |
| `/script-sync-api/export` | GET | Admin only | `limit=1..100`, `cursor` | Paged inline job scripts (`jobs`, `nextCursor`, `totalInline`, `unsupported`) |
| `/script-sync-api/import` | POST | Admin only | JSON `{jobFullName, script, createMissing?, dryRun?}`, optional `?skipValidation=true` | `DRY_RUN`, `APPLIED`, `UNCHANGED`, `SKIPPED`, `UNSUPPORTED` (`409`), `VALIDATION_FAILED` (`422`) |
| `/script-sync-api/history?job=X` | GET | Admin only | query `job` | Job metadata and retained version metadata (no script bodies) |
| `/script-sync-api/rollback` | POST | Admin only | JSON `{versionId, jobFullName}`, optional `?skipValidation=true` | `APPLIED` (new `rollback` version), `UNCHANGED`, or error status |

Notes:

- Mutating API endpoints accept only **POST** with `Content-Type: application/json`; other content types return `415` and GET requests are rejected. Bodies are limited to 2 MB (`413 TOO_LARGE`); scripts are limited to 1 MB and must not be blank.
- Response status codes: `400 BAD_REQUEST`, `401 UNAUTHORIZED` (bad/revoked device token) or `INVALID_CODE`, `403 FORBIDDEN`, `404 JOB_NOT_FOUND` / `NOT_FOUND` / `DEVICE_NOT_FOUND`, `409` for `NOT_ACTIONABLE` / `UNSUPPORTED` / `LIMIT_REACHED` / `DEVICE_LIMIT_REACHED`, `413 TOO_LARGE`, `422 VALIDATION_FAILED`, and `429 TOO_MANY_ATTEMPTS` for enrollment throttling (with `Retry-After`). Persistence/processing failures return `500 ERROR`.
- Enrollment codes are normalized by trimming, removing dashes/whitespace, and uppercasing; they must be 32 Crockford Base32 characters (`^[0-9A-HJKMNP-TV-Z]{32}$`), expire after 15 minutes, and are single-use. Ten failed enrollment attempts within 60 seconds trigger `429` with `Retry-After`.
- Only SHA-256 hashes of device tokens and enrollment codes are stored in Jenkins. Device tokens start with `pss_` (47 characters, 256 bits) and are returned only by `/enroll` with `Cache-Control: no-store`.
- `scriptHash` is SHA-256 lowercase hex over UTF-8 bytes, matching the PowerShell watcher for non-ASCII text and CRLF/LF content. `localPath` and `note` are truncated to configured metadata limits.
- The API is exempt from Jenkins browser CSRF crumbs because it authenticates every request itself and mutating endpoints accept JSON only. Dashboard forms (`generateCode`, `revoke-<id>`, `prune`, `push`, `dismiss`, `saveHistorySettings`, `rollback-<versionId>`) keep CSRF crumbs.
- Do not send tokens or API tokens over plain HTTP to non-local Jenkins.

Examples:

```powershell
# Admin API token
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers

# Device token (returned once by setup.ps1 / enroll)
$tokenHeaders = @{ 'X-Script-Sync-Token' = '<pss_...>' }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $tokenHeaders
```

---

## 5. VS Code experience

To get Pipeline/Groovy autocompletion and linting while editing local scripts, install these VS Code extensions:

- **Jenkins CI** (`valeryjanush.src-jenkins-ci`) — Pipeline syntax, snippets and validation.
- **Groovy Lint** or **Groovy** — Groovy highlighting and linting.

Combined with `code --diff` launched by the watcher during conflicts, this gives an editing experience close to editing the Pipeline script directly in VS Code.

---

## 6. Troubleshooting

| Symptom | Cause / Fix |
|---|---|
| `401 UNAUTHORIZED` / `[auth] device token rejected` | The device token was revoked or is invalid. Generate a new code in **Manage Jenkins → Script Sync**, run `setup.ps1` again, and restart the watcher. |
| `403 Forbidden` from watcher | With legacy Basic auth: wrong/expired API token or the user lacks `ADMINISTER`. With a device token: a reverse proxy may be stripping the `X-Script-Sync-Token` header (check proxy header forwarding) or Jenkins returned its access-denied page. |
| `setup.ps1` says the token file cannot be decrypted | The DPAPI token file was copied from another Windows user or machine. Run `setup.ps1` again on this machine with a new enrollment code. |
| `setup.ps1` reports `INVALID_CODE` | The code is expired (15 minutes), already used, or replaced by a newer code. Generate a new code and retry. |
| `setup.ps1` reports `DEVICE_LIMIT_REACHED` | 100 devices are enrolled and none are revoked. Revoke an unused device in the dashboard and generate a new code. |
| `setup.ps1` reports the Script Sync API was not found | `JenkinsUrl` is missing the context path (for example `/jenkins`) or the plugin (2.0.0+) is not installed. |
| Watcher skips a job (`[skip] ... is not inline`) | The job uses "Pipeline script from SCM"; the plugin supports inline Pipeline scripts only. |
| Watcher logs `[skip] job '...' does not exist on Jenkins; not creating it.` | The mapped job does not exist. Create the job in Jenkins or fix `JobMap`; the watcher never creates jobs. |
| Watcher returns 404 | `JenkinsUrl` is missing the context path (for example `/jenkins`) or the job name in `JobMap` is wrong. Nested files derive `folder/sub/job` from the relative path. |
| Banner does not appear | No changes in `PENDING`/`STALE` state, the current user is not an admin, or the change was already applied/dismissed; check the watcher console output. |
| Watcher does not see changes | Files must be under `WatchFolder` with the `.groovy` extension. Directory junctions/symlinks are skipped (one warning per session). Delete/rename events also trigger reconciliation. |
| Watcher repeats old local edits after dismiss | This is intentional: a dismissed local revision is kept locally and not re-reported until the file changes again. |
| Watcher cannot find config / token | Ensure `watcher\config.json` and the `TokenFile` it names exist; for legacy configs ensure the environment variable named by `ApiTokenEnv` is set in the current terminal. |
| First run reports a difference instead of pushing | Expected in 2.0.0+: the watcher never pushes on first contact. Review the pending change in **Manage Jenkins → Script Sync**, or use `-InitialPull` for startup files if Jenkins is authoritative. |
| Push/import/rollback returns `422 VALIDATION_FAILED` | Script failed Groovy/CPS compile or Declarative validation. Read `errors` (`message`, `line`, `column`, `source`), fix the script, or use admin override `skipValidation=true` / dashboard checkbox / `import.ps1 -SkipValidation`. |
| Declarative validation says plugin unavailable | Install `pipeline-model-definition` on Jenkins (validation fails closed without it), or override as admin after reviewing the risk. |
| `export.ps1` exits 1 with `[conflict]` | Local `.groovy` differs from Jenkins. Reconcile manually and rerun, or use `-Force` (writes a `.bak-<timestamp>` copy before overwriting). |
| `import.ps1` exits 1 with `[skip] ... (job-not-found)` | Target job does not exist. Create it first or use `-CreateMissing` (creates only under an existing modifiable folder, sandbox `true`). |
| `import.ps1` returns 409 `parent-folder-not-found` | Parent folder does not exist on Jenkins; the plugin never creates folders automatically. Create the folder first, then import. |
| `export.ps1`/`import.ps1` rejects device-token config | Admin CLI scripts require `UserId` + `JENKINS_API_TOKEN` (admin Basic auth), not `TokenFile`. Use `watcher/config.admin.sample.json`; tokens are never passed on the command line. |
| History empty after reporting | Report stores only one baseline (`system`, `baseline`) per job; proposed scripts are not history versions. Applied versions appear only after successful push/direct-push/import/rollback. |
| `java` or `mvn` not found when building | Install JDK 17+ and Maven 3.9+, or set `JAVA_HOME` / `MAVEN_HOME`; `build.ps1` also tries `%USERPROFILE%\tools\env.ps1` if present. |
| Maven runs out of memory | Use a larger page file, run `mvn -DforkCount=0` for tests, or add `-XX:+UseSerialGC` to `MAVEN_OPTS`. |

---

## 7. Code overview

- `PluginImpl` — persists pending changes, enrolled devices, active enrollment code, per-job version history, and history retention settings to `$JENKINS_HOME/plugins/pipeline-script-sync.xml` (XStream); batched saves, bounded storage, prune-on-save.
- `PendingChange` / `ChangeStatus` — model and lifecycle `PENDING → APPLIED | DISMISSED | STALE`.
- `SyncDevice` / `EnrollmentCode` — persisted device metadata (token hash, revocation) and one-time code metadata (code hash, expiry, consumption); no raw secrets.
- `SyncActor` — admin or device principal passed to `SyncService`.
- `SyncAuthService` — enrollment code generation, hashing, enrollment, device authentication, revocation, failure throttling, and cleanup.
- `ScriptSyncCrumbExclusion` — exempts `/script-sync-api/*` from browser CSRF crumbs.
- `DiffService` — unified and side-by-side diffs (`java-diff-utils`); raw text segments escaped once by Jelly.
- `SyncService` — business logic: actor-aware report, push/pushScript/dismiss, export/import, history/rollback/history settings, serialized mutations, validation, audit logs, SHA-256 conflict hashes.
- `ScriptSyncApi` — REST `UnprotectedRootAction` mounted at `/script-sync-api/*`; admin or device auth, endpoint capabilities (device only `jobs/status/pull/report`), POST-only mutations and JSON/size validation, `enroll`, `revoke`, `export`, `import`, `history`, `rollback`, and status-to-HTTP mapping (`422`/`500`/...).
- `ScriptValidator` — Groovy/CPS compile and Declarative Pipeline validation (fail-closed when `pipeline-model-definition` is absent).
- `ScriptVersion` — persisted per-job history entry (revision, source, actor, hashes, validation-skipped flag, rollback link).
- `SyncDashboard` — `ManagementLink` page at `/manage/script-sync/` with device enrollment, one-time code page, device table/revoke, filters, prune, detail diff, push/dismiss actions, version history/settings, and per-job history page with diffs and rollback.
- `SyncBannerDecorator` — admin-only `PageDecorator` that renders the pending-changes banner on every page.
- `SyncActionFactory` + `SyncBadgeAction` — per-job **Script Sync (n)** link counting actionable changes only.
- `watcher/setup.ps1` — interactive Windows enrollment wizard (DPAPI token, config backup, connection test).
- `watcher/watcher.ps1` — `FileSystemWatcher` + persisted two-way sync state machine (report/pull/conflict/dismiss) with device-token or legacy Basic auth, recursive mapping, and safe first run.
- `watcher/export.ps1` / `watcher/import.ps1` / `watcher/script-sync-cli.ps1` — admin export/import CLI for inline scripts (safe path encoding, manifest, dry-run, backups, validation override).
- `build.ps1` / `build.bat` — one-command build producing versioned `.hpi` files in `target/` and `dist/`.
