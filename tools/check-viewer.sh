#!/usr/bin/env bash
# Run on a dedicated x86_64 Android emulator. No Boosty login, network media or account writes.
set -euo pipefail
cd "$(dirname "$0")/.."
serial=${1:?Usage: tools/check-viewer.sh emulator-5554}
[[ $serial =~ ^emulator-[0-9]+$ ]] || { echo 'Выберите эмулятор Android.' >&2; exit 2; }
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(device shell getprop ro.product.cpu.abi | tr -d '\r') == x86_64 ]]
command -v ffmpeg >/dev/null
pkg=io.github.mkukuruza.airboosty.debug
if [[ "${2:-}" != --use-built ]]; then
    ./gradlew -Pabis=x86_64 :app:assembleDebug :app:assembleDebugAndroidTest
fi
device install -r --no-incremental app/build/outputs/apk/debug/app-x86_64-debug.apk
device install -r --no-incremental app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

umask 077
tmp=$(mktemp -d)
remote="/data/local/tmp/air-viewer-${tmp##*/}.tar"
cleanup() {
    device shell "if test -f '$remote'; then rm '$remote'; fi" >/dev/null || true
    device shell "run-as $pkg sh -c 'cd files/viewer-test && rm ./640x360-*.ts ./1280x720-*.ts 640x360.m3u8 1280x720.m3u8 master.m3u8 live.m3u8 check.mp4'" >/dev/null 2>&1 || true
    find "$tmp" -maxdepth 1 -type f -delete
    rmdir "$tmp"
}
trap cleanup EXIT
cd "$tmp"
for size in 640x360 1280x720; do
    ffmpeg -v error -nostdin -f lavfi -i "testsrc2=size=$size:rate=24" \
        -f lavfi -i anullsrc=r=48000:cl=stereo -t 32 -c:a aac -b:a 64k \
        -c:v libx264 -pix_fmt yuv420p -g 48 -keyint_min 48 -sc_threshold 0 -threads 2 \
        -preset veryfast -crf 28 -f hls -hls_time 2 -hls_playlist_type vod \
        -hls_segment_filename "$size-%d.ts" "$size.m3u8"
done
ffmpeg -v error -nostdin -i 640x360.m3u8 -c copy -movflags +faststart check.mp4
cat > master.m3u8 <<'PLAYLIST'
#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360
640x360.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2100000,RESOLUTION=1280x720
1280x720.m3u8
PLAYLIST
owner=$(device shell run-as "$pkg" id -u | tr -d '\r')
[[ $owner =~ ^[0-9]+$ ]]
tar --numeric-owner --owner="$owner" --group="$owner" -cf media.tar ./*.ts ./*.m3u8 check.mp4
device push media.tar "$remote"
device shell run-as "$pkg" mkdir -p files/viewer-test
device shell "cat '$remote' | run-as $pkg tar -xf - -C files/viewer-test"
for mode in protocol quality live choices editor recording lifecycle feed stress; do
    echo "Проверка $mode"
    device shell am instrument -w -r -e mode "$mode" "$pkg.test/local.tv.client.ViewerChecks" | tee result
    grep -q "result=PASS $mode" result
done
