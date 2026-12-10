# Windows PowerShell: installs vpn-forwarder.apk (next to this script) over USB.
# Run:  powershell -ExecutionPolicy Bypass -File .\install.ps1
$apk = Join-Path $PSScriptRoot "vpn-forwarder.apk"
if (-not (Test-Path $apk)) { Write-Host "vpn-forwarder.apk not found next to this script"; exit 1 }
$adb = $null
foreach ($c in @("$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe", "$env:ANDROID_HOME\platform-tools\adb.exe", "$env:ANDROID_SDK_ROOT\platform-tools\adb.exe")) {
    if ($c -and (Test-Path $c)) { $adb = $c; break }
}
if (-not $adb) { $g = Get-Command adb -ErrorAction SilentlyContinue; if ($g) { $adb = $g.Source } }
if (-not $adb) { Write-Host "adb not found. Copy the APK to your phone and tap it instead."; exit 1 }
& $adb install -r $apk
