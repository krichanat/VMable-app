// The device's cameras for the Ubuntu that runs natively in the app (no VM). See camera.cpp.
#pragma once

#include <memory>
#include <vector>

#include "burst.h"

namespace camera {

enum Event { OVER = -1, WANTED = -2, CHANGED = -3 };

bool start(const char *root);       // root: the Ubuntu directory
void stop();
int nextEvent();                    // waits. WANTED: a program looks for the first time, and the user has not allowed it yet. CHANGED: see lens()
void turned(int degrees);           // the display's rotation: 0, 90, 180 or 270


struct Lens {
    float least, most, now;         // how far Android zooms it; 1 is the lens as it is, less than 1 a wider one beside it
    unsigned shapes;                // the bits of the enum vc_shape (vmable-camera.h) it can have
    float tele;                     // how much longer the telephoto lens beside it is, as Android says; 0: there is none
    bool far;                       // that lens is on
    bool points;                    // it can be told where to focus and measure the light
    int darkest, brightest;         // for expose()
    float light;                    // f-stops for each of these
    bool back;                      // it is at the back
};
Lens lens();                        // of the camera that is on, the last one if there are more. All 0: none is
void zoom(float ratio, float aim);  // for that camera, until it is off; aim: where this is on its way to. Beyond [most] the middle of the picture is made larger
void smooth(bool on);               // it glides to where it was told to zoom, and does not jump
uint64_t last();                    // the last picture that a program got: turn << 32 | width << 16 | height. turn: quarter turns clockwise that make it upright
void remember(bool on);             // keeps the last pictures while it is zoomed in, for recent()
std::vector<std::shared_ptr<const burst::Picture>> recent();       // the oldest first

// Lenses that are built in slightly askew: align.h.
bool several();                     // a camera at the back changes between lenses by itself while it zooms
/** Zooms through all lenses and compares them. The device must stand still. Takes half a minute; gives what align() wants, or "!" and why not. */
std::string calibrate();
float calibrated();                 // how much of it is done, 0 to 1
std::pair<float, float> telephoto();    // what it has found as well: Lens::tele, and the zoom from which on Android takes that lens, or 0
void stopCalibrating();
void align(const std::string &lenses);      // empty: leave them as they are built in
enum Focusing { NOWHERE, LOOKS, SHARP, BLURRED };
struct Focus { Focusing state; bool tells, moved, steady; };    // tells: this camera says when something else is there; moved: that is so now; steady: the light is as it should be
void focus(float u, float v);       // focus and light for this part of the upright picture, 0 to 1. Less than 0: as the camera likes, as before
void expose(int steps);             // brighter or darker than the camera finds right; focus() ends it
/** Leaves the light as it is, until focus(). */
void lock(bool on);
Focus focused();
void reshape(int shape);            // enum vc_shape, for all cameras. The one that is on goes off for a moment

}  // namespace camera
