#Requires -Version 7
$secretPath=Join-Path $PSScriptRoot '../../.run/mqtt-device.xml'
if (!(Test-Path $secretPath)) {throw '请先启动本机 Coreflux'}
$env:WMS_MQTT_ENABLED='true'
$env:WMS_MQTT_CLIENT_ID='wms-local-panel'
$env:WMS_MQTT_TOPIC='wms/lab/device/committed/v1'
$env:WMS_MQTT_URI='tcp://127.0.0.1:1883'
$env:WMS_MQTT_USERNAME='wms-device'
$env:WMS_MQTT_PASSWORD=[Net.NetworkCredential]::new('',(Import-Clixml $secretPath)).Password
