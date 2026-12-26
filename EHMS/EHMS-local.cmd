@echo off
setlocal
set "launcher=%~dp0scripts\start-simulation-local.ps1"
set "localjdk=%~dp0..\..\tools\jdk17-audit\microsoft\jdk-17.0.20.1+1"
if not exist "%localjdk%\bin\java.exe" set "localjdk=%JAVA_HOME%"
if not exist "%localjdk%\bin\java.exe" goto missing
if not exist "%~dp0source\backend\target\ehm-demo-0.1.0.jar" goto missing
echo EHMS - local H2 only - http://127.0.0.1:18295
echo 1. Restart offline
echo 2. Restart with DeepSeek - enter a NEW key at the hidden prompt
echo 3. Stop this preview
echo 4. Exit without changes
choice /C 1234 /N /M "Save pending edits first. Choose 1, 2, 3 or 4: "
set "mode=%errorlevel%"
if not "%mode%"=="1" if not "%mode%"=="2" if not "%mode%"=="3" exit /b 0
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%launcher%" -Stage2Local -Stop
if errorlevel 1 goto failed
if "%mode%"=="3" exit /b 0
set "modeloption="
if "%mode%"=="2" set "modeloption=-EnableDeepSeek"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%launcher%" -Stage2Local -SkipBuild -JavaHome "%localjdk%" %modeloption%
if errorlevel 1 goto failed
echo Refresh the browser and sign in again.
pause
exit /b 0
:missing
echo A JDK 17 and a built local preview are required. See README-stage2-local.md.
:failed
echo Preview could not start. Choose 1 to retry offline.
pause
exit /b 1
