/*
 * The tablet's speaker and microphone as PipeWire devices. The VMable app plays and records them
 * with Android's AAudio; this program connects both sides (messages: vmable-sound.h).
 *
 * Android's sound hardware sets the pace. The app asks for more whenever its small buffer runs low,
 * and as this node is PipeWire's driver, the whole graph runs right then. So there is one clock:
 * nothing drifts, nothing has to be resampled, and nothing runs while nothing plays.
 *
 * GNOME's volume slider is Android's media volume: this side only passes it on, and shows what
 * Android says it is.
 */
#include <errno.h>
#include <math.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <pipewire/pipewire.h>
#include <spa/param/audio/format-utils.h>
#include <spa/param/props.h>
#include <spa/pod/dynamic.h>
#include <spa/utils/ringbuffer.h>

#include "vmable-sound.h"

#define RING 16384u     /* frames of the microphone, a power of two */

struct side {
	bool speaker;
	uint32_t channels;
	int fd;
	struct pw_stream *stream;
	struct spa_hook listener;
	struct spa_io_position *position;
	bool mute;
	/* microphone: from the app to PipeWire */
	struct spa_ringbuffer ring;
	uint32_t burst;         /* frames Android gives at once: 20 ms on some devices, two rounds of PipeWire */
	bool filling;           /* somebody else drives, and there is not yet enough to last until the next burst */
	struct spa_source *timer;
	bool ticking;           /* the timer runs the next round */
	uint64_t due;           /* when, ns */
	double level;           /* how much is in the ring on average */
	float samples[RING * VS_MIC_CHANNELS];
};

static struct pw_main_loop *main_loop;
static struct pw_loop *data_loop;
static struct side speaker = { .speaker = true, .channels = VS_SPEAKER_CHANNELS };
static struct side mic = { .channels = VS_MIC_CHANNELS };

static void tell(struct side *s, uint32_t type, uint32_t value)
{
	struct vs_head h = { type, value };
	send(s->fd, &h, sizeof h, MSG_NOSIGNAL | MSG_DONTWAIT);
}

/* ---------------------------------------------------------------- sound */

/* Runs PipeWire's graph once, now. On the data loop. */
static void cycle(struct side *s)
{
	if (s->position) {
		struct spa_io_clock *c = &s->position->clock;
		struct timespec t;
		clock_gettime(CLOCK_MONOTONIC, &t);
		c->nsec = SPA_TIMESPEC_TO_NSEC(&t);
		c->rate = c->target_rate;
		c->position += c->duration;
		c->duration = c->target_duration;
		c->delay = 0;
		c->rate_diff = 1.0;
		c->next_nsec = c->nsec + c->duration * SPA_NSEC_PER_SEC / VS_RATE;
	}
	pw_stream_trigger_process(s->stream);
}

/* PipeWire has a buffer for the speaker. */
static void play(void *data)
{
	struct side *s = data;
	struct pw_buffer *b = pw_stream_dequeue_buffer(s->stream);
	if (!b)
		return;
	struct spa_data *d = &b->buffer->datas[0];
	uint32_t offset = SPA_MIN(d->chunk->offset, d->maxsize);
	uint32_t frames = SPA_MIN(d->chunk->size, d->maxsize - offset) / (s->channels * sizeof(float));
	frames = SPA_MIN(frames, VS_MAX_FRAMES);
	struct vs_head h = { VS_SAMPLES, frames };
	struct iovec iov[2] = { { &h, sizeof h }, { SPA_PTROFF(d->data, offset, void), frames * s->channels * sizeof(float) } };
	struct msghdr m = { .msg_iov = iov, .msg_iovlen = 2 };
	sendmsg(s->fd, &m, MSG_NOSIGNAL | MSG_DONTWAIT);
	pw_stream_queue_buffer(s->stream, b);
}

/* PipeWire wants a buffer from the microphone. */
static void record(void *data)
{
	struct side *s = data;
	struct pw_buffer *b = pw_stream_dequeue_buffer(s->stream);
	if (!b)
		return;
	struct spa_data *d = &b->buffer->datas[0];
	const uint32_t frame = s->channels * sizeof(float);
	uint32_t want = d->maxsize / frame, at;
	if (b->requested)
		want = SPA_MIN(want, b->requested);
	int32_t have = spa_ringbuffer_get_read_index(&s->ring, &at);
	if (!pw_stream_is_driving(s->stream)) {                 /* the speaker, most likely: its rounds and our bursts do not fall together */
		const int32_t cushion = want + s->burst;
		if (have > 2 * cushion + (int32_t)want) {       /* fell behind: catch up */
			at += have - cushion;
			have = cushion;
		}
		s->filling = have < (s->filling ? cushion : (int32_t)want);
		if (s->filling)
			have = 0;
	}
	uint32_t got = SPA_CLAMP(have, 0, (int32_t)want);
	spa_ringbuffer_read_data(&s->ring, s->samples, sizeof s->samples, (at % RING) * frame, d->data, got * frame);
	spa_ringbuffer_read_update(&s->ring, at + got);
	memset(SPA_PTROFF(d->data, got * frame, void), 0, (want - got) * frame);
	d->chunk->offset = 0;
	d->chunk->stride = frame;
	d->chunk->size = want * frame;
	pw_stream_queue_buffer(s->stream, b);
}

/*
 * The microphone drives. Its sound comes in bursts, but programs that take an echo out of it (browsers in a call) compare it
 * with what the speaker plays, and lose their way when it comes unevenly: the voice then sounds as if under water. So the
 * rounds run by a timer of their own, evenly. Its pace follows how full the ring is on average, by 1 % at most.
 */
static void next_round(void *data, uint64_t expirations)
{
	struct side *s = data;
	uint32_t at;
	int32_t have = spa_ringbuffer_get_read_index(&s->ring, &at);
	const bool started = !s->ticking;
	s->ticking = false;
	if (!pw_stream_is_driving(s->stream) || !s->position)
		return;
	const int32_t round = s->position->clock.target_duration;
	/* halfway between two bursts there is this much, if there is always enough for a round */
	const int32_t aim = round + s->burst / 2 + s->burst / 4;
	if (round <= 0 || have < (started ? round + (int32_t)s->burst / 4 : round))
		return;                 /* the next burst starts it again */

	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	const uint64_t now = SPA_TIMESPEC_TO_NSEC(&t);
	if (started || now > s->due + 100 * SPA_NSEC_PER_MSEC)
		s->due = now, s->level = aim;
	cycle(s);
	s->level += (have - s->level) * 0.02;
	if (have > 4 * (int32_t)s->burst + 4 * round) {         /* something held us up for long: rather lose a moment than lag behind */
		spa_ringbuffer_read_update(&s->ring, at + have - aim);
		s->level = aim;
	}
	const double pace = 1 - SPA_CLAMPD((s->level - aim) / VS_RATE, -0.01, 0.01);
	s->due += round * SPA_NSEC_PER_SEC / VS_RATE * pace;
	const uint64_t next = SPA_MAX(s->due, now + SPA_NSEC_PER_MSEC);
	t = (struct timespec){ next / SPA_NSEC_PER_SEC, next % SPA_NSEC_PER_SEC };
	s->ticking = pw_loop_update_timer(data_loop, s->timer, &t, NULL, true) >= 0;
}

/* ---------------------------------------------------------------- volume */

/* Shows a volume in Ubuntu without applying it to the samples: Android does that. */
static void show_volume(struct side *s, const float *volumes, uint32_t n)
{
	float full[SPA_AUDIO_MAX_CHANNELS];
	uint8_t buf[2048];
	struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof buf);
	struct spa_pod_frame f;

	for (uint32_t i = 0; i < n; i++)
		full[i] = 1.0f;
	spa_pod_builder_push_object(&b, &f, SPA_TYPE_OBJECT_Props, SPA_PARAM_Props);
	spa_pod_builder_add(&b,
		SPA_PROP_mute, SPA_POD_Bool(s->mute),
		SPA_PROP_softMute, SPA_POD_Bool(s->mute),
		SPA_PROP_channelVolumes, SPA_POD_Array(sizeof(float), SPA_TYPE_Float, n, volumes),
		SPA_PROP_softVolumes, SPA_POD_Array(sizeof(float), SPA_TYPE_Float, n, full), 0);
	pw_stream_set_param(s->stream, SPA_PARAM_Props, spa_pod_builder_pop(&b, &f));
}

/* Somebody in Ubuntu moved the slider. PipeWire's volumes are linear; sliders show the cube root. */
static void param_changed(void *data, uint32_t id, const struct spa_pod *param)
{
	struct side *s = data;
	struct spa_pod_prop *p;
	float v[SPA_AUDIO_MAX_CHANNELS];
	uint32_t n = 0;
	bool mute = s->mute;

	if (id != SPA_PARAM_Props || !param)
		return;
	SPA_POD_OBJECT_FOREACH((struct spa_pod_object *)param, p) {
		if (p->key == SPA_PROP_channelVolumes)
			n = spa_pod_copy_array(&p->value, SPA_TYPE_Float, v, SPA_N_ELEMENTS(v));
		else if (p->key == SPA_PROP_mute)
			spa_pod_get_bool(&p->value, &mute);
	}
	if (n == 0 && mute == s->mute)
		return;
	s->mute = mute;
	if (n == 0) {
		const struct pw_stream_control *c = pw_stream_get_control(s->stream, SPA_PROP_channelVolumes);
		if (!c || !c->n_values)
			return;
		n = c->n_values;
		memcpy(v, c->values, n * sizeof *v);
	} else {
		float top = 0;
		for (uint32_t i = 0; i < n; i++)
			top = fmaxf(top, v[i]);
		tell(s, VS_VOLUME, (uint32_t)lroundf(fminf(cbrtf(top), 1.0f) * 65536));
	}
	show_volume(s, v, n);
}

/* Android's volume changed: the tablet's buttons, or a headset's. On the main loop. */
static int volume_from_android(struct spa_loop *loop, bool async, uint32_t seq, const void *data, size_t size, void *user)
{
	float slider = *(const uint32_t *)data / 65536.0f, v[VS_SPEAKER_CHANNELS];
	for (int i = 0; i < VS_SPEAKER_CHANNELS; i++)
		v[i] = slider * slider * slider;
	show_volume(user, v, VS_SPEAKER_CHANNELS);
	return 0;
}

/* ---------------------------------------------------------------- the app's side */

static int quit(struct spa_loop *loop, bool async, uint32_t seq, const void *data, size_t size, void *user)
{
	pw_main_loop_quit(main_loop);
	return 0;
}

/* A message from the app. On the data loop. */
static void from_app(void *data, int fd, uint32_t mask)
{
	static __thread uint8_t buf[sizeof(struct vs_head) + VS_MAX_FRAMES * 2 * sizeof(float)];
	struct side *s = data;
	struct vs_head *h = (struct vs_head *)buf;
	ssize_t n;

	while ((n = recv(fd, buf, sizeof buf, MSG_DONTWAIT)) >= (ssize_t)sizeof *h) {
		switch (h->type) {
		case VS_NEED:
			if (pw_stream_is_driving(s->stream))
				cycle(s);
			break;
		case VS_VOLUME:
			pw_loop_invoke(pw_main_loop_get_loop(main_loop), volume_from_android, 0, &h->value, sizeof h->value, false, s);
			break;
		case VS_SAMPLES: {
			const uint32_t frame = s->channels * sizeof(float);
			uint32_t frames = SPA_MIN(h->value, (n - sizeof *h) / frame), at;
			int32_t have = spa_ringbuffer_get_write_index(&s->ring, &at);
			if (have < 0 || have + frames > RING)
				break;          /* nobody reads: drop it */
			spa_ringbuffer_write_data(&s->ring, s->samples, sizeof s->samples, (at % RING) * frame, h + 1, frames * frame);
			spa_ringbuffer_write_update(&s->ring, at + frames);
			s->burst = SPA_MAX(s->burst, frames);
			if (!s->ticking)
				next_round(s, 0);
			break;
		}
		}
	}
	if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR) || (mask & (SPA_IO_ERR | SPA_IO_HUP)))
		pw_loop_invoke(pw_main_loop_get_loop(main_loop), quit, 0, NULL, 0, false, NULL);
}

static int join(struct side *s, const char *path)
{
	struct sockaddr_un a = { .sun_family = AF_UNIX };
	snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
	s->fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
	if (s->fd < 0 || connect(s->fd, (struct sockaddr *)&a, sizeof a) < 0) {
		fprintf(stderr, "%s: %s\n", path, strerror(errno));
		return -1;
	}
	tell(s, s->speaker ? VS_SPEAKER : VS_MIC, 0);
	return 0;
}

/* ---------------------------------------------------------------- who listens */

/*
 * Android treats the microphone differently for a call and for a recording, as its apps say which it is. Here programs do
 * not say, except for those that record: OBS and the like call themselves "Production". Everything else gets the sound for
 * calls: without the echo of the speaker, and as loud as a voice should be.
 */
static struct pw_registry *registry;
static struct spa_hook registry_listener;
static struct { uint32_t id; bool records; } listening[64];
static unsigned listeners;
static bool call = true;

static void look_who_listens(void)
{
	unsigned records = 0;
	for (unsigned i = 0; i < listeners; i++)
		records += listening[i].records;
	const bool now = listeners ? records < listeners : call;
	if (now != call)
		tell(&mic, VS_CALL, call = now);
}

static void appeared(void *data, uint32_t id, uint32_t permissions, const char *type, uint32_t version, const struct spa_dict *props)
{
	if (!props || strcmp(type, PW_TYPE_INTERFACE_Node) || listeners == SPA_N_ELEMENTS(listening))
		return;
	const char *class = spa_dict_lookup(props, PW_KEY_MEDIA_CLASS), *role = spa_dict_lookup(props, PW_KEY_MEDIA_ROLE);
	const char *name = spa_dict_lookup(props, PW_KEY_NODE_NAME);
	if (!class || strcmp(class, "Stream/Input/Audio"))
		return;
	if (name && strstr(name, "VolumeControl"))      /* GNOME's settings, showing how loud it is */
		return;
	listening[listeners].id = id;
	listening[listeners++].records = role && (!strcmp(role, "Production") || !strcmp(role, "Music"));
	look_who_listens();
}

static void disappeared(void *data, uint32_t id)
{
	for (unsigned i = 0; i < listeners; i++)
		if (listening[i].id == id) {
			listening[i] = listening[--listeners];
			look_who_listens();
			return;
		}
}

static const struct pw_registry_events registry_events = {
	PW_VERSION_REGISTRY_EVENTS,
	.global = appeared,
	.global_remove = disappeared,
};

/* ---------------------------------------------------------------- PipeWire's side */

static void state_changed(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error)
{
	struct side *s = data;
	fprintf(stderr, "%s: %s%s%s\n", s->speaker ? "speaker" : "microphone", pw_stream_state_as_string(state), error ? ": " : "", error ? error : "");
	if (state == PW_STREAM_STATE_STREAMING) {
		spa_ringbuffer_init(&s->ring);
		s->filling = true;
		tell(s, VS_START, 0);
	} else if (old == PW_STREAM_STATE_STREAMING) {
		tell(s, VS_STOP, 0);
	}
	if (state == PW_STREAM_STATE_ERROR || state == PW_STREAM_STATE_UNCONNECTED)
		pw_main_loop_quit(main_loop);
}

static void io_changed(void *data, uint32_t id, void *area, uint32_t size)
{
	if (id == SPA_IO_Position)
		((struct side *)data)->position = area;
}

static const struct pw_stream_events speaker_events = {
	PW_VERSION_STREAM_EVENTS,
	.state_changed = state_changed,
	.io_changed = io_changed,
	.param_changed = param_changed,
	.process = play,
};
static const struct pw_stream_events mic_events = {
	PW_VERSION_STREAM_EVENTS,
	.state_changed = state_changed,
	.io_changed = io_changed,
	.process = record,
};

static int offer(struct side *s, struct pw_core *core)
{
	const char *device = getenv("VMABLE_DEVICE");	/* "Phone" or "Tablet", from the app */
	struct pw_properties *p = pw_properties_new(
		PW_KEY_MEDIA_TYPE, "Audio",
		PW_KEY_MEDIA_CLASS, s->speaker ? "Audio/Sink" : "Audio/Source",
		PW_KEY_NODE_NAME, s->speaker ? "tablet_speaker" : "tablet_microphone",
		PW_KEY_NODE_DESCRIPTION, device && *device ? device : "Tablet",
		PW_KEY_NODE_LATENCY, "512/48000",
		PW_KEY_NODE_LOOP_NAME, data_loop->name,
		PW_KEY_PRIORITY_SESSION, "1000",
		PW_KEY_PRIORITY_DRIVER, s->speaker ? "2000" : "1900",
		PW_KEY_DEVICE_ICON_NAME, s->speaker ? "audio-speakers" : "audio-input-microphone",
		"state.restore-props", "false",         /* or WirePlumber starts with its own idea of the volume */
		NULL);
	struct spa_audio_info_raw info = { .format = SPA_AUDIO_FORMAT_F32, .rate = VS_RATE, .channels = s->channels };
	info.position[0] = s->speaker ? SPA_AUDIO_CHANNEL_FL : SPA_AUDIO_CHANNEL_MONO;
	info.position[1] = SPA_AUDIO_CHANNEL_FR;
	uint8_t buf[1024];
	struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof buf);
	const struct spa_pod *params[1] = { spa_format_audio_raw_build(&b, SPA_PARAM_EnumFormat, &info) };

	s->stream = pw_stream_new(core, "VMable", p);
	if (!s->stream)
		return -1;
	pw_stream_add_listener(s->stream, &s->listener, s->speaker ? &speaker_events : &mic_events, s);
	int r = pw_stream_connect(s->stream, s->speaker ? PW_DIRECTION_INPUT : PW_DIRECTION_OUTPUT, PW_ID_ANY,
		PW_STREAM_FLAG_MAP_BUFFERS | PW_STREAM_FLAG_RT_PROCESS | PW_STREAM_FLAG_DRIVER, params, 1);
	if (r < 0)
		return -1;
	if (!s->speaker && !(s->timer = pw_loop_add_timer(data_loop, next_round, s)))
		return -1;
	/* only now: the first message may already need the stream */
	return pw_loop_add_io(data_loop, s->fd, SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP, true, from_app, s) ? 0 : -1;
}

static void on_signal(void *data, int number)
{
	pw_main_loop_quit(main_loop);
}

int main(int argc, char **argv)
{
	const char *path = argc > 1 ? argv[1] : "/run/vmable/sound";

	setpriority(PRIO_PROCESS, 0, -16);      /* as the app's end: a busy processor must not be heard. The threads get it too */
	pw_init(NULL, NULL);
	if (join(&speaker, path) || join(&mic, path))
		return 1;
	main_loop = pw_main_loop_new(NULL);
	struct pw_loop *loop = pw_main_loop_get_loop(main_loop);
	pw_loop_add_signal(loop, SIGINT, on_signal, NULL);
	pw_loop_add_signal(loop, SIGTERM, on_signal, NULL);
	struct pw_context *context = pw_context_new(loop, NULL, 0);
	data_loop = pw_context_acquire_loop(context, NULL);

	struct pw_core *core = NULL;
	for (int i = 0; i < 100 && !(core = pw_context_connect(context, NULL, 0)); i++)
		usleep(50 * 1000);      /* pipewire starts at the same time as this */
	if (!core || offer(&speaker, core) || offer(&mic, core)) {
		fprintf(stderr, "PipeWire: %s\n", strerror(errno));
		return 1;
	}
	registry = pw_core_get_registry(core, PW_VERSION_REGISTRY, 0);
	pw_registry_add_listener(registry, &registry_listener, &registry_events, NULL);
	pw_main_loop_run(main_loop);
	return 0;           /* the kernel closes everything */
}
