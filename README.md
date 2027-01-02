# Jenkins Pipeline Script Sync

## Download

<!-- Publish vX.Y.Z with pipeline-script-sync-X.Y.Z.hpi attached and mark it Latest.
     If the HPI is uploaded later, run Actions → Update README downloads → Run workflow. -->

**[⬇ Download Pipeline Script Sync 4.1.0 (.hpi)](https://github.com/dthieu125/JenkinsPipelineSync/releases/download/v4.1.0/pipeline-script-sync-4.1.0.hpi)** · [Release notes & SHA-256](https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v4.1.0) · [All releases](https://github.com/dthieu125/JenkinsPipelineSync/releases)

Requires **Jenkins 2.479.3+** and **Java 17+**. Upload the HPI under **Manage Jenkins → Plugins → Advanced settings → Upload Plugin**. [Installation guide](#1-install-the-plugin-on-jenkins)

**Previous versions** · [4.0.0 (.hpi)](https://github.com/dthieu125/JenkinsPipelineSync/releases/download/v4.0.0/pipeline-script-sync-4.1.0.hpi) · [2.3.0 (.hpi)](https://github.com/dthieu125/JenkinsPipelineSync/releases/download/v2.3.0/pipeline-script-sync-2.3.0.hpi) · [2.2.0 (.hpi)](https://raw.githubusercontent.com/dthieu125/JenkinsPipelineSync/v2.3.0/dist/pipeline-script-sync-2.2.0.hpi) · [2.1.0 (.hpi)](https://raw.githubusercontent.com/dthieu125/JenkinsPipelineSync/v2.3.0/dist/pipeline-script-sync-2.1.0.hpi) · [2.0.0 (.hpi)](https://raw.githubusercontent.com/dthieu125/JenkinsPipelineSync/v2.3.0/dist/pipeline-script-sync-2.0.0.hpi) · [1.0.0 (.hpi)](https://raw.githubusercontent.com/dthieu125/JenkinsPipelineSync/v2.3.0/dist/pipeline-script-sync-1.0.0.hpi)

## PowerShell and agent setup in 4.1.0

The Download section tracks published releases. Build the HPI to test newer source changes.

1. Open **Job → Pipeline Sync → Download Sync Package**. Extract the job-named ZIP and run `./setup.ps1` in PowerShell. Linux users can run `pwsh ./setup.ps1`.
2. Enter a private parent directory, your Jenkins user ID and an API token. Admins default to **Auto** for script edits. Pass `-InitialMode Review` during setup to require approval.
3. Run `./sync.ps1` in a job folder or `./sync.ps1 -All` at the root. See the [PowerShell guide](docs/USAGE.md#quick-start).

For a one-way copy, admins can select an [agent](docs/USAGE.md#agent-export) on the job page. Only the inline script is exported.

## Overview

Sync Jenkins Pipeline scripts between **Jenkins** and **local files**:

- **Local watcher** (pure PowerShell, no extra installs) watches a folder of `.groovy` pipeline scripts with `FileSystemWatcher`.
- Edit a file locally → the watcher **reports the diff to Jenkins** for review.
- Jenkins admins see an **admin-only banner** on every page and a **Manage Jenkins → Script Sync** dashboard with side-by-side diffs and **Push / Dismiss** actions. A **Script Sync** badge also appears on jobs that have actionable changes.
- Edit a script on Jenkins → the watcher **pulls** the change into the local file automatically.
- If both sides changed → **conflict**: the watcher opens a VS Code diff (`code --diff`) for manual resolution (once per conflicting revision pair).

### Full job configuration in 3.0.0

Version 3.0.0 introduced **Manage Jenkins → Script Sync → Full job configuration · Advanced** for administrators. The Download section above tracks published releases. Existing script-only workflows need no configuration changes.

1. Load an inline or SCM Pipeline and download one YAML file. Review the file for secrets before committing it to Git.
2. On the destination controller, install the required plugins, create the folder and provision credentials. Open the YAML, enter the target job name and select **Preview changes**.
3. Check the plugin report and full diff before choosing **Apply preview**. Applying replaces the job configuration, including triggers and permissions. Only import trusted files. Existing jobs retain up to ten pre-update snapshots from this workflow.

For batch backup, restore, parameter editing and credential ID mapping, see [the full configuration walkthrough](docs/USAGE.md#config-as-code). CLI users can run `node cli/scriptsync.js help` for the six `config-*` commands.

**New in 2.3.0**

- Open **Manage Jenkins → Script Sync** to review changes first, filter by job or folder, and return from a diff without losing the filter.
- Update the CLI and VS Code extension separately from the HPI. Watch pauses a divergent job with no baseline. Review `diff --job <name>` before choosing `report`, `push` or `pull --job <name> --force`. Force replaces local edits.
- Pull skips modified files by default. A preview with `--out` leaves sync state untouched. Watch uses conditional pulls when supported and returns 1 for errors or 2 for conflicts across finite cycles.

**New in 2.2.0 (Phase C):**
- Cross-platform Node.js CLI (`cli/scriptsync.js`, wrappers `cli/bin/scriptsync` and `cli/bin/scriptsync.cmd`) with `init/enroll/jobs/status/pull/push/diff/report/watch/git-review/validate/export/import/history/rollback/merge/drift/snapshot`, CI-friendly exit codes, token file/env only, and directory locks.
- Thin VS Code extension (`vscode-extension/`) wrapping the CLI (Pull/Push/Diff/Diff Preview/Report/Status).
- Git/PR metadata on pending changes (`branch`, `commitSha`, `pullRequestUrl`) shown and linked in the dashboard.
- Scoped device tokens (`folder`, `folder/*`, `folder/**`, glob patterns) and item-scoped Jenkins users (`Item.READ` / `Item.CONFIGURE`); device scope is editable in the dashboard.
- Server-side three-way merge with web conflict resolution (base/local/remote, choose per conflict).
- Periodic snapshots and drift alerts for Jenkins-side edits made outside report/push; dashboard drift section and API.
- CI helpers: `POST /validate`, optimistic `baseHash` on direct push (`409 CONFLICT` when stale), `diff --check`/`drift` exit 2.
- Full details: [CHANGELOG 2.2.0](CHANGELOG.md#220---2026-12-24) and [docs/USAGE.md](docs/USAGE.md).

**2.1.0 (Phase B)** added export/import all inline Pipeline jobs, script validation before apply, and per-job version history/rollback; **2.0.0 (Phase A)** added one-time device enrollment, per-device tokens, DPAPI token storage, and safe first-run sync.

---

## How it works

```text
                         JENKINS CONTROLLER (plugin 4.1.0)
  +----------------------------------------------------------------------------------+
  |  REST API  /script-sync-api/*                                                    |
  |    Admin (session or Basic user:API_TOKEN, Jenkins.ADMINISTER):                  |
  |      jobs  status  pull  report  push  dismiss  enroll  revoke  device/scope      |
  |      export  import  history  rollback  validate  merge  drift                   |
  |    Item-scoped Jenkins user (Basic user:API_TOKEN, role/ACL only):                |
  |      jobs  status  pull   (Item.READ)                                            |
  |      report  push  validate  (Item.CONFIGURE on target job)                       |
  |    Device (X-Script-Sync-Token: pss_..., optional job/folder scopes):            |
  |      jobs  status  pull  report   (inside scope only; others -> 403 FORBIDDEN)    |
  |                                                                                  |
  |  SyncService                                                                     |
  |    report  --> PendingChange (PENDING / STALE / APPLIED / DISMISSED)             |
  |       |          + git metadata: branch, commitSha, pullRequestUrl                |
  |       |--> ScopeMatcher (device scopes) / SyncPermissions (Item ACLs)            |
  |    push / direct-push (optional baseHash -> 409 CONFLICT if stale)               |
  |    mergePreview/resolveMerge --> MergeService diff3 base/local/remote             |
  |       |       conflicts -> resolve local|remote|both|base -> validate/apply       |
  |    push / direct-push / merge / import / rollback                                |
  |       |--> ScriptValidator: Groovy/CPS compile + Declarative model check         |
  |       |       fail -> 422 VALIDATION_FAILED (nothing applied, no history)        |
  |       |       admin override skipValidation=true / checkbox / -SkipValidation   |
  |       |--> apply script to CpsFlowDefinition (sandbox setting preserved)         |
  |       |--> reconcile pending changes for that job                                |
  |       +--> ScriptVersion history per job                                        |
  |              baseline (system) + applied push/direct-push/merge/import/rollback  |
  |              + snapshot versions + prune                                         |
  |    runDriftCheck / periodic work                                                 |
  |       |--> compare current hash vs latest history                                |
  |       +--> DriftAlert (dedupe unacked job+actualHash, cap 500) + snapshot        |
  |                                                                                  |
  |  Dashboard  /manage/script-sync/  (+ /history/?job=...)                          |
  |    device enroll(scope)/revoke | edit device scope | diff review | push/dismiss   |
  |    Git/PR metadata | three-way merge UI | snapshots & drift alerts/settings       |
  |    per-job history: select versions, unified/side-by-side diff, rollback+confirm  |
  |                                                                                  |
  |  Persistence: $JENKINS_HOME/plugins/pipeline-script-sync.xml                    |
  |    pending changes (+git metadata), devices(+scopes), enrollment code hash,       |
  |    history, history settings, drift alerts, last check time, drift interval       |
  +----------------------------------------------------------------------------------+
        ^                                  ^                              ^
        | device token (+ scope)           | admin Basic auth             | admin or item-scoped
        | (X-Script-Sync-Token)            | JENKINS_API_TOKEN env        | Basic auth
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
  +----------------------+     +-----------------------------+    +------------------------------+
  | cli/scriptsync.js    |     | vscode-extension/           |    | CI / pre-commit              |
  | cross-platform CLI   |     | thin child_process wrapper  |    | diff --check / drift --check |
  | init enroll pull push|     | Pull Push Diff DiffPreview  |    | validate / export / import   |
  | diff report watch    |     | Report Status               |    | exit 0 ok, 1 error, 2 found  |
  | git-review merge     |     +-----------------------------+    +------------------------------+
  | drift snapshot ...   |     config: .scriptsync.json, env/token file, lock + state
  +----------------------+
```

### End-to-end flows

1. **One-time device setup.** Admin opens **Manage Jenkins → Script Sync**, generates a one-time enrollment code, and runs `watcher/setup.ps1`. The wizard posts the code to `/script-sync-api/enroll`, receives a device token once, encrypts it with Windows DPAPI into `<config>.token`, and writes `config.json`. Existing 1.0.0 configs with `UserId` + `ApiTokenEnv` still work (legacy Basic auth).
2. **Local edit → review → apply.** `watcher.ps1` detects a local `.groovy` edit and calls `POST /report`. Jenkins creates/refreshes a `PendingChange` for review. Admin opens the dashboard change detail (side-by-side + unified diff) and clicks **Apply script to this job** (or API `POST /push`) or **Dismiss**. Push validates the script first; valid scripts are applied, pending changes reconciled, and a history version recorded. Errors show `VALIDATION_FAILED` and leave the change actionable.
3. **Jenkins-side edit → local pull.** If Jenkins changes first, the watcher detects the hash difference and calls `GET /pull`, then updates the local file (keeping its UTF-8 BOM). Watcher never silently overwrites a differing local edit.
4. **Conflict.** If both local and Jenkins scripts changed, the watcher marks a conflict and opens `code --diff` once per revision pair for manual resolution. It does not push automatically.
5. **Bulk export/import.** `export.ps1` pages through `GET /export`, writes all inline jobs as nested `.groovy` files plus `script-sync-export.json`, and reports non-inline jobs as `unsupported`. `import.ps1` walks a source folder, applies the manifest mapping (or derives job names from relative paths), optionally checks `-DryRun`, and sends each file to `POST /import`. Only existing inline jobs update by default; `-CreateMissing` creates missing jobs only inside existing folders with sandbox `true`.
6. **History and rollback.** Every successful push/import/rollback records a `ScriptVersion` (actor = authenticated admin). Report records only one `baseline` snapshot (`actor=system`) per job. Admin opens `/manage/script-sync/history/?job=<job>` to compare any two versions or a version vs current Jenkins script, and rolls back with confirmation + CSRF. Rollback validates, applies, reconciles pending changes, and records a new `rollback` version referencing the target. Retention settings (default 50 versions/job, 16 MiB total, 90 days) prune old versions.
7. **Security boundary.** Devices can only read/report (`jobs`, `status`, `pull`, `report`) within their job/folder scope; admin-only endpoints and the dashboard require `ADMINISTER`. Non-admin Jenkins users need item ACLs (`Item.READ` for read, `Item.CONFIGURE` for report/push/validate). Tokens/codes stored as SHA-256 hashes only; raw tokens never logged or written to plugin XML.
8. **Cross-platform CLI and VS Code (2.2.0).** `cli/scriptsync.js` (Node.js >= 18, zero dependencies) maps local files to jobs via `.scriptsync.json`. `pull`/`push`/`diff`/`report`/`validate`/`export`/`import`/`history`/`rollback`/`merge`/`drift`/`snapshot` work from any terminal; `watch` runs poll cycles under a workspace lock; `git-review` branches/commits/pushes and reports branch/commit/PR metadata. The optional VS Code extension wraps the same CLI and opens a side-by-side `vscode.diff` preview.
9. **Git/PR review.** Report payloads may include `branch`, `commitSha`, `pullRequestUrl`. Jenkins validates and stores them; the dashboard list/detail shows the branch, short commit, and PR link so teams can review through their existing Git/PR flow while non-Git teams keep the built-in dashboard.
10. **Scoped authorization.** Admins can attach comma-separated job/folder scopes when generating an enrollment code or edit them per device later (`folder` = folder and descendants, `folder/*` = direct children, `folder/**` = all descendants, glob `*`/`**`/`?`, blank/`*` = all jobs). Devices only see and report jobs inside their scope. Jenkins users without `ADMINISTER` get item-level access from Jenkins ACLs (`Item.READ`/`Item.CONFIGURE`).
11. **Web three-way merge.** When a pending change conflicts with a newer Jenkins script, the change detail shows base/local/remote conflicts from `GET /script-sync-api/merge?id=...`. Admins choose `local`, `remote`, `both`, or `base` per conflict; `POST /merge` validates and applies the merged result, records a history version with source `merge`, and reconciles the change.
12. **Snapshots and drift.** A periodic task and admin buttons/API scan inline jobs, compare the current hash with the latest version, and raise a deduplicated `DriftAlert` when someone edits a Jenkins job outside report/push/merge/import/rollback flows. First sight always records a `snapshot` baseline; `snapshot` also stores a new version when drift is present. Admin can acknowledge alerts and configure the interval (1–1440 minutes, default 15).
13. **CI integration and concurrency.** `POST /validate` checks a script without touching jobs; direct push accepts `baseHash` and returns `409 CONFLICT` with `currentHash` when stale. CLI `diff --check`, `drift --check`, `merge` preview, and push/merge conflicts exit `2`; watcher/CLI locks serialize cycles per workspace while the server-side base hash prevents cross-workspace overwrites.

---

## Repository layout

```
pipeline-script-sync/            # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync-4.1.0.hpi # Full configuration support
  pipeline-script-sync-2.3.0.hpi # Script synchronization
  pipeline-script-sync-2.1.0.hpi # Prebuilt 2.1.0 plugin artifact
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
cli/
  scriptsync.js                  # Cross-platform Node.js >= 18 CLI (zero dependencies, 3.0.0)
  bin/scriptsync                 # POSIX launcher
  bin/scriptsync.cmd             # Windows launcher
  scriptsync.config.example.json # Sample CLI config (env/token-file credentials)
  tests/scriptsync.test.js       # Node mock-server + helper tests
vscode-extension/
  package.json                   # Extension manifest/commands/settings (3.0.0)
  extension.js                   # Thin child_process wrapper around the CLI
  README.md                      # Extension setup/commands
build.ps1 / build.bat            # Build scripts for the plugin
docs/USAGE.md                    # English usage guide
CHANGELOG.md                     # Release history
LICENSE                          # MIT license
README.md                        # This guide (English)
```

---

## 1. Install the plugin on Jenkins

### Option A — Install the prebuilt artifact (no build required)

1. [Download the latest HPI](#download).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose the downloaded HPI and restart Jenkins if asked.
3. For an older installation, choose a [previous version](#download).
4. Requirements:
   - Jenkins **≥ 2.479.3**
   - Version 3.0.0 and later also requires `snakeyaml-api` 2.2-111.vc6598e30cc65 or later. The plugin depends on `workflow-job`, `workflow-cps`, and their Jenkins plugin dependencies. Jenkins normally resolves/installs them automatically from the Update Center when needed.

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

- `pipeline-script-sync/target/pipeline-script-sync-4.1.0.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync-4.1.0.hpi` — copied automatically by `build.ps1` / `build.bat`
- `dist/pipeline-script-sync-1.0.0.hpi`, `dist/pipeline-script-sync-2.0.0.hpi`, and `dist/pipeline-script-sync-2.1.0.hpi` are kept unchanged; the build never deletes older artifacts in `dist/`.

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

### 2.10 Cross-platform CLI (2.2.0)

`cli/scriptsync.js` is a zero-dependency Node.js (>= 18) CLI for macOS, Linux, and Windows. Use `node cli/scriptsync.js ...` directly or the wrappers `cli/bin/scriptsync` (POSIX) and `cli/bin/scriptsync.cmd` (Windows). Copy `cli/scriptsync.config.example.json` to `.scriptsync.json` (or pass `--config <path>` / set `SCRIPTSYNC_CONFIG`).

| Config field | Meaning |
|---|---|
| `jenkinsUrl` | Jenkins base URL including context path (for example `http://localhost:8080/jenkins`). |
| `userId` | Jenkins user for Basic auth (admin or item-scoped user). Optional for device-only usage. |
| `apiTokenEnv` | Environment variable name holding the Jenkins API token (default `JENKINS_API_TOKEN`). Never put the raw token in config. |
| `tokenEnv` / `tokenFile` | Device token source: environment variable name or separate token file (default `.scriptsync/token`, written `0600` where supported). |
| `stateDir` / `stateFile` | Where the CLI stores `state.json` (last-synced hashes) and `locks/` (default `.scriptsync`). |
| `jobs` | Map of local path → Jenkins job full name. Relative paths resolve from the config directory. |
| `pollIntervalMs` / `lockStaleMs` | `watch` poll interval (default 5000 ms) and lock expiry (default 300000 ms). |

Typical flow:

```bash
# One-time setup; credentials come from env or a device token file
node cli/scriptsync.js init --url http://localhost:8080/jenkins --user admin \
  --api-token-env JENKINS_API_TOKEN
node cli/scriptsync.js enroll --code ABCD-EFGH-... --device-name WORKSTATION-01

# Daily commands
node cli/scriptsync.js jobs
node cli/scriptsync.js status --job team/deploy
node cli/scriptsync.js pull --job team/deploy
node cli/scriptsync.js diff --job team/deploy          # unified diff; exits 2 when different
node cli/scriptsync.js push --job team/deploy          # sends optimistic baseHash
node cli/scriptsync.js report --job team/deploy --note "review me" \
  --branch feature/demo --commit-sha 0123456789abcdef --pr-url https://github.com/acme/repo/pull/42
node cli/scriptsync.js validate --job team/deploy
node cli/scriptsync.js history --job team/deploy
node cli/scriptsync.js rollback --version-id <id> --job team/deploy
node cli/scriptsync.js watch --once                     # or run continuously
```

- `init` writes the config without token fields (`--force` overwrites; `--jobs-file` loads a `jobs` mapping). Adding `--code`/`--device-name` enrolls immediately. `enroll` posts `{code, deviceName}` to `/enroll` and stores the returned token in `tokenFile` (`0600` on POSIX), never in config.
- `pull` writes mapped local files atomically and records their hashes. `push` sends `baseHash` from the state file (or `--base-hash`); if Jenkins changed since the hash was observed, the server returns `CONFLICT` (exit 2) and does not modify the job. `--no-base-hash` disables the check; `--skip-validation` is the admin override.
- `diff` prints a unified local → Jenkins diff and exits `2` when differences exist (`--json` for machine-readable output). File existence is not required: a missing local file diffs as empty.
- `report` sends local file content plus optional `--note`, `--branch`, `--commit-sha`, and `--pr-url` metadata.
- `watch` runs poll cycles: missing local file → pull; local untouched and Jenkins changed → pull; Jenkins untouched and local changed → push with `baseHash`; both sides changed → report local change for review. A directory lock `<stateDir>/locks/<name>.lock` serializes cycles and expires stale locks (`lockStaleMs`); `--once` runs one cycle, `--cycles N` limits loops, `--dry-run` reports planned actions without writing.
- `git-review` checks out/creates `--branch`, commits the mapped file with `--message`, optionally pushes (`--remote`, skip with `--no-push`), then reports the change with branch, commit SHA, and optional PR URL.
- `export` pages through `/export` (default `--limit 100`, or `--out <file>`) into `{jobs, totalInline, unsupported}`. `import` posts each job to `/import` (`--create-missing`, `--dry-run`, `--skip-validation`).
- `merge --id <changeId>` previews the server three-way merge and exits 2 when conflicts remain; `--resolve local,remote` (or `--apply` when auto-merge has zero conflicts) posts resolutions and applies.
- `drift` shows alerts and exits 2 when unacknowledged drift exists; `drift --check` runs a check and exits 2 when drift is found; `drift --ack <id>` (or `--ack` for all) acknowledges; `drift --interval <minutes>` updates the periodic check interval (1–1440). `snapshot` records snapshot versions for all inline jobs.
- Exit codes are stable for CI: `0` success, `1` request/usage/validation error, `2` drift/conflict/diff found. Errors are printed to stderr as `scriptsync: <message>`.
- Run the CLI tests with `node --test cli/tests/scriptsync.test.js` (spawns a local mock HTTP server; no Jenkins required).

### 2.11 VS Code extension (2.2.0)

`vscode-extension/` is a thin `child_process` wrapper around `cli/scriptsync.js` with no npm dependencies. Load it as an unpacked extension and configure `scriptSync.cliPath` (default `node`), `scriptSync.cliScript` (default `cli/scriptsync.js`), `scriptSync.configPath` (default `.scriptsync.json`), and optional `scriptSync.job`. Commands: **Script Sync: Pull**, **Push**, **Diff**, **Diff Preview** (`vscode.diff` between the mapped local file and the Jenkins script fetched to a temp file), **Report Change**, and **Status**. Push conflicts show a warning instead of overwriting.

### 2.12 Scoped devices, item-scoped users, Git metadata, merge, drift

- **Device scopes.** When generating an enrollment code in the dashboard (or via the enrollment API/UI), optionally enter comma-separated job/folder scopes; the dashboard device table shows the scope and lets admins edit it later. Patterns: blank or `*` = all jobs; `folder` = exact job or any descendant; `folder/*` = direct children; `folder/**` = all descendants; glob `*` (one segment), `**` (any), `?`. Limits: 64 patterns, 256 chars each, `/` separators only. Out-of-scope `status`/`pull` returns `403 FORBIDDEN`, out-of-scope jobs are omitted from `/jobs`, and out-of-scope `report` returns `FORBIDDEN`.
- **Item-scoped Jenkins users.** Users without `ADMINISTER` can call read endpoints (`jobs`, `status`, `pull`) when Jenkins item ACLs grant `Item.READ` on the job, and `report`, `push`, and `validate` (with `jobFullName`) when `Item.CONFIGURE` is granted. Global operations stay admin-only.
- **Git/PR metadata.** `POST /report` accepts `branch` (<= 200 chars, no control chars), `commitSha` (7–64 hex chars), and `pullRequestUrl` (http(s), <= 512 chars). Response and dashboard list/detail include them; the dashboard links the PR. Teams using Git can run `git-review` and approve/merge via their normal PR flow before pushing through Jenkins; non-Git teams keep the built-in dashboard.
- **Three-way merge.** `GET /script-sync-api/merge?id=<changeId>` returns `base` (`oldScript`), `local` (`proposedScript`), current `remote` script data, `conflicts` with `index`, `baseStartLine`, `baseEndLine`, `base`/`local`/`remote` line arrays, `conflictCount`, `merged`, and hashes. The change detail page shows this section when base differs from remote; admins choose a resolution per conflict and submit **Resolve and apply**. `POST /script-sync-api/merge` with `{id, resolutions}` where each resolution is `local`, `remote`, `both`, or `base` validates and applies the result, records history source `merge`, and reconciles pending changes. If the merged script equals the current Jenkins script, the change is marked `APPLIED` and the response is `UNCHANGED`.
- **Snapshots and drift.** The dashboard **Snapshots and drift** section shows unacknowledged alert count, last check time, interval setting (1–1440 minutes, default 15), **Check drift now**, **Snapshot now**, and alert rows with **Acknowledge**. `GET /script-sync-api/drift` returns status and alerts; `POST /script-sync-api/drift` accepts `{action: "check|snapshot|ack|settings", alertId?, intervalMinutes?}`. First sight records a snapshot baseline; later Jenkins-side edits that differ from the latest history version create alerts (deduplicated per job + actual hash until acknowledged, capped at 500) and, with `snapshot`, a new snapshot version.
- **CI.** `POST /script-sync-api/validate` with `{script, jobFullName?}` validates without touching jobs (admin, or item-scoped user with `CONFIGURE` and `jobFullName`). Direct push accepts `baseHash`; a stale value returns `409 CONFLICT` with `currentHash` and `expectedBaseHash` and leaves the job untouched. CLI `diff --check`, `diff`, `drift`, `drift --check`, and merge conflicts exit 2.

---

## 3. Review workflow on Jenkins

1. Edit `deploy.groovy` in `WatchFolder` → the watcher prints `[report]` → Jenkins shows a red banner (to admins): *"N local pipeline script change(s) awaiting review"*.
2. Open **Manage Jenkins → Script Sync**. Each row shows the job, status (`PENDING` / `STALE` / `APPLIED` / `DISMISSED`), reporter, formatted time, local file and a **View diff** link. You can filter by status and prune expired terminal entries.
3. Click **View diff** to inspect the side-by-side diff and unified diff, then click **Apply script to this job** or **Dismiss**. Both actions require confirmation, use a CSRF crumb, and show the result (`APPLIED`, `STALE`, `NOT_ACTIONABLE`, `VALIDATION_FAILED`, `ERROR`, `DISMISSED`, ...) on the page.
4. **Push is rejected safely (`STALE`)** if the Jenkins script changed after the change was reported — the diff is recomputed against the latest script so neither side silently loses changes.
5. **Validation runs before apply.** Invalid Groovy/CPS or Declarative scripts return `422 VALIDATION_FAILED` with line/column details, stay actionable, and are not recorded in history. Admins can tick **Skip script validation (admin override)** on the change detail when they intentionally need to bypass validation.
6. Successful pushes record a `ScriptVersion` (`actor` = authenticated admin) and reconcile pending changes; the dashboard's **Version history** section links each job to `/manage/script-sync/history/?job=<job>` for diffs and rollback.
7. Action buttons are hidden once a change is terminal (`APPLIED` / `DISMISSED`). Jobs with actionable changes show a **Script Sync (n)** action link next to the job name.

> **Sandbox note:** Pushing a script keeps the target job's existing `CpsFlowDefinition` sandbox setting. If a job is configured as non-sandboxed (trusted), pushing a script means that script will run without sandbox on the next build. Restrict `ADMINISTER` and API tokens carefully and review diffs before pushing.

---

## 4. REST API

Base path: `/script-sync-api`

Two credential types are accepted:

- **Admin:** Jenkins session or HTTP Basic auth with a Jenkins user and API token holding `ADMINISTER`. Admin requests can reach every endpoint (including `export`, `import`, `history`, `rollback`, `merge`, `drift`, `validate`, and device scope management).
- **Item-scoped Jenkins user (2.2.0):** HTTP Basic/session with a user who lacks `ADMINISTER` but has Jenkins item ACLs. `Item.READ` allows `jobs`, `status`, and `pull` for that job; `Item.CONFIGURE` allows `report`, `push`, and `validate` (validation requires `jobFullName` for non-admins). Everything else returns `403 FORBIDDEN`.
- **Device token:** `X-Script-Sync-Token: pss_...` header returned once by `/script-sync-api/enroll`. Device tokens can only call `GET /jobs`, `GET /status`, `GET /pull`, and `POST /report`, restricted to their job/folder scope (blank scope = all jobs); all other endpoints (`push`, `dismiss`, `revoke`, `export`, `import`, `history`, `rollback`, `merge`, `drift`, `validate`, `device/scope`) return `403 FORBIDDEN`.

`POST /script-sync-api/enroll` is unauthenticated by design; the one-time enrollment code is the credential. No other endpoint accepts anonymous access; requests with neither an admin session/Basic auth nor a valid device header keep Jenkins's `403` response. Admin authentication wins when both are present.

| Endpoint | Method | Auth | Body / Query | Response |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Admin, item-scoped (`READ` filtered), or scoped device | – | List of pipeline jobs with `scriptHash`, `definitionType`, `actionableChanges`, and actionable `pendingChanges` count; device responses also include `scope` |
| `/script-sync-api/status?job=X` | GET | Admin, item-scoped (`READ`), or scoped device | `job` | Hash, `definitionType`, actionable change count, and `actionableChanges` for one job |
| `/script-sync-api/pull?job=X` | GET | Admin, item-scoped (`READ`), or scoped device | `job` | Current inline script of the job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | Admin, item-scoped (`CONFIGURE`), or scoped device | JSON `{jobFullName, script, localPath?, note?, branch?, commitSha?, pullRequestUrl?}` | `REPORTED` or `UNCHANGED` + unified diff and Git metadata; device reports set `reportedBy` to `device:<name>` |
| `/script-sync-api/enroll` | POST | One-time code (with scopes chosen by the admin when generating the code) | JSON `{code, deviceName}` | `200 ENROLLED` with `deviceId`, `deviceName`, `token`, `createdAt`, `scopes`; the token is shown once |
| `/script-sync-api/revoke` | POST | Admin only | JSON `{deviceId}` | `REVOKED` with `alreadyRevoked`, or `404 DEVICE_NOT_FOUND` |
| `/script-sync-api/push` | POST | Admin or item-scoped (`CONFIGURE`) | JSON `{id}` or `{jobFullName, script, baseHash?}`, optional `?skipValidation=true` | `APPLIED`, `STALE`, `UNCHANGED`, `409 CONFLICT` (`currentHash`, `expectedBaseHash`) when `baseHash` is stale, or an error status (`422 VALIDATION_FAILED`); device tokens get `403 FORBIDDEN` |
| `/script-sync-api/dismiss` | POST | Admin only | JSON `{id}` | `DISMISSED`; device tokens get `403 FORBIDDEN` |
| `/script-sync-api/export` | GET | Admin only | `limit=1..100`, `cursor` | Paged inline job scripts (`jobs`, `nextCursor`, `totalInline`, `unsupported`) |
| `/script-sync-api/import` | POST | Admin only | JSON `{jobFullName, script, createMissing?, dryRun?}`, optional `?skipValidation=true` | `DRY_RUN`, `APPLIED`, `UNCHANGED`, `SKIPPED`, `UNSUPPORTED` (`409`), `VALIDATION_FAILED` (`422`) |
| `/script-sync-api/history?job=X` | GET | Admin only | query `job` | Job metadata and retained version metadata (no script bodies) |
| `/script-sync-api/rollback` | POST | Admin only | JSON `{versionId, jobFullName}`, optional `?skipValidation=true` | `APPLIED` (new `rollback` version), `UNCHANGED`, or error status |
| `/script-sync-api/validate` | POST | Admin or item-scoped (`CONFIGURE` with `jobFullName`) | JSON `{script, jobFullName?}` | `{status, valid, declarative, errors}`; `422 VALIDATION_FAILED` or `403 FORBIDDEN`; never touches jobs |
| `/script-sync-api/merge?id=X` | GET | Admin only | query `id` | Three-way preview: `baseHash`, `localHash`, `remoteHash`, `baseMatchesRemote`, `localMatchesRemote`, `conflictCount`, `conflicts` (`index`, line ranges, `base`/`local`/`remote` lines), `merged`, `mergedHash` |
| `/script-sync-api/merge` | POST | Admin only | JSON `{id, resolutions}`, optional `?skipValidation=true` | `APPLIED` (history source `merge`), `UNCHANGED` (merged equals remote, change marked `APPLIED`), `409 NOT_ACTIONABLE`, `422 VALIDATION_FAILED`, or error status |
| `/script-sync-api/drift` | GET | Admin only | – | `{status, lastCheckedAt, intervalMinutes, unacknowledged, alerts[]}` |
| `/script-sync-api/drift` | POST | Admin only | JSON `{action, alertId?, intervalMinutes?}` where `action` is `check`, `snapshot`, `ack`, or `settings` | check/snapshot: `{status, checkedAt, jobCount, driftCount, snapshotCount, snapshot, drifts[], snapshottedJobs[], modified}`; ack: `ACKNOWLEDGED`; settings: `{status, driftCheckIntervalMinutes}` |
| `/script-sync-api/device/scope` (also `/deviceScope`) | POST | Admin only | JSON `{deviceId, scopes}` (string comma-separated or array; blank = all jobs) | Updated device scope or `404 DEVICE_NOT_FOUND` / `400 BAD_REQUEST` |

Notes:

- Mutating API endpoints accept only **POST** with `Content-Type: application/json`; other content types return `415` and GET requests are rejected. Bodies are limited to 2 MB (`413 TOO_LARGE`); scripts are limited to 1 MB and must not be blank.
- Response status codes: `400 BAD_REQUEST`, `401 UNAUTHORIZED` (bad/revoked device token) or `INVALID_CODE`, `403 FORBIDDEN` (out-of-scope device, missing item permission, or admin-only endpoint), `404 JOB_NOT_FOUND` / `NOT_FOUND` / `DEVICE_NOT_FOUND`, `409` for `NOT_ACTIONABLE` / `UNSUPPORTED` / `LIMIT_REACHED` / `DEVICE_LIMIT_REACHED` / `CONFLICT` (stale `baseHash`), `413 TOO_LARGE`, `422 VALIDATION_FAILED`, and `429 TOO_MANY_ATTEMPTS` for enrollment throttling (with `Retry-After`). Persistence/processing failures return `500 ERROR`.
- Report Git metadata validation: `branch` <= 200 chars without control characters; `commitSha` 7–64 hex chars; `pullRequestUrl` an http(s) URL <= 512 chars without whitespace/control characters. Invalid metadata returns `400 BAD_REQUEST`.
- Scope patterns (`ScopeMatcher`): blank or `*` = all jobs; exact job or folder (folder matches descendants); `folder/*` direct children; `folder/**` all descendants; glob `*` (single segment), `**` (any), `?`. Max 64 patterns, 256 chars each; `/` only, no empty segments or control characters.
- Enrollment codes are normalized by trimming, removing dashes/whitespace, and uppercasing; they must be 32 Crockford Base32 characters (`^[0-9A-HJKMNP-TV-Z]{32}$`), expire after 15 minutes, and are single-use. Ten failed enrollment attempts within 60 seconds trigger `429` with `Retry-After`.
- Only SHA-256 hashes of device tokens and enrollment codes are stored in Jenkins. Device tokens start with `pss_` (47 characters, 256 bits) and are returned only by `/enroll` with `Cache-Control: no-store`.
- `scriptHash` is SHA-256 lowercase hex over UTF-8 bytes, matching the PowerShell watcher for non-ASCII text and CRLF/LF content. `localPath` and `note` are truncated to configured metadata limits.
- The API is exempt from Jenkins browser CSRF crumbs because it authenticates every request itself and mutating endpoints accept JSON only. Dashboard forms (`generateCode`, `revokeDevice`, `saveDeviceScope`, `prune`, `push`, `dismiss`, `resolveMerge`, `acknowledgeDrift`, `driftCheck`, `snapshot`, `saveDriftSettings`, `saveHistorySettings`, `rollback`) keep CSRF crumbs.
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

Combined with `code --diff` launched by the watcher during conflicts (or the 2.3.0 **Script Sync: Diff Preview** command from `vscode-extension/`, which opens `vscode.diff` between the local file and Jenkins), this gives an editing experience close to editing the Pipeline script directly in VS Code. The 2.3.0 extension also exposes Pull, Push, Diff, Report Change, and Status commands backed by `cli/scriptsync.js`; loading it in a real VS Code host remains a manual verification step (see [docs/USAGE.md](docs/USAGE.md)).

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
| `scriptsync: config not found` | Run `scriptsync init --url ...` or pass `--config <path>` / set `SCRIPTSYNC_CONFIG`. |
| CLI `push` returns `CONFLICT` (exit 2) | Jenkins changed after the CLI last observed `baseHash`. Run `pull`/`diff`/`merge`, reconcile, then push again; `--base-hash` overrides explicitly, `--no-base-hash` disables the check. |
| CLI `watch --once` returns `LOCKED` | Another CLI/watcher cycle holds `<stateDir>/locks/<name>.lock`. Wait or raise `lockStaleMs`; stale locks (including dead local PIDs) are expired automatically. |
| CLI returns exit 2 in CI | Expected when `diff`/`diff --check` found differences, `drift`/`drift --check` found drift, or `push`/`import`/`merge` reported a conflict. Exit 1 means a request/usage/validation error. |
| Device gets `403 FORBIDDEN` on a job | The device scope does not match the job. Edit the scope in the dashboard device table or regenerate an enrollment code with the right patterns; blank scope means all jobs. |
| Non-admin user gets `403 FORBIDDEN` | Grant `Item.READ` (read/pull) or `Item.CONFIGURE` (report/push/validate) on the job/folder via Jenkins matrix/role authorization; admin-only endpoints still require `ADMINISTER`. |
| Merge preview shows conflicts but apply fails | Provide exactly one resolution per conflict (`--resolve local,remote,...` or dashboard radio per conflict); `422 VALIDATION_FAILED` returns errors without applying. |
| Drift alert appeared after editing a job in Jenkins UI | Expected: edits outside report/push/import/rollback/merge are flagged. Review the job, acknowledge the alert, and use `snapshot`/history to keep the baseline current. |
| VS Code commands fail with "CLI not found" | Set `scriptSync.cliScript` (or `scriptSync.cliPath` to a wrapper) relative to the workspace folder; the extension delegates to `node cli/scriptsync.js`. |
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
- `ScopeMatcher` — job/folder scope parsing, validation, matching and display for devices/enrollment codes; `SyncPermissions` — item `Item.READ`/`Item.CONFIGURE` checks for non-admin Jenkins users and scope checks for devices.
- `MergeService` — line-based diff3 three-way merge with conflict blocks and `local|remote|both|base` rendering.
- `DriftAlert` + periodic work — persisted drift alerts and interval-driven snapshot/drift scanning of inline jobs.
- `SyncService` — business logic: actor-aware report (with Git metadata), scoped push/pushScript/dismiss, export/import, history/rollback/history settings, merge preview/resolve, validate, drift check/ack/settings/snapshot, serialized mutations, validation, audit logs, SHA-256 conflict hashes and optimistic `baseHash` checks.
- `ScriptSyncApi` — REST `UnprotectedRootAction` mounted at `/script-sync-api/*`; admin/item-scoped/device auth, endpoint capabilities (device only scoped `jobs/status/pull/report`), POST-only mutations and JSON/size validation, `enroll`, `revoke`, `device/scope`, `export`, `import`, `history`, `rollback`, `validate`, `merge`, `drift`, and status-to-HTTP mapping (`409`/`422`/`500`/...).
- `ScriptValidator` — Groovy/CPS compile and Declarative Pipeline validation (fail-closed when `pipeline-model-definition` is absent).
- `ScriptVersion` — persisted per-job history entry (revision, source, actor, hashes, validation-skipped flag, rollback link).
- `SyncDashboard` — `ManagementLink` page at `/manage/script-sync/` with device enrollment (scopes), one-time code page, device table/revoke/scope edit, filters, prune, detail diff + Git metadata + three-way merge resolution, push/dismiss actions, snapshots & drift section, version history/settings, and per-job history page with diffs and rollback.
- `SyncBannerDecorator` — admin-only `PageDecorator` that renders the pending-changes banner on every page.
- `SyncActionFactory` + `SyncBadgeAction` — per-job **Script Sync (n)** link counting actionable changes only.
- `watcher/setup.ps1` — interactive Windows enrollment wizard (DPAPI token, config backup, connection test).
- `watcher/watcher.ps1` — `FileSystemWatcher` + persisted two-way sync state machine (report/pull/conflict/dismiss) with device-token or legacy Basic auth, recursive mapping, and safe first run.
- `watcher/export.ps1` / `watcher/import.ps1` / `watcher/script-sync-cli.ps1` — admin export/import CLI for inline scripts (safe path encoding, manifest, dry-run, backups, validation override).
- `cli/scriptsync.js` + `cli/bin/*` + `cli/tests/scriptsync.test.js` — cross-platform Node.js CLI (config/token/lock/state/diff helpers, all commands, mock HTTP server tests).
- `vscode-extension/` — thin VS Code command wrapper delegating to the CLI (`vscode.diff` preview).
- `build.ps1` / `build.bat` — one-command build producing versioned `.hpi` files in `target/` and `dist/`.

---

## 8. Verification status (3.0.0)

Automated checks run for this release: full Maven test suite (146 tests run, 0 failures/errors, 1 pre-existing skip), Node CLI mock-server suite (`node --test cli/tests/scriptsync.test.js`, 12 tests), `node --check` for the CLI and VS Code extension, and PowerShell parse/simulation harness for the existing `watcher/` scripts.

Additional JenkinsRule checks cover configuration transfer, XML-backed parameters, trigger and build settings, rollback and the dashboard preview/apply flow. Real cross-controller migration with third-party parameter plugins remains unverified.

Manual checks that **have not** been executed on a real Jenkins/Windows/VS Code environment remain explicitly pending: Phase A Task 29 (Windows PowerShell 5.1 + `mvn hpi:run` device onboarding wizard), Phase B Task 17 (real Jenkins manual checklist), and Phase C manual checks (real Jenkins scope/item-ACL flows, periodic drift task, merge UI in a browser, VS Code extension commands inside a real VS Code host, real Windows/macOS/Linux CLI execution against Jenkins). See [`docs/USAGE.md`](docs/USAGE.md) for the pending list.
