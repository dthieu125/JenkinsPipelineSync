# Jenkins Pipeline Script Sync

Sync Jenkins Pipeline scripts between **Jenkins** and **local files**:

- **Local watcher** (pure PowerShell, no extra installs) watches a folder of `.groovy` pipeline scripts with `FileSystemWatcher`.
- Edit a file locally → the watcher **reports the diff to Jenkins** for review.
- Jenkins admins see an **admin-only banner** on every page and a **Manage Jenkins → Script Sync** dashboard with side-by-side diffs and **Push / Dismiss** actions. A **Script Sync** badge also appears on jobs that have actionable changes.
- Edit a script on Jenkins → the watcher **pulls** the change into the local file automatically.
- If both sides changed → **conflict**: the watcher opens a VS Code diff (`code --diff`) for manual resolution (once per conflicting revision pair).

A prebuilt, versioned plugin is included at [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi) — install it directly without building. See [`CHANGELOG.md`](CHANGELOG.md) for release notes.

---

## Repository layout

```
pipeline-script-sync/            # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync-1.0.0.hpi # Prebuilt installable plugin artifact (versioned)
watcher/
  watcher.ps1                    # Local file watcher (PowerShell 5.1+)
  config.sample.json             # Sample watcher configuration
build.ps1 / build.bat            # Build scripts for the plugin
docs/USAGE.md                    # Vietnamese usage guide
CHANGELOG.md                     # Release history
LICENSE                          # MIT license
README.md                        # This guide (English)
```

---

## 1. Install the plugin on Jenkins

### Option A — Install the prebuilt artifact (no build required)

1. Download [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose `pipeline-script-sync-1.0.0.hpi`, and restart Jenkins if asked.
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

- `pipeline-script-sync/target/pipeline-script-sync-1.0.0.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync-1.0.0.hpi` — copied automatically by `build.ps1` / `build.bat`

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

## 2. Set up an API token and configure the watcher

1. In Jenkins: click your avatar → **Security** → **Add new token** → name it `script-sync` → copy the token. The user must have Jenkins **ADMINISTER** permission.
2. Store the token in an environment variable (do not put it in the config file):

   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```

   Open a new terminal after setting it.
3. Copy `watcher\config.sample.json` to `watcher\config.json` and edit:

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

   | Field | Required | Description |
   |---|---|---|
   | `JenkinsUrl` | Yes | Jenkins base URL **including context path** if Jenkins is deployed under one (for example `http://localhost:8080/jenkins`). Use HTTPS in production; the watcher warns if a non-local URL uses plain HTTP because Basic auth sends the API token over the connection. |
   | `UserId` | Yes | Jenkins user id that owns the API token. Must have `ADMINISTER` permission. |
   | `ApiTokenEnv` | Yes (sample) | Name of the environment variable holding the API token. Defaults to `JENKINS_API_TOKEN` when omitted. Never put the token itself in the file. |
   | `WatchFolder` | Yes | Folder containing one `.groovy` file per pipeline job. Must exist at startup. Only files directly in this folder are watched (no subfolders in phase 1). |
   | `JobMap` | No | Optional map from file name to Jenkins job full name, for example `folder/deploy-job`. When omitted, the file base name is used as the job name. |
   | `DebounceMs` | No | Wait time after an edit before syncing, in milliseconds (default `2000`). |
   | `RescanSec` | No | Periodic two-way rescan interval in seconds (default `30`). The watcher backs off up to 300 seconds when Jenkins API calls fail. |

4. Run the watcher:

   ```powershell
   powershell -ExecutionPolicy Bypass -File watcher\watcher.ps1 -Config watcher\config.json
   ```

   To seed local files from Jenkins on first contact instead of pushing local files first:

   ```powershell
   powershell -ExecutionPolicy Bypass -File watcher\watcher.ps1 -Config watcher\config.json -InitialPull
   ```

   The watcher persists its state per config file at `<config>.state.json` (for example `watcher\config.json.state.json`). With no saved state, the first pass treats local files as the source of truth and pushes them to Jenkins (or pulls from Jenkins when `-InitialPull` is given). After that, saved state drives the normal two-way state machine:

   | Local file | Jenkins script | Watcher action |
   |---|---|---|
   | Changed | Unchanged | `[report]` — registers a pending change for review on Jenkins |
   | Unchanged | Changed | `[pull]` — updates the local file from Jenkins |
   | Changed | Changed | `[conflict]` — opens `code --diff` in VS Code for manual resolution |
   | Same | Same | Nothing to do |

   Additional watcher behavior:

   - After reporting a local edit, the watcher waits for Jenkins review and **never pulls over the local edit** while the proposed change is pending.
   - If a pending change is dismissed on Jenkins, the watcher keeps the local file and stops reporting that same local revision until you edit it again.
   - Pulls preserve whether the local file originally had a UTF-8 BOM.
   - Empty `.groovy` files are skipped with `[skip]`; non-inline jobs (Pipeline script from SCM) are skipped with an explicit `[skip] job ... is not inline` log.
   - `Deleted` and `Renamed` filesystem events are handled; temporary conflict diff files are cleaned up on exit and old temp files are purged after a day.

   The watcher requires PowerShell 5.1+ (built into Windows) and uses HTTP Basic auth with the API token.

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
