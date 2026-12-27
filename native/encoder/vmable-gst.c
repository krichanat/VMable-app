/*
 * Plug-in for GStreamer: the device's video chip for GNOME's own screen recorder (Ctrl+Alt+Shift+R). That one looks for the
 * encoders of PCs by name and otherwise records with the processor, so the elements here have those names:
 *   vah264enc     pictures in, H.264 out. Android runs the chip, so the app does it (cpp/encoder.cpp; vmable-encoder.h)
 *   vapostproc    turns the screen's pictures into those that the chip takes; the GPU does it, with GStreamer's own GL elements
 *   h264parse     only hands on what vah264enc makes. The real one is in a package that Ubuntu's image does not have
 * The real vapostproc and vah264enc stay away on their own: our VA-API driver only decodes (native/decoder/vmable-va.c).
 */
#include <errno.h>
#include <poll.h>
#include <stdbool.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <gst/base/gstbasetransform.h>
#include <gst/gst.h>
#include <gst/video/gstvideoencoder.h>
#include <gst/video/video.h>

#include "vmable-encoder.h"

#define SOCKET "/run/vmable/encoder"
#define PLUGINS "/usr/lib/aarch64-linux-gnu/gstreamer-1.0"
#define PARSERS "libgstvideoparsersbad.so"

/* ---------------------------------------------------------------- vah264enc */

typedef struct {
	GstVideoEncoder parent;
	guint bitrate, target;          /* kbit/s and percent, as GNOME sets them */
	gint control;
	gint fd;
	guint8 *memory;
	gsize size;
	guint32 width, height;
	gboolean slot_free[VE_SLOTS], ready, headed, ended;
	guint inside;                   /* pictures that have not come back */
	GstVideoCodecState *input;
} VmEnc;
typedef struct { GstVideoEncoderClass parent; } VmEncClass;

GType vm_enc_get_type(void);
G_DEFINE_TYPE(VmEnc, vm_enc, GST_TYPE_VIDEO_ENCODER)
#define ENC(o) ((VmEnc *)(o))

enum { P_CONTROL = 1, P_BITRATE, P_TARGET };

static GstStaticPadTemplate enc_sink = GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS,
	GST_STATIC_CAPS("video/x-raw, format=NV12, width=[64,8192], height=[64,8192], framerate=[0/1,2147483647/1]"));
static GstStaticPadTemplate enc_src = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS,
	GST_STATIC_CAPS("video/x-h264, stream-format=avc, alignment=au"));

static gboolean put(int fd, const void *data, gsize size)
{
	for (const char *at = data; size;) {
		gssize n = send(fd, at, size, MSG_NOSIGNAL);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return FALSE;
		at += n, size -= n;
	}
	return TRUE;
}

static gboolean get(int fd, void *data, gsize size)
{
	for (char *at = data; size;) {
		gssize n = recv(fd, at, size, 0);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return FALSE;
		at += n, size -= n;
	}
	return TRUE;
}

/* The next unit after a start code, from *at on; its length, or 0 at the end. */
static gsize unit(const guint8 *data, gsize size, gsize *at)
{
	gsize i = *at;
	while (i + 3 <= size && !(data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1))
		i++;
	if (i + 3 >= size)
		return 0;
	const gsize start = *at = i + 3;
	for (i = start; i + 3 <= size; i++)
		if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] <= 1)
			return i - start;
	return size - start;
}

/* MP4 wants the headers apart ("avcC"), and lengths in place of start codes. */
static GstBuffer *avcc(const guint8 *data, gsize size)
{
	GByteArray *b = g_byte_array_new();
	const guint8 *sps = NULL, *pps = NULL;
	gsize nsps = 0, npps = 0;
	for (gsize at = 0, n; (n = unit(data, size, &at)); at += n) {
		if ((data[at] & 31) == 7)
			sps = data + at, nsps = n;
		if ((data[at] & 31) == 8)
			pps = data + at, npps = n;
	}
	if (nsps < 4 || !npps) {
		g_byte_array_unref(b);
		return NULL;
	}
	const guint8 head[] = { 1, sps[1], sps[2], sps[3], 0xff, 0xe1, nsps >> 8, nsps }, middle[] = { 1, npps >> 8, npps }, high[] = { 0xfd, 0xf8, 0xf8, 0 };
	g_byte_array_append(b, head, sizeof head);
	g_byte_array_append(b, sps, nsps);
	g_byte_array_append(b, middle, sizeof middle);
	g_byte_array_append(b, pps, npps);
	if (sps[1] >= 100)
		g_byte_array_append(b, high, sizeof high);
	return gst_buffer_new_wrapped_bytes(g_byte_array_free_to_bytes(b));
}

static GstBuffer *lengths(const guint8 *data, gsize size)
{
	GByteArray *b = g_byte_array_sized_new(size + 16);
	for (gsize at = 0, n; (n = unit(data, size, &at)); at += n) {
		const int type = data[at] & 31;
		if (type == 7 || type == 8 || type == 9)
			continue;               /* the headers are in the caps */
		const guint8 length[] = { n >> 24, n >> 16, n >> 8, n };
		g_byte_array_append(b, length, 4);
		g_byte_array_append(b, data + at, n);
	}
	return gst_buffer_new_wrapped_bytes(g_byte_array_free_to_bytes(b));
}

/* One message from the app. */
static GstFlowReturn hear(VmEnc *e)
{
	GstVideoEncoder *enc = GST_VIDEO_ENCODER(e);
	struct ve_head h;
	struct ve_packet about;
	if (!get(e->fd, &h, sizeof h))
		return GST_FLOW_ERROR;
	switch (h.type) {
	case VE_READY:
		e->ready = TRUE;
		return GST_FLOW_OK;
	case VE_END:
		e->ended = TRUE;
		return GST_FLOW_OK;
	case VE_FREE:
		if (h.value < VE_SLOTS)
			e->slot_free[h.value] = TRUE;
		return GST_FLOW_OK;
	case VE_HEADER:
	case VE_PACKET: {
		if (h.type == VE_PACKET && !get(e->fd, &about, sizeof about))
			return GST_FLOW_ERROR;
		g_autofree guint8 *data = g_malloc(h.value);
		if (!get(e->fd, data, h.value))
			return GST_FLOW_ERROR;
		if (h.type == VE_HEADER) {
			GstBuffer *codec = e->headed ? NULL : avcc(data, h.value);
			if (!codec)
				return GST_FLOW_OK;
			GstCaps *caps = gst_caps_new_simple("video/x-h264", "stream-format", G_TYPE_STRING, "avc", "alignment", G_TYPE_STRING, "au",
				"profile", G_TYPE_STRING, "high", "codec_data", GST_TYPE_BUFFER, codec, NULL);
			gst_buffer_unref(codec);
			GstVideoCodecState *out = gst_video_encoder_set_output_state(enc, caps, e->input);
			out->info.width = e->width, out->info.height = e->height;
			gst_video_codec_state_unref(out);
			e->headed = TRUE;
			return gst_video_encoder_negotiate(enc) ? GST_FLOW_OK : GST_FLOW_NOT_NEGOTIATED;
		}
		GstVideoCodecFrame *f = gst_video_encoder_get_oldest_frame(enc);        /* they keep their order */
		if (!f)
			return GST_FLOW_OK;
		e->inside -= e->inside > 0;
		f->output_buffer = lengths(data, h.value);
		if (about.key)
			GST_VIDEO_CODEC_FRAME_SET_SYNC_POINT(f);
		f->dts = f->pts;                                                        /* no picture refers to a later one */
		return gst_video_encoder_finish_frame(enc, f);
	}
	}
	return GST_FLOW_ERROR;
}

/* What the app has said by now. *until: go on waiting for it, that long at most. */
static GstFlowReturn listen_to(VmEnc *e, gboolean (*until)(VmEnc *), int ms)
{
	const gint64 end = g_get_monotonic_time() + ms * 1000;
	for (;;) {
		struct pollfd p = { e->fd, POLLIN, 0 };
		const gint64 left = until && !until(e) ? MAX(0, (end - g_get_monotonic_time()) / 1000) : 0;
		const int n = poll(&p, 1, left);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return n ? GST_FLOW_ERROR : GST_FLOW_OK;
		const GstFlowReturn r = hear(e);
		if (r != GST_FLOW_OK)
			return r;
	}
}

static gboolean is_ready(VmEnc *e) { return e->ready; }
static gboolean has_ended(VmEnc *e) { return e->ended; }
static gboolean has_slot(VmEnc *e)
{
	for (int i = 0; i < VE_SLOTS; i++)
		if (e->slot_free[i])
			return TRUE;
	return FALSE;
}
static gboolean has_begun(VmEnc *e) { return e->headed && !e->inside; }

static void hang_up(VmEnc *e)
{
	if (e->fd >= 0)
		close(e->fd);
	if (e->memory)
		munmap(e->memory, e->size);
	e->fd = -1;
	e->memory = NULL;
	e->ready = e->headed = e->ended = FALSE;
	e->inside = 0;
}

static gboolean enc_set_format(GstVideoEncoder *enc, GstVideoCodecState *state)
{
	VmEnc *e = ENC(enc);
	hang_up(e);
	if (e->input)
		gst_video_codec_state_unref(e->input);
	e->input = gst_video_codec_state_ref(state);
	const GstVideoInfo *v = &state->info;
	e->width = GST_ROUND_UP_2(v->width), e->height = GST_ROUND_UP_2(v->height);
	e->size = (gsize)ve_bytes(e->width, e->height) * VE_SLOTS;
	for (int i = 0; i < VE_SLOTS; i++)
		e->slot_free[i] = TRUE;

	int most_n = 0, most_d = 1;                     /* screens come as they change: 0 a second, and the most */
	gst_structure_get_fraction(gst_caps_get_structure(state->caps, 0), "max-framerate", &most_n, &most_d);
	const int rate = v->fps_n > 0 ? v->fps_n : most_n > 0 ? most_n : 30, scale = v->fps_n > 0 ? v->fps_d : most_n > 0 ? most_d : 1;
	/* GNOME asks for 2 Mbit/s whatever the size, where text would blur. */
	const guint64 fine = (guint64)e->width * e->height * rate / scale / 14;
	struct ve_open o = {
		.width = e->width, .height = e->height, .rate = rate, .scale = scale,
		.bitrate = CLAMP(MAX(fine, e->bitrate * 1000ull), 2000000, 60000000), .keyframe = 2, .clock = 1000000,
		.bt601 = v->colorimetry.matrix == GST_VIDEO_COLOR_MATRIX_BT601, .full = v->colorimetry.range == GST_VIDEO_COLOR_RANGE_0_255,
	};

	struct sockaddr_un a = { .sun_family = AF_UNIX, .sun_path = SOCKET };
	int memory = memfd_create("vmable-gst", MFD_CLOEXEC);
	e->fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	void *at = memory < 0 || ftruncate(memory, e->size) ? MAP_FAILED : mmap(NULL, e->size, PROT_READ | PROT_WRITE, MAP_SHARED, memory, 0);
	if (at != MAP_FAILED)
		e->memory = at;
	struct { struct ve_head head; struct ve_open open; } m = { { VE_OPEN, 0 }, o };
	union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } with = { { 0 } };
	struct iovec iov = { &m, sizeof m };
	struct msghdr h = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = with.buf, .msg_controllen = sizeof with.buf };
	struct cmsghdr *c = CMSG_FIRSTHDR(&h);
	c->cmsg_level = SOL_SOCKET, c->cmsg_type = SCM_RIGHTS, c->cmsg_len = CMSG_LEN(sizeof(int));
	memcpy(CMSG_DATA(c), &memory, sizeof memory);
	const gboolean good = at != MAP_FAILED && e->fd >= 0 && !connect(e->fd, (struct sockaddr *)&a, sizeof a) &&
		sendmsg(e->fd, &h, MSG_NOSIGNAL) == sizeof m && listen_to(e, is_ready, 5000) == GST_FLOW_OK && e->ready;
	if (memory >= 0)
		close(memory);
	if (!good) {
		GST_ELEMENT_ERROR(enc, RESOURCE, OPEN_READ_WRITE, ("The device's encoder does not start"), (NULL));
		hang_up(e);
	}
	return good;
}

static GstFlowReturn enc_handle_frame(GstVideoEncoder *enc, GstVideoCodecFrame *frame)
{
	VmEnc *e = ENC(enc);
	GstFlowReturn r = listen_to(e, has_slot, 2000);
	int slot = 0;
	while (slot < VE_SLOTS && !e->slot_free[slot])
		slot++;
	GstVideoFrame v;
	if (r != GST_FLOW_OK || slot == VE_SLOTS || !gst_video_frame_map(&v, &e->input->info, frame->input_buffer, GST_MAP_READ)) {
		gst_video_codec_frame_unref(frame);
		return r != GST_FLOW_OK ? r : GST_FLOW_ERROR;
	}
	guint8 *to = e->memory + (gsize)slot * ve_bytes(e->width, e->height);
	for (int plane = 0; plane < 2; plane++) {
		const guint8 *from = GST_VIDEO_FRAME_PLANE_DATA(&v, plane);
		const int stride = GST_VIDEO_FRAME_PLANE_STRIDE(&v, plane), lines = GST_VIDEO_FRAME_COMP_HEIGHT(&v, plane);
		const gsize n = MIN((gsize)stride, e->width);
		for (int y = 0; y < (int)(e->height >> plane); y++, to += e->width)
			memcpy(to, from + (gsize)MIN(y, lines - 1) * stride, n);
	}
	gst_video_frame_unmap(&v);
	const gint64 time = GST_TIME_AS_USECONDS(frame->pts);
	gst_video_codec_frame_unref(frame);             /* the base class keeps it until it is finished */
	e->slot_free[slot] = FALSE;
	struct { struct ve_head head; gint64 time; } m = { { VE_FRAME, slot }, time };
	if (!put(e->fd, &m, sizeof m))
		return GST_FLOW_ERROR;
	e->inside++;
	/* The first one is waited for: the recorder has started when something is in the file. The others come with the next. */
	return e->headed ? listen_to(e, NULL, 0) : listen_to(e, has_begun, 500);
}

static GstFlowReturn enc_finish(GstVideoEncoder *enc)
{
	VmEnc *e = ENC(enc);
	struct ve_head h = { VE_END, 0 };
	if (e->fd < 0 || !e->ready || e->ended || !put(e->fd, &h, sizeof h))
		return GST_FLOW_OK;
	return listen_to(e, has_ended, 2000);
}

static gboolean enc_stop(GstVideoEncoder *enc)
{
	VmEnc *e = ENC(enc);
	hang_up(e);
	if (e->input)
		gst_video_codec_state_unref(e->input);
	e->input = NULL;
	return TRUE;
}

static void enc_set(GObject *o, guint id, const GValue *v, GParamSpec *spec)
{
	switch (id) {
	case P_CONTROL: ENC(o)->control = g_value_get_enum(v); break;
	case P_BITRATE: ENC(o)->bitrate = g_value_get_uint(v); break;
	case P_TARGET: ENC(o)->target = g_value_get_uint(v); break;
	default: G_OBJECT_WARN_INVALID_PROPERTY_ID(o, id, spec);
	}
}

static void enc_get(GObject *o, guint id, GValue *v, GParamSpec *spec)
{
	switch (id) {
	case P_CONTROL: g_value_set_enum(v, ENC(o)->control); break;
	case P_BITRATE: g_value_set_uint(v, ENC(o)->bitrate); break;
	case P_TARGET: g_value_set_uint(v, ENC(o)->target); break;
	default: G_OBJECT_WARN_INVALID_PROPERTY_ID(o, id, spec);
	}
}

static void vm_enc_class_init(VmEncClass *k)
{
	static const GEnumValue controls[] = { { 2, "Constant Bitrate", "cbr" }, { 4, "Variable Bitrate", "vbr" }, { 0, NULL, NULL } };
	GObjectClass *o = G_OBJECT_CLASS(k);
	GstVideoEncoderClass *v = GST_VIDEO_ENCODER_CLASS(k);
	o->set_property = enc_set;
	o->get_property = enc_get;
	g_object_class_install_property(o, P_CONTROL, g_param_spec_enum("rate-control", "Rate control", "Only for GNOME: always variable",
		g_enum_register_static("VmableRateControl", controls), 4, G_PARAM_READWRITE | G_PARAM_STATIC_STRINGS));
	g_object_class_install_property(o, P_BITRATE, g_param_spec_uint("bitrate", "Bitrate", "At least so many kbit/s; more where the size needs it",
		0, 2048000, 0, G_PARAM_READWRITE | G_PARAM_STATIC_STRINGS));
	g_object_class_install_property(o, P_TARGET, g_param_spec_uint("target-percentage", "Target", "Only for GNOME: not used",
		50, 100, 66, G_PARAM_READWRITE | G_PARAM_STATIC_STRINGS));
	gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(k), &enc_sink);
	gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(k), &enc_src);
	gst_element_class_set_static_metadata(GST_ELEMENT_CLASS(k), "VMable H.264 encoder", "Codec/Encoder/Video/Hardware", "The device's own video chip", "VMable");
	v->set_format = enc_set_format;
	v->handle_frame = enc_handle_frame;
	v->finish = enc_finish;
	v->stop = enc_stop;
}

static void vm_enc_init(VmEnc *e)
{
	e->fd = -1;
	e->control = 4;
}

/* ---------------------------------------------------------------- vapostproc */

typedef struct { GstBin parent; } VmPost;
typedef struct { GstBinClass parent; } VmPostClass;
GType vm_post_get_type(void);
G_DEFINE_TYPE(VmPost, vm_post, GST_TYPE_BIN)

static GstStaticPadTemplate post_sink = GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS, GST_STATIC_CAPS_ANY);
static GstStaticPadTemplate post_src = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS, GST_STATIC_CAPS("video/x-raw, format=NV12"));

static void vm_post_class_init(VmPostClass *k)
{
	gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(k), &post_sink);
	gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(k), &post_src);
	gst_element_class_set_static_metadata(GST_ELEMENT_CLASS(k), "VMable picture converter", "Filter/Converter/Video/Hardware", "To NV12, with the GPU", "VMable");
}

static void vm_post_init(VmPost *p)
{
	static const char *const names[] = { "glupload", "glcolorconvert", "gldownload", "capsfilter" };
	GstElement *all[G_N_ELEMENTS(names)], *last = NULL;
	for (guint i = 0; i < G_N_ELEMENTS(names); i++) {
		if (!(all[i] = gst_element_factory_make(names[i], NULL)))
			return;                 /* no pads: the pipeline cannot be made, and GNOME takes its next one */
		gst_bin_add(GST_BIN(p), all[i]);
		if (last && i < 3)
			gst_element_link(last, all[i]);
		last = all[i];
	}
	g_autoptr(GstCaps) caps = gst_caps_from_string("video/x-raw, format=NV12, colorimetry=bt709");
	g_object_set(all[3], "caps", caps, NULL);
	gst_element_link(all[2], all[3]);
	g_autoptr(GstPad) in = gst_element_get_static_pad(all[0], "sink"), out = gst_element_get_static_pad(all[3], "src");
	gst_element_add_pad(GST_ELEMENT(p), gst_ghost_pad_new("sink", in));
	gst_element_add_pad(GST_ELEMENT(p), gst_ghost_pad_new("src", out));
}

/* ---------------------------------------------------------------- h264parse */

typedef struct { GstBaseTransform parent; } VmParse;
typedef struct { GstBaseTransformClass parent; } VmParseClass;
GType vm_parse_get_type(void);
G_DEFINE_TYPE(VmParse, vm_parse, GST_TYPE_BASE_TRANSFORM)

static GstStaticPadTemplate parse_sink = GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS,
	GST_STATIC_CAPS("video/x-h264, stream-format=avc, alignment=au"));
static GstStaticPadTemplate parse_src = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS,
	GST_STATIC_CAPS("video/x-h264, stream-format=avc, alignment=au"));

static void vm_parse_class_init(VmParseClass *k)
{
	gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(k), &parse_sink);
	gst_element_class_add_static_pad_template(GST_ELEMENT_CLASS(k), &parse_src);
	gst_element_class_set_static_metadata(GST_ELEMENT_CLASS(k), "VMable stand-in for h264parse", "Generic", "Hands on what is already in order", "VMable");
	GST_BASE_TRANSFORM_CLASS(k)->passthrough_on_same_caps = TRUE;
}
static void vm_parse_init(VmParse *p) { gst_base_transform_set_passthrough(GST_BASE_TRANSFORM(p), TRUE); }

/* ---------------------------------------------------------------- the plug-in */

static gboolean start(GstPlugin *plugin)
{
	/* The real parser, should it be installed one day: then this is asked again, and ours is not needed. */
	gst_plugin_add_dependency_simple(plugin, NULL, PLUGINS, PARSERS, GST_PLUGIN_DEPENDENCY_FLAG_NONE);
	if (access(PLUGINS "/" PARSERS, F_OK))
		gst_element_register(plugin, "h264parse", GST_RANK_NONE, vm_parse_get_type());
	return gst_element_register(plugin, "vapostproc", GST_RANK_NONE, vm_post_get_type()) &&
		gst_element_register(plugin, "vah264enc", GST_RANK_NONE, vm_enc_get_type());
}

#define PACKAGE "vmable"
GST_PLUGIN_DEFINE(GST_VERSION_MAJOR, GST_VERSION_MINOR, vmable, "The device's video chip", start, "1.0", "MIT/X11", "VMable", "https://gstreamer.freedesktop.org")
