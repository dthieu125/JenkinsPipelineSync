[CmdletBinding()]
param([switch]$Setup,[switch]$All,[switch]$Status,[switch]$Once,[switch]$Review,[switch]$ScriptOnly,[switch]$Settings,[switch]$Resolve,
      [ValidateSet('Review','Auto','Download')][string]$InitialMode)
$ErrorActionPreference = 'Stop'
$Setup = $Setup -or $MyInvocation.MyCommand.Name -eq 'setup.ps1'
$Once = $Once -or $Review -or $Resolve
$unix = [IO.Path]::DirectorySeparatorChar -eq '/'
$device = [Environment]::MachineName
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
            throw "Unsupported job name: $part"
        }
        $root = Join-Path $root $part
        if ((Test-Path -LiteralPath $root) -and ((Get-Item -LiteralPath $root -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Refusing linked folder: $root"
        }
    }
    return $root
}
function Install-Client($dir) {
    [void][IO.Directory]::CreateDirectory($dir)
    $path = Join-Path $dir 'sync.ps1'
    $source = [IO.File]::ReadAllText($PSCommandPath)
    if ([IO.File]::Exists($path)) {
        if ([IO.File]::ReadAllText($path) -cne $source) { throw "Existing script differs: $path" }
        return
    }
    Save-Text $path $source
}
function Get-TextHash([string]$text) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($sha.ComputeHash($utf8.GetBytes($text)))).Replace('-','').ToLowerInvariant() }
    finally { $sha.Dispose() }
}
function Get-LocalFiles($folder,$names) {
    $files = @{}
    foreach ($key in $names) {
        $files[$key] = [IO.File]::ReadAllText("$folder/$key")
    }
    return $files
}
function Get-Fingerprint($files) {
    $parts = foreach ($key in ($files.Keys | Sort-Object)) { "$key=$(Get-TextHash $files[$key])" }
    Get-TextHash ($parts -join '|')
}
function Get-Export($job,$ifHash = '') {
    $name = [uri]::EscapeDataString($job)
    $result = Invoke-Sync "configExport?folder=true&job=$name&ifHash=$ifHash"
    if ($ifHash -and $result.unchanged -and $result.baseHash -eq $ifHash) { return $null }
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
    $expected = @('config.yaml','parameters.yaml')
    if ('Jenkinsfile' -cin $state.names) { $expected += 'Jenkinsfile' }
    if (Compare-Object $expected @($state.names) -CaseSensitive) { throw 'Invalid file list' }
    $local = Get-LocalFiles $folder $expected
    $hash = Get-Fingerprint $local
    $ifHash = if ($hash -eq $state.hash) { $state.base } else { '' }
    $export = Get-Export $binding.job $ifHash
    if (!$export) { return 'Synced' }
    $remote = $export.files
    $next = Get-Fingerprint $remote
    # Jenkins may normalize XML when it accepts a script. Refresh clean metadata
    # only if the exact submitted file set is still present and the script matches.
    if ($state.reported -eq $hash -and $local.ContainsKey('Jenkinsfile') -and
        $remote.ContainsKey('Jenkinsfile') -and $local.Jenkinsfile -ceq $remote.Jenkinsfile) {
        $state.hash = $hash
    }
    if ($next -ne $hash) {
        if ($hash -ne $state.hash -and ($export.hash -ne $state.base -or $mode -eq 'Download')) {
            foreach ($key in $remote.Keys) { Save-Text "$folder/.sync/remote-$key" $remote[$key] }
            if (!$Resolve -or $remote.Count -ne $local.Count) { return 'Conflict' }
            if (!(Confirm-Resolution $folder $local $remote)) { return 'Conflict' }
            $state.hash = $next
            $state.base = $export.hash
            return 'Pending'
        }
        if ($hash -ne $state.hash -and $export.hash -eq $state.base) {
            $scriptOnlyEdit = $local.ContainsKey('Jenkinsfile') -and
                $local['config.yaml'] -ceq $remote['config.yaml'] -and
                $local['parameters.yaml'] -ceq $remote['parameters.yaml']
            if ($scriptOnlyEdit) {
                $submitted = Submit-Script $binding $state $local.Jenkinsfile (Get-TextHash $remote.Jenkinsfile) $hash
                if ($submitted -ne 'Synced') { return $submitted }
                $export = Get-Export $binding.job
                $remote = $export.files
                if ($local.Jenkinsfile -cne $remote.Jenkinsfile) { return 'Conflict' }
                $next = Get-Fingerprint $remote
            } else {
                $body = @{jobFullName=$binding.job; files=$local; baseHash=$state.base}
                $preview = Invoke-Sync configImport $body
                if ($preview.status -ne 'DRY_RUN' -or !$preview.previewHash) { throw 'Preview failed' }
                Save-Text "$folder/.sync/preview.diff" $preview.diff
                if (!$Review) {
                    Write-Host "Check .sync/preview.diff then stop sync and run sync.ps1 -Review in $folder"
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
            }
        } elseif ($state.names.Count -ne $remote.Count) {
            foreach ($key in $remote.Keys) { Save-Text "$folder/.sync/remote-$key" $remote[$key] }
            return 'Conflict'
        }
        foreach ($key in $remote.Keys) {
            if (!$local.ContainsKey($key)) { return 'Conflict' }
            if ((Get-TextHash $local[$key]) -eq (Get-TextHash $remote[$key])) { continue }
            $path = "$folder/$key"
            if ((Get-TextHash ([IO.File]::ReadAllText($path))) -ne (Get-TextHash $local[$key])) { return 'Conflict' }
            Save-Text $path $remote[$key]
        }
    }
    $state.reported = ''
    $state.hash = $next
    $state.base = $export.hash
    return 'Synced'
}
$private = if ($unix) {
    $dataHome = if ($env:XDG_DATA_HOME -and $env:XDG_DATA_HOME.StartsWith('/')) { $env:XDG_DATA_HOME } else { Join-Path $HOME '.local/share' }
    Join-Path $dataHome 'PipelineSync'
} else { Join-Path $env:LOCALAPPDATA 'PipelineSync' }
$sessionLogins = @{}
if ($Setup) {
    $spec = Read-Data "$PSScriptRoot/job.json"
    $server = $spec.url.TrimEnd('/')
    $uri = [uri]$server
    if (!$uri.IsAbsoluteUri -or $uri.UserInfo -or $uri.Query -or $uri.Fragment -or
        !($uri.Scheme -eq 'https' -or ($uri.Scheme -eq 'http' -and $uri.IsLoopback))) { throw 'Use HTTPS or local Jenkins' }
    Write-Host "Controller: $server    Job: $($spec.job)"
    $answer = if ($unix) { Read-Host 'Private root folder, e.g. /home/alex/pipeline' } else { Read-Host 'Private root folder, e.g. S:\pipeline' }
    if (($unix -and !$answer.StartsWith('/')) -or (!$unix -and $answer -notmatch '^(?:[A-Za-z]:\\|\\\\[^\\]+\\[^\\]+)')) {
        throw 'Enter an absolute path'
    }
    $root = [IO.Path]::GetFullPath($answer)
    $folder = Get-JobFolder $root $spec.job
    $meta = Join-Path $folder '.sync'
    if (Test-Path -LiteralPath "$meta/state.json") { throw 'Already configured. Use sync.ps1 or choose a fresh root.' }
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
        if (Test-Path -LiteralPath "$folder/$key") { throw "Existing $key. Use a fresh folder." }
    }
    # Stop before writing credentials or files when an existing launcher belongs to another project.
    $dir = [IO.DirectoryInfo]$folder
    $directories = @()
    while ($dir) {
        $directories += $dir.FullName
        $path = Join-Path $dir.FullName 'sync.ps1'
        if ([IO.File]::Exists($path) -and [IO.File]::ReadAllText($path) -cne [IO.File]::ReadAllText($PSCommandPath)) {
            throw "Existing script differs: $path"
        }
        if ($dir.FullName.TrimEnd([IO.Path]::DirectorySeparatorChar) -ceq $root.TrimEnd([IO.Path]::DirectorySeparatorChar)) { break }
        $dir = $dir.Parent
    }
    $id = [guid]::NewGuid().ToString()
    [void][IO.Directory]::CreateDirectory($private)
    [void][IO.Directory]::CreateDirectory($meta)
    if (!$unix) { $credential | Export-Clixml -LiteralPath "$private/$id.xml" }
    if (!$InitialMode) {
        $InitialMode = if ($full -or $remote.administrator) { 'Auto' } else { 'Review' }
    }
    Write-Host "Mode: $InitialMode. Auto immediately writes script-only edits to Jenkins."
    Save-Data "$private/$id.json" @{server=$server; job=$spec.job; root=$root; folder=$folder; mode=$InitialMode; user=$credential.UserName}
    foreach ($key in $files.Keys) { Save-Text "$folder/$key" $files[$key] }
    Save-Data "$meta/state.json" @{id=$id; hash=$hash; reported=""; last="Synced"; full=$full; names=@($files.Keys); base=$export.hash}
    foreach ($directory in $directories) { Install-Client $directory }
    $null = Invoke-Sync heartbeat @{register=$true; device=$device; links=@(@{job=$spec.job; folder=$folder; state='Synced'; mode=$InitialMode; offline=$true})}
    Write-Host "Saved $folder. Start sync.ps1 to watch changes."
    return
}

function Submit-Script($binding,$state,$text,$original,$fingerprint) {
    $hash = Get-TextHash $text
    if ($mode -eq 'Auto') {
        $result = Invoke-Sync push @{jobFullName=$binding.job; script=$text; baseHash=$original}
        if ($result.status -notin 'APPLIED','UNCHANGED') { throw "Push failed: $($result.status)" }
        $state.reported = ''
        if (!$state.full) { $state.hash = $hash }
        return 'Synced'
    } elseif ($state.reported -ne $fingerprint) {
        $result = Invoke-Sync report @{jobFullName=$binding.job; script=$text; localPath="$($binding.folder)/Jenkinsfile"}
        if ($result.status -notin 'UNCHANGED','REPORTED') { throw 'Report declined' }
        $state.reported = $fingerprint
    }
    return 'Pending'
}
function Confirm-Resolution($folder,$local,$remote) {
    foreach ($key in $remote.Keys) {
        if (!$local.ContainsKey($key)) { return $false }
        if ($local[$key] -cne $remote[$key]) {
            Write-Host "Compare $folder/$key with .sync/remote-$key"
            if (Get-Command code -ErrorAction SilentlyContinue) {
                code --diff "$folder/$key" "$folder/.sync/remote-$key" | Out-Host
            }
        }
    }
    if ($mode -ne 'Review') { Write-Host 'Switch to Review via sync.ps1 -Settings first.'; return $false }
    return (Read-Host 'Merge into local files, then type REBASE to review your edits against this server revision') -ceq 'REBASE'
}
function Sync-Job($binding,$state) {
    if ($state.full) { return Sync-Configuration $binding $state }
    $folder = $binding.folder
    $file = "$folder/Jenkinsfile"
    $local = [IO.File]::ReadAllText($file)
    $hash = Get-TextHash $local
    $name = [uri]::EscapeDataString($binding.job)
    $remote = Invoke-Sync "pull?job=$name&ifHash=$hash"
    if ($remote.unchanged -and $remote.scriptHash -eq $hash) {
        $state.hash = $hash
        $state.reported = ''
        return 'Synced'
    }
    if ($remote.jobFullName -cne $binding.job) { throw 'Unexpected job' }
    if ($hash -ne $remote.scriptHash) {
        if ($state.hash -eq $hash) {
            if ([IO.File]::ReadAllText($file) -cne $local) { return 'Conflict' }
            Save-Text $file $remote.script
        } elseif ($state.hash -ne $remote.scriptHash -or $mode -eq 'Download') {
            Save-Text "$folder/.sync/remote-Jenkinsfile" $remote.script
            if ($Resolve -and (Confirm-Resolution $folder @{Jenkinsfile=$local} @{Jenkinsfile=$remote.script})) {
                $state.hash = $remote.scriptHash
                $state.reported = ''
                return 'Pending'
            }
            return 'Conflict'
        } else {
            return Submit-Script $binding $state $local $remote.scriptHash $hash
        }
    }
    $state.hash = $remote.scriptHash
    $state.reported = ''
    return 'Synced'
}
$scope = $PSScriptRoot
$comparison = if ($unix) { [StringComparison]::Ordinal } else { [StringComparison]::OrdinalIgnoreCase }
$active = @()
try {
    foreach ($entry in Get-ChildItem -LiteralPath $private -Filter '*.json' -File) {
        $binding = Read-Data $entry.FullName
        $folder = $binding.folder
        if (!$folder.Equals($scope,$comparison) -and (!$All -or !$folder.StartsWith($scope.TrimEnd([IO.Path]::DirectorySeparatorChar) + [IO.Path]::DirectorySeparatorChar,$comparison))) { continue }
        $id = $entry.BaseName
        $stateFile = "$folder/.sync/state.json"
        if (!(Test-Path -LiteralPath $stateFile)) { Write-Warning "Missing state: $folder"; continue }
        $state = Read-Data $stateFile
        if ($state.id -ne $id) { continue }
        Write-Host "$folder  $($state.last)"
        if ($Status) { continue }
        try { $lock = [IO.File]::Open("$folder/.sync/lock",'OpenOrCreate','ReadWrite','None') }
        catch { Write-Warning "Busy or inaccessible: $folder"; continue }
        if ($Settings) {
            try {
                $choice = Read-Host 'Review (default), Auto (direct script push), or Download (read only)'
                if ($choice -cnotin 'Review','Auto','Download') { throw 'Unknown mode' }
                $binding.mode = $choice
                Save-Data $entry.FullName $binding
            } finally { $lock.Dispose() }
            continue
        }
        try {
            if ($unix) {
                $identity = $binding.server + '|' + $binding.user
                if (!$sessionLogins.ContainsKey($identity)) {
                    $secret = Read-Host "API token for $identity" -AsSecureString
                    $sessionLogins[$identity] = [pscredential]::new($binding.user,$secret)
                }
                $login = $sessionLogins[$identity]
            } else {
                $login = Import-Clixml -LiteralPath "$private/$id.xml"
            }
        } catch {
            $lock.Dispose()
            throw
        }
        $active += [pscustomobject]@{binding=$binding; state=$state; file=$stateFile; login=$login; lock=$lock;
            group=($binding.server + '|' + $login.UserName)}
    }
    if (!$active.Count) { return }
    do {
        foreach ($group in ($active | Group-Object group)) {
            $server = $group.Group[0].binding.server
            $credential = $group.Group[0].login
            $query = foreach ($item in $group.Group) {
                @{job=$item.binding.job; folder=$item.binding.folder; state='Unknown'}
            }
            try {
                $check = Invoke-Sync heartbeat @{device=$device; check=$true; links=@($query)}
            } catch { Write-Warning $_.Exception.Message; continue }
            $rows = @()
            foreach ($item in $group.Group) {
                if ($item.binding.folder -cnotin $check.allowed) {
                    Write-Warning "Disconnected or permission lost: $($item.binding.job)"
                    continue
                }
                $mode = $item.binding.mode
                $server = $item.binding.server
                $credential = $item.login
                $state = $item.state
                try {
                    $before = ConvertTo-Json $state -Compress
                    $state.last = Sync-Job $item.binding $state
                    if ($before -cne (ConvertTo-Json $state -Compress)) { Save-Data $item.file $state }
                } catch { $state.last = 'Error'; Write-Warning $_.Exception.Message }
                Write-Host "$($item.binding.job)  $($state.last)"
                $rows += @{job=$item.binding.job; folder=$item.binding.folder; state=$state.last; mode=$mode}
            }
            try { $null = Invoke-Sync heartbeat @{device=$device; links=$rows} }
            catch { Write-Warning "Heartbeat failed: $($_.Exception.Message)" }
        }
        if (!$Once) { Start-Sleep -Seconds 15 }
    } until ($Once)
} finally {
    foreach ($item in $active) { $item.lock.Dispose() }
}
