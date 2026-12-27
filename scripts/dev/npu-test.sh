#!/bin/sh
# Runs Real-ESRGAN on the device's NPU: npu-test.sh [app]. Needs vm/native/npu-dl/x: scripts/fetch-npu.sh.
# app: inside the debug app, which must be in front, or Android stops it halfway.
set -e
cd "$(dirname "$0")/../.."
adb=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)} x=vm/native/npu-dl/x name=npu$$.so
ndk=$(ls -d "$("$(dirname "$(readlink -f "$0")")/../sdk")"/ndk/* | sort -V | tail -1)/toolchains/llvm/prebuilt/linux-x86_64/bin
out=$(mktemp -d)
app() { $adb shell run-as com.vmable.dev "$@" </dev/null; }
trap 'rm -rf "$out"; $adb shell rm -rf /data/local/tmp/vmable-npu </dev/null; [ "$1" != app ] || app rm -rf files/zoom-test' EXIT
mkdir -p "$out/put"
"$ndk/aarch64-linux-android33-clang++" -std=c++20 -O2 -static-libstdc++ -fPIC -shared -Wl,-z,max-page-size=16384 -I android/app/src/main/cpp/litert -I $x/del/headers -o "$out/put/$name" scripts/dev/npu-test.cpp -llog
cp $x/lite/jni/arm64-v8a/libLiteRt.so $x/del/jni/arm64-v8a/libQnnTFLiteDelegate.so $x/rt/jni/arm64-v8a/*.so "$out/put/"
cp $x/model/*/real_esrgan_x4plus.tflite "$out/put/model.tflite"
$adb shell mkdir -p /data/local/tmp/vmable-npu </dev/null
$adb push "$out/put/." /data/local/tmp/vmable-npu/ >/dev/null 2>&1
if [ "$1" != app ]; then
    "$ndk/aarch64-linux-android33-clang++" -std=c++20 -O2 -static-libstdc++ -I android/app/src/main/cpp/litert -I $x/del/headers -o "$out/npu" scripts/dev/npu-test.cpp -llog
    $adb push "$out/npu" /data/local/tmp/vmable-npu/ >/dev/null 2>&1
    $adb shell 'cd /data/local/tmp/vmable-npu && chmod 755 npu && LD_LIBRARY_PATH=$PWD:/system/lib64:/vendor/lib64 ./npu $PWD' </dev/null
    exit
fi
app rm -rf files/zoom-test
app cp -r /data/local/tmp/vmable-npu files/zoom-test
app sh -c '"chmod 500 files/zoom-test/*.so"'
$adb shell am broadcast -n com.vmable.dev/.debug.DevZoomReceiver --es lib $name --es ways 0 </dev/null >/dev/null
for i in $(seq 70); do
    sleep 1
    app cat files/zoom-test/out 2>/dev/null | grep -q '^done' && break
done
app cat files/zoom-test/out
app ls -l files/zoom-test | awk '{print $5, $NF}' | grep -vE 'so$|out$|^ *$'
