#!/usr/bin/env bash
# Publish a new Cloudy Photos version so the frames can self-update.
#
#   1. Bump versionName/versionCode in app/build.gradle.kts and commit.
#   2. Run this script. It builds a (debug- or release-key-signed) APK and publishes a GitHub
#      Release tagged "v<versionName>" with the APK attached — which is exactly what UpdateChecker
#      polls for. Frames pick it up on their next check / overnight window.
#
# Signing: if keystore/release.jks exists the APK uses it; otherwise it falls back to the debug key
# (the key the frames currently run), so in-place `pm install -r` works with no reinstall.
set -euo pipefail
cd "$(dirname "$0")/.."

VER=$(grep -oE 'versionName = "[^"]+"' app/build.gradle.kts | grep -oE '[0-9][0-9.]*')
[ -n "$VER" ] || { echo "Could not read versionName from app/build.gradle.kts"; exit 1; }
echo "Building release APK for v$VER ..."
./gradlew :app:assembleRelease -q

APK=app/build/outputs/apk/release/app-release.apk
[ -f "$APK" ] || { echo "APK not found at $APK"; exit 1; }

echo "Publishing GitHub Release v$VER to Spartan0285/cloudy-photos ..."
PREV=$(gh auth status 2>/dev/null | grep -oE 'account [A-Za-z0-9_-]+' | head -1 | awk '{print $2}' || true)
gh auth switch -u Spartan0285 >/dev/null 2>&1 || true
gh release create "v$VER" "$APK#CloudyPhotos-$VER.apk" \
  --repo Spartan0285/cloudy-photos \
  --title "Cloudy Photos v$VER" \
  --notes "Automatic in-place update for the frames."
[ -n "${PREV:-}" ] && gh auth switch -u "$PREV" >/dev/null 2>&1 || true

echo "Done. The frames will install v$VER on their next overnight window (or a manual check in Settings)."
