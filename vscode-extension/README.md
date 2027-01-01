# Pipeline Script Sync — VS Code extension (2.3.0)

Thin `child_process` wrapper around `cli/scriptsync.js`. It contributes six
commands to the Command Palette:

- **Script Sync: Pull** — `scriptsync pull --job <job>`
- **Script Sync: Push** — `scriptsync push --job <job>` (optimistic `baseHash`)
- **Script Sync: Diff** — `scriptsync diff --job <job>` in the Output panel
- **Script Sync: Diff Preview** — fetches the remote script to a temp file and
  opens `vscode.diff` side-by-side with the mapped local file
- **Script Sync: Report Change** — `scriptsync report --job <job>` with an
  optional note
- **Script Sync: Status** — `scriptsync status` for configured jobs

## Setup

1. Copy `cli/scriptsync.config.example.json` to `.scriptsync.json` in your
   workspace and map `jobs` (`local path -> Jenkins job full name`).
2. Keep credentials out of config: set `apiTokenEnv` (default
   `JENKINS_API_TOKEN`) or enroll a device token file with
   `node cli/scriptsync.js enroll --code ... --device-name ...`.
3. Load `vscode-extension/` as an unpacked extension (or package it with
   `vsce` on a machine that has it installed; the extension itself has no npm
   dependencies).

Use the 2.3.0 CLI alongside this extension. The job picker puts the active file first. Save any unsaved edits before Pull. When Pull or Push reports a conflict, choose **Diff Preview** to compare versions. Pull will keep edited files on disk. Use the CLI with `pull --job <name> --force` only after saving a backup.

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `scriptSync.cliPath` | `node` | Node executable or a `scriptsync` wrapper (`.cmd`/`.bat`/`.sh`). |
| `scriptSync.cliScript` | `cli/scriptsync.js` | CLI script relative to the workspace folder when `cliPath` is `node`. |
| `scriptSync.configPath` | `.scriptsync.json` | Config path relative to the workspace folder. |
| `scriptSync.job` | empty | Default job full name; when empty the extension prompts from the `jobs` mapping. |

## Verification status

`node --check vscode-extension/extension.js` passes (syntax check). Loading the
extension inside a real VS Code / VS Code-compatible host remains a manual step
documented as pending in `docs/USAGE.md`.
