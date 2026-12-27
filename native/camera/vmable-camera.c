/*
 * The tablet's cameras as PipeWire devices, the way programs find them today: GNOME's Camera, Chrome and OBS through the
 * desktop portal. The VMable app takes the pictures with Android's camera; this program connects both sides (messages:
 * vmable-camera.h).
 *
 * The camera sets the pace: this node is PipeWire's driver, and the graph runs when a picture is there. The app writes it
 * straight into the buffer that the program reads. While nobody looks the camera is off.
 *
 * GNOME's Camera always takes 16:9 when a camera has it, so for another shape the cameras are offered anew, with only that. It
 * goes to the first camera in its list when the one it shows disappears; the order in which they come and go here (see
 * reshape) makes that the same camera in its new shape.
 */
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <pipewire/pipewire.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/dynamic.h>

#include "vmable-camera.h"

#define RATE 30
#define ROUND_NS (250 * SPA_NSEC_PER_MSEC)      /* a round of the graph that takes longer will not end any more */
#define SETTLE_MS 400           /* until programs have heard of a new camera */

struct camera {
	int fd;
	uint32_t number;
	struct spa_source *source;
	struct vc_about about;
	uint32_t sizes;
	char name[48];
	struct pw_stream *stream;
	struct spa_hook listener;
	uint32_t width, height;
	struct pw_buffer *buffers[VC_BUFFERS];  /* by their numbers */
	uint64_t pictures;
	bool runs, more;                /* a round of the graph; another one is to follow */
	uint64_t since;
	uint32_t late;
};

static struct pw_main_loop *main_loop;
static struct pw_core *core;
static const char *path = "/run/vmable/camera";
static struct camera *all[VC_CAMERAS], *next;   /* next: takes the place of the one with its number, and then of all */
static uint32_t shape = VC_16_9;
static struct spa_source *settled;

static void reshape(struct camera *c, uint32_t to);

static void tell(struct camera *c, uint32_t type, uint32_t value, int fd)
{
	struct vc_head h = { type, value };
	struct iovec iov = { &h, sizeof h };
	union { struct cmsghdr head; char space[CMSG_SPACE(sizeof fd)]; } with = { .head = { CMSG_LEN(sizeof fd), SOL_SOCKET, SCM_RIGHTS } };
	struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1 };

	if (fd >= 0) {
		memcpy(CMSG_DATA(&with.head), &fd, sizeof fd);
		m.msg_control = &with;
		m.msg_controllen = sizeof with;
	}
	sendmsg(c->fd, &m, MSG_NOSIGNAL);
}

static int number_of(struct camera *c, struct pw_buffer *b)
{
	for (int i = 0; i < VC_BUFFERS; i++)
		if (c->buffers[i] == b)
			return i;
	return -1;
}

/* Buffers that nobody reads any more go back to the app. */
static void give_back(void *data)
{
	struct camera *c = data;
	struct pw_buffer *b;

	while ((b = pw_stream_dequeue_buffer(c->stream)))
		tell(c, VC_FREE, number_of(c, b), -1);
}

static void show(struct camera *c, uint32_t number, const struct vc_picture *p)
{
	struct pw_buffer *b = number < VC_BUFFERS ? c->buffers[number] : NULL;
	struct spa_meta_header *h;
	struct spa_meta_videotransform *t;

	if (!b)
		return;                 /* it went away in the meantime */
	b->buffer->datas[0].chunk->offset = 0;
	b->buffer->datas[0].chunk->size = vc_bytes(c->width, c->height);
	b->buffer->datas[0].chunk->stride = c->width;
	if ((h = spa_buffer_find_meta_data(b->buffer, SPA_META_Header, sizeof *h))) {
		h->pts = p->time;
		h->flags = 0;
		h->seq = c->pictures;
		h->dts_offset = 0;
	}
	if ((t = spa_buffer_find_meta_data(b->buffer, SPA_META_VideoTransform, sizeof *t)))
		t->transform = p->turn & 3;     /* SPA_META_TRANSFORMATION_None, _90, _180, _270 */
	c->pictures++;
	pw_stream_queue_buffer(c->stream, b);
}

static uint64_t nanos(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return SPA_TIMESPEC_TO_NSEC(&t);
}

/*
 * Lets the graph run, but never while it still does: both sides hand their buffers to each other in one place of shared memory,
 * and if this one writes there while the program does, a buffer is lost for good. After six of them there is no picture any more.
 */
static void run(struct camera *c)
{
	uint64_t now = nanos();

	if (c->runs && now - c->since < ROUND_NS) {
		c->more = true;
		c->late++;
		return;
	}
	c->runs = true;
	c->more = false;
	c->since = now;
	if (pw_stream_trigger_process(c->stream) < 0)
		c->runs = false;
}

static void ran(void *data)
{
	struct camera *c = data;

	c->runs = false;
	give_back(c);
	if (c->more)
		run(c);
}

static void from_app(void *data, int fd, uint32_t mask)
{
	struct camera *c = data;
	struct { struct vc_head head; struct vc_picture picture; } m;
	ssize_t n;

	while ((n = recv(fd, &m, sizeof m, MSG_DONTWAIT)) > 0) {
		if (m.head.type == VC_RESHAPE) {
			reshape(c, m.head.value);
			continue;
		}
		if (m.head.type == VC_PICTURE && n == sizeof m)
			show(c, m.head.value, &m.picture);
		run(c);                 /* for a missed one too: only a running graph gives buffers back */
		give_back(c);
	}
	if (n == 0 || (errno != EAGAIN && errno != EINTR))
		pw_main_loop_quit(main_loop);
}

/* ---------------------------------------------------------------- PipeWire's side */

static void state_changed(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error)
{
	struct camera *c = data;
	fprintf(stderr, "%s: %s%s%s\n", c->name, pw_stream_state_as_string(state), error ? ": " : "", error ? error : "");
	if (state == PW_STREAM_STATE_STREAMING) {
		c->runs = c->more = false;
		give_back(c);
		tell(c, VC_START, c->width << 16 | c->height, -1);
	} else if (old == PW_STREAM_STATE_STREAMING) {
		tell(c, VC_STOP, 0, -1);
		fprintf(stderr, "%s: %llu pictures, %u had to wait for the graph\n", c->name, (unsigned long long)c->pictures, c->late);
	}
	if (state == PW_STREAM_STATE_ERROR || state == PW_STREAM_STATE_UNCONNECTED)
		pw_main_loop_quit(main_loop);
}

static void param_changed(void *data, uint32_t id, const struct spa_pod *param)
{
	struct camera *c = data;
	struct spa_video_info_raw info = { 0 };
	uint8_t space[1024];
	struct spa_pod_builder b = SPA_POD_BUILDER_INIT(space, sizeof space);

	if (id != SPA_PARAM_Format || !param || spa_format_video_raw_parse(param, &info) < 0)
		return;
	c->width = info.size.width;
	c->height = info.size.height;
	const struct spa_pod *params[] = {
		spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
			SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(6, 3, VC_BUFFERS),
			SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
			SPA_PARAM_BUFFERS_size, SPA_POD_Int(vc_bytes(c->width, c->height)),
			SPA_PARAM_BUFFERS_stride, SPA_POD_Int(c->width),
			SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int(1 << SPA_DATA_MemFd)),
		spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
			SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header),
			SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_header))),
		spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
			SPA_PARAM_META_type, SPA_POD_Id(SPA_META_VideoTransform),
			SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_videotransform))),
	};
	pw_stream_update_params(c->stream, params, SPA_N_ELEMENTS(params));
}

static void add_buffer(void *data, struct pw_buffer *b)
{
	struct camera *c = data;
	struct spa_data *d = &b->buffer->datas[0];
	uint32_t size = vc_bytes(c->width, c->height);
	int number = number_of(c, NULL), fd = memfd_create("camera", MFD_CLOEXEC | MFD_ALLOW_SEALING);

	if (number < 0 || fd < 0 || ftruncate(fd, size)) {
		fprintf(stderr, "a buffer of %u bytes: %s\n", size, strerror(errno));
		if (fd >= 0)
			close(fd);
		d->type = SPA_ID_INVALID;
		return;
	}
	fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL);      /* or a program could end the app by making it shorter */
	d->type = SPA_DATA_MemFd;
	d->flags = SPA_DATA_FLAG_READABLE | SPA_DATA_FLAG_MAPPABLE;
	d->fd = fd;
	d->mapoffset = 0;
	d->maxsize = size;
	d->data = NULL;
	c->buffers[number] = b;
	tell(c, VC_BUFFER, number, fd);
}

static void remove_buffer(void *data, struct pw_buffer *b)
{
	struct camera *c = data;
	int number = number_of(c, b);

	if (number < 0)
		return;
	c->buffers[number] = NULL;
	tell(c, VC_GONE, number, -1);
	close(b->buffer->datas[0].fd);
}

static const struct pw_stream_events events = {
	PW_VERSION_STREAM_EVENTS,
	.state_changed = state_changed,
	.param_changed = param_changed,
	.add_buffer = add_buffer,
	.remove_buffer = remove_buffer,
	.process = give_back,
	.trigger_done = ran,
};

static bool has(struct camera *c, uint32_t s)
{
	for (uint32_t i = 0; i < c->sizes; i++)
		if (c->about.size[i].shape == s)
			return true;
	return false;
}

static int offer(struct camera *c)
{
	const char *where = c->about.front ? "front" : "back";
	const char *side = c->about.front ? "Front camera" : "Back camera";
	bool main_one = c->about.lens == VC_MAIN;

	if (main_one)
		snprintf(c->name, sizeof c->name, "%s", side);
	else
		snprintf(c->name, sizeof c->name, "%s, %s (%u mm)", side, c->about.lens == VC_WIDE ? "wide" : "telephoto", c->about.mm);
	struct pw_properties *p = pw_properties_new(
		PW_KEY_MEDIA_TYPE, "Video",
		PW_KEY_MEDIA_CLASS, "Video/Source",
		PW_KEY_MEDIA_ROLE, "Camera",
		PW_KEY_NODE_DESCRIPTION, c->name,
		PW_KEY_NODE_NICK, c->name,
		PW_KEY_PRIORITY_SESSION, !main_one ? "900" : c->about.front ? "1100" : "1000",  /* calls want the front one */
		PW_KEY_DEVICE_ICON_NAME, "camera-web",
		"api.libcamera.location", where,        /* GNOME's Camera shows a front one like a mirror */
		NULL);
	uint8_t space[4096];
	struct spa_pod_builder b = SPA_POD_BUILDER_INIT(space, sizeof space);
	const struct spa_pod *formats[VC_SIZES];

	if (main_one)
		pw_properties_setf(p, PW_KEY_NODE_NAME, "tablet_camera_%s", where);
	else
		pw_properties_setf(p, PW_KEY_NODE_NAME, "tablet_camera_%s_%u", where, c->number);
	uint32_t n = 0, now = has(c, shape) ? shape : VC_16_9;
	for (uint32_t i = 0; i < c->sizes; i++) {
		uint32_t s = c->about.size[i].shape;
		if (s != now && !(now == VC_16_9 && s == VC_4_3))
			continue;
		struct spa_video_info_raw v = { .format = SPA_VIDEO_FORMAT_NV12, .framerate = SPA_FRACTION(RATE, 1),
			.size = SPA_RECTANGLE(c->about.size[i].width, c->about.size[i].height),
			.color_range = SPA_VIDEO_COLOR_RANGE_16_235, .color_matrix = SPA_VIDEO_COLOR_MATRIX_BT601,
			.transfer_function = SPA_VIDEO_TRANSFER_BT709, .color_primaries = SPA_VIDEO_COLOR_PRIMARIES_BT709 };
		formats[n++] = spa_format_video_raw_build(&b, SPA_PARAM_EnumFormat, &v);
	}
	c->stream = pw_stream_new(core, "VMable camera", p);
	if (!c->stream)
		return -1;
	pw_stream_add_listener(c->stream, &c->listener, &events, c);
	if (pw_stream_connect(c->stream, PW_DIRECTION_OUTPUT, PW_ID_ANY, PW_STREAM_FLAG_DRIVER | PW_STREAM_FLAG_ALLOC_BUFFERS, formats, n) < 0)
		return -1;
	c->source = pw_loop_add_io(pw_main_loop_get_loop(main_loop), c->fd, SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP, false, from_app, c);
	return c->source ? 0 : -1;
}

/* ---------------------------------------------------------------- the app's side */

/* The camera with this number, or NULL if there are no more. */
static struct camera *find(uint32_t number)
{
	struct camera *c = calloc(1, sizeof *c);
	struct sockaddr_un a = { .sun_family = AF_UNIX };
	struct { struct vc_head head; struct vc_about about; } m;

	c->number = number;
	snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
	c->fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
	if (c->fd >= 0 && !connect(c->fd, (struct sockaddr *)&a, sizeof a)) {
		tell(c, VC_CAMERA, number, -1);
		if (recv(c->fd, &m, sizeof m, 0) == sizeof m && m.head.type == VC_ABOUT && m.head.value) {
			c->about = m.about;
			c->sizes = SPA_MIN(m.head.value, VC_SIZES);
			return c;
		}
	}
	close(c->fd);
	free(c);
	return NULL;
}

static struct camera *again(uint32_t number)
{
	struct camera *c = find(number);

	if (c && offer(c) == 0)
		return c;
	fprintf(stderr, "camera %u does not come back\n", number);
	pw_main_loop_quit(main_loop);
	return NULL;
}

static void end(struct camera *c)
{
	if (c->source)
		pw_loop_destroy_source(pw_main_loop_get_loop(main_loop), c->source);
	if (c->stream) {
		int fds[VC_BUFFERS];
		for (int i = 0; i < VC_BUFFERS; i++)
			fds[i] = c->buffers[i] ? c->buffers[i]->buffer->datas[0].fd : -1;
		spa_hook_remove(&c->listener);          /* that it ends is no reason to quit */
		pw_stream_destroy(c->stream);
		for (int i = 0; i < VC_BUFFERS; i++)
			if (fds[i] >= 0)
				close(fds[i]);
	}
	close(c->fd);
	free(c);
}

/* First the camera in use comes again, then the others go, then it goes itself, and then the others come. */
static void reshape(struct camera *c, uint32_t to)
{
	struct timespec wait = { .tv_nsec = SETTLE_MS * SPA_NSEC_PER_MSEC };

	if (to >= VC_SHAPES || to == shape || next)
		return;
	shape = to;
	if ((next = again(c->number)))
		pw_loop_update_timer(pw_main_loop_get_loop(main_loop), settled, &wait, NULL, false);
}

static void on_settled(void *data, uint64_t expirations)
{
	uint32_t n = 0;

	while (n < VC_CAMERAS && all[n]) {
		if (n != next->number)
			end(all[n]);
		n++;
	}
	end(all[next->number]);
	all[next->number] = next;
	for (uint32_t i = 0; i < n; i++)
		if (i != next->number)
			all[i] = again(i);
	next = NULL;
}

static void on_signal(void *data, int number)
{
	pw_main_loop_quit(main_loop);
}

int main(int argc, char **argv)
{
	uint32_t n = 0;

	if (argc > 1)
		path = argv[1];
	while (n < SPA_N_ELEMENTS(all) && (all[n] = find(n)))
		n++;
	fprintf(stderr, "%u cameras\n", n);
	if (n == 0)
		return 0;
	pw_init(NULL, NULL);
	main_loop = pw_main_loop_new(NULL);
	struct pw_loop *loop = pw_main_loop_get_loop(main_loop);
	pw_loop_add_signal(loop, SIGINT, on_signal, NULL);
	pw_loop_add_signal(loop, SIGTERM, on_signal, NULL);
	struct pw_context *context = pw_context_new(loop, NULL, 0);

	settled = pw_loop_add_timer(loop, on_settled, NULL);
	for (int i = 0; i < 100 && !(core = pw_context_connect(context, NULL, 0)); i++)
		usleep(50 * 1000);      /* pipewire starts at the same time as this */
	for (uint32_t i = 0; i < n; i++) {
		if (!core || offer(all[i])) {
			fprintf(stderr, "PipeWire: %s\n", strerror(errno));
			return 1;
		}
	}
	pw_main_loop_run(main_loop);
	return 0;                       /* the kernel closes everything */
}
