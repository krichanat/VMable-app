// How smoothly the camera zooms, in numbers: runs cpp/camera.cpp in a program of its own, is the "Ubuntu" at its other end, and
// measures how much larger each picture is than the one before. Pictures are only compared, never kept or shown.
// zoom-test.sh loads it into the debug app: camera services of some makers fall over when a program without a package asks them.
#include "camera.cpp"

#include <cstdio>
#include <jni.h>

static int zoom(FILE *out, const float from, const float to, const int ms) {
    std::unique_ptr<ACameraManager, void (*)(ACameraManager *)> manager(ACameraManager_create(), ACameraManager_delete);
    const auto kinds = find(manager.get());
    const auto kind = std::find_if(kinds.begin(), kinds.end(), [](const Kind &k) { return !k.front && k.physical.empty(); });
    if (kind == kinds.end()) return fputs("no camera at the back\n", out), 1;
    int ends[2];
    socketpair(AF_UNIX, SOCK_SEQPACKET, 0, ends);
    const int fd = ends[1];
    std::atomic<int64_t> start{0};
    std::atomic<int> upright{0};
    std::atomic<float> goal{0};
    std::atomic<bool> over{false};
    // What Cameras::run() does, for this one.
    std::thread runs([&] {
        Camera c(ends[0], manager.get(), *kind, upright, [] {});
        while (!over) {
            pollfd p{ends[0], POLLIN, 0};
            const int w = c.wait();
            poll(&p, 1, w < 0 ? 4 : std::min(w, 4));
            if (p.revents && !c.hear()) break;
            #ifdef OLD
            if (float z = goal.exchange(0); z > 0) c.zoom(z);
#else
            if (float z = goal.exchange(0); z > 0) c.zoom(z, start ? to : z);
#endif
            c.look();
        }
    });
    struct { vc_head h; vc_about a; } first;
    if (recv(fd, &first, sizeof first, 0) != sizeof first) return fputs("no answer\n", out), 1;
    const vc_about about = first.a;
    const uint32_t w = about.size[0].width, h = about.size[0].height;
    uint8_t *at[4];
    for (uint32_t i = 0; i < 4; i++) {
        int mem = memfd_create("camera", 0);
        ftruncate(mem, vc_bytes(w, h));
        at[i] = static_cast<uint8_t *>(mmap(nullptr, vc_bytes(w, h), PROT_READ | PROT_WRITE, MAP_SHARED, mem, 0));
        vc_head b{VC_BUFFER, i};
        iovec iov{&b, sizeof b};
        alignas(cmsghdr) char with[CMSG_SPACE(sizeof mem)]{};
        msghdr m{};
        m.msg_iov = &iov, m.msg_iovlen = 1, m.msg_control = with, m.msg_controllen = sizeof with;
        cmsghdr *c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET, c->cmsg_type = SCM_RIGHTS, c->cmsg_len = CMSG_LEN(sizeof mem);
        memcpy(CMSG_DATA(c), &mem, sizeof mem);
        sendmsg(fd, &m, 0);
        vc_head f{VC_FREE, i};
        send(fd, &f, sizeof f, 0);
    }
    vc_head s{VC_START, w << 16 | h};
    send(fd, &s, sizeof s, 0);

    struct Seen { int64_t at; float asked; burst::Plane light; };
    std::vector<Seen> seen;
    int missed = 0;
    const int64_t begun = now();
    float asked = 1;
    std::thread hand([&] {
        usleep(2500000);
        goal = (from);
        usleep(2000000);
        start = now();
        // The buttons' way: equal factors in equal times, eased as Compose's tween does it (about), 60 times a second.
        for (int64_t t; (t = now() - start) < ms; usleep(16000)) {
            const float p = float(t) / ms, e = p * p * (3 - 2 * p);
            goal = (asked = from * std::pow(to / from, e));
        }
        goal = (asked = to);
        usleep(1500000);
        over = true;
    });
    while (!over) {
        pollfd p{fd, POLLIN, 0};
        if (poll(&p, 1, 100) <= 0) continue;
        struct { vc_head h; vc_picture p; } m;
        ssize_t n = recv(fd, &m, sizeof m, 0);
        if (n <= 0) break;
        if (m.h.type == VC_MISSED) missed++;
        if (m.h.type != VC_PICTURE) continue;
        if (start) {
            burst::Plane l(480, 270);
            const uint8_t *y = at[m.h.value];
            for (int j = 0; j < l.h; j++) for (int i = 0; i < l.w; i++) {
                int sum = 0;
                for (int v = 0; v < 4; v++) for (int u = 0; u < 4; u++) sum += y[size_t(j * h / l.h + v) * w + i * w / l.w + u];
                l.row(j)[i] = sum / 16.f;
            }
            seen.push_back({now(), asked, std::move(l)});
        }
        vc_head f{VC_FREE, m.h.value};
        send(fd, &f, sizeof f, 0);
    }
    hand.join();
    runs.join();
    close(fd);
    for (uint8_t *b : at) munmap(b, vc_bytes(w, h));
    // Each picture against the one before.
    fprintf(out, "%zu pictures, %d missed. ms | since the last | asked | seen, from the first | how much larger than the last | moved %% | agrees\n", seen.size(), missed);
    float all = from, worst = 0;
    for (size_t i = 1; i < seen.size(); i++) {
        const align::Fit f = align::fit(seen[i - 1].light, seen[i].light);
        const float times = f.good ? std::abs(f.turn) : 1;
        all *= times;
        const float step = std::log2(times);
        worst = std::max(worst, std::abs(step));
        if (seen[i].at - start < ms + 900)
            fprintf(out, "%5lld %4lld  %5.2f  %5.2f  %+6.3f  %5.2f %5.2f  %3.0f%%\n", (long long)(seen[i].at - start.load()), (long long)(seen[i].at - seen[i - 1].at), seen[i].asked, all, step,
                   f.shift.real() * 100, f.shift.imag() * 100, f.share * 100);
    }
    fprintf(out, "largest step: %.3f doublings; an even one would be %.3f\n", worst, std::abs(std::log2(to / from)) / (ms / 33.f));
    return 0;
}

/** Goes from one zoom to the other in so many ms, as the buttons do: from, to, ms, and again. */
extern "C" JNIEXPORT void JNICALL Java_com_vmable_dev_debug_DevZoomReceiver_run(JNIEnv *env, jobject, jfloatArray ways, jstring jpath) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    jfloat *w = env->GetFloatArrayElements(ways, nullptr);
    if (FILE *out = fopen(path, "w")) {
        for (int i = 0; i + 2 < env->GetArrayLength(ways); i += 3) {
            fprintf(out, "== %.1f to %.1f in %.0f ms\n", w[i], w[i + 1], w[i + 2]);
            zoom(out, w[i], w[i + 1], int(w[i + 2]));
            fflush(out);
        }
        fputs("done\n", out);
        fclose(out);
    }
    env->ReleaseFloatArrayElements(ways, w, JNI_ABORT);
    env->ReleaseStringUTFChars(jpath, path);
}
