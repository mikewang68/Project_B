param([Parameter(Mandatory=$true)][ValidateSet('Enable','Disable','Status')][string]$Mode)
$ErrorActionPreference='Stop'
$rootDir=(Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$runtime=Join-Path $rootDir '.local/stage2'
$flag=Join-Path $runtime 'catalog-run.enabled'
$paused=Join-Path $runtime 'catalog-run.paused'
if(!(Test-Path -LiteralPath $runtime -PathType Container)){throw 'Start the local Stage 2 preview once before enabling simulation.'}
if($Mode -eq 'Enable'){
    $stage=Get-Content -LiteralPath (Join-Path $runtime 'process.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    if($stage.jar -ne (Join-Path $runtime 'ehm-simulation.jar')){throw 'Not the Stage 2 runtime.'}
    $listener=Get-NetTCPConnection -State Listen -LocalPort 18295
    if($listener.LocalAddress -ne '127.0.0.1' -or $listener.OwningProcess -ne $stage.pid){throw 'Local preview is not listening.'}
    if(!(Test-Path -LiteralPath $flag)){
        if(Test-Path -LiteralPath $paused){Rename-Item -LiteralPath $paused -NewName 'catalog-run.enabled'}
        else{New-Item -ItemType File -Path $flag | Out-Null}
    }
}
if($Mode -eq 'Disable' -and (Test-Path -LiteralPath $flag -PathType Leaf)){
    Rename-Item -LiteralPath $flag -NewName 'catalog-run.paused'
}
if(Test-Path -LiteralPath $flag -PathType Leaf){
    Write-Host 'Catalog simulation enabled while local EHMS runs. Refresh after 15 seconds.'
    Write-Host 'http://127.0.0.1:18295/?page=realtime'
}else{
    Write-Host 'Catalog simulation disabled. Existing synthetic history retained.'
}
