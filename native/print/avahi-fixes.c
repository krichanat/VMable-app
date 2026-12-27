/*
 * For avahi-daemon, Ubuntu's own search for printers and the like in the network. Loaded into it alone (LD_PRELOAD, vmable-avahi).
 *  - It insists on a user of its own, "avahi". All of Ubuntu is one user of Android's here, so that is this one.
 *  - It learns about the network from the kernel, and checks that it was the kernel who wrote. Here the app answers in the
 *    kernel's place (cpp/netlink.cpp), which is the same user as well.
 */
#include <dlfcn.h>
#include <grp.h>
#include <pwd.h>
#include <sys/socket.h>
#include <unistd.h>

struct passwd *getpwnam(const char *name)
{
	struct passwd *p = ((struct passwd *(*)(const char *))dlsym(RTLD_NEXT, "getpwnam"))(name);
	if (p)
		p->pw_uid = getuid(), p->pw_gid = getgid();
	return p;
}

struct group *getgrnam(const char *name)
{
	struct group *g = ((struct group *(*)(const char *))dlsym(RTLD_NEXT, "getgrnam"))(name);
	if (g)
		g->gr_gid = getgid();
	return g;
}

ssize_t recvmsg(int fd, struct msghdr *m, int flags)
{
	static ssize_t (*real)(int, struct msghdr *, int);
	if (!real)
		real = (ssize_t (*)(int, struct msghdr *, int))dlsym(RTLD_NEXT, "recvmsg");
	const ssize_t n = real(fd, m, flags);
	for (struct cmsghdr *c = n > 0 ? CMSG_FIRSTHDR(m) : NULL; c; c = CMSG_NXTHDR(m, c))
		if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_CREDENTIALS) {
			struct ucred *who = (struct ucred *)CMSG_DATA(c);
			if (who->uid == getuid())
				who->pid = who->uid = 0;
		}
	return n;
}
