// Speaker and microphone for the Ubuntu that runs natively in the app (no VM). See sound.cpp.
#pragma once

namespace sound {

enum Event { OVER = -1, MICROPHONE_WANTED = -2 };

bool start(const char *root);       // root: the Ubuntu directory
void stop();
int nextEvent();                    // waits. 0..65536: Ubuntu's volume slider was moved there; or an Event
bool inUse();                       // Ubuntu plays or records right now
void showVolume(int value);         // Android's volume is now this, 0..65536
void allowMicrophone();             // the user said yes to Android's question

}  // namespace sound
