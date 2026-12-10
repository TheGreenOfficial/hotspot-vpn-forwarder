@echo off
cd /d "%~dp0"
set "ADB=adb"
where adb >nul 2>&1
if errorlevel 1 set "ADB=platform-tools\adb.exe"
echo Phone plugged in by USB? Press Check in Shizzi first, then press a key here.
pause
"%ADB%" logcat -d -s ShizukuServiceStarter:* Shizuku:* ShizukuServer:* > shizuku-log.txt
type shizuku-log.txt
echo.
echo Saved to shizuku-log.txt - send me what is shown above.
pause
