# pipeline-script-sync 2.1.0 shared admin CLI helpers
Set-StrictMode -Version 2.0

function Stop-Cli {
    param([string]$Message)
    throw $Message
}

function Test-LoopbackHost {
    param([string]$HostName)
    if (-not $HostName) { return $false }
    $h = $HostName.Trim().Trim('[', ']').ToLowerInvariant()
    return ($h -eq 'localhost' -or $h -eq '127.0.0.1' -or $h -eq '::1')
}

function Get-ConfigProperty {
    param($ConfigObject, [string]$Name)
    if ($null -eq $ConfigObject) { return $null }
    $prop = $ConfigObject.PSObject.Properties[$Name]
    if ($null -eq $prop) { return $null }
    return $prop.Value
}

function Resolve-FullPath {
    param([string]$Path, [switch]$MustExist)
    if ([string]::IsNullOrWhiteSpace($Path)) {
        Stop-Cli 'Path must not be empty.'
    }
    $full = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path)
    $full = [IO.Path]::GetFullPath($full)
    if ($MustExist -and -not (Test-Path -LiteralPath $full)) {
        Stop-Cli "Path not found: $full"
    }
    return $full
}

function Resolve-AdminConnection {
    param(
        [string]$JenkinsUrl,
        [string]$UserId,
        [string]$ApiTokenEnv,
        [string]$ConfigPath
    )
    $cfg = $null
    if (-not [string]::IsNullOrWhiteSpace($ConfigPath)) {
        $resolvedConfig = Resolve-FullPath -Path $ConfigPath -MustExist
        if (-not (Test-Path -LiteralPath $resolvedConfig -PathType Leaf)) {
            Stop-Cli "Config file not found: $resolvedConfig"
        }
        try {
            $cfg = Get-Content -LiteralPath $resolvedConfig -Raw -Encoding UTF8 | ConvertFrom-Json
        } catch {
            Stop-Cli 'Config file is not valid JSON.'
        }
    }
    if ([string]::IsNullOrWhiteSpace($JenkinsUrl)) {
        $JenkinsUrl = [string](Get-ConfigProperty $cfg 'JenkinsUrl')
    }
    if ([string]::IsNullOrWhiteSpace($UserId)) {
        $UserId = [string](Get-ConfigProperty $cfg 'UserId')
    }
    if ([string]::IsNullOrWhiteSpace($ApiTokenEnv)) {
        $ApiTokenEnv = [string](Get-ConfigProperty $cfg 'ApiTokenEnv')
    }
    if ([string]::IsNullOrWhiteSpace($ApiTokenEnv)) {
        $ApiTokenEnv = 'JENKINS_API_TOKEN'
    }
    if ([string]::IsNullOrWhiteSpace($JenkinsUrl)) {
        Stop-Cli 'JenkinsUrl is required (pass -JenkinsUrl or set it in -Config).'
    }
    if ([string]::IsNullOrWhiteSpace($UserId)) {
        $hasTokenFile = $null -ne (Get-ConfigProperty $cfg 'TokenFile')
        if ($hasTokenFile) {
            Stop-Cli 'Export/import require an admin Jenkins user id; device-token TokenFile configs are not supported.'
        }
        Stop-Cli 'UserId is required for export/import (admin account, not a device token).'
    }
    $trimmedUrl = $JenkinsUrl.Trim()
    $parsed = $null
    if (-not [Uri]::TryCreate($trimmedUrl, [UriKind]::Absolute, [ref]$parsed)) {
        Stop-Cli 'JenkinsUrl is not a valid absolute http/https URL.'
    }
    if (($parsed.Scheme -ne 'http') -and ($parsed.Scheme -ne 'https')) {
        Stop-Cli 'JenkinsUrl must use http or https.'
    }
    if ($parsed.UserInfo -or $parsed.Query -or $parsed.Fragment) {
        Stop-Cli 'JenkinsUrl must not contain credentials, a query string, or a fragment.'
    }
    if (($parsed.Scheme -eq 'http') -and (-not (Test-LoopbackHost $parsed.Host))) {
        Write-Warning "Using plain HTTP to non-local host $($parsed.Host); the admin API token is sent unencrypted."
    }
    $token = [Environment]::GetEnvironmentVariable($ApiTokenEnv)
    if ([string]::IsNullOrWhiteSpace($token)) {
        Stop-Cli "Environment variable $ApiTokenEnv is not set. Store the admin API token there; do not pass tokens on the command line."
    }
    $pair = ($UserId.Trim() + ':' + $token)
    $basic = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($pair))
    return [pscustomobject]@{
        JenkinsUrl = $trimmedUrl.TrimEnd('/')
        UserId = $UserId.Trim()
        ApiTokenEnv = $ApiTokenEnv
        BasicAuth = ('Basic ' + $basic)
    }
}

function Invoke-SyncHttp {
    param(
        [Parameter(Mandatory = $true)]$Connection,
        [Parameter(Mandatory = $true)][string]$Method,
        [Parameter(Mandatory = $true)][string]$PathAndQuery,
        [string]$BodyJson = $null
    )
    if (-not $PathAndQuery.StartsWith('/')) {
        Stop-Cli 'Internal error: API path must start with /.'
    }
    $request = [System.Net.HttpWebRequest]::Create($Connection.JenkinsUrl + $PathAndQuery)
    $request.Method = $Method
    $request.Headers['Authorization'] = $Connection.BasicAuth
    $request.Accept = 'application/json'
    $request.Timeout = 30000
    $request.ReadWriteTimeout = 30000
    if ($null -ne $BodyJson) {
        $bytes = [Text.Encoding]::UTF8.GetBytes($BodyJson)
        $request.ContentType = 'application/json; charset=utf-8'
        $request.ContentLength = $bytes.Length
        $stream = $request.GetRequestStream()
        try {
            $stream.Write($bytes, 0, $bytes.Length)
        } finally {
            $stream.Dispose()
        }
    }
    $response = $null
    try {
        $response = $request.GetResponse()
    } catch [System.Net.WebException] {
        $response = $_.Exception.Response
        if ($null -eq $response) {
            Stop-Cli ('HTTP request failed: ' + $_.Exception.Message)
        }
    }
    try {
        $status = [int]$response.StatusCode
        $reader = New-Object IO.StreamReader($response.GetResponseStream(), [Text.Encoding]::UTF8)
        try {
            $text = $reader.ReadToEnd()
        } finally {
            $reader.Dispose()
        }
        return [pscustomobject]@{ StatusCode = $status; Body = $text }
    } finally {
        $response.Close()
    }
}

function Write-Utf8FileAtomically {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$Content
    )
    $full = [IO.Path]::GetFullPath($Path)
    $dir = [IO.Path]::GetDirectoryName($full)
    if (-not [IO.Directory]::Exists($dir)) {
        [IO.Directory]::CreateDirectory($dir) | Out-Null
    }
    $tmp = Join-Path $dir ('.' + [IO.Path]::GetFileName($full) + '.' + [Guid]::NewGuid().ToString('N') + '.tmp')
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    try {
        [IO.File]::WriteAllText($tmp, $Content, $utf8NoBom)
        if ([IO.File]::Exists($full)) {
            [IO.File]::Replace($tmp, $full, [NullString]::Value)
        } else {
            [IO.File]::Move($tmp, $full)
        }
    } catch {
        if ([IO.File]::Exists($tmp)) {
            try { [IO.File]::Delete($tmp) } catch { }
        }
        throw
    }
}
