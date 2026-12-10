# VPN Forwarder

Make everything connected to your **phone's hotspot** use your **phone's VPN** - laptop, TV, other phones - without
setting a proxy on them, and without being locked to one VPN app. Works with any VPN app on the phone.

Android normally sends hotspot traffic around the VPN. This project fixes that two ways:

| Mode | Needs | PC setup | Status |
|---|---|---|---|
| **Shizuku mode** (main) | Shizuku (started once per reboot) + Shizzi | none | uses the open-source [Shizzi](https://github.com/carlelieser/shizzi) datapath, driven by our one-button app |
| **Proxy mode** (fallback) | nothing | one-button Windows app (`VPN-Forwarder-PC.exe`) | own HTTP/HTTPS/SOCKS4/5(+UDP) proxy bound to the VPN |

> **Honest status:** developed without access to a phone in the build sandbox. The proxy engine passed a desktop test
> suite (HTTP, HTTPS CONNECT, SOCKS5 TCP/UDP, kill switch, VPN-swap grace). Shizuku mode was tested end-to-end by the
> author on a Xiaomi phone - Start/Stop and VPN-drop auto-restart work. Root mode and the
> device-bound listener are **untested**. Use at your own risk.

## Download
Grab everything from [`releases/`](releases/):
`vpn-forwarder.apk` (phone), `VPN-Forwarder-PC.exe` (Windows, proxy mode), `start-shizuku.bat`, `get-log.bat`.
Verify with `releases/SHA256SUMS.txt`.

## Quick start (Shizuku mode)
1. Install `vpn-forwarder.apk`. Open it and follow the 3 steps; it **bundles and installs** the fixed Shizuku and Shizzi for you (allow "Install unknown apps" once).
2. **Start Shizuku** (needed once after every phone reboot):
   * Wi-Fi available: Shizuku app -> *Start via Wireless debugging*.
   * **No Wi-Fi** (hotspot phone on mobile data): plug the phone into a Windows PC via USB, enable *USB debugging*, run `tools/start-shizuku.bat`. It finds Shizuku and starts it. (Xiaomi: also enable *USB debugging (Security settings)*.)
3. In **Shizzi**: Settings -> Advanced -> **Automation ON**, Permissions -> **Background activity**; tap the token card (copies). In our app press **PASTE SHIZZI TOKEN**.
4. Press **START SHARING**. Connect devices to your hotspot, turn on any VPN. Done.

What the app does after that:
* Opening the app starts sharing if it's off.
* Shizzi stops its session when the VPN drops (a leak-protection feature of Shizzi). A small foreground service notices and presses START again within ~1 s (Shizzi's own startup still takes a few seconds).
* **Kill app** closes only VPN Forwarder; Shizzi/Shizuku keep running.
* For restarts while the app isn't open, give **Shizzi** *Background activity* and set Shizzi + this app to *No restrictions* in battery settings (Xiaomi: Autostart too). The app warns while this is missing.

## Proxy mode
"Use proxy mode instead" in the app starts the built-in proxy. On the PC run `VPN-Forwarder-PC.exe` -> **TURN ON** (it finds the phone as the default gateway, sets the Windows proxy, shows the exit IP; minimize -> tray; X exits and turns the proxy off). Note: many VPN apps swallow the phone's replies to hotspot clients; enable "Allow LAN / bypass LAN" in the VPN app, or use Shizuku mode.

## How the proxy works
* One port (8282) sniffs HTTP / CONNECT / SOCKS4 / SOCKS5(TCP+UDP ASSOCIATE).
* Every outbound socket **and DNS lookup** is bound to the current VPN `Network` per connection; falls back to default routing if Android refuses the bind but the default network is the VPN.
* Kill switch / auto / direct policy, VPN-swap grace window, closes connections riding a dead VPN, LAN-only client filter.
* Optional root mode (`RootRouter`): policy routing + NAT + DNS redirect from the hotspot interface into the VPN tun (approach from Mygod's VPNHotspot).
* Tiny arm64 JNI helper (`app/cpp/native.c`, raw syscalls, no libc) for `SO_BINDTODEVICE`.

## Build
```bash
./make              # -> ./vpn-forwarder.apk   (finds/downloads SDK+NDK, stable key in ./keystore)
./make install      # + adb install
./make --no-ndk     # skip NDK (native lib is optional)
pc/build.sh         # Windows exe via mingw-w64 (apt install gcc-mingw-w64-x86-64)
```
Needs JDK + `zip`. No Gradle. `make` works from any folder, auto-detects the SDK (`ANDROID_SDK_ROOT`, `./sdk`, `~/Android/Sdk`, ...)
and falls back to zig or skips native. The debug **signing key is not in this repo** (`keystore/` is git-ignored); the first build
creates one, so an APK you build yourself can't update over the prebuilt one (uninstall first).

## Layout
```
app/java/...      Android app (Java, programmatic UI, no XML layouts)
app/cpp/native.c  JNI helper
app/assets/       bundled Shizuku fork + Shizzi APKs (see THIRD_PARTY_NOTICES.md)
pc/               Windows companion (C, Win32) + icon generator
tools/            start-shizuku.bat, get-log.bat
releases/         prebuilt binaries + checksums
make, install     build / install scripts
```

## Tested Devices:
Infinix GT 30 Pro

## Known limits
* Shizuku must be restarted after each reboot (Android requirement).
* Shizzi needs Android 11+, arm64. Devices with per-app/split-tunnel VPN settings may not be detected by Shizzi - turn those off in the VPN app.
* Official Shizuku 13.6.0 breaks on Xiaomi/MediaTek; the bundled fork fixes it (the app offers to replace the official one).
* Not affiliated with Shizuku, Shizzi, or any VPN vendor.

## License
MIT for this project's code (see `LICENSE`). Bundled third-party apps keep their own licenses (`THIRD_PARTY_NOTICES.md`).
