#!/usr/bin/env bash
# Sign the three Gradle release outputs locally. Never put the key in the worktree.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk="${ANDROID_HOME:?}/build-tools/35.0.1"
key="${AIR_BOOSTY_KEY_DIR:?Set AIR_BOOSTY_KEY_DIR to a private directory outside the repository}"
src=app/build/outputs/apk/release
dest=app/build/signed
mkdir -p "$dest"
for abi in armeabi-v7a arm64-v8a x86_64; do
    apk="$dest/air-boosty-$abi.apk"
    input="$src/app-$abi-release-unsigned.apk"
    pkg=$("$sdk/aapt" dump badging "$input" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
    [[ $pkg == io.github.mkukuruza.airboosty ]] || { echo 'Unexpected app ID' >&2; exit 1; }
    "$sdk/apksigner" sign --ks "$key/release.p12" --ks-key-alias release \
        --ks-pass "file:$key/password" --v4-signing-enabled false --out "$apk" "$input"
    "$sdk/apksigner" verify --verbose --print-certs "$apk"
    "$sdk/zipalign" -c -P 16 4 "$apk"
done
cd "$dest"
sha256sum air-boosty-{arm64-v8a,armeabi-v7a,x86_64}.apk > SHA256SUMS
