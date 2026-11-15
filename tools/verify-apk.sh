#!/usr/bin/env bash
# Usage: verify-apk.sh app-release.apk <expected-cert-sha256> <previous-versionCode>
# Fails (exit 1) unless the APK is com.echo.app, signed by the expected production certificate, and has versionCode > previous.
set -e
APK="$1"; WANT="$(echo "$2" | tr -d ':' | tr 'A-F' 'a-f')"; PREV="$3"
[ -f "$APK" ] && [ -n "$WANT" ] && [ -n "$PREV" ] || { echo "usage: $0 apk expected-sha256 previous-versionCode"; exit 1; }
BT="$(ls -d "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"/build-tools/* 2>/dev/null | sort -V | tail -1)"
AAPT="${BT:+$BT/}aapt"; APKSIGNER="${BT:+$BT/}apksigner"
BADGE="$("$AAPT" dump badging "$APK" | head -1)"
PKG="$(echo "$BADGE" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
VC="$(echo "$BADGE" | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p")"
VN="$(echo "$BADGE" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
OUT="$("$APKSIGNER" verify --print-certs "$APK")"
GOT="$(echo "$OUT" | sed -n 's/.*certificate SHA-256 digest: *//p' | head -1 | tr 'A-F' 'a-f')"
echo "package=$PKG versionCode=$VC versionName=$VN signer=$GOT"
[ "$PKG" = "com.echo.app" ] || { echo "FAIL: wrong package"; exit 1; }
[ "$GOT" = "$WANT" ] || { echo "FAIL: signed with a different certificate"; exit 1; }
[ "$VC" -gt "$PREV" ] || { echo "FAIL: versionCode must be greater than $PREV"; exit 1; }
echo "OK: safe to publish as an update"
