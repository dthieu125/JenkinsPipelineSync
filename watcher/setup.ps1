# =====================================================================
# Pipeline Script Sync - device enrollment wizard
# Generates a one-time code in Jenkins (Manage Jenkins > Script Sync),
# enrolls this Windows workstation, stores the device token with Windows
# DPAPI (current user, current machine), tests the token, and writes a
# 2.0.0-style watcher config. Requires Windows PowerShell 5.1+.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "https://jenkins.example.com/jenkins"
#   powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "..." -WatchFolder "C:\work\scripts" -DeviceName "WORKSTATION-01"
#
# The enrollment code is never accepted as a parameter and is never written
# to disk or printed. The device token is never printed.
# =====================================================================
[CmdletBinding()]
param(
    [string]$JenkinsUrl,
    [string]$WatchFolder,
    [string]$DeviceName,
    [string]$Config,
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function Stop-WithError {
    param([string]$Message)
    Write-Host "[error] $Message"
    exit 1
}

function Stop-AfterEnrollment {
    # Used for every failure after Jenkins created the device: the device
    # stays enrolled, so always tell the admin how to revoke it.
    param([string]$Message, [string]$DeviceName, [string]$DeviceId)
    Write-Host "[error] $Message"
    $label = $null
    if ($DeviceName -and $DeviceId) { $label = "Device '$DeviceName' (id $DeviceId)" }
    elseif ($DeviceId) { $label = "Device id $DeviceId" }
    elseif ($DeviceName) { $label = "Device '$DeviceName'" }
    if ($label) {
        Write-Host "[action] $label was enrolled on Jenkins but this machine is not configured."
    }
    if ($DeviceId) {
        Write-Host "[action] Revoke device id $DeviceId in Manage Jenkins -> Script Sync, then run setup.ps1 again."
    } else {
        Write-Host '[action] Check Manage Jenkins -> Script Sync for a newly enrolled device and revoke it, then run setup.ps1 again.'
    }
    exit 1
}

function Write-FileAtomically {
    # Write to a temp file in the destination folder, then replace/move it,
    # so a crash never leaves a half-written config or token file.
    param([string]$Path, [string]$Content, [Text.Encoding]$Encoding)
    $dir = Split-Path -Parent $Path
    $tmp = Join-Path $dir ('.' + (Split-Path -Leaf $Path) + '.tmp.' + [Guid]::NewGuid().ToString('N'))
    $backup = $tmp + '.bak'
    try {
        [IO.File]::WriteAllText($tmp, $Content, $Encoding)
        if (Test-Path -LiteralPath $Path -PathType Leaf) {
            # File.Replace is atomic; an explicit backup path is required
            # because an empty/null backup path is rejected by .NET.
            [IO.File]::Replace($tmp, $Path, $backup)
        } else {
            [IO.File]::Move($tmp, $Path)
        }
    } finally {
        foreach ($leftover in @($tmp, $backup)) {
            try {
                if (Test-Path -LiteralPath $leftover -PathType Leaf) {
                    Remove-Item -LiteralPath $leftover -Force -ErrorAction SilentlyContinue
                }
            } catch {
            }
        }
    }
}

function Resolve-FullPath {
    param([string]$Path)
    if ([IO.Path]::IsPathRooted($Path)) {
        return [IO.Path]::GetFullPath($Path)
    }
    return [IO.Path]::GetFullPath((Join-Path (Get-Location).Path $Path))
}

function Invoke-SetupHttp {
    param(
        [string]$Method,
        [string]$Url,
        [string]$JsonBody,
        [hashtable]$Headers
    )
    try {
        $params = @{
            Uri             = $Url
            Method          = $Method
            UseBasicParsing = $true
            TimeoutSec      = 30
            ErrorAction     = 'Stop'
        }
        if ($Headers) { $params['Headers'] = $Headers }
        if ($JsonBody) {
            $params['ContentType'] = 'application/json; charset=utf-8'
            $params['Body'] = [Text.Encoding]::UTF8.GetBytes($JsonBody)
        }
        $response = Invoke-WebRequest @params
        return @{ ok = $true; status = [int]$response.StatusCode; body = [string]$response.Content; err = $null }
    } catch {
        $errorMessage = $_.Exception.Message
        $status = 0
        $body = ''
        try {
            if ($_.Exception.Response) {
                $status = [int]$_.Exception.Response.StatusCode
                $stream = $_.Exception.Response.GetResponseStream()
                if ($stream) {
                    $reader = New-Object System.IO.StreamReader($stream)
                    try { $body = $reader.ReadToEnd() } finally { $reader.Dispose() }
                }
            }
        } catch {
            # Keep the original transport error.
        }
        if (-not $body -and $_.ErrorDetails -and $_.ErrorDetails.Message) {
            $body = [string]$_.ErrorDetails.Message
        }
        return @{ ok = $false; status = $status; body = $body; err = $errorMessage }
    }
}

# 1) Validate URL, watch folder, device name, and the config path.
if (-not $JenkinsUrl) {
    $JenkinsUrl = Read-Host 'Jenkins URL including context path (for example https://jenkins.example.com/jenkins)'
}
$JenkinsUrl = ([string]$JenkinsUrl).Trim().TrimEnd('/')
$parsedUrl = $null
if (-not [Uri]::TryCreate($JenkinsUrl, [UriKind]::Absolute, [ref]$parsedUrl) -or
        ($parsedUrl.Scheme -ne 'http' -and $parsedUrl.Scheme -ne 'https')) {
    # Never echo the URL: it may contain userinfo credentials.
    Stop-WithError 'JenkinsUrl must be an absolute http or https URL (for example https://jenkins.example.com/jenkins).'
}
if ($parsedUrl.UserInfo -or $parsedUrl.Query -or $parsedUrl.Fragment) {
    Stop-WithError 'JenkinsUrl must not contain credentials (userinfo), a query string, or a fragment. Remove them; this wizard enrolls a device token instead.'
}
$isLocalHost = $false
$parsedHost = $parsedUrl.Host.Trim('[', ']')
if ($parsedHost -eq 'localhost') {
    $isLocalHost = $true
} else {
    $parsedIp = $null
    if ([Net.IPAddress]::TryParse($parsedHost, [ref]$parsedIp)) {
        $isLocalHost = [Net.IPAddress]::IsLoopback($parsedIp)
    }
}
if ($parsedUrl.Scheme -eq 'http' -and -not $isLocalHost) {
    Write-Host '[warn] JenkinsUrl uses plain HTTP; the device token travels unencrypted. Use HTTPS for non-local Jenkins.'
}

if (-not $WatchFolder) {
    $WatchFolder = Read-Host 'Watch folder (existing folder containing .groovy pipeline scripts)'
}
$WatchFolder = ([string]$WatchFolder).Trim()
if (-not $WatchFolder -or -not (Test-Path -LiteralPath $WatchFolder -PathType Container)) {
    Stop-WithError "WatchFolder does not exist or is not a directory: $WatchFolder"
}
$WatchFolder = (Resolve-Path -LiteralPath $WatchFolder).Path

if (-not $DeviceName) {
    $DeviceName = Read-Host "Device name [$env:COMPUTERNAME]"
    if (-not $DeviceName -or -not ([string]$DeviceName).Trim()) {
        $DeviceName = $env:COMPUTERNAME
    }
}
$DeviceName = ([string]$DeviceName).Trim()
if ($DeviceName.Length -lt 1 -or $DeviceName.Length -gt 128 -or ($DeviceName -match '[\x00-\x1F\x7F]')) {
    Stop-WithError 'The device name must be 1 to 128 characters and contain no control characters.'
}

if (-not $Config) {
    $Config = Join-Path $PSScriptRoot 'config.json'
}
$configPath = Resolve-FullPath $Config
$tokenFile = $configPath + '.token'

# 2) Preflight: the config and token locations must be writable before the
#    one-time code is asked for or consumed (a code is single use).
$configDir = Split-Path -Parent $configPath
if (-not (Test-Path -LiteralPath $configDir -PathType Container)) {
    Stop-WithError "Config folder does not exist: $configDir"
}
foreach ($targetPath in @($configPath, $tokenFile)) {
    if (Test-Path -LiteralPath $targetPath -PathType Leaf) {
        try {
            $targetAttrs = [IO.File]::GetAttributes($targetPath)
        } catch {
            Stop-WithError "Cannot inspect '$targetPath': $($_.Exception.Message)"
        }
        if (($targetAttrs -band [IO.FileAttributes]::ReadOnly) -ne 0) {
            Stop-WithError "File is read-only: $targetPath"
        }
        try {
            $probeStream = [IO.File]::Open($targetPath, [IO.FileMode]::Open, [IO.FileAccess]::Write, [IO.FileShare]::ReadWrite)
            $probeStream.Dispose()
        } catch {
            Stop-WithError "File is not writable: $targetPath ($($_.Exception.Message))"
        }
    }
}
$probePath = Join-Path $configDir ('.setup-write-test.' + [Guid]::NewGuid().ToString('N'))
try {
    [IO.File]::WriteAllText($probePath, 'probe')
} catch {
    Stop-WithError "Config folder is not writable: $configDir ($($_.Exception.Message))"
} finally {
    try {
        if (Test-Path -LiteralPath $probePath) { Remove-Item -LiteralPath $probePath -Force -ErrorAction SilentlyContinue }
    } catch {
    }
}

# 2b) Existing-config confirmation happens before any enrollment request.
$existingConfig = $null
if (Test-Path -LiteralPath $configPath -PathType Leaf) {
    if (-not $Force) {
        $answer = Read-Host 'The config file exists. Replace it? A backup will be saved beside it [y/N]'
        $answerNorm = ''
        if ($answer) { $answerNorm = ([string]$answer).Trim().ToLowerInvariant() }
        if ($answerNorm -ne 'y' -and $answerNorm -ne 'yes') {
            Write-Host 'Aborted; no changes were made.'
            exit 1
        }
    }
    try {
        $existingConfig = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
    } catch {
        Write-Host "[warn] Existing config could not be parsed; its settings will not be copied: $($_.Exception.Message)"
        $existingConfig = $null
    }
}

# Prompt for the code with a SecureString and clear the unmanaged buffer.
$secureCode = Read-Host 'Enrollment code' -AsSecureString
$bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureCode)
try {
    $plainCode = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    $secureCode.Dispose()
    $secureCode = $null
}
$code = (($plainCode -replace '[\s-]', '')).ToUpperInvariant()
$plainCode = $null
if ($code -notmatch '^[0-9A-HJKMNP-TV-Z]{32}$') {
    Stop-WithError 'The enrollment code must be 32 Crockford Base32 characters (letters and digits, excluding I, L, O, and U), optionally separated by dashes.'
}

# 3) Enroll (no authentication header; the one-time code is the credential).
$enrollBody = @{ code = $code; deviceName = $DeviceName } | ConvertTo-Json -Depth 3 -Compress
$code = $null
try {
    $enroll = Invoke-SetupHttp -Method 'POST' -Url "$JenkinsUrl/script-sync-api/enroll" -JsonBody $enrollBody
} finally {
    $enrollBody = $null
}
if (-not $enroll.ok) {
    $status = $enroll.status
    if ($status -eq 0) {
        Stop-WithError "Cannot reach Jenkins at the configured URL: $($enroll.err). Check the URL, VPN, and certificate trust."
    }
    if ($status -eq 401) {
        Stop-WithError 'The enrollment code is invalid, expired, or already used. Generate a new code in Manage Jenkins -> Script Sync.'
    }
    if ($status -eq 409) {
        Stop-WithError 'The Jenkins device limit has been reached. Revoke unused devices and generate a new code.'
    }
    if ($status -eq 429) {
        Stop-WithError 'Too many failed enrollment attempts. Wait one minute and try again.'
    }
    if ($status -eq 403) {
        Stop-WithError 'Jenkins rejected the enrollment request. Check reverse-proxy rules and CSRF settings.'
    }
    $isHtml = ($enroll.body -and $enroll.body.TrimStart().StartsWith('<'))
    if ($status -eq 404 -or $isHtml) {
        Stop-WithError 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
    }
    $apiStatus = ''
    try {
        $parsedError = $enroll.body | ConvertFrom-Json
        if ($parsedError -and $parsedError.status) { $apiStatus = [string]$parsedError.status }
    } catch {
    }
    if ($apiStatus) {
        Stop-WithError "Enrollment failed (HTTP $status, $apiStatus)."
    }
    Stop-WithError "Enrollment failed (HTTP $status)."
}

# 4) Parse the success response; never print the token. From here on every
#    failure reports the enrolled device so it can be revoked.
if ($enroll.body -and $enroll.body.TrimStart().StartsWith('<')) {
    Stop-AfterEnrollment 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
}
$enrolled = $null
try {
    $enrolled = $enroll.body | ConvertFrom-Json
} catch {
    Stop-AfterEnrollment 'Jenkins returned an unexpected enrollment response. Check that plugin 2.0.0 is installed.'
}
$token = ''
$deviceId = ''
$returnedName = ''
if ($enrolled) {
    if ($enrolled.token) { $token = [string]$enrolled.token }
    if ($enrolled.deviceId) { $deviceId = [string]$enrolled.deviceId }
    if ($enrolled.deviceName) { $returnedName = [string]$enrolled.deviceName }
}
if (-not $token -or -not $deviceId -or -not $returnedName) {
    Stop-AfterEnrollment 'Jenkins returned an incomplete enrollment response. Check that plugin 2.0.0 is installed.' $returnedName $deviceId
}

# 5) Test the token before writing any local files.
$jobsResult = Invoke-SetupHttp -Method 'GET' -Url "$JenkinsUrl/script-sync-api/jobs" -Headers @{ 'X-Script-Sync-Token' = $token }
if (-not $jobsResult.ok) {
    if ($jobsResult.status -eq 401) {
        Stop-AfterEnrollment 'The new device token was rejected. The device may have been revoked. Generate a new code and run setup again.' $returnedName $deviceId
    }
    if ($jobsResult.status -eq 0) {
        Stop-AfterEnrollment "Cannot reach Jenkins at the configured URL: $($jobsResult.err). Check the URL, VPN, and certificate trust." $returnedName $deviceId
    }
    if ($jobsResult.status -eq 403) {
        Stop-AfterEnrollment 'Jenkins rejected the request with the new token. Check reverse-proxy rules and CSRF settings.' $returnedName $deviceId
    }
    $isHtmlJobs = ($jobsResult.body -and $jobsResult.body.TrimStart().StartsWith('<'))
    if ($jobsResult.status -eq 404 -or $isHtmlJobs) {
        Stop-AfterEnrollment 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.' $returnedName $deviceId
    }
    Stop-AfterEnrollment "Token test failed (HTTP $($jobsResult.status))." $returnedName $deviceId
}
$jobsParsed = $null
try {
    $jobsParsed = $jobsResult.body | ConvertFrom-Json
} catch {
    Stop-AfterEnrollment 'Jenkins returned an unexpected API response. Check that JenkinsUrl includes the context path and that plugin 2.0.0 is installed.' $returnedName $deviceId
}
if ($null -eq $jobsParsed -or $null -eq $jobsParsed.PSObject.Properties['jobs']) {
    Stop-AfterEnrollment 'Jenkins did not return a jobs list. Check that JenkinsUrl includes the context path and that plugin 2.0.0 is installed.' $returnedName $deviceId
}

# 6-8) Back up existing files, encrypt the token with DPAPI, write the token
#      file and the new-style config atomically. On failure the previous
#      config/token are restored so the pair never mismatches; the enrolled
#      device is reported for revocation either way.
$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$configBackup = $null
$tokenBackup = $null
$tokenExisted = Test-Path -LiteralPath $tokenFile -PathType Leaf
$configExisted = Test-Path -LiteralPath $configPath -PathType Leaf
$wroteToken = $false
$wroteConfig = $false
try {
    if ($configExisted) {
        $configBackup = $configPath + '.bak-' + $timestamp
        Copy-Item -LiteralPath $configPath -Destination $configBackup -Force
    }
    if ($tokenExisted) {
        $tokenBackup = $tokenFile + '.bak-' + $timestamp
        Copy-Item -LiteralPath $tokenFile -Destination $tokenBackup -Force
    }
    $secureToken = ConvertTo-SecureString -String $token -AsPlainText -Force
    try {
        $cipherText = ConvertFrom-SecureString -SecureString $secureToken
    } finally {
        $secureToken.Dispose()
        $secureToken = $null
    }
    Write-FileAtomically -Path $tokenFile -Content $cipherText -Encoding ([Text.Encoding]::ASCII)
    $cipherText = $null
    $wroteToken = $true

    # The token lives next to the config file, so store only its file name:
    # the config stays valid if the pair is moved to another folder.
    $tokenLeaf = Split-Path -Leaf $tokenFile
    $newConfig = [ordered]@{
        JenkinsUrl  = $JenkinsUrl
        WatchFolder = $WatchFolder
        TokenFile   = $tokenLeaf
    }
    if ($existingConfig) {
        $jobMapProp = $existingConfig.PSObject.Properties['JobMap']
        if ($jobMapProp -and $null -ne $jobMapProp.Value) {
            $newConfig['JobMap'] = $jobMapProp.Value
        }
        # Only carry over numeric settings the watcher accepts (same ranges).
        $debounceProp = $existingConfig.PSObject.Properties['DebounceMs']
        if ($debounceProp -and $null -ne $debounceProp.Value) {
            $debounceCheck = 0
            if ([int]::TryParse([string]$debounceProp.Value, [ref]$debounceCheck) -and
                    $debounceCheck -ge 1 -and $debounceCheck -le 600000) {
                $newConfig['DebounceMs'] = $debounceCheck
            } else {
                Write-Host "[warn] Existing DebounceMs '$($debounceProp.Value)' is not a valid integer (1-600000); not copied."
            }
        }
        $rescanProp = $existingConfig.PSObject.Properties['RescanSec']
        if ($rescanProp -and $null -ne $rescanProp.Value) {
            $rescanCheck = 0
            if ([int]::TryParse([string]$rescanProp.Value, [ref]$rescanCheck) -and
                    $rescanCheck -ge 1 -and $rescanCheck -le 86400) {
                $newConfig['RescanSec'] = $rescanCheck
            } else {
                Write-Host "[warn] Existing RescanSec '$($rescanProp.Value)' is not a valid integer (1-86400); not copied."
            }
        }
    }
    $configJson = $newConfig | ConvertTo-Json -Depth 6
    Write-FileAtomically -Path $configPath -Content $configJson -Encoding (New-Object System.Text.UTF8Encoding($false))
    $wroteConfig = $true
} catch {
    $writeError = $_
    # Roll back so config and token never point at mismatched state.
    $restoreProblems = @()
    if ($wroteConfig) {
        try {
            if ($configBackup) {
                Copy-Item -LiteralPath $configBackup -Destination $configPath -Force
            } elseif ($configExisted) {
                $restoreProblems += "No config backup available to restore $configPath."
            } else {
                Remove-Item -LiteralPath $configPath -Force -ErrorAction Stop
            }
        } catch {
            $restoreProblems += "Could not restore the previous config: $($_.Exception.Message)"
        }
    }
    if ($wroteToken) {
        try {
            if ($tokenBackup) {
                Copy-Item -LiteralPath $tokenBackup -Destination $tokenFile -Force
            } elseif (-not $tokenExisted) {
                Remove-Item -LiteralPath $tokenFile -Force -ErrorAction Stop
            }
        } catch {
            $restoreProblems += "Could not restore the previous token file: $($_.Exception.Message)"
        }
    }
    Write-Host "[error] Failed to write setup files: $($writeError.Exception.Message)"
    if ($configBackup) { Write-Host "[info] Config backup kept at: $configBackup" }
    if ($tokenBackup) { Write-Host "[info] Token backup kept at: $tokenBackup" }
    foreach ($problem in $restoreProblems) {
        Write-Host "[warn] $problem"
    }
    Stop-AfterEnrollment 'The local configuration could not be written.' $returnedName $deviceId
}
# Drop the remaining in-memory copies of the token and API responses.
$token = $null
$enrolled = $null
if ($enroll) { $enroll.body = $null }
if ($jobsResult) { $jobsResult.body = $null }

# 9-10) Summary, next command, and security notes.
if ($existingConfig) {
    $hadLegacy = $false
    foreach ($legacyName in @('UserId', 'ApiTokenEnv')) {
        $legacyProp = $existingConfig.PSObject.Properties[$legacyName]
        if ($legacyProp -and $null -ne $legacyProp.Value) { $hadLegacy = $true }
    }
    if ($hadLegacy) {
        Write-Host '[note] The new config uses a device token; legacy UserId/ApiTokenEnv fields are not copied. The previous file is preserved in the backup.'
    }
}

Write-Host ''
Write-Host 'Device enrollment complete.'
Write-Host "  Device name  : $returnedName"
Write-Host "  Device ID    : $deviceId"
Write-Host "  Token file   : $tokenFile"
Write-Host "  Config file  : $configPath"
if ($configBackup) { Write-Host "  Config backup: $configBackup" }
if ($tokenBackup) { Write-Host "  Token backup : $tokenBackup" }
Write-Host ''
Write-Host 'Next command:'
Write-Host "powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config `"$configPath`""
Write-Host ''
Write-Host '[note] The token file is protected by Windows DPAPI for the current Windows user on this machine and is not portable.'
Write-Host '[note] Do not copy or commit the token file. Store the config and token outside shared or cloud-synced folders.'
Write-Host '[note] If this run replaced an existing setup, revoke the old device in Manage Jenkins -> Script Sync.'
exit 0
