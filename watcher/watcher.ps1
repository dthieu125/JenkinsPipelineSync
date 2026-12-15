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
#
# Config JSON fields:
#   JenkinsUrl   e.g. "http://localhost:8080"
#   UserId       Jenkins user id, e.g. "admin"
#   ApiTokenEnv  name of the env var holding the API token (never the token)
#   WatchFolder  folder containing one .groovy file per job
#   JobMap       optional explicit map: { "deploy.groovy": "folder/deploy" }
#                When omitted, file base name == job name.
#   DebounceMs   how long to wait for edits to settle (default 2000)
#   RescanSec    periodic two-way rescan interval (default 30)
# =====================================================================
param(
    [Parameter(Mandatory = $true)]
    [string]$Config
)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

if (-not (Test-Path -LiteralPath $Config)) {
    throw "Config file not found: $Config"
}
$cfg = Get-Content -LiteralPath $Config -Raw | ConvertFrom-Json

$jenkinsUrl = $cfg.JenkinsUrl.TrimEnd('/')
$userId = $cfg.UserId
$watchFolder = $cfg.WatchFolder
$debounceMs = if ($cfg.DebounceMs) { [int]$cfg.DebounceMs } else { 2000 }
$rescanSec = if ($cfg.RescanSec) { [int]$cfg.RescanSec } else { 30 }

$token = [Environment]::GetEnvironmentVariable($cfg.ApiTokenEnv)
if (-not $token) {
    throw "Environment variable '$($cfg.ApiTokenEnv)' is not set. Set it to your Jenkins API token."
}
$pair = "$($userId):$($token)"
$basicAuth = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))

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
    try {
        if ($JsonBody) {
            return Invoke-RestMethod -Uri $url -Method $Method -Body $JsonBody `
                -ContentType 'application/json' -Headers @{ Authorization = $basicAuth }
        }
        return Invoke-RestMethod -Uri $url -Method $Method -Headers @{ Authorization = $basicAuth }
    } catch {
        Write-Host ("[warn] {0} {1} failed: {2}" -f $Method, $Path, $_.Exception.Message)
        return $null
    }
}

function Get-JobNameForFile {
    param([string]$FileName)
    if ($cfg.JobMap) {
        $prop = $cfg.JobMap.PSObject.Properties[$FileName]
        if ($prop) {
            return $prop.Value
        }
    }
    return [IO.Path]::GetFileNameWithoutExtension($FileName)
}

function Get-ScriptHash {
    # SHA-256 hex, same as Jenkins Util.getDigestOf over UTF-8 bytes.
    param([string]$Text)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($Text)
        return ([BitConverter]::ToString($sha.ComputeHash($bytes))).Replace('-', '').ToLowerInvariant()
    } finally {
        $sha.Dispose()
    }
}

function Show-VsCodeDiff {
    param([string]$LocalPath, [string]$RemoteScript)
    $tmp = [IO.Path]::GetTempFileName()
    [IO.File]::WriteAllText($tmp, $RemoteScript)
    $codeCmd = Get-Command code -ErrorAction SilentlyContinue
    if ($codeCmd) {
        Start-Process -FilePath $codeCmd.Source -ArgumentList @('--diff', "`"$tmp`"", "`"$LocalPath`"")
    } else {
        Write-Host "[info] VS Code CLI not found; remote script saved to $tmp"
    }
}

function Sync-OneFile {
    param([string]$FilePath, [switch]$IsRescan)

    $fileName = [IO.Path]::GetFileName($FilePath)
    $jobName = Get-JobNameForFile $fileName
    $localScript = [IO.File]::ReadAllText($FilePath)
    $localHash = Get-ScriptHash $localScript
    $stateKey = $FilePath

    $status = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/status' -Query @{ job = $jobName }
    if (-not $status) {
        return
    }
    if ($status.definitionType -ne 'inline') {
        return
    }
    $remoteHash = $status.scriptHash

    $known = $null
    if ($global:lastKnownHashes.ContainsKey($stateKey)) {
        $known = $global:lastKnownHashes[$stateKey]
    }

    # 1) In sync -> nothing to do.
    if ($remoteHash -eq $localHash) {
        $global:lastKnownHashes[$stateKey] = $localHash
        return
    }

    if ($null -eq $known) {
        # First contact in this session: adopt whichever side changed.
        # On the initial rescan we treat the local file as authoritative
        # once (push), afterwards the state machine below takes over.
        if ($IsRescan) {
            Write-Host "[push] initial sync of '$fileName' -> job '$jobName'."
            $body = @{ jobFullName = $jobName; script = $localScript } | ConvertTo-Json -Depth 3
            $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/push' -JsonBody $body
            if ($res -and $res.status -eq 'APPLIED') {
                $global:lastKnownHashes[$stateKey] = $localHash
            }
        } else {
            # Local edit reported for review instead of a blind push.
            Write-Host "[report] local edit of '$jobName' -> reporting to Jenkins."
            $body = @{
                jobFullName = $jobName
                script      = $localScript
                localPath   = $FilePath
                note        = 'reported by watcher'
            } | ConvertTo-Json -Depth 3
            $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/report' -JsonBody $body
            if ($res) {
                Write-Host ("  -> {0} (id={1})" -f $res.status, $res.id)
                $global:lastKnownHashes[$stateKey] = $localHash
            }
        }
        return
    }

    if ($remoteHash -ne $known -and $localHash -eq $known) {
        # Only remote changed -> pull into the local file.
        $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $jobName }
        if ($pull) {
            Write-Host "[pull] remote change for '$jobName' -> updating local file."
            [IO.File]::WriteAllText($FilePath, $pull.script)
            $global:lastKnownHashes[$stateKey] = (Get-ScriptHash $pull.script)
        }
        return
    }

    if ($remoteHash -eq $known -and $localHash -ne $known) {
        # Only local changed -> report for review.
        Write-Host "[report] local edit of '$jobName' -> reporting to Jenkins."
        $body = @{
            jobFullName = $jobName
            script      = $localScript
            localPath   = $FilePath
            note        = 'reported by watcher'
        } | ConvertTo-Json -Depth 3
        $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/report' -JsonBody $body
        if ($res) {
            Write-Host ("  -> {0} (id={1})" -f $res.status, $res.id)
            $global:lastKnownHashes[$stateKey] = $localHash
        }
        return
    }

    # 4) Both sides changed since our last sync -> conflict.
    Write-Host "[conflict] both sides changed for '$jobName'; opening VS Code diff."
    $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $jobName }
    if ($pull) {
        Show-VsCodeDiff -LocalPath $FilePath -RemoteScript $pull.script
    }
}

$global:lastKnownHashes = @{}
$global:pendingFiles = @{}

# Initial pass: every local file is authoritative once, so local scripts
# land on Jenkins on the first run; afterwards two-way sync takes over.
$initialFiles = Get-ChildItem -LiteralPath $watchFolder -Filter '*.groovy' -File -ErrorAction SilentlyContinue
foreach ($f in $initialFiles) {
    try {
        Sync-OneFile -FilePath $f.FullName -IsRescan
    } catch {
        Write-Host "[error] $($_.Exception.Message)"
    }
}

$watcher = New-Object System.IO.FileSystemWatcher
$watcher.Path = $watchFolder
$watcher.Filter = '*.groovy'
$watcher.IncludeSubdirectories = $false
$watcher.EnableRaisingEvents = $true

Write-Host ''
Write-Host 'Pipeline Script Sync watcher running:'
Write-Host "  Jenkins : $jenkinsUrl"
Write-Host "  Folder  : $watchFolder"
Write-Host "  Debounce: ${debounceMs}ms   Rescan: ${rescanSec}s"
Write-Host 'Press Ctrl+C to stop.'

Register-ObjectEvent $watcher Changed -Action {
    $global:pendingFiles[$Event.SourceEventArgs.Name] = Get-Date
} | Out-Null
Register-ObjectEvent $watcher Created -Action {
    $global:pendingFiles[$Event.SourceEventArgs.Name] = Get-Date
} | Out-Null

$lastRescan = Get-Date

while ($true) {
    Start-Sleep -Milliseconds 500
    $now = Get-Date

    foreach ($name in @($global:pendingFiles.Keys)) {
        $t = $global:pendingFiles[$name]
        if (($now - $t).TotalMilliseconds -ge $debounceMs) {
            $global:pendingFiles.Remove($name)
            $path = Join-Path $watchFolder $name
            if (Test-Path -LiteralPath $path) {
                try {
                    Sync-OneFile -FilePath $path
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
        }
    }

    if (($now - $lastRescan).TotalSeconds -ge $rescanSec) {
        $lastRescan = $now
        foreach ($f in (Get-ChildItem -LiteralPath $watchFolder -Filter '*.groovy' -File -ErrorAction SilentlyContinue)) {
            try {
                Sync-OneFile -FilePath $f.FullName
            } catch {
                Write-Host "[error] $($_.Exception.Message)"
            }
        }
    }
}
