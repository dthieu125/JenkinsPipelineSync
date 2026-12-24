# pipeline-script-sync watcherVersion 2.1.0 - admin export script
[CmdletBinding()]
param(
    [string]$JenkinsUrl,
    [string]$UserId,
    [string]$ApiTokenEnv,
    [string]$Config,
    [Parameter(Mandatory = $true)][string]$ExportFolder,
    [switch]$Force
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'script-sync-cli.ps1')

function Get-Sha256Hex {
    param([string]$Text)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($Text)
        $hash = $sha.ComputeHash($bytes)
        return (($hash | ForEach-Object { $_.ToString('x2') }) -join '')
    } finally {
        $sha.Dispose()
    }
}

function ConvertTo-SafePathSegment {
    param([string]$Segment)
    if ([string]::IsNullOrEmpty($Segment)) { return '%00' }
    $bytes = [Text.Encoding]::UTF8.GetBytes($Segment)
    $sb = New-Object System.Text.StringBuilder
    foreach ($b in $bytes) {
        $safe = (($b -ge 65 -and $b -le 90) -or ($b -ge 97 -and $b -le 122) -or
                 ($b -ge 48 -and $b -le 57) -or $b -eq 95 -or $b -eq 45)
        if ($safe) {
            [void]$sb.Append([char]$b)
        } else {
            [void]$sb.Append('%' + $b.ToString('X2'))
        }
    }
    $enc = $sb.ToString()
    if ($enc.Length -gt 80) {
        $enc = $enc.Substring(0, 60) + '~' + (Get-Sha256Hex $Segment).Substring(0, 12)
    }
    if ($enc -match '^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$') {
        $enc = $enc + '~' + (Get-Sha256Hex $Segment).Substring(0, 8)
    }
    return $enc
}

function Get-RelativeExportPath {
    param([string]$JobFullName)
    $segments = @($JobFullName.Split('/') | Where-Object { $_.Length -gt 0 } |
        ForEach-Object { ConvertTo-SafePathSegment $_ })
    if ($segments.Count -eq 0) {
        $segments = @((ConvertTo-SafePathSegment $JobFullName))
    }
    return (($segments -join [IO.Path]::DirectorySeparatorChar) + '.groovy')
}

function Test-UnderRoot {
    param([string]$Root, [string]$FullPath)
    $prefix = $Root.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar) +
              [IO.Path]::DirectorySeparatorChar
    return $FullPath.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)
}

function Test-BytesEqual {
    param([byte[]]$A, [byte[]]$B)
    if ($A.Length -ne $B.Length) { return $false }
    for ($i = 0; $i -lt $A.Length; $i++) {
        if ($A[$i] -ne $B[$i]) { return $false }
    }
    return $true
}

function Get-BackupPath {
    param([string]$Target)
    $stamp = [DateTime]::Now.ToString('yyyyMMdd-HHmmss')
    $candidate = $Target + '.bak-' + $stamp
    $n = 1
    while ([IO.File]::Exists($candidate)) {
        $candidate = $Target + '.bak-' + $stamp + '-' + $n
        $n++
    }
    return $candidate
}

function Invoke-ExportMain {
    param(
        [string]$JenkinsUrl,
        [string]$UserId,
        [string]$ApiTokenEnv,
        [string]$Config,
        [string]$ExportFolder,
        [bool]$Force = $false
    )
    try {
        $connection = Resolve-AdminConnection -JenkinsUrl $JenkinsUrl -UserId $UserId `
            -ApiTokenEnv $ApiTokenEnv -ConfigPath $Config
        $root = Resolve-FullPath -Path $ExportFolder
        if ([IO.File]::Exists($root)) {
            Stop-Cli "ExportFolder is a file: $root"
        }
        if (-not [IO.Directory]::Exists($root)) {
            [IO.Directory]::CreateDirectory($root) | Out-Null
        }

        $jobs = New-Object System.Collections.ArrayList
        $unsupported = New-Object System.Collections.ArrayList
        $cursor = $null
        $totalInline = 0
        do {
            $query = '/script-sync-api/export?limit=100'
            if ($cursor) {
                $query += '&cursor=' + [Uri]::EscapeDataString([string]$cursor)
            }
            $response = Invoke-SyncHttp -Connection $connection -Method 'GET' -PathAndQuery $query
            if ($response.StatusCode -ne 200) {
                Stop-Cli ("Export request failed (HTTP {0}): {1}" -f $response.StatusCode, $response.Body)
            }
            $page = $response.Body | ConvertFrom-Json
            foreach ($job in @($page.jobs)) {
                if ($null -ne $job) { [void]$jobs.Add($job) }
            }
            if ($null -ne $page.PSObject.Properties['unsupported'] -and $null -ne $page.unsupported) {
                $unsupported.Clear()
                foreach ($u in @($page.unsupported)) {
                    if ($null -ne $u) { [void]$unsupported.Add($u) }
                }
            }
            if ($null -ne $page.PSObject.Properties['totalInline']) {
                $totalInline = [int]$page.totalInline
            }
            $cursor = $null
            if ($null -ne $page.PSObject.Properties['nextCursor'] -and $null -ne $page.nextCursor) {
                $next = [string]$page.nextCursor
                if ($next.Length -gt 0) { $cursor = $next }
            }
        } while ($cursor)

        $exported = 0
        $updated = 0
        $unchanged = 0
        $conflict = 0
        $entries = New-Object System.Collections.ArrayList
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)

        foreach ($job in $jobs) {
            $jobName = [string]$job.jobFullName
            $script = [string]$job.script
            $rel = Get-RelativeExportPath -JobFullName $jobName
            $full = [IO.Path]::GetFullPath((Join-Path $root $rel))
            if (-not (Test-UnderRoot -Root $root -FullPath $full)) {
                throw "Refusing to write outside ExportFolder for job $jobName"
            }
            $newBytes = $utf8NoBom.GetBytes($script)
            if (-not [IO.File]::Exists($full)) {
                Write-Utf8FileAtomically -Path $full -Content $script
                $exported++
            } else {
                $existing = [IO.File]::ReadAllBytes($full)
                if (Test-BytesEqual -A $existing -B $newBytes) {
                    $unchanged++
                } elseif ($Force) {
                    $backup = Get-BackupPath -Target $full
                    [IO.File]::Copy($full, $backup, $false)
                    Write-Utf8FileAtomically -Path $full -Content $script
                    $updated++
                } else {
                    $conflict++
                    Write-Host ("[conflict] {0} -> {1} (use -Force to overwrite)" -f $jobName, $full)
                    continue
                }
            }
            $relSlash = $rel.Replace('\', '/')
            [void]$entries.Add([pscustomobject]@{
                file = $relSlash
                jobFullName = $jobName
                sandbox = [bool]$job.sandbox
                scriptHash = [string]$job.scriptHash
            })
        }

        $unsupportedOut = New-Object System.Collections.ArrayList
        foreach ($u in $unsupported) {
            [void]$unsupportedOut.Add([pscustomobject]@{
                jobFullName = [string]$u.jobFullName
                definitionType = [string]$u.definitionType
            })
        }
        $manifest = [ordered]@{
            exportVersion = '2.1.0'
            exportedAt = [DateTime]::UtcNow.ToString('o')
            jenkinsUrl = $connection.JenkinsUrl
            entries = $entries
            unsupported = $unsupportedOut
        }
        $manifestPath = Join-Path $root 'script-sync-export.json'
        Write-Utf8FileAtomically -Path $manifestPath -Content ($manifest | ConvertTo-Json -Depth 6)

        Write-Host ("Exported: {0}  Updated: {1}  Unchanged: {2}  Conflicts: {3}" -f `
            $exported, $updated, $unchanged, $conflict)
        Write-Host ("Inline jobs reported: {0}" -f $totalInline)
        if ($unsupportedOut.Count -gt 0) {
            foreach ($u in $unsupportedOut) {
                Write-Host ("[unsupported] {0} ({1})" -f $u.jobFullName, $u.definitionType)
            }
        }
        Write-Host ("Manifest: {0}" -f $manifestPath)
        if ($conflict -gt 0) {
            Write-Host 'Resolve conflicts manually or rerun with -Force.'
            return 1
        }
        return 0
    } catch {
        Write-Host ("[error] {0}" -f $_.Exception.Message)
        return 1
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    exit (Invoke-ExportMain -JenkinsUrl $JenkinsUrl -UserId $UserId -ApiTokenEnv $ApiTokenEnv `
        -Config $Config -ExportFolder $ExportFolder -Force ([bool]$Force))
}
