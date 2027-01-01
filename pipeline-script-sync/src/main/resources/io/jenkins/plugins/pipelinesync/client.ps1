[CmdletBinding()]
param([switch]$Setup,[switch]$All,[switch]$Status,[switch]$Once,[switch]$Review,[switch]$ScriptOnly)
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
function Get-LocalFiles($folder,$names) {
    $files = @{}
    foreach ($key in $names) {
        $files[$key] = [IO.File]::ReadAllText("$folder\$key")
    }
    return $files
}
function Get-Fingerprint($files) {
    $parts = foreach ($key in ($files.Keys | Sort-Object)) { "$key=$(Get-TextHash $files[$key])" }
    Get-TextHash ($parts -join '|')
}
function Get-Export($job) {
    $name = [uri]::EscapeDataString($job)
    $result = Invoke-Sync "configExport?folder=true&job=$name"
    if ($result.jobFullName -cne $job -or !$result.baseHash -or !$result.files) { throw 'Unexpected export' }
    $files = @{}
    foreach ($field in $result.files.PSObject.Properties) {
        if ($field.Name -cnotin 'config.yaml','parameters.yaml','Jenkinsfile') { throw 'Unexpected filename' }
        $files[$field.Name] = [string]$field.Value
    }
    if (!$files['config.yaml'] -or !$files['parameters.yaml']) { throw 'Missing configuration' }
    @{files=$files; hash=$result.baseHash}
}
function Sync-Configuration($binding,$state) {
    $folder = $binding.folder
    $local = Get-LocalFiles $folder $state.names
    $hash = Get-Fingerprint $local
    $export = Get-Export $binding.job
    $remote = $export.files
    $next = Get-Fingerprint $remote
    if ($next -ne $hash) {
        if ($hash -ne $state.hash -and $export.hash -eq $state.base) {
            $body = @{jobFullName=$binding.job; files=$local; baseHash=$state.base}
            $preview = Invoke-Sync configImport $body
            if ($preview.status -ne 'DRY_RUN' -or !$preview.previewHash) { throw 'Preview failed' }
            Save-Text "$folder\.sync\preview.diff" $preview.diff
            if (!$Review) {
                Write-Host "Check .sync\preview.diff then stop sync and run review.bat in $folder"
                return 'Pending'
            }
            Write-Host "Target $server / $($binding.job)"
            Write-Host $preview.diff
            if ((Read-Host 'Type APPLY to replace this job configuration') -cne 'APPLY') { return 'Pending' }
            if ((Get-Fingerprint (Get-LocalFiles $folder $state.names)) -ne $hash) { return 'Conflict' }
            $body.apply = $true
            $body.previewHash = $preview.previewHash
            $result = Invoke-Sync configImport $body
            if ($result.status -notin 'APPLIED','UNCHANGED','UPDATED') { throw "Check job: $($result.status)" }
            $export = Get-Export $binding.job
            $remote = $export.files
            $next = Get-Fingerprint $remote
        } elseif ($hash -ne $state.hash -or $state.names.Count -ne $remote.Count) {
            foreach ($key in $remote.Keys) { Save-Text "$folder\.sync\remote-$key" $remote[$key] }
            return 'Conflict'
        }
        foreach ($key in $remote.Keys) {
            if (!$local.ContainsKey($key)) { return 'Conflict' }
            if ((Get-TextHash $local[$key]) -eq (Get-TextHash $remote[$key])) { continue }
            $path = "$folder\$key"
            if ((Get-TextHash ([IO.File]::ReadAllText($path))) -ne (Get-TextHash $local[$key])) { return 'Conflict' }
            Save-Text $path $remote[$key]
        }
    }
    $state.hash = $next
    $state.base = $export.hash
    return 'Synced'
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
    $full = !$ScriptOnly
    if ($full) {
        try { $export = Get-Export $spec.job }
        catch {
            if ([int]$_.Exception.Response.StatusCode -ne 403) { throw }
            Write-Warning 'Full configuration requires Admin. Downloading the inline script only.'
            $full = $false
        }
    }
    if ($full) {
        $files = $export.files
        $hash = Get-Fingerprint $files
    } else {
        $name = [uri]::EscapeDataString($spec.job)
        $remote = Invoke-Sync "pull?job=$name"
        if ($remote.jobFullName -cne $spec.job) { throw 'Unexpected job' }
        $files = @{Jenkinsfile=$remote.script}
        $hash = $remote.scriptHash
    }
    foreach ($key in $files.Keys) {
        if (Test-Path -LiteralPath "$folder\$key") { throw "Existing $key. Use a fresh folder." }
    }
    $id = [guid]::NewGuid().ToString()
    [void][IO.Directory]::CreateDirectory($private)
    [void][IO.Directory]::CreateDirectory($meta)
    $credential | Export-Clixml -LiteralPath "$private\$id.xml"
    Save-Data "$private\$id.json" @{server=$server; job=$spec.job; root=$root; folder=$folder}
    foreach ($key in $files.Keys) { Save-Text "$folder\$key" $files[$key] }
    Save-Data "$meta\state.json" @{id=$id; hash=$hash; reported=""; last="Synced"; full=$full; names=@($files.Keys); base=$export.hash}
    if ($full) { Install-Launcher $folder 'review.bat' '-Review -Once' }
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
    if ($state.full) { return Sync-Configuration $binding $state }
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
