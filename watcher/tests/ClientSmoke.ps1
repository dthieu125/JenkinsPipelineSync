$ErrorActionPreference='Stop'
$source=(Resolve-Path "$PSScriptRoot/../../pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/client.ps1").Path
$temp=Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
[void][IO.Directory]::CreateDirectory($temp)
$previous=$env:LOCALAPPDATA
$previousXdg=$env:XDG_DATA_HOME
try {
    $env:LOCALAPPDATA=$temp
    $env:XDG_DATA_HOME=$temp
    Copy-Item -LiteralPath $source -Destination $temp
    [IO.File]::WriteAllText("$temp/job.json",'{"job":"Backend/Test_App","url":"http://localhost/jenkins/"}')
    function Read-Host { if ($args -contains '-AsSecureString') {return ConvertTo-SecureString 'dummy' -AsPlainText -Force}; if ($args[0] -like 'Review (*') {return $newMode}; if ($args[0] -like 'Type APPLY*') {return 'APPLY'}; $temp }
    function Get-Credential { [pscredential]::new('tester',(ConvertTo-SecureString 'dummy' -AsPlainText -Force)) }
    $remoteText="echo 'hello'"
    function Invoke-RestMethod {
        if ($request.Uri -match '/configExport') {
            return @{jobFullName='Full'; baseHash=$mock.base; files=[pscustomobject]@{'config.yaml'='config';'parameters.yaml'=$mock.parameters;Jenkinsfile=$(if($mock.saved){$mock.saved}else{$remoteText})}}
        }
        if ($request.Uri -match '/configImport') {
            $payload=$utf8.GetString($request.Body) | ConvertFrom-Json
            if (!$payload.apply) { return @{status='DRY_RUN'; previewHash='checked'; diff='Changed VERSION'} }
            if ($payload.previewHash -ne 'checked') {throw 'Missing preview'}
            $mock.parameters=$payload.files.'parameters.yaml'
            $mock.base='after'
            return @{status='APPLIED'}
        }
        if ($request.Uri -match '/pull\?') {
            return @{jobFullName='Backend/Test_App'; script=$remoteText; scriptHash=(Get-TextHash $remoteText)}
        }
        if ($request.Uri -match '/push$') {
            $payload=$utf8.GetString($request.Body) | ConvertFrom-Json
            if ($payload.baseHash -ne (Get-TextHash $remoteText)) {throw 'Unsafe write'}
            $mock.pushed=$payload.script
            $mock.saved=$payload.script
            return @{status='APPLIED'}
        }
        if ($request.Uri -match '/report$') {return @{status='REPORTED'}}
        if ($request.Uri -notmatch '/heartbeat$') { throw "Unexpected request $($request.Uri)" }
        $payload=$utf8.GetString($request.Body) | ConvertFrom-Json
        if ($payload.check) {return @{allowed=@($payload.links.folder)}}
        [IO.File]::WriteAllText("$temp/beat",$payload.links[0].state)
    }
    & "$temp/client.ps1" -Setup -ScriptOnly
    $folder="$temp/Backend/Test_App"
    if ($IsLinux -and (Get-ChildItem "$temp/PipelineSync" -Filter '*.xml')) {throw 'Unexpected credential file on Linux'}
    foreach($file in "$folder/sync.ps1","$temp/sync.ps1","$temp/Backend/sync.ps1"){
        if(!(Test-Path -LiteralPath $file)){ throw "Missing $file" }
    }
    function Check-State($expected){
        [IO.File]::WriteAllText("$temp/beat",'')
        & "$temp/sync.ps1" -All -Once
        if([IO.File]::ReadAllText("$temp/beat") -ne $expected){throw "Expected $expected"}
    }
    Check-State Synced
    $remoteText="echo 'new'"
    Check-State Synced
    if([IO.File]::ReadAllText("$folder/Jenkinsfile") -ne $remoteText){throw 'Remote pull failed'}
    [IO.File]::WriteAllText("$folder/Jenkinsfile","echo 'local'")
    Check-State Pending
    $remoteText="echo 'other'"
    Check-State Conflict
    if([IO.File]::ReadAllText("$folder/Jenkinsfile") -ne "echo 'local'"){throw 'Lost local edit'}
    [IO.File]::WriteAllText("$temp/job.json",'{"job":"Full","url":"http://localhost/jenkins/"}')
    $mock=@{base='before'}
    $mock.parameters='VERSION'
    & "$temp/client.ps1" -Setup
    [IO.File]::WriteAllText("$temp/Full/parameters.yaml",'BUILD_NUMBER')
    & "$temp/Full/sync.ps1" -Once
    if ($mock.base -ne 'before' -or [IO.File]::ReadAllText("$temp/beat") -ne 'Pending') {throw 'No preview'}
    & "$temp/Full/sync.ps1" -Once -Review
    if ($mock.parameters -ne 'BUILD_NUMBER') {throw 'Configuration not applied'}
    $mock.parameters='REMOTE'
    $mock.base='updated'
    & "$temp/Full/sync.ps1" -Once
    if ([IO.File]::ReadAllText("$temp/Full/parameters.yaml") -ne 'REMOTE') {throw 'Config pull failed'}
    [IO.File]::WriteAllText("$temp/Full/Jenkinsfile","echo 'default'")
    & "$temp/Full/sync.ps1" -Once
    if ($mock.pushed -ne "echo 'default'" -or [IO.File]::ReadAllText("$temp/beat") -ne 'Synced') {throw 'Admin must sync directly'}
    $mock.pushed=$null
    $remoteText=$mock.saved
    $newMode='Download'
    & "$temp/Full/sync.ps1" -Settings
    [IO.File]::WriteAllText("$temp/Full/Jenkinsfile","echo 'auto'")
    & "$temp/Full/sync.ps1" -Once
    if ($mock.pushed -or [IO.File]::ReadAllText("$temp/beat") -ne 'Conflict') {throw 'Download mode failed'}
    $newMode='Auto'
    & "$temp/Full/sync.ps1" -Settings
    & "$temp/Full/sync.ps1" -Once
    if ($mock.pushed -ne "echo 'auto'") {throw 'Auto mode failed'}
} finally {
    $env:LOCALAPPDATA=$previous
    $env:XDG_DATA_HOME=$previousXdg
    if ((Split-Path $temp -Parent) -eq [IO.Path]::GetTempPath().TrimEnd([IO.Path]::DirectorySeparatorChar) -and (Split-Path $temp -Leaf) -match '^[0-9a-f-]{36}$') {
        Remove-Item -LiteralPath $temp -Recurse -Force
    }
}
