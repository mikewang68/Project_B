@echo off
setlocal
set "localjdk=%~dp0..\..\tools\jdk17-audit\microsoft\jdk-17.0.20.1+1"
if not exist "%localjdk%\bin\java.exe" set "localjdk=%JAVA_HOME%"
echo Opening the local EHMS preview. Allow up to 45 seconds...
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\start-simulation-local.ps1" -Stage2Local -SkipBuild -JavaHome "%localjdk%"
if errorlevel 1 goto failed
powershell.exe -NoProfile -Command "try { if ((Invoke-RestMethod -Uri 'http://127.0.0.1:18295/actuator/health' -MaximumRedirection 0 -TimeoutSec 6).status -ne 'UP') { exit 1 } } catch { exit 1 }"
if errorlevel 1 goto failed
if /i "%~1"=="--check" exit /b 0
start "" "http://127.0.0.1:18295/?page=fleet"
exit /b 0
:failed
echo EHMS is not ready. Check .local\stage2\service.log or use EHMS-local.cmd to restart.
pause
exit /b 1
