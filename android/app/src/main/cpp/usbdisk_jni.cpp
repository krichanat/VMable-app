// JNI for com.vmable.dev.usb.UsbDiskNative (fast USB disk, see usbdisk.cpp).
#include <jni.h>

#include <string>

#include "usbdisk.h"

using vmable::UsbDisk;

namespace {
UsbDisk *handle(jlong h) { return reinterpret_cast<UsbDisk *>(h); }
}

extern "C" {

/** Blocking (spins the drive up, reads its capacity). Throws IOException on failure. */
JNIEXPORT jlong JNICALL
Java_com_vmable_dev_usb_UsbDiskNative_nStart(JNIEnv *env, jobject, jint fd, jint ifNum, jint epIn, jint epOut, jstring jsock) {
    const char *s = env->GetStringUTFChars(jsock, nullptr);
    std::string sock(s);
    env->ReleaseStringUTFChars(jsock, s);
    std::string err;
    UsbDisk *d = vmable::usbDiskStart(fd, ifNum, epIn, epOut, sock, err);
    if (!d) {
        env->ThrowNew(env->FindClass("java/io/IOException"), err.c_str());
        return 0;
    }
    return reinterpret_cast<jlong>(d);
}

JNIEXPORT jlong JNICALL Java_com_vmable_dev_usb_UsbDiskNative_nSize(JNIEnv *, jobject, jlong h) {
    return (jlong)vmable::usbDiskSize(handle(h));
}

JNIEXPORT jint JNICALL Java_com_vmable_dev_usb_UsbDiskNative_nBlockSize(JNIEnv *, jobject, jlong h) {
    return (jint)vmable::usbDiskBlockSize(handle(h));
}

JNIEXPORT jboolean JNICALL Java_com_vmable_dev_usb_UsbDiskNative_nReadOnly(JNIEnv *, jobject, jlong h) {
    return vmable::usbDiskReadOnly(handle(h));
}

JNIEXPORT void JNICALL Java_com_vmable_dev_usb_UsbDiskNative_nStop(JNIEnv *, jobject, jlong h) {
    vmable::usbDiskStop(handle(h));
}

}  // extern "C"
