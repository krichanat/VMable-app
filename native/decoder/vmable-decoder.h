/*
 * What programs in Ubuntu (VLC's plug-in, the VA-API driver) and the app (cpp/decoder.cpp, Android's MediaCodec) say to each
 * other over /run/vmable/decoder, a SOCK_STREAM socket: the device's chip plays the video. One connection is one video.
 * The app writes the pictures into memory that the program made: NV12, or P010 when the video has 10 bits.
 */
#ifndef VMABLE_DECODER_H
#define VMABLE_DECODER_H

#include <stdint.h>

#define VD_BUFFERS 64
#define VD_AHEAD 8

enum vd_codec { VD_H264, VD_HEVC, VD_VP9, VD_AV1, VD_VP8, VD_CODECS };

enum vd_type {
	VD_OPEN = 1,            /* the first message; value: bytes of the codec's header, which follow struct vd_open */
	VD_READY,               /* app -> Ubuntu: go ahead. If the chip cannot do it, the app hangs up instead */
	VD_BUFFER,              /* value: a number below VD_BUFFERS; struct vd_buffer follows, and the memory comes along */
	VD_GONE,                /* value: the number of a buffer that is no more */
	VD_FREE,                /* value: the number of a buffer that any picture may go into */
	VD_DATA,                /* value: bytes; they follow struct vd_data */
	VD_FLUSH,               /* forget everything that was sent: the user jumps to another place */
	VD_DRAIN,               /* that was the end: give the rest */
	VD_FORMAT,              /* app -> Ubuntu; struct vd_format follows. Before the first picture and whenever it changes */
	VD_PICTURE,             /* app -> Ubuntu; value: the buffer it is in; struct vd_picture follows */
	VD_DRAINED,             /* app -> Ubuntu */
	VD_FLUSHED,             /* app -> Ubuntu: what comes now was sent after VD_FLUSH */
	VD_TAKEN,               /* app -> Ubuntu: the decoder has one more VD_DATA. The app reads on whatever happens (else a VD_FREE that
	                           the decoder waits for would be stuck behind the data), so do not send more than VD_AHEAD before it */
	VD_ANOTHER,             /* instead of VD_OPEN; answered with the same and a new connection. For programs that lock themselves in
	                           (Chrome's GPU process) and cannot connect later. As often as one likes */
	VD_MEMORY,              /* before VD_OPEN; value: bytes. Answered with the same and a dma-buf that the device's GPU can write
	                           into as well; value: its number, or 0 if there is none */
	VD_FORGET,              /* before VD_OPEN; value: the number of a memory from there that is no more */
};

struct vd_head {
	uint32_t type;
	uint32_t value;
};

struct vd_open {
	uint32_t codec;
	uint32_t width, height;
	uint32_t ten;           /* 1: the video has 10 bits, as far as the program knows */
	uint32_t at_once;       /* 1: give each picture as soon as it is made, not when it is its turn */
	uint32_t gpu;           /* 1: all the buffers come from VD_MEMORY, so the GPU may copy the pictures */
};

struct vd_buffer {
	uint32_t size, pitch;   /* bytes, bytes a line */
	uint32_t lines;         /* of the first plane; the second starts there */
	uint32_t dma;           /* 1: a dma-buf, which wants to know when the processor writes */
	uint32_t memory;        /* the number that VD_MEMORY gave, or 0 */
};

struct vd_data {
	int64_t time;           /* comes back with the picture; no two may be the same. Microseconds */
	int32_t into;           /* the buffer for its picture, or -1: any that is free */
	uint32_t unused;
};

struct vd_format {
	uint32_t width, height; /* of what is to be seen */
	uint32_t ten;           /* 1: 10 bits, P010 */
	uint32_t bt601, full;
};

struct vd_picture {
	int64_t time;
};

#endif
