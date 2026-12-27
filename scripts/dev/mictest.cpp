// mictest PRESET MODE(0 none, 12 low latency) SECONDS PLAY(0/1) [USAGE]: how Android's microphone sounds with this preset.
// Prints the level in each band and keeps nothing. PLAY: a soft noise from the speaker meanwhile, to see how much of it comes back.
#include <aaudio/AAudio.h>
#include <unistd.h>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <vector>
static float in[48000 * 12]; static std::atomic<int> n{0};
static aaudio_data_callback_result_t rec(AAudioStream *, void *, void *d, int32_t f) { for (int i = 0; i < f && n < 48000 * 12; i++) in[n++] = ((float *)d)[i]; return AAUDIO_CALLBACK_RESULT_CONTINUE; }
static aaudio_data_callback_result_t play(AAudioStream *, void *, void *d, int32_t f) {
    static uint32_t r = 1; static float a = 0; static long t = 0;
    for (int i = 0; i < f; i++, t++) { r = r * 1664525 + 1013904223; float w = int32_t(r) / 2147483648.f; a = a * .8f + w * .2f; ((float *)d)[i] = a * .5f * (t / 9600 % 2); }
    return AAUDIO_CALLBACK_RESULT_CONTINUE; }
int main(int c, char **v) {
    int preset = atoi(v[1]), mode = atoi(v[2]), secs = atoi(v[3]); bool out = c > 4 && atoi(v[4]);
    AAudioStream *i = nullptr, *o = nullptr; AAudioStreamBuilder *b;
    auto make = [&](bool sp, AAudioStream **s) { AAudio_createStreamBuilder(&b); AAudioStreamBuilder_setDirection(b, sp ? AAUDIO_DIRECTION_OUTPUT : AAUDIO_DIRECTION_INPUT);
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT); AAudioStreamBuilder_setSampleRate(b, 48000); AAudioStreamBuilder_setChannelCount(b, 1);
        AAudioStreamBuilder_setPerformanceMode(b, sp ? 12 : mode ? 12 : 10); if (!sp) AAudioStreamBuilder_setInputPreset(b, preset); else AAudioStreamBuilder_setUsage(b, c > 5 ? atoi(v[5]) : 1);
        AAudioStreamBuilder_setDataCallback(b, sp ? play : rec, nullptr); int r = AAudioStreamBuilder_openStream(b, s); if (!r) r = AAudioStream_requestStart(*s); if (r) printf("%s: %s\n", sp ? "out" : "in", AAudio_convertResultToText(r)); return r == 0; };
    if (out && !make(true, &o)) return 1; if (!make(false, &i)) return 1;
    printf("preset %d mode %d%s: burst %d", preset, mode, out ? " playing" : "", AAudioStream_getFramesPerBurst(i)); sleep(secs); int m = n; AAudioStream_close(i); if (o) AAudioStream_close(o);
    int from = m / 3; double all = 0; for (int k = from; k < m; k++) all += in[k] * in[k];
    printf(", %d%% there, %.0f dB; bands", int(100.0 * m / 48000 / secs), 10 * log10(all / (m - from) + 1e-12));
    for (double f = 125; f <= 16000; f *= 2) { double w = 2 * M_PI * f / 48000, q = 1.4, al = sin(w) / 2 / q, a0 = 1 + al, x1 = 0, x2 = 0, y1 = 0, y2 = 0, e = 0;
        for (int k = 0; k < m; k++) { double y = (al * in[k] - al * x2 + 2 * cos(w) * y1 - (1 - al) * y2) / a0; x2 = x1; x1 = in[k]; y2 = y1; y1 = y; if (k > from) e += y * y; }
        printf(" %g:%.0f", f, 10 * log10(e / (m - from) + 1e-12)); }
    puts(""); }
