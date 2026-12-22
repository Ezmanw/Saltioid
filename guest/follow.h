// SPDX-License-Identifier: GPL-2.0-or-later
/*
 * Follows the screen's size: when the phone turns, the kernel says that the display
 * has a new best mode. GNOME and KDE take it by themselves. Compositors made with
 * wlroots (Phosh's phoc, Sway) only look at screens coming and going, so they are
 * asked, with wlr-output-management, spoken here without a library.
 */
#include <glob.h>
#include <linux/netlink.h>
#include <sys/time.h>
#include <sys/un.h>

enum { WL_REGISTRY = 2, WL_SYNC, WL_MANAGER, WL_SYNC2, WL_CONFIG, WL_CONFIG_HEAD };

struct way {
	int fd;
	uint32_t manager, version, serial;
	uint32_t head, current, last;	/* the first head; its mode; the mode being described */
	uint32_t wanted;		/* the listed mode of the right size */
	int w, h;
	bool synced, synced2, applied, failed;
};

static bool wl_send(struct way *y, uint32_t id, uint32_t op, const uint32_t *arg, int n)
{
	uint32_t m[32] = { id, (uint32_t)(8 + n * 4) << 16 | op };

	memcpy(m + 2, arg, n * 4);
	return send(y->fd, m, 8 + n * 4, MSG_NOSIGNAL) == 8 + n * 4;
}

static void wl_event(struct way *y, uint32_t id, uint32_t op, const uint32_t *a, unsigned n)
{
	if (id == 1 && op == 0) {			/* wl_display.error */
		y->failed = true;
	} else if (id == WL_REGISTRY && op == 0 && n >= 4) {	/* global: name, interface, version */
		unsigned words = (a[1] + 3) / 4;

		if (words + 3 <= n && a[1] && !strncmp((const char *)(a + 2), "zwlr_output_manager_v1", a[1])) {
			y->manager = a[0];
			y->version = a[2 + words];
		}
	} else if (id == WL_SYNC) {
		y->synced = true;
	} else if (id == WL_SYNC2) {
		y->synced2 = true;
	} else if (id == WL_MANAGER && op == 0 && n) {	/* head */
		if (!y->head)
			y->head = a[0];
	} else if (id == WL_MANAGER && op == 1 && n) {	/* done */
		y->serial = a[0];
	} else if (id == WL_CONFIG) {
		y->applied = op == 0;
		y->failed = op != 0;
	} else if (y->head && id == y->head && op == 3 && n) {	/* a mode of the head */
		y->last = a[0];
	} else if (y->head && id == y->head && op == 5 && n) {	/* current_mode */
		y->current = a[0];
	} else if (y->last && id == y->last && op == 0 && n >= 2) {	/* size */
		if ((int)a[0] == y->w && (int)a[1] == y->h && !y->wanted)
			y->wanted = id;
	}
}

/* Handle events until *flag or failure */
static bool wl_until(struct way *y, const bool *flag)
{
	uint32_t m[16384];

	while (!*flag && !y->failed) {
		unsigned len;

		if (recv(y->fd, m, 8, MSG_WAITALL) != 8)
			return false;
		len = m[1] >> 16;
		if (len < 8 || len % 4 || (len > 8 && recv(y->fd, m + 2, len - 8, MSG_WAITALL) != (ssize_t)len - 8))
			return false;
		wl_event(y, m[0], m[1] & 0xffff, m + 2, len / 4 - 2);
	}
	return *flag;
}

/* true: the compositor behind this socket has the size now */
static bool wl_resize(const char *path, int w, int h)
{
	static const char name[24] = "zwlr_output_manager_v1";
	struct sockaddr_un a = { .sun_family = AF_UNIX };
	struct timeval t = { 20, 0 };	/* it may be busy starting */
	struct way y = { .w = w, .h = h };
	uint32_t bind[2 + 6 + 2] = { 0, 23 };
	bool ok = false;

	y.fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (y.fd < 0)
		return false;
	setsockopt(y.fd, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof(t));
	snprintf(a.sun_path, sizeof(a.sun_path), "%s", path);
	if (connect(y.fd, (void *)&a, sizeof(a)) ||
	    !wl_send(&y, 1, 1, (uint32_t[]){ WL_REGISTRY }, 1) ||
	    !wl_send(&y, 1, 0, (uint32_t[]){ WL_SYNC }, 1) || !wl_until(&y, &y.synced) || !y.manager)
		goto out;
	bind[0] = y.manager;
	memcpy(bind + 2, name, sizeof(name));
	bind[8] = y.version < 2 ? y.version : 2;
	bind[9] = WL_MANAGER;
	if (!wl_send(&y, WL_REGISTRY, 0, bind, 10) ||
	    !wl_send(&y, 1, 0, (uint32_t[]){ WL_SYNC2 }, 1) || !wl_until(&y, &y.synced2) || !y.head)
		goto out;
	if (y.wanted && y.wanted == y.current) {
		ok = true;
		goto out;
	}
	/* Timings made up by the compositor go in steps of 8 pixels */
	ok = wl_send(&y, WL_MANAGER, 0, (uint32_t[]){ WL_CONFIG, y.serial }, 2) &&
	     wl_send(&y, WL_CONFIG, 0, (uint32_t[]){ WL_CONFIG_HEAD, y.head }, 2) &&
	     (y.wanted ? wl_send(&y, WL_CONFIG_HEAD, 0, &y.wanted, 1) :
			 wl_send(&y, WL_CONFIG_HEAD, 1, (uint32_t[]){ w & ~7, h, 0 }, 3)) &&
	     wl_send(&y, WL_CONFIG, 2, NULL, 0) && wl_until(&y, &y.applied);
out:
	if (y.manager) {	/* the others do it by themselves */
		printf("screen: %dx%d %s by %s\n", w, h, ok ? "taken" : "not taken", path);
		fflush(stdout);
	}
	close(y.fd);
	return ok;
}

/* The best mode of the first connected display */
static bool screen_size(int *w, int *h)
{
	glob_t g;
	bool ok = false;

	if (glob("/sys/class/drm/card*-*/status", 0, NULL, &g))
		return false;
	for (size_t i = 0; i < g.gl_pathc && !ok; i++) {
		char path[256], st[16] = "";
		FILE *f = fopen(g.gl_pathv[i], "r+e");

		if (!f)
			continue;
		fputs("detect", f);	/* reads the modes again */
		fclose(f);
		f = fopen(g.gl_pathv[i], "re");
		if (f && !fgets(st, sizeof(st), f))
			st[0] = 0;
		if (f)
			fclose(f);
		if (strncmp(st, "connected", 9))
			continue;
		snprintf(path, sizeof(path), "%.*smodes", (int)strlen(g.gl_pathv[i]) - 6, g.gl_pathv[i]);
		f = fopen(path, "re");
		ok = f && fscanf(f, "%dx%d", w, h) == 2;
		if (f)
			fclose(f);
	}
	globfree(&g);
	return ok;
}

static void follow_screen(void)
{
	struct sockaddr_nl a = { .nl_family = AF_NETLINK, .nl_groups = 1 };
	int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_KOBJECT_UEVENT);
	char b[8192];

	if (fd < 0 || bind(fd, (void *)&a, sizeof(a))) {
		perror("saltioid-agent: uevents");
		return;
	}
	for (;;) {
		struct pollfd p = { fd, POLLIN, 0 };
		ssize_t n = recv(fd, b, sizeof(b) - 1, 0);
		int w, h;
		glob_t g;

		if (n <= 0 || !memmem(b, n, "SUBSYSTEM=drm", 13) || !memmem(b, n, "HOTPLUG=1", 9))
			continue;
		while (poll(&p, 1, 100) > 0)	/* one turn may resize twice */
			if (recv(fd, b, sizeof(b), 0) <= 0)
				break;
		if (!screen_size(&w, &h))
			continue;
		printf("screen: now %dx%d\n", w, h);
		fflush(stdout);
		if (glob("/run/user/*/wayland-*", 0, NULL, &g))
			continue;
		for (size_t i = 0; i < g.gl_pathc; i++)
			if (!strstr(g.gl_pathv[i], ".lock"))
				/* refused when something else changed at the same time */
				for (int k = 0; k < 3 && !wl_resize(g.gl_pathv[i], w, h) && poll(&p, 1, 300) == 0; k++)
					;
		globfree(&g);
	}
}
