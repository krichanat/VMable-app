/*
 * Plug-in for OBS Studio: "Tablet hardware" as a video encoder. OBS on Linux knows the chips of PCs only, and x264 on the
 * processor is too slow for this screen: it lost most of the pictures. The chip is Android's, so the app runs it
 * (cpp/encoder.cpp); messages: vmable-encoder.h.
 */
#include <errno.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <obs-frontend-api.h>
#include <obs-module.h>
#include <util/config-file.h>
#include <util/dstr.h>
#include <util/platform.h>

#include "vmable-encoder.h"

OBS_DECLARE_MODULE()
MODULE_EXPORT const char *obs_module_name(void) { return "VMable encoder"; }
MODULE_EXPORT const char *obs_module_description(void) { return "Records with the device's own video chip"; }

#define SOCKET "/run/vmable/encoder"
#define say(level, format, ...) blog(level, "[vmable-encoder] " format, ##__VA_ARGS__)

struct packet {
	struct packet *next;
	int64_t time;
	size_t size;
	bool key;
	uint8_t data[];
};

struct encoder {
	obs_encoder_t *obs;
	int fd;
	uint32_t width, height;
	uint8_t *memory;
	size_t size;
	bool free[VE_SLOTS];
	bool ready;
	uint8_t *header;
	size_t header_size;
	struct packet *first, **last;   /* made, and not yet with OBS */
	struct packet *given;           /* OBS reads this one until it calls again */
	uint64_t frame_ns, longest_ns;
	uint32_t frames, late;          /* late: took longer than a picture lasts */
};

static bool put(int fd, const void *data, size_t size)
{
	for (const char *at = data; size;) {
		ssize_t n = send(fd, at, size, MSG_NOSIGNAL);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return false;
		at += n, size -= n;
	}
	return true;
}

static bool get(int fd, void *data, size_t size)
{
	for (char *at = data; size;) {
		ssize_t n = recv(fd, at, size, 0);
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return false;
		at += n, size -= n;
	}
	return true;
}

/* One message from the app. */
static bool hear(struct encoder *e)
{
	struct ve_head h;
	if (!get(e->fd, &h, sizeof h))
		return false;
	switch (h.type) {
	case VE_READY:
		e->ready = true;
		return true;
	case VE_FREE:
		if (h.value < VE_SLOTS)
			e->free[h.value] = true;
		return true;
	case VE_HEADER:
		bfree(e->header);
		e->header = bmalloc(h.value);
		e->header_size = h.value;
		return get(e->fd, e->header, h.value);
	case VE_PACKET: {
		struct ve_packet about;
		struct packet *p = bmalloc(sizeof *p + h.value);
		if (!get(e->fd, &about, sizeof about) || !get(e->fd, p->data, h.value)) {
			bfree(p);
			return false;
		}
		p->next = NULL, p->time = about.time, p->size = h.value, p->key = about.key;
		*e->last = p;
		e->last = &p->next;
		return true;
	}
	}
	return false;
}

/* Everything the app has said by now; if there is nothing, wait for it that long. */
static bool listen_to(struct encoder *e, int ms)
{
	struct pollfd p = { e->fd, POLLIN, 0 };
	int n;
	while ((n = poll(&p, 1, ms)) > 0) {
		if (!hear(e))
			return false;
		ms = 0;
	}
	return n == 0 || errno == EINTR;
}

static int free_slot(const struct encoder *e)
{
	for (int i = 0; i < VE_SLOTS; i++)
		if (e->free[i])
			return i;
	return -1;
}

static void destroy(void *data)
{
	struct encoder *e = data;
	if (e->frames)
		say(LOG_INFO, "%u pictures, %u late, the slowest took %.1f ms", e->frames, e->late, e->longest_ns / 1e6);
	if (e->fd >= 0)
		close(e->fd);
	if (e->memory)
		munmap(e->memory, e->size);
	for (struct packet *p = e->first, *next; p; p = next) {
		next = p->next;
		bfree(p);
	}
	bfree(e->given);
	bfree(e->header);
	bfree(e);
}

/* 0 in the settings: as many bits as this size and rate need to look good. */
static uint32_t bitrate_of(obs_data_t *settings, const struct ve_open *o)
{
	const uint64_t asked = obs_data_get_int(settings, "bitrate") * 1000;
	const uint64_t fine = (uint64_t)o->width * o->height * o->rate / o->scale / (o->hevc ? 15 : 10);
	return asked ? asked : fine < 4000000 ? 4000000 : fine > 60000000 ? 60000000 : fine;
}

static struct ve_open plan(struct encoder *e, obs_data_t *settings)
{
	const struct video_output_info *v = video_output_get_info(obs_encoder_video(e->obs));
	const char *mode = obs_data_get_string(settings, "rate_control");
	struct ve_open o = {
		.width = obs_encoder_get_width(e->obs), .height = obs_encoder_get_height(e->obs),
		.rate = v->fps_num, .scale = v->fps_den,
		.constant = strcmp(mode, "CBR") == 0,
		.keyframe = obs_data_get_int(settings, "keyint_sec"),
		.hevc = strcmp(obs_encoder_get_codec(e->obs), "hevc") == 0,
		.bt601 = v->colorspace == VIDEO_CS_601, .full = v->range == VIDEO_RANGE_FULL,
	};
	if (!o.keyframe)
		o.keyframe = 2;
	o.bitrate = bitrate_of(settings, &o);
	return o;
}

/*
 * OBS leaves its threads as important as any other program's, and loses pictures and sound whenever something else is busy. Its
 * picture and sound threads come first here, after Ubuntu's own (vmable-sound, gnome-shell).
 */
static void favour(void)
{
	os_dir_t *tasks = os_opendir("/proc/self/task");
	if (!tasks)
		return;
	for (struct os_dirent *t; (t = os_readdir(tasks));) {
		char path[64], name[32] = "";
		const int id = atoi(t->d_name);
		snprintf(path, sizeof path, "/proc/self/task/%d/comm", id);
		FILE *f = id > 0 ? fopen(path, "r") : NULL;
		if (!f)
			continue;
		if (!fgets(name, sizeof name, f))
			name[0] = 0;
		fclose(f);
		const bool sound = strstr(name, "audio") || strstr(name, "threaded-ml") /* PulseAudio's */;
		const bool picture = strstr(name, "libobs: gr") || strstr(name, "video") || strstr(name, "PipeWire") || strstr(name, "gdrv") /* OpenGL's */;
		if ((sound || picture) && getpriority(PRIO_PROCESS, id) > -12)
			setpriority(PRIO_PROCESS, id, sound ? -14 : -12);
	}
	os_closedir(tasks);
}

static void *create(obs_data_t *settings, obs_encoder_t *obs)
{
	favour();
	struct encoder *e = bzalloc(sizeof *e);
	e->obs = obs;
	e->last = &e->first;
	const struct ve_open o = plan(e, settings);
	e->frame_ns = 1000000000ull * o.scale / o.rate;
	e->width = o.width, e->height = o.height;
	e->size = (size_t)ve_bytes(o.width, o.height) * VE_SLOTS;
	for (int i = 0; i < VE_SLOTS; i++)
		e->free[i] = true;

	struct sockaddr_un a = { .sun_family = AF_UNIX, .sun_path = SOCKET };
	int memory = memfd_create("vmable-encoder", MFD_CLOEXEC);
	e->fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (memory < 0 || ftruncate(memory, e->size) || e->fd < 0 || connect(e->fd, (struct sockaddr *)&a, sizeof a))
		goto failed;
	void *at = mmap(NULL, e->size, PROT_READ | PROT_WRITE, MAP_SHARED, memory, 0);
	if (at == MAP_FAILED)
		goto failed;
	e->memory = at;
	struct timeval patience = { 5, 0 };
	setsockopt(e->fd, SOL_SOCKET, SO_RCVTIMEO, &patience, sizeof patience);

	struct { struct ve_head head; struct ve_open open; } m = { { VE_OPEN, 0 }, o };
	_Alignas(struct cmsghdr) char with[CMSG_SPACE(sizeof(int))] = { 0 };
	struct iovec iov = { &m, sizeof m };
	struct msghdr h = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = with, .msg_controllen = sizeof with };
	struct cmsghdr *c = CMSG_FIRSTHDR(&h);
	c->cmsg_level = SOL_SOCKET, c->cmsg_type = SCM_RIGHTS, c->cmsg_len = CMSG_LEN(sizeof(int));
	memcpy(CMSG_DATA(c), &memory, sizeof memory);
	if (sendmsg(e->fd, &h, MSG_NOSIGNAL) != sizeof m)
		goto failed;
	while (!e->ready)
		if (!hear(e))
			goto failed;
	close(memory);
	say(LOG_INFO, "%ux%u, %u/%u fps, %u kbit/s %s, %s", o.width, o.height, o.rate, o.scale, o.bitrate / 1000,
	    o.constant ? "constant" : "variable", o.hevc ? "H.265" : "H.264");
	return e;
failed:
	say(LOG_ERROR, "the device's encoder does not start: %s", strerror(errno));
	if (memory >= 0)
		close(memory);
	destroy(e);
	return NULL;
}

static bool work(void *data, struct encoder_frame *frame, struct encoder_packet *packet, bool *received)
{
	struct encoder *e = data;
	*received = false;
	if (!listen_to(e, 0))
		return false;
	int slot = free_slot(e);
	for (int i = 0; slot < 0 && i < 20; i++, slot = free_slot(e))
		if (!listen_to(e, 100))
			return false;
	if (slot < 0)
		return false;

	uint8_t *to = e->memory + (size_t)slot * ve_bytes(e->width, e->height);
	for (int plane = 0; plane < 2; plane++) {
		const uint8_t *from = frame->data[plane];
		const uint32_t lines = e->height >> plane;
		if (frame->linesize[plane] == e->width) {
			memcpy(to, from, (size_t)lines * e->width);
			to += (size_t)lines * e->width;
		} else for (uint32_t y = 0; y < lines; y++, to += e->width, from += frame->linesize[plane])
			memcpy(to, from, e->width);
	}
	e->free[slot] = false;
	struct { struct ve_head head; int64_t time; } m = { { VE_FRAME, slot }, frame->pts };
	if (!put(e->fd, &m, sizeof m) || !listen_to(e, 0))
		return false;

	struct packet *p = e->first;
	if (!p)
		return true;            /* the chip works on several at once: they come a little later */
	if (!(e->first = p->next))
		e->last = &e->first;
	bfree(e->given);
	e->given = p;
	packet->data = p->data;
	packet->size = p->size;
	packet->type = OBS_ENCODER_VIDEO;
	packet->pts = packet->dts = p->time;            /* no picture refers to a later one */
	packet->keyframe = p->key;
	*received = true;
	return true;
}

static bool encode(void *data, struct encoder_frame *frame, struct encoder_packet *packet, bool *received)
{
	struct encoder *e = data;
	const uint64_t start = os_gettime_ns();
	const bool good = work(data, frame, packet, received);
	const uint64_t took = os_gettime_ns() - start;
	e->frames++;
	if (took > e->frame_ns) {
		e->late++;
		if (e->late <= 5)
			say(LOG_INFO, "picture %u took %.1f ms", e->frames, took / 1e6);
	}
	if (took > e->longest_ns)
		e->longest_ns = took;
	return good;
}

static bool update(void *data, obs_data_t *settings)
{
	struct encoder *e = data;
	const struct ve_open o = plan(e, settings);
	struct ve_head h = { VE_BITRATE, o.bitrate };
	return put(e->fd, &h, sizeof h);
}

static bool extra_data(void *data, uint8_t **extra, size_t *size)
{
	struct encoder *e = data;
	*extra = e->header;
	*size = e->header_size;
	return e->header != NULL;
}

static void video_info(void *data, struct video_scale_info *info)
{
	info->format = VIDEO_FORMAT_NV12;
}

static void defaults(obs_data_t *settings)
{
	obs_data_set_default_string(settings, "rate_control", "VBR");
	obs_data_set_default_int(settings, "bitrate", 0);
	obs_data_set_default_int(settings, "keyint_sec", 2);
}

static obs_properties_t *properties(void *data)
{
	const bool thai = strncmp(obs_get_locale(), "th", 2) == 0;
	obs_properties_t *all = obs_properties_create();
	obs_property_t *p = obs_properties_add_list(all, "rate_control", thai ? "การควบคุมบิตเรต" : "Rate control",
		OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(p, "VBR", "VBR");
	obs_property_list_add_string(p, "CBR", "CBR");
	p = obs_properties_add_int(all, "bitrate", thai ? "บิตเรต (0 = อัตโนมัติ)" : "Bitrate (0 = automatic)", 0, 100000, 500);
	obs_property_int_set_suffix(p, " Kbps");
	p = obs_properties_add_int(all, "keyint_sec", thai ? "ระยะห่างคีย์เฟรม" : "Keyframe interval", 1, 20, 1);
	obs_property_int_set_suffix(p, " s");
	return all;
}

static const char *name_h264(void *data) { return "VMable hardware (H.264)"; }
static const char *name_hevc(void *data) { return "VMable hardware (H.265)"; }

/*
 * OBS's simple mode offers only encoders that it knows itself. So a profile that records in simple mode with x264, which is
 * how OBS starts out, moves to the advanced mode with this encoder and keeps its folder and format. Once: whoever goes back
 * to x264 afterwards means it. The assistant of the first start sets the simple mode again, so that start does not count.
 */
static void choose(void)
{
	config_t *profile = obs_frontend_get_profile_config(), *user = obs_frontend_get_user_config();
	if (!profile || config_get_bool(profile, "VMable", "EncoderChosen"))
		return;
	const char *mode = config_get_string(profile, "Output", "Mode"), *with = config_get_string(profile, "SimpleOutput", "RecEncoder");
	const char *quality = config_get_string(profile, "SimpleOutput", "RecQuality");
	const bool simple = !mode || strcmp(mode, "Simple") == 0;
	if (simple && (!with || strncmp(with, "x264", 4) == 0 || (quality && strcmp(quality, "Stream") == 0))) {
		const char *folder = config_get_string(profile, "SimpleOutput", "FilePath"), *format = config_get_string(profile, "SimpleOutput", "RecFormat2");
		if (folder)
			config_set_string(profile, "AdvOut", "RecFilePath", folder);
		if (format)
			config_set_string(profile, "AdvOut", "RecFormat2", format);
		config_set_string(profile, "AdvOut", "RecType", "Standard");
		config_set_string(profile, "AdvOut", "RecEncoder", "vmable_h264");
		config_set_string(profile, "AdvOut", "Encoder", "vmable_h264");
		config_set_string(profile, "Output", "Mode", "Advanced");
		/* for streaming: what the simple mode had */
		char *directory = obs_frontend_get_current_profile_path();
		struct dstr path = { 0 };
		dstr_printf(&path, "%s/streamEncoder.json", directory ? directory : "");
		if (directory && !os_file_exists(path.array)) {
			const int kbits = config_get_int(profile, "SimpleOutput", "VBitrate");
			obs_data_t *settings = obs_data_create();
			obs_data_set_string(settings, "rate_control", "CBR");
			obs_data_set_int(settings, "bitrate", kbits ? kbits : 6000);
			obs_data_save_json(settings, path.array);
			obs_data_release(settings);
		}
		dstr_free(&path);
		bfree(directory);
		say(LOG_INFO, "this profile records with the device's encoder now");
	}
	if (user && config_get_bool(user, "General", "FirstRun"))
		config_set_bool(profile, "VMable", "EncoderChosen", true);
	config_save_safe(profile, "tmp", NULL);
}

bool obs_module_load(void)
{
	if (access(SOCKET, F_OK)) {
		say(LOG_INFO, "not in VMable's desktop");
		return false;
	}
	struct obs_encoder_info info = {
		.id = "vmable_h264", .type = OBS_ENCODER_VIDEO, .codec = "h264", .get_name = name_h264,
		.create = create, .destroy = destroy, .encode = encode, .update = update,
		.get_defaults = defaults, .get_properties = properties, .get_extra_data = extra_data, .get_video_info = video_info,
		.caps = OBS_ENCODER_CAP_DYN_BITRATE,
	};
	obs_register_encoder(&info);
	info.id = "vmable_hevc", info.codec = "hevc", info.get_name = name_hevc;
	obs_register_encoder(&info);
	choose();
	return true;
}
