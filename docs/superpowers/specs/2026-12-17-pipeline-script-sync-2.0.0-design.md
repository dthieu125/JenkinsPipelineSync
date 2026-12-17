# Pipeline Script Sync 2.0.0 — Phase A Design (Onboarding and Safety)

**Status:** Approved design from brainstorming; implementation plan pending.
**Date:** 2026-12-17
**Release:** Pipeline Script Sync 2.0.0, Phase A
**Scope contract:** This document is the complete scope for Phase A. Phase B and Phase C features are explicitly out of scope and listed under [Non-Goals](#non-goals).

---

## Goal

Release 2.0.0 Phase A makes watcher onboarding safe and self-service. A Jenkins administrator generates a short-lived, one-time enrollment code from **Manage Jenkins → Script Sync**; a Windows PowerShell wizard exchanges that code for a per-device token that is stored with Windows DPAPI, and the watcher uses the token only for read and report operations. The same release makes the watcher recursive, maps nested folders to Jenkins job full names, and removes the dangerous first-run push: when local and Jenkins scripts differ on first contact, the watcher reports a pending change for review and never overwrites either side or creates a job.

---

## Non-Goals

The following are explicitly out of scope for Phase A:

- Exporting all scripts to a folder or Git repository.
- Script validation, linting, or syntax checking.
- Script version history, rollback, or restore.
- A cross-platform CLI, Linux/macOS watcher, or VS Code extension.
- Per-device job scoping or per-device endpoint permissions beyond the four allowed endpoints.
- Device token rotation, automatic expiry, or un-revoke. Revoked devices are re-enrolled with a new code.
- Multiple simultaneous active enrollment codes. Exactly one code is active at a time.
- Device management APIs beyond revoke (no API to list or create devices).
- Automatic Jenkins job creation for local files whose mapped job is missing.
- Service installation, scheduled-task setup, or a Windows installer for the watcher.
- HTTPS enforcement, certificate pinning, or proxy auto-configuration in the watcher.
- An audit-log UI or audit export. Audit records go to the Jenkins log.
- Changes to the pending-change lifecycle, diff rendering, banner, or badge behavior beyond adding the setup section.
- Changing the response shape or status codes of existing endpoints for admin authentication.
- Automatic migration of existing 1.0.0 watcher configurations. Legacy configurations keep working; new configurations are created by `setup.ps1`.
- Guaranteed symlink or directory-junction traversal. The watcher skips reparse points and documents the limitation.

---

## Context

### Existing code

- `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java` persists pending changes to `$JENKINS_HOME/plugins/pipeline-script-sync.xml` through XStream. It exposes synchronized lookup, prune, trim, and size helpers and batches saves once per business operation.
- `ScriptSyncApi.java` is a `RootAction` mounted at `/script-sync-api`. Every endpoint currently calls `Jenkins.get().checkPermission(Jenkins.ADMINISTER)`. Mutating endpoints accept only `@POST` JSON bodies with a 2 MB cap. Errors are JSON objects with `status` and `message`.
- `SyncService.java` holds the business logic for `report`, `push`, `pushScript`, and `dismiss`. Every mutating entry point re-checks `ADMINISTER`, serializes mutations with `MUTATION_LOCK`, validates input, and writes audit lines to the Jenkins log. Script hashes are SHA-256 lowercase hex over UTF-8 bytes.
- `SyncDashboard.java` is the `ManagementLink` at `/manage/script-sync/` with filters, prune, change detail, and push/dismiss forms. `SyncDashboard/index.jelly` and `ChangeDetail/index.jelly` use `jenkins-button`, `jenkins-table`, and `script-sync-*` CSS classes. Browser POST forms include a CSRF crumb.
- `PendingChange.java` stores `reportedBy` as a free-form string. `SyncBannerDecorator`, `SyncActionFactory`, and `SyncBadgeAction` are unchanged by this release.
- `watcher/watcher.ps1` is a PowerShell 5.1 script. It reads `config.json`, builds HTTP Basic auth from `UserId` and the environment variable named by `ApiTokenEnv`, watches only the top level of `WatchFolder` with `FileSystemWatcher.IncludeSubdirectories = $false`, and persists state at `<config>.state.json` keyed by absolute file paths.
- The current watcher has a first-run push: with no saved state and no `-InitialPull`, it calls `POST /script-sync-api/push` and overwrites the Jenkins script with the local file. This release removes that behavior.
- `pipeline-script-sync/pom.xml` sets `<changelist>1.0.0</changelist>`. `build.ps1` resolves that property, runs Maven, and copies `target/pipeline-script-sync-<version>.hpi` to `dist/` with `Copy-Item -Force` for that exact filename. `build.bat` forwards all arguments to `build.ps1`.
- `dist/pipeline-script-sync-1.0.0.hpi` is tracked. The repository has no `docs/superpowers/specs` directory before this spec.
- Tests use JUnit 4 and `JenkinsRule` in `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/`.

### Constraints that shape the design

- Existing admin Basic authentication and every existing endpoint must keep working without changes for 1.0.0 watchers.
- Device tokens must not become a second admin credential. A compromised device must be unable to push, dismiss, revoke, or manage enrollment.
- The raw device token and raw enrollment code must never be written to the plugin XML, the watcher config, logs, or the state file.
- The watcher must never create a Jenkins job and must never overwrite a local file or a Jenkins script on first contact without explicit opt-in.
- The setup wizard must avoid putting the enrollment code on the command line or in shell history.
- The release must remain a Windows PowerShell 5.1 experience for the watcher and setup wizard.

---

## Proposed Architecture

### Component overview

```
Jenkins
  ScriptSyncApi (/script-sync-api)
    -> SyncAuthService  (enrollment, device authentication, revocation, throttling)
    -> SyncService      (existing report/push/dismiss business logic)
    -> PluginImpl       (XStream persistence: PendingChange, SyncDevice, EnrollmentCode)
  SyncDashboard (/manage/script-sync)
    -> SyncAuthService  (generate code, list devices, revoke)
    -> Jelly views      (review dashboard + setup section + one-time code page)
  ScriptSyncCrumbExclusion (exempts /script-sync-api/* from browser crumb checks)

Windows watcher
  watcher/setup.ps1   -> POST /script-sync-api/enroll -> DPAPI token file + config.json
  watcher/watcher.ps1 -> GET jobs/status/pull, POST report with X-Script-Sync-Token
                         (or legacy Basic auth when TokenFile is absent)
```

### Authentication and authorization

Authentication resolution is **admin first, device second**:

The API checks admin permission without throwing by calling `Jenkins.get().hasPermission(Jenkins.ADMINISTER)`, so device resolution can run when the current user lacks `ADMINISTER`.

1. If the current Jenkins authentication has `Jenkins.ADMINISTER`, the request is an **admin actor**. This preserves session and Basic user-plus-API-token authentication exactly as in 1.0.0, for every endpoint.
2. Otherwise, if the request has an `X-Script-Sync-Token` header, the plugin validates the device token against the stored hash. A valid, active device becomes a **device actor**. An invalid, malformed, or revoked token is rejected with `401 UNAUTHORIZED`. A token header longer than 128 characters is rejected before hashing.
3. Otherwise, the request has no usable credentials and Jenkins denies it with HTTP `403`, preserving the 1.0.0 access-denied behavior. The plugin does not replace Jenkins's access-denied body for this case.

Admin authentication wins when both are present. A stale device header on an admin Basic request does not break the admin request. A device token never grants `ADMINISTER` and never causes `Jenkins.checkPermission` to pass for that request.

Authorization is endpoint-specific:

- Device actors may call only `GET /script-sync-api/jobs`, `GET /script-sync-api/status`, `GET /script-sync-api/pull`, and `POST /script-sync-api/report`.
- Device actors calling `push`, `dismiss`, or `revoke` receive `403 FORBIDDEN` with a message explaining that device tokens cannot perform that action.
- Enrollment code generation is a dashboard action and requires an admin session. `POST /enroll` is unauthenticated by design and is authorized by the one-time code itself.
- The dashboard pages remain protected by `hudson.model.Hudson.ADMINISTER` through the existing `l:layout permission` attribute.

`SyncService` is refactored so that `report` can run for a device actor without calling `checkAdminPermission`. A new package-private `reportAs(SyncActor actor, String jobFullName, String proposedScript, String localPath, String note)` method performs the existing report logic; the existing public five-argument `report` method remains an admin-only wrapper for tests and internal callers. `push`, `pushScript`, and `dismiss` keep their `checkAdminPermission` calls as defense in depth. `SyncActor` is an immutable value describing either an admin (`userId`) or a device (`deviceId`, `deviceName`) and exposes `isDevice()`, `getReportedBy()`, and `getAuditLabel()`.

### Enrollment flow

1. An admin opens **Manage Jenkins → Script Sync** and submits the **Generate enrollment code** form. The dashboard method requires `ADMINISTER`, uses the CSRF crumb, and calls `SyncAuthService.createEnrollmentCode(adminId)`. The service writes an audit line naming the admin and expiry without the code.
2. The service generates 20 random bytes from `SecureRandom` (160 bits), encodes them with Crockford Base32 (alphabet `0123456789ABCDEFGHJKMNPQRSTVWXYZ`, no padding) into 32 uppercase characters, and formats the display value as eight groups of four separated by `-` (for example `7K3M-9Q2X-4B8F-6H1J-5N0P-2R7T-8V3W-6Y4Z`). It stores only the SHA-256 hash of the canonical 32-character uppercase string (dashes and whitespace removed). It stores `createdAt`, `expiresAt = createdAt + 15 minutes`, `createdBy`, and `consumedAt = 0`. Any previous active code is replaced, so only one code is valid.
3. The service returns the raw display code once to the dashboard. The dashboard renders a one-time code page with `Cache-Control: no-store` and `Pragma: no-cache`. The raw code is not stored, not logged, and not placed in a URL.
4. `setup.ps1` prompts for the code with `Read-Host -AsSecureString`, normalizes it by trimming, removing dashes and whitespace, and uppercasing, and posts `{code, deviceName}` to `POST /script-sync-api/enroll`.
5. The service normalizes and validates the code, checks that the stored code exists, is not consumed, and has not expired, and compares hashes with `MessageDigest.isEqual` over the decoded 32-byte SHA-256 digests.
6. On success, the service generates a device token: 32 random bytes, Base64 URL-safe without padding, prefixed with `pss_`, for 47 characters total and 256 bits of entropy. It stores only the SHA-256 hash of the full token string.
7. The service creates a `SyncDevice` with a random UUID, the validated device name, the token hash, `createdAt`, `createdBy`, `revoked = false`, `revokedAt = 0`, `revokedBy = ""`, and `lastUsedAt = 0`. It sets the enrollment code's `consumedAt` and saves the device and code in one `PluginImpl.save()` call under the device lock.
8. The endpoint returns the raw token exactly once in the JSON response body with `Cache-Control: no-store`. The token is never returned again. If persistence fails, the in-memory device is removed and the code is restored to unconsumed before returning `500 ERROR`.
9. The endpoint records an audit line with the device id, device name, admin id, and remote address. It never records the code or token.

A failed enrollment attempt does not consume the code. Failed authorization attempts (the `401 INVALID_CODE` path) are counted. After 10 failed attempts within 60 seconds, subsequent enrollment attempts return `429 TOO_MANY_ATTEMPTS` with `Retry-After` set to the remaining seconds until the oldest failure leaves the window (at most 60) until the window clears. The throttle is global and in memory; it resets on Jenkins restart. The 160-bit code space makes brute force infeasible, and the throttle is defense in depth.

### Device request flow

1. The watcher loads the token file once at startup, decrypts it with `ConvertTo-SecureString` (DPAPI user scope), and builds an `X-Script-Sync-Token` header. The token is held in memory for the life of the process.
2. `ScriptSyncApi` resolves the actor through `SyncAuthService.resolve(request)`. The service hashes the presented token, iterates active devices, and compares hashes with `MessageDigest.isEqual` over decoded bytes. A match updates `lastUsedAt` in memory and persists that timestamp at most once every five minutes per device; a persistence failure is logged and does not reject the request.
3. The endpoint checks the actor capability. Device actors are allowed on `jobs`, `status`, `pull`, and `report`. For `report`, the service re-checks that the device is still active under `DEVICE_LOCK` immediately before `store.save()` inside the `MUTATION_LOCK` section, so revocation takes effect for subsequent mutations even if a request authenticated a moment earlier. Revocation does not acquire `MUTATION_LOCK`, so this lock order cannot deadlock.
4. `report` sets `reportedBy` to `device:<deviceName>` for device actors. The value is truncated to 160 characters, which preserves the `device:` prefix plus a full 128-character device name. Admin actors keep their Jenkins user id. The API ignores any client-supplied `reportedBy` field.
5. Audit lines for device reports include the device id, device name, job, and change id. They never include the token.

### Revocation flow

1. An admin clicks **Revoke** next to a device in the dashboard, or an admin automation calls `POST /script-sync-api/revoke` with `{deviceId}`.
2. The service finds the device under `DEVICE_LOCK`. If it is missing, it returns `DEVICE_NOT_FOUND` (HTTP 404). If it is already revoked, it returns `REVOKED` with `alreadyRevoked = true` and makes no change. Otherwise it sets `revoked = true`, `revokedAt = now`, and `revokedBy = adminId`, saves once, and records an audit line. If the save fails, it restores the previous in-memory values, writes no audit line, and returns `500 ERROR`.
3. The next device request fails at `resolve` with `401 UNAUTHORIZED`. No token cache exists, so there is no cache to invalidate. A request that authenticated before the revoke and is still in flight may complete its read; the report path re-checks activity before mutating.
4. Revoking a device does not delete pending changes it reported. Admins review or dismiss those changes normally.

### Persistence

`PluginImpl` gains two XStream-persisted fields:

- `List<SyncDevice> devices`, initialized to an empty `ArrayList` when absent.
- `EnrollmentCode enrollmentCode`, initialized to `null` when absent.

Old XML without these fields loads normally because `PluginImpl.load()` null-checks and initializes. The existing `changes` map and all its helpers are unchanged. New methods on `PluginImpl` are synchronized and follow the existing `*NoSave` convention: they mutate memory only, and the caller saves once per business operation. `SyncAuthService` owns a private `DEVICE_LOCK` for multi-step operations (enroll, revoke, generate, prune) so code consumption and device creation are atomic with the XML write.

The plugin never stores a raw token or raw code. `SyncDevice` has no raw-token field. `EnrollmentCode` has no raw-code field. A serialized XML check is part of the test plan.

### Jenkins setup UI

The existing review dashboard gains a **Device enrollment** section at the top, before the review table. The section contains:

- A short explanation that a device token grants read access to pipeline scripts and permission to report pending changes, but not push or dismiss.
- A **Generate enrollment code** form (`name="generateCode"`, POST, CSRF crumb). The button text is **Generate enrollment code**. A note states that generating a new code invalidates the previous code and that the code expires after 15 minutes.
- After generation, a one-time code page (a dedicated `GeneratedCode` view) that shows the code in a monospace block, the expiry timestamp, the Jenkins root URL, and a copy-ready command:

  ```powershell
  powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"
  ```

  The URL in the command is the dashboard's Jenkins root URL, not a fixed example. The page warns that the code is shown only once and that the watcher prompts for it interactively. The page has a **Back to Script Sync** link and no-store cache headers.
- A device table with columns **Name**, **Device ID**, **Created**, **Created by**, **Last used**, **Status**, and **Action**. Device IDs are shown as the first eight characters with the full UUID in a `title` attribute. Last used shows **Never** when `lastUsedAt` is zero. Revoked rows show `REVOKED`, the revocation time, and the revoking admin, and have no action button. Active rows have a **Revoke** form (`name="revoke-<deviceId>"`, POST, CSRF crumb) with a confirmation dialog that names the device and states that the watcher stops working immediately.
- An empty-state message when no devices are enrolled.

The existing filter links (`?status=PENDING`, `?status=STALE`, `?status=APPLIED`, `?status=DISMISSED`, and `?status=ALL`), prune form, review table, change detail, push, and dismiss behavior are unchanged. New CSS classes are prefixed `script-sync-` and added to `script-sync.css`; the section reuses `jenkins-table`, `jenkins-button`, and `script-sync-alert` styling. Jelly remains `escape-by-default='true'`, so device names and IDs are escaped.

### Watcher setup wizard (`watcher/setup.ps1`)

The wizard is a Windows PowerShell 5.1 script with these parameters:

| Parameter | Required | Behavior |
|---|---|---|
| `-JenkinsUrl` | No | Prompted when omitted. Absolute `http` or `https` URL including the context path. Trailing slash is removed. A non-local plain-HTTP URL produces a warning because the token travels unencrypted. |
| `-WatchFolder` | No | Prompted when omitted. Must be an existing directory. Resolved to an absolute path. |
| `-DeviceName` | No | Prompted when omitted; default `$env:COMPUTERNAME`. Trimmed, 1 to 128 characters, no control characters. |
| `-Config` | No | Defaults to `config.json` next to `setup.ps1`. Resolved to an absolute path. |
| `-Force` | No | Replaces an existing config without the interactive confirmation. A backup is still created. |

The enrollment code is never a parameter. It is read with `Read-Host -AsSecureString`, converted to plain text only for the request body, and the unmanaged BSTR is zeroed with `ZeroFreeBSTR` immediately after use. The code is not written to disk or printed.

The wizard performs these steps in order:

1. Validate the URL, folder, device name, and code format before making any request.
2. If the config file exists and `-Force` is not set, ask: `The config file exists. Replace it? A backup will be saved beside it [y/N]`. Anything other than `y` or `yes` exits with code 1 without enrolling, so no orphan device is created.
3. Post `{code, deviceName}` to the Jenkins URL plus `/script-sync-api/enroll` as UTF-8 JSON with `Content-Type: application/json; charset=utf-8` and no authentication header.
4. Parse a successful response and require a non-empty `token`, `deviceId`, and `deviceName`. Never print the token.
5. Test the token with `GET` to the Jenkins URL plus `/script-sync-api/jobs` and the `X-Script-Sync-Token` header. Require HTTP 200 and a `jobs` property. This catches a wrong URL or context path before writing files.
6. Back up an existing config to the sibling file `<config file name>.bak-yyyyMMdd-HHmmss` and an existing token file to the sibling file `<token file name>.bak-yyyyMMdd-HHmmss`.
7. Encrypt the token with `ConvertTo-SecureString -AsPlainText -Force` followed by `ConvertFrom-SecureString` (DPAPI user scope) and write it as ASCII to `<config>.token`. The default token path is the config path plus `.token`.
8. Write the new-style config with UTF-8 without BOM:

   ```json
   {
     "JenkinsUrl": "https://jenkins.example.com/jenkins",
     "WatchFolder": "C:\\work\\pipeline-scripts",
     "TokenFile": "C:\\work\\watcher\\config.json.token",
     "JobMap": {
       "team/app/deploy.groovy": "team/app/deploy"
     },
     "DebounceMs": 2000,
     "RescanSec": 30
   }
   ```

   `JobMap`, `DebounceMs`, and `RescanSec` are copied from an existing config when present. If they are absent, they are omitted so the watcher defaults apply. Legacy `UserId` and `ApiTokenEnv` fields are not copied; the wizard prints a note that the new config uses a device token and that the old file is preserved in the backup.
9. Print the device name, device id, token file path, config path, and the next command using the resolved config path:

   ```powershell
   powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config "C:\work\watcher\config.json"
   ```

   The path in the printed command is the resolved `-Config` value, not the literal example above.

10. Print security notes: the token file is bound to the current Windows user and machine and is not portable; do not copy or commit it; if this run replaces an existing setup, revoke the old device in **Manage Jenkins → Script Sync**; if setup succeeds but writing files fails, print the newly created device id and tell the admin to revoke it.

Error handling is explicit:

| Condition | Wizard message and exit |
|---|---|
| Code malformed before request | `[error] The enrollment code must be 32 Crockford Base32 characters (letters and digits, excluding I, L, O, and U), optionally separated by dashes.` Exit 1. |
| HTTP 401 `INVALID_CODE` | `[error] The enrollment code is invalid, expired, or already used. Generate a new code in Manage Jenkins -> Script Sync.` Exit 1. |
| HTTP 409 `DEVICE_LIMIT_REACHED` | `[error] The Jenkins device limit has been reached. Revoke unused devices and generate a new code.` Exit 1. |
| HTTP 429 `TOO_MANY_ATTEMPTS` | `[error] Too many failed enrollment attempts. Wait one minute and try again.` Exit 1. |
| HTTP 404 or HTML response | `[error] Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.` Exit 1. |
| HTTP 403 | `[error] Jenkins rejected the enrollment request. Check reverse-proxy rules and CSRF settings.` Exit 1. |
| Connection or TLS failure | `[error] Cannot reach Jenkins at the configured URL: <network or TLS reason>. Check the URL, VPN, and certificate trust.` Exit 1. |
| Token test 401 | `[error] The new device token was rejected. The device may have been revoked. Generate a new code and run setup again.` Exit 1. |
| `ConvertTo-SecureString` fails while reading an existing token | `[error] The token file cannot be decrypted by this Windows user or on this machine. Run setup.ps1 again to enroll this machine.` Exit 1. |

### Watcher runtime (`watcher/watcher.ps1`)

#### Configuration and authentication

The watcher accepts two configuration styles:

- **Device token style (recommended):** `JenkinsUrl`, `WatchFolder`, `TokenFile`, and optional `JobMap`, `DebounceMs`, `RescanSec`.
- **Legacy admin style:** `JenkinsUrl`, `UserId`, `ApiTokenEnv`, `WatchFolder`, and optional `JobMap`, `DebounceMs`, `RescanSec`.

Resolution rules:

- `TokenFile` is resolved relative to the config file directory when it is not rooted. The file is read once at startup, trimmed, and decrypted with `ConvertTo-SecureString`; the resulting plain token is used only to build the `X-Script-Sync-Token` header. A missing or unreadable file exits with a clear message telling the user to run `setup.ps1`. A decryption failure produces the portability error above.
- If `TokenFile` is present, device authentication is used. If `UserId` is also present, the watcher prints a warning that the legacy fields are ignored.
- If `TokenFile` is absent and `UserId` is present, the watcher builds the existing Basic `Authorization` header from `UserId` and the environment variable named by `ApiTokenEnv` (default `JENKINS_API_TOKEN`).
- If neither style is configured, the watcher exits with a message naming both accepted styles.
- The plain-HTTP warning applies to both styles. For a device token it is still relevant because the token travels in a header.

`Invoke-JenkinsApi` gains a single precomputed `$authHeaders` hashtable, a 30-second timeout, and `$script:lastApiStatus` / `$script:lastApiError` values set on failure. The last status lets `Sync-OneFile` distinguish a 404 (missing job, skip) from a network error (retry later). On a 401 or 403 with a device token, the watcher logs one auth hint per session: `[auth] device token rejected (revoked or invalid). Re-run setup.ps1 with a new enrollment code, then restart the watcher.` Because the token is loaded once at startup, the watcher continues running with backoff and keeps logging the hint but does not adopt a replacement token until it is restarted.

#### Recursive mapping

- Initial scans, periodic rescans, and overflow rescans all use one shared recursive walker, `Get-GroovyFiles`, that enumerates child directories and `.groovy` files itself. It does not use `Get-ChildItem -Recurse`, and it skips any directory or file whose `Attributes` include `ReparsePoint`, so junctions and symbolic links cannot cause loops.
- `FileSystemWatcher.IncludeSubdirectories` is set to `$true`; the filter remains `*.groovy`.
- FileSystemWatcher event handlers normalize `SourceEventArgs.Name` and `OldName` to relative paths (`\` to `/`, trimmed of leading separators) before inserting them into the debounce table. The main loop resolves each relative path under `WatchFolder` to a full path before calling `Sync-OneFile`. Nested files with duplicate base names therefore never share a debounce entry.
- The relative path is computed by removing the normalized `WatchFolder` prefix from the full path, trimming leading separators, and replacing `\` with `/`.
- The derived job name is the relative path without the trailing `.groovy` extension (case-insensitive), preserving `/` separators. Examples:
  - `deploy.groovy` maps to `deploy`.
  - `team/app/deploy.groovy` maps to `team/app/deploy`.
  - `team/app/deploy.groovy` with `JobMap` key `team/app/deploy.groovy` uses the mapped value.
- `JobMap` keys are normalized by replacing `\` with `/`, trimming leading `./` and `/`, and matching case-insensitively. Lookup order is:
  1. Key equal to the relative path with extension, for example `team/app/deploy.groovy`.
  2. Key equal to the relative path without extension, for example `team/app/deploy`.
  3. For files directly in `WatchFolder` only, the legacy flat key equal to the file name with extension, for example `deploy.groovy`, and the flat key without extension, for example `deploy`.
  4. Otherwise, the derived relative path without extension.
- A flat legacy key is never applied to a nested file. This prevents `deploy.groovy` in `team/` from silently targeting the root job.
- `JobMap` values are normalized to `/` separators and trimmed. An empty value falls back to the derived name.
- Logs use the relative path and the resolved job name, for example `[report] team/app/deploy.groovy -> job 'team/app/deploy'`. A one-time `[map]` line is printed per file per session when the resolved job differs from the file base name.
- State keys remain absolute full paths (`[IO.Path]::GetFullPath($FilePath)`), so 1.0.0 state for root-level files is reused unchanged. Nested files get new keys. The state file version string becomes `2.0.0`; the loader remains tolerant of the old version because it only reads the `files` map.
- Conflict temp files keep the existing `code --diff` flow, with two changes for nested paths: sanitize the job name to `[A-Za-z0-9._-]`, replace other characters (including `/`) with `_`, and truncate the sanitized prefix to 60 characters before appending `.remote.<8 hex chars>.groovy` under `%TEMP%\pipeline-script-sync`. The GUID suffix prevents collisions between sanitized names.
- Deleted and renamed events keep the existing reconciliation. For a rename, both the old and new relative paths enter the debounce table; the old absolute state key is removed when the old path no longer exists. A deleted path is also removed from the startup set described below.
- Directory junctions and symbolic links are skipped: enumeration does not recurse into directories with the `ReparsePoint` attribute, and files with the `ReparsePoint` attribute are ignored. The watcher logs one warning per session if a reparse point is skipped. This is a limitation, not a guarantee for arbitrary junction graphs.
- The `FileSystemWatcher.Error` event is registered. On `InternalBufferOverflowException`, the watcher logs `[warn] watcher buffer overflow; scheduling a full rescan` and sets a flag that makes the main loop perform a full recursive scan on its next iteration.

#### Safe first run and `-InitialPull`

The first-run push is removed. The watcher never calls `POST /script-sync-api/push`. The old `-IsRescan` branch that triggered the initial push is removed; first contact is decided only by whether the file has no saved `known` hash. The startup scan records the set of full paths that exist at startup in `$global:startupFiles` before processing them. The `-InitialPull` switch applies only to paths in that set, so a file created while the watcher is running is never overwritten by an initial pull. On first contact the watcher obtains the remote hash from `GET /script-sync-api/status?job=<mapped job>`; `/pull` is called only for the `-InitialPull` case below.

First-contact behavior for a file with no `known` hash:

| Condition | Watcher action |
|---|---|
| Mapped job does not exist on Jenkins (`404 JOB_NOT_FOUND`) | Log `[skip] job '<job>' does not exist on Jenkins; not creating it.` once per file and reason per session. Leave state empty; rescans re-check in case the job is created later. |
| Job exists but is not inline (`definitionType` other than `inline`) | Log `[skip] job '<job>' is not inline` once per file and reason per session. Leave state empty; rescans re-check. |
| Job exists, remote hash equals local hash | Seed `known = localHash`, save state, log `[seed] '<file>' already matches job '<job>'; no action.` No API mutation. |
| Job exists, remote hash differs from local hash | Call `POST /script-sync-api/report` with the local script and absolute local path. On `REPORTED`, set `known = remoteHash`, `pendingProposedHash = localHash`, `pendingId`, and `pendingBaseHash = remoteHash`, then save state. Log `[report] initial difference for '<file>' -> job '<job>'; waiting for review.` Never overwrite the local file or the Jenkins script. |
| `-InitialPull` is set, the path was present at startup, and the job exists and is inline | Call `GET /script-sync-api/pull`, write the remote script over the local file while preserving the local UTF-8 BOM state, seed `known = remoteHash`, clear pending fields, save state, and log `[pull] initial sync of '<file>' from job '<job>'.` |
| `-InitialPull` is set but the path was created after startup | Use the normal first-contact rules above; never pull over a newly created local file. |

Report errors on first contact are handled without losing data:

- `JOB_NOT_FOUND`: log the skip line, leave state empty, retry on rescan.
- `UNSUPPORTED`: log the non-inline skip line, leave state empty, retry on rescan.
- `UNCHANGED`: the remote script changed to match local between `status` and `report`; set `known = localHash`, clear pending fields, save state, and log `[seed] '<file>' matches job '<job>'; no action.`
- `LIMIT_REACHED` or `TOO_LARGE`: log `[error]` once per file and reason per session, leave state empty, retry on rescan.
- `UNAUTHORIZED`: log the auth hint once per session and return. The watcher keeps running with backoff.
- Network failure, malformed response, or any other error: log `[error]` once per file and reason per session, leave state empty, and retry on rescan.

After first contact, the existing state machine is unchanged:

| Local file | Jenkins script | Action |
|---|---|---|
| Changed | Unchanged | `[report]` pending change |
| Unchanged | Changed | `[pull]` local update |
| Changed | Changed | `[conflict]` VS Code diff once per revision pair |
| Same | Same | No action |

Pending/dismissed/conflict state handling, BOM preservation, empty-file skip, non-inline skip, debounce, rescan, backoff, delete/rename reconciliation, temp cleanup, and the `[wait]`, `[dismissed]`, and `[conflict]` logs remain as in 1.0.0. The watcher version string and the state payload version become `2.0.0`.

#### Watcher logging changes

- `[report]`, `[pull]`, `[conflict]`, `[wait]`, `[dismissed]`, and `[deleted]` lines use the relative path instead of only the file name.
- Skip lines are deduplicated per file and reason per session to avoid rescan spam.
- The startup banner prints the auth mode (`device token` or `legacy Basic`), the watch folder, the state file, and the token file path (never the token).
- The token is never printed, including in error output.

---

## Data Model

### `SyncDevice`

| Field | Type | Persisted | Rules |
|---|---|---|---|
| `id` | `String` | Yes | Random UUID, unique, immutable, used in URLs and audit lines. |
| `name` | `String` | Yes | 1 to 128 characters, no ISO control characters. Duplicate names are allowed; the id is the identity. |
| `tokenHash` | `String` | Yes | Lowercase hex SHA-256 of the full raw token, 64 characters. Never the raw token. |
| `createdAt` | `long` | Yes | Epoch millis. |
| `createdBy` | `String` | Yes | Jenkins user id of the admin who generated the enrollment code. |
| `revoked` | `boolean` | Yes | `false` on creation. |
| `revokedAt` | `long` | Yes | `0` while active. |
| `revokedBy` | `String` | Yes | Empty while active; Jenkins user id after revocation. |
| `lastUsedAt` | `long` | Yes | `0` until first successful authentication; updated on device authentication and persisted at most every five minutes per device. |

`SyncDevice` has a no-argument constructor and getters/setters for XStream. It exposes `getShortId()` returning the first eight characters of the id for display. It has no field that can hold a raw token.

### `EnrollmentCode`

| Field | Type | Persisted | Rules |
|---|---|---|---|
| `codeHash` | `String` | Yes | Lowercase hex SHA-256 of the canonical 32-character uppercase Crockford Base32 code, 64 characters. |
| `createdAt` | `long` | Yes | Epoch millis. |
| `expiresAt` | `long` | Yes | `createdAt + 15 minutes`. |
| `createdBy` | `String` | Yes | Jenkins user id of the generating admin. |
| `consumedAt` | `long` | Yes | `0` while active; set to the successful enrollment time. Consumed codes are rejected. |

`EnrollmentCode` has a no-argument constructor and getters/setters. It has no field that can hold a raw code.

### `PluginImpl` storage

| Field | Type | Default when absent | Notes |
|---|---|---|---|
| `changes` | `Map<String, PendingChange>` | Empty `LinkedHashMap` | Unchanged. |
| `devices` | `List<SyncDevice>` | Empty `ArrayList` | Maximum 100 entries including revoked devices. |
| `enrollmentCode` | `EnrollmentCode` | `null` | At most one active code. |

New synchronized helpers on `PluginImpl`:

- `listDevices()` returns an immutable snapshot sorted active first, then by `createdAt` descending.
- `findDevice(String id)` returns the device or `null`.
- `findActiveDeviceByTokenHash(String hash)` iterates active devices and compares hashes with `MessageDigest.isEqual` over decoded bytes; it does not use a hash-map lookup.
- `putDeviceNoSave(SyncDevice)` and `removeDeviceNoSave(String id)`.
- `getEnrollmentCode()` and `setEnrollmentCodeNoSave(EnrollmentCode)`.
- `touchDeviceNoSave(String id, long now)`.
- `deviceCount()` and `oldestRevokedDevice()`.

All multi-step mutations run under `SyncAuthService.DEVICE_LOCK` and call `save()` once. A failed save is surfaced to the caller and rolled back in memory where possible.

### Bounds and cleanup

| Constant | Value | Purpose |
|---|---|---|
| `MAX_DEVICES` | 100 | Caps XML growth and device sprawl. |
| `MAX_DEVICE_NAME_LENGTH` | 128 | Caps stored and displayed names. |
| `ENROLLMENT_TTL_MS` | 900000 (15 minutes) | Enrollment code lifetime. |
| `MAX_ENROLLMENT_FAILURES` | 10 | Failed attempts allowed per window. |
| `FAILED_ENROLLMENT_WINDOW_MS` | 60000 | Sliding window for the failure throttle. |
| `LAST_USED_SAVE_INTERVAL_MS` | 300000 (5 minutes) | Limits XML writes caused by `lastUsedAt`. |
| `TOKEN_BYTES` | 32 | Device token entropy (256 bits). |
| `CODE_BYTES` | 20 | Enrollment code entropy (160 bits). |
| `MAX_TOKEN_HEADER_LENGTH` | 128 | Rejects oversized headers before hashing. |

When `devices.size() >= MAX_DEVICES` at enrollment, the service removes the oldest revoked device (by `revokedAt`, then `createdAt`) and saves before adding the new device. If every device is active, enrollment fails with `409 DEVICE_LIMIT_REACHED`. Consumed or expired enrollment codes are cleared when a new code is generated and when the plugin starts; an unexpired active code is retained across a restart until it expires or is replaced.

---

## API Contracts

### Common rules

- Base path: `/script-sync-api`.
- POST bodies are JSON only. A non-JSON `Content-Type` returns `415 UNSUPPORTED_MEDIA_TYPE`. Bodies over 2 MB return `413 TOO_LARGE`.
- Error bodies for responses generated by the plugin are `{"status": "<CODE>", "message": "<human readable>"}`. The no-credentials case is denied by Jenkins and keeps Jenkins's existing 403 response body.
- Device authentication uses the header `X-Script-Sync-Token`. Header names are case-insensitive.
- Admin authentication uses the existing Jenkins session or HTTP Basic user-plus-API-token authentication.
- Responses that contain a token or enrollment code set `Cache-Control: no-store`.
- Error messages and logs never contain a token, code, or full script body.

### `POST /script-sync-api/enroll`

Unauthenticated machine endpoint. The one-time code is the credential.

Request:

```json
{
  "code": "7K3M-9Q2X-4B8F-6H1J-5N0P-2R7T-8V3W-6Y4Z",
  "deviceName": "WORKSTATION-01"
}
```

Successful response (`200`):

```json
{
  "status": "ENROLLED",
  "deviceId": "3f0c2f5e-7f5a-4a3e-9f0e-2b6f3c1d4e5f",
  "deviceName": "WORKSTATION-01",
  "token": "pss_AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",
  "createdAt": 1766000000000
}
```

Behavior:

- `code` and `deviceName` are required and must be JSON strings. Missing, non-string, blank, or out-of-range values return `400 BAD_REQUEST` before an attempt is counted.
- The code is normalized by trimming, removing `-` and whitespace, and uppercasing. It must match `^[0-9A-HJKMNP-TV-Z]{32}$` (Crockford Base32 without I, L, O, or U).
- The device name is trimmed and must be 1 to 128 characters with no ISO control characters.
- A structurally valid code that has no active code, is expired, is already consumed, or does not match the stored hash returns `401 INVALID_CODE` with a uniform message that does not reveal which condition failed.
- A full device list returns `409 DEVICE_LIMIT_REACHED`.
- More than 10 failed authorization attempts in 60 seconds returns `429 TOO_MANY_ATTEMPTS` with `Retry-After` set to the remaining seconds in the window (at most 60).
- A persistence failure returns `500 ERROR` with `status=ERROR` and does not leave a usable device or a consumed code.
- The raw token appears only in this response. The raw code is never stored.

### `POST /script-sync-api/revoke`

Admin-only endpoint. Device tokens receive `403 FORBIDDEN`.

Request:

```json
{
  "deviceId": "3f0c2f5e-7f5a-4a3e-9f0e-2b6f3c1d4e5f"
}
```

Successful response (`200`):

```json
{
  "status": "REVOKED",
  "deviceId": "3f0c2f5e-7f5a-4a3e-9f0e-2b6f3c1d4e5f",
  "alreadyRevoked": false
}
```

Behavior:

- A missing or blank `deviceId` returns `400 BAD_REQUEST`.
- An unknown id returns `404 DEVICE_NOT_FOUND`.
- Revoking an already revoked device returns `200` with `alreadyRevoked = true` and does not change the timestamp.
- A persistence failure returns `500 ERROR` with `status=ERROR` and leaves the device active.
- The change is persisted before the response is sent, so the next device request fails with `401`.

### Existing endpoints and authorization matrix

| Endpoint | Method | Admin session or Basic | Device token | Notes |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Allowed | Allowed | Returns job names, hashes, definition types, and actionable changes. |
| `/script-sync-api/status?job=X` | GET | Allowed | Allowed | Returns one job's hash and actionable changes. |
| `/script-sync-api/pull?job=X` | GET | Allowed | Allowed | Returns the current inline script. |
| `/script-sync-api/report` | POST | Allowed | Allowed | Creates or refreshes a pending change. `reportedBy` is `device:<name>` for devices. |
| `/script-sync-api/push` | POST | Allowed | `403 FORBIDDEN` | Admin only. |
| `/script-sync-api/dismiss` | POST | Allowed | `403 FORBIDDEN` | Admin only. |
| `/script-sync-api/revoke` | POST | Allowed | `403 FORBIDDEN` | Admin only. |
| `/script-sync-api/enroll` | POST | Any caller with a valid code | Not applicable | The code is the credential; no session or token is required. |

Existing response shapes and status mappings for admin requests are unchanged. `statusCodeFor` is extended only with the new codes: `UNAUTHORIZED` 401, `FORBIDDEN` 403, `DEVICE_NOT_FOUND` 404, `DEVICE_LIMIT_REACHED` 409, `INVALID_CODE` 401, `TOO_MANY_ATTEMPTS` 429. `doEnroll` and `doRevoke` respond with HTTP 500 and `status=ERROR` directly on persistence failure; the existing endpoints keep the 1.0.0 mapping where `ERROR` is HTTP 400.

### CSRF handling

Browser dashboard forms (`generateCode`, `revoke-<id>`, `prune`, `push`, `dismiss`) keep the existing hidden crumb field and `@POST` methods. The REST API is exempted from the browser crumb filter by a new `@Extension` class `ScriptSyncCrumbExclusion extends hudson.security.csrf.CrumbExclusion` that calls `chain.doFilter` and returns `true` for request paths starting with `/script-sync-api/` after removing the context path. This is required because device requests are anonymous and carry no session crumb. The exemption is safe because every endpoint authenticates itself, mutating endpoints require `application/json` (a cross-origin form cannot send that content type without a CORS preflight), and Jenkins does not enable permissive CORS for these endpoints. Admin browser sessions remain protected on all dashboard pages.

---

## Jenkins Setup UI

### Dashboard changes

`SyncDashboard/index.jelly` adds a **Device enrollment** section at the top of the page, before the existing actionable/total counts and filter toolbar. The section includes the explanation, the generate form, the setup command, and the device table described in [Jenkins setup UI](#jenkins-setup-ui). The existing review table, filter links, prune form, and result alert remain in place and unchanged. `SyncDashboard` gains:

- `getDevices()` returning `PluginImpl.listDevices()`.
- `getDeviceLimit()` returning `SyncAuthService.MAX_DEVICES`.
- `getEnrollmentTtlMinutes()` returning `15`.
- `getJenkinsRootUrl()` using `Jenkins.getRootUrlFromRequest()` with a fallback to `Jenkins.getRootUrl()`, always ending with `/`.
- `getSetupCommand()` returning the PowerShell command with the root URL trimmed of its trailing slash.
- `formatLastUsed(long)` returning `Never` for zero and the existing timestamp format otherwise.
- `doGenerateCode(StaplerRequest, StaplerResponse)` annotated `@POST`, requiring `ADMINISTER`, setting no-store headers, and returning a `GeneratedCode` view object. `GeneratedCode` is a static nested view class with getters `getCode()`, `getExpiresAt()`, `getJenkinsUrl()`, and `getSetupCommand()`. Following the existing `ChangeDetail` pattern, Stapler renders `SyncDashboard/GeneratedCode/index.jelly`.
- `doRevokeDevice(StaplerRequest, StaplerResponse)` annotated `@POST`, requiring `ADMINISTER`, reading `deviceId`, calling `SyncAuthService.revoke`, and redirecting to `/manage/script-sync/` with `result` and `message` parameters. A successful revoke redirects with `result=OK` and a message naming the device; an unknown id redirects with `result=ERROR` and the `DEVICE_NOT_FOUND` message; a persistence failure redirects with `result=ERROR` and a save-failure message.

### One-time code page

`SyncDashboard/GeneratedCode/index.jelly` renders:

- A success heading.
- The code in a `<code class="script-sync-code">` block.
- The expiry timestamp using the dashboard formatter.
- The Jenkins root URL.
- The setup command in a `<pre class="script-sync-command">` block.
- A warning that the code is shown once, expires after 15 minutes, and is typed interactively by the wizard.
- A **Back to Script Sync** link.

The page has `permission="hudson.model.Hudson.ADMINISTER"`, uses `escape-by-default`, and is only reachable as the POST response. A GET to the generated-code path is not routed.

### Device table and revoke action

The table renders active devices first; active rows show status **ACTIVE**. Each active row has a revoke form with a unique name `revoke-<deviceId>`, a hidden `deviceId`, a CSRF crumb, and a confirmation dialog. Revoked rows show `REVOKED`, the revocation timestamp, and the revoking admin, with no form. The table shows **Never** for `lastUsedAt == 0`. Device names are escaped by Jelly; no raw HTML is emitted.

### Styling

Add to `script-sync.css`:

- `.script-sync-setup` for section spacing.
- `.script-sync-code` for a monospace, selectable code block with letter spacing.
- `.script-sync-command` for a monospace command block with wrapping.
- `.script-sync-devices` for table cell alignment.
- `.script-sync-muted` for secondary text.

The additions use the same colors and spacing conventions as the existing dashboard. No existing class is renamed or removed.

---

## Watcher Setup Wizard

The wizard is described in [Watcher setup wizard](#watcher-setup-wizard-watchersetupps1). Implementation requirements:

- PowerShell 5.1 compatible syntax only. Do not use PowerShell 7-only operators such as `??`, `?.`, or ternary expressions. `Get-ChildItem -File` is available in 5.1 and is allowed.
- `[CmdletBinding()]` and the parameters in the table above.
- `$ErrorActionPreference = 'Stop'` with explicit `try/catch` around network calls.
- UTF-8 request bodies as byte arrays, matching the existing watcher.
- `ConvertFrom-SecureString` output written with ASCII encoding and no trailing newline.
- No token or code in `Write-Host`, `Write-Verbose`, exception messages, or the config file.
- The config and token files are written only after a successful enrollment and a successful token test.
- Exit code 0 on success; exit code 1 on any handled failure.

The token file is protected by DPAPI user scope. The wizard does not modify NTFS ACLs automatically because localized account names make `icacls` brittle; documentation recommends storing the file outside shared or cloud-synced folders and gives an optional `icacls` example. The token file is not portable to another Windows user or machine, and the watcher reports a clear error if decryption fails.

---

## Watcher Runtime Changes

The runtime behavior is specified in [Watcher runtime](#watcher-runtime-watcherwatcherps1). Additional implementation requirements:

- Keep the existing functions `Get-ScriptHash`, `Read-TextFileWithRetry`, `Test-Utf8Bom`, `Write-TextFilePreserveEncoding`, `Load-State`, `Save-State`, `Remove-OldTempFiles`, `Show-VsCodeDiff`, `Clear-PendingFields`, `Open-Conflict`, `Pull-RemoteChange`, and `Report-LocalChange`, adapting their parameters for relative paths and the new auth mode. Keep the `code --diff` invocation and its fallback message, the empty-file skip, and BOM-preserving writes unchanged.
- Add `Get-GroovyFiles` as the shared recursive directory walker used by the initial scan, periodic rescan, and overflow rescan, skipping reparse points.
- Replace `Get-JobNameForFile` with `Get-MappingForFile` returning both the resolved job name and whether a `JobMap` entry or derivation was used.
- Keep the existing debounce table keyed by relative path, so nested files with the same base name do not collide.
- Keep the existing backoff calculation. Auth failures count as API failures and produce the one-time auth hint.
- Keep the existing `finally` cleanup for watcher disposal, event unregistration, temp-file removal, and state save.
- Remove the `-IsRescan` first-contact branch and the `POST /script-sync-api/push` call entirely. The watcher uses only `jobs`, `status`, `pull`, and `report`; first contact is decided only by the saved `known` hash and the startup set rules.
- Keep `-InitialPull` as a switch and gate it with the startup path set described above.
- Print `Pipeline Script Sync watcher v2.0.0` at startup.
- Save state with `version = '2.0.0'`.

---

## Versioning, Build, and Distribution

- `pipeline-script-sync/pom.xml`: set `<changelist>2.0.0</changelist>`. The Maven artifact and HPI become `pipeline-script-sync-2.0.0.hpi`.
- `watcher/watcher.ps1`: set `$watcherVersion = '2.0.0'`.
- `dist/`: keep `pipeline-script-sync-1.0.0.hpi` unchanged. The build adds `dist/pipeline-script-sync-2.0.0.hpi` and never deletes older artifacts. The new HPI is produced by `build.ps1`, not hand-edited, and is committed with the release following the 1.0.0 precedent.
- `build.ps1`: verified unchanged. It resolves the version from `pom.xml`, builds `target/pipeline-script-sync-2.0.0.hpi`, and copies it to `dist/pipeline-script-sync-2.0.0.hpi` with `Copy-Item -Force` for that exact filename. It does not enumerate or delete other files in `dist/`.
- `build.bat`: verified unchanged. It forwards all arguments to `build.ps1`.
- Release verification: after `.\build.ps1 -SkipTests`, both `dist/pipeline-script-sync-1.0.0.hpi` and `dist/pipeline-script-sync-2.0.0.hpi` exist, and `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi` exists.
- `.gitignore`: add `watcher/config.json.state.json`, `watcher/config.json.bak-*`, and `watcher/*.token.bak-*`. The existing `*.token` rule already covers the token file itself. Do not add a `dist/` ignore rule for 2.0.0; the release artifact must be addable.

---

## Files To Change

### New files

| Path | Purpose |
|---|---|
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDevice.java` | Persisted device model with token hash and revocation metadata. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/EnrollmentCode.java` | Persisted one-time code model with hash, expiry, and consumption. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncActor.java` | Admin or device principal passed to `SyncService`. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java` | Code generation, enrollment, device authentication, revocation, throttling, cleanup. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncCrumbExclusion.java` | Exempts `/script-sync-api/*` from browser crumb checks. |
| `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/GeneratedCode/index.jelly` | One-time enrollment code and setup command page. |
| `watcher/setup.ps1` | Interactive Windows enrollment wizard. |
| `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java` | Service-level enrollment, hashing, expiry, bounds, revocation tests. |
| `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java` | HTTP auth matrix, device scope, legacy admin auth, CSRF exemption tests. |
| `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java` | Setup section, code page, revoke form, and existing dashboard regression tests. |
| `docs/superpowers/specs/2026-12-17-pipeline-script-sync-2.0.0-design.md` | This design spec. |
| `dist/pipeline-script-sync-2.0.0.hpi` | Release artifact generated by `build.ps1` and committed with the release. |

### Modified files

| Path | Change |
|---|---|
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java` | Add `devices` and `enrollmentCode` fields, null-safe load, lookup/touch/trim helpers. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java` | Add `doEnroll` and `doRevoke`; resolve admin or device actors; enforce endpoint capabilities; extend status mapping. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java` | Add actor-aware `reportAs`; keep admin wrappers and admin checks for push/dismiss; include device identity in audit logs. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java` | Add device list, code generation, revoke action, setup command, and `GeneratedCode` view model. |
| `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/index.jelly` | Add the device enrollment section and device table without changing the review table or filters. |
| `pipeline-script-sync/src/main/webapp/css/script-sync.css` | Add setup, code, command, and device-table styles. |
| `watcher/watcher.ps1` | Device/legacy auth selection, recursive scan and watcher, relative-path job mapping, safe first run, no push, v2.0.0 state and logs. |
| `watcher/config.sample.json` | Replace the legacy sample with the device-token style and a nested `JobMap` example. |
| `pipeline-script-sync/pom.xml` | Set `<changelist>2.0.0</changelist>`. |
| `README.md` | New device onboarding, recursive mapping, first-run behavior, API auth matrix, legacy section, troubleshooting, code overview. |
| `docs/USAGE.md` | Vietnamese mirror of the README changes. |
| `CHANGELOG.md` | Add the 2.0.0 entry and upgrade notes. |
| `.gitignore` | Ignore watcher state and backup files. |

### Verified unchanged

| Path | Verification |
|---|---|
| `build.ps1` | Version resolution and `dist/` copy already support a new version without deleting old artifacts. |
| `build.bat` | Argument forwarding only. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncBannerDecorator.java` | Banner behavior is unchanged. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncBadgeAction.java` | Badge behavior is unchanged. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncActionFactory.java` | Badge registration is unchanged. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PendingChange.java` | The change model is unchanged. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ChangeStatus.java` | The lifecycle is unchanged. |
| `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/DiffService.java` | Diff rendering is unchanged. |
| `dist/pipeline-script-sync-1.0.0.hpi` | Kept byte-for-byte unchanged. |

---

## Testing Strategy

### Java automated tests

Tests use JUnit 4 and `JenkinsRule`, matching the existing suite. `DeviceAuthApiTest` and `SyncDashboardSetupUiTest` set up a dummy security realm and a `GlobalMatrixAuthorizationStrategy` that grants `ADMINISTER` only to the `admin` user, so anonymous device requests exercise the device path instead of the default unrestricted `JenkinsRule` security.

#### `DeviceEnrollmentTest`

| Test | Assertion |
|---|---|
| `enrollmentCodeIsOneTime` | Create a code, enroll once, assert `ENROLLED` and a token; enroll again with the same code and assert `INVALID_CODE`. |
| `expiredCodeIsRejected` | Create a code with a package-private overload that accepts `now` and `ttlMs`; use a past expiry; assert `INVALID_CODE`. |
| `newCodeInvalidatesPreviousCode` | Create code A, create code B, assert A fails and B succeeds. |
| `rawTokenAndCodeAreNotPersisted` | Enroll, call `PluginImpl.save()`, read `$JENKINS_HOME/plugins/pipeline-script-sync.xml`, assert it does not contain the raw token or raw code (with or without dashes), and assert it contains the token hash and code hash. |
| `deviceLimitPurgesOldestRevokedDevice` | Fill the store with 100 devices including one revoked; enroll; assert success and that the revoked device was removed. |
| `deviceLimitRejectsWhenAllDevicesAreActive` | Fill the store with 100 active devices; enroll; assert `DEVICE_LIMIT_REACHED` and HTTP 409 at the API layer. |
| `revokeBlocksImmediately` | Enroll, authenticate successfully, revoke, assert authentication fails and a second revoke returns `alreadyRevoked = true`. |
| `lastUsedAtUpdatesInMemory` | Enroll, authenticate, assert `lastUsedAt > 0`; do not assert the five-minute persistence interval. |
| `deviceNameValidation` | Reject blank names, names over 128 characters, and names with control characters; accept Unicode names without control characters. |

#### `DeviceAuthApiTest`

| Test | Assertion |
|---|---|
| `deviceCanCallJobsStatusPullAndReport` | Enroll a device, create a job, call the four allowed endpoints with `X-Script-Sync-Token`, assert 200 and expected bodies; assert the created pending change has `reportedBy` starting with `device:`. |
| `deviceCannotPushDismissOrRevoke` | Call `push`, `dismiss`, and `revoke` with a device token; assert 403 `FORBIDDEN` and no state change. |
| `revokedDeviceGets401` | Revoke through the admin API, call `jobs` with the old token, assert 401. |
| `legacyAdminApiTokenStillWorks` | Create an admin user with `ApiTokenProperty`, use `JenkinsRule.WebClient.withBasicApiToken`, call every existing endpoint including `push` and `dismiss`, assert existing success statuses. |
| `missingCredentialsStillForbidden` | Call `jobs` with no session and no token, assert 403, preserving 1.0.0 behavior. |
| `enrollWorksWithoutLoginWhenCsrfIsEnabled` | Set a `DefaultCrumbIssuer`, post JSON to `enroll` with no crumb and no session, assert 200; this proves the crumb exclusion. |
| `enrollRejectsMalformedJsonAndOversizedBody` | Assert 400 for malformed JSON and 413 for a body over 2 MB. |
| `enrollThrottleReturns429` | Record 10 failures, then assert the next enroll returns 429 with `Retry-After`. |
| `adminWinsWhenBothAdminAndDeviceHeadersPresent` | Send admin Basic auth plus a stale device header to `jobs`; assert 200 and admin behavior. |

#### `SyncDashboardSetupUiTest`

| Test | Assertion |
|---|---|
| `dashboardShowsEnrollmentSectionAndDeviceTable` | Load `/manage/script-sync/`, assert the **Device enrollment** heading, the `generateCode` form, and the empty-state or device table. |
| `generateCodeRendersCodeOnce` | Submit `generateCode`, assert the response contains a 32-character Crockford Base32 code displayed in eight groups of four and the setup command; assert the code is absent from the plugin XML. |
| `generatedCodeCanEnrollDevice` | Use the code from the generated page to enroll through the API, refresh the dashboard, assert the device appears with `ACTIVE`. |
| `revokeButtonRevokesDevice` | Click the revoke form for a device, assert the device is revoked in the store and a subsequent device API call returns 401. |
| `existingDashboardBehaviorStillWorks` | Assert `?status=PENDING` filtering, the `prune` form, the detail page, and push/dismiss forms still work; the existing `SyncServiceIntegrationTest` UI tests must pass unchanged. |

Existing `SyncServiceIntegrationTest` and `DiffServiceTest` must pass without modification. If `SyncService.report` gains an actor-aware overload, keep the existing public method signature as an admin-only wrapper so those tests compile and pass.

### Manual PowerShell verification

There is no PowerShell test harness in the repository. Run these checks on Windows 10 or 11 with Windows PowerShell 5.1 and a dev Jenkins started with `mvn hpi:run` at `http://localhost:8080/jenkins/`.

| Check | Steps | Expected |
|---|---|---|
| Fresh enrollment | Generate a code in the dashboard; run `.\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"`; enter the code and a device name. | Token file and config are created; the device appears in the dashboard; the token file contains hex ciphertext, not `pss_`; the config contains no token. |
| Code is one-time | Re-run setup with the same code. | `INVALID_CODE` message and exit code 1. |
| Expired code | Generate a code, wait 15 minutes, run setup. | `INVALID_CODE` message. |
| Config backup and confirmation | Run setup twice; answer `n` the first time, then `y` or use `-Force`. | Declining leaves the config unchanged; accepting creates a `config.json.bak-` timestamped backup and replaces the config. |
| Token test failure | Use a URL without the context path. | Setup reports the 404/HTML message before writing files. |
| Recursive mapping | Create `team/app/deploy.groovy` and a matching Jenkins folder job; run the watcher. | `[map]` and `[seed]` or `[report]` lines use `team/app/deploy`. |
| Missing job | Add `ghost.groovy` with no matching Jenkins job. | `[skip] job 'ghost' does not exist on Jenkins; not creating it.` No job is created. |
| First run with a difference | Edit a local file so it differs from an existing inline job; delete the state file; run the watcher. | `[report] initial difference`; a pending change appears in Jenkins; the local file and Jenkins script are unchanged. |
| First run with the same content | Use identical local and Jenkins content with no state. | `[seed]` and no pending change. |
| `-InitialPull` | Use a local file that differs from Jenkins; delete state; run with `-InitialPull`. | `[pull] initial sync`; the local file matches Jenkins and preserves its BOM state. |
| New file with `-InitialPull` | Start the watcher with `-InitialPull`, then create a new local file that differs from an existing job. | The new file is reported, not overwritten. |
| Revocation | Revoke the device in the dashboard while the watcher runs; edit a local file. | The watcher logs the auth hint and stops syncing; re-running setup with a new code and restarting restores syncing. |
| Legacy config | Use a 1.0.0 config with `UserId` and `ApiTokenEnv`; run the 2.0.0 watcher. | Existing Basic auth works; no device token is required. |
| Token portability | Copy the token file to another Windows user or machine and run the watcher. | Clear `cannot be decrypted` error; no stack trace with the token. |
| Nested rename and delete | Rename and delete nested files while the watcher runs. | State entries are reconciled; temp files are cleaned up on exit. |

### Build verification

1. Run `.\build.ps1 -SkipTests`.
2. Assert `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi` exists.
3. Assert `dist/pipeline-script-sync-2.0.0.hpi` exists.
4. Assert `dist/pipeline-script-sync-1.0.0.hpi` still exists and is unchanged.
5. Run `mvn -B test` in `pipeline-script-sync/` and confirm all existing and new tests pass.

---

## Documentation Plan

### `README.md`

- Update the artifact links and install instructions to `pipeline-script-sync-2.0.0.hpi`; keep a note that `dist/pipeline-script-sync-1.0.0.hpi` remains for legacy installations.
- Replace the API-token-first setup with **Enroll a device**:
  - Generate a code in **Manage Jenkins → Script Sync**.
  - Run `watcher\setup.ps1` with `-JenkinsUrl`.
  - Enter the code and device name interactively.
  - Explain the token file, DPAPI user scope, non-portability, storing the token file outside shared or cloud-synced folders, an optional `icacls` locking example, and the next run command.
- Document the new config fields and the nested `JobMap` examples.
- Document recursive watching, relative-path mapping, and the first-run table with `[seed]`, `[report]`, `[skip]`, and `-InitialPull`.
- Add an authorization column to the REST API table and document `enroll`, `revoke`, the `X-Script-Sync-Token` header, and the device-only endpoint set.
- Add a separate **Legacy setup (Jenkins user + API token)** section with the old `UserId` and `ApiTokenEnv` config, the `ADMINISTER` requirement, and a statement that it remains supported.
- Update troubleshooting with device token rejected, revoked device, DPAPI decryption failure, missing header at a reverse proxy, missing job, and nested mapping issues.
- Update the code overview with `SyncDevice`, `EnrollmentCode`, `SyncAuthService`, `SyncActor`, `ScriptSyncCrumbExclusion`, and `watcher/setup.ps1`.

### `docs/USAGE.md`

Mirror every README change in Vietnamese, keeping the same section order, tables, and legacy section. Keep the existing Vietnamese terminology and code examples.

### `CHANGELOG.md`

Add `## [2.0.0] - 2026-12-17` with:

- **Added:** device enrollment codes and device tokens, `setup.ps1`, revoke action and API, device setup section in the dashboard, recursive folder mapping, safe first-run reporting, new Java tests.
- **Changed:** watcher version 2.0.0, device-token configuration style, relative-path logging, state version, README/USAGE restructure, plugin version 2.0.0.
- **Security:** hash-only token and code storage, 15-minute one-time codes, device tokens limited to read and report, DPAPI token storage, constant-time hash comparison, enrollment throttling, CSRF exemption rationale for JSON-only API endpoints.
- **Upgrade notes:** existing 1.0.0 watcher configs keep working with admin Basic auth; existing endpoints and response shapes are unchanged for admins; the watcher no longer pushes on first run, so a first run with differences creates a pending change instead of overwriting Jenkins; run `setup.ps1` to adopt device tokens.
- Keep the 1.0.0 section unchanged and update the comparison links to include 2.0.0.

### `watcher/config.sample.json`

Replace the legacy sample with:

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

The sample explains through the README that `TokenFile` is created by `setup.ps1` and that a relative path is resolved next to the config file.

---

## Security Considerations

- **Token storage:** Only SHA-256 hashes of tokens and codes are persisted. The raw token exists in the enrollment response, the setup wizard's memory, and the DPAPI-protected token file. The raw code exists only in the one-time dashboard response and the wizard's memory.
- **Entropy:** Device tokens have 256 bits and enrollment codes have 160 bits from `SecureRandom`. Codes expire after 15 minutes and are single-use.
- **Comparison:** Token and code hash comparisons use `MessageDigest.isEqual` over decoded bytes, not string equality. Device lookup iterates at most 100 entries and compares hashes, avoiding a fast-path map lookup that could leak timing information.
- **Least privilege:** Device tokens can read pipeline scripts and report pending changes. They cannot push, dismiss, revoke, generate codes, or access the dashboard. A compromised device cannot modify Jenkins jobs directly; an admin must review and push.
- **Revocation:** Revocation is persisted before the response. Device authentication does not cache tokens. The report path re-checks device activity under the device lock before mutating.
- **Enrollment abuse:** A valid code is required, codes are short-lived and single-use, failures are throttled to 10 per 60 seconds, and error messages are uniform. The throttle is global and in memory; an attacker can delay enrollment for at most a minute, which is acceptable for a rare admin action.
- **CSRF:** Dashboard forms use Jenkins crumbs. The API is crumb-exempt because it is a machine API authenticated by Basic or device token, accepts JSON only, and does not enable permissive CORS. Cross-origin HTML forms cannot send `application/json` without a preflight. Admin browser sessions remain protected on dashboard pages.
- **Transport:** The watcher warns when a non-local Jenkins URL uses plain HTTP because the token or legacy API token is sent in a header. Documentation recommends HTTPS in production.
- **DPAPI:** The token file is encrypted for the current Windows user and machine. Copying it to another user or machine fails closed with a clear error. The file is not committed; `.gitignore` covers token and backup files.
- **Logging:** Audit lines contain device id, device name, admin id, job, and change id. They never contain tokens, codes, or script bodies. Device names are rejected if they contain control characters, preventing log injection.
- **Storage bounds:** The device list is capped at 100 and the enrollment code is a single slot. A device can create pending changes only within the existing 500-entry and 64-million-character storage caps. Revoked devices are retained for audit and purged only when enrolling at the cap.
- **XSS:** Jelly remains `escape-by-default='true'`. Device names and ids are escaped. The setup command and URL are escaped. No raw HTML is emitted for user-controlled values.
- **XML disclosure:** If the plugin XML is disclosed, an attacker sees token hashes, not tokens. Hashes are not usable as credentials. The enrollment code hash is also not usable without the raw code.

---

## Risks And Mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Recursive watching on a large tree causes high CPU or `FileSystemWatcher` buffer overflow. | Missed edits or slow sync. | Keep debounce and periodic rescan; handle the watcher `Error` event with a forced full rescan; skip reparse points; document that very large trees should use a narrower `WatchFolder` or a longer `RescanSec`. |
| Token leakage through config, state, logs, backups, or the plugin XML. | Unauthorized read access to pipeline scripts and pending-change spam. | Store only hashes; DPAPI token file; no token in logs or state; no-store on token responses; redaction tests; `.gitignore` for token and backup files; device tokens cannot push. |
| Backward-compatibility regression for 1.0.0 watchers and admin Basic auth. | Existing deployments stop syncing. | Admin-first auth resolution; keep all existing endpoint signatures and status mappings; keep the legacy config path; add a legacy API-token test; keep the existing integration suite green. |
| The first-run behavior change surprises users who relied on auto-push. | Local changes are not applied automatically; users think sync is broken. | Document the change in README, USAGE, CHANGELOG, and the first-run logs; use explicit `[report]` and `[seed]` messages; keep `-InitialPull` for the opposite bootstrap direction. |
| Enrollment endpoint brute force or denial of service. | Code guessing or enrollment lockout. | 160-bit codes, 15-minute expiry, one-time use, 10-per-minute throttle, uniform errors, audit logging. The lockout is bounded to one minute. |
| Plugin XML grows without bound as devices accumulate. | Slow saves and larger config. | 100-device cap, purge oldest revoked device on enrollment at the cap, single active code, lazy cleanup of consumed and expired codes, five-minute `lastUsedAt` persistence interval. |
| DPAPI token file is copied to another machine or user. | Watcher cannot start. | Fail with a clear message instructing the user to run `setup.ps1`; document non-portability; do not auto-copy the token. |
| Nested mapping ambiguity or legacy flat keys colliding across folders. | Wrong job targeted. | Deterministic lookup order; flat legacy keys apply only to root files; `[map]` logs; documentation with examples; no job creation for missing jobs. |
| CSRF exemption for the API is too broad. | Cross-site request could mutate state with an admin session. | JSON-only mutating endpoints; no permissive CORS; dashboard forms keep crumbs; the exemption is limited to `/script-sync-api/`; add an enrollment-with-CSRF test and keep existing push/dismiss tests. |
| Setup UI additions break the review dashboard or its tests. | Admins cannot review changes. | Additive Jelly only; keep existing form names and filter links; reuse existing CSS classes; run the existing UI tests unchanged; add setup-specific UI tests. |
| Device token scope is broader than some teams expect (all jobs). | A device can read every pipeline script. | Document that device tokens are global in Phase A; limit device tokens to read/report; per-device job scoping is explicitly deferred; recommend one device per machine and prompt revocation. |

---

## Decision Summary

- Adopt device enrollment with a one-time code and per-device tokens; keep admin Basic auth fully supported.
- Store only SHA-256 hashes of device tokens and enrollment codes; never persist raw secrets.
- Use 32 random bytes for tokens (`pss_` plus Base64 URL without padding, 47 characters, 256 bits) and 20 random bytes for codes (32 Crockford Base32 characters displayed in eight groups of four, 160 bits).
- Expire enrollment codes after 15 minutes, allow one active code, and consume the code on successful enrollment.
- Compare token and code hashes with `MessageDigest.isEqual` over decoded bytes.
- Allow device tokens only on `GET /jobs`, `GET /status`, `GET /pull`, and `POST /report`.
- Require `ADMINISTER` for `push`, `dismiss`, `revoke`, and code generation.
- Resolve admin authentication first, then device authentication; missing credentials remain `403` as in 1.0.0.
- Add `POST /script-sync-api/enroll` with JSON `{code, deviceName}` and a one-time token response.
- Add `POST /script-sync-api/revoke` with JSON `{deviceId}` for admins; revocation is immediate for subsequent requests.
- Throttle failed enrollment attempts to 10 per 60 seconds and return `429` with `Retry-After` set to the remaining seconds in the window.
- Persist devices and the enrollment code in the existing plugin XML through `PluginImpl`; cap devices at 100 and purge the oldest revoked device when enrolling at the cap.
- Update `lastUsedAt` in memory on authentication and persist it at most once every five minutes per device.
- Add a **Device enrollment** section to the existing dashboard with a generate-code form, one-time code page, setup command, and device table with revoke forms.
- Keep the existing review table, filters, prune, detail, push, and dismiss behavior unchanged.
- Add `ScriptSyncCrumbExclusion` for `/script-sync-api/*`; keep CSRF crumbs on all dashboard forms and JSON-only mutating API endpoints.
- Add `watcher/setup.ps1` with interactive prompts, DPAPI token storage in the sibling token file, config backup and confirmation, connection test, and clear error messages.
- Never pass the enrollment code on the command line; read it with `Read-Host -AsSecureString` and zero the unmanaged buffer.
- Write new-style configs with `JenkinsUrl`, `WatchFolder`, `TokenFile`, and optional `JobMap`, `DebounceMs`, and `RescanSec`; keep legacy `UserId` and `ApiTokenEnv` support.
- Make the watcher recursive with `IncludeSubdirectories = $true`; map relative paths without `.groovy` and with `/` separators to job full names.
- Keep `JobMap` as an override with relative-path keys and a root-only legacy flat-key fallback.
- Remove the watcher's first-run push. Seed on identical content, report on differences, skip missing or non-inline jobs, and never create jobs or overwrite either side.
- Keep `-InitialPull` as an explicit startup-only opt-in for files present at startup; never pull over files created while the watcher is running.
- Keep the existing state machine, debounce, rescan, backoff, BOM preservation, delete/rename handling, temp cleanup, and conflict behavior.
- Bump the plugin and watcher to 2.0.0; build `pipeline-script-sync-2.0.0.hpi`; keep `dist/pipeline-script-sync-1.0.0.hpi`.
- Verify `build.ps1` and `build.bat` need no change; they already copy a versioned artifact without deleting older ones.
- Update README, `docs/USAGE.md`, `CHANGELOG.md`, and `watcher/config.sample.json`; keep a separate legacy admin-token section.
- Add Java tests for enrollment one-time use and expiry, hash-only persistence, device endpoint scope, immediate revocation, legacy admin auth, storage bounds, CSRF exemption, and the setup UI; document manual PowerShell checks.

---

## Assumptions and Deferred Items

### Assumptions

- Jenkins has a security realm and authorization strategy that does not grant `ADMINISTER` to anonymous users. If Jenkins is configured with no security, anonymous users are already administrators and device-token distinctions are meaningless.
- The Jenkins root URL is configured, or the request-derived root URL is correct behind the reverse proxy. The setup command uses the same root URL the dashboard displays.
- A device token is intentionally global to all pipeline jobs in Phase A. Teams that need per-job scoping should use separate Jenkins instances or wait for Phase B.
- The 100-device cap is sufficient for Phase A. The constant is centralized so it can be raised later without a data migration.
- Revoked devices are retained for audit and purged only when enrolling at the cap. There is no automatic retention window in Phase A.
- The watcher's DPAPI token file is used only by the same Windows user on the same machine. Cross-machine use is intentionally unsupported.
- The enrollment code is typed interactively. Non-interactive or CI enrollment is intentionally unsupported because it would require putting the code on a command line or in a file.
- The watcher is a foreground PowerShell process. Service installation and scheduled tasks are out of scope.

### Deferred to Phase B or later

- Per-device job scoping and per-device permissions.
- Token rotation, token expiry, and device re-keying without re-enrollment.
- Multiple active enrollment codes or per-admin codes.
- Un-revoke and device deletion from the UI.
- Device list and creation APIs for automation.
- Non-Windows setup and watcher support.
- Export-all-to-folder or Git synchronization.
- Script validation and version history.
- Audit-log UI or export.

No open question blocks Phase A implementation. The decisions above are sufficient to write the implementation plan.
