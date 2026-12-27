/*
 * vmable_drv_video.so: a VA-API driver, the way Chrome, GStreamer and FFmpeg know to a PC's video chip. The chip here is
 * Android's, so the app runs it (cpp/decoder.cpp); messages: vmable-decoder.h.
 *
 * VA-API hands over a picture that is already taken apart (parameters, slices), and says which surface it goes into. Android's
 * MediaCodec wants the video as it was. For VP9 and AV1 programs still pass the whole of it; H.264 gets its headers written
 * anew from the parameters. H.265 cannot be put together again, so it is not offered.
 *
 * MediaCodec gives only pictures that are to be seen. One that is kept for later comes out when it is asked for ("show
 * existing frame"), and that is asked before the next picture goes in: a program would only take it from its surface.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#include <linux/dma-buf.h>
#include <linux/dma-heap.h>
#include <va/va_backend.h>
#include <va/va_backend_vpp.h>
#include <va/va_drmcommon.h>

#include "vmable-decoder.h"

#define SOCKET "/run/vmable/decoder"
#define LEN(a) (sizeof(a) / sizeof *(a))
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#define MAX(a, b) ((a) > (b) ? (a) : (b))
#define say(...) do { if (d->debug) { fprintf(stderr, "vmable-va: " __VA_ARGS__); fputc('\n', stderr); } } while (0)

enum { CONFIG = 0x01000000, CONTEXT = 0x02000000, SURFACE = 0x03000000, BUFFER = 0x04000000, IMAGE = 0x05000000, KIND = 0x7f000000 };

struct config { VAProfile profile; VAEntrypoint entry; uint32_t format; };

struct surface {
	uint32_t width, height, pitch, lines, size, ten;
	int fd;                         /* a dma-buf */
	uint32_t memory;                /* its number with the app, or 0: made here */
	uint8_t *at;
	struct context *busy;           /* its picture is still to come from there */
};

struct buffer { VABufferType type; uint32_t size, count; uint8_t *data; bool foreign; };

struct image { VAImage is; VASurfaceID surface; };

struct context {
	struct driver *d;
	struct config config;
	uint32_t width, height;
	int fd;                         /* -1: not open yet */
	pthread_t thread;
	bool dead;
	unsigned ahead;
	struct { VASurfaceID id; int64_t time; } slot[VD_BUFFERS];      /* time: of the picture that is to come into it, or 0 */
	int64_t time;
	unsigned coming;
	/* the picture that is being put together */
	VASurfaceID target;
	struct buffer *parameters, *matrix, *slices[256], *data[256];
	unsigned nslices, ndata;
	/* what is kept for later */
	VASurfaceID hidden[8];
	unsigned nhidden;
	bool last_shown;
	uint8_t *whole;                 /* AV1: programs pass the same data once for each of the frames in it */
	size_t whole_size;
	unsigned since_key;
	uint8_t header[2][512];         /* H.264: the last ones sent, SPS and PPS */
	unsigned header_size[2];
	uint8_t refs[256][2];
};

struct driver {
	pthread_mutex_t lock;
	pthread_cond_t news;
	int control, heap;
	bool debug;
	struct { void *is; uint32_t kind; } *things;
	uint32_t nthings;
};

#define D struct driver *d = va->pDriverData

/* ---------------------------------------------------------------- things with numbers */

static uint32_t keep(struct driver *d, uint32_t kind, void *is)
{
	uint32_t i;
	if (!is)
		return VA_INVALID_ID;
	pthread_mutex_lock(&d->lock);
	for (i = 1; i < d->nthings && d->things[i].is; i++)
		;
	if (i >= d->nthings) {
		uint32_t n = MAX(256u, d->nthings * 2);
		void *more = realloc(d->things, n * sizeof *d->things);
		if (!more) {
			pthread_mutex_unlock(&d->lock);
			return VA_INVALID_ID;
		}
		d->things = more;
		memset(d->things + d->nthings, 0, (n - d->nthings) * sizeof *d->things);
		i = MAX(1u, d->nthings);
		d->nthings = n;
	}
	d->things[i].is = is, d->things[i].kind = kind;
	pthread_mutex_unlock(&d->lock);
	return kind | i;
}

static void *find_locked(struct driver *d, uint32_t kind, uint32_t id)
{
	const uint32_t i = id & ~KIND;
	return (id & KIND) == kind && i < d->nthings && d->things[i].kind == kind ? d->things[i].is : NULL;
}

static void *find(struct driver *d, uint32_t kind, uint32_t id)
{
	pthread_mutex_lock(&d->lock);
	void *is = find_locked(d, kind, id);
	pthread_mutex_unlock(&d->lock);
	return is;
}

static void *drop(struct driver *d, uint32_t kind, uint32_t id)
{
	pthread_mutex_lock(&d->lock);
	void *is = find_locked(d, kind, id);
	if (is)
		d->things[id & ~KIND].is = NULL;
	pthread_mutex_unlock(&d->lock);
	return is;
}

/* ---------------------------------------------------------------- the app */

static bool put(int fd, struct iovec *v, int n, int with)
{
	union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } c = { { 0 } };
	struct msghdr m = { .msg_iov = v, .msg_iovlen = n };
	if (with >= 0) {
		m.msg_control = c.buf, m.msg_controllen = sizeof c.buf;
		*CMSG_FIRSTHDR(&m) = (struct cmsghdr){ .cmsg_level = SOL_SOCKET, .cmsg_type = SCM_RIGHTS, .cmsg_len = CMSG_LEN(sizeof with) };
		memcpy(CMSG_DATA(CMSG_FIRSTHDR(&m)), &with, sizeof with);
	}
	while (m.msg_iovlen) {
		ssize_t k = sendmsg(fd, &m, MSG_NOSIGNAL);
		if (k < 0 && errno == EINTR)
			continue;
		if (k <= 0)
			return false;
		m.msg_control = NULL, m.msg_controllen = 0;
		while (m.msg_iovlen && (size_t)k >= m.msg_iov->iov_len)
			k -= m.msg_iov->iov_len, m.msg_iov++, m.msg_iovlen--;
		if (m.msg_iovlen)
			m.msg_iov->iov_base = (char *)m.msg_iov->iov_base + k, m.msg_iov->iov_len -= k;
	}
	return true;
}

static bool tell(int fd, uint32_t type, uint32_t value, const void *more, size_t size, int with)
{
	struct vd_head h = { type, value };
	struct iovec v[] = { { &h, sizeof h }, { (void *)more, size } };
	return put(fd, v, size ? 2 : 1, with);
}

static bool get(int fd, void *to, size_t size, int *with)
{
	for (char *at = to; size;) {
		union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } c;
		struct iovec v = { at, size };
		struct msghdr m = { .msg_iov = &v, .msg_iovlen = 1 };
		if (with)
			m.msg_control = c.buf, m.msg_controllen = sizeof c.buf;
		ssize_t n = recvmsg(fd, &m, MSG_CMSG_CLOEXEC);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return false;
		if (with && CMSG_FIRSTHDR(&m))
			memcpy(with, CMSG_DATA(CMSG_FIRSTHDR(&m)), sizeof *with);
		at += n, size -= n;
	}
	return true;
}

static void *pictures(void *data)
{
	struct context *c = data;
	struct driver *d = c->d;
	for (struct vd_head h; get(c->fd, &h, sizeof h, NULL);) {
		if (h.type == VD_FORMAT) {
			struct vd_format f;
			if (!get(c->fd, &f, sizeof f, NULL))
				break;
			say("%ux%u, %u bits", f.width, f.height, f.ten ? 10 : 8);
			continue;
		}
		struct vd_picture p = { 0 };
		if (h.type == VD_PICTURE && !get(c->fd, &p, sizeof p, NULL))
			break;
		pthread_mutex_lock(&d->lock);
		if (h.type == VD_TAKEN) {
			c->ahead -= c->ahead > 0;
		} else if (h.type == VD_PICTURE && h.value < VD_BUFFERS && c->slot[h.value].time == p.time) {
			struct surface *s = find_locked(d, SURFACE, c->slot[h.value].id);
			c->slot[h.value].time = 0;
			c->coming--;
			if (s)
				s->busy = NULL;
		}
		pthread_cond_broadcast(&d->news);
		pthread_mutex_unlock(&d->lock);
	}
	pthread_mutex_lock(&d->lock);
	c->dead = true;
	for (uint32_t i = 0; i < d->nthings; i++)
		if (d->things[i].is && d->things[i].kind == SURFACE && ((struct surface *)d->things[i].is)->busy == c)
			((struct surface *)d->things[i].is)->busy = NULL;
	pthread_cond_broadcast(&d->news);
	pthread_mutex_unlock(&d->lock);
	return NULL;
}

/* With the lock held; false: too late. */
static bool wait_news(struct driver *d, int ms)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	t.tv_nsec += ms % 1000 * 1000000L;
	t.tv_sec += ms / 1000 + t.tv_nsec / 1000000000;
	t.tv_nsec %= 1000000000;
	return pthread_cond_timedwait(&d->news, &d->lock, &t) == 0;
}

static enum vd_codec codec_of(VAProfile p)
{
	switch (p) {
	case VAProfileVP9Profile0: case VAProfileVP9Profile2: return VD_VP9;
	case VAProfileAV1Profile0: return VD_AV1;
	default: return VD_H264;
	}
}

static bool ten_of(struct context *c)
{
	if (c->config.profile == VAProfileVP9Profile2)
		return true;
	return c->config.profile == VAProfileAV1Profile0 && c->parameters->size >= sizeof(VADecPictureParameterBufferAV1) &&
		((VADecPictureParameterBufferAV1 *)c->parameters->data)->bit_depth_idx == 1;
}

static bool open_codec(struct context *c)
{
	struct driver *d = c->d;
	struct vd_head h;
	int fd = -1;
	if (c->fd >= 0)
		return !c->dead;
	pthread_mutex_lock(&d->lock);
	bool good = tell(d->control, VD_ANOTHER, 0, NULL, 0, -1) && get(d->control, &h, sizeof h, &fd) && fd >= 0;
	pthread_mutex_unlock(&d->lock);
	if (!good)
		return false;
	struct vd_open o = { .codec = codec_of(c->config.profile), .width = c->width, .height = c->height, .ten = ten_of(c), .at_once = 1 };
	struct surface *s = find(d, SURFACE, c->target);
	o.gpu = s && s->memory && !o.ten;
	if (!tell(fd, VD_OPEN, 0, &o, sizeof o, -1) || !get(fd, &h, sizeof h, NULL) || h.type != VD_READY) {
		say("the app cannot decode this");
		close(fd);
		return false;
	}
	c->fd = fd;
	if (pthread_create(&c->thread, NULL, pictures, c)) {
		close(fd);
		c->fd = -1;
		return false;
	}
	return true;
}

/* The surface's number with the app, which learns of it here if need be. */
static int slot_of(struct context *c, VASurfaceID id)
{
	struct driver *d = c->d;
	struct surface *s = find(d, SURFACE, id);
	int free = -1;
	if (!s)
		return -1;
	for (int i = 0; i < VD_BUFFERS; i++) {
		if (c->slot[i].id == id)
			return i;
		if (free < 0 && !c->slot[i].id)
			free = i;
	}
	struct vd_buffer b = { .size = s->size, .pitch = s->pitch, .lines = s->lines, .dma = 1, .memory = s->memory };
	if (free < 0 || !tell(c->fd, VD_BUFFER, free, &b, sizeof b, s->fd))
		return -1;
	c->slot[free].id = id;
	return free;
}

/* A picture that will come into this surface. */
static bool send_data(struct context *c, struct iovec *parts, int n, VASurfaceID into)
{
	struct driver *d = c->d;
	const int slot = into == VA_INVALID_ID ? -1 : slot_of(c, into);
	if (into != VA_INVALID_ID && slot < 0)
		return false;
	struct vd_data m = { .time = ++c->time * 1000, .into = slot };
	struct iovec v[600];
	struct vd_head h = { VD_DATA, 0 };
	v[0] = (struct iovec){ &h, sizeof h }, v[1] = (struct iovec){ &m, sizeof m };
	for (int i = 0; i < n; i++)
		h.value += parts[i].iov_len, v[2 + i] = parts[i];
	pthread_mutex_lock(&d->lock);
	while (c->ahead >= VD_AHEAD && !c->dead && wait_news(d, 2000))
		;
	if (slot >= 0) {
		struct surface *s = find_locked(d, SURFACE, into);
		c->coming += !c->slot[slot].time;
		c->slot[slot].time = m.time;
		if (s)
			s->busy = c;
	}
	c->ahead++;
	pthread_mutex_unlock(&d->lock);
	return put(c->fd, v, 2 + n, -1);
}

/* ---------------------------------------------------------------- bits */

struct bits { uint8_t *to; unsigned at; };
static void u(struct bits *b, unsigned n, uint32_t value)
{
	while (n--) {
		if (!(b->at & 7))
			b->to[b->at >> 3] = 0;
		b->to[b->at >> 3] |= (value >> n & 1) << (7 - (b->at & 7));
		b->at++;
	}
}
static void ue(struct bits *b, uint32_t v)
{
	unsigned n = 31 - __builtin_clz(v + 1);
	u(b, n, 0);
	u(b, n + 1, v + 1);
}
static void se(struct bits *b, int v) { ue(b, v > 0 ? 2 * v - 1 : -2 * v); }

struct reader { const uint8_t *from; unsigned size, at; };
static uint32_t ru(struct reader *r, unsigned n)
{
	uint32_t v = 0;
	for (; n--; r->at++)
		v = v << 1 | (r->at >> 3 < r->size ? r->from[r->at >> 3] >> (7 - (r->at & 7)) & 1 : 0);
	return v;
}
static uint32_t rue(struct reader *r)
{
	unsigned n = 0;
	while (n < 31 && r->at < 8 * r->size && !ru(r, 1))
		n++;
	return (1u << n) - 1 + ru(r, n);
}

/* A NAL unit with a start code; no three bytes in it may look like one. */
static unsigned nal(uint8_t *to, struct bits *b)
{
	unsigned n = 4, zeros = 0;
	u(b, 1, 1);
	while (b->at & 7)
		u(b, 1, 0);
	memcpy(to, "\0\0\0\1", 4);
	for (unsigned i = 0; i < b->at / 8; i++) {
		if (zeros >= 2 && b->to[i] <= 3)
			to[n++] = 3, zeros = 0;
		zeros = b->to[i] ? 0 : zeros + 1;
		to[n++] = b->to[i];
	}
	return n;
}

/* ---------------------------------------------------------------- H.264 */

static const uint8_t zigzag4[16] = { 0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15 };
static const uint8_t zigzag8[64] = {
	0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
	35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63 };

static void scaling(struct bits *b, const uint8_t *list, const uint8_t *order, unsigned n)
{
	int last = 8;
	u(b, 1, 1);
	for (unsigned i = 0; i < n; i++) {
		int delta = list[order[i]] - last;
		se(b, delta > 127 ? delta - 256 : delta < -128 ? delta + 256 : delta);
		last = list[order[i]];
	}
}

/* The start of a slice: which PPS it means, and whether it says itself how many pictures it refers to. */
static void look(struct context *c, const VAPictureParameterBufferH264 *p, const VASliceParameterBufferH264 *s, const uint8_t *data, unsigned size, unsigned *pps)
{
	uint8_t clean[64];
	unsigned n = 0, zeros = 0;
	for (unsigned i = 1; i < size && n < sizeof clean; i++) {
		if (zeros >= 2 && data[i] == 3) {
			zeros = 0;
			continue;
		}
		zeros = data[i] ? 0 : zeros + 1;
		clean[n++] = data[i];
	}
	struct reader r = { clean, n, 0 };
	rue(&r);
	const unsigned type = rue(&r) % 5;
	*pps = rue(&r) & 255;
	ru(&r, p->seq_fields.bits.log2_max_frame_num_minus4 + 4);
	const bool field = !p->seq_fields.bits.frame_mbs_only_flag && ru(&r, 1);
	if (field)
		ru(&r, 1);
	if ((data[0] & 31) == 5)
		rue(&r);
	if (p->seq_fields.bits.pic_order_cnt_type == 0) {
		ru(&r, p->seq_fields.bits.log2_max_pic_order_cnt_lsb_minus4 + 4);
		if (p->pic_fields.bits.pic_order_present_flag && !field)
			rue(&r);
	}
	if (p->pic_fields.bits.redundant_pic_cnt_present_flag)
		rue(&r);
	if (type == 1)
		ru(&r, 1);
	if (type == 2 || type == 4 || ru(&r, 1))
		return;
	c->refs[*pps][0] = s->num_ref_idx_l0_active_minus1;
	if (type == 1)
		c->refs[*pps][1] = s->num_ref_idx_l1_active_minus1;
}

static unsigned write_sps(struct context *c, const VAPictureParameterBufferH264 *p, uint8_t *to)
{
	uint8_t raw[256];
	struct bits b = { raw, 0 };
	u(&b, 8, 0x67);
	u(&b, 8, c->config.profile == VAProfileH264ConstrainedBaseline ? 66 : c->config.profile == VAProfileH264Main ? 77 : 100);
	u(&b, 8, c->config.profile == VAProfileH264ConstrainedBaseline ? 0xc0 : 0);
	u(&b, 8, c->width * c->height > 4096 * 2304 ? 60 : 52);
	ue(&b, 0);
	if (c->config.profile == VAProfileH264High) {
		ue(&b, p->seq_fields.bits.chroma_format_idc);
		ue(&b, p->bit_depth_luma_minus8);
		ue(&b, p->bit_depth_chroma_minus8);
		u(&b, 2, 0);
	}
	ue(&b, p->seq_fields.bits.log2_max_frame_num_minus4);
	ue(&b, p->seq_fields.bits.pic_order_cnt_type);
	if (p->seq_fields.bits.pic_order_cnt_type == 0)
		ue(&b, p->seq_fields.bits.log2_max_pic_order_cnt_lsb_minus4);
	ue(&b, p->num_ref_frames);
	u(&b, 1, p->seq_fields.bits.gaps_in_frame_num_value_allowed_flag);
	ue(&b, p->picture_width_in_mbs_minus1);
	ue(&b, (p->picture_height_in_mbs_minus1 + 1) / (2 - p->seq_fields.bits.frame_mbs_only_flag) - 1);
	u(&b, 1, p->seq_fields.bits.frame_mbs_only_flag);
	if (!p->seq_fields.bits.frame_mbs_only_flag)
		u(&b, 1, p->seq_fields.bits.mb_adaptive_frame_field_flag);
	u(&b, 1, p->seq_fields.bits.direct_8x8_inference_flag);
	u(&b, 1, 0);                    /* nothing cropped: the program does that */
	u(&b, 1, 1);                    /* VUI, only to say that no picture waits for its turn */
	u(&b, 8, 0);
	u(&b, 1, 1);
	u(&b, 1, 1);
	ue(&b, 0), ue(&b, 0), ue(&b, 16), ue(&b, 16);
	ue(&b, 0);
	ue(&b, MAX(p->num_ref_frames, 1));
	return nal(to, &b);
}

static unsigned write_pps(struct context *c, const VAPictureParameterBufferH264 *p, unsigned id, uint8_t *to)
{
	uint8_t raw[400];
	struct bits b = { raw, 0 };
	const VAIQMatrixBufferH264 *m = c->matrix && c->matrix->size >= sizeof *m ? (void *)c->matrix->data : NULL;
	u(&b, 8, 0x68);
	ue(&b, id);
	ue(&b, 0);
	u(&b, 1, p->pic_fields.bits.entropy_coding_mode_flag);
	u(&b, 1, p->pic_fields.bits.pic_order_present_flag);
	ue(&b, 0);
	ue(&b, c->refs[id][0]);
	ue(&b, c->refs[id][1]);
	u(&b, 1, p->pic_fields.bits.weighted_pred_flag);
	u(&b, 2, p->pic_fields.bits.weighted_bipred_idc);
	se(&b, p->pic_init_qp_minus26);
	se(&b, p->pic_init_qs_minus26);
	se(&b, p->chroma_qp_index_offset);
	u(&b, 1, p->pic_fields.bits.deblocking_filter_control_present_flag);
	u(&b, 1, p->pic_fields.bits.constrained_intra_pred_flag);
	u(&b, 1, p->pic_fields.bits.redundant_pic_cnt_present_flag);
	if (c->config.profile == VAProfileH264High) {
		const bool large = p->pic_fields.bits.transform_8x8_mode_flag;
		u(&b, 1, large);
		u(&b, 1, m != NULL);
		for (int i = 0; m && i < 6; i++)
			scaling(&b, m->ScalingList4x4[i], zigzag4, 16);
		for (int i = 0; m && large && i < 2; i++)
			scaling(&b, m->ScalingList8x8[i], zigzag8, 64);
		se(&b, p->second_chroma_qp_index_offset);
	}
	return nal(to, &b);
}

static VAStatus h264(struct context *c)
{
	const VAPictureParameterBufferH264 *p = (void *)c->parameters->data;
	struct iovec v[590];
	uint8_t header[2][512];
	unsigned size[2], id = 0;
	int n = 2;
	if (c->parameters->size < sizeof *p || p->seq_fields.bits.pic_order_cnt_type == 1 || c->nslices != c->ndata)
		return VA_STATUS_ERROR_UNIMPLEMENTED;
	for (unsigned i = 0; i < c->nslices; i++) {
		const VASliceParameterBufferH264 *s = (void *)c->slices[i]->data;
		for (unsigned k = 0; k < c->slices[i]->count; k++, s = (void *)((char *)s + c->slices[i]->size)) {
			const uint8_t *at = c->data[i]->data + s->slice_data_offset;
			if (c->slices[i]->size < sizeof *s || (uint64_t)s->slice_data_offset + s->slice_data_size > (uint64_t)c->data[i]->size * c->data[i]->count || n + 2 > (int)LEN(v))
				return VA_STATUS_ERROR_INVALID_BUFFER;
			look(c, p, s, at, s->slice_data_size, &id);
			v[n++] = (struct iovec){ "\0\0\0\1", 4 };
			v[n++] = (struct iovec){ (void *)at, s->slice_data_size };
		}
	}
	size[0] = write_sps(c, p, header[0]);
	size[1] = write_pps(c, p, id, header[1]);
	/* Sent only when they differ, and an SPS brings its PPS along. */
	bool differs = size[0] != c->header_size[0] || memcmp(header[0], c->header[0], size[0]);
	v[0] = (struct iovec){ header[0], differs ? size[0] : 0 };
	differs |= size[1] != c->header_size[1] || memcmp(header[1], c->header[1], size[1]);
	v[1] = (struct iovec){ header[1], differs ? size[1] : 0 };
	memcpy(c->header, header, sizeof header);
	memcpy(c->header_size, size, sizeof size);
	struct iovec *first = v;
	while (!first->iov_len)
		first++;
	return send_data(c, first, n - (first - v), c->target) ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_DECODING_ERROR;
}

/* ---------------------------------------------------------------- VP9 and AV1 */

static void hide(struct context *c)
{
	if (c->nhidden == LEN(c->hidden))
		memmove(c->hidden, c->hidden + 1, sizeof c->hidden - sizeof *c->hidden), c->nhidden--;
	c->hidden[c->nhidden++] = c->target;
}

static VAStatus vp9(struct context *c)
{
	const VADecPictureParameterBufferVP9 *p = (void *)c->parameters->data;
	if (c->parameters->size < sizeof *p || c->ndata != 1)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	/* Not straight after a hidden one: the next picture depends on whether the last one was shown. */
	for (unsigned i = 0; c->last_shown && i < c->nhidden; i++)
		for (int k = 0; k < 8; k++)
			if (p->reference_frames[k] == c->hidden[i]) {
				uint8_t show = 0x88 | (p->profile & 1) << 5 | (p->profile >> 1 & 1) << 4 | k;
				if (p->profile < 3)
					send_data(c, &(struct iovec){ &show, 1 }, 1, c->hidden[i]);
				break;
			}
	if (c->last_shown)
		c->nhidden = 0;
	const bool shown = c->last_shown = p->pic_fields.bits.show_frame;
	if (!shown)
		hide(c);
	return send_data(c, &(struct iovec){ c->data[0]->data, (size_t)c->data[0]->size * c->data[0]->count }, 1, shown ? c->target : VA_INVALID_ID) ?
		VA_STATUS_SUCCESS : VA_STATUS_ERROR_DECODING_ERROR;
}

static bool leb(const uint8_t *data, size_t size, size_t *at, size_t *value)
{
	*value = 0;
	for (int i = 0; i < 8 && *at < size; i++) {
		const uint8_t b = data[(*at)++];
		*value |= (size_t)(b & 127) << 7 * i;
		if (!(b & 128))
			return true;
	}
	return false;
}

/* Is this the video as it was, unit after unit, with at least one picture in it? FFmpeg, for one, passes only the tiles. */
static bool units(const uint8_t *data, size_t size)
{
	bool picture = false;
	for (size_t at = 0, n; at < size; at += n) {
		const uint8_t h = data[at++], type = h >> 3 & 15;
		if (h & 0x81 || !(h & 2))
			return false;
		at += h >> 2 & 1;
		if (!leb(data, size, &at, &n) || n > size - at)
			return false;
		picture |= type == 3 || type == 6;
	}
	return picture;
}

static VAStatus av1(struct context *c)
{
	const VADecPictureParameterBufferAV1 *p = (void *)c->parameters->data;
	if (c->parameters->size < sizeof *p || c->ndata != 1)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	const uint8_t *data = c->data[0]->data;
	const size_t size = (size_t)c->data[0]->size * c->data[0]->count;
	const bool shown = p->pic_info_fields.bits.show_frame, again = size == c->whole_size && !memcmp(data, c->whole, size);
	if (!again) {
		if (!units(data, size))
			return VA_STATUS_ERROR_UNIMPLEMENTED;
		for (unsigned i = 0; i < c->nhidden; i++)
			for (int k = 0; k < 8; k++)
				if (p->ref_frame_map[k] == c->hidden[i]) {
					uint8_t show[] = { 0x12, 0, 0x1a, 1, 0x88 | k << 4 };   /* a new moment; the head of a frame: show that one */
					show[4] = 0x80 | k << 4 | 8;
					send_data(c, &(struct iovec){ show, sizeof show }, 1, c->hidden[i]);
					break;
				}
		c->nhidden = 0;
		free(c->whole);
		c->whole = malloc(size);
		c->whole_size = c->whole ? size : 0;
		if (c->whole)
			memcpy(c->whole, data, size);
	}
	if (!shown) {                   /* the data goes with the one that is shown */
		hide(c);
		return VA_STATUS_SUCCESS;
	}
	return send_data(c, &(struct iovec){ (void *)data, size }, 1, c->target) ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_DECODING_ERROR;
}

/* ---------------------------------------------------------------- configurations */

static const VAProfile profiles[] = {
	VAProfileH264ConstrainedBaseline, VAProfileH264Main, VAProfileH264High, VAProfileVP9Profile0, VAProfileVP9Profile2, VAProfileAV1Profile0, VAProfileNone };

static uint32_t formats(VAProfile p)
{
	switch (p) {
	case VAProfileH264ConstrainedBaseline: case VAProfileH264Main: case VAProfileH264High: case VAProfileVP9Profile0: return VA_RT_FORMAT_YUV420;
	case VAProfileVP9Profile2: return VA_RT_FORMAT_YUV420_10;
	case VAProfileAV1Profile0: case VAProfileNone: return VA_RT_FORMAT_YUV420 | VA_RT_FORMAT_YUV420_10;
	default: return 0;
	}
}
static VAEntrypoint entry_of(VAProfile p) { return p == VAProfileNone ? VAEntrypointVideoProc : VAEntrypointVLD; }

static VAStatus va_profiles(VADriverContextP va, VAProfile *list, int *n)
{
	memcpy(list, profiles, sizeof profiles);
	/* The last one is stretch(), slow and for Chrome. GStreamer would make its vapostproc of it, in place of ours (vmable-gst.c). */
	*n = LEN(profiles) - (dlsym(RTLD_DEFAULT, "gst_init") != NULL);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_entrypoints(VADriverContextP va, VAProfile p, VAEntrypoint *list, int *n)
{
	*n = 0;
	if (!formats(p))
		return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
	list[(*n)++] = entry_of(p);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_config_attributes(VADriverContextP va, VAProfile p, VAEntrypoint e, VAConfigAttrib *list, int n)
{
	if (!formats(p))
		return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
	if (e != entry_of(p))
		return VA_STATUS_ERROR_UNSUPPORTED_ENTRYPOINT;
	for (int i = 0; i < n; i++)
		switch (list[i].type) {
		case VAConfigAttribRTFormat: list[i].value = formats(p); break;
		case VAConfigAttribDecSliceMode: list[i].value = VA_DEC_SLICE_MODE_NORMAL; break;
		case VAConfigAttribMaxPictureWidth: case VAConfigAttribMaxPictureHeight: list[i].value = 8192; break;
		default: list[i].value = VA_ATTRIB_NOT_SUPPORTED;
		}
	return VA_STATUS_SUCCESS;
}

static VAStatus va_create_config(VADriverContextP va, VAProfile p, VAEntrypoint e, VAConfigAttrib *list, int n, VAConfigID *id)
{
	D;
	uint32_t format = formats(p);
	if (!format)
		return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
	if (e != entry_of(p))
		return VA_STATUS_ERROR_UNSUPPORTED_ENTRYPOINT;
	for (int i = 0; i < n; i++)
		if (list[i].type == VAConfigAttribRTFormat && !(format &= list[i].value))
			return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
	struct config *c = calloc(1, sizeof *c);
	if (c)
		*c = (struct config){ p, e, format };
	*id = keep(d, CONFIG, c);
	return *id == VA_INVALID_ID ? VA_STATUS_ERROR_ALLOCATION_FAILED : VA_STATUS_SUCCESS;
}

static VAStatus va_destroy_config(VADriverContextP va, VAConfigID id)
{
	D;
	void *c = drop(d, CONFIG, id);
	free(c);
	return c ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_CONFIG;
}

static VAStatus va_query_config(VADriverContextP va, VAConfigID id, VAProfile *p, VAEntrypoint *e, VAConfigAttrib *list, int *n)
{
	D;
	struct config *c = find(d, CONFIG, id);
	if (!c)
		return VA_STATUS_ERROR_INVALID_CONFIG;
	*p = c->profile, *e = c->entry, *n = 1;
	list[0] = (VAConfigAttrib){ VAConfigAttribRTFormat, c->format };
	return VA_STATUS_SUCCESS;
}

/* ---------------------------------------------------------------- surfaces */

static struct surface *surface_new(struct driver *d, uint32_t width, uint32_t height, bool ten)
{
	struct surface *s = calloc(1, sizeof *s);
	if (!s)
		return NULL;
	s->width = width, s->height = height, s->ten = ten;
	s->pitch = ((width << ten) + 255) & ~255u;
	s->lines = (height + 31) & ~31u;
	s->size = (s->pitch * s->lines / 2 * 3 + 4095) & ~4095u;
	/* The app's memory first: into that, the GPU can copy. */
	struct vd_head h;
	s->fd = -1;
	pthread_mutex_lock(&d->lock);
	if (!ten && !getenv("VMABLE_VA_CPU") && tell(d->control, VD_MEMORY, s->size, NULL, 0, -1) && get(d->control, &h, sizeof h, &s->fd) && s->fd >= 0)
		s->memory = h.value;
	pthread_mutex_unlock(&d->lock);
	struct dma_heap_allocation_data a = { .len = s->size, .fd_flags = O_RDWR | O_CLOEXEC };
	if (s->fd < 0) {
		if (ioctl(d->heap, DMA_HEAP_IOCTL_ALLOC, &a)) {
			free(s);
			return NULL;
		}
		s->fd = a.fd;
	}
	s->at = mmap(NULL, s->size, PROT_READ | PROT_WRITE, MAP_SHARED, s->fd, 0);
	if (s->at == MAP_FAILED) {
		if (s->memory)
			tell(d->control, VD_FORGET, s->memory, NULL, 0, -1);
		close(s->fd);
		free(s);
		return NULL;
	}
	return s;
}

static void look_at(struct surface *s, bool start, bool write)
{
	struct dma_buf_sync y = { (start ? DMA_BUF_SYNC_START : DMA_BUF_SYNC_END) | (write ? DMA_BUF_SYNC_RW : DMA_BUF_SYNC_READ) };
	ioctl(s->fd, DMA_BUF_IOCTL_SYNC, &y);
}

static VAStatus va_destroy_surfaces(VADriverContextP va, VASurfaceID *list, int n)
{
	D;
	for (int i = 0; i < n; i++) {
		struct surface *s = drop(d, SURFACE, list[i]);
		if (!s)
			continue;
		pthread_mutex_lock(&d->lock);
		for (uint32_t k = 0; k < d->nthings; k++) {
			struct context *c = d->things[k].kind == CONTEXT ? d->things[k].is : NULL;
			for (int j = 0; c && j < VD_BUFFERS; j++)
				if (c->slot[j].id == list[i]) {
					c->coming -= c->slot[j].time != 0;
					c->slot[j].id = 0, c->slot[j].time = 0;
					tell(c->fd, VD_GONE, j, NULL, 0, -1);
				}
			for (unsigned j = 0; c && j < c->nhidden; j++)
				if (c->hidden[j] == list[i])
					c->hidden[j] = VA_INVALID_ID;
		}
		if (s->memory)
			tell(d->control, VD_FORGET, s->memory, NULL, 0, -1);
		pthread_mutex_unlock(&d->lock);
		munmap(s->at, s->size);
		close(s->fd);
		free(s);
	}
	return VA_STATUS_SUCCESS;
}

static VAStatus va_create_surfaces2(VADriverContextP va, unsigned format, unsigned width, unsigned height, VASurfaceID *list, unsigned n, VASurfaceAttrib *a, unsigned na)
{
	D;
	bool ten = format == VA_RT_FORMAT_YUV420_10;
	if (format != VA_RT_FORMAT_YUV420 && !ten)
		return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
	for (unsigned i = 0; i < na; i++) {
		if (a[i].type == VASurfaceAttribPixelFormat && a[i].flags & VA_SURFACE_ATTRIB_SETTABLE) {
			if (a[i].value.value.i != VA_FOURCC_NV12 && a[i].value.value.i != VA_FOURCC_P010)
				return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
			ten = a[i].value.value.i == VA_FOURCC_P010;
		}
		if (a[i].type == VASurfaceAttribMemoryType && a[i].flags & VA_SURFACE_ATTRIB_SETTABLE && a[i].value.value.i != VA_SURFACE_ATTRIB_MEM_TYPE_VA)
			return VA_STATUS_ERROR_UNSUPPORTED_MEMORY_TYPE;
	}
	for (unsigned i = 0; i < n; i++) {
		list[i] = keep(d, SURFACE, surface_new(d, width, height, ten));
		if (list[i] == VA_INVALID_ID) {
			va_destroy_surfaces(va, list, i);
			return VA_STATUS_ERROR_ALLOCATION_FAILED;
		}
	}
	return VA_STATUS_SUCCESS;
}

static VAStatus va_create_surfaces(VADriverContextP va, int width, int height, int format, int n, VASurfaceID *list)
{
	return va_create_surfaces2(va, format, width, height, list, n, NULL, 0);
}

static VAStatus va_surface_attributes(VADriverContextP va, VAConfigID id, VASurfaceAttrib *list, unsigned *n)
{
	D;
	struct config *c = find(d, CONFIG, id);
	if (!c)
		return VA_STATUS_ERROR_INVALID_CONFIG;
	const struct { VASurfaceAttribType type; int value; uint32_t flags; } all[] = {
		{ VASurfaceAttribMinWidth, 16, VA_SURFACE_ATTRIB_GETTABLE }, { VASurfaceAttribMinHeight, 16, VA_SURFACE_ATTRIB_GETTABLE },
		{ VASurfaceAttribMaxWidth, 8192, VA_SURFACE_ATTRIB_GETTABLE }, { VASurfaceAttribMaxHeight, 8192, VA_SURFACE_ATTRIB_GETTABLE },
		{ VASurfaceAttribMemoryType, VA_SURFACE_ATTRIB_MEM_TYPE_VA | VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE },
		{ VASurfaceAttribPixelFormat, c->format & VA_RT_FORMAT_YUV420 ? VA_FOURCC_NV12 : VA_FOURCC_P010, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE },
		{ VASurfaceAttribPixelFormat, VA_FOURCC_P010, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE },
	};
	const unsigned count = LEN(all) - (c->format != (VA_RT_FORMAT_YUV420 | VA_RT_FORMAT_YUV420_10));
	const unsigned room = *n;
	*n = count;
	if (!list)
		return VA_STATUS_SUCCESS;
	if (room < count)
		return VA_STATUS_ERROR_MAX_NUM_EXCEEDED;
	for (unsigned i = 0; i < count; i++)
		list[i] = (VASurfaceAttrib){ .type = all[i].type, .flags = all[i].flags, .value = { .type = VAGenericValueTypeInteger, .value.i = all[i].value } };
	return VA_STATUS_SUCCESS;
}

static VAStatus wait_for(struct driver *d, VASurfaceID id, int ms)
{
	pthread_mutex_lock(&d->lock);
	struct surface *s;
	VAStatus r = VA_STATUS_SUCCESS;
	while ((s = find_locked(d, SURFACE, id)) && s->busy)
		if (!wait_news(d, ms)) {
			say("surface %x: its picture does not come", id);
			s->busy = NULL;
			r = VA_STATUS_ERROR_TIMEDOUT;
		}
	pthread_mutex_unlock(&d->lock);
	return s ? r : VA_STATUS_ERROR_INVALID_SURFACE;
}
static VAStatus va_sync(VADriverContextP va, VASurfaceID id) { D; VAStatus r = wait_for(d, id, 500); return r == VA_STATUS_ERROR_TIMEDOUT ? VA_STATUS_SUCCESS : r; }
static VAStatus va_sync2(VADriverContextP va, VASurfaceID id, uint64_t ns) { D; return wait_for(d, id, MIN(ns / 1000000, 500)); }

static VAStatus va_status(VADriverContextP va, VASurfaceID id, VASurfaceStatus *status)
{
	D;
	struct surface *s = find(d, SURFACE, id);
	if (!s)
		return VA_STATUS_ERROR_INVALID_SURFACE;
	*status = s->busy ? VASurfaceRendering : VASurfaceReady;
	return VA_STATUS_SUCCESS;
}

static VAStatus va_export(VADriverContextP va, VASurfaceID id, uint32_t type, uint32_t flags, void *descriptor)
{
	D;
	struct surface *s = find(d, SURFACE, id);
	VADRMPRIMESurfaceDescriptor *to = descriptor;
	if (!s)
		return VA_STATUS_ERROR_INVALID_SURFACE;
	if (type != VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2)
		return VA_STATUS_ERROR_UNSUPPORTED_MEMORY_TYPE;
	memset(to, 0, sizeof *to);
	to->fourcc = s->ten ? VA_FOURCC_P010 : VA_FOURCC_NV12;
	to->width = s->width, to->height = s->height;
	to->num_objects = 1;
	to->objects[0].fd = fcntl(s->fd, F_DUPFD_CLOEXEC, 0);
	to->objects[0].size = s->size;
	to->objects[0].drm_format_modifier = 0;         /* linear */
	if (flags & VA_EXPORT_SURFACE_COMPOSED_LAYERS) {
		to->num_layers = 1;
		to->layers[0].drm_format = to->fourcc;  /* the same letters */
		to->layers[0].num_planes = 2;
		to->layers[0].pitch[0] = to->layers[0].pitch[1] = s->pitch;
		to->layers[0].offset[1] = s->pitch * s->lines;
	} else {
		to->num_layers = 2;
		to->layers[0].drm_format = s->ten ? VA_FOURCC('R', '1', '6', ' ') : VA_FOURCC('R', '8', ' ', ' ');
		to->layers[1].drm_format = s->ten ? VA_FOURCC('G', 'R', '3', '2') : VA_FOURCC('G', 'R', '8', '8');
		to->layers[0].num_planes = to->layers[1].num_planes = 1;
		to->layers[0].pitch[0] = to->layers[1].pitch[0] = s->pitch;
		to->layers[1].offset[0] = s->pitch * s->lines;
	}
	return to->objects[0].fd < 0 ? VA_STATUS_ERROR_OPERATION_FAILED : VA_STATUS_SUCCESS;
}

/* ---------------------------------------------------------------- contexts and pictures */

static VAStatus va_create_context(VADriverContextP va, VAConfigID config, int width, int height, int flag, VASurfaceID *targets, int n, VAContextID *id)
{
	D;
	struct config *f = find(d, CONFIG, config);
	if (!f)
		return VA_STATUS_ERROR_INVALID_CONFIG;
	struct context *c = calloc(1, sizeof *c);
	if (c)
		c->d = d, c->config = *f, c->width = width, c->height = height, c->fd = -1, c->last_shown = true;
	*id = keep(d, CONTEXT, c);
	return *id == VA_INVALID_ID ? VA_STATUS_ERROR_ALLOCATION_FAILED : VA_STATUS_SUCCESS;
}

static VAStatus va_destroy_context(VADriverContextP va, VAContextID id)
{
	D;
	struct context *c = drop(d, CONTEXT, id);
	if (!c)
		return VA_STATUS_ERROR_INVALID_CONTEXT;
	if (c->fd >= 0) {
		shutdown(c->fd, SHUT_RDWR);
		pthread_join(c->thread, NULL);
		close(c->fd);
	}
	free(c->whole);
	free(c);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_begin(VADriverContextP va, VAContextID id, VASurfaceID target)
{
	D;
	struct context *c = find(d, CONTEXT, id);
	if (!c)
		return VA_STATUS_ERROR_INVALID_CONTEXT;
	if (!find(d, SURFACE, target))
		return VA_STATUS_ERROR_INVALID_SURFACE;
	c->target = target;
	c->parameters = c->matrix = NULL;
	c->nslices = c->ndata = 0;
	return VA_STATUS_SUCCESS;
}

/* Chrome empties a new surface with a black one of 16x16. That, and any other size, is done here by the processor. */
static VAStatus stretch(struct driver *d, const VAProcPipelineParameterBuffer *p, VASurfaceID target)
{
	struct surface *from = find(d, SURFACE, p->surface), *to = find(d, SURFACE, target);
	if (!from || !to || from->ten || p->num_filters)
		return VA_STATUS_ERROR_UNIMPLEMENTED;
	const VARectangle all = { 0, 0, from->width, from->height }, whole = { 0, 0, to->width, to->height };
	const VARectangle a = p->surface_region ? *p->surface_region : all, b = p->output_region ? *p->output_region : whole;
	if (a.x < 0 || a.y < 0 || b.x < 0 || b.y < 0 || !b.width || !b.height || (uint32_t)a.x + a.width > from->width || (uint32_t)a.y + a.height > from->height ||
	    (uint32_t)b.x + b.width > to->width || (uint32_t)b.y + b.height > to->height)
		return VA_STATUS_ERROR_INVALID_PARAMETER;
	wait_for(d, p->surface, 500);
	look_at(from, true, false), look_at(to, true, true);
	for (int plane = 0; plane < 2; plane++) {
		const uint8_t *src = from->at + (plane ? from->pitch * from->lines : 0);
		uint8_t *dst = to->at + (plane ? to->pitch * to->lines : 0);
		const unsigned w = plane ? (b.width + 1) / 2 : b.width, h = plane ? (b.height + 1) / 2 : b.height, k = plane + 1;
		for (unsigned y = 0; y < h; y++) {
			const uint8_t *s = src + ((plane ? a.y / 2 : a.y) + y * (plane ? (a.height + 1) / 2 : a.height) / h) * from->pitch + (plane ? a.x / 2 * 2 : a.x);
			uint8_t *t = dst + ((plane ? b.y / 2 : b.y) + y) * to->pitch + ((plane ? b.x / 2 * 2 : b.x) << to->ten);
			for (unsigned x = 0; x < w; x++) {
				const uint8_t *q = s + x * (plane ? (a.width + 1) / 2 : a.width) / w * k;
				for (unsigned j = 0; j < k; j++)
					if (to->ten)
						((uint16_t *)t)[x * k + j] = q[j] << 8;
					else
						t[x * k + j] = q[j];
			}
		}
	}
	look_at(from, false, false), look_at(to, false, true);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_render(VADriverContextP va, VAContextID id, VABufferID *list, int n)
{
	D;
	struct context *c = find(d, CONTEXT, id);
	if (!c)
		return VA_STATUS_ERROR_INVALID_CONTEXT;
	for (int i = 0; i < n; i++) {
		struct buffer *b = find(d, BUFFER, list[i]);
		if (!b)
			return VA_STATUS_ERROR_INVALID_BUFFER;
		switch (b->type) {
		case VAPictureParameterBufferType: c->parameters = b; break;
		case VAIQMatrixBufferType: c->matrix = b; break;
		case VASliceParameterBufferType: if (c->nslices < LEN(c->slices)) c->slices[c->nslices++] = b; break;
		case VASliceDataBufferType: if (c->ndata < LEN(c->data)) c->data[c->ndata++] = b; break;
		case VAProcPipelineParameterBufferType:
			if (b->size < sizeof(VAProcPipelineParameterBuffer))
				return VA_STATUS_ERROR_INVALID_BUFFER;
			VAStatus r = stretch(d, (void *)b->data, c->target);
			if (r)
				return r;
			break;
		default: break;
		}
	}
	return VA_STATUS_SUCCESS;
}

static VAStatus va_end(VADriverContextP va, VAContextID id)
{
	D;
	struct context *c = find(d, CONTEXT, id);
	if (!c)
		return VA_STATUS_ERROR_INVALID_CONTEXT;
	if (c->config.entry == VAEntrypointVideoProc)
		return VA_STATUS_SUCCESS;
	if (!c->parameters || !c->ndata)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	if (!open_codec(c))
		return VA_STATUS_ERROR_DECODING_ERROR;
	const enum vd_codec codec = codec_of(c->config.profile);
	const VAStatus r = codec == VD_VP9 ? vp9(c) : codec == VD_AV1 ? av1(c) : h264(c);
	c->parameters = c->matrix = NULL;
	c->nslices = c->ndata = 0;
	if (r)
		return r;
	/* Programs show a surface without asking whether it is ready, trusting the GPU to wait, which cannot know. So this waits: for
	 * every picture at the start, when they are shown at once, and later so that no more than two are on their way. */
	pthread_mutex_lock(&d->lock);
	const unsigned most = c->since_key < 8 ? 0 : 2;
	c->since_key++;
	while (c->coming > most && !c->dead)
		if (!wait_news(d, 100)) {
			say("%u pictures are late", c->coming);
			break;
		}
	const bool dead = c->dead;
	pthread_mutex_unlock(&d->lock);
	return dead ? VA_STATUS_ERROR_DECODING_ERROR : VA_STATUS_SUCCESS;
}

/* ---------------------------------------------------------------- buffers and images */

static VAStatus va_create_buffer(VADriverContextP va, VAContextID context, VABufferType type, unsigned size, unsigned n, void *data, VABufferID *id)
{
	D;
	struct buffer *b = calloc(1, sizeof *b);
	uint8_t *copy = calloc(MAX(n, 1u), MAX(size, 1u));
	if (!b || !copy) {
		free(b), free(copy);
		return VA_STATUS_ERROR_ALLOCATION_FAILED;
	}
	if (data)
		memcpy(copy, data, (size_t)size * n);
	*b = (struct buffer){ type, size, n, copy, false };
	*id = keep(d, BUFFER, b);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_destroy_buffer(VADriverContextP va, VABufferID id)
{
	D;
	struct buffer *b = drop(d, BUFFER, id);
	if (!b)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	if (!b->foreign)
		free(b->data);
	free(b);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_set_elements(VADriverContextP va, VABufferID id, unsigned n)
{
	D;
	struct buffer *b = find(d, BUFFER, id);
	if (!b || n > b->count)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	b->count = n;
	return VA_STATUS_SUCCESS;
}

static VAStatus va_map(VADriverContextP va, VABufferID id, void **to)
{
	D;
	struct buffer *b = find(d, BUFFER, id);
	if (!b)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	*to = b->data;
	return VA_STATUS_SUCCESS;
}
static VAStatus va_map2(VADriverContextP va, VABufferID id, void **to, uint32_t flags) { return va_map(va, id, to); }
static VAStatus va_unmap(VADriverContextP va, VABufferID id) { D; return find(d, BUFFER, id) ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_BUFFER; }

static VAStatus va_buffer_info(VADriverContextP va, VABufferID id, VABufferType *type, unsigned *size, unsigned *n)
{
	D;
	struct buffer *b = find(d, BUFFER, id);
	if (!b)
		return VA_STATUS_ERROR_INVALID_BUFFER;
	*type = b->type, *size = b->size, *n = b->count;
	return VA_STATUS_SUCCESS;
}

static const VAImageFormat image_formats[] = {
	{ .fourcc = VA_FOURCC_NV12, .byte_order = VA_LSB_FIRST, .bits_per_pixel = 12 },
	{ .fourcc = VA_FOURCC_P010, .byte_order = VA_LSB_FIRST, .bits_per_pixel = 24 },
};

static VAStatus va_image_formats(VADriverContextP va, VAImageFormat *list, int *n)
{
	memcpy(list, image_formats, sizeof image_formats);
	*n = LEN(image_formats);
	return VA_STATUS_SUCCESS;
}

static VAStatus image_new(struct driver *d, bool ten, uint32_t width, uint32_t height, struct surface *s, VASurfaceID surface, VAImage *to)
{
	struct image *i = calloc(1, sizeof *i);
	struct buffer *b = calloc(1, sizeof *b);
	const uint32_t pitch = s ? s->pitch : ((width << ten) + 63) & ~63u, lines = s ? s->lines : (height + 1) & ~1u;
	const uint32_t size = s ? s->size : pitch * lines / 2 * 3;
	uint8_t *data = s ? s->at : calloc(1, size);
	if (!i || !b || !data) {
		free(i), free(b);
		if (!s)
			free(data);
		return VA_STATUS_ERROR_ALLOCATION_FAILED;
	}
	*b = (struct buffer){ VAImageBufferType, size, 1, data, s != NULL };
	i->surface = surface;
	i->is = (VAImage){ .format = image_formats[ten], .buf = keep(d, BUFFER, b), .width = width, .height = height, .data_size = size,
			   .num_planes = 2, .pitches = { pitch, pitch }, .offsets = { 0, pitch * lines } };
	i->is.image_id = keep(d, IMAGE, i);
	*to = i->is;
	return VA_STATUS_SUCCESS;
}

static VAStatus va_create_image(VADriverContextP va, VAImageFormat *f, int width, int height, VAImage *to)
{
	D;
	if (f->fourcc != VA_FOURCC_NV12 && f->fourcc != VA_FOURCC_P010)
		return VA_STATUS_ERROR_INVALID_IMAGE_FORMAT;
	return image_new(d, f->fourcc == VA_FOURCC_P010, width, height, NULL, VA_INVALID_ID, to);
}

static VAStatus va_derive_image(VADriverContextP va, VASurfaceID id, VAImage *to)
{
	D;
	struct surface *s = find(d, SURFACE, id);
	return s ? image_new(d, s->ten, s->width, s->height, s, id, to) : VA_STATUS_ERROR_INVALID_SURFACE;
}

static VAStatus va_destroy_image(VADriverContextP va, VAImageID id)
{
	D;
	struct image *i = drop(d, IMAGE, id);
	if (!i)
		return VA_STATUS_ERROR_INVALID_IMAGE;
	va_destroy_buffer(va, i->is.buf);
	free(i);
	return VA_STATUS_SUCCESS;
}

static VAStatus transfer(struct driver *d, VASurfaceID surface, VAImageID id, bool out, int sx, int sy, int ix, int iy, unsigned w, unsigned h)
{
	struct surface *s = find(d, SURFACE, surface);
	struct image *i = find(d, IMAGE, id);
	struct buffer *b = i ? find(d, BUFFER, i->is.buf) : NULL;
	if (!s || !b)
		return VA_STATUS_ERROR_INVALID_SURFACE;
	if ((i->is.format.fourcc == VA_FOURCC_P010) != s->ten || (sx | sy | ix | iy) < 0 || sx + w > s->width || sy + h > s->height || ix + w > i->is.width || iy + h > i->is.height)
		return VA_STATUS_ERROR_INVALID_PARAMETER;
	wait_for(d, surface, 500);
	look_at(s, true, !out);
	for (int plane = 0; plane < 2; plane++)
		for (unsigned y = 0; y < (plane ? (h + 1) / 2 : h); y++) {
			uint8_t *p = s->at + plane * s->pitch * s->lines + ((plane ? sy / 2 : sy) + y) * s->pitch + ((plane ? sx & ~1 : sx) << s->ten);
			uint8_t *q = b->data + i->is.offsets[plane] + ((plane ? iy / 2 : iy) + y) * i->is.pitches[plane] + ((plane ? ix & ~1 : ix) << s->ten);
			memcpy(out ? q : p, out ? p : q, (plane ? (w + 1) & ~1u : w) << s->ten);
		}
	look_at(s, false, !out);
	return VA_STATUS_SUCCESS;
}
static VAStatus va_get_image(VADriverContextP va, VASurfaceID s, int x, int y, unsigned w, unsigned h, VAImageID i) { D; return transfer(d, s, i, true, x, y, 0, 0, w, h); }
static VAStatus va_put_image(VADriverContextP va, VASurfaceID s, VAImageID i, int sx, int sy, unsigned sw, unsigned sh, int dx, int dy, unsigned dw, unsigned dh)
{
	D;
	return sw != dw || sh != dh ? VA_STATUS_ERROR_UNIMPLEMENTED : transfer(d, s, i, false, dx, dy, sx, sy, sw, sh);
}

/* ---------------------------------------------------------------- processing, and what there is not */

static VAStatus va_filters(VADriverContextP va, VAContextID c, VAProcFilterType *list, unsigned *n) { *n = 0; return VA_STATUS_SUCCESS; }
static VAStatus va_filter_caps(VADriverContextP va, VAContextID c, VAProcFilterType t, void *caps, unsigned *n) { *n = 0; return VA_STATUS_ERROR_UNSUPPORTED_FILTER; }
static VAStatus va_pipeline_caps(VADriverContextP va, VAContextID c, VABufferID *list, unsigned n, VAProcPipelineCaps *caps)
{
	static VAProcColorStandardType standard[] = { VAProcColorStandardBT601, VAProcColorStandardBT709 };
	memset(caps, 0, sizeof *caps);
	caps->input_color_standards = caps->output_color_standards = standard;
	caps->num_input_color_standards = caps->num_output_color_standards = LEN(standard);
	return VA_STATUS_SUCCESS;
}

static VAStatus va_no() { return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus va_no_subpictures(VADriverContextP va, VAImageFormat *f, unsigned *flags, unsigned *n) { *n = 0; return VA_STATUS_SUCCESS; }
static VAStatus va_no_display(VADriverContextP va, VADisplayAttribute *a, int *n) { *n = 0; return VA_STATUS_SUCCESS; }

static VAStatus va_terminate(VADriverContextP va)
{
	D;
	for (uint32_t i = 0; i < d->nthings; i++)
		if (d->things[i].is && d->things[i].kind == CONTEXT)
			va_destroy_context(va, CONTEXT | i);
	for (uint32_t i = 0; i < d->nthings; i++)
		if (d->things[i].is && d->things[i].kind == SURFACE)
			va_destroy_surfaces(va, &(VASurfaceID){ SURFACE | i }, 1);
	close(d->control);
	close(d->heap);
	pthread_cond_destroy(&d->news);
	pthread_mutex_destroy(&d->lock);
	free(d->things);
	free(d);
	va->pDriverData = NULL;
	return VA_STATUS_SUCCESS;
}

__attribute__((visibility("default"))) VAStatus __vaDriverInit_1_0(VADriverContextP va)
{
	struct driver *d = calloc(1, sizeof *d);
	struct sockaddr_un a = { .sun_family = AF_UNIX, .sun_path = SOCKET };
	if (!d)
		return VA_STATUS_ERROR_ALLOCATION_FAILED;
	d->debug = getenv("VMABLE_VA_DEBUG") != NULL;
	d->heap = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
	d->control = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (d->heap < 0 || d->control < 0 || connect(d->control, (struct sockaddr *)&a, sizeof a)) {
		say("heap %d, socket %d: %s", d->heap, d->control, strerror(errno));
		if (d->heap >= 0)
			close(d->heap);
		if (d->control >= 0)
			close(d->control);
		free(d);
		return VA_STATUS_ERROR_OPERATION_FAILED;
	}
	pthread_condattr_t clock;
	pthread_condattr_init(&clock);
	pthread_condattr_setclock(&clock, CLOCK_MONOTONIC);
	pthread_mutex_init(&d->lock, NULL);
	pthread_cond_init(&d->news, &clock);
	pthread_condattr_destroy(&clock);

	va->pDriverData = d;
	va->version_major = VA_MAJOR_VERSION, va->version_minor = VA_MINOR_VERSION;
	va->max_profiles = LEN(profiles);
	va->max_entrypoints = 1;
	va->max_attributes = 8;
	va->max_image_formats = LEN(image_formats);
	va->max_subpic_formats = 1;
	va->max_display_attributes = 1;
	va->str_vendor = "VMable driver for Android's video decoder";
	struct VADriverVTable *t = va->vtable;
	void **all = (void **)t;
	for (size_t i = 0; i < offsetof(struct VADriverVTable, reserved) / sizeof *all; i++)
		all[i] = va_no;
	t->vaTerminate = va_terminate;
	t->vaQueryConfigProfiles = va_profiles;
	t->vaQueryConfigEntrypoints = va_entrypoints;
	t->vaGetConfigAttributes = va_config_attributes;
	t->vaCreateConfig = va_create_config;
	t->vaDestroyConfig = va_destroy_config;
	t->vaQueryConfigAttributes = va_query_config;
	t->vaCreateSurfaces = va_create_surfaces;
	t->vaCreateSurfaces2 = va_create_surfaces2;
	t->vaDestroySurfaces = va_destroy_surfaces;
	t->vaQuerySurfaceAttributes = va_surface_attributes;
	t->vaCreateContext = va_create_context;
	t->vaDestroyContext = va_destroy_context;
	t->vaCreateBuffer = va_create_buffer;
	t->vaBufferSetNumElements = va_set_elements;
	t->vaMapBuffer = va_map;
	t->vaMapBuffer2 = va_map2;
	t->vaUnmapBuffer = va_unmap;
	t->vaDestroyBuffer = va_destroy_buffer;
	t->vaBufferInfo = va_buffer_info;
	t->vaBeginPicture = va_begin;
	t->vaRenderPicture = va_render;
	t->vaEndPicture = va_end;
	t->vaSyncSurface = va_sync;
	t->vaSyncSurface2 = va_sync2;
	t->vaQuerySurfaceStatus = va_status;
	t->vaExportSurfaceHandle = va_export;
	t->vaQueryImageFormats = va_image_formats;
	t->vaCreateImage = va_create_image;
	t->vaDeriveImage = va_derive_image;
	t->vaDestroyImage = va_destroy_image;
	t->vaGetImage = va_get_image;
	t->vaPutImage = va_put_image;
	t->vaQuerySubpictureFormats = va_no_subpictures;
	t->vaQueryDisplayAttributes = va_no_display;
	va->vtable_vpp->version = VA_DRIVER_VTABLE_VPP_VERSION;
	va->vtable_vpp->vaQueryVideoProcFilters = va_filters;
	va->vtable_vpp->vaQueryVideoProcFilterCaps = va_filter_caps;
	va->vtable_vpp->vaQueryVideoProcPipelineCaps = va_pipeline_caps;
	return VA_STATUS_SUCCESS;
}
