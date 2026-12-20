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
    Stop-WithError "JenkinsUrl must be an absolute http or https URL: $JenkinsUrl"
}
$isLocalHost = $parsedUrl.Host -eq 'localhost' -or $parsedUrl.Host -eq '127.0.0.1' -or $parsedUrl.Host -eq '::1'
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

# 2) Existing-config confirmation happens before any enrollment request.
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
$enroll = Invoke-SetupHttp -Method 'POST' -Url "$JenkinsUrl/script-sync-api/enroll" -JsonBody $enrollBody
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

# 4) Parse the success response; never print the token.
if ($enroll.body -and $enroll.body.TrimStart().StartsWith('<')) {
    Stop-WithError 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
}
$enrolled = $null
try {
    $enrolled = $enroll.body | ConvertFrom-Json
} catch {
    Stop-WithError 'Jenkins returned an unexpected enrollment response. Check that plugin 2.0.0 is installed.'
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
    Stop-WithError 'Jenkins returned an incomplete enrollment response. Check that plugin 2.0.0 is installed.'
}

# 5) Test the token before writing any local files.
$jobsResult = Invoke-SetupHttp -Method 'GET' -Url "$JenkinsUrl/script-sync-api/jobs" -Headers @{ 'X-Script-Sync-Token' = $token }
if (-not $jobsResult.ok) {
    if ($jobsResult.status -eq 401) {
        Stop-WithError 'The new device token was rejected. The device may have been revoked. Generate a new code and run setup again.'
    }
    if ($jobsResult.status -eq 0) {
        Stop-WithError "Cannot reach Jenkins at the configured URL: $($jobsResult.err). Check the URL, VPN, and certificate trust."
    }
    if ($jobsResult.status -eq 403) {
        Stop-WithError 'Jenkins rejected the enrollment request. Check reverse-proxy rules and CSRF settings.'
    }
    $isHtmlJobs = ($jobsResult.body -and $jobsResult.body.TrimStart().StartsWith('<'))
    if ($jobsResult.status -eq 404 -or $isHtmlJobs) {
        Stop-WithError 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
    }
    Stop-WithError "Token test failed (HTTP $($jobsResult.status))."
}
$jobsParsed = $null
try {
    $jobsParsed = $jobsResult.body | ConvertFrom-Json
} catch {
    Stop-WithError 'Jenkins returned an unexpected API response. Check that JenkinsUrl includes the context path and that plugin 2.0.0 is installed.'
}
if ($null -eq $jobsParsed -or $null -eq $jobsParsed.PSObject.Properties['jobs']) {
    Stop-WithError 'Jenkins did not return a jobs list. Check that JenkinsUrl includes the context path and that plugin 2.0.0 is installed.'
}

# 6-8) Back up existing files, encrypt the token with DPAPI, write the token
#      file and the new-style config. A failure here leaves an enrolled device
#      on Jenkins, so print its id and instruct the admin to revoke it.
$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$configBackup = $null
$tokenBackup = $null
$tokenExisted = Test-Path -LiteralPath $tokenFile -PathType Leaf
$wroteToken = $false
try {
    if (Test-Path -LiteralPath $configPath -PathType Leaf) {
        $configBackup = $configPath + '.bak-' + $timestamp
        Copy-Item -LiteralPath $configPath -Destination $configBackup -Force
    }
    if ($tokenExisted) {
        $tokenBackup = $tokenFile + '.bak-' + $timestamp
        Copy-Item -LiteralPath $tokenFile -Destination $tokenBackup -Force
    }
    $secureToken = ConvertTo-SecureString -String $token -AsPlainText -Force
    $cipherText = ConvertFrom-SecureString -SecureString $secureToken
    [IO.File]::WriteAllText($tokenFile, $cipherText, [Text.Encoding]::ASCII)
    $wroteToken = $true

    $newConfig = [ordered]@{
        JenkinsUrl  = $JenkinsUrl
        WatchFolder = $WatchFolder
        TokenFile   = $tokenFile
    }
    if ($existingConfig) {
        $jobMapProp = $existingConfig.PSObject.Properties['JobMap']
        if ($jobMapProp -and $null -ne $jobMapProp.Value) {
            $newConfig['JobMap'] = $jobMapProp.Value
        }
        $debounceProp = $existingConfig.PSObject.Properties['DebounceMs']
        if ($debounceProp -and $null -ne $debounceProp.Value) {
            $newConfig['DebounceMs'] = $debounceProp.Value
        }
        $rescanProp = $existingConfig.PSObject.Properties['RescanSec']
        if ($rescanProp -and $null -ne $rescanProp.Value) {
            $newConfig['RescanSec'] = $rescanProp.Value
        }
    }
    $configJson = $newConfig | ConvertTo-Json -Depth 6
    [IO.File]::WriteAllText($configPath, $configJson, (New-Object System.Text.UTF8Encoding($false)))
} catch {
    if ($wroteToken -and -not $tokenExisted -and (Test-Path -LiteralPath $tokenFile -PathType Leaf)) {
        try { Remove-Item -LiteralPath $tokenFile -Force -ErrorAction SilentlyContinue } catch { }
    }
    Write-Host "[error] Failed to write setup files: $($_.Exception.Message)"
    Write-Host "[action] Device '$returnedName' (id $deviceId) was enrolled on Jenkins but this machine is not configured."
    Write-Host "[action] Revoke device id $deviceId in Manage Jenkins -> Script Sync, then run setup.ps1 again."
    exit 1
}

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
