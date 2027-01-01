[CmdletBinding()]
param([switch]$Setup,[switch]$All,[switch]$Status,[switch]$Once)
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
function Install-Launcher($dir,$name,$flags) {
    $path = Join-Path $dir $name
    $line = '@powershell.exe -NoProfile -File "%~dp0.sync\client.ps1" ' + $flags
    if ([IO.File]::Exists($path) -and !([IO.File]::ReadAllText($path).StartsWith($line))) {
        throw "Existing launcher: $path"
    }
    [void][IO.Directory]::CreateDirectory("$dir\.sync")
    Save-Text "$dir\.sync\client.ps1" ([IO.File]::ReadAllText($PSCommandPath))
    Save-Text $path ($line + [Environment]::NewLine + '@pause')
}
function Get-TextHash([string]$text) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($sha.ComputeHash($utf8.GetBytes($text)))).Replace('-','').ToLowerInvariant() }
    finally { $sha.Dispose() }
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
    if (Test-Path -LiteralPath "$meta\state.json") { throw 'Already configured. Use sync.bat or choose a fresh root.' }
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
    Save-Data "$meta\state.json" @{id=$id; hash=$remote.scriptHash; reported=""; last="Synced"}
    Install-Launcher $folder 'sync.bat' ''
    $dir = [IO.DirectoryInfo]$folder
    while ($dir) {
        Install-Launcher $dir.FullName 'sync-all.bat' '-All'
        Install-Launcher $dir.FullName 'status.bat' '-All -Status'
        if ($dir.FullName.TrimEnd('\') -eq $root.TrimEnd('\')) { break }
        $dir = $dir.Parent
    }
    $null = Invoke-Sync heartbeat @{device=$env:COMPUTERNAME; links=@(@{job=$spec.job; folder=$folder; state='Synced'; offline=$true})}
    Write-Host "Saved $folder. Start sync.bat to watch changes."
    return
}

function Sync-Job($binding,$state) {
    $folder = $binding.folder
    $file = "$folder\Jenkinsfile"
    $local = [IO.File]::ReadAllText($file)
    $hash = Get-TextHash $local
    $name = [uri]::EscapeDataString($binding.job)
    $remote = Invoke-Sync "pull?job=$name"
    if ($remote.jobFullName -cne $binding.job) { throw 'Unexpected job' }
    if ($hash -ne $remote.scriptHash) {
        if ($state.hash -eq $hash) {
            if ([IO.File]::ReadAllText($file) -cne $local) { return 'Conflict' }
            Save-Text $file $remote.script
        } elseif ($state.hash -ne $remote.scriptHash) {
            Save-Text "$folder\.sync\remote.groovy" $remote.script
            return 'Conflict'
        } else {
            if ($state.reported -ne $hash) {
                $result = Invoke-Sync report @{jobFullName=$binding.job; script=$local; localPath=$file}
                if ($result.status -notin 'UNCHANGED','REPORTED') { throw 'Report declined' }
                $state.reported = $hash
            }
            return 'Pending'
        }
    }
    $state.hash = $remote.scriptHash
    $state.reported = ''
    return 'Synced'
}
$scope = (Get-Item -LiteralPath $PSScriptRoot -Force).Parent.FullName
$active = @()
try {
    foreach ($entry in Get-ChildItem -LiteralPath $private -Filter '*.json' -File) {
        $binding = Read-Data $entry.FullName
        $folder = $binding.folder
        if ($folder -ne $scope -and (!$All -or !$folder.StartsWith($scope.TrimEnd('\') + '\',[StringComparison]::OrdinalIgnoreCase))) { continue }
        $id = $entry.BaseName
        $stateFile = "$folder\.sync\state.json"
        if (!(Test-Path -LiteralPath $stateFile)) { Write-Warning "Missing state: $folder"; continue }
        $state = Read-Data $stateFile
        if ($state.id -ne $id) { continue }
        Write-Host "$folder  $($state.last)"
        if ($Status) { continue }
        try { $lock = [IO.File]::Open("$folder\.sync\lock",'OpenOrCreate','ReadWrite','None') }
        catch { Write-Warning "Busy or inaccessible: $folder"; continue }
        $login = Import-Clixml -LiteralPath "$private\$id.xml"
        $active += [pscustomobject]@{binding=$binding; state=$state; file=$stateFile; login=$login; lock=$lock;
            group=($binding.server + '|' + $login.UserName)}
    }
    if (!$active.Count) { return }
    do {
        foreach ($group in ($active | Group-Object group)) {
            $rows = @()
            foreach ($item in $group.Group) {
                $server = $item.binding.server
                $credential = $item.login
                $state = $item.state
                try {
                    $before = ConvertTo-Json $state -Compress
                    $state.last = Sync-Job $item.binding $state
                    if ($before -cne (ConvertTo-Json $state -Compress)) { Save-Data $item.file $state }
                } catch { $state.last = 'Error'; Write-Warning $_.Exception.Message }
                Write-Host "$($item.binding.job)  $($state.last)"
                $rows += @{job=$item.binding.job; folder=$item.binding.folder; state=$state.last}
            }
            try { $null = Invoke-Sync heartbeat @{device=$env:COMPUTERNAME; links=$rows} }
            catch { Write-Warning "Heartbeat failed: $($_.Exception.Message)" }
        }
        if (!$Once) { Start-Sleep -Seconds 15 }
    } until ($Once)
} finally {
    foreach ($item in $active) { $item.lock.Dispose() }
}
