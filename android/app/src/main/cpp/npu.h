// The network that makes photos better, on Qualcomm's NPU instead of the GPU: see npu.cpp.
#pragma once

#include <cstdint>
#include <string>

namespace npu {

constexpr int kIn = 128, kTimes = 4, kOut = kIn * kTimes;       // the network only takes this one size

/**
 * Gets it ready, from the files in [dir]. The first time ever, Qualcomm's compiler makes a program for this NPU out of the network:
 * that takes a while, and stays in [dir]. False: it does not work here; from then on it is not tried again until the app starts anew.
 */
bool ready(const std::string &dir);

/** [in]: kIn x kIn pixels of three bytes, [out]: kOut x kOut. Only after ready(). */
bool tile(const uint8_t *in, uint8_t *out);

/** Gives the memory back. */
void rest();

}  // namespace npu
