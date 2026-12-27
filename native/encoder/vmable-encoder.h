/*
 * What the plug-ins for OBS and GStreamer (vmable-encoder.c, vmable-gst.c, in Ubuntu) and the app (cpp/encoder.cpp, Android's MediaCodec) say to each other
 * over /run/vmable/encoder, a SOCK_STREAM socket: the device's chip makes the video, the processor stays free. One
 * connection is one video. The pictures lie in memory that the plug-in makes: VE_SLOTS of them, NV12 without gaps.
 */
#ifndef VMABLE_ENCODER_H
#define VMABLE_ENCODER_H

#include <stdint.h>

#define VE_SLOTS 4

enum ve_type {
	VE_OPEN = 1,            /* the first message; struct ve_open follows, and the memory comes along */
	VE_READY,               /* app -> Ubuntu: go ahead. If the chip cannot do it, the app hangs up instead */
	VE_FRAME,               /* value: the slot it is in; its time follows (int64_t, see ve_open.clock) */
	VE_FREE,                /* app -> Ubuntu; value: a slot whose picture has been taken */
	VE_HEADER,              /* app -> Ubuntu; value: bytes that follow (SPS, PPS) */
	VE_PACKET,              /* app -> Ubuntu; value: bytes that follow struct ve_packet */
	VE_BITRATE,             /* value: bits a second from now on */
	VE_END,                 /* that was the last picture; comes back when the last packet is out */
};

struct ve_head {
	uint32_t type;
	uint32_t value;
};

struct ve_open {
	uint32_t width, height;
	uint32_t rate, scale;           /* rate / scale frames a second */
	uint32_t bitrate;               /* bits a second */
	uint32_t constant;              /* 1: always that many, for streaming */
	uint32_t keyframe;              /* seconds from one complete picture to the next */
	uint32_t hevc;                  /* 1: H.265, 0: H.264 */
	uint32_t clock;                 /* what a second is in the times of VE_FRAME; 0: they count frames */
	uint32_t bt601, full;           /* the colours: 0, 0 is what television uses, BT.709 from 16 to 235 */
};

struct ve_packet {
	int64_t time;                   /* that of its VE_FRAME */
	uint32_t key, unused;
};

static inline uint32_t ve_bytes(uint32_t width, uint32_t height) { return width * height * 3 / 2; }

#endif
