$ErrorActionPreference = 'Stop'
$watcherDir = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$cli = Join-Path $watcherDir 'script-sync-cli.ps1'
$exportScript = Join-Path $watcherDir 'export.ps1'
$importScript = Join-Path $watcherDir 'import.ps1'

$failures = 0
function Assert-True {
    param([bool]$Condition, [string]$Message)
    if (-not $Condition) {
        Write-Host "FAIL: $Message"
        $script:failures++
    } else {
        Write-Host "ok: $Message"
    }
}
function Assert-Equal {
    param($Expected, $Actual, [string]$Message)
    if ([string]$Expected -ne [string]$Actual) {
        Write-Host "FAIL: $Message (expected '$Expected', got '$Actual')"
        $script:failures++
    } else {
        Write-Host "ok: $Message"
    }
}
function Assert-ThrowsLike {
    param([scriptblock]$Action, [string]$Pattern, [string]$Message)
    $threw = $false
    $text = ''
    try { & $Action | Out-Null } catch { $threw = $true; $text = $_.Exception.Message }
    Assert-True ($threw -and $text -match $Pattern) ($Message + " (got: $text)")
}

$tempBase = Join-Path ([IO.Path]::GetTempPath()) ('pssim-' + [Guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($tempBase) | Out-Null
$dummy = Join-Path $tempBase 'dummy'
[IO.Directory]::CreateDirectory($dummy) | Out-Null
$junction = $null

# Dot-source definitions; main guards skip execution because InvocationName is '.'
. $cli
. $exportScript -ExportFolder $dummy
. $importScript -SourceFolder $dummy

# Mock HTTP: tests set $script:responder and inspect $script:requests
$script:requests = New-Object System.Collections.ArrayList
$script:responder = $null
function Invoke-SyncHttp {
    param($Connection, [string]$Method, [string]$PathAndQuery, [string]$BodyJson)
    [void]$script:requests.Add([pscustomobject]@{
        Method = $Method; PathAndQuery = $PathAndQuery; BodyJson = $BodyJson
    })
    return (& $script:responder $Method $PathAndQuery $BodyJson)
}

try {
    $oldToken = [Environment]::GetEnvironmentVariable('JENKINS_API_TOKEN')
    [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', 'test-token-value')

    # --- Connection/config validation ---
    $deviceCfg = Join-Path $tempBase 'device.json'
    '{"JenkinsUrl":"http://localhost:8080","TokenFile":"token.bin"}' |
        Set-Content -LiteralPath $deviceCfg -Encoding UTF8
    Assert-ThrowsLike {
        Resolve-AdminConnection -JenkinsUrl '' -UserId '' -ApiTokenEnv '' -ConfigPath $deviceCfg
    } 'admin Jenkins user id' 'device-token config rejected for admin CLI'

    Assert-ThrowsLike {
        Resolve-AdminConnection -JenkinsUrl 'http://localhost:8080?x=1' -UserId 'admin' -ApiTokenEnv 'JENKINS_API_TOKEN'
    } 'query|URL' 'URL with query rejected'

    [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', $null)
    Assert-ThrowsLike {
        Resolve-AdminConnection -JenkinsUrl 'http://localhost:8080' -UserId 'admin' -ApiTokenEnv 'JENKINS_API_TOKEN'
    } 'JENKINS_API_TOKEN' 'missing token env rejected'
    [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', 'test-token-value')

    # --- Safe path mapping ---
    Assert-Equal 'team\app\deploy.groovy' (Get-RelativeExportPath -JobFullName 'team/app/deploy') 'normal path mapping'
    $evil = Get-RelativeExportPath -JobFullName '../..'
    Assert-True (-not $evil.Contains('..')) 'traversal segments encoded'
    $reserved = Get-RelativeExportPath -JobFullName 'CON'
    Assert-True ($reserved -ne 'CON.groovy' -and $reserved.EndsWith('.groovy')) 'reserved device name guarded'
    $longSeg = 'a' * 120
    $longPath = Get-RelativeExportPath -JobFullName $longSeg
    Assert-True ($longPath.Contains('~')) 'overlong segment gets short hash suffix'
    Assert-True (-not (Test-UnderRoot -Root (Join-Path $tempBase 'root') -FullPath (Join-Path $tempBase 'root-evil\x'))) 'sibling prefix rejected by Test-UnderRoot'

    # --- Export: paging, manifest, conflict, Force backup ---
    $exportRoot = Join-Path $tempBase 'export-out'
    $script:requests.Clear()
    $script:responder = {
        param($m, $pq, $b)
        if ($pq -notmatch 'cursor=') {
            $body = [ordered]@{
                jobs = @([ordered]@{ jobFullName = 'team/app/deploy'; url = 'http://localhost/job/team/job/app/job/deploy/'
                    sandbox = $true; scriptHash = 'h1'; script = "echo 'v1'`n" })
                nextCursor = 'c2'
                totalInline = 2
                unsupported = @([ordered]@{ jobFullName = 'scm-job'; definitionType = 'scm' })
            } | ConvertTo-Json -Depth 6
        } else {
            $body = [ordered]@{
                jobs = @([ordered]@{ jobFullName = 'top'; url = 'http://localhost/job/top/'
                    sandbox = $false; scriptHash = 'h2'; script = "echo 'top'`n" })
                nextCursor = $null
                totalInline = 2
                unsupported = @([ordered]@{ jobFullName = 'scm-job'; definitionType = 'scm' })
            } | ConvertTo-Json -Depth 6
        }
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ExportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -ExportFolder $exportRoot
    Assert-Equal 0 $rc 'export exits 0 on success'
    Assert-Equal 2 $script:requests.Count 'export follows nextCursor'
    $deployFile = Join-Path $exportRoot 'team\app\deploy.groovy'
    Assert-True ([IO.File]::Exists($deployFile)) 'export wrote nested groovy file'
    Assert-Equal "echo 'v1'`n" ([IO.File]::ReadAllText($deployFile)) 'export preserves script text'
    $manifest = Get-Content -LiteralPath (Join-Path $exportRoot 'script-sync-export.json') -Raw | ConvertFrom-Json
    Assert-Equal 2 @($manifest.entries).Count 'manifest lists exported jobs'
    Assert-Equal 1 @($manifest.unsupported).Count 'manifest lists unsupported jobs'

    $script:responder = {
        param($m, $pq, $b)
        $body = [ordered]@{
            jobs = @(
                [ordered]@{ jobFullName = 'team/app/deploy'; url = 'http://localhost/job/x'; sandbox = $true
                    scriptHash = 'h1'; script = "echo 'v2'`n" },
                [ordered]@{ jobFullName = 'top'; url = 'http://localhost/job/top'; sandbox = $false
                    scriptHash = 'h2'; script = "echo 'top'`n" }
            )
            nextCursor = $null; totalInline = 2; unsupported = @()
        } | ConvertTo-Json -Depth 6
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ExportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -ExportFolder $exportRoot
    Assert-Equal 1 $rc 'export exits 1 on unresolved conflict'
    Assert-Equal "echo 'v1'`n" ([IO.File]::ReadAllText($deployFile)) 'conflict leaves local file untouched'

    $rc = Invoke-ExportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -ExportFolder $exportRoot -Force $true
    Assert-Equal 0 $rc 'export exits 0 with Force'
    Assert-Equal "echo 'v2'`n" ([IO.File]::ReadAllText($deployFile)) 'Force overwrites local file'
    Assert-True (@(Get-ChildItem -LiteralPath (Split-Path -Parent $deployFile) -Filter 'deploy.groovy.bak-*').Count -ge 1) `
        'Force creates sibling backup'

    # --- Import: manifest mapping, traversal safety, reparse skip, dry-run args ---
    $src = Join-Path $tempBase 'src'
    [IO.Directory]::CreateDirectory((Join-Path $src 'team\app')) | Out-Null
    [IO.File]::WriteAllText((Join-Path $src 'team\app\deploy.groovy'), "echo 'local'`n", (New-Object Text.UTF8Encoding($false)))
    [IO.File]::WriteAllText((Join-Path $src 'top.groovy'), "echo 'top'`n", (New-Object Text.UTF8Encoding($false)))
    '{"entries":[{"file":"team/app/deploy.groovy","jobFullName":"custom/job"}]}' |
        Set-Content -LiteralPath (Join-Path $src 'script-sync-export.json') -Encoding UTF8

    $ext = Join-Path $tempBase 'external'
    [IO.Directory]::CreateDirectory($ext) | Out-Null
    [IO.File]::WriteAllText((Join-Path $ext 'linked.groovy'), "echo 'linked'`n", (New-Object Text.UTF8Encoding($false)))
    $junction = Join-Path $src 'linked'
    & cmd /c mklink /J "$junction" "$ext" 2>$null | Out-Null
    $junctionsSupported = ($LASTEXITCODE -eq 0)
    if (-not $junctionsSupported) { $junction = $null; Write-Host 'skip: junction creation unavailable; reparse assertion skipped' }

    $script:requests.Clear()
    $script:responder = {
        param($m, $pq, $b)
        $req = $b | ConvertFrom-Json
        if ($req.jobFullName -eq 'custom/job') {
            $body = [ordered]@{ status = 'DRY_RUN'; action = 'update'; jobFullName = 'custom/job' } | ConvertTo-Json
        } else {
            $body = [ordered]@{ status = 'DRY_RUN'; action = 'create'; jobFullName = 'top'; sandbox = $true } | ConvertTo-Json
        }
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $out = @(& { Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src -CreateMissing $true -DryRun $true -SkipValidation $true } 6>&1)
    $rc = $out[-1]
    $text = ($out | ForEach-Object { [string]$_ }) -join "`n"
    Assert-Equal 0 $rc 'dry-run all planned exits 0'
    $expectedFiles = 2
    Assert-Equal $expectedFiles $script:requests.Count 'enumerates groovy files in source tree (skips junction if present)'
    if ($junctionsSupported) {
        $linkedRequested = @($script:requests | Where-Object { $_.BodyJson -match 'linked' }).Count
        Assert-Equal 0 $linkedRequested 'reparse point file not imported'
    }
    $firstReq = $script:requests[0]
    Assert-True ($firstReq.PathAndQuery -eq '/script-sync-api/import?skipValidation=true') 'skipValidation query sent'
    $firstBody = $firstReq.BodyJson | ConvertFrom-Json
    Assert-Equal 'custom/job' $firstBody.jobFullName 'manifest mapping used'
    Assert-True ($firstBody.createMissing -eq $true -and $firstBody.dryRun -eq $true) 'createMissing/dryRun booleans sent'
    $secondBody = $script:requests[1].BodyJson | ConvertFrom-Json
    Assert-Equal 'top' $secondBody.jobFullName 'fallback derives job name from relative path'
    Assert-Equal "echo 'top'`n" $secondBody.script 'script text sent verbatim'
    Assert-True ($text -match '\[dry-run\] update custom/job') 'dry-run update printed for mapped job'
    Assert-True ($text -match '\[dry-run\] create top') 'dry-run create printed for new job'
    Assert-True ($text -match 'validation override enabled') 'skipValidation warning printed'

    # --- Import: validation failure, unsupported, skipped, HTTP error exit codes ---
    $script:responder = {
        param($m, $pq, $b)
        $req = $b | ConvertFrom-Json
        if ($req.jobFullName -eq 'custom/job') {
            $body = [ordered]@{ status = 'VALIDATION_FAILED'; message = 'bad'
                errors = @([ordered]@{ message = 'unexpected token'; line = 2; column = 5; source = 'groovy-cps' }) } |
                ConvertTo-Json -Depth 5
            return [pscustomobject]@{ StatusCode = 422; Body = $body }
        }
        $body = [ordered]@{ status = 'UNSUPPORTED'; reason = 'parent-folder-not-found' } | ConvertTo-Json
        return [pscustomobject]@{ StatusCode = 409; Body = $body }
    }
    $out = @(& { Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src -DryRun $true } 6>&1)
    $rc = $out[-1]
    $text = ($out | ForEach-Object { [string]$_ }) -join "`n"
    Assert-Equal 1 $rc 'validation/unsupported failures exit 1'
    Assert-True ($text -match '\[validation-failed\] custom/job: line 2:5: unexpected token') 'validation failure prints line:col detail'
    Assert-True ($text -match '\[unsupported\] top \(parent-folder-not-found\)') 'unsupported prints reason'

    $script:responder = {
        param($m, $pq, $b)
        $body = [ordered]@{ status = 'APPLIED'; action = 'updated'; jobFullName = 'x' } | ConvertTo-Json
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src
    Assert-Equal 0 $rc 'real applied import exits 0'

    $script:responder = {
        param($m, $pq, $b)
        $body = [ordered]@{ status = 'SKIPPED'; reason = 'job-not-found' } | ConvertTo-Json
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src
    Assert-Equal 1 $rc 'real skipped missing job exits 1'

    if ($null -eq $oldToken) {
        [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', $null)
    } else {
        [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', $oldToken)
    }
} finally {
    if ($null -ne $junction -and (Test-Path -LiteralPath $junction)) {
        & cmd /c rmdir "$junction" 2>$null | Out-Null
    }
    Remove-Item -LiteralPath $tempBase -Recurse -Force -ErrorAction SilentlyContinue
}

if ($failures -gt 0) {
    Write-Host "FAILED: $failures assertion(s)"
    exit 1
}
Write-Host 'All export/import simulation assertions passed.'
exit 0
