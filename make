#!/usr/bin/env bash
# ============================================================================
#  VPN Forwarder - build an APK with plain command-line tools.
#  No Gradle, no Android Studio.
#
#  Put this folder ANYWHERE and run ./make  (it finds itself, nothing is
#  hard-coded to ~/pro any more).
#
#    ./make              build  ->  ./vpn-forwarder.apk
#    ./make install      build, then install to a USB-connected phone (adb)
#    ./make --no-ndk     never download the NDK (native lib is optional)
#    ./make --clean      wipe ./build first (SDK and signing key are kept)
#
#  Toolchain discovery order (first usable wins):
#    SDK   : $ANDROID_SDK_ROOT, $ANDROID_HOME, ./sdk, ~/Android/Sdk,
#            ~/Library/Android/sdk, /usr/lib/android-sdk  -> else downloads to ./sdk
#    Java  : $JAVA_HOME, javac on PATH
#    Native: NDK clang in the SDK -> zig -> (skipped, Java fallbacks are used)
# ============================================================================
set -euo pipefail

# ---------- where am I? (follows symlinks, works from any cwd, mac-safe) ----
SELF="${BASH_SOURCE[0]}"
while [ -h "$SELF" ]; do
    D="$(cd -P "$(dirname "$SELF")" && pwd)"
    SELF="$(readlink "$SELF")"
    case "$SELF" in /*) ;; *) SELF="$D/$SELF" ;; esac
done
ROOT="$(cd -P "$(dirname "$SELF")" && pwd)"
APP="$ROOT/app"
BUILD="$ROOT/build"
KEYDIR="$ROOT/keystore"
OUT_APK="$ROOT/vpn-forwarder.apk"

# ---------- options ---------------------------------------------------------
DO_INSTALL=0; USE_NDK=1; DO_CLEAN=0
for a in "$@"; do
    case "$a" in
        install|--install) DO_INSTALL=1 ;;
        --no-ndk)          USE_NDK=0 ;;
        --clean)           DO_CLEAN=1 ;;
        -h|--help)         sed -n '2,20p' "$SELF"; exit 0 ;;
        *) echo "unknown option: $a (try --help)"; exit 1 ;;
    esac
done

# ---------- settings (override with environment variables) ------------------
PKG="$(sed -n 's/.*package="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml" | head -n1)"
PKG_PATH="${PKG//./\/}"
VERSION_NAME="${VERSION_NAME:-1.0.0}"
VERSION_CODE="${VERSION_CODE:-$(( ($(date +%s) - 1735689600) / 60 ))}"   # minutes since 2025: always increasing
MIN_SDK=26
TARGET_SDK=34
PLATFORM_VER="${PLATFORM_VER:-android-34}"
BUILD_TOOLS_VER="${BUILD_TOOLS_VER:-34.0.0}"
NDK_VER="${NDK_VER:-27.0.12077973}"

say()  { printf '\033[1;36m== %s\033[0m\n' "$*"; }
warn() { printf '\033[1;33m!! %s\033[0m\n' "$*"; }
die()  { printf '\033[1;31mxx %s\033[0m\n' "$*"; exit 1; }

[ "$DO_CLEAN" = 1 ] && { say "Cleaning $BUILD"; rm -rf "$BUILD"; }

# ---------- host detection ---------------------------------------------------
OS="$(uname -s)"; ARCH="$(uname -m)"
case "$OS" in
    Linux)  HOST_TAG=linux;  NDK_HOST=linux-x86_64 ;;
    Darwin) HOST_TAG=mac;    NDK_HOST=darwin-x86_64 ;;
    *)      die "Unsupported host '$OS'. On Windows use WSL (wsl --install) and run this inside it." ;;
esac
IS_WSL=0; grep -qi microsoft /proc/version 2>/dev/null && IS_WSL=1

# ---------- Java ---------------------------------------------------------------
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    JAVAC="$JAVA_HOME/bin/javac"
elif command -v javac >/dev/null 2>&1; then
    JAVAC="$(command -v javac)"
else
    die "No JDK found. Install one, e.g.:  sudo apt install openjdk-21-jdk   (macOS: brew install openjdk)"
fi
_real() { readlink -f "$1" 2>/dev/null || python3 -c 'import os,sys;print(os.path.realpath(sys.argv[1]))' "$1" 2>/dev/null || echo "$1"; }
JDK_HOME="$(cd "$(dirname "$(_real "$JAVAC")")/.." && pwd)"
KEYTOOL="$(dirname "$JAVAC")/keytool"; [ -x "$KEYTOOL" ] || KEYTOOL="$(command -v keytool || true)"
[ -n "$KEYTOOL" ] || die "keytool not found (comes with the JDK)"
command -v zip >/dev/null 2>&1 || die "'zip' not found.  sudo apt install zip unzip"
command -v unzip >/dev/null 2>&1 || die "'unzip' not found.  sudo apt install zip unzip"

# ---------- find a usable Android SDK -------------------------------------------
sdk_ok() {  # $1 = sdk root. needs a platform jar and build-tools with zipalign+apksigner
    [ -d "$1" ] || return 1
    ls "$1"/platforms/android-*/android.jar >/dev/null 2>&1 || return 1
    local bt; for bt in "$1"/build-tools/*; do
        [ -x "$bt/zipalign" ] && [ -x "$bt/apksigner" ] && return 0
    done
    return 1
}

SDK=""
for c in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" "$ROOT/sdk" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" /usr/lib/android-sdk; do
    [ -n "$c" ] && sdk_ok "$c" && { SDK="$c"; break; }
done

if [ -z "$SDK" ]; then
    SDK="$ROOT/sdk"
    say "No usable Android SDK found - installing a private one into $SDK"
    mkdir -p "$SDK"
    [ -d "$SDK/cmdline-tools/latest" ] || {
        # Google rotates these build numbers; try a few known ones (override: CMDLINE_TOOLS_URL=...)
        URLS="${CMDLINE_TOOLS_URL:-}"
        for n in 15859902 13114758 11076708 9477386; do
            URLS="$URLS https://dl.google.com/android/repository/commandlinetools-${HOST_TAG}-${n}_latest.zip"
        done
        got=0
        for u in $URLS; do
            say "Downloading $u"
            if { command -v wget >/dev/null 2>&1 && wget -q --show-progress "$u" -O "$SDK/cmdline-tools.zip"; } ||
               { command -v curl >/dev/null 2>&1 && curl -fL --progress-bar "$u" -o "$SDK/cmdline-tools.zip"; }; then got=1; break; fi
        done
        [ "$got" = 1 ] || die "Could not download Android command-line tools (no network, or dl.google.com blocked)."
        unzip -q "$SDK/cmdline-tools.zip" -d "$SDK/cmdline-tools-tmp"
        mkdir -p "$SDK/cmdline-tools"
        mv "$SDK/cmdline-tools-tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
        rm -rf "$SDK/cmdline-tools-tmp" "$SDK/cmdline-tools.zip"
    }
    SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
    export JAVA_HOME="${JAVA_HOME:-$JDK_HOME}"
    yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
    PKGS="platforms;$PLATFORM_VER build-tools;$BUILD_TOOLS_VER"
    "$SDKMANAGER" --sdk_root="$SDK" $PKGS
fi
say "Android SDK: $SDK"

# newest platform >= 26 (prefer the configured one) and newest build-tools
PLATFORM_JAR="$SDK/platforms/$PLATFORM_VER/android.jar"
if [ ! -f "$PLATFORM_JAR" ]; then
    PLATFORM_JAR="$(ls -1 "$SDK"/platforms/android-*/android.jar | sort -V | tail -n1)"
    warn "Platform $PLATFORM_VER missing - using $PLATFORM_JAR"
fi
BT=""
for d in $(ls -1d "$SDK"/build-tools/* | sort -V -r); do
    [ -x "$d/zipalign" ] && [ -x "$d/apksigner" ] && { BT="$d"; break; }
done
[ -n "$BT" ] || die "No build-tools with zipalign/apksigner in $SDK"
say "Build-tools: $BT"

# dex compiler: d8 (normal) or dx / dalvik-exchange (Debian/Ubuntu packages)
DEX=""
if [ -x "$BT/d8" ]; then DEX=d8
elif command -v d8 >/dev/null 2>&1; then DEX=d8sys
elif command -v dalvik-exchange >/dev/null 2>&1; then DEX=dx
elif command -v dx >/dev/null 2>&1; then DEX=dxcmd
else die "No dex compiler (d8/dx) found in build-tools."; fi

# ---------- native toolchain (optional) -------------------------------------------
NATIVE_CC=""; NATIVE_KIND=""
if [ "$ARCH" = "x86_64" ] || [ "$ARCH" = "amd64" ] || [ "$OS" = "Darwin" ]; then
    NDK_DIR="$(ls -1d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n1 || true)"
    if [ -z "$NDK_DIR" ] && [ "$USE_NDK" = 1 ] && [ -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
        say "Installing NDK $NDK_VER (use --no-ndk to skip)"
        "$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" "ndk;$NDK_VER" || warn "NDK install failed"
        NDK_DIR="$(ls -1d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n1 || true)"
    fi
    if [ -n "$NDK_DIR" ] && [ -x "$NDK_DIR/toolchains/llvm/prebuilt/$NDK_HOST/bin/aarch64-linux-android${MIN_SDK}-clang" ]; then
        NATIVE_CC="$NDK_DIR/toolchains/llvm/prebuilt/$NDK_HOST/bin/aarch64-linux-android${MIN_SDK}-clang"; NATIVE_KIND=ndk
    fi
fi
if [ -z "$NATIVE_CC" ]; then
    if command -v zig >/dev/null 2>&1; then NATIVE_CC="zig cc"; NATIVE_KIND=zig
    elif python3 -m ziglang version >/dev/null 2>&1; then NATIVE_CC="python3 -m ziglang cc"; NATIVE_KIND=zig; fi
fi

# ---------- build ----------------------------------------------------------------------
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/lib/arm64-v8a" "$KEYDIR"
rm -rf "$BUILD/classes"/* "$BUILD/dex"/* "$BUILD/base.apk" "$BUILD/unsigned.apk" "$BUILD/aligned.apk" "$BUILD/res.zip"

say "1/8 native lib (arm64)"
HAVE_NATIVE=0
if [ -n "$NATIVE_CC" ] && [ -f "$APP/cpp/native.c" ]; then
    set +e
    if [ "$NATIVE_KIND" = ndk ]; then
        $NATIVE_CC -shared -fPIC -nostdlib -O2 -Wl,-z,max-page-size=16384 -o "$BUILD/lib/arm64-v8a/libnative.so" "$APP/cpp/native.c"
    else
        INC="$JDK_HOME/include"; [ "$OS" = Darwin ] && MD="$INC/darwin" || MD="$INC/linux"
        mkdir -p "$BUILD/shim" && : > "$BUILD/shim/stdio.h"   # jni.h wants it; native.c needs no libc
        $NATIVE_CC -target aarch64-linux-musl -shared -fPIC -nostdlib -O2 -I"$BUILD/shim" -I"$INC" -I"$MD" -Wl,-z,max-page-size=16384 \
            -o "$BUILD/lib/arm64-v8a/libnative.so" "$APP/cpp/native.c"
    fi
    [ $? -eq 0 ] && [ -f "$BUILD/lib/arm64-v8a/libnative.so" ] && HAVE_NATIVE=1
    set -e
fi
if [ "$HAVE_NATIVE" = 1 ]; then echo "   built with $NATIVE_KIND"
else warn "native lib skipped (no NDK/zig). The app still works; only the optional device-bound listener needs it. Re-run without --no-ndk on linux-x86_64 to get it."; fi

say "2/8 javac"
find "$APP/java" -name '*.java' > "$BUILD/sources.txt"
"$JAVAC" -source 8 -target 8 -Xlint:-options -nowarn \
    -bootclasspath "$PLATFORM_JAR" -d "$BUILD/classes" @"$BUILD/sources.txt"

say "3/8 dex"
CLASSES="$(find "$BUILD/classes" -name '*.class')"
case "$DEX" in
    d8)    "$BT/d8" --lib "$PLATFORM_JAR" --min-api "$MIN_SDK" --output "$BUILD/dex" $CLASSES ;;
    d8sys) d8 --lib "$PLATFORM_JAR" --min-api "$MIN_SDK" --output "$BUILD/dex" $CLASSES ;;
    dx)    dalvik-exchange --dex --output="$BUILD/dex/classes.dex" "$BUILD/classes" ;;
    dxcmd) dx --dex --output="$BUILD/dex/classes.dex" "$BUILD/classes" ;;
esac
[ -f "$BUILD/dex/classes.dex" ] || die "dex step produced no classes.dex"

say "4/8 resources + manifest"
if [ -x "$BT/aapt2" ]; then
    RES_ARGS=""
    if [ -d "$APP/res" ] && [ -n "$(ls -A "$APP/res" 2>/dev/null)" ]; then
        "$BT/aapt2" compile --dir "$APP/res" -o "$BUILD/res.zip"
        RES_ARGS="-R $BUILD/res.zip"
    fi
    ASSET_ARGS=""; [ -d "$APP/assets" ] && ASSET_ARGS="-A $APP/assets"
    "$BT/aapt2" link -I "$PLATFORM_JAR" --manifest "$APP/AndroidManifest.xml" $RES_ARGS $ASSET_ARGS \
        --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
        --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" -o "$BUILD/base.apk"
else
    AAPT="$BT/aapt"; [ -x "$AAPT" ] || AAPT="$(command -v aapt || true)"
    [ -n "$AAPT" ] || die "Neither aapt2 nor aapt found"
    warn "aapt2 not found - using legacy aapt"
    ASSET_ARGS=""; [ -d "$APP/assets" ] && ASSET_ARGS="-A $APP/assets"
    "$AAPT" package -f -M "$APP/AndroidManifest.xml" -S "$APP/res" $ASSET_ARGS -I "$PLATFORM_JAR" \
        --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
        --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" -F "$BUILD/base.apk"
fi

say "5/8 assemble apk"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD/dex" && zip -q -u "$BUILD/unsigned.apk" classes.dex )
if [ "$HAVE_NATIVE" = 1 ]; then ( cd "$BUILD" && zip -q -u "$BUILD/unsigned.apk" lib/arm64-v8a/libnative.so ); fi

say "6/8 zipalign"
"$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

say "7/8 sign (stable key: $KEYDIR/debug.keystore)"
if [ ! -f "$KEYDIR/debug.keystore" ]; then
    "$KEYTOOL" -genkeypair -keystore "$KEYDIR/debug.keystore" -alias androiddebugkey \
        -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android \
        -dname "CN=VPN Forwarder,O=Debug,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYDIR/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --out "$BUILD/app-signed.apk" "$BUILD/aligned.apk"

say "8/8 verify"
"$BT/apksigner" verify "$BUILD/app-signed.apk"
cp "$BUILD/app-signed.apk" "$OUT_APK"

echo
echo "============================================================"
echo " DONE  ->  $OUT_APK"
echo " version $VERSION_NAME ($VERSION_CODE)   package $PKG"
[ "$HAVE_NATIVE" = 1 ] && echo " native lib: yes" || echo " native lib: no (optional)"
echo " Install: copy the .apk to the phone and tap it, or  ./make install"
echo "============================================================"

# ---------- optional: install over adb ---------------------------------------------------
if [ "$DO_INSTALL" = 1 ]; then exec "$ROOT/install"; fi
