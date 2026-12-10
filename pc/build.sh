#!/usr/bin/env bash
# Builds VPN-Forwarder-PC.exe on Linux/WSL: sudo apt install gcc-mingw-w64-x86-64
set -e
cd "$(dirname "$0")"
x86_64-w64-mingw32-windres app.rc -O coff -o app.res.o
x86_64-w64-mingw32-gcc -mwindows -O2 -s -Wall pcapp.c app.res.o -o VPN-Forwarder-PC.exe \
  -liphlpapi -lws2_32 -lwininet -luser32 -lgdi32 -ladvapi32 -lshell32
rm -f app.res.o
echo "built pc/VPN-Forwarder-PC.exe"
