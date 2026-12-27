/*
 * What vmable-camera (in Ubuntu, a PipeWire client) and the app (cpp/camera.cpp, Android's cameras) say to each other over
 * /run/vmable/camera, a SOCK_SEQPACKET socket. Each camera has a connection of its own. The pictures are in PipeWire's
 * buffers, memory that Ubuntu makes and the app writes into: NV12, without gaps between the lines, in the range of television
 * (16..235), which is what programs take it for when they do not ask.
 */
#ifndef VMABLE_CAMERA_H
#define VMABLE_CAMERA_H

#include <stdint.h>

#define VC_SIZES 8
#define VC_BUFFERS 8
#define VC_CAMERAS 8

enum vc_type {
	VC_CAMERA = 1,          /* the first message; value: which camera, 0... The app answers, or hangs up if there is none */
	VC_ABOUT,               /* app -> Ubuntu; value: number of sizes; struct vc_about follows */
	VC_START,               /* Ubuntu -> app: somebody is looking from now on; value: width << 16 | height */
	VC_STOP,
	VC_BUFFER,              /* Ubuntu -> app; value: number of the buffer; its memory comes along */
	VC_GONE,                /* value: number of a buffer that is no more */
	VC_FREE,                /* value: number of the buffer that the next picture may go into */
	VC_PICTURE,             /* app -> Ubuntu; value: number of the buffer it is in; struct vc_picture follows */
	VC_MISSED,              /* app -> Ubuntu: there was a picture, but no buffer for it */
	VC_RESHAPE,             /* app -> Ubuntu; value: enum vc_shape that all cameras have from now on. This one is in use */
};

/* The sides of a picture. VC_16_9 is how cameras are: 4:3 is there as well, for programs that ask. The others stand alone. */
enum vc_shape { VC_16_9, VC_4_3, VC_21_9, VC_1_1, VC_SHAPES };

enum vc_lens { VC_MAIN, VC_WIDE, VC_TELE };

struct vc_head {
	uint32_t type;
	uint32_t value;
};

struct vc_about {
	uint32_t front;         /* 1: it looks at the user */
	uint32_t lens;          /* enum vc_lens, next to the main one on the same side */
	uint32_t mm;            /* its focal length as on 35 mm film, 0 if not known */
	struct { uint32_t width, height, shape; } size[VC_SIZES];       /* the best first */
};

struct vc_picture {
	uint32_t turn;          /* quarter turns clockwise that make it upright */
	uint32_t unused;
	uint64_t time;          /* CLOCK_MONOTONIC, ns */
};

static inline uint32_t vc_bytes(uint32_t width, uint32_t height) { return width * height * 3 / 2; }

#endif
