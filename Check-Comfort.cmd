@echo off
setlocal
set "log=%~dp0boot-result.log"
echo Reading Comfort status from the head unit...
"%SystemRoot%\System32\OpenSSH\ssh.exe" -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=5 -i "%USERPROFILE%\.ssh\id_ed25519" root@10.173.189.1 "set -e; cd /lge/app_rw/vw-comfort-boot; sha256sum -c package.sha256; /bin/sh boot.sh status; cat /proc/uptime" >"%log%" 2>&1
if errorlevel 1 goto failed
type "%log%"
echo.
echo Read-only check finished. Results saved in boot-result.log.
pause
exit /b 0
:failed
type "%log%"
echo.
echo Unable to confirm status. See boot-result.log.
pause
exit /b 1
