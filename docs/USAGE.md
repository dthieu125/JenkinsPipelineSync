# Pipeline Script Sync user guide

Use Pipeline Script Sync to edit a Jenkins Pipeline in your own editor, send a change for review, and recover an earlier version. Administrators can also move a whole job to another Jenkins controller with a YAML file.

## Contents

**[PowerShell quick start](#quick-start) · [Export to a Jenkins agent](#agent-export)**

[1. Concepts and permissions](#basics) · [2. Installation](#install) · [3. Practice job](#practice) · [4. Windows](#windows) · [5. CLI](#cli) · [6. Review](#review) · [7. VS Code](#editor) · [8. Git](#git-review) · [9. Validation and CI](#ci) · [10. History and drift](#history) · [11. Script migration](#scripts) · [12. Full job YAML](#config-as-code) · [13. Batch operations](#batch) · [14. API](#api) · [15. Troubleshooting](#help)

### Choose your path

**Prefer a manual setup?** Start with [installation](#install) and [one practice job](#practice). Use either [Windows PowerShell](#windows) or the [cross-platform CLI](#cli) for your first edit. Both paths lead to [review in Jenkins](#review). You can stop there if you only need script sync.

- **Developer** — Get a [device code](#practice), edit with [PowerShell](#windows) or the [CLI](#cli), then try [VS Code](#editor) and [Git review](#git-review).
- **Reviewer** — [Compare proposals](#review), [validate the script](#ci) and [recover a previous version](#history).
- **Jenkins administrator** — [Install the plugin](#install), [scope devices](#practice), [monitor drift](#history) and [migrate jobs](#config-as-code).
- **CI maintainer** — Set up [API credentials and checks](#ci), then use [batch backups](#batch) or the [REST API](#api).

### Find a task

| I want to… | Go to |
|---|---|
| Choose a client or understand permissions | [How the pieces fit together](#basics) |
| Compare two scripts or fix a conflict | [Review and merge](#review) |
| Work from the editor or attach an issue and commit | [VS Code](#editor) · [Git review](#git-review) |
| Catch mistakes before applying a script | [Validation and CI](#ci) |
| Recover an earlier script or detect unexpected edits | [History, snapshots and drift](#history) |
| Move only Groovy scripts in bulk | [Script export and import](#scripts) |
| Copy parameters, triggers, permissions and the Pipeline definition | [Full job configuration](#config-as-code) |
| Back up a folder or restore multiple jobs | [Batch backup and restore](#batch) |
| Automate a workflow or diagnose a failure | [REST API](#api) · [Troubleshooting](#help) |

<a id="quick-start"></a>

## Connect an existing job with PowerShell (4.1.0)

Use Windows PowerShell 5.1 or PowerShell 7 on Windows. On Linux use PowerShell 7 (`pwsh`). No Node.js or batch launchers are required for this workflow.

1. [Install the plugin](#install) and open **Test_App → Pipeline Sync → Download Sync Package**. Extract `Test_App.zip` in a private folder. Check the controller URL before providing credentials. Never run a script from a folder other people can modify.
2. Open PowerShell in the extracted directory and run `./setup.ps1`. In a Linux shell run `umask 077` then `pwsh ./setup.ps1`. Enter a parent directory like `S:\pipeline` or `/home/alex/pipeline`. The client adds the Jenkins folder structure and job name.
3. Enter your Jenkins user ID and [API token](#ci). Admin accounts receive the full configuration and default to **Auto** for script-only edits. To require review, run `./setup.ps1 -InitialMode Review` at step 2. Other accounts start in Review mode and receive the inline script. Use `-ScriptOnly` if you only want the inline script.
4. Open the generated job folder. Run `./sync.ps1` in PowerShell or `pwsh ./sync.ps1` on Linux. Leave the window open. Visit **Home → Pipeline Sync → Refresh** and check for **Online** and **Synced**.
5. On a test job, edit the echo message and save. In Auto mode check **Manage Jenkins → Script Sync → Applied → View diff**. In Review mode a reviewer with Job/Configure can select **Apply script to this job** on the job's Pipeline Sync page. Admins can also open **View diff** from **Manage Jenkins → Script Sync** to apply or dismiss the proposal. Verify the saved script before running your test build.

Use HTTPS outside localhost. Windows stores the credential with DPAPI under `%LOCALAPPDATA%\PipelineSync`. Linux stores connection metadata under `~/.local/share/PipelineSync` and prompts for the API token once per account and controller at each start. Never commit credentials or complete working folders.

**Upgrading from 4.0.0** — Stop the old watcher, save your local edits, and extract the new ZIP into a fresh location. Use a new parent directory to avoid overwriting an earlier setup. After verifying the new folder, disconnect the old one. Existing 4.0.0 launchers keep their previous behavior.

### What gets exported?

| File | Purpose |
|---|---|
| `Jenkinsfile` | The inline Pipeline. SCM jobs keep the actual Jenkinsfile in Git. |
| `parameters.yaml` | The build form. Preserve any third-party XML entries. |
| `config.yaml` | The rest of the job, including triggers and the Pipeline definition. |
| `.sync\` | Client, baseline, lock, preview and conflict files. Leave this directory alone. |

An SCM job requires full configuration access. The client copies its repository settings. It does not check out source code. Generated branches and unsupported XML may block setup. Keep local copies private because exports can contain sensitive settings. Back up the job before a configuration change.

### One script per directory

Run the commands below from PowerShell. From Bash, prefix each command with `pwsh`.

| Command | What it does |
|---|---|
| `./sync.ps1` | Watch one job until Ctrl+C. |
| `./sync.ps1 -All` | Watch all registered job folders below this directory. Restart to include newly added jobs. |
| `./sync.ps1 -Once` | Run one comparison and exit. |
| `./sync.ps1 -All -Status` | Print the last saved states for the folder tree. |
| `./sync.ps1 -Settings` | Choose Review, Auto or Download for this job. |
| `./sync.ps1 -Review` | Preview full job changes. Type APPLY to confirm. |
| `./sync.ps1 -Resolve` | Compare competing edits and recover from a conflict. |

Stop the watcher before changing modes, reviewing YAML or resolving a conflict. Each launcher skips folders already locked by another watcher. A grouped run checks folders in sequence and sends status updates together. It waits 15 seconds between cycles. A slow controller can lengthen that interval. After network failures the client retries. A missing local file never requests deletion of the job.

- **Review** is the default for non-admin users. Script-only edits go to the Jenkins review queue. For edits involving YAML, inspect `.sync\preview.diff`, then use `./sync.ps1 -Review`. This is a local admin confirmation, separate from the script review queue. Check the controller, target, triggers and permissions before typing `APPLY`. Restart sync afterward.
- **Auto** writes script-only changes directly with a baseline check and requires Configure permission. Changes involving YAML still require manual confirmation. Use Auto only on trusted folders.
- **Download** updates clean files from Jenkins and preserves local edits as conflicts. It sends connection status but never submits edits.

### When both sides changed

Save a private copy of your work. Stop the watcher. Run `./sync.ps1 -Settings` and select `Review`. Run `./sync.ps1 -Resolve`. The client writes the server versions to `.sync\remote-*` and opens comparisons if the VS Code `code` command is available. Merge the desired content into the ordinary job files. Type `REBASE` to accept the displayed server revision as the comparison point. Restart sync and review the remaining changes. If the definition changed between inline and SCM, keep your backup and set up a fresh folder.

### Manage connections

**Home → Pipeline Sync** shows one row per job, computer, owner and folder. Filter by name, path, connection or last reported state. Counts reflect the filtered list. Device counts use computer names. Select a job to see its own linked folders. Only the owner and administrators see the full local path and the **Disconnect** button. Other users need Read access to the job.

**Online** means a heartbeat arrived within 30 seconds. **Unstable** means 30–90 seconds. **Offline** means older or registered but inactive. Click **Refresh** for a new snapshot. An offline folder can show **Synced** from an earlier run.

**Disconnect** removes a registration. The client skips it on the next check. An in-flight request may still complete. Local files and the API token remain. Revoke the token in Jenkins if the machine is lost or retired. To start over, stop the client, disconnect, preserve local edits and use setup in a fresh root.

<a id="agent-export"></a>

### Export to a Jenkins agent

An administrator can open **Job → Pipeline Sync → Export Jenkinsfile**, choose an existing trusted agent and select **Enable export**. Jenkins sends the inline script over the existing agent connection. Only the Jenkinsfile is exported. No job configuration, API token or local client is required. The built-in controller and SCM jobs are excluded.

The destination is shown under the agent's remote root. Jenkins tries immediately, then checks for server changes about once a minute. An offline agent receives the latest revision when it reconnects. Treat the file as a disposable copy. Editing it cannot update Jenkins. **Stop export and keep file** disables updates. Old copies remain on disk after stopping or switching nodes. On **Home → Pipeline Sync**, administrators can check the **Agent exports** table.

[Back to contents](#contents)

<a id="basics"></a>

## 1. How the pieces fit together

A **controller** is the Jenkins server you open in a browser. A **job** stores its configuration. A **build** is one run of that job. Changing a script changes what a future build will run. You can check the saved script without running a build.

Open the job and look under **Configure → Pipeline → Definition**.

| Definition | Where the code lives | What to edit |
|---|---|---|
| **Pipeline script** (inline) | In Jenkins | Sync a local `.groovy` file. Use full configuration mode for job settings. |
| **Pipeline script from SCM** | A repository such as Git | Edit the Jenkinsfile in that repository. Full configuration mode can move the job's SCM settings and Jenkinsfile path. |
| Branch generated by a multibranch project | Controlled by its parent and repository | Manage the branch source and Jenkinsfile upstream. Use a standalone job for the exercises below. |

A **pull** copies Jenkins code to your computer. A **report** sends your local proposal for review. A **push** writes to Jenkins. A **diff** shows what changed. The **baseline** is the last version the client remembers syncing. It uses a hash, a fingerprint of the text, to detect edits on each side.

### Choose one client per working folder

| Tool | Best use | What happens when you save |
|---|---|---|
| [Windows watcher](../watcher/watcher.ps1) | Windows PowerShell 5.1, review before applying | Reports local edits. It never pushes to Jenkins. |
| [Node.js CLI](../cli/scriptsync.js) | Windows, macOS, Linux and CI, Node.js 18+ | Manual commands do nothing until you run them. **CLI watch can push automatically** with a write-capable account. |
| [VS Code extension](../vscode-extension/) | Side-by-side previews and manual commands | Uses the Node CLI. Saving alone does not submit anything. |
| Jenkins dashboard | Admin review, devices, history, migration | Lets the admin choose when to apply a change. No desktop tool is required for full job YAML. |

The HPI installs the server component. Get the matching client files from the same source revision. Installing a new HPI does not update files on your laptop.

### Who can do what?

| Identity | Access |
|---|---|
| Enrolled device | List, read and report scripts within its scope. Cannot push, validate, dismiss or manage jobs. |
| Jenkins user with job **Read** | List and read visible jobs, including their inline scripts. |
| Jenkins user with job **Configure** | Report, validate and push for that job. Include the full job name when validating. |
| Jenkins administrator | Manage devices and reviews, dismiss, merge, export, import, inspect history, roll back and use full configuration mode. |

Use the least access needed. A device token can read script contents, so scope it to the practice job. Use HTTPS for remote Jenkins. Keep tokens, setup codes, state files, exported jobs and backups out of public repositories, screenshots and shared folders.

<a id="install"></a>

## 2. Install and verify the plugin

An administrator does this once per controller. Developers who already have a working **Script Sync** installation can go to the [practice job](#practice).

1. Check **Manage Jenkins → System Information** for the Jenkins and Java versions. This source build targets **Jenkins 2.479.3 or later** and **Java 17 or later**. Use a Java version supported by your Jenkins installation.
2. Choose a build. The [README Download section](../README.md#download) tracks published releases. **The PowerShell-only package and agent export require 4.1.0.** Full configuration is available from 3.0.0. Use `dist/pipeline-script-sync-4.1.0.hpi` when available, or build the matching source below. A 2.3.0 installation supports script sync but has no full-job editor.
3. In **Manage Jenkins → Plugins**, install or update the Pipeline plugins, including **Pipeline: Job** and **Pipeline: Groovy**. For 3.0.0 and later, ensure **SnakeYAML API** (`snakeyaml-api`) is at least `2.2-111.vc6598e30cc65`. Install **Pipeline: Declarative** for Declarative validation. Resolve any further dependencies Jenkins reports.
4. Open **Plugins → Advanced settings → Deploy Plugin** (called **Upload Plugin** on some versions). Choose the versioned `.hpi`, upload it and restart Jenkins if requested. The source-code ZIP and the desktop scripts are not installable plugin files.
5. Check **Installed plugins** for **Pipeline Script Sync** and its version. Sign in as an administrator and open **Manage Jenkins → Script Sync**. You should see **Review changes** and **Device enrollment**. On 3.0.0 and later, look for **Full job configuration · Advanced**.

Before upgrading a shared controller, back up Jenkins, keep the previous HPI and test on a development controller. An older HPI alone cannot undo job changes or restore deleted data.

### Optional build from source

Use a JDK with `javac` and Maven 3.9+. From the repository root on Windows, run one of the build wrappers.

```powershell
java -version
mvn -version
.\build.ps1
```

You can also run `build.bat`. The wrapper places the versioned HPI in `dist/`. To build with Maven directly on any platform, run this from the root.

```sh
mvn -B -f pipeline-script-sync/pom.xml clean package
```

Look for `BUILD SUCCESS` and `pipeline-script-sync/target/pipeline-script-sync-4.1.0.hpi`. Maven alone does not copy the file to `dist/`. To start a disposable development Jenkins, run `mvn hpi:run` inside `pipeline-script-sync/`. Check the startup log for the URL, usually `http://localhost:8080/jenkins`. Stop it with **Ctrl+C**. Keep this instance local and separate from production.

<a id="practice"></a>

## 3. Create a practice job

Ask an administrator to create this job on a development controller. It needs no deployment credentials or build agent.

1. On the Jenkins home page, select **New Item**, enter `sync-demo`, select **Pipeline**, then **OK**.
2. Under **Pipeline**, choose **Pipeline script** and leave **Use Groovy Sandbox** enabled. Paste the script below and save.

```groovy
pipeline {
    agent none
    stages {
        stage('Hello') {
            steps {
                echo 'Hello from Jenkins'
            }
        }
    }
}
```

3. Optionally select **Build Now** and open **Console Output**. Expect `Hello from Jenkins`. If Declarative Pipeline is unavailable, ask the admin to install it before continuing with this example.
4. Record the **controller URL** and **job full name**. For a page at `https://ci.example.com/jenkins/job/team/job/sync-demo/`, use `https://ci.example.com/jenkins` and `team/sync-demo`. Omit the URL's `job/` segments. The examples below use a root job named `sync-demo`.

### Get a review-only device code

1. An admin opens **Manage Jenkins → Script Sync → Device enrollment**.
2. Enter `sync-demo` in **Job/folder scope** and choose **Generate enrollment code**. Leaving scope empty grants access to all jobs.
3. Share the code privately. It is shown once, expires after **15 minutes** and works once. Generating a replacement supersedes the previous outstanding code.
4. Choose **one** setup path below. Each additional client needs a fresh code. Use a recognizable device name, such as `alex-laptop-cli`.

| Scope | Jobs covered |
|---|---|
| `team/deploy` | That job, or its descendants if this is a folder |
| `team/*` | Direct children of `team` |
| `team/**` | All descendants of `team` |
| `team/app-?` | One character in place of `?` |
| Empty or `*` | All jobs |

Use forward slashes and match case. Separate patterns with commas or semicolons. Use up to 64 patterns of 256 characters each. An admin can edit the device's scope with **Save scope** or **Revoke** a lost device. Revocation stops future access. It cannot remove copies already downloaded.

<a id="windows"></a>

## 4. Standalone Windows watcher walkthrough with review on every edit

Start **Windows PowerShell 5.1** in the repository root. Keep the same terminal open for these commands. Use a new, private folder outside OneDrive and the Git checkout.

```powershell
$work = Join-Path $env:LOCALAPPDATA 'ScriptSyncDemo'
$files = Join-Path $work 'scripts'
$config = Join-Path $work 'watcher.json'
New-Item -ItemType Directory -Path $files -Force | Out-Null
New-Item -ItemType File -Path (Join-Path $files 'sync-demo.groovy') -Value '// Replace this practice file' -ErrorAction Stop
.\watcher\setup.ps1 -JenkinsUrl 'http://localhost:8080/jenkins' -WatchFolder $files -DeviceName 'alex-laptop' -Config $config
```

Replace the example URL with your controller URL. Paste the code into the masked prompt. If the file already exists, stop and check its contents. The wizard validates the paths, enrolls the device and writes the config and token. If script execution is restricted, follow your organization's policy for running reviewed PowerShell scripts.

**First pull for this exercise only.** The watcher discovers local files. The new file tells it which job to load. Use `-InitialPull` only because the practice file contains only a disposable comment. Empty files are skipped. This switch can replace local content in existing, previously unsynced files.

```powershell
.\watcher\watcher.ps1 -Config $config -InitialPull
```

1. Wait for `[pull]`. Open `sync-demo.groovy` under the folder printed by `$files`. Confirm it contains the Jenkins script.
2. Change only the message to `Hello from my laptop` and save. After a short delay, expect `[report]` and a change ID. The running job still uses the previous message.
3. Follow [review in Jenkins](#review). Leave the watcher running while the admin reviews it.
4. Stop with **Ctrl+C**. On later starts, use the ordinary command below.

```powershell
.\watcher\watcher.ps1 -Config $config
```

### Existing files and folders

The watcher scans `.groovy` files recursively. For example, `team/deploy.groovy` maps to `team/deploy`. To override it, stop the watcher and edit a copy of the generated config. Preserve the URL and token filename from setup.

```json
{
  "JenkinsUrl": "https://ci.example.com/jenkins",
  "WatchFolder": "C:\\work\\scripts",
  "TokenFile": "watcher.json.token",
  "JobMap": {
    "team/deploy.groovy": "Backend/Deploy-API"
  },
  "DebounceMs": 2000,
  "RescanSec": 30
}
```

Keys are relative to `WatchFolder`. The watcher tries the relative path with and without the extension before deriving the name. Use an explicit mapping for each exception. A file rename changes the mapping. Deleting or renaming a local file does not delete or rename a Jenkins job.

| What the watcher sees | What it does |
|---|---|
| First contact, contents match | Records the baseline (`[seed]`). |
| First contact, different contents | Reports the local text for review. Neither copy is overwritten by default. |
| First contact with `-InitialPull` | Pulls eligible files present at startup. A file added later follows normal first-contact rules. |
| Only local changed | Sends a proposal and waits for review. |
| Only Jenkins changed | Pulls the remote text after checking that local edits did not arrive during download. |
| Both changed | Keeps both versions and tries to open a VS Code diff once per revision pair. |
| Proposal dismissed | Keeps the local file and suppresses the same proposal until you edit it again. |
| Missing job or SCM definition | Skips it. The watcher never creates a job. |

The default save delay is 2,000 ms (range 1–600,000). The default rescan interval is 30 seconds (range 1–86,400). Restart after changing settings.

- `watcher.json.token` uses Windows DPAPI for the current user and machine. Re-enroll on a new machine. Keep token backups private.
- `watcher.json.state.json` records sync history for this client. Keep it across restarts. Losing it makes the next contact a first contact.
- The setup wizard asks before replacing a config. It backs up existing files and preserves supported mappings and timings. `-Force` skips the replacement prompt.
- Older configs may specify `UserId` and `ApiTokenEnv` instead of `TokenFile`. The latter takes precedence. `ApiTokenEnv` holds an environment variable **name**. Prefer an enrolled device for daily work.

See [the watcher sample](../watcher/config.sample.json). The Windows token file cannot be used by the Node CLI.


<a id="cli"></a>

## 5. Cross-platform walkthrough with Node.js

Use a private checkout outside cloud sync. Run `node --version` (18+) and `node cli/scriptsync.js help` from the repository root. No npm installation is required. Create a folder called `pipelines` and save this as `.scriptsync.json` in the root. Adjust the URL first.

```json
{
  "jenkinsUrl": "http://localhost:8080/jenkins",
  "tokenFile": ".scriptsync/token",
  "stateDir": ".scriptsync",
  "jobs": {
    "pipelines/sync-demo.groovy": "sync-demo"
  },
  "pollIntervalMs": 5000,
  "lockStaleMs": 300000
}
```

Each key under `jobs` is a local path. Its value is the full Jenkins job name. Mapped paths, token and state paths are relative to the config file. The CLI checks `--config PATH`, then the `SCRIPTSYNC_CONFIG` environment variable, then `.scriptsync.json`. Keep the config, token and state private. The Node token is a **plain-text secret**. Restrict file access on Windows as well as on Unix.

Alternatively, put just the contents of the `jobs` object (including its braces) into `jobs.json` and run `node cli/scriptsync.js init --url http://localhost:8080/jenkins --jobs-file jobs.json`. Avoid `--force` unless you intend to replace a config.

### Submit your first proposal

Replace `ONE_TIME_CODE` with a fresh [enrollment code](#practice). Use a private terminal because command history can record the code.

```sh
node cli/scriptsync.js enroll --code ONE_TIME_CODE --device-name alex-laptop-cli
node cli/scriptsync.js jobs
node cli/scriptsync.js status --job sync-demo
node cli/scriptsync.js pull --job sync-demo
```

Check that `jobs` includes `sync-demo`. Open `pipelines/sync-demo.groovy`, change the message to `Hello from my laptop`, and save it. Then run these commands separately.

```sh
node cli/scriptsync.js diff --job sync-demo
node cli/scriptsync.js report --job sync-demo --note "DEMO-42 Update greeting"
```

In this CLI diff, **minus** lines are local and **plus** lines are on Jenkins. Exit code **2** is expected when the texts differ. A report returns `REPORTED` with a change ID or `UNCHANGED` if the text already matches. Send the reviewer the ID and [continue to review](#review).

To inspect Jenkins without replacing the mapped file, use `pull --job sync-demo --stdout` or `pull --job sync-demo --out ../remote-copy.groovy`. Keep a copy of local work before using `pull --force`. Include `--job` to limit a command to one mapping.

### Understand automatic writes before using watch

```sh
node cli/scriptsync.js watch --once --dry-run
node cli/scriptsync.js watch --cycles 3 --interval-ms 5000 --dry-run
```

Check the planned actions. Removing `--dry-run` allows writes. Run `node cli/scriptsync.js watch` for continuous polling and press **Ctrl+C** to stop.

| Situation | Live CLI watch action |
|---|---|
| Local file missing | Downloads the Jenkins script. |
| Identical copies | Records the baseline. |
| Different copies without a baseline | Reports a conflict. Compare both files before choosing a version. |
| Only Jenkins changed | Updates the clean local file. |
| Only local changed | Attempts a **direct push**. A device token cannot do this. Use manual report or the Windows watcher for review. |
| Both changed | Reports a conflict and preserves the competing edits. |

A workspace lock prevents overlapping operations. `LOCKED` means a run skipped work. Check other processes before retrying. The default stale lock timeout is five minutes.

<a id="review"></a>

## 6. Review and merge in Jenkins

1. As an admin, open **Manage Jenkins → Script Sync → Review changes**. Check the dashboard banner or job badge for pending work. Filter by **Pending** or **Stale** and by job or folder.
2. Open **View diff** for the change ID. Check the reporter, job, note and Git metadata. Use the side-by-side view to compare lines or the unified diff to see nearby context. **Back to list** returns to the queue.
3. For the exercise, confirm that only the greeting changed. Choose **Apply script to this job** to save the script or **Dismiss** to reject it. Review code for credential use and external commands even if syntax validation passes.
4. After approval, open **Configure → Pipeline** and verify the saved text. Run the safe demo job and check **Console Output** for `Hello from my laptop`. A CLI user can now pull again and run diff. A clean diff exits with 0.

| Status | Next step |
|---|---|
| `PENDING` | Review the proposal. Jenkins still has the previous script. |
| `STALE` | Jenkins changed after submission. Compare all three versions. |
| `APPLIED` | Verify the result and refresh your local copy. |
| `DISMISSED` | The local edit remains. Revise it or back it up and restore the Jenkins version. |

**View diff** on an Applied entry compares its recorded before and after script hashes with retained history. If either revision has expired, the page explains that the comparison is unavailable.

Use **Prune** to clean up old completed reviews. Completed entries expire after seven days and the change list is bounded at 500 entries. Keep long-term context in Git or your issue tracker.

### Resolve a stale change

In **Three-way merge**, **base** is the original Jenkins text, **local** is the proposal and **remote** is today's Jenkins text. For each conflicting block, inspect both edits. **Use local** keeps the proposal, **Use remote** keeps Jenkins, and **Use both** inserts local followed by remote. Check for duplicate stages, braces and deployment steps. Review the entire result before **Resolve and apply**.

Admins can also use the [authenticated CLI](#ci). Replace `CHANGE_ID` with the actual ID.

```sh
node cli/scriptsync.js merge --config ../admin.json --id CHANGE_ID
```

A preview with conflicts exits with 2. For exactly two conflicts, `--resolve "local,remote"` applies the first local block and the second remote block. Use `--apply` for a conflict-free preview. Both actions write to Jenkins.

<a id="editor"></a>

## 7. Work in VS Code

1. Finish [CLI setup](#cli) and verify that `status` works in a terminal.
2. Locate [vscode-extension](../vscode-extension/). From the repository root, run `code --extensionDevelopmentPath=./vscode-extension .` with the VS Code command-line launcher to start an Extension Development Host. In that window, open the repository root containing your CLI config.
3. Open the mapped Groovy file. Press **Ctrl+Shift+P** (**Cmd+Shift+P** on macOS) and search for **Script Sync**. Confirm the target job when prompted.
4. Try **Status**, **Diff Preview** for a side-by-side comparison, or **Diff** for text output. Use **Pull** before editing and **Report Change** after saving. **Push** immediately updates Jenkins with sufficient permissions.

If the files live elsewhere, set `scriptSync.cliPath` to the Node executable, `scriptSync.cliScript` to the CLI script, and `scriptSync.configPath` to the config. Set `scriptSync.job` for a preferred job. Check **View → Output** for command errors. Use the Jenkins dashboard or CLI for full configuration YAML.

For syntax highlighting, select **Groovy** as the file language. Editor suggestions cannot guarantee that a Pipeline step exists on your controller. Check **Pipeline Syntax → Snippet Generator** on that Jenkins instance.

<a id="git-review"></a>

## 8. Link an issue, branch or pull request

For an existing commit, attach its details to the report. Replace the sample values with your own.

```sh
node cli/scriptsync.js report --job sync-demo --note "DEMO-42 Update greeting" --branch demo/DEMO-42 --commit-sha abc1234 --pr-url https://github.com/example/project/pull/42
```

To prepare a commit from the mapped file, first check `git status` and `git diff --cached`. Remove unrelated staged changes from the index before proceeding. The file must be inside the repository.

```sh
node cli/scriptsync.js git-review --job sync-demo --branch demo/DEMO-42 --message "DEMO-42 Update greeting" --no-push
```

This switches to or creates the branch, stages the file, commits staged changes and sends a Jenkins report. `--no-push` keeps the commit local. Omit it to push to `origin`, or choose a remote with `--remote`. A PR URL links an existing pull request. Create the PR in your Git hosting service. Merging that PR and applying the inline script in Jenkins are separate decisions.

<a id="ci"></a>

## 9. Validate scripts and run CI checks

### Sign in as a Jenkins user

Use a dedicated account with only the permissions required. In Jenkins, open your user profile, find **Security → API Token**, generate a named token and store it in a password manager or CI secret store.

Save the following example outside the checkout as `../admin.json`. Change the URL and user ID. For developer checks, use a separate account with job access. Keep `tokenFile` empty to avoid selecting a device token.

```json
{
  "jenkinsUrl": "https://ci.example.com/jenkins",
  "userId": "jenkins-admin",
  "apiTokenEnv": "JENKINS_API_TOKEN",
  "tokenFile": "",
  "stateDir": ".admin-state"
}
```

Supply the token through the named environment variable. In PowerShell, enter the API token in the password field.

```powershell
$env:JENKINS_API_TOKEN = (Get-Credential -UserName 'jenkins-admin' -Message 'Enter Jenkins API token').GetNetworkCredential().Password
```

For two controllers, create `../source.json` and `../target.json` with separate URLs, users, state directories and environment variable names. Use the same pattern to supply each token. Check `jobs --config ../target.json` before writing. Clear each variable when finished, for example `Remove-Item Env:JENKINS_API_TOKEN`.

### Validate before review

```sh
node cli/scriptsync.js validate --config ../admin.json --job sync-demo --file pipelines/sync-demo.groovy
```

Validation does not save or run the job. Read the error message, line and column when available. Correct the file and repeat. Declarative validation requires **Pipeline: Declarative** and fails if its validator is unavailable. A valid script can still fail at runtime because of missing agents, tools, credentials or steps. Reserve validation bypasses such as `--skip-validation` for exceptional admin recovery after independent review.

For direct writes, use a user config with a `jobs` mapping and a baseline established by pulling first. Run `node cli/scriptsync.js push --config ../admin.json --job sync-demo --file pipelines/sync-demo.groovy --base-hash HASH_FROM_ORIGINAL_PULL` only after reviewing the original revision. A fresh workspace can use the current server hash even if you never saw that version. Avoid `--no-base-hash`. On a conflict, fetch a separate copy and reconcile both edits.

### CI exit codes

With a mapped checkout, use `node cli/scriptsync.js diff --job sync-demo --check` to compare a tracked file with Jenkins. Run validation separately. Keep admin credentials away from untrusted pull requests.

| Exit | Meaning | CI response |
|---|---|---|
| 0 | Command completed normally | Inspect per-job results for skips. |
| 1 | Usage, authentication, validation or request error | Fail and read the error. |
| 2 | Difference, conflict or drift | Flag for human review. A plain diff can also return 2. |

Use a bounded watch run in CI. Check logs across all cycles for conflicts and skipped locks.

<a id="history"></a>

## 10. Recover scripts and monitor drift

**Script history** restores the inline code. For parameters, triggers or SCM settings, use [configuration rollback](#config-as-code). Both workflows require an administrator.

### Recover a script

In **Manage Jenkins → Script Sync**, open the job's version history. Compare the current script with the desired revision. Check the actor, date and source before choosing rollback. The CLI equivalents are below. The second command **writes immediately** after you replace `VERSION_ID`.

```sh
node cli/scriptsync.js history --config ../admin.json --job sync-demo
node cli/scriptsync.js rollback --config ../admin.json --job sync-demo --version-id VERSION_ID
```

A rollback that changes the script creates a new revision. Verify the saved script, then refresh local copies. In dashboard history settings, choose retention limits that fit your controller.

| Limit | Default | Allowed |
|---|---|---|
| Revisions per job | 50 | 1–500 |
| Age in days | 90 | 1–3,650 |
| Total script characters across history | 16 Mi characters | 1–64 Mi characters |

Older revisions can disappear when limits are reached. Keep an independent backup.

### Detect unexpected edits

**Drift** means an inline script differs from the recorded version, for example after someone edits it in the Jenkins UI. Start on a test controller because these checks cover all inline jobs.

1. Choose **Snapshot now** to record a known starting point. A first observation establishes a baseline.
2. Edit the practice greeting directly in Jenkins and save.
3. Choose **Check drift now**. Inspect the alert and compare the script with history. Repeated checks group unacknowledged alerts for the same job and hash.
4. Accept the change or roll it back. Acknowledge the alert after investigating. Acknowledgment alone leaves the script untouched.

```sh
node cli/scriptsync.js snapshot --config ../admin.json
node cli/scriptsync.js drift --config ../admin.json --check
node cli/scriptsync.js drift --config ../admin.json
node cli/scriptsync.js drift --config ../admin.json --ack ALERT_ID
```

Plain `drift` lists alerts and returns 2 for outstanding drift. `--check` runs a scan and can update history and alerts. Omitting the ID after `--ack` acknowledges **all** alerts. The periodic interval defaults to 15 minutes. Use `drift --config ../admin.json --interval 30` for 30 minutes (range 1–1,440).

<a id="scripts"></a>

## 11. Move inline scripts in bulk

Use this when the target jobs already have the right settings or you only need new basic inline jobs. Choose [full configuration](#config-as-code) to preserve parameter forms, triggers or SCM definitions. Set up [source and target credentials](#ci) first.

### Node CLI with JSON

```sh
node cli/scriptsync.js export --config ../source.json --out ../scripts.json --limit 50
node cli/scriptsync.js import --config ../target.json --file ../scripts.json --dry-run --create-missing
```

1. Inspect the exported jobs and unsupported count. The CLI follows pages. The limit controls page size (1–100, default 25). SCM scripts are outside this export.
2. Review **every** destination and script. Import accepts a single job object, an array, or an object containing `jobs`. Each job needs `jobFullName` and `script`. To try one job, use a separate file containing just that entry.
3. Create any required parent folders first. Without `--create-missing`, missing jobs are skipped. New jobs use the Groovy sandbox. Existing inline jobs keep their sandbox setting.
4. To write, repeat the import **without** `--dry-run`. Check each result and compare the target script. Existing SCM jobs are never converted to inline jobs by this operation.

### Windows PowerShell with a folder of files

Copy [config.admin.sample.json](../watcher/config.admin.sample.json) to private source and target configs. Set each URL, user and API token environment variable name. The PowerShell clients have their own config format.

```powershell
.\watcher\export.ps1 -Config ..\admin-ps.json -ExportFolder ..\exported
.\watcher\import.ps1 -Config ..\target-ps.json -SourceFolder ..\exported -DryRun -CreateMissing
```

Keep the entire folder tree with its `.groovy` files and `script-sync-export.json` manifest. Use a fresh directory for each export. Back up local edits before using `-Force`. Inspect the dry run, then remove `-DryRun` to write. Avoid `-SkipValidation`. Exit 0 means the operation completed normally. Exit 1 can indicate export collisions, errors or skipped jobs during a real import. Check individual results even after a dry run.

<a id="config-as-code"></a>

## 12. Move a full job with YAML (3.0.0)

**Admin exercise:** copy `sync-demo` to `Sandbox/sync-demo` on a development controller and give the copy a **Build with Parameters** form. YAML is a text file with indentation. Use spaces to align entries. Start with a real export so Jenkins keeps plugin-specific settings.

| Included in a job configuration | Prepare separately on the target |
|---|---|
| Description, parameter definitions, triggers, job permissions and other job XML | Users, groups, compatible plugins, agents and global settings |
| Inline script or SCM URL, branch and Jenkinsfile path | Git repository, Jenkinsfile contents, shared libraries and access |
| Credential references by ID | Actual credentials and permissions to use them |

Use standalone Pipeline jobs in editable folders. Build history and generated multibranch jobs are outside this workflow.

**Treat YAML and XML as executable configuration.** An import can replace the entire job, grant access or activate a trigger. Inspect scripts, permissions, destinations and schedules before applying. Use a test controller isolated from production services. The plugin blocks some sensitive values, including password parameters and recognized embedded credentials. Review every file for literal secrets before sharing or committing it.

### Copy one job in the browser

1. On the source, open **Manage Jenkins → Script Sync → Full job configuration · Advanced**. Enter `sync-demo`, click **Load job**, then **Download YAML**. Keep a private, unchanged copy.
2. On the target, install the required plugins, create the `Sandbox` folder and prepare referenced credentials. For an existing target, export its current configuration first.
3. Open a working copy in a text editor. Keep `apiVersion: pipeline-sync/v1` and `configXml`. For this demo, replace the top-level `parameters` section with the fragment below. The fragment alone is incomplete.

```yaml
parameters:
  - type: string
    name: VERSION
    default: '1.2.3'
    description: Application version to test
    trim: true
  - type: choice
    name: ENVIRONMENT
    choices: [DEV, UAT, PROD]
  - type: boolean
    name: SKIP_TEST
    default: false
  - type: text
    name: NOTES
    default: |
      Practice run
      No deployment
```

4. In the target dashboard choose **Open YAML**, then set the target job to `Sandbox/sync-demo`. An explicit target overrides the YAML `job` field. Select **Preview changes**. Confirm the exact controller, folder, create/update action and diff. Stop if an unexpected job would change.
5. Select **Apply preview**. Open the new job and check **Build with Parameters**. Expect a version box, an environment menu, a checkbox and a notes field. Choose **DEV** for this exercise. The original script only prints a greeting.
6. To see the selected values, add this line inside the existing `steps` block of the copied job, save it, and build with `VERSION` set to `1.2.4`.

```groovy
echo "Testing ${params.VERSION} in ${params.ENVIRONMENT}"
```

Look for `Testing 1.2.4 in DEV` in **Console Output**. Check the form again after the build. Declarative `parameters` or a `properties(...)` step can rewrite job parameters. Decide where your team maintains them to avoid losing edits.

### Keep plugin-specific inputs

- Quote string defaults that look like numbers, dates or booleans. Use unquoted `true` or `false` for boolean defaults.
- On a real job, retain existing entries, especially custom `xml` entries for third-party parameters. Replacing the list removes omitted inputs. Install the matching parameter plugin and test the rendered form and any dynamic choices on the target.
- Inline code is under `script`. SCM details remain inside `configXml`. Edit the Jenkinsfile in its repository.
- Preview checks XML references of the form `plugin="id@version"`. Missing, inactive or older plugins can block import. Groovy steps, shared libraries and global dependencies may need manual checks. A third-party plugin can still reject a configuration at save time.

### Map credentials or agent labels

Suppose the source XML contains `<credentialsId>git-source</credentialsId>` and the corresponding target credential is named `git-target`. Add this top-level block only to a job that has that reference. The greeting demo has none.

```yaml
mappings:
  credentialsId:
    git-source: git-target
```

Supported fields are `credentialsId`, `assignedNode`, `label` and `labelExpression`. Each mapping must match the complete text of an XML element. Check IDs and labels embedded in Groovy separately. Store only IDs in the file.

### Preview, apply and recover with the CLI

Use the two [controller configs](#ci). Export to a private directory. Existing output files require `--force` to replace them.

```sh
node cli/scriptsync.js config-export --config ../source.json --job sync-demo --out ../demo.yaml
node cli/scriptsync.js config-import --config ../target.json --file ../demo.yaml --job Sandbox/sync-demo
```

Edit the YAML before the final preview. Without `--job`, import uses the name inside the YAML. Review the result and replace `PREVIEW_HASH` with the returned `previewHash`. It identifies the target and the old and proposed configuration. If anything changes, preview again.

```sh
node cli/scriptsync.js config-import --config ../target.json --file ../demo.yaml --job Sandbox/sync-demo --apply PREVIEW_HASH
```

To investigate a regression, compare two sanitized exports in a private Git repository. Use `git diff -- jobs/sync-demo.yaml` for a tracked file. Include the issue ID, source revision and target job in your change record. Avoid attaching raw exports to public issues.

**Rollback** is available after an existing job has been updated through full configuration mode. Load the job again and select **Previous configurations → Preview rollback → Apply preview**. The last ten pre-update copies live under the job directory. Deleting the job removes those copies. A newly created job has no prior configuration to restore.

```sh
node cli/scriptsync.js config-history --config ../target.json --job Sandbox/sync-demo
node cli/scriptsync.js config-rollback --config ../target.json --job Sandbox/sync-demo --id BACKUP_ID
```

Use an ID from the history result. Review the rollback diff, then repeat the second command with `--apply PREVIEW_HASH` using the **rollback** preview hash.

<a id="batch"></a>

## 13. Back up a folder and restore multiple jobs

Start with a small folder named `team`. Create the corresponding parent folders on the target. Use a new output directory and secure its contents.

```sh
node cli/scriptsync.js config-backup --config ../source.json --folder team --out ../backup-01
node cli/scriptsync.js config-restore --config ../target.json --dir ../backup-01
```

Omit `--folder` to scan all eligible jobs. Check `manifest.json` and the exported YAML files. Restore uses the names in the manifest and rejects incomplete backups and unsafe paths. Fix failed exports and create a fresh backup before retrying.

Back up the destination independently. Review all previews and the combined hash. To write the reviewed changes, run the following command.

```sh
node cli/scriptsync.js config-restore --config ../target.json --dir ../backup-01 --apply PREVIEW_HASH
```

**A restore can finish only partly.** It checks all jobs first, then writes one at a time. If a write fails, earlier writes remain. Record successful jobs, inspect the target, fix the failure and preview again before continuing. Check job forms, SCM access and triggers after restore.

<a id="api"></a>

## 14. REST API reference

Append `/script-sync-api/` to the controller URL, including any context path such as `/jenkins`. Encode job names in query strings, for example `team%2Fdeploy`. Use HTTP Basic with a Jenkins user ID and API token, or send an enrolled device token in `X-Script-Sync-Token`. Use HTTPS outside localhost. Browser sessions should include a Jenkins crumb on writes, especially configuration imports.

For example, with a device token supplied privately in `SCRIPTSYNC_TOKEN`, inspect the practice job in PowerShell.

```powershell
$base = 'http://localhost:8080/jenkins/script-sync-api'
$headers = @{ 'X-Script-Sync-Token' = $env:SCRIPTSYNC_TOKEN }
Invoke-RestMethod -Uri "$base/status?job=sync-demo" -Headers $headers
```

Use `Content-Type: application/json` for POST. Fields marked `?` are optional. Check both HTTP status and the JSON result. For example, a response can describe a stale proposal even when the request succeeded.

| Method and path | Input or result | Access |
|---|---|---|
| GET `jobs` | Visible jobs, definition types, hashes and actionable changes | Read or scoped device |
| GET `status?job=NAME` | One job's status and changes | Read or scoped device |
| GET `pull?job=NAME` | Script, sandbox and hash. Add `&ifHash=HASH` for conditional reads. | Read or scoped device |
| POST `heartbeat` | `device, links` with `job, folder, state, mode`. Use `register` at setup or `check` before polling. Maximum 500 rows per request. | Signed-in user with job Read |
| POST `enroll` | `code, deviceName` → save the returned token immediately | One-time code |
| POST `report` | `jobFullName, script, localPath?, note?, branch?, commitSha?, pullRequestUrl?` | Configure or scoped device |
| POST `validate` | `script, jobFullName?` → validity and errors | Configure with job, or admin |
| POST `push` | `id` for a proposal or `jobFullName, script, baseHash?` | Configure or admin |
| POST `dismiss` | `id` | Admin |
| GET `merge?id=ID` / POST `merge` | Preview conflicts / apply `id, resolutions` | Admin |
| GET `export?limit=25` | Follow `nextCursor` via `cursor` until exhausted | Admin |
| POST `import` | `jobFullName, script, createMissing?, dryRun?` | Admin |
| GET `history?job=NAME` | Version metadata | Admin |
| POST `rollback` | `jobFullName, versionId` | Admin |
| GET `drift` / POST `drift` | Read alerts / send `action` of `check`, `snapshot`, `ack` or `settings` with `alertId` or `intervalMinutes` as applicable | Admin |
| POST `device/scope` or `deviceScope` | `deviceId, scopes` (array or comma-separated string) | Admin |
| POST `revoke` | `deviceId` | Admin |
| GET `configExport?job=NAME` | YAML, XML, hash, plugin details and backups | Admin |
| POST `configImport` | `yaml` with optional target `jobFullName`, or `jobFullName` with `xml` or `rollbackId`. Preview first, then add `apply: true` and `previewHash`. | Admin |

For an example POST body, send this to `validate` with a Jenkins user who can configure the practice job.

```json
{
  "jobFullName": "sync-demo",
  "script": "echo 'Hello from Jenkins'"
}
```

- Maximum request size is 2 MiB. Scripts must contain non-whitespace text and fit within 1,048,576 characters. Configuration diffs allow 20,000 lines across both sides.
- Preserve UTF-8 and line endings when comparing SHA-256 script hashes. A CRLF/LF conversion can change the hash.
- Use a branch name of at most 200 characters, a 7–64 digit hexadecimal commit SHA and an HTTP(S) PR URL of at most 512 characters. Avoid control characters and spaces in URLs.

<a id="help"></a>

## 15. Troubleshooting

| What you see | What to check first |
|---|---|
| No **Script Sync** menu | Confirm admin access, enabled plugin, dependencies and any pending restart. |
| No full configuration panel | Check the **installed** version on both controllers. This feature requires 3.0.0 or later. |
| HTML login page or 404 | Check the controller URL, context path and job full name. Use `jobs` with the same credentials. |
| Watcher stays quiet | Confirm the configured folder, nonempty `.groovy` file, job mapping and inline definition. Wait one rescan interval. |
| Diff keeps returning 2 | Inspect line endings, trailing newlines and unsaved changes. Compare a separate remote copy before overwriting anything. |
| VS Code cannot find the CLI | Verify Node in the extension host, workspace root, CLI path and config path. Save the editor buffer before Pull. |
| Inputs disappear after a build | Inspect Declarative parameters and `properties(...)`. Verify custom parameter plugins and XML entries. |
| 400 or 415 | Validate JSON, required fields, Git metadata and content type. |
| 401 or invalid enrollment code | Check expiry, previous use, device revocation and the token source. Request a fresh code if needed. |
| 403 | Check scope, job permissions, admin-only actions and the crumb for session-based requests. |
| 409 | Read the error code. For a changed hash, fetch or preview again. For an unsupported job, check its definition. For a limit, review existing entries. |
| 413 or oversized diff | Check request size and line limits. Avoid stripping required XML to make a file fit. |
| 422 | Read validation errors, correct the script and retry. |
| 429 | Wait for the indicated `Retry-After` period before attempting enrollment again. |
| 500 or interrupted restore | Check Jenkins logs and saved job state before retrying. Record which jobs were written. |

When filing an issue, include Jenkins, Java, plugin and client versions, OS, job type, sanitized steps, expected and actual results, status code, timestamp and change ID. Remove tokens, enrollment codes, credentials and private script content.

### Manual checks still pending on real installations

- [ ] **Windows onboarding** — Use Windows PowerShell 5.1 against `mvn hpi:run`. Enroll, pull, edit, restart the watcher and revoke the device.
- [ ] **Jenkins review** — Exercise approval, dismissal, stale merge, validation failure, script export/import and history rollback on a disposable controller.
- [ ] **Access and monitoring** — Verify scoped devices, job permissions, periodic drift detection and acknowledgment with separate identities.
- [ ] **Clients** — Test all six VS Code commands in an extension host and run the CLI against Jenkins on Windows, macOS and Linux.
- [ ] **Full configuration** — Move inline and SCM jobs between test controllers. Check real third-party parameter plugins, credential mapping, stale preview rejection, rollback and partial restore recovery.

[Back to contents](#contents)
