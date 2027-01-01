[CmdletBinding()]
param([switch]$Setup)
$ErrorActionPreference = 'Stop'
$utf8 = New-Object Text.UTF8Encoding($false)
function Read-Data($path) {
    [IO.File]::ReadAllText($path) | ConvertFrom-Json
}
function Save-Text($path, [string]$text) {
    $temp = "$path.$([guid]::NewGuid()).tmp"
    [IO.File]::WriteAllText($temp,$text,$utf8)
    if ([IO.File]::Exists($path)) { [IO.File]::Replace($temp,$path,"$temp.bak"); [IO.File]::Delete("$temp.bak") }
    else { [IO.File]::Move($temp,$path) }
}
function Save-Data($path,$data) {
    Save-Text $path (ConvertTo-Json -InputObject $data -Depth 12 -Compress)
}
function Invoke-Sync($route,$body) {
    $pair = $credential.UserName + ':' + $credential.GetNetworkCredential().Password
    $request = @{
        Uri = "$server/script-sync-api/$route"
        Headers = @{Authorization='Basic ' + [Convert]::ToBase64String($utf8.GetBytes($pair))}
        MaximumRedirection = 0
        TimeoutSec = 15
        UseBasicParsing = $true
    }
    if ($null -ne $body) {
        $request.Method = 'Post'
        $request.ContentType = 'application/json; charset=utf-8'
        $request.Body = $utf8.GetBytes((ConvertTo-Json -InputObject $body -Depth 12 -Compress))
    }
    Invoke-RestMethod @request
}
function Get-JobFolder($root,$job) {
    foreach ($part in $job.Split('/')) {
        if (!$part -or $part -match '[\\:*?"<>|\x00-\x1f]|[. ]$|^(CON|PRN|AUX|NUL|COM\d|LPT\d)(\.|$)|^\.sync$') {
            throw "Unsupported Windows job name: $part"
        }
        $root = Join-Path $root $part
        if ((Test-Path -LiteralPath $root) -and ((Get-Item -LiteralPath $root -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Refusing linked folder: $root"
        }
    }
    return $root
}
$private = Join-Path $env:LOCALAPPDATA 'PipelineSync'
if ($Setup) {
    $spec = Read-Data "$PSScriptRoot\job.json"
    $server = $spec.url.TrimEnd('/')
    $uri = [uri]$server
    if (!$uri.IsAbsoluteUri -or $uri.UserInfo -or $uri.Query -or $uri.Fragment -or
        !($uri.Scheme -eq 'https' -or ($uri.Scheme -eq 'http' -and $uri.IsLoopback))) { throw 'Use HTTPS or local Jenkins' }
    Write-Host "Controller: $server    Job: $($spec.job)"
    $root = [IO.Path]::GetFullPath((Read-Host 'Private root folder, e.g. S:\pipeline'))
    $folder = Get-JobFolder $root $spec.job
    $meta = Join-Path $folder '.sync'
    if (Test-Path -LiteralPath $meta) { throw 'Already configured. Use sync.bat or choose a fresh root.' }
    $credential = Get-Credential -Message "Check $server then enter Jenkins user and API token"
    $name = [uri]::EscapeDataString($spec.job)
    $remote = Invoke-Sync "pull?job=$name"
    if ($remote.jobFullName -cne $spec.job) { throw 'Unexpected job' }
    if (Test-Path -LiteralPath "$folder\Jenkinsfile") { throw 'Preserve existing files. Use a new folder.' }
    $id = [guid]::NewGuid().ToString()
    [void][IO.Directory]::CreateDirectory($private)
    [void][IO.Directory]::CreateDirectory($meta)
    $credential | Export-Clixml -LiteralPath "$private\$id.xml"
    Save-Data "$private\$id.json" @{server=$server; job=$spec.job; root=$root; folder=$folder}
    Save-Text "$folder\Jenkinsfile" $remote.script
    Save-Data "$meta\state.json" @{id=$id; hash=$remote.scriptHash}
    Write-Host "Saved $folder"
    return
}
