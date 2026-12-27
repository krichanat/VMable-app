#!/bin/sh
# Runs enhance.cpp on the device with a picture from the PC: enhance-test.sh PICTURE.jpg REAL OUT.png. REAL: how many pixels the
# sensor has across what is seen (420: ten times on the Pad 3 Pro). OUT.png: the photo, the better one, the truth.
# NOISE=10: that much of 255 on each of the sensor's pixels.
# BLUR=1.5: how much the lens blurs, in those pixels.
# WIDE=1: the camera is not zoomed in.
# KEEP=1: leaves the files on the device for the next time.
# NPU=1: on the NPU, for which the network is compiled first: one to three minutes. Then OUT-large.png is the one of twice the size.
set -e
cd "$(dirname "$0")/../.."
adb=${ADB:-$(scripts/sdk platform-tools/adb)}
ndk=$(ls -d "$(scripts/sdk)"/ndk/* | sort -V | tail -1)/toolchains/llvm/prebuilt/linux-x86_64/bin
at=/data/local/tmp/vmable-enhance
out=$(mktemp -d)
trap 'rm -rf "$out"; [ -n "$KEEP" ] || $adb shell rm -rf $at </dev/null' EXIT
n=vm/native/ncnn-inst
"$ndk/aarch64-linux-android33-clang++" -std=c++20 -O3 -ffp-contract=fast -static-libstdc++ -I android/app/src/main/cpp -I $n/include/ncnn -isystem vm/native/ncnn-src/src \
    -o "$out/test" scripts/dev/enhance-test.cpp android/app/src/main/cpp/enhance.cpp android/app/src/main/cpp/npu.cpp -I android/app/src/main/cpp/litert -I vm/native/npu-dl/x/del/headers $n/lib/libncnn.a $(ls $n/lib/lib*.a | grep -v libncnn) -llog -landroid -ljnigraphics
$adb shell mkdir -p $at </dev/null
$adb push "$out/test" vm/native/realesrgan-dl/x4plus.param vm/native/realesrgan-dl/x4plus.bin "$1" $at/ >/dev/null 2>&1
if [ -n "$NPU" ] && ! $adb shell ls $at/npu/libLiteRt.so </dev/null >/dev/null 2>&1; then
    x=vm/native/npu-dl/x
    $adb shell mkdir -p $at/npu </dev/null
    $adb push $x/lite/jni/arm64-v8a/libLiteRt.so $x/del/jni/arm64-v8a/libQnnTFLiteDelegate.so $x/rt/jni/arm64-v8a/*.so $x/model/*/real_esrgan_x4plus.tflite $at/npu/ >/dev/null 2>&1
fi
$adb shell "cd $at && chmod 755 test && ${NOISE:+NOISE=$NOISE} ${BLUR:+BLUR=$BLUR} ${WIDE:+WIDE=1} LD_LIBRARY_PATH=${NPU:+$at/npu:/system/lib64:/vendor/lib64} ./test x4plus '$(basename "$1")' $2 out.png ${NPU:+$at/npu large.png}" 2>/dev/null </dev/null
$adb pull $at/out.png "$3" >/dev/null
[ -z "$NPU" ] || $adb pull $at/large.png "${3%.png}-large.png" >/dev/null
$adb logcat -d -t 3000 </dev/null | grep -E "VMableCamera: (a photo|the photo|the net|the NPU)" | tail -4 | cut -d: -f5-
