@echo off
setlocal
set "log=%~dp0install-result.log"
echo VW SW 2995 - enable Comfort on the next cold boot
echo Checking the head unit and installing. Please wait...
if not exist "%~dp0out\install.sh" (
    echo Missing out\install.sh. Keep the installer folder intact.
    pause
    exit /b 1
)
"%SystemRoot%\System32\OpenSSH\ssh.exe" -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=5 -o ServerAliveInterval=5 -o ServerAliveCountMax=2 -i "%USERPROFILE%\.ssh\id_ed25519" root@10.173.189.1 "/bin/sh -s" <"%~dp0out\install.sh" >"%log%" 2>&1
if errorlevel 1 goto failed
findstr.exe /b /l /c:"autostart=enabled" "%log%" >nul
if errorlevel 1 goto failed
type "%log%"
echo.
echo SUCCESS - autostart verified. No driving mode change requested now.
pause
exit /b 0
:failed
type "%log%"
echo.
echo Installation was not confirmed. See install-result.log.
pause
exit /b 1
