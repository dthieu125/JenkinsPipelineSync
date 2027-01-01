$ErrorActionPreference='Stop'
$source=(Resolve-Path "$PSScriptRoot/../../pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/client.ps1").Path
$temp=Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
[void][IO.Directory]::CreateDirectory($temp)
$previous=$env:LOCALAPPDATA
try {
    $env:LOCALAPPDATA=$temp
    Copy-Item -LiteralPath $source -Destination $temp
    [IO.File]::WriteAllText("$temp\job.json",'{"job":"Backend/Test_App","url":"http://localhost/jenkins/"}')
    function Read-Host { $temp }
    function Get-Credential { [pscredential]::new('tester',(ConvertTo-SecureString 'dummy' -AsPlainText -Force)) }
    $remoteText="echo 'hello'"
    function Invoke-RestMethod {
        if ($request.Uri -match '/pull\?') {
            return @{jobFullName='Backend/Test_App'; script=$remoteText; scriptHash=(Get-TextHash $remoteText)}
        }
        if ($request.Uri -match '/report$') {return @{status='REPORTED'}}
        if ($request.Uri -notmatch '/heartbeat$') { throw "Unexpected request $($request.Uri)" }
        $payload=$utf8.GetString($request.Body) | ConvertFrom-Json
        [IO.File]::WriteAllText("$temp\beat",$payload.links[0].state)
    }
    & "$temp\client.ps1" -Setup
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
} finally {
    $env:LOCALAPPDATA=$previous
    if ((Split-Path $temp -Parent) -eq [IO.Path]::GetTempPath().TrimEnd('\') -and (Split-Path $temp -Leaf) -match '^[\da-f-]{36}$') {
        Remove-Item -LiteralPath $temp -Recurse -Force
    }
}
