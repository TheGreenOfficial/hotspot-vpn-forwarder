@echo off
setlocal
cd /d "%~dp0"
title Start Shizuku over USB
echo.
echo  Before you press a key:
echo   1. Plug the phone into this PC with a USB cable
echo   2. Phone: Settings ^> Developer options ^> USB debugging = ON
echo   3. Phone: open the Shizuku app once (so it prepares its start file)
echo.
pause

set "ADB=adb"
where adb >nul 2>&1
if errorlevel 1 (
  if not exist "platform-tools\adb.exe" (
    echo Downloading Google's adb tools ^(one time, about 7 MB^)...
    powershell -NoProfile -Command "[Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12; Invoke-WebRequest https://dl.google.com/android/repository/platform-tools-latest-windows.zip -OutFile pt.zip; Expand-Archive pt.zip -DestinationPath . -Force; Remove-Item pt.zip"
  )
  set "ADB=platform-tools\adb.exe"
)

"%ADB%" kill-server >nul 2>&1
"%ADB%" start-server
echo.
echo Look at the phone: if it asks "Allow USB debugging?" tick "Always allow" and press Allow.
echo.
"%ADB%" devices
echo.
set "P="
for /f "tokens=2 delims=:" %%i in ('"%ADB%" shell pm path moe.shizuku.privileged.api') do set "P=%%i"
if not defined P (
  echo Shizuku is not installed on the phone.
  goto end
)
set "P=%P:/base.apk=%"
set "P=%P: =%"
echo Starting Shizuku from: %P%/lib/arm64/libshizuku.so
echo.
"%ADB%" shell "%P%/lib/arm64/libshizuku.so"
:end
echo.
echo If you see "Shizuku is running" / no red errors above, it worked. You can unplug the cable.
echo (Do this again after every phone reboot.)
pause
