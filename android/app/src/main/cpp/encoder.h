// The device's video encoder for the Ubuntu that runs natively in the app (no VM). See encoder.cpp.
#pragma once

namespace encoder {

bool start(const char *root);       // root: the Ubuntu directory
void stop();

}  // namespace encoder
