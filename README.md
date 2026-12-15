# Jenkins Pipeline Script Sync

Sync Jenkins Pipeline scripts between **Jenkins** and **local files**:

- **Local watcher** (pure PowerShell, no extra installs) watches a folder of `.groovy` pipeline scripts with `FileSystemWatcher`.
- Edit a file locally → the watcher **reports the diff to Jenkins** for review.
- Jenkins users see a **red banner on every page** and a **Manage Jenkins → Script Sync** dashboard with side-by-side diffs and **Push / Dismiss** actions. A **Script Sync** badge also appears on jobs that have changes.
- Edit a script on Jenkins → the watcher **pulls** the change into the local file automatically.
- If both sides changed → **conflict**: the watcher opens a VS Code diff (`code --diff`) for manual resolution.

A prebuilt plugin is included at [`dist/pipeline-script-sync.hpi`](dist/pipeline-script-sync.hpi) — install it directly without building.

---

## Repository layout

```
pipeline-script-sync/     # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync.hpi  # Prebuilt installable plugin artifact
watcher/
  watcher.ps1             # Local file watcher (PowerShell 5.1+)
  config.sample.json      # Sample watcher configuration
build.ps1 / build.bat     # Build scripts for the plugin
docs/USAGE.md             # Vietnamese usage guide
README.md                 # This guide (English)
```

---

## 1. Install the plugin on Jenkins

### Option A — Install the prebuilt artifact (no build required)

1. Download [`dist/pipeline-script-sync.hpi`](dist/pipeline-script-sync.hpi).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose `pipeline-script-sync.hpi`, and restart Jenkins if asked.
3. Requirements:
   - Jenkins **≥ 2.479.3**
   - Plugins `workflow-job` and `workflow-cps` installed (normally already present on any Pipeline-enabled Jenkins). Any other required dependencies are resolved automatically by Jenkins.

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

The build produces:

- `pipeline-script-sync/target/pipeline-script-sync.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync.hpi` — copied automatically by `build.ps1` / `build.bat`

> `build.ps1` / `build.bat` accepts `-SkipTests`, `-NoClean`, and `-NoDist`. Pass `-NoDist` if you do not want the build to overwrite `dist/pipeline-script-sync.hpi`.

### Quick dev server

```powershell
cd pipeline-script-sync
mvn hpi:run
```

Jenkins starts at `http://localhost:8080/jenkins/` (no admin password in dev mode).

---

## 2. Set up an API token and configure the watcher

1. In Jenkins: click your avatar → **Security** → **Add new token** → name it `script-sync` → copy the token.
2. Store the token in an environment variable (do not put it in the config file):

   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```

   Open a new terminal after setting it.
3. Copy `watcher\config.sample.json` to `watcher\config.json` and edit:

   ```json
   {
     "JenkinsUrl": "http://localhost:8080",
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
   | `JenkinsUrl` | Yes | Jenkins base URL, including context path if Jenkins is deployed under one (for example `http://localhost:8080/jenkins`). Use HTTPS in production. |
   | `UserId` | Yes | Jenkins user id that owns the API token. |
   | `ApiTokenEnv` | Yes | Name of the environment variable holding the API token (default `JENKINS_API_TOKEN`). Never put the token itself in the file. |
   | `WatchFolder` | Yes | Folder containing one `.groovy` file per pipeline job. Only files directly in this folder are watched (no subfolders in phase 1). |
   | `JobMap` | No | Optional map from file name to Jenkins job full name. When omitted, the file base name is used as the job name. |
   | `DebounceMs` | No | Wait time after an edit before syncing (default `2000`). |
   | `RescanSec` | No | Periodic two-way rescan interval in seconds (default `30`). |

4. Run the watcher:

   ```powershell
   powershell -ExecutionPolicy Bypass -File watcher\watcher.ps1 -Config watcher\config.json
   ```

   On the first run, local files are pushed to Jenkins as the initial source of truth. After that:

   | Local file | Jenkins script | Watcher action |
   |---|---|---|
   | Changed | Unchanged | `[report]` — registers a pending change for review on Jenkins |
   | Unchanged | Changed | `[pull]` — updates the local file from Jenkins |
   | Changed | Changed | `[conflict]` — opens `code --diff` in VS Code for manual resolution |
   | Same | Same | Nothing to do |

The watcher requires PowerShell 5.1+ (built into Windows) and uses HTTPS/HTTP Basic auth with the API token.

---

## 3. Review workflow on Jenkins

1. Edit `deploy.groovy` in `WatchFolder` → the watcher prints `[report]` → Jenkins shows a red banner: *"N local pipeline script change(s) awaiting review"*.
2. Open **Manage Jenkins → Script Sync**. Each row shows the job, status (`PENDING` / `STALE`), reporter, time, local file and a **View diff** link.
3. Click **View diff** to inspect the side-by-side diff and unified diff, then click **Push to Jenkins** or **Dismiss**.
4. **Push is rejected safely (`STALE`)** if the Jenkins script changed after the change was reported — the diff is recomputed against the latest script so neither side silently loses changes.
5. Jobs with tracked changes also show a **Script Sync (n)** action link next to the job name.

---

## 4. REST API

All endpoints require Jenkins `ADMINISTER` permission. Authenticate with the Jenkins user id and API token using HTTP Basic auth. The watcher uses these endpoints directly.

Base path: `/script-sync-api`

| Endpoint | Method | Body / Query | Response |
|---|---|---|---|
| `/script-sync-api/jobs` | GET | – | List of pipeline jobs with `scriptHash`, `definitionType`, and pending change count |
| `/script-sync-api/status?job=X` | GET | `job` | Hash, `definitionType`, and pending change count for one job |
| `/script-sync-api/pull?job=X` | GET | `job` | Current inline script of the job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | `{jobFullName, script, localPath?, note?}` | `REPORTED` or `UNCHANGED` + unified diff |
| `/script-sync-api/push` | POST | `{id}` or `{jobFullName, script}` | `APPLIED`, `STALE`, `UNCHANGED`, or error status |
| `/script-sync-api/dismiss` | POST | `{id}` | `DISMISSED` |

Example:

```powershell
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/script-sync-api/jobs' -Headers $headers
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
| Watcher skips a job | The job uses "Pipeline script from SCM" — this plugin currently supports inline Pipeline scripts only. |
| Banner does not appear | No changes in `PENDING`/`STALE` state, or the change was already applied/dismissed; check the watcher console output. |
| Watcher does not see changes | Files must be directly inside `WatchFolder` (no subfolders in phase 1) and must have the `.groovy` extension. |
| Watcher cannot find config / token | Ensure `watcher\config.json` exists and the environment variable named by `ApiTokenEnv` is set in the current terminal session. |
| `java` or `mvn` not found when building | Install JDK 17+ and Maven 3.9+, or set `JAVA_HOME` / `MAVEN_HOME`; `build.ps1` also tries `%USERPROFILE%\tools\env.ps1` if present. |
| Maven runs out of memory | Use a larger page file, run `mvn -DforkCount=0` for tests, or add `-XX:+UseSerialGC` to `MAVEN_OPTS`. |

---

## 7. Code overview

- `PluginImpl` — persists tracked changes to `$JENKINS_HOME/plugins/pipeline-script-sync.xml` (XStream).
- `PendingChange` / `ChangeStatus` — model and lifecycle `PENDING → APPLIED | DISMISSED | STALE`.
- `DiffService` — unified and side-by-side diffs (`java-diff-utils`), HTML-escaped.
- `SyncService` — business logic: report/push/pushScript/dismiss, conflict detection with SHA-256 hashes.
- `ScriptSyncApi` — REST `RootAction` mounted at `/script-sync-api/*`.
- `SyncDashboard` — `ManagementLink` review page at `/manage/script-sync/`.
- `SyncBannerDecorator` — `PageDecorator` that renders the pending-changes banner on every page.
- `SyncActionFactory` + `SyncBadgeAction` — per-job **Script Sync (n)** link.
- `watcher/watcher.ps1` — `FileSystemWatcher` + two-way sync state machine (push/report/pull/conflict).
- `build.ps1` / `build.bat` — one-command build producing the `.hpi` in `target/` and `dist/`.
