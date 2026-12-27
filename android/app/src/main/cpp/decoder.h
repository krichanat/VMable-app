// The device's video decoder for the Ubuntu that runs natively in the app (no VM). See decoder.cpp.
#pragma once

namespace decoder {

bool start(const char *root);       // root: the Ubuntu directory
void stop();

}  // namespace decoder
