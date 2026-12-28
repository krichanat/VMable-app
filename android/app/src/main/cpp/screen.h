// Screen and input for the Ubuntu that runs natively in the app (no VM). See screen.cpp.
#pragma once
#include <cstdint>

struct ANativeWindow;
struct AHardwareBuffer;

namespace screen {

struct Mode { uint32_t width, height, refreshMhz, widthMm, heightMm; };

bool start(const char *root, const Mode &mode);  // root: the Ubuntu directory
void stop();
bool running();
void setWindow(ANativeWindow *window);           // null: nothing to draw on; returns once in effect
void turn(const Mode &mode);                     // the window has another shape now, or is on another screen
void second(const Mode &mode, const char *name); // another screen is plugged in; width 0: pulled out
void setSecondWindow(ANativeWindow *window);     // where it is drawn, like setWindow()
void input(int type, int a, int b, int c, int d);  // VMABLE_IN_* messages, but not the touches
enum class FingerEvent { Down, Move, Up, Cancel };  // as NativeBridge.TOUCH_*
void finger(int slot, FingerEvent what, float x, float y, int64_t at);  // 0..VK_ABS_MAX; CLOCK_MONOTONIC ns
struct PenReading { int state; float x, y, pressure, tiltX, tiltY; };   // PEN_* of NativeBridge; 0..VK_ABS_MAX; 0..1; degrees
void pen(const PenReading &r, int64_t at);
void touchpad(const int *ids, const float *xy, int n, bool click, int64_t at, bool now = false);  // all its fingers; xy: 0..1 of its size
int calmEvent();                                 // a descriptor, readable when isCalm() may have changed
bool isCalm();                                   // nothing moves, 60 Hz are enough
void maxRate(float hz);                          // of the panel, for the power mode
void tabletMode(bool on);                        // GNOME then offers its own keyboard for fingers
void contentRect(int out[6]);                    // x, y, w, h in the window; picture w, h
void stats(int out[6]);
void deviceEvent(const char *message, int length);  // a kernel uevent for udev clients in Ubuntu
int dmabuf(AHardwareBuffer *buffer);             // the memory behind it, to be closed; or -1
int openDevice(const char *path);                // what open() of a device node gives in Ubuntu

}  // namespace screen
