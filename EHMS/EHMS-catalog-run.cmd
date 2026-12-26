@echo off
setlocal
echo EHMS - local synthetic readings only
echo 1. Start or resume catalog simulation
echo 2. Disable simulation and retain history
echo 3. Check switch
echo 4. Exit
choice /c 1234 /n /m "Choose: "
if errorlevel 4 exit /b 0
if errorlevel 3 goto status
if errorlevel 2 goto disable
call "%~dp0open-ehms.cmd" --check
if errorlevel 1 exit /b 1
set "mode=Enable"
goto apply
:disable
set "mode=Disable"
goto apply
:status
set "mode=Status"
:apply
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\catalog-run.ps1" -Mode %mode%
if errorlevel 1 goto failed
pause
exit /b 0
:failed
pause
exit /b 1
