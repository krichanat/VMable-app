/*
 * What vmable-sound (in Ubuntu, a PipeWire client) and the app (cpp/sound.cpp, Android's AAudio) say
 * to each other over /run/vmable/sound, a SOCK_SEQPACKET socket. The speaker and the microphone have
 * a connection each. Samples are 32 bit floats at 48 kHz.
 */
#ifndef VMABLE_SOUND_H
#define VMABLE_SOUND_H

#include <stdint.h>

#define VS_RATE 48000
#define VS_SPEAKER_CHANNELS 2
#define VS_MIC_CHANNELS 1
#define VS_MAX_FRAMES 8192

enum vs_type {
	VS_SPEAKER = 1,         /* the first message: whose connection this is */
	VS_MIC,
	VS_START,               /* Ubuntu -> app: somebody is listening/recording from now on */
	VS_STOP,
	VS_NEED,                /* app -> Ubuntu: the speaker is running low, one more round please */
	VS_SAMPLES,             /* value: number of frames; the samples follow */
	VS_VOLUME,              /* speaker, both ways; value: how far the slider is, 0..65536 */
	VS_CALL,                /* microphone, Ubuntu -> app; value: 1 for a call (Android takes the echo out), 0 for a recording */
};

struct vs_head {
	uint32_t type;
	uint32_t value;
};

#endif
