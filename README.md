# Jenkins Pipeline Script Sync

Sync Jenkins Pipeline scripts between **Jenkins** and **local files**:

- **Local watcher** (pure PowerShell, no extra installs) watches a folder of `.groovy` pipeline scripts with `FileSystemWatcher`.
- Edit a file locally → the watcher **reports the diff to Jenkins** for review.
- Jenkins admins see an **admin-only banner** on every page and a **Manage Jenkins → Script Sync** dashboard with side-by-side diffs and **Push / Dismiss** actions. A **Script Sync** badge also appears on jobs that have actionable changes.
- Edit a script on Jenkins → the watcher **pulls** the change into the local file automatically.
- If both sides changed → **conflict**: the watcher opens a VS Code diff (`code --diff`) for manual resolution (once per conflicting revision pair).

A prebuilt, versioned plugin is included at [`dist/pipeline-script-sync-2.0.0.hpi`](dist/pipeline-script-sync-2.0.0.hpi) — install it directly without building. The previous [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi) remains in the repository for legacy installations. See [`CHANGELOG.md`](CHANGELOG.md) for release notes.

---

## Repository layout

```
pipeline-script-sync/            # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync-2.0.0.hpi # Prebuilt 2.0.0 plugin artifact (current)
  pipeline-script-sync-1.0.0.hpi # Prebuilt 1.0.0 plugin artifact (legacy installations)
watcher/
  setup.ps1                      # Device enrollment wizard (PowerShell 5.1+)
  watcher.ps1                    # Local file watcher (PowerShell 5.1+)
  config.sample.json             # Sample 2.0.0 device-token watcher configuration
build.ps1 / build.bat            # Build scripts for the plugin
docs/USAGE.md                    # Vietnamese usage guide
CHANGELOG.md                     # Release history
LICENSE                          # MIT license
README.md                        # This guide (English)
```

---

## 1. Install the plugin on Jenkins

### Option A — Install the prebuilt artifact (no build required)

1. Download [`dist/pipeline-script-sync-2.0.0.hpi`](dist/pipeline-script-sync-2.0.0.hpi).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose `pipeline-script-sync-2.0.0.hpi`, and restart Jenkins if asked.
3. Legacy installations can still install `dist/pipeline-script-sync-1.0.0.hpi`; 2.0.0 keeps admin Basic auth and existing endpoint contracts compatible.
3. Requirements:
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

- `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync-2.0.0.hpi` — copied automatically by `build.ps1` / `build.bat`
- `dist/pipeline-script-sync-1.0.0.hpi` is kept unchanged; the build never deletes older artifacts in `dist/`.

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

`TokenFile` is written as a path relative to the config file, so the config and token can move together; an absolute path is also accepted. If a config already exists, the wizard asks `The config file exists. Replace it? A backup will be saved beside it [y/N]` before enrolling; answering anything other than `y` or `yes` exits without creating a device. Existing `JobMap`, `DebounceMs`, and `RescanSec` values are copied; legacy `UserId` and `ApiTokenEnv` fields are not. A non-local plain-HTTP URL prints a warning because the token travels in a header. Use HTTPS in production.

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
- Keep the token file out of shared and cloud-synced folders. Do not copy or commit it (`.gitignore` covers `*.token` and `.bak-*` files).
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

---

## 3. Review workflow on Jenkins

1. Edit `deploy.groovy` in `WatchFolder` → the watcher prints `[report]` → Jenkins shows a red banner (to admins): *"N local pipeline script change(s) awaiting review"*.
2. Open **Manage Jenkins → Script Sync**. Each row shows the job, status (`PENDING` / `STALE` / `APPLIED` / `DISMISSED`), reporter, formatted time, local file and a **View diff** link. You can filter by status and prune expired terminal entries.
3. Click **View diff** to inspect the side-by-side diff and unified diff, then click **Push to Jenkins** or **Dismiss**. Both actions require confirmation, use a CSRF crumb, and show the result (`APPLIED`, `STALE`, `NOT_ACTIONABLE`, `ERROR`, `DISMISSED`, ...) on the page.
4. **Push is rejected safely (`STALE`)** if the Jenkins script changed after the change was reported — the diff is recomputed against the latest script so neither side silently loses changes.
5. Action buttons are hidden once a change is terminal (`APPLIED` / `DISMISSED`). Jobs with actionable changes show a **Script Sync (n)** action link next to the job name.

> **Sandbox note:** Pushing a script keeps the target job's existing `CpsFlowDefinition` sandbox setting. If a job is configured as non-sandboxed (trusted), pushing a script means that script will run without sandbox on the next build. Restrict `ADMINISTER` and API tokens carefully and review diffs before pushing.

---

## 4. REST API

All endpoints require Jenkins `ADMINISTER` permission. Authenticate with the Jenkins user id and API token using HTTP Basic auth. The watcher uses these endpoints directly.

Base path: `/script-sync-api`

| Endpoint | Method | Body / Query | Response |
|---|---|---|---|
| `/script-sync-api/jobs` | GET | – | List of pipeline jobs with `scriptHash`, `definitionType`, `actionableChanges` and actionable `pendingChanges` count |
| `/script-sync-api/status?job=X` | GET | `job` | Hash, `definitionType`, actionable change count and `actionableChanges` array for one job |
| `/script-sync-api/pull?job=X` | GET | `job` | Current inline script of the job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | JSON `{jobFullName, script, localPath?, note?}` | `REPORTED` or `UNCHANGED` + unified diff |
| `/script-sync-api/push` | POST | JSON `{id}` or `{jobFullName, script}` | `APPLIED`, `STALE`, `UNCHANGED`, or error status |
| `/script-sync-api/dismiss` | POST | JSON `{id}` | `DISMISSED` |

Notes:

- Mutating endpoints (`report`, `push`, `dismiss`) only accept **POST** with `Content-Type: application/json`. GET requests are rejected.
- Request bodies are limited to 2 MB; scripts are limited to 1 MB / non-blank in both report and direct push.
- Error responses use appropriate HTTP status codes, including `400` for invalid input/JSON, `404` for unknown jobs/change ids, `409` for `NOT_ACTIONABLE`/`UNSUPPORTED`/storage limits, and `413` for oversized requests.
- `scriptHash` is SHA-256 lowercase hex over UTF-8 bytes, matching the PowerShell watcher for non-ASCII text and CRLF/LF content.
- `localPath` and `note` are truncated to configured metadata limits.

Example:

```powershell
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers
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
| `403 Forbidden` from watcher | Wrong or expired API token, or the user lacks `ADMINISTER` permission. |
| Watcher skips a job (`[skip] ... is not inline`) | The job uses "Pipeline script from SCM" — this plugin currently supports inline Pipeline scripts only. |
| Watcher returns 404 | `JenkinsUrl` is missing the context path (for example `/jenkins`) or the job name in `JobMap` is wrong. |
| Banner does not appear | No changes in `PENDING`/`STALE` state, the current user is not an admin, or the change was already applied/dismissed; check the watcher console output. |
| Watcher does not see changes | Files must be directly inside `WatchFolder` (no subfolders in phase 1) and must have the `.groovy` extension. Delete/rename events also trigger reconciliation. |
| Watcher repeats old local edits after dismiss | This is intentional: a dismissed local revision is kept locally and not re-reported until the file changes again. |
| Watcher cannot find config / token | Ensure `watcher\config.json` exists and the environment variable named by `ApiTokenEnv` is set in the current terminal session. |
| `java` or `mvn` not found when building | Install JDK 17+ and Maven 3.9+, or set `JAVA_HOME` / `MAVEN_HOME`; `build.ps1` also tries `%USERPROFILE%\tools\env.ps1` if present. |
| Maven runs out of memory | Use a larger page file, run `mvn -DforkCount=0` for tests, or add `-XX:+UseSerialGC` to `MAVEN_OPTS`. |

---

## 7. Code overview

- `PluginImpl` — persists tracked changes to `$JENKINS_HOME/plugins/pipeline-script-sync.xml` (XStream); batched saves and bounded storage.
- `PendingChange` / `ChangeStatus` — model and lifecycle `PENDING → APPLIED | DISMISSED | STALE`.
- `DiffService` — unified and side-by-side diffs (`java-diff-utils`); raw text segments escaped once by Jelly.
- `SyncService` — business logic: report/push/pushScript/dismiss, serialized mutations, validation, audit logs, SHA-256 conflict hashes.
- `ScriptSyncApi` — REST `RootAction` mounted at `/script-sync-api/*`; POST-only mutations and JSON/size validation.
- `SyncDashboard` — `ManagementLink` review page at `/manage/script-sync/` with filters, prune, detail diff and push/dismiss actions.
- `SyncBannerDecorator` — admin-only `PageDecorator` that renders the pending-changes banner on every page.
- `SyncActionFactory` + `SyncBadgeAction` — per-job **Script Sync (n)** link counting actionable changes only.
- `watcher/watcher.ps1` — `FileSystemWatcher` + persisted two-way sync state machine (push/report/pull/conflict/dismiss).
- `build.ps1` / `build.bat` — one-command build producing versioned `.hpi` files in `target/` and `dist/`.
