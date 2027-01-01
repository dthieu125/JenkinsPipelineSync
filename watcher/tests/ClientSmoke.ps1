$ErrorActionPreference='Stop'
$source=(Resolve-Path "$PSScriptRoot/../../pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/client.ps1").Path
$temp=Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
[void][IO.Directory]::CreateDirectory($temp)
$previous=$env:LOCALAPPDATA
try {
    $env:LOCALAPPDATA=$temp
    Copy-Item -LiteralPath $source -Destination $temp
    [IO.File]::WriteAllText("$temp\job.json",'{"job":"Backend/Test_App","url":"http://localhost/jenkins/"}')
    function Read-Host { if ($args[0] -like 'Review (*') {return $newMode}; if ($args[0] -like 'Type APPLY*') {return 'APPLY'}; $temp }
    function Get-Credential { [pscredential]::new('tester',(ConvertTo-SecureString 'dummy' -AsPlainText -Force)) }
    $remoteText="echo 'hello'"
    function Invoke-RestMethod {
        if ($request.Uri -match '/configExport') {
            return @{jobFullName='Full'; baseHash=$mock.base; files=[pscustomobject]@{'config.yaml'='config';'parameters.yaml'=$mock.parameters;Jenkinsfile=$remoteText}}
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
            return @{status='APPLIED'}
        }
        if ($request.Uri -match '/report$') {return @{status='REPORTED'}}
        if ($request.Uri -notmatch '/heartbeat$') { throw "Unexpected request $($request.Uri)" }
        $payload=$utf8.GetString($request.Body) | ConvertFrom-Json
        if ($payload.check) {return @{allowed=@($payload.links.folder)}}
        [IO.File]::WriteAllText("$temp\beat",$payload.links[0].state)
    }
    & "$temp\client.ps1" -Setup -ScriptOnly
    $folder="$temp\Backend\Test_App"
    foreach($file in "$folder\sync.bat","$temp\sync-all.bat","$temp\Backend\sync-all.bat","$temp\status.bat"){
        if(!(Test-Path -LiteralPath $file)){ throw "Missing $file" }
    }
    function Check-State($expected){
        [IO.File]::WriteAllText("$temp\beat",'')
        & "$temp\.sync\client.ps1" -All -Once
        if([IO.File]::ReadAllText("$temp\beat") -ne $expected){throw "Expected $expected"}
    }
    Check-State Synced
    $remoteText="echo 'new'"
    Check-State Synced
    if([IO.File]::ReadAllText("$folder\Jenkinsfile") -ne $remoteText){throw 'Remote pull failed'}
    [IO.File]::WriteAllText("$folder\Jenkinsfile","echo 'local'")
    Check-State Pending
    $remoteText="echo 'other'"
    Check-State Conflict
    if([IO.File]::ReadAllText("$folder\Jenkinsfile") -ne "echo 'local'"){throw 'Lost local edit'}
    [IO.File]::WriteAllText("$temp\job.json",'{"job":"Full","url":"http://localhost/jenkins/"}')
    $mock=@{base='before'}
    $mock.parameters='VERSION'
    & "$temp\client.ps1" -Setup
    [IO.File]::WriteAllText("$temp\Full\parameters.yaml",'BUILD_NUMBER')
    & "$temp\Full\.sync\client.ps1" -Once
    if ($mock.base -ne 'before' -or [IO.File]::ReadAllText("$temp\beat") -ne 'Pending') {throw 'No preview'}
    & "$temp\Full\.sync\client.ps1" -Once -Review
    if ($mock.parameters -ne 'BUILD_NUMBER') {throw 'Configuration not applied'}
    $mock.parameters='REMOTE'
    $mock.base='updated'
    & "$temp\Full\.sync\client.ps1" -Once
    if ([IO.File]::ReadAllText("$temp\Full\parameters.yaml") -ne 'REMOTE') {throw 'Config pull failed'}
    $newMode='Download'
    & "$temp\Full\.sync\client.ps1" -Settings
    [IO.File]::WriteAllText("$temp\Full\Jenkinsfile","echo 'auto'")
    & "$temp\Full\.sync\client.ps1" -Once
    if ($mock.pushed -or [IO.File]::ReadAllText("$temp\beat") -ne 'Conflict') {throw 'Download mode failed'}
    $newMode='Auto'
    & "$temp\Full\.sync\client.ps1" -Settings
    & "$temp\Full\.sync\client.ps1" -Once
    if ($mock.pushed -ne "echo 'auto'") {throw 'Auto mode failed'}
} finally {
    $env:LOCALAPPDATA=$previous
    if ((Split-Path $temp -Parent) -eq [IO.Path]::GetTempPath().TrimEnd('\') -and (Split-Path $temp -Leaf) -match '^[\da-f-]{36}$') {
        Remove-Item -LiteralPath $temp -Recurse -Force
    }
}
