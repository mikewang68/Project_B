param([string]$JavaHome='', [string]$Maven='', [switch]$SkipBuild, [switch]$Stop, [switch]$Stage2Local,
      [switch]$EnableDeepSeek, [string]$DeepSeekKeyFile='', [switch]$PsmsContractTest)
$ErrorActionPreference='Stop'
$ehmRoot=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$runRoot=Join-Path $ehmRoot $(if($Stage2Local){'.local/stage2'}else{'.local/simulation'})
if($PsmsContractTest){
    if(!$Stage2Local -or $EnableDeepSeek){throw 'PSMS contract tests require offline Stage2Local.'}
    $runRoot=Join-Path $ehmRoot '.local/psms-contract'
}
$localPort=if($Stage2Local){18295}else{18294}
$localPage=if($Stage2Local){'fleet'}else{'sample-workbench'}
$localUrl="http://127.0.0.1:$localPort"
$statePath=Join-Path $runRoot 'process.json'
$utf8=New-Object System.Text.UTF8Encoding($false)
if(($EnableDeepSeek -or $DeepSeekKeyFile) -and -not $Stage2Local){throw 'DeepSeek opt-in is limited to the dedicated Stage 2 loopback preview.'}
if($DeepSeekKeyFile -and -not $EnableDeepSeek){throw 'Use -EnableDeepSeek with -DeepSeekKeyFile.'}
if(Test-Path -LiteralPath $statePath){
    $saved=Get-Content -LiteralPath $statePath -Raw -Encoding UTF8 | ConvertFrom-Json
    $process=Get-CimInstance Win32_Process -Filter ('ProcessId = '+[int]$saved.pid)
    $expectedJar=Join-Path $runRoot 'ehm-simulation.jar'
    if($process -and $process.Name -eq 'java.exe' -and $saved.jar -eq $expectedJar -and
        $process.CommandLine -and $process.CommandLine.Contains(('-jar "'+$expectedJar+'"'))){
        if($Stop){
            $matched=Get-Process -Id $saved.pid
            Stop-Process -InputObject $matched
            if(!$matched.WaitForExit(10000)){throw 'Preview is still stopping. Retry later.'}
            Write-Host 'Local simulation stopped. Database and logs retained.'; exit 0
        }
        if($EnableDeepSeek -and -not $saved.deepSeekOptIn){throw 'Offline preview already running. Stop it with -Stage2Local -Stop, then start with -EnableDeepSeek.'}
        Write-Host "Simulation already running: $localUrl/?page=$localPage"; exit 0
    }
}
if($Stop){Write-Host 'No matching simulation process. No other process was stopped.'; exit 0}
if(Get-NetTCPConnection -LocalPort $localPort -State Listen -ErrorAction SilentlyContinue){throw "Port $localPort is occupied. No process was stopped."}
$selectedKeyPath=''
if($DeepSeekKeyFile){
    $item=Get-Item -LiteralPath $DeepSeekKeyFile -ErrorAction Stop
    if($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or $item.Length -lt 10 -or $item.Length -gt 1024){
        throw 'Provide a private regular file containing only the DeepSeek key.'
    }
    $selectedKeyPath=$item.FullName
}
if(!$JavaHome){$JavaHome=$env:JAVA_HOME}
if(!$JavaHome){$javaCmd=Get-Command java.exe -ErrorAction SilentlyContinue;if($javaCmd){$JavaHome=Split-Path (Split-Path $javaCmd.Source)}}
if(!$JavaHome){throw 'Java 17 required. Pass -JavaHome <JDK17 directory>.'}
$java=Join-Path $JavaHome 'bin/java.exe'
if(!(Test-Path -LiteralPath $java)){throw 'Java executable not found.'}
$releasePath=Join-Path $JavaHome 'release'
if(!(Test-Path -LiteralPath $releasePath)){throw 'Cannot verify Java runtime. Pass -JavaHome pointing to a JDK 17 or newer installation.'}
$versionText=[IO.File]::ReadAllText($releasePath)
if($versionText -notmatch '(?m)^JAVA_VERSION="(?:1\.)?(\d+)'){
    throw 'Cannot read JAVA_VERSION from JDK release file. A JDK 17 or newer is required.'
}
if([int]$Matches[1] -lt 17){throw ('Java '+$Matches[1]+' is too old. Pass -JavaHome pointing to JDK 17 or newer; global Java settings were not changed.')}
if(!$Maven){$mvnCmd=Get-Command mvn.cmd -ErrorAction SilentlyContinue;if($mvnCmd){$Maven=$mvnCmd.Source}}
if(!$SkipBuild){
    if(!$Maven){throw 'Maven required. Pass -Maven <absolute mvn.cmd path> or build first and use -SkipBuild.'}
    $env:JAVA_HOME=$JavaHome
    Push-Location (Join-Path $ehmRoot 'source/backend')
    try{& $Maven -q -Psimulation-local -DskipTests package;if($LASTEXITCODE -ne 0){throw 'Build failed; no service started.'}}finally{Pop-Location}
}
$buildJar=Join-Path $ehmRoot 'source/backend/target/ehm-demo-0.1.0.jar'
if(!(Test-Path -LiteralPath $buildJar)){throw 'Build JAR missing.'}
New-Item -ItemType Directory -Path $runRoot -Force | Out-Null
# Private credentials and database are outside the tracked source tree and readable only locally.
$acl=New-Object System.Security.AccessControl.DirectorySecurity
$acl.SetAccessRuleProtection($true,$false)
$owner=[System.Security.Principal.WindowsIdentity]::GetCurrent().Name
$rule=New-Object System.Security.AccessControl.FileSystemAccessRule($owner,'FullControl','ContainerInherit,ObjectInherit','None','Allow')
$acl.AddAccessRule($rule);(Get-Item -LiteralPath $runRoot).SetAccessControl($acl)
function New-LocalSecret {
    $bytes=New-Object byte[] 24;$rng=[System.Security.Cryptography.RandomNumberGenerator]::Create()
    try{$rng.GetBytes($bytes);return [Convert]::ToBase64String($bytes)}finally{$rng.Dispose()}
}
$accountsPath=Join-Path $runRoot 'accounts.private.json'
if(!(Test-Path -LiteralPath $accountsPath)){
    $accounts=@(@{username='simadmin';password=(New-LocalSecret);displayName='Local simulation admin';role='SUPER_ADMIN'},@{username='simviewer';password=(New-LocalSecret);displayName='Local simulation viewer';role='USER'})
    [IO.File]::WriteAllText($accountsPath,($accounts | ConvertTo-Json -Depth 4),$utf8)
}
$dbSecret=Join-Path $runRoot 'database.password'
if(!(Test-Path -LiteralPath $dbSecret)){[IO.File]::WriteAllText($dbSecret,(New-LocalSecret),$utf8)}
$jar=Join-Path $runRoot 'ehm-simulation.jar';Copy-Item -LiteralPath $buildJar -Destination $jar -Force
$envBackup=@{}
function Local-EnvironmentKeys {
    Get-ChildItem Env: | Where-Object { $_.Name -like 'EHM_*' -or ($Stage2Local -and ($_.Name -like 'SPRING_*' -or $_.Name -in @('JAVA_TOOL_OPTIONS','JDK_JAVA_OPTIONS','_JAVA_OPTIONS'))) }
}
Local-EnvironmentKeys | ForEach-Object {$envBackup[$_.Name]=$_.Value;Remove-Item ('Env:'+$_.Name)}
try{
    $env:EHM_SIM_DB_PASSWORD=[IO.File]::ReadAllText($dbSecret)
    $env:EHM_SIM_BOOTSTRAP_FILE=$accountsPath
    $webPath=(Join-Path $ehmRoot 'web').Replace('\','/')+'/'
    $env:EHM_SIM_WEB_LOCATION=([Uri]$webPath).AbsoluteUri
    $arguments=@('-Xms128m','-Xmx768m','-Dfile.encoding=UTF-8','-jar',('"'+$jar+'"'),'--spring.profiles.active=server,simulation-local')
    if($Stage2Local){
        $arguments+=@("--server.port=$localPort",'--server.address=127.0.0.1',"--ehm.cors.allowed-origins=$localUrl",
            '--ehm.psms.enabled=true','--ehm.psms.project=SIM_EHM','--ehm.psms.region=UNASSIGNED','--ehm.psms.push=false',
            '--ehm.process-check.enabled=true','--ehm.case-ai.enabled=false','--ehm.case-ai.allow-real-evidence=false',
            '--ehm.simulation.enabled=false','--ehm.demo-workspace.enabled=false','--ehm.ai.enabled=false',
            '--ehm.local-equipment-catalog.enabled=true','--ehm.device-ai.enabled=true','--ehm.device-ai.allow-real-evidence=false')
    }
    if($EnableDeepSeek){
        if($selectedKeyPath){$env:EHM_AI_DEEPSEEK_API_KEY_FILE=$selectedKeyPath}
        else{
            $key=Read-Host 'Enter your private DeepSeek API key (hidden input)' -AsSecureString
            $buffer=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($key)
            try {
                $plain=[Runtime.InteropServices.Marshal]::PtrToStringBSTR($buffer)
                if($plain -notmatch '^sk-[A-Za-z0-9_-]{10,200}$'){throw 'DeepSeek key has an unexpected format.'}
                $env:EHM_AI_DEEPSEEK_API_KEY=$plain
            } finally {
                $plain=$null
                [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($buffer)
                $key.Dispose()
            }
        }
        $arguments+=@('--ehm.ai.deepseek.enabled=true','--ehm.ai.deepseek.base-url=https://api.deepseek.com',
            '--ehm.ai.deepseek.model=deepseek-v4-flash','--ehm.ai.deepseek.data-policy=anonymized',
            '--ehm.ai.deepseek.tools-enabled=false','--ehm.ai.deepseek.timeout-seconds=30')
    }
    $started=Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory $runRoot -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $runRoot 'service.log') -RedirectStandardError (Join-Path $runRoot 'service-error.log')
    [IO.File]::WriteAllText($statePath,(@{pid=$started.Id;jar=$jar;startedAt=(Get-Date).ToString('o');deepSeekOptIn=[bool]$EnableDeepSeek} | ConvertTo-Json),$utf8)
}finally{
    Local-EnvironmentKeys | ForEach-Object {Remove-Item ('Env:'+$_.Name)}
    foreach($entry in $envBackup.GetEnumerator()){[Environment]::SetEnvironmentVariable($entry.Key,$entry.Value,'Process')}
}
$ready=$false
for($i=0;$i -lt 45;$i++){
    Start-Sleep -Seconds 1
    if($started.HasExited){throw "Service exited. Inspect service.log and service-error.log in $runRoot."}
    try{$response=Invoke-WebRequest "$localUrl/api/ehm/v1/auth/me" -UseBasicParsing -TimeoutSec 1;if($response.StatusCode -eq 200){$ready=$true;break}}
    catch{if($_.Exception.Response.StatusCode.value__ -eq 401){$ready=$true;break}}
}
if(!$ready){throw 'Startup timeout. Process retained for diagnosis; inspect local logs.'}
Write-Host "Ready: $localUrl/?page=$localPage"
Write-Host ('Private local accounts: '+$accountsPath)
if($EnableDeepSeek){
    Write-Host 'DeepSeek enabled for explicit analysis of approved anonymized input. No automatic model request at startup.'
}else{Write-Host 'Offline preview: external AI requests disabled.'}
Write-Host 'No server deployment, public audit delivery or blockchain writes.'
