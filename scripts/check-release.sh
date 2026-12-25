#!/bin/bash
# Inspect the resolved runtime graph and the APK that ships to devices.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -f "$tmp/deps" "$tmp/entries"; rmdir "$tmp"' EXIT
./gradlew :app:assembleRelease
./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath > "$tmp/deps"
if grep -E '(com\.google\.(android\.gms|mlkit|firebase):| FAILED$)' "$tmp/deps"; then
    echo 'Unexpected Google service or unresolved runtime dependency' >&2
    exit 1
fi
grep -F 'org.automerge:androidnative:0.0.9' "$tmp/deps"
unzip -Z1 app/build/outputs/apk/release/app-release-unsigned.apk > "$tmp/entries"
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    grep -E "^lib/$abi/libautomerge_jni[^/]*\.so$" "$tmp/entries"
done
if grep -E '(^native/|\.(dll|dylib)$|^lib/[^/]+/.*\.jnilib$)' "$tmp/entries"; then
    echo 'Desktop native library packaged in Android release' >&2
    exit 1
fi
