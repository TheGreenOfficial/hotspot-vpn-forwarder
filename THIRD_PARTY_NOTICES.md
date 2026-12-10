# Third-party software bundled in `app/assets/`

These are **unmodified** official release APKs, bundled so the app can install them with one tap.
Their original signatures are intact.

| File | Project | Version | License | Source |
|---|---|---|---|---|
| `shizzi.apk` | Shizzi (package `dev.shizzi`) | v0.4.0-rc.3 | MIT | https://github.com/carlelieser/shizzi |
| `shizuku.apk` | Shizuku, thedjchi fork (package `moe.shizuku.privileged.api`) | 13.7.0-thedjchi | Apache-2.0 | https://github.com/thedjchi/Shizuku (upstream: https://github.com/RikkaApps/Shizuku) |

`shizzi.apk` sha256: `b4944f6c33e79e832b286e8cb719f535f11857b4493b9dd3cc36e90ab67569c8` (matches the project's published SHA256SUMS).

The fork is used because official Shizuku 13.6.0 crashes when starting user services on Xiaomi/HyperOS and some MediaTek
devices (`NullPointerException in LoadedApk.makeApplicationInner`).

Ideas and approaches studied while designing the proxy mode: Mygod/VPNHotspot, alihadid96/VPNHotspot, zacharee/VPNHotspot, 2dust/v2rayNG PR #5903.
