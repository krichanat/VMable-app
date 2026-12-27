#!/bin/sh
# What the camera's network needs to run on Qualcomm's NPU, for building and for scripts/dev/npu-test.sh: vm/native/npu-dl.
# The delegate, the runtime and the model are Qualcomm's (Qualcomm AI Hub Model License: only as part of an application, no taking
# apart), LiteRT is Google's (Apache-2.0). None of it is in this repository or in the APK: the app only uses the delegate's header
# for building, and the device downloads the rest by itself (linux/CameraSettings.kt).
set -e
cd "$(dirname "$0")/.."
at=vm/native/npu-dl
mkdir -p $at/x/model $at/x/rt $at/x/del $at/x/lite
get() {     # NAME SHA-256 URL
    [ -f "$at/$1" ] || { curl -fL -o "$at/$1.part" "$3"; mv "$at/$1.part" "$at/$1"; }
    echo "$2  $at/$1" | sha256sum -c -
}
m=https://repo1.maven.org/maven2/com/qualcomm/qti
get model.zip 2f8a8b162996b6f82a5e6b22543aa3cc26b65bf4a8551e1480b467d851bb490a \
    https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/real_esrgan_x4plus/releases/v0.70.0/real_esrgan_x4plus-tflite-w8a8.zip
get qnn-runtime-2.53.0.aar 19145be81c2a0d9d067a8b9570dbda29686946757f482337cff25fd8126bccb7 $m/qnn-runtime/2.53.0/qnn-runtime-2.53.0.aar
get qnn-litert-delegate-2.53.0.aar 5e44894caa6d694893dc8c5019b71379dce064e7b6705a47f8d9c40ada581b85 $m/qnn-litert-delegate/2.53.0/qnn-litert-delegate-2.53.0.aar
get litert-2.5.0.aar c78466c9da615542e4cc81e785f3f89392f464bd9093e94f8e2d66f6be8a96a8 https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert/2.5.0/litert-2.5.0.aar
unzip -qo $at/model.zip -d $at/x/model
unzip -qo $at/qnn-litert-delegate-2.53.0.aar -d $at/x/del
unzip -qo $at/litert-2.5.0.aar 'jni/arm64-v8a/*' LICENSE -d $at/x/lite
unzip -qo $at/qnn-runtime-2.53.0.aar NOTICE.txt LICENSE.pdf jni/arm64-v8a/libQnnHtp.so jni/arm64-v8a/libQnnHtpPrepare.so jni/arm64-v8a/libQnnSystem.so 'jni/arm64-v8a/libQnnHtpV7[35]*' -d $at/x/rt
