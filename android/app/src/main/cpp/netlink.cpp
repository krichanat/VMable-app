// The kernel's side of the "routing" socket (NETLINK_ROUTE) for Ubuntu's programs.
//
// Android does not tell apps which network interfaces there are (RTM_GETLINK). getifaddrs() asks exactly that first, so it
// fails in every Linux program: hostname -I, Node's development servers, Java, tailscaled... vmrun connects such sockets to
// this one instead. What Android does tell (addresses, routes, rules) is passed on as the kernel says it, and the list of
// interfaces is made from the addresses. Changing anything is refused, as for every user who is not root.
#include <arpa/inet.h>
#include <errno.h>
#include <jni.h>
#include <linux/if_arp.h>
#include <linux/if_link.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <net/if.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <cstdlib>
#include <cstring>
#include <map>
#include <string>
#include <thread>

namespace {

// One client's answer, in datagrams that fit the smallest buffer in use (a page, in glibc).
class Answer {
public:
    Answer(int s, const sockaddr_un &to, socklen_t length, const nlmsghdr *question) : s_(s), to_(to), length_(length), q_(question) {
        // vmrun tells the program this number as the port of its socket: the kernel's name for it, in hexadecimal, and one more.
        port_ = static_cast<uint32_t>(strtoul(std::string(to.sun_path + 1, length > 3 ? length - 3 : 0).c_str(), nullptr, 16)) + 1;
    }
    ~Answer() { flush(); }

    void add(const nlmsghdr *h) {
        if (used_ + NLMSG_ALIGN(h->nlmsg_len) > kPage) flush();
        if (h->nlmsg_len > sizeof b_) return;
        memcpy(b_ + used_, h, h->nlmsg_len);
        auto *mine = reinterpret_cast<nlmsghdr *>(b_ + used_);
        mine->nlmsg_pid = port_;
        mine->nlmsg_seq = q_->nlmsg_seq;
        used_ += NLMSG_ALIGN(h->nlmsg_len);
    }
    void done() {
        struct { nlmsghdr h; int error; } m{{sizeof m, NLMSG_DONE, NLM_F_MULTI, 0, 0}, 0};
        add(&m.h);
    }
    void error(int e) {  // 0: it went well
        struct { nlmsghdr h; nlmsgerr e; } m{{sizeof m, NLMSG_ERROR, 0, 0, 0}, {-e, *q_}};
        add(&m.h);
    }

private:
    static constexpr size_t kPage = 4000;
    void flush() {
        if (used_) sendto(s_, b_, used_, MSG_NOSIGNAL, reinterpret_cast<const sockaddr *>(&to_), length_);
        used_ = 0;
    }
    int s_;
    sockaddr_un to_;
    socklen_t length_;
    const nlmsghdr *q_;
    uint32_t port_;
    size_t used_ = 0;
    alignas(nlmsghdr) char b_[32768];
};

int kernel = -1;  // the real one

// Asks Android's kernel, and gives each message of the answer to [each], up to and with the last. Returns 0 or an error.
template <class Each>
int ask(const nlmsghdr *question, Each each) {
    static uint32_t number = 0;
    alignas(nlmsghdr) static char b[65536];
    if (question->nlmsg_len > sizeof b) return EMSGSIZE;
    memcpy(b, question, question->nlmsg_len);
    reinterpret_cast<nlmsghdr *>(b)->nlmsg_seq = ++number;
    if (send(kernel, b, question->nlmsg_len, 0) < 0) return errno;
    for (;;) {
        ssize_t n = recv(kernel, b, sizeof b, 0);
        if (n < 0) return errno;
        for (auto *h = reinterpret_cast<nlmsghdr *>(b); NLMSG_OK(h, n); h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_seq != number) continue;  // of an answer that was given up
            each(h);
            if (h->nlmsg_type == NLMSG_DONE || h->nlmsg_type == NLMSG_ERROR || (!(h->nlmsg_flags & NLM_F_MULTI) && !(question->nlmsg_flags & NLM_F_ACK))) return 0;
        }
    }
}

struct Link {
    nlmsghdr h{};
    ifinfomsg i{};
    char attributes[256]{};
    size_t used = 0;
    void put(int type, const void *data, size_t size) {
        auto *a = reinterpret_cast<rtattr *>(attributes + used);
        a->rta_type = static_cast<unsigned short>(type);
        a->rta_len = static_cast<unsigned short>(RTA_LENGTH(size));
        memcpy(RTA_DATA(a), data, size);
        used += RTA_SPACE(size);
        h.nlmsg_len = static_cast<uint32_t>(offsetof(Link, attributes) + used);
    }
    template <class T> void put(int type, T value) { put(type, &value, sizeof value); }
};

bool describe(int index, Link &l) {
    static const int any = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    ifreq r{};
    r.ifr_ifindex = index;
    if (ioctl(any, SIOCGIFNAME, &r)) return false;
    const std::string name = r.ifr_name;
    auto starts = [&](const char *s) { return name.rfind(s, 0) == 0; };
    l.h.nlmsg_type = RTM_NEWLINK;
    l.i.ifi_family = AF_UNSPEC;
    l.i.ifi_index = index;
    l.i.ifi_type = name == "lo" ? ARPHRD_LOOPBACK : starts("rmnet") || starts("ccmni") ? 519 /* raw IP: the mobile network */
                                                : starts("tun") || starts("ipsec")     ? ARPHRD_NONE : ARPHRD_ETHER;
    if (!ioctl(any, SIOCGIFFLAGS, &r)) l.i.ifi_flags = static_cast<unsigned short>(r.ifr_flags);
    if (l.i.ifi_flags & IFF_RUNNING) l.i.ifi_flags |= IFF_LOWER_UP;
    l.put(IFLA_IFNAME, name.c_str(), name.size() + 1);
    l.put<uint32_t>(IFLA_TXQLEN, ioctl(any, SIOCGIFTXQLEN, &r) ? 1000 : static_cast<uint32_t>(r.ifr_qlen));
    l.put<uint8_t>(IFLA_OPERSTATE, name == "lo" ? 0 /* unknown, as on every Linux */ : l.i.ifi_flags & IFF_RUNNING ? 6 /* up */ : 2 /* down */);
    l.put<uint32_t>(IFLA_MTU, ioctl(any, SIOCGIFMTU, &r) ? 1500 : static_cast<uint32_t>(r.ifr_mtu));
    if (l.i.ifi_type == ARPHRD_ETHER || name == "lo") {  // Android hides the real one from apps, and gives them this
        const uint8_t address[6] = {static_cast<uint8_t>(name == "lo" ? 0 : 2)}, all[6] = {255, 255, 255, 255, 255, 255}, none[6] = {};
        l.put(IFLA_ADDRESS, address, 6);
        l.put(IFLA_BROADCAST, name == "lo" ? none : all, 6);
    }
    return true;
}

// Interfaces with an address. Android has a dozen more that are always there and never used.
void links(const nlmsghdr *q, Answer &a) {
    const auto *want = static_cast<const ifinfomsg *>(NLMSG_DATA(q));
    const bool all = (q->nlmsg_flags & NLM_F_DUMP) == NLM_F_DUMP;
    std::string name;
    if (q->nlmsg_len >= NLMSG_LENGTH(sizeof *want)) {
        int left = static_cast<int>(IFLA_PAYLOAD(q));
        for (auto *t = IFLA_RTA(want); RTA_OK(t, left); t = RTA_NEXT(t, left))
            if (t->rta_type == IFLA_IFNAME) name.assign(static_cast<const char *>(RTA_DATA(t)), strnlen(static_cast<const char *>(RTA_DATA(t)), RTA_PAYLOAD(t)));
    }
    struct { nlmsghdr h; ifaddrmsg a; } addresses{{sizeof addresses, RTM_GETADDR, NLM_F_REQUEST | NLM_F_DUMP, 1, 0}, {}};
    std::map<int, bool> there;
    int e = ask(&addresses.h, [&](const nlmsghdr *h) {
        if (h->nlmsg_type == RTM_NEWADDR) there[static_cast<int>(static_cast<const ifaddrmsg *>(NLMSG_DATA(h))->ifa_index)] = true;
    });
    if (e) return a.error(e);
    bool found = false;
    if (!all && want->ifi_index) there = {{want->ifi_index, true}};
    for (auto &[index, _] : there) {
        Link l;
        if (!describe(index, l)) continue;
        if (!all && !name.empty() && name != static_cast<const char *>(RTA_DATA(reinterpret_cast<rtattr *>(l.attributes)))) continue;
        l.h.nlmsg_flags = all ? NLM_F_MULTI : 0;
        a.add(&l.h);
        found = true;
        if (!all) break;
    }
    if (all) a.done();
    else if (!found) a.error(ENODEV);
    else if (q->nlmsg_flags & NLM_F_ACK) a.error(0);
}

void serve(int s) {
    pthread_setname_np(pthread_self(), "netlink");
    alignas(nlmsghdr) static char b[32768];
    for (;;) {
        sockaddr_un from{};
        socklen_t length = sizeof from;
        ssize_t n = recvfrom(s, b, sizeof b, 0, reinterpret_cast<sockaddr *>(&from), &length);
        if (n < 0 && errno != EINTR) break;
        for (auto *h = reinterpret_cast<nlmsghdr *>(b); NLMSG_OK(h, n); h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_type < NLMSG_MIN_TYPE) continue;
            Answer a(s, from, length, h);
            if (h->nlmsg_type == RTM_GETLINK) links(h, a);
            else if (h->nlmsg_type == RTM_GETADDR || h->nlmsg_type == RTM_GETROUTE || h->nlmsg_type == RTM_GETRULE) {
                if (int e = ask(h, [&](const nlmsghdr *m) { a.add(m); })) a.error(e);
            } else if ((h->nlmsg_type & 3) == 2 && (h->nlmsg_flags & NLM_F_DUMP) == NLM_F_DUMP) a.done();  // neighbours...: none
            else a.error((h->nlmsg_type & 3) == 2 ? EOPNOTSUPP : EPERM);
        }
    }
    close(s);
}

// Whoever receives from this socket sees its name as the address of the kernel: {family, 0, port 0, group}.
bool start() {
    int real = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE), s = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    const uint32_t name[3] = {AF_UNIX, 0, getuid()};
    timeval limit{1, 0};
    setsockopt(real, SOL_SOCKET, SO_RCVTIMEO, &limit, sizeof limit);
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &limit, sizeof limit);  // for a program that asks and does not read
    if (bind(s, reinterpret_cast<const sockaddr *>(name), sizeof name)) {  // in use: started before
        close(s);
        close(real);
        return false;
    }
    kernel = real;
    std::thread(serve, s).detach();
    return true;
}

}  // namespace

#ifdef ALONE  // to try it without the app, in Ubuntu: clang++ -DALONE -static
int main() { if (start()) pause(); }
#else
extern "C" JNIEXPORT jboolean JNICALL Java_com_vmable_dev_engine_NativeBridge_serveNetlink(JNIEnv *, jobject) { return start(); }
#endif
