cmake_minimum_required(VERSION 3.22)
project(vmable C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O2 -Wall -fvisibility=hidden")

add_library(vmable SHARED vmable_native.cpp screen.cpp sound.cpp camera.cpp enhance.cpp npu.cpp encoder.cpp decoder.cpp gpucopy.cpp usage.cpp netlink.cpp usbdisk.cpp usbdisk_jni.cpp)
target_include_directories(vmable PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../qemu/include/ui
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/kms
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/sound
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/camera
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/encoder
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/decoder)
# Runs the camera's network on the GPU. Made by scripts/build-ncnn.sh.
set(ncnn_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../vm/native/ncnn-inst/lib/cmake/ncnn)
find_package(ncnn CONFIG REQUIRED NO_CMAKE_FIND_ROOT_PATH)
# And on the NPU of Qualcomm's chips. Only a header, got by scripts/fetch-npu.sh; the libraries are looked up while it runs.
target_include_directories(vmable PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/litert ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../vm/native/npu-dl/x/del/headers)
set_source_files_properties(enhance.cpp camera.cpp PROPERTIES COMPILE_OPTIONS "-O3;-ffp-contract=fast")

target_link_libraries(vmable ncnn jnigraphics android log EGL GLESv3 nativewindow nativehelper aaudio camera2ndk mediandk)
target_link_options(vmable PRIVATE "-Wl,-z,max-page-size=16384")
