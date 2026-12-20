# =====================================================================
# Pipeline Script Sync - local watcher
# Watches a folder of pipeline scripts and syncs them with Jenkins:
#   - local edits  -> reported to Jenkins as pending changes (reviewed there)
#   - remote edits -> pulled into the local files automatically
#   - both changed -> conflict: opens a VS Code diff for manual resolution
# Requires PowerShell 5.1+ (built into Windows). No extra installs.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File watcher.ps1 -Config config.json
#   powershell -ExecutionPolicy Bypass -File watcher.ps1 -Config config.json -InitialPull
#
# Config JSON fields (device token style, recommended):
#   JenkinsUrl   e.g. "https://jenkins.example.com/jenkins" (include context path)
#   WatchFolder  folder containing .groovy files (subfolders are watched recursively)
#   TokenFile    DPAPI-protected device token file created by setup.ps1;
#                a relative path is resolved next to the config file
#   JobMap       optional explicit map: { "team/app/deploy.groovy": "team/app/deploy" }
#                When omitted, the relative path without .groovy is the job name.
#   DebounceMs   how long to wait for edits to settle (default 2000)
#   RescanSec    periodic two-way rescan interval (default 30)
#
# Legacy admin style (still supported):
#   UserId       Jenkins user id with ADMINISTER permission
#   ApiTokenEnv  name of the env var holding the API token (never the token)
#
# Sync hashes/state are persisted next to the config file
# (<config>.state.json) so restarting the watcher does not blindly push
# local files over Jenkins.
# =====================================================================
param(
    [Parameter(Mandatory = $true)]
    [string]$Config,
    [switch]$InitialPull
)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$watcherVersion = '2.0.0'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

if (-not (Test-Path -LiteralPath $Config)) {
    throw "Config file not found: $Config"
}
$configPath = (Resolve-Path -LiteralPath $Config).Path
$cfg = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json

if (-not $cfg.JenkinsUrl -or -not $cfg.WatchFolder) {
    throw 'Config must define JenkinsUrl and WatchFolder.'
}
$jenkinsUrl = ([string]$cfg.JenkinsUrl).TrimEnd('/')
try {
    $parsedUrl = [Uri]$jenkinsUrl
    if (-not $parsedUrl.IsAbsoluteUri -or ($parsedUrl.Scheme -ne 'http' -and $parsedUrl.Scheme -ne 'https')) {
        throw 'invalid URL'
    }
} catch {
    throw "JenkinsUrl is not a valid http/https URL: $jenkinsUrl"
}
$isLocalHost = $parsedUrl.Host -eq 'localhost' -or $parsedUrl.Host -eq '127.0.0.1' -or $parsedUrl.Host -eq '::1'
if ($parsedUrl.Scheme -eq 'http' -and -not $isLocalHost) {
    Write-Host '[warn] JenkinsUrl uses plain HTTP; credentials are sent unencrypted. Use HTTPS for non-local Jenkins.'
}
$watchFolder = [string]$cfg.WatchFolder
if (-not (Test-Path -LiteralPath $watchFolder -PathType Container)) {
    throw "WatchFolder does not exist or is not a folder: $watchFolder"
}
$watchFolder = (Resolve-Path -LiteralPath $watchFolder).Path
$debounceMs = if ($cfg.DebounceMs) { [int]$cfg.DebounceMs } else { 2000 }
$rescanSec = if ($cfg.RescanSec) { [int]$cfg.RescanSec } else { 30 }
$configDir = Split-Path -Parent $configPath
$stateFile = Join-Path $configDir ((Split-Path -Leaf $configPath) + '.state.json')

$authMode = $null
$tokenFile = $null
$token = $null
if ($cfg.TokenFile) {
    $tokenFile = [string]$cfg.TokenFile
    if (-not [IO.Path]::IsPathRooted($tokenFile)) {
        $tokenFile = Join-Path $configDir $tokenFile
    }
    $tokenFile = [IO.Path]::GetFullPath($tokenFile)
    if (-not (Test-Path -LiteralPath $tokenFile)) {
        throw "Token file not found: $tokenFile. Run setup.ps1 to enroll this machine."
    }
    try {
        $cipherText = (Get-Content -LiteralPath $tokenFile -Raw).Trim()
        $secureToken = ConvertTo-SecureString -String $cipherText
        $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureToken)
        try {
            $token = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
        }
    } catch {
        throw 'The token file cannot be decrypted by this Windows user or on this machine. Run setup.ps1 again to enroll this machine.'
    }
    if (-not $token) {
        throw "Token file is empty: $tokenFile. Run setup.ps1 to enroll this machine."
    }
    if ($cfg.UserId) {
        Write-Host '[warn] TokenFile is set; legacy UserId/ApiTokenEnv fields are ignored.'
    }
    $authHeaders = @{ 'X-Script-Sync-Token' = $token }
    $authMode = 'device token'
} elseif ($cfg.UserId) {
    $userId = [string]$cfg.UserId
    $tokenEnvName = if ($cfg.ApiTokenEnv) { [string]$cfg.ApiTokenEnv } else { 'JENKINS_API_TOKEN' }
    $legacyToken = [Environment]::GetEnvironmentVariable($tokenEnvName)
    if (-not $legacyToken) {
        throw "Environment variable '$tokenEnvName' is not set. Set it to your Jenkins API token."
    }
    $pair = "$($userId):$($legacyToken)"
    $authHeaders = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair)) }
    $authMode = 'legacy Basic'
} else {
    throw 'Config must define either TokenFile (device token style) or UserId + ApiTokenEnv (legacy Basic style).'
}
$script:authHeaders = $authHeaders

$global:apiFailCount = 0
$global:fileStates = @{}
$global:pendingFiles = [hashtable]::Synchronized(@{})
$global:watcherSignals = [hashtable]::Synchronized(@{ overflow = $false })
$global:tempFiles = New-Object System.Collections.ArrayList
$global:startupFiles = New-Object 'System.Collections.Generic.HashSet[string]'
$global:loggedMessages = @{}
$global:authHintShown = $false
$global:reparseWarningShown = $false
$script:lastApiStatus = 0
$script:lastApiError = ''
$tempDir = Join-Path ([IO.Path]::GetTempPath()) 'pipeline-script-sync'

function Invoke-JenkinsApi {
    param(
        [string]$Method,
        [string]$Path,
        [string]$JsonBody,
        [hashtable]$Query
    )
    $url = "$jenkinsUrl/$Path"
    if ($Query) {
        $qs = ($Query.Keys | ForEach-Object { "$_=" + [Uri]::EscapeDataString([string]$Query[$_]) }) -join '&'
        if ($qs) { $url = "$url`?$qs" }
    }
    $script:lastApiStatus = 0
    $script:lastApiError = ''
    try {
        if ($JsonBody) {
            $bodyBytes = [Text.Encoding]::UTF8.GetBytes($JsonBody)
            $result = Invoke-RestMethod -Uri $url -Method $Method -Body $bodyBytes `
                -ContentType 'application/json; charset=utf-8' -Headers $script:authHeaders -TimeoutSec 30
        } else {
            $result = Invoke-RestMethod -Uri $url -Method $Method -Headers $script:authHeaders -TimeoutSec 30
        }
        $global:apiFailCount = 0
        return $result
    } catch {
        $global:apiFailCount = [int]$global:apiFailCount + 1
        $statusCode = 0
        try {
            if ($_.Exception.Response -and $_.Exception.Response.StatusCode) {
                $statusCode = [int]$_.Exception.Response.StatusCode
            }
        } catch {
            $statusCode = 0
        }
        $script:lastApiStatus = $statusCode
        $detail = $null
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            $detail = $_.ErrorDetails.Message
        }
        if (-not $detail) {
            $detail = $_.Exception.Message
        }
        $script:lastApiError = [string]$detail
        Write-Host ("[error] {0} {1} failed (HTTP {2}): {3}" -f $Method, $Path, $statusCode, $detail)
        if ($authMode -eq 'device token' -and ($statusCode -eq 401 -or $statusCode -eq 403) -and -not $global:authHintShown) {
            $global:authHintShown = $true
            Write-Host '[auth] device token rejected (revoked or invalid). Re-run setup.ps1 with a new enrollment code, then restart the watcher.'
        }
        return $null
    }
}

function Get-RelativePathForFile {
    param([string]$FilePath)
    $full = [IO.Path]::GetFullPath($FilePath)
    $root = [IO.Path]::GetFullPath($watchFolder).TrimEnd('\', '/')
    $rootPrefix = $root + [IO.Path]::DirectorySeparatorChar
    if ($full.StartsWith($rootPrefix, [StringComparison]::OrdinalIgnoreCase)) {
        $rel = $full.Substring($rootPrefix.Length)
    } else {
        $rel = [IO.Path]::GetFileName($full)
    }
    return ($rel.TrimStart('\', '/') -replace '\\', '/')
}

function Get-MappingForFile {
    param([string]$RelativePath)
    $normalized = (([string]$RelativePath) -replace '\\', '/').TrimStart('/')
    $lower = $normalized.ToLowerInvariant()
    $withoutExt = $normalized
    $withoutExtLower = $lower
    if ($lower.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
        $withoutExt = $normalized.Substring(0, $normalized.Length - 7)
        $withoutExtLower = $lower.Substring(0, $lower.Length - 7)
    }
    $derived = $withoutExt
    if ($cfg.JobMap) {
        $entries = @{}
        foreach ($prop in $cfg.JobMap.PSObject.Properties) {
            $key = (([string]$prop.Name) -replace '\\', '/').TrimStart('/')
            while ($key.StartsWith('./')) { $key = $key.Substring(2) }
            $entries[$key.ToLowerInvariant()] = [string]$prop.Value
        }
        $candidates = New-Object System.Collections.ArrayList
        $null = $candidates.Add($lower)
        $null = $candidates.Add($withoutExtLower)
        foreach ($candidate in $candidates) {
            if ($entries.ContainsKey($candidate)) {
                $value = (($entries[$candidate] -replace '\\', '/').Trim()).TrimStart('/')
                if ($value) {
                    return @{ jobName = $value; mapped = $true }
                }
            }
        }
    }
    return @{ jobName = $derived; mapped = $false }
}

function Get-GroovyFiles {
    param([string]$Root)
    $result = New-Object System.Collections.ArrayList
    $pending = New-Object System.Collections.Stack
    $pending.Push($Root)
    while ($pending.Count -gt 0) {
        $dir = [string]$pending.Pop()
        $children = @()
        try {
            $children = @(Get-ChildItem -LiteralPath $dir -Force -ErrorAction SilentlyContinue)
        } catch {
            continue
        }
        foreach ($child in $children) {
            $isReparse = ($child.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0
            if ($isReparse) {
                if (-not $global:reparseWarningShown) {
                    $global:reparseWarningShown = $true
                    Write-Host "[warn] skipping reparse point '$($child.FullName)' (junction or symbolic link)."
                }
                continue
            }
            if ($child.PSIsContainer) {
                $pending.Push($child.FullName)
            } elseif ($child.Name.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
                $null = $result.Add($child.FullName)
            }
        }
    }
    return $result
}

function Write-Once {
    param([string]$Key, [string]$Message)
    if (-not $global:loggedMessages.ContainsKey($Key)) {
        $global:loggedMessages[$Key] = $true
        Write-Host $Message
    }
}

function Get-ScriptHash {
    # SHA-256 lowercase hex over UTF-8 bytes, same as SyncService.scriptHash on Jenkins.
    param([string]$Text)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($Text)
        return ([BitConverter]::ToString($sha.ComputeHash($bytes))).Replace('-', '').ToLowerInvariant()
    } finally {
        $sha.Dispose()
    }
}

function Read-TextFileWithRetry {
    param([string]$Path)
    $lastError = $null
    for ($attempt = 0; $attempt -lt 5; $attempt++) {
        try {
            return [IO.File]::ReadAllText($Path)
        } catch {
            $lastError = $_
            Start-Sleep -Milliseconds 150
        }
    }
    throw $lastError
}

function Test-Utf8Bom {
    param([string]$Path)
    try {
        $fs = [IO.File]::OpenRead($Path)
        try {
            $b1 = $fs.ReadByte()
            $b2 = $fs.ReadByte()
            $b3 = $fs.ReadByte()
            return ($b1 -eq 0xEF -and $b2 -eq 0xBB -and $b3 -eq 0xBF)
        } finally {
            $fs.Dispose()
        }
    } catch {
        return $false
    }
}

function Write-TextFilePreserveEncoding {
    param([string]$Path, [string]$Text, [bool]$HadBom)
    $encoding = New-Object System.Text.UTF8Encoding($HadBom)
    [IO.File]::WriteAllText($Path, $Text, $encoding)
}

function Get-FileState {
    param([string]$Key)
    if (-not $global:fileStates.ContainsKey($Key)) {
        $global:fileStates[$Key] = @{
            known              = $null
            pendingProposedHash = $null
            pendingId          = $null
            pendingBaseHash    = $null
            dismissedHash      = $null
            conflictLocalHash  = $null
            conflictRemoteHash = $null
        }
    }
    return $global:fileStates[$Key]
}

function Load-State {
    if (-not (Test-Path -LiteralPath $stateFile)) {
        return
    }
    try {
        $loaded = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
        if ($loaded -and $loaded.files) {
            foreach ($prop in $loaded.files.PSObject.Properties) {
                $state = Get-FileState $prop.Name
                foreach ($field in @('known', 'pendingProposedHash', 'pendingId', 'pendingBaseHash',
                        'dismissedHash', 'conflictLocalHash', 'conflictRemoteHash')) {
                    $value = $prop.Value.PSObject.Properties[$field]
                    if ($value -and $value.Value) {
                        $state[$field] = [string]$value.Value
                    } else {
                        $state[$field] = $null
                    }
                }
            }
        }
    } catch {
        Write-Host "[warn] Could not load watcher state from $stateFile : $($_.Exception.Message)"
    }
}

function Save-State {
    try {
        $payload = @{ version = $watcherVersion; files = $global:fileStates }
        $json = $payload | ConvertTo-Json -Depth 6
        [IO.File]::WriteAllText($stateFile, $json, $utf8NoBom)
    } catch {
        Write-Host "[warn] Could not save watcher state to $stateFile : $($_.Exception.Message)"
    }
}

function Remove-OldTempFiles {
    if (-not (Test-Path -LiteralPath $tempDir)) {
        return
    }
    $cutoff = (Get-Date).AddDays(-1)
    Get-ChildItem -LiteralPath $tempDir -File -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -lt $cutoff } |
        ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue }
}

function Show-VsCodeDiff {
    param([string]$LocalPath, [string]$RemoteScript, [string]$JobName)
    if (-not (Test-Path -LiteralPath $tempDir)) {
        New-Item -ItemType Directory -Force -Path $tempDir | Out-Null
    }
    $safeName = ($JobName -replace '[^A-Za-z0-9._-]', '_')
    if ($safeName.Length -gt 60) {
        $safeName = $safeName.Substring(0, 60)
    }
    $tmp = Join-Path $tempDir ("$safeName.remote." + [Guid]::NewGuid().ToString('N').Substring(0, 8) + '.groovy')
    [IO.File]::WriteAllText($tmp, $RemoteScript, $utf8NoBom)
    $null = $global:tempFiles.Add($tmp)
    $codeCmd = Get-Command code -ErrorAction SilentlyContinue
    if ($codeCmd) {
        # Quote paths explicitly so spaces in WatchFolder/temp paths survive
        # Windows PowerShell 5.1 argument joining.
        $diffArgs = "--diff `"$tmp`" `"$LocalPath`""
        Start-Process -FilePath $codeCmd.Source -ArgumentList $diffArgs
    } else {
        Write-Host "[info] VS Code CLI not found; remote script saved to $tmp"
    }
}

function Clear-PendingFields {
    param($State)
    $State.pendingProposedHash = $null
    $State.pendingId = $null
    $State.pendingBaseHash = $null
}

function Open-Conflict {
    param([string]$DisplayPath, [string]$FilePath, [string]$JobName, [string]$LocalHash, [string]$RemoteHash, $State)
    if ($State.conflictLocalHash -eq $LocalHash -and $State.conflictRemoteHash -eq $RemoteHash) {
        return
    }
    $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $JobName }
    if (-not $pull) {
        return
    }
    $State.conflictLocalHash = $LocalHash
    $State.conflictRemoteHash = $RemoteHash
    Save-State
    Write-Host "[conflict] both sides changed for '$DisplayPath' (job '$JobName'); opening VS Code diff (once per revision pair)."
    Show-VsCodeDiff -LocalPath $FilePath -RemoteScript ([string]$pull.script) -JobName $JobName
}

function Pull-RemoteChange {
    param([string]$DisplayPath, [string]$FilePath, [string]$JobName, $State)
    $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $JobName }
    if (-not $pull) {
        return
    }
    Write-Host "[pull] remote change for job '$JobName' -> updating local file '$DisplayPath'."
    $hadBom = Test-Utf8Bom $FilePath
    Write-TextFilePreserveEncoding -Path $FilePath -Text ([string]$pull.script) -HadBom $hadBom
    $newHash = if ($pull.scriptHash) { [string]$pull.scriptHash } else { Get-ScriptHash ([string]$pull.script) }
    $State.known = $newHash
    Clear-PendingFields $State
    $State.dismissedHash = $null
    $State.conflictLocalHash = $null
    $State.conflictRemoteHash = $null
    Save-State
}

function Report-LocalChange {
    param([string]$DisplayPath, [string]$JobName, [string]$LocalScript, [string]$FilePath, [string]$LocalHash,
        [string]$RemoteHash, $State)
    Write-Host "[report] $DisplayPath -> job '$JobName'; reporting local change."
    $body = @{
        jobFullName = $JobName
        script      = $LocalScript
        localPath   = $FilePath
        note        = 'reported by watcher'
    } | ConvertTo-Json -Depth 3
    $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/report' -JsonBody $body
    if (-not $res) {
        return
    }
    Write-Host ("  -> {0} (id={1})" -f $res.status, $res.id)
    if ($res.status -eq 'REPORTED') {
        # Keep the Jenkins base hash as "known" and track the pending proposal
        # separately so a rescan does not pull the old script over local edits.
        $State.known = $RemoteHash
        $State.pendingProposedHash = $LocalHash
        $State.pendingId = [string]$res.id
        $State.pendingBaseHash = $RemoteHash
        $State.dismissedHash = $null
        Save-State
    } elseif ($res.status -eq 'UNCHANGED') {
        $State.known = $LocalHash
        Clear-PendingFields $State
        $State.dismissedHash = $null
        Save-State
    }
}

function Report-FirstContact {
    param([string]$DisplayPath, [string]$JobName, [string]$LocalScript, [string]$FilePath,
        [string]$LocalHash, [string]$RemoteHash, $State)
    $body = @{
        jobFullName = $JobName
        script      = $LocalScript
        localPath   = $FilePath
        note        = 'reported by watcher'
    } | ConvertTo-Json -Depth 3
    $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/report' -JsonBody $body
    if (-not $res) {
        $code = [int]$script:lastApiStatus
        if ($code -ne 401 -and $code -ne 403) {
            Write-Once -Key ("error|" + $FilePath + "|firstreport|" + $code) `
                -Message "[error] initial report for '$DisplayPath' -> job '$JobName' failed (HTTP $code); will retry on rescan."
        }
        return
    }
    $status = [string]$res.status
    if ($status -eq 'REPORTED') {
        $State.known = $RemoteHash
        $State.pendingProposedHash = $LocalHash
        $State.pendingId = [string]$res.id
        $State.pendingBaseHash = $RemoteHash
        $State.dismissedHash = $null
        Save-State
        Write-Host "[report] initial difference for '$DisplayPath' -> job '$JobName'; waiting for review."
    } elseif ($status -eq 'UNCHANGED') {
        $State.known = $LocalHash
        Clear-PendingFields $State
        $State.dismissedHash = $null
        Save-State
        Write-Once -Key ("seed|" + $FilePath) `
            -Message "[seed] '$DisplayPath' matches job '$JobName'; no action."
    } elseif ($status -eq 'JOB_NOT_FOUND') {
        Write-Once -Key ("skip|" + $FilePath + "|missing") `
            -Message "[skip] job '$JobName' does not exist on Jenkins; not creating it."
    } elseif ($status -eq 'UNSUPPORTED') {
        Write-Once -Key ("skip|" + $FilePath + "|noninline") `
            -Message "[skip] job '$JobName' is not inline"
    } elseif ($status -eq 'UNAUTHORIZED' -or $status -eq 'FORBIDDEN') {
        # Invoke-JenkinsApi already logged the one-time auth hint.
    } else {
        Write-Once -Key ("error|" + $FilePath + "|firstreport|" + $status) `
            -Message "[error] initial report for '$DisplayPath' -> job '$JobName' failed: $status; will retry on rescan."
    }
}

function Sync-OneFile {
    param([string]$FilePath)

    $fullPath = [IO.Path]::GetFullPath($FilePath)
    $fileName = [IO.Path]::GetFileName($fullPath)
    if (-not $fileName.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
        return
    }
    $stateKey = $fullPath
    $relativePath = Get-RelativePathForFile $fullPath
    $mapping = Get-MappingForFile $relativePath
    $jobName = [string]$mapping.jobName
    $baseName = [IO.Path]::GetFileNameWithoutExtension($fileName)
    if ($jobName -ne $baseName) {
        Write-Once -Key ("map|" + $fullPath) -Message "[map] '$relativePath' -> job '$jobName'."
    }
    if (-not (Test-Path -LiteralPath $fullPath)) {
        Write-Host "[deleted] local file '$relativePath' no longer exists; dropping saved state."
        $null = $global:startupFiles.Remove($stateKey)
        if ($global:fileStates.ContainsKey($stateKey)) {
            $global:fileStates.Remove($stateKey)
            Save-State
        }
        return
    }
    try {
        $localScript = Read-TextFileWithRetry $fullPath
    } catch {
        Write-Host "[warn] Could not read '$relativePath' (file locked?): $($_.Exception.Message)"
        return
    }
    if ([string]::IsNullOrWhiteSpace($localScript)) {
        Write-Host "[skip] '$relativePath' is empty; ignoring until it has content."
        return
    }
    $localHash = Get-ScriptHash $localScript
    $state = Get-FileState $stateKey

    $status = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/status' -Query @{ job = $jobName }
    if (-not $status) {
        $statusCode = [int]$script:lastApiStatus
        if ($statusCode -eq 404) {
            Write-Once -Key ("skip|" + $fullPath + "|missing") `
                -Message "[skip] job '$jobName' does not exist on Jenkins; not creating it."
        } elseif ($statusCode -ne 401 -and $statusCode -ne 403) {
            Write-Once -Key ("error|" + $fullPath + "|status|" + $statusCode) `
                -Message "[error] could not read status for job '$jobName' (HTTP $statusCode); will retry on rescan."
        }
        return
    }
    if ([string]$status.definitionType -ne 'inline') {
        Write-Once -Key ("skip|" + $fullPath + "|noninline") `
            -Message "[skip] job '$jobName' is not inline"
        return
    }
    $remoteHash = [string]$status.scriptHash
    $actionable = @()
    if ($status.actionableChanges) {
        $actionable = @($status.actionableChanges)
    }

    # 1) Already in sync.
    if ($remoteHash -eq $localHash) {
        $firstMatch = (-not $state.known)
        $changed = $false
        if ($state.known -ne $localHash) { $state.known = $localHash; $changed = $true }
        if ($state.pendingProposedHash -or $state.dismissedHash -or $state.conflictLocalHash) {
            Clear-PendingFields $state
            $state.dismissedHash = $null
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            $changed = $true
        }
        if ($changed) { Save-State }
        if ($firstMatch) {
            Write-Once -Key ("seed|" + $fullPath) `
                -Message "[seed] '$relativePath' already matches job '$jobName'; no action."
        }
        return
    }

    # 2) Waiting for review on Jenkins (never pull over pending local edits).
    if ($state.pendingProposedHash) {
        $match = $null
        foreach ($c in $actionable) {
            if ([string]$c.proposedHash -eq [string]$state.pendingProposedHash) {
                $match = $c
                break
            }
        }
        if ($match) {
            if ($state.pendingBaseHash -and $remoteHash -ne [string]$state.pendingBaseHash) {
                Clear-PendingFields $state
                Open-Conflict -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName `
                    -LocalHash $localHash -RemoteHash $remoteHash -State $state
            } else {
                Write-Host "[wait] '$relativePath' (job '$jobName') has pending change id=$($state.pendingId); waiting for review on Jenkins."
            }
            return
        }
        # Change is no longer actionable (dismissed/removed). Keep local file.
        Clear-PendingFields $state
        $state.dismissedHash = $localHash
        Save-State
        Write-Host "[dismissed] pending change for '$relativePath' (job '$jobName') is no longer active; keeping local file."
        return
    }

    # 3) Local edit was dismissed earlier: do not auto-pull/report until it changes.
    if ($state.dismissedHash) {
        if ($state.dismissedHash -eq $localHash) {
            if ($state.known -and $remoteHash -eq $state.known) {
                return
            }
            Open-Conflict -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName `
                -LocalHash $localHash -RemoteHash $remoteHash -State $state
        } else {
            $state.dismissedHash = $null
            Save-State
        }
        return
    }

    # 4) Conflict resolution detection: user edited local file after conflict diff.
    if ($state.conflictLocalHash) {
        if ($localHash -ne $state.conflictLocalHash -and $remoteHash -eq $state.conflictRemoteHash) {
            # Local was edited to resolve the conflict: adopt current remote as base.
            $state.known = $remoteHash
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            Save-State
        } elseif ($localHash -eq $state.conflictLocalHash -and $remoteHash -eq $state.conflictRemoteHash) {
            return
        } else {
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            Save-State
        }
    }

    $known = $state.known

    # 5) First contact: the job exists and is inline, and the hashes differ.
    #    -InitialPull applies only to files present at watcher startup.
    if (-not $known) {
        if ($InitialPull -and $global:startupFiles.Contains($fullPath)) {
            $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $jobName }
            if (-not $pull) {
                $pullCode = [int]$script:lastApiStatus
                if ($pullCode -ne 401 -and $pullCode -ne 403) {
                    Write-Once -Key ("error|" + $fullPath + "|initialpull|" + $pullCode) `
                        -Message "[error] initial pull of '$relativePath' from job '$jobName' failed (HTTP $pullCode); will retry on rescan."
                }
                return
            }
            Write-Host "[pull] initial sync of '$relativePath' from job '$jobName'."
            $hadBom = Test-Utf8Bom $fullPath
            Write-TextFilePreserveEncoding -Path $fullPath -Text ([string]$pull.script) -HadBom $hadBom
            $state.known = if ($pull.scriptHash) { [string]$pull.scriptHash } else { Get-ScriptHash ([string]$pull.script) }
            Clear-PendingFields $state
            $state.dismissedHash = $null
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            Save-State
            return
        }
        Report-FirstContact -DisplayPath $relativePath -JobName $jobName -LocalScript $localScript `
            -FilePath $fullPath -LocalHash $localHash -RemoteHash $remoteHash -State $state
        return
    }

    # 6) Normal two-way state machine.
    if ($remoteHash -ne $known -and $localHash -eq $known) {
        Pull-RemoteChange -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName -State $state
        return
    }
    if ($remoteHash -eq $known -and $localHash -ne $known) {
        Report-LocalChange -DisplayPath $relativePath -JobName $jobName -LocalScript $localScript `
            -FilePath $fullPath -LocalHash $localHash -RemoteHash $remoteHash -State $state
        return
    }
    if ($remoteHash -ne $known -and $localHash -ne $known) {
        Open-Conflict -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName `
            -LocalHash $localHash -RemoteHash $remoteHash -State $state
        return
    }
    # Known hash changed remotely or locally in an unexpected way: resync base.
    if ($remoteHash -eq $localHash) {
        $state.known = $localHash
        Save-State
    }
}

Load-State
Remove-OldTempFiles

Write-Host "Pipeline Script Sync watcher v$watcherVersion"

# Initial pass: process every file currently under WatchFolder. First contact
# is decided per file by the saved known hash; local files are never pushed.
# Startup set: only files that exist now may be overwritten by -InitialPull.
$initialFiles = @(Get-GroovyFiles -Root $watchFolder)
foreach ($f in $initialFiles) {
    $null = $global:startupFiles.Add([IO.Path]::GetFullPath([string]$f))
}
foreach ($f in $initialFiles) {
    try {
        Sync-OneFile -FilePath ([string]$f)
    } catch {
        Write-Host "[error] $($_.Exception.Message)"
    }
}

$watcher = New-Object System.IO.FileSystemWatcher
$watcher.Path = $watchFolder
$watcher.Filter = '*.groovy'
$watcher.IncludeSubdirectories = $true
$watcher.NotifyFilter = [IO.NotifyFilters]'FileName, LastWrite, Size'
$watcher.EnableRaisingEvents = $true

Write-Host ''
Write-Host 'Pipeline Script Sync watcher running:'
Write-Host "  Jenkins : $jenkinsUrl"
Write-Host "  Auth    : $authMode"
Write-Host "  Folder  : $watchFolder"
Write-Host "  State   : $stateFile"
if ($tokenFile -and $authMode -eq 'device token') {
    Write-Host "  Token   : $tokenFile"
}
Write-Host "  Debounce: ${debounceMs}ms   Rescan: ${rescanSec}s"
Write-Host 'Press Ctrl+C to stop.'

$eventAction = {
    $name = ([string]$Event.SourceEventArgs.Name) -replace '\\', '/'
    $name = $name.TrimStart('/')
    $oldName = $null
    $oldNameProp = $Event.SourceEventArgs.PSObject.Properties['OldName']
    if ($oldNameProp -and $oldNameProp.Value) {
        $oldName = ([string]$oldNameProp.Value) -replace '\\', '/'
        $oldName = $oldName.TrimStart('/')
    }
    $tbl = $Event.MessageData
    [System.Threading.Monitor]::Enter($tbl.SyncRoot)
    try {
        if ($name) { $tbl[$name] = Get-Date }
        if ($oldName -and $oldName -ne $name) { $tbl[$oldName] = Get-Date }
    } finally {
        [System.Threading.Monitor]::Exit($tbl.SyncRoot)
    }
}
Register-ObjectEvent $watcher Changed -SourceIdentifier 'PipelineScriptSync.Changed' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null
Register-ObjectEvent $watcher Created -SourceIdentifier 'PipelineScriptSync.Created' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null
Register-ObjectEvent $watcher Deleted -SourceIdentifier 'PipelineScriptSync.Deleted' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null
Register-ObjectEvent $watcher Renamed -SourceIdentifier 'PipelineScriptSync.Renamed' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null

$errorAction = {
    if ($Event.SourceEventArgs.Exception -is [System.IO.InternalBufferOverflowException]) {
        Write-Host '[warn] watcher buffer overflow; scheduling a full rescan'
        $signals = $Event.MessageData
        $signals['overflow'] = $true
    }
}
Register-ObjectEvent $watcher Error -SourceIdentifier 'PipelineScriptSync.Error' `
    -MessageData $global:watcherSignals -Action $errorAction | Out-Null

$lastRescan = Get-Date
$currentRescanSec = $rescanSec

try {
    while ($true) {
        Start-Sleep -Milliseconds 500
        $now = Get-Date

        $names = @()
        [System.Threading.Monitor]::Enter($global:pendingFiles.SyncRoot)
        try {
            $names = @($global:pendingFiles.Keys)
        } finally {
            [System.Threading.Monitor]::Exit($global:pendingFiles.SyncRoot)
        }
        foreach ($name in $names) {
            $due = $false
            [System.Threading.Monitor]::Enter($global:pendingFiles.SyncRoot)
            try {
                if ($global:pendingFiles.ContainsKey($name)) {
                    $t = $global:pendingFiles[$name]
                    if (($now - $t).TotalMilliseconds -ge $debounceMs) {
                        $global:pendingFiles.Remove($name)
                        $due = $true
                    }
                }
            } finally {
                [System.Threading.Monitor]::Exit($global:pendingFiles.SyncRoot)
            }
            if ($due) {
                $path = Join-Path $watchFolder ($name -replace '/', '\')
                try {
                    Sync-OneFile -FilePath $path
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
        }

        $overflow = $false
        if ($global:watcherSignals['overflow']) {
            $global:watcherSignals['overflow'] = $false
            $overflow = $true
        }
        if ($overflow -or ($now - $lastRescan).TotalSeconds -ge $currentRescanSec) {
            $lastRescan = $now
            foreach ($f in @(Get-GroovyFiles -Root $watchFolder)) {
                try {
                    Sync-OneFile -FilePath ([string]$f)
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
            $failCount = [int]$global:apiFailCount
            if ($failCount -gt 0) {
                $exp = [Math]::Pow(2, [Math]::Min($failCount, 4))
                $currentRescanSec = [int][Math]::Min($rescanSec * $exp, 300)
            } else {
                $currentRescanSec = $rescanSec
            }
        }
    }
} finally {
    try {
        if ($watcher) {
            $watcher.EnableRaisingEvents = $false
            $watcher.Dispose()
        }
    } catch {
    }
    foreach ($id in @('PipelineScriptSync.Changed', 'PipelineScriptSync.Created',
            'PipelineScriptSync.Deleted', 'PipelineScriptSync.Renamed', 'PipelineScriptSync.Error')) {
        try {
            Unregister-Event -SourceIdentifier $id -ErrorAction SilentlyContinue
        } catch {
        }
    }
    foreach ($tmp in @($global:tempFiles)) {
        try {
            if ($tmp -and (Test-Path -LiteralPath $tmp)) {
                Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
            }
        } catch {
        }
    }
    Save-State
}
