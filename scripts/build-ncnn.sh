#!/bin/sh
# Builds ncnn (github.com/Tencent/ncnn, BSD-3-Clause) for the app: the camera's photos go through its Vulkan side, see
# android/app/src/main/cpp/enhance.cpp. Only the layers that Real-ESRGAN x4plus has, and those ncnn puts in between by itself.
# Result: vm/native/ncnn-inst. Needs the NDK that the app is built with.
set -e
cd "$(dirname "$0")/.."
version=20261020
sum=699d9acc67489eee0993a551ca1ebc247bbf0f4e33babe1dec810e6a9a52b988
dl=vm/native/ncnn-dl/ncnn-$version-full-source.zip
src=vm/native/ncnn-src
ndk=${ANDROID_NDK:-$(ls -d "$(scripts/sdk)"/ndk/* | sort -V | tail -1)}
cmake=$(ls -d "$(scripts/sdk)"/cmake/*/bin | sort -V | tail -1)

[ -f $dl ] || { mkdir -p "$(dirname $dl)"; curl -fL -o $dl.part https://github.com/Tencent/ncnn/releases/download/$version/ncnn-$version-full-source.zip; mv $dl.part $dl; }
echo "$sum  $dl" | sha256sum -c -
[ -d $src ] || unzip -q $dl -d $src

keep=" input convolution split relu concat binaryop eltwise interp crop flatten packing cast padding noop quantize dequantize requantize "
layers=
for l in $(sed -n 's/^ncnn_add_layer(\([A-Za-z0-9_]*\).*/\1/p' $src/src/CMakeLists.txt | tr A-Z a-z); do
    case $keep in *" $l "*) layers="$layers -DWITH_LAYER_$l=ON" ;; *) layers="$layers -DWITH_LAYER_$l=OFF" ;; esac
done
export PATH="$cmake:$PATH"
# shellcheck disable=SC2086
"$cmake/cmake" -S $src -B vm/native/ncnn-build -G Ninja -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-33 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="$PWD/vm/native/ncnn-inst" -DNCNN_VULKAN=ON -DNCNN_OPENMP=OFF -DNCNN_THREADS=ON \
    -DNCNN_BUILD_TOOLS=OFF -DNCNN_BUILD_EXAMPLES=OFF -DNCNN_BUILD_BENCHMARK=OFF -DNCNN_BUILD_TESTS=OFF \
    -DNCNN_INT8=OFF -DNCNN_BF16=OFF -DNCNN_DISABLE_RTTI=OFF -DNCNN_DISABLE_EXCEPTION=OFF $layers >/dev/null
nice -n 19 "$cmake/ninja" -C vm/native/ncnn-build -j3 install | tail -3
ls -la vm/native/ncnn-inst/lib
