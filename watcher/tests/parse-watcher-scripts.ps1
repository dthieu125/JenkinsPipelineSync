$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$files = @(
    (Join-Path $root 'watcher.ps1'),
    (Join-Path $root 'setup.ps1'),
    (Join-Path $root 'script-sync-cli.ps1'),
    (Join-Path $root 'export.ps1'),
    (Join-Path $root 'import.ps1')
)
$failed = $false
foreach ($file in $files) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) {
        Write-Error "Missing script: $file"
        $failed = $true
        continue
    }
    $tokens = $null
    $errors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($file, [ref]$tokens, [ref]$errors)
    if ($errors -and $errors.Count -gt 0) {
        $failed = $true
        Write-Host "FAIL $file"
        foreach ($e in $errors) {
            Write-Host ("  line {0}: {1}" -f $e.Extent.StartLineNumber, $e.Message)
        }
    } else {
        Write-Host "OK   $file"
    }
}
if ($failed) { exit 1 }
exit 0
