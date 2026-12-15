<#
.SYNOPSIS
  Builds the Pipeline Script Sync Jenkins plugin (.hpi).

.DESCRIPTION
  Runs Maven package inside pipeline-script-sync/ and copies the resulting
  pipeline-script-sync.hpi to dist/ so it can be installed directly on Jenkins.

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

Write-Host "Building pipeline-script-sync with Maven..."
Write-Host ("  java : {0}" -f $java.Source)
Write-Host ("  mvn  : {0}" -f $mvn.Source)
Write-Host ("  args : {0}" -f ($mvnArgs -join ' '))

Push-Location $pluginDir
try {
    & $mvn.Source @mvnArgs
    if ($LASTEXITCODE -ne 0) {
        throw "Maven build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$hpi = Join-Path $pluginDir 'target\pipeline-script-sync.hpi'
if (-not (Test-Path -LiteralPath $hpi)) {
    throw "Build finished but $hpi was not found."
}

Write-Host ''
Write-Host "Build succeeded: $hpi"

if (-not $NoDist) {
    $distDir = Join-Path $root 'dist'
    New-Item -ItemType Directory -Force -Path $distDir | Out-Null
    $distHpi = Join-Path $distDir 'pipeline-script-sync.hpi'
    Copy-Item -LiteralPath $hpi -Destination $distHpi -Force
    Write-Host "Copied to:       $distHpi"
}
