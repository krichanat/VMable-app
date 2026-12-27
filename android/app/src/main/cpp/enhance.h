// Photos that were taken zoomed in, made better: see enhance.cpp.
#pragma once

#include <string>

#include "burst.h"

namespace enhance {

struct Face { int left, top, right, bottom; };
enum Result { FAILED = -1, STRANGE = 0, MERGED = 1, MADE = 2, LARGE = 3 };     // STRANGE: the photo is none of these pictures

/**
 * [rgba]: the upright photo, w x h; it gets the better one in its place. [recent]: what the camera has seen lately.
 * [large]: room for one of twice the width and height, or null. If the network makes that much, the better one goes there: LARGE.
 * [model]: Real-ESRGAN's files without .param and .bin; empty: only lay the pictures on top of each other. [npu]: where the files
 * are to have it on the NPU; empty: on the GPU, never on the CPU.
 */
Result photo(uint8_t *rgba, int w, int h, int stride, uint8_t *large, int largeStride, const std::vector<std::shared_ptr<const burst::Picture>> &recent, const std::vector<Face> &faces, const std::string &model, const std::string &npu);

/** Gets the NPU ready, which takes a while the first time. False: it does not work here. */
bool prepare(const std::string &npu);

/** Loads the network onto the GPU, so that the first photo does not have to wait for it. */
void warm(const std::string &model);

/** Gives the graphics memory back. It takes a second or two to have it again. */
void rest();

}  // namespace enhance
