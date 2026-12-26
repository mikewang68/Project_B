# PowerShell 7. Mutations are restricted to the dedicated loopback test database.
$ErrorActionPreference='Stop'
$repo=Split-Path -Parent $PSScriptRoot
$isolated=Join-Path $repo '.local/psms-contract'
$state=Get-Content -LiteralPath (Join-Path $isolated 'process.json') -Raw | ConvertFrom-Json
$listener=Get-NetTCPConnection -State Listen -LocalPort 18295
$java=Get-CimInstance Win32_Process -Filter ('ProcessId = '+[int]$state.pid)
if($listener.Count -ne 1 -or $listener.LocalAddress -ne '127.0.0.1' -or $listener.OwningProcess -ne $state.pid -or
   $state.deepSeekOptIn -or $state.jar -ne (Join-Path $isolated 'ehm-simulation.jar') -or
   $java.Name -ne 'java.exe' -or !$java.CommandLine.Contains(('-jar "'+$state.jar+'"'))){throw 'Expected isolated offline EHMS instance only'}
$base='http://127.0.0.1:18295/api/ehm/v1'
$path='/psms/availability?areaCode=UNASSIGNED&assetCode=CAT-S14-02'
$anonymous=Invoke-WebRequest -Uri ($base+$path) -SkipHttpErrorCheck -NoProxy -MaximumRedirection 0
if($anonymous.StatusCode -ne 401){throw 'Anonymous access was not rejected'}
$account=Get-Content -LiteralPath (Join-Path $isolated 'accounts.private.json') -Raw | ConvertFrom-Json | Where-Object role -eq 'SUPER_ADMIN'
$login=Invoke-RestMethod -Uri "$base/auth/login" -Method Post -Body ($account | Select-Object username,password | ConvertTo-Json) -ContentType application/json -SessionVariable session -NoProxy -MaximumRedirection 0
function Call-Eh([string]$Route,[int]$Expected=200,$Body=$null){
    $opts=@{Uri=$base+$Route;WebSession=$session;NoProxy=$true;SkipHttpErrorCheck=$true;MaximumRedirection=0;TimeoutSec=10}
    if($null -ne $Body){
        $opts.Method='POST'
        $opts.Headers=@{'X-EHM-CSRF'=$login.csrfToken}
        $opts.ContentType='application/json'
        $opts.Body=($Body | ConvertTo-Json -Compress)
    }
    $resp=Invoke-WebRequest @opts
    if($resp.StatusCode -ne $Expected){throw "Expected $Expected, got $($resp.StatusCode) on $Route"}
    return ($resp.Content | ConvertFrom-Json)
}
$av=Call-Eh $path
foreach($key in 'online','fault','occupied','maintenance','collectedAt','validUntil','evidenceRef'){
    if($av.PSObject.Properties.Name -notcontains $key -or $null -ne $av.$key){throw "Expected explicit null: $key"}
}
if($av.quality -ne 'UNKNOWN' -or $null -ne $av.online -or $null -ne $av.occupied -or !$av.advisoryOnly){throw 'Unsafe state'}
$null=Call-Eh ($path.Replace('UNASSIGNED','OTHER')) 403
$null=Call-Eh ($path.Replace('CAT-S14-02','MISSING')) 404
$part=Call-Eh ($path+'&componentCode=CAT-S14-02-HOIST-MTR')
$now=[datetimeoffset]::UtcNow
$id=$now.ToString('yyyyMMddHHmmssfff')
$payload=@{areaCode='UNASSIGNED';eventId="P-$id";taskId="T-$id";node='EQUIPMENT_STATE_RECORD';assetCode=$av.assetCode;
    startedAt=$now.AddMinutes(-5).ToString('o');endedAt=$now.AddSeconds(-1).ToString('o');quantity=12.5;unit='t';evidenceRef="E-$id"}
$receipt=Call-Eh '/psms/performance' 200 $payload
$again=Call-Eh '/psms/performance' 200 $payload
if(!$receipt.receiptId -or $receipt.receiptId -ne $again.receiptId){throw 'Replay mismatch'}
$payload.quantity=13
$null=Call-Eh '/psms/performance' 409 $payload
$check=Call-Eh '/process-checks' 200 @{requestId="CHECK-$id";line='STEEL';node=$payload.node;taskRef=$payload.taskId;assetCode=$av.assetCode}
$msg=Call-Eh '/psms/reviews' 200 @{areaCode=$payload.areaCode;eventId="REV-$id";performanceEventId=$payload.eventId;checkId=$check.id}
if($msg.receiptId -ne $receipt.receiptId -or $msg.conclusion -ne 'PENDING_REVIEW'){throw 'Review mismatch'}
$delivery=Call-Eh '/psms/deliver' 200 @{areaCode=$payload.areaCode;eventId=$msg.eventId}
if($delivery.result -ne 'DISABLED' -or $delivery.attempts -ne 0){throw 'Delivery must be disabled'}
$null=Call-Eh "/psms/recheck?areaCode=UNASSIGNED&taskId=$($payload.taskId)" 404
[pscustomobject]@{asset=$av.assetCode;component=$part.componentCode;quality=$av.quality;taskId=$payload.taskId;eventId=$payload.eventId;
    startedAt=$payload.startedAt;endedAt=$payload.endedAt;receiptId=$receipt.receiptId;receivedAt=$receipt.receivedAt;
    review=$msg.eventId;check=$check.id;conclusion=$msg.conclusion;push=$delivery.result;replay='SAME_RECEIPT';conflict=409;anonymous=401;outside=403;absent=404} | ConvertTo-Json
