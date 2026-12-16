<#
.SYNOPSIS
  Builds the Pipeline Script Sync Jenkins plugin (.hpi).

.DESCRIPTION
  Runs Maven package inside pipeline-script-sync/ and copies the versioned
  pipeline-script-sync-<version>.hpi to dist/ so it can be installed directly
  on Jenkins.

  Requirements:
    - JDK 17+ (JAVA_HOME or java on PATH)
    - Maven 3.9+ (MAVEN_HOME or mvn on PATH)
  If java/mvn are not on PATH, the script tries $env:USERPROFILE\tools\env.ps1
  when that helper exists.

.PARAMETER SkipTests
  Pass -DskipTests to Maven.

.PARAMETER NoClean
  Skip the Maven "clean" phase (incremental build).

.PARAMETER NoDist
  Do not copy the built .hpi into dist/.

.EXAMPLE
  .\build.ps1
  .\build.ps1 -SkipTests
#>
[CmdletBinding()]
param(
    [switch]$SkipTests,
    [switch]$NoClean,
    [switch]$NoDist
)

$ErrorActionPreference = 'Stop'

$root = $PSScriptRoot
if (-not $root) {
    $root = Split-Path -Parent $MyInvocation.MyCommand.Path
}
$pluginDir = Join-Path $root 'pipeline-script-sync'
$pom = Join-Path $pluginDir 'pom.xml'

if (-not (Test-Path -LiteralPath $pom)) {
    throw "Cannot find $pom"
}

# Resolve the plugin version from pom.xml (supports ${changelist} property).
[xml]$pomXml = Get-Content -LiteralPath $pom -Raw
$pluginVersion = [string]$pomXml.project.version
if ($pluginVersion -match '^\$\{(.+)\}$') {
    $propName = $Matches[1]
    $pluginVersion = [string]$pomXml.project.properties.$propName
}
if (-not $pluginVersion -or $pluginVersion -match '^\$\{') {
    throw "Could not resolve plugin version from $pom"
}

$needsTool = (-not (Get-Command java -ErrorAction SilentlyContinue)) -or
             (-not (Get-Command mvn -ErrorAction SilentlyContinue))
$envScript = Join-Path $env:USERPROFILE 'tools\env.ps1'
if ($needsTool -and (Test-Path -LiteralPath $envScript)) {
    Write-Host "Loading toolchain from $envScript"
    . $envScript
}

$java = Get-Command java -ErrorAction SilentlyContinue
if (-not $java) {
    throw 'Java not found. Install JDK 17+ and set JAVA_HOME, or add java to PATH.'
}
$mvn = Get-Command mvn -ErrorAction SilentlyContinue
if (-not $mvn) {
    throw 'Maven not found. Install Maven 3.9+ and set MAVEN_HOME, or add mvn to PATH.'
}

$mvnArgs = @('-B')
if (-not $NoClean) {
    $mvnArgs += 'clean'
}
$mvnArgs += 'package'
if ($SkipTests) {
    $mvnArgs += '-DskipTests'
}

Write-Host "Building pipeline-script-sync $pluginVersion with Maven..."
Write-Host ("  version : {0}" -f $pluginVersion)
Write-Host ("  java : {0}" -f $java.Source)
Write-Host ("  mvn  : {0}" -f $mvn.Source)
Write-Host ("  args : {0}" -f ($mvnArgs -join ' '))

Push-Location $pluginDir
$previousErrorAction = $ErrorActionPreference
try {
    # Windows PowerShell 5.1 can turn Maven's stderr warnings into terminating
    # NativeCommandError under ErrorActionPreference=Stop; let Maven exit code
    # decide success instead.
    $ErrorActionPreference = 'Continue'
    & $mvn.Source @mvnArgs
    $mvnExitCode = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $previousErrorAction
    Pop-Location
}
if ($mvnExitCode -ne 0) {
    throw "Maven build failed with exit code $mvnExitCode"
}

$hpi = Join-Path $pluginDir ("target\pipeline-script-sync-{0}.hpi" -f $pluginVersion)
if (-not (Test-Path -LiteralPath $hpi)) {
    throw "Build finished but $hpi was not found."
}

Write-Host ''
Write-Host "Build succeeded: $hpi"

if (-not $NoDist) {
    $distDir = Join-Path $root 'dist'
    New-Item -ItemType Directory -Force -Path $distDir | Out-Null
    $distHpi = Join-Path $distDir ("pipeline-script-sync-{0}.hpi" -f $pluginVersion)
    Copy-Item -LiteralPath $hpi -Destination $distHpi -Force
    Write-Host "Copied to:       $distHpi"
    Write-Host "Version:         $pluginVersion"
}
