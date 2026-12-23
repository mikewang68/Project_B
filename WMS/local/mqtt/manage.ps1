#Requires -Version 7
param([ValidateSet('start','stop','status','copy','init')][string]$Action='start')
$ErrorActionPreference='Stop'
Set-Location (Split-Path (Split-Path $PSScriptRoot))
$compose=@('compose','-f','local/mqtt/compose.yaml')
$vol='wms-mqtt-local_project-data'
function Invoke-LocalDocker {
    & docker @args
    if ($LASTEXITCODE) {throw '本机 Docker 操作失败，检查 Docker Desktop 和容器状态'}
}
if ($Action -eq 'copy') {
    $value=Import-Clixml .run/mqtt-admin.xml
    Set-Clipboard -Value ([Net.NetworkCredential]::new('', $value).Password)
    Write-Host '本机 HUB 管理口令已复制，请在本机使用，粘贴后清空剪贴板。'
    return
}
if ($env:DOCKER_HOST -or (docker context show) -ne 'desktop-linux' -or
    (docker context inspect --format '{{.Endpoints.docker.Host}}') -notlike 'npipe:*') {throw '仅允许本机 Docker Desktop'}
if ($Action -eq 'stop') {Invoke-LocalDocker @compose stop; return}
if ($Action -eq 'status') {Invoke-LocalDocker @compose ps -a; return}
if ($Action -eq 'init') {
    if (Test-Path .run/mqtt-initialized) {throw '已完成初始化，不能覆盖原有账号'}
    if (docker ps -q --filter "volume=$vol") {throw '已有运行中的 Broker，禁止初始化'}
    New-Item -ItemType Directory -Force .run | Out-Null
    $image=(Invoke-LocalDocker @compose config --format json | ConvertFrom-Json).services.broker.image
    if (!(docker image inspect $image --format '{{.Id}}' 2>$null)) {Invoke-LocalDocker pull $image}
    Invoke-LocalDocker @compose create --pull missing broker | Out-Null
    $id=Invoke-LocalDocker create --network none -e COREFLUX_TELEMETRY=off --mount "type=volume,src=$vol,dst=/etc/project" $image --config /tmp/local-config.json --users /tmp/local-users.json
    try {
        $entries=@(docker cp "${id}:/etc/project" - | tar.exe -tf -)
        if ($LASTEXITCODE -or !$entries -or ($entries | Where-Object {$_ -ne 'project/'})) {
            throw '数据卷已有项目或无法核对，停止初始化'
        }
        $accounts=foreach ($role in 'device','admin') {
            $path=".run/mqtt-$role.xml"
            if (!(Test-Path $path)) {
                $random='Lab!8a'+[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
                ConvertTo-SecureString $random -AsPlainText -Force | Export-Clixml $path
            }
            $admin=$role -eq 'admin'
            @{UserName=($admin ? 'root' : 'wms-device')
              Password=[Net.NetworkCredential]::new('',(Import-Clixml $path)).Password
              AllowedBaseTopic=($admin ? '' : 'wms/lab/')
              AllowedSystemConfiguration=$admin
              AllowedUserManagement=$admin
              AllowedLogManagement=$admin}
        }
        $file=Join-Path (Resolve-Path .run) ("mqtt-"+[guid]::NewGuid().ToString("N")+".json")
        try {
            $accounts | ConvertTo-Json -Depth 4 | Set-Content $file -Encoding utf8NoBOM
            Invoke-LocalDocker cp $file "${id}:/tmp/local-users.json"
        } finally {if (Test-Path $file) {Remove-Item -LiteralPath $file}}
        Invoke-LocalDocker cp local/mqtt/broker.json "${id}:/tmp/local-config.json"
        Invoke-LocalDocker start $id | Out-Null
        Start-Sleep 7
        if ((docker inspect $id --format '{{.State.Running}}') -ne 'true') {
            docker logs $id 2>&1 | ForEach-Object {"$_"} | Where-Object {$_ -match '"Fatal"' -and $_ -notmatch 'Lab!|password|secret'} | Select-Object -Last 3
            throw '首次启动失败'
        }
        Invoke-LocalDocker stop -t 15 $id | Out-Null
        if (!(docker cp "${id}:/etc/project/config/instance-id" - 2>$null | Measure-Object | Where-Object Count -gt 0)) {throw '未找到 Broker 初始化记录'}
        $image | Set-Content .run/mqtt-initialized
    } finally {Invoke-LocalDocker rm -f $id | Out-Null}
}
if (!(Test-Path .run/mqtt-initialized) -or !(Test-Path .run/mqtt-device.xml) -or
    !(Test-Path .run/mqtt-admin.xml) -or !(docker volume ls --format '{{.Name}}' --filter "name=^$vol$")) {
    throw '需要恢复本机账号和数据卷，首次安装使用 init'
}
Invoke-LocalDocker @compose up -d --pull missing
Invoke-LocalDocker @compose ps
