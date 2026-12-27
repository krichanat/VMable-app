#!/bin/sh
# How smoothly the camera at the back zooms on the device: zoom-test.sh FROM TO MS [FROM TO MS ...]. The debug app must be in front
# with no camera in use, may use the camera, and the device stands still in front of something with details.
# SOURCE=file: another camera.cpp than the present one.
set -e
cd "$(dirname "$0")/../.."
adb=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
ndk=$(ls -d "$("$(dirname "$(readlink -f "$0")")/../sdk")"/ndk/* | sort -V | tail -1)/toolchains/llvm/prebuilt/linux-x86_64/bin
name=zoom$$.so
out=$(mktemp -d)
app() { $adb shell run-as com.vmable.dev "$@" </dev/null; }
trap 'rm -rf "$out"; $adb shell rm -f /data/local/tmp/$name </dev/null; app rm -rf files/zoom-test' EXIT
cp "${SOURCE:-android/app/src/main/cpp/camera.cpp}" "$out/camera.cpp"
cp scripts/dev/zoom-test.cpp "$out/"
"$ndk/aarch64-linux-android33-clang++" -std=c++20 -O3 -ffp-contract=fast -static-libstdc++ ${SOURCE:+-DOLD} -fPIC -shared -Wl,-z,max-page-size=16384 -I "$out" -I android/app/src/main/cpp -I native/camera \
    -o "$out/$name" "$out/zoom-test.cpp" -llog -landroid -lcamera2ndk -lmediandk
$adb push "$out/$name" /data/local/tmp/ >/dev/null 2>&1
app mkdir -p files/zoom-test
app cp /data/local/tmp/$name files/zoom-test/
app chmod 500 files/zoom-test/$name
$adb shell am broadcast -n com.vmable.dev/.debug.DevZoomReceiver --es lib $name --es ways "$(echo "$*" | tr -s ' ' ,)" </dev/null >/dev/null
for i in $(seq 90); do
    sleep 1
    app cat files/zoom-test/out 2>/dev/null | grep -q '^done' && break
done
app cat files/zoom-test/out
