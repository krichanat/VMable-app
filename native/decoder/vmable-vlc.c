/*
 * Plug-in for VLC: plays video with the device's own chip. VLC on Linux knows the chips of PCs and of the Raspberry Pi only.
 * The chip is Android's, so the app runs it (cpp/decoder.cpp); messages: vmable-decoder.h. If the app says no, VLC goes on
 * with its own decoder on the processor.
 */
#define MODULE_STRING "vmable"
#define _GNU_SOURCE
#include <errno.h>
#include <stdatomic.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#include <vlc_common.h>
#include <vlc_codec.h>
#include <vlc_plugin.h>

#include "vmable-decoder.h"

#define SOCKET "/run/vmable/decoder"
#define SLOTS 6

struct decoder_sys_t {
	int fd;
	vlc_thread_t thread;
	vlc_mutex_t lock;               /* for flushes, and one message at a time */
	vlc_cond_t news;
	unsigned flushes;               /* asked for and not done yet: pictures until then are old */
	unsigned ahead;                 /* sent, and not yet with the decoder */
	bool drained, dead;
	uint8_t length;                 /* bytes of a length before each NAL unit (MP4), or 0: start codes */
	/* the other thread's */
	struct vd_format format;
	struct vd_buffer is;
	uint8_t *at[SLOTS];
	unsigned base;                  /* the first of our numbers now: they take turns when the pictures grow */
};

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

static bool tell(decoder_sys_t *s, uint32_t type, uint32_t value, const void *more, size_t size, int with)
{
	struct vd_head h = { type, value };
	struct iovec v[] = { { &h, sizeof h }, { (void *)more, size } };
	vlc_mutex_lock(&s->lock);
	bool good = put(s->fd, v, size ? 2 : 1, with);
	vlc_mutex_unlock(&s->lock);
	return good;
}

static bool get(int fd, void *to, size_t size)
{
	for (char *at = to; size;) {
		ssize_t n = recv(fd, at, size, 0);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return false;
		at += n, size -= n;
	}
	return true;
}

/* ---------------------------------------------------------------- pictures */

static void forget(decoder_sys_t *s, bool say)
{
	for (unsigned i = 0; i < SLOTS && s->at[i]; i++) {
		if (say)
			tell(s, VD_GONE, s->base + i, NULL, 0, -1);
		munmap(s->at[i], s->is.size);
		s->at[i] = NULL;
	}
}

static bool learn(decoder_t *dec)
{
	decoder_sys_t *s = dec->p_sys;
	const struct vd_format f = s->format;
	const uint32_t pitch = (((f.width + 1) & ~1u) << !!f.ten) + 63 & ~63u, lines = (f.height + 1) & ~1u;
	if (!s->at[0] || pitch != s->is.pitch || lines != s->is.lines) {
		forget(s, true);
		s->base ^= 16;
		s->is = (struct vd_buffer){ .size = pitch * lines / 2 * 3, .pitch = pitch, .lines = lines };
		for (unsigned i = 0; i < SLOTS; i++) {
			int fd = memfd_create("vmable-vlc", MFD_CLOEXEC);
			void *at = fd < 0 || ftruncate(fd, s->is.size) ? MAP_FAILED : mmap(NULL, s->is.size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
			const bool good = at != MAP_FAILED && tell(s, VD_BUFFER, s->base + i, &s->is, sizeof s->is, fd) && tell(s, VD_FREE, s->base + i, NULL, 0, -1);
			if (fd >= 0)
				close(fd);
			if (at != MAP_FAILED)
				s->at[i] = at;
			if (!good)
				return false;
		}
	}
	video_format_t *v = &dec->fmt_out.video;
	dec->fmt_out.i_codec = v->i_chroma = f.ten ? VLC_CODEC_P010 : VLC_CODEC_NV12;
	v->i_width = (f.width + 1) & ~1u, v->i_height = lines;
	v->i_visible_width = f.width, v->i_visible_height = f.height;
	v->i_x_offset = v->i_y_offset = 0;
	if (v->space == COLOR_SPACE_UNDEF)
		v->space = f.bt601 ? COLOR_SPACE_BT601 : COLOR_SPACE_BT709;
	if (f.full)
		v->b_color_range_full = true;
	return true;
}

static void show(decoder_t *dec, unsigned slot, int64_t time)
{
	decoder_sys_t *s = dec->p_sys;
	picture_t *p = decoder_UpdateVideoFormat(dec) ? NULL : decoder_NewPicture(dec);
	if (!p)
		return;
	const size_t wide = (size_t)((s->format.width + 1) & ~1u) << !!s->format.ten;
	const uint8_t *from = s->at[slot];
	for (int i = 0; i < 2; i++) {
		plane_t *to = &p->p[i];
		const size_t line = __MIN(wide, (size_t)to->i_pitch);
		const unsigned lines = __MIN((i ? s->is.lines / 2 : s->is.lines), (unsigned)to->i_lines);
		for (unsigned y = 0; y < lines; y++)
			memcpy(to->p_pixels + (size_t)y * to->i_pitch, from + (size_t)y * s->is.pitch, line);
		from += (size_t)s->is.pitch * s->is.lines;
	}
	p->date = time;
	p->b_progressive = true;
	decoder_QueueVideo(dec, p);
}

static void *pictures(void *data)
{
	decoder_t *dec = data;
	decoder_sys_t *s = dec->p_sys;
	for (struct vd_head h; get(s->fd, &h, sizeof h);) {
		if (h.type == VD_FORMAT) {
			if (!get(s->fd, &s->format, sizeof s->format) || !learn(dec))
				break;
		} else if (h.type == VD_PICTURE) {
			struct vd_picture p;
			if (!get(s->fd, &p, sizeof p) || h.value - s->base >= SLOTS)
				break;
			vlc_mutex_lock(&s->lock);
			const bool old = s->flushes;
			vlc_mutex_unlock(&s->lock);
			if (!old)
				show(dec, h.value - s->base, p.time);
			if (!tell(s, VD_FREE, h.value, NULL, 0, -1))
				break;
		} else {
			vlc_mutex_lock(&s->lock);
			if (h.type == VD_TAKEN)
				s->ahead -= s->ahead && !s->flushes;
			else if (h.type == VD_DRAINED)
				s->drained = true;
			else if (h.type == VD_FLUSHED && s->flushes)
				s->flushes--;
			vlc_cond_broadcast(&s->news);
			vlc_mutex_unlock(&s->lock);
		}
	}
	vlc_mutex_lock(&s->lock);
	s->dead = true;
	vlc_cond_broadcast(&s->news);
	vlc_mutex_unlock(&s->lock);
	return NULL;
}

/* ---------------------------------------------------------------- data */

/* MP4 and MKV keep H.264 and H.265 without start codes, and what the decoder needs first in a box of its own (avcC, hvcC). */
static size_t unbox(const uint8_t *in, size_t size, bool hevc, uint8_t *out, uint8_t *length)
{
	size_t n = 0;
	const uint8_t *end = in + size;
	unsigned lists = 2;
	*length = (hevc ? in[21] : in[4]) % 4 + 1;
	if (hevc)
		lists = in[22], in += 23;
	else
		in += 5;
	for (unsigned l = 0; l < lists; l++) {
		if (end - in < 3)
			break;
		unsigned units = hevc ? in[1] << 8 | in[2] : l ? in[0] : in[0] & 31;
		in += hevc ? 3 : 1;
		while (units--) {
			if (end - in < 2)
				return n;
			const size_t k = in[0] << 8 | in[1];
			in += 2;
			if ((size_t)(end - in) < k)
				return n;
			memcpy(out + n, "\0\0\0\1", 4);
			memcpy(out + n + 4, in, k);
			n += k + 4, in += k;
		}
	}
	return n;
}

static int decode(decoder_t *dec, block_t *b)
{
	decoder_sys_t *s = dec->p_sys;
	if (!b) {                               /* the end: wait for the rest of the pictures */
		s->drained = false;
		tell(s, VD_DRAIN, 0, NULL, 0, -1);
		vlc_mutex_lock(&s->lock);
		const mtime_t until = mdate() + 2 * CLOCK_FREQ;
		while (!s->drained && !s->dead && !vlc_cond_timedwait(&s->news, &s->lock, until))
			;
		vlc_mutex_unlock(&s->lock);
		return VLCDEC_SUCCESS;
	}
	if (b->i_flags & BLOCK_FLAG_CORRUPTED || !b->i_buffer) {
		block_Release(b);
		return VLCDEC_SUCCESS;
	}
	if (s->length == 4) {                   /* the usual case: a length is as long as a start code */
		for (size_t at = 0; at + 4 < b->i_buffer;) {
			const size_t k = GetDWBE(b->p_buffer + at);
			memcpy(b->p_buffer + at, "\0\0\0\1", 4);
			if (k > b->i_buffer - at - 4)
				break;
			at += k + 4;
		}
	} else if (s->length) {
		block_t *to = block_Alloc(b->i_buffer * 4 + 4);
		size_t n = 0;
		for (size_t at = 0; to && at + s->length < b->i_buffer;) {
			size_t k = 0;
			for (int i = 0; i < s->length; i++)
				k = k << 8 | b->p_buffer[at++];
			k = __MIN(k, b->i_buffer - at);
			memcpy(to->p_buffer + n, "\0\0\0\1", 4);
			memcpy(to->p_buffer + n + 4, b->p_buffer + at, k);
			n += k + 4, at += k;
		}
		if (to) {
			to->i_buffer = n, to->i_pts = b->i_pts, to->i_dts = b->i_dts;
			block_Release(b);
			b = to;
		}
	}
	struct vd_head h = { VD_DATA, b->i_buffer };
	struct vd_data d = { .time = b->i_pts > VLC_TS_INVALID ? b->i_pts : b->i_dts, .into = -1 };
	struct iovec v[] = { { &h, sizeof h }, { &d, sizeof d }, { b->p_buffer, b->i_buffer } };
	vlc_mutex_lock(&s->lock);
	while (s->ahead >= VD_AHEAD && !s->dead)
		vlc_cond_wait(&s->news, &s->lock);
	const bool good = !s->dead && put(s->fd, v, 3, -1);
	s->ahead++;
	vlc_mutex_unlock(&s->lock);
	block_Release(b);
	if (good)
		return VLCDEC_SUCCESS;
	msg_Err(dec, "the device's decoder is gone, going on without it");
	return VLCDEC_RELOAD;
}

static void flush(decoder_t *dec)
{
	decoder_sys_t *s = dec->p_sys;
	vlc_mutex_lock(&s->lock);
	s->flushes++;
	s->ahead = 0;
	vlc_mutex_unlock(&s->lock);
	tell(s, VD_FLUSH, 0, NULL, 0, -1);
}

static int Open(vlc_object_t *object)
{
	decoder_t *dec = (decoder_t *)object;
	const es_format_t *in = &dec->fmt_in;
	const uint8_t *extra = in->p_extra;
	const size_t size = in->i_extra;
	struct vd_open o = { .width = in->video.i_width, .height = in->video.i_height };
	switch (in->i_codec) {
	case VLC_CODEC_H264: o.codec = VD_H264; break;
	case VLC_CODEC_HEVC: o.codec = VD_HEVC; break;
	case VLC_CODEC_VP9:  o.codec = VD_VP9; o.ten = in->i_profile == 2; break;
	case VLC_CODEC_AV1:  o.codec = VD_AV1; o.ten = size > 2 && extra[2] & 0x40; break;
	case VLC_CODEC_VP8:  o.codec = VD_VP8; break;
	default: return VLC_EGENERIC;
	}
	if (o.width < 16 || o.height < 16 || access(SOCKET, F_OK))
		return VLC_EGENERIC;
	if (o.codec == VD_H264 && in->i_profile > 100)  /* 10 bits or more colours: no chip does that */
		return VLC_EGENERIC;

	decoder_sys_t *s = calloc(1, sizeof *s);
	uint8_t *header = malloc(size * 3 + 16);
	if (!s || !header)
		goto no;
	struct vd_head h = { VD_OPEN, 0 };
	const bool nal = o.codec == VD_H264 || o.codec == VD_HEVC;
	if (nal && size > (o.codec == VD_HEVC ? 22 : 6) && extra[0] == 1) {
		h.value = unbox(extra, size, o.codec == VD_HEVC, header, &s->length);
		o.ten = o.codec == VD_HEVC && (extra[1] & 31) == 2;
		if (o.codec == VD_H264 && extra[1] > 100)
			goto no;
	} else if (nal || (o.codec == VD_AV1 && size > 4)) {
		memcpy(header, extra, h.value = size);
		if (o.codec == VD_HEVC)
			o.ten = in->i_profile == 2;
	}
	struct sockaddr_un a = { .sun_family = AF_UNIX, .sun_path = SOCKET };
	struct iovec v[] = { { &h, sizeof h }, { &o, sizeof o }, { header, h.value } };
	struct vd_head answer;
	s->fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (s->fd < 0)
		goto no;
	if (connect(s->fd, (struct sockaddr *)&a, sizeof a) || !put(s->fd, v, h.value ? 3 : 2, -1) || !get(s->fd, &answer, sizeof answer) || answer.type != VD_READY) {
		close(s->fd);
		goto no;
	}
	free(header);
	vlc_mutex_init(&s->lock);
	vlc_cond_init(&s->news);
	dec->p_sys = s;
	dec->pf_decode = decode;
	dec->pf_flush = flush;
	dec->fmt_out.video = in->video;
	dec->fmt_out.video.p_palette = NULL;
	dec->i_extra_picture_buffers = 2;
	if (vlc_clone(&s->thread, pictures, dec, VLC_THREAD_PRIORITY_VIDEO)) {
		close(s->fd);
		vlc_cond_destroy(&s->news);
		vlc_mutex_destroy(&s->lock);
		free(s);
		return VLC_ENOMEM;
	}
	msg_Info(dec, "playing with the device's chip");
	return VLC_SUCCESS;
no:
	free(header);
	free(s);
	return VLC_EGENERIC;
}

static void Close(vlc_object_t *object)
{
	decoder_t *dec = (decoder_t *)object;
	decoder_sys_t *s = dec->p_sys;
	shutdown(s->fd, SHUT_RDWR);
	vlc_join(s->thread, NULL);
	forget(s, false);
	close(s->fd);
	vlc_cond_destroy(&s->news);
	vlc_mutex_destroy(&s->lock);
	free(s);
}

vlc_module_begin()
	set_shortname("VMable")
	set_description("The device's own video chip (VMable)")
	set_category(CAT_INPUT)
	set_subcategory(SUBCAT_INPUT_VCODEC)
	set_capability("video decoder", 10001)        /* dav1d has 10000 */
	set_callbacks(Open, Close)
	add_shortcut("vmable")
vlc_module_end()
