# pipeline-script-sync watcherVersion 2.1.0 - admin import script
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$SourceFolder,
    [string]$JenkinsUrl,
    [string]$UserId,
    [string]$ApiTokenEnv,
    [string]$Config,
    [switch]$CreateMissing,
    [switch]$DryRun,
    [switch]$SkipValidation
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'script-sync-cli.ps1')

function Test-IsReparsePoint {
    param([string]$Path)
    try {
        $attrs = [IO.File]::GetAttributes($Path)
        return (($attrs -band [IO.FileAttributes]::ReparsePoint) -ne 0)
    } catch {
        return $false
    }
}

function Test-UnderRoot {
    param([string]$Root, [string]$FullPath)
    $prefix = $Root.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar) +
              [IO.Path]::DirectorySeparatorChar
    return $FullPath.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)
}

function Get-RelativePathPortable {
    param([string]$Root, [string]$FullPath)
    $prefix = $Root.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar) +
              [IO.Path]::DirectorySeparatorChar
    if (-not $FullPath.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        throw "Path is outside source root: $FullPath"
    }
    return $FullPath.Substring($prefix.Length).Replace('\', '/')
}

function Get-DerivedJobName {
    param([string]$RelPath)
    $name = $RelPath
    if ($name.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
        $name = $name.Substring(0, $name.Length - 7)
    }
    return $name
}

function Get-GroovyFileList {
    param([string]$Root)
    $files = New-Object System.Collections.ArrayList
    $stack = New-Object System.Collections.Stack
    $stack.Push($Root)
    while ($stack.Count -gt 0) {
        $dir = [string]$stack.Pop()
        try {
            $entries = @([IO.Directory]::GetFileSystemEntries($dir))
        } catch {
            throw ("Cannot enumerate folder {0}: {1}" -f $dir, $_.Exception.Message)
        }
        [Array]::Sort($entries, [StringComparer]::Ordinal)
        foreach ($entry in $entries) {
            if (Test-IsReparsePoint $entry) {
                if (-not $script:reparseWarned) {
                    Write-Host ("[warn] skipping reparse point: {0}" -f $entry)
                    $script:reparseWarned = $true
                }
                continue
            }
            if ([IO.Directory]::Exists($entry)) {
                $stack.Push($entry)
            } elseif ([IO.File]::Exists($entry) -and $entry.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
                $rel = Get-RelativePathPortable -Root $Root -FullPath $entry
                [void]$files.Add([pscustomobject]@{ FullPath = $entry; RelPath = $rel })
            }
        }
    }
    $arr = $files.ToArray()
    for ($i = 1; $i -lt $arr.Length; $i++) {
        $cur = $arr[$i]
        $j = $i - 1
        while ($j -ge 0 -and [StringComparer]::Ordinal.Compare($arr[$j].RelPath, $cur.RelPath) -gt 0) {
            $arr[$j + 1] = $arr[$j]
            $j--
        }
        $arr[$j + 1] = $cur
    }
    return $arr
}

function Read-ManifestJobMap {
    param([string]$Root)
    $map = @{}
    $manifestPath = Join-Path $Root 'script-sync-export.json'
    if (-not [IO.File]::Exists($manifestPath)) {
        return $map
    }
    try {
        $manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        throw "Manifest script-sync-export.json is not valid JSON: $manifestPath"
    }
    if ($null -eq $manifest -or $null -eq $manifest.PSObject.Properties['entries'] -or $null -eq $manifest.entries) {
        return $map
    }
    foreach ($entry in @($manifest.entries)) {
        if ($null -eq $entry) { continue }
        $file = [string]$entry.file
        $jobName = [string]$entry.jobFullName
        if ([string]::IsNullOrWhiteSpace($file) -or [string]::IsNullOrWhiteSpace($jobName)) { continue }
        $norm = $file.Replace('\', '/').TrimStart('/')
        while ($norm.StartsWith('./')) { $norm = $norm.Substring(2) }
        if ([string]::IsNullOrWhiteSpace($norm)) { throw "Manifest entry has an empty file path." }
        $candidate = [IO.Path]::GetFullPath((Join-Path $Root ($norm.Replace('/', [IO.Path]::DirectorySeparatorChar))))
        if (-not (Test-UnderRoot -Root $Root -FullPath $candidate)) {
            throw "Manifest entry escapes SourceFolder: $file"
        }
        $map[$norm] = $jobName
    }
    return $map
}

function Format-ValidationErrors {
    param($Body)
    $parts = New-Object System.Collections.ArrayList
    if ($null -ne $Body -and $null -ne $Body.PSObject.Properties['errors'] -and $null -ne $Body.errors) {
        foreach ($err in @($Body.errors)) {
            if ($null -eq $err) { continue }
            $msg = [string]$err.message
            $line = 0
            $col = 0
            if ($null -ne $err.PSObject.Properties['line']) { $line = [int]$err.line }
            if ($null -ne $err.PSObject.Properties['column']) { $col = [int]$err.column }
            if ($line -gt 0) {
                $loc = "line $line"
                if ($col -gt 0) { $loc = ($loc + ':' + [string]$col) }
                $msg = $loc + ': ' + $msg
            }
            [void]$parts.Add($msg)
        }
    }
    if ($parts.Count -eq 0) {
        $fallback = 'validation failed'
        if ($null -ne $Body -and $null -ne $Body.PSObject.Properties['message']) {
            $fallback = [string]$Body.message
        }
        [void]$parts.Add($fallback)
    }
    return ($parts -join '; ')
}

function Invoke-ImportMain {
    param(
        [string]$JenkinsUrl,
        [string]$UserId,
        [string]$ApiTokenEnv,
        [string]$Config,
        [string]$SourceFolder,
        [bool]$CreateMissing = $false,
        [bool]$DryRun = $false,
        [bool]$SkipValidation = $false
    )
    try {
        $connection = Resolve-AdminConnection -JenkinsUrl $JenkinsUrl -UserId $UserId `
            -ApiTokenEnv $ApiTokenEnv -ConfigPath $Config
        if ([string]::IsNullOrWhiteSpace($SourceFolder)) {
            Stop-Cli 'SourceFolder is required.'
        }
        $root = Resolve-FullPath -Path $SourceFolder -MustExist
        if (-not [IO.Directory]::Exists($root)) {
            Stop-Cli "SourceFolder is not a directory: $root"
        }
        if ($SkipValidation) {
            Write-Host '[warn] validation override enabled: every script is sent with skipValidation=true.'
        }
        $script:reparseWarned = $false
        $fileItems = @(Get-GroovyFileList -Root $root)
        $manifestMap = Read-ManifestJobMap -Root $root

        $query = '/script-sync-api/import'
        if ($SkipValidation) { $query += '?skipValidation=true' }

        $planned = 0
        $applied = 0
        $unchanged = 0
        $skipped = 0
        $unsupported = 0
        $validationFailed = 0
        $errors = 0

        foreach ($item in $fileItems) {
            $jobName = Get-DerivedJobName -RelPath $item.RelPath
            if ($manifestMap.ContainsKey($item.RelPath)) {
                $jobName = [string]$manifestMap[$item.RelPath]
            }
            $script = $null
            try {
                $script = [IO.File]::ReadAllText($item.FullPath, [Text.Encoding]::UTF8)
            } catch {
                Write-Host ("[error] {0}: cannot read file: {1}" -f $jobName, $_.Exception.Message)
                $errors++
                continue
            }
            $payload = [ordered]@{
                jobFullName = $jobName
                script = $script
                createMissing = [bool]$CreateMissing
                dryRun = [bool]$DryRun
            } | ConvertTo-Json -Compress
            $response = $null
            try {
                $response = Invoke-SyncHttp -Connection $connection -Method 'POST' -PathAndQuery $query -BodyJson $payload
            } catch {
                Write-Host ("[error] {0}: {1}" -f $jobName, $_.Exception.Message)
                $errors++
                continue
            }
            $body = $null
            try {
                $body = $response.Body | ConvertFrom-Json
            } catch {
                Write-Host ("[error] {0}: HTTP {1} with invalid JSON response" -f $jobName, $response.StatusCode)
                $errors++
                continue
            }
            if ($response.StatusCode -eq 422) {
                Write-Host ("[validation-failed] {0}: {1}" -f $jobName, (Format-ValidationErrors $body))
                $validationFailed++
                continue
            }
            if ($response.StatusCode -eq 409) {
                $reason = [string]$body.reason
                Write-Host ("[unsupported] {0} ({1})" -f $jobName, $reason)
                $unsupported++
                continue
            }
            if ($response.StatusCode -ne 200) {
                $message = [string]$body.message
                if ([string]::IsNullOrWhiteSpace($message)) { $message = "HTTP $($response.StatusCode)" }
                Write-Host ("[error] {0}: {1}" -f $jobName, $message)
                $errors++
                continue
            }
            $status = [string]$body.status
            $action = ''
            if ($null -ne $body.PSObject.Properties['action']) { $action = [string]$body.action }
            if ($DryRun -and $status -eq 'DRY_RUN') {
                if ($action -eq 'skip') {
                    $reason = 'job-not-found'
                    if ($null -ne $body.PSObject.Properties['reason']) { $reason = [string]$body.reason }
                    Write-Host ("[dry-run] skip {0} ({1})" -f $jobName, $reason)
                } else {
                    Write-Host ("[dry-run] {0} {1}" -f $action, $jobName)
                }
                $planned++
            } elseif (-not $DryRun -and $status -eq 'APPLIED') {
                $verb = if ($action -eq 'created') { 'created' } else { 'updated' }
                Write-Host ("[applied] {0} {1}" -f $verb, $jobName)
                $applied++
            } elseif (-not $DryRun -and $status -eq 'UNCHANGED') {
                Write-Host ("[unchanged] {0}" -f $jobName)
                $unchanged++
            } elseif (-not $DryRun -and $status -eq 'SKIPPED') {
                $reason = 'job-not-found'
                if ($null -ne $body.PSObject.Properties['reason']) { $reason = [string]$body.reason }
                Write-Host ("[skip] {0} ({1})" -f $jobName, $reason)
                $skipped++
            } else {
                $message = [string]$body.status
                if ($null -ne $body.PSObject.Properties['message']) { $message = [string]$body.message }
                Write-Host ("[error] {0}: unexpected response {1}" -f $jobName, $message)
                $errors++
            }
        }

        if ($DryRun) {
            Write-Host ("Summary: dry-run planned={0} validationFailed={1} unsupported={2} errors={3}" -f `
                $planned, $validationFailed, $unsupported, $errors)
            if ($validationFailed -eq 0 -and $unsupported -eq 0 -and $errors -eq 0) { return 0 }
            return 1
        }
        Write-Host ("Summary: applied={0} unchanged={1} skipped={2} unsupported={3} validationFailed={4} errors={5}" -f `
            $applied, $unchanged, $skipped, $unsupported, $validationFailed, $errors)
        if ($skipped -eq 0 -and $unsupported -eq 0 -and $validationFailed -eq 0 -and $errors -eq 0) { return 0 }
        return 1
    } catch {
        Write-Host ("[error] {0}" -f $_.Exception.Message)
        return 1
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    exit (Invoke-ImportMain -JenkinsUrl $JenkinsUrl -UserId $UserId -ApiTokenEnv $ApiTokenEnv `
        -Config $Config -SourceFolder $SourceFolder -CreateMissing ([bool]$CreateMissing) `
        -DryRun ([bool]$DryRun) -SkipValidation ([bool]$SkipValidation))
}
