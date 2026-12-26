// SPDX-License-Identifier: GPL-2.0-or-later
/*
 * Saltioid's helper inside the guest. The app reaches it over vsock:
 *   port 5000  one request per connection, lines of text, answer ends with EOF
 *              PING | PANEL\n<w> <h> <mm w> <mm h> <corner radius> <scale>\n<cutout: x y w h>... | SESSIONS | STATUS
 *              ADD\n<distro>\n<desktop> (install one more) | ADDING (how far that is)
 *              BATTERY\n<percent>\n<charging, discharging or full>\n<on or off: plugged in>
 *              CLIPSET\n<text> | CLIPGET | RENDERER | LOGOUT | POWEROFF
 *              LOGIN\n<user>\n<password>\n<session id>
 *   port 5001  a terminal: SHELL\n<user>\n<password>\n<cols> <rows>\n, answered by one
 *              line (OK or ERR ...), then raw output one way and frames the other:
 *              u8 type (0 data, 1 size: u16 cols, u16 rows), u16 length, big endian
 *   port 5002  files, see files.h
 * "agent files <root>": only that and POWEROFF, for a system that is not running.
 * Only the host may connect; programs in the guest are refused.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
#include <linux/vm_sockets.h>

#include "follow.h"
#include "files.h"

#define UNIT "saltioid-session.service"
#define DESKTOP "/usr/lib/saltioid/desktop"
#define PANEL "/run/saltioid/panel"
#define UNIT_PATH "/run/systemd/system/" UNIT

static void say(int fd, const char *fmt, ...)
{
	char b[1024];
	va_list ap;
	int n;

	va_start(ap, fmt);
	n = vsnprintf(b, sizeof(b), fmt, ap);
	va_end(ap);
	if (n >= (int)sizeof(b))
		n = sizeof(b) - 1;
	if (write(fd, b, n) < 0)
		return;
}

#include "speed.h"

/* Run a program and wait; its first output line goes to out. */
static int run(char *const argv[], char *out, size_t max)
{
	int p[2], st;
	pid_t pid;

	if (pipe2(p, O_CLOEXEC))
		return -1;
	pid = fork();
	if (!pid) {
		dup2(p[1], 1);
		execvp(argv[0], argv);
		_exit(127);
	}
	close(p[1]);
	if (out && max) {
		size_t n = 0;
		ssize_t r;

		while (n < max - 1 && (r = read(p[0], out + n, max - 1 - n)) > 0)
			n += r;
		out[n] = 0;
		out[strcspn(out, "\n")] = 0;
	}
	close(p[0]);
	if (pid < 0 || waitpid(pid, &st, 0) < 0)
		return -1;
	return WIFEXITED(st) ? WEXITSTATUS(st) : 128;
}

static bool name_ok(const char *s)
{
	if (!*s || *s == '-' || strlen(s) > 64)
		return false;
	for (; *s; s++)
		if (!isalnum((unsigned char)*s) && !strchr("._-", *s))
			return false;
	return true;
}

/* PAM's own checker knows every hash the distribution uses. */
static bool password_ok(const char *user, const char *pass)
{
	static const char *const at[] = {
		"/usr/sbin/unix_chkpwd", "/sbin/unix_chkpwd", "/usr/bin/unix_chkpwd",
	};
	int p[2], st = -1;
	pid_t pid;

	if (!name_ok(user) || pipe2(p, O_CLOEXEC))
		return false;
	pid = fork();
	if (!pid) {
		int null = open("/dev/null", O_RDWR);

		dup2(p[0], 0);
		dup2(null, 1);
		dup2(null, 2);
		for (unsigned i = 0; i < sizeof(at) / sizeof(at[0]); i++)
			execl(at[i], "unix_chkpwd", user, "nonull", NULL);
		_exit(127);
	}
	close(p[0]);
	if (write(p[1], pass, strlen(pass) + 1) < 0) {
		/* it exits without reading: the status says so */
	}
	close(p[1]);
	if (pid > 0)
		waitpid(pid, &st, 0);
	if (pid > 0 && WIFEXITED(st) && !WEXITSTATUS(st))
		return true;
	sleep(1);		/* guessing should be slow */
	return false;
}

/* ---- desktops ---- */

struct session { char id[80], name[120], exec[400], desktop[120]; };

static bool read_session(const char *dir, const char *file, struct session *s)
{
	char path[400], line[600];
	bool in = false, hidden = false;
	FILE *f;

	memset(s, 0, sizeof(*s));
	snprintf(path, sizeof(path), "%s/%s", dir, file);
	snprintf(s->id, sizeof(s->id), "%.*s", (int)strlen(file) - 8, file);
	if (!name_ok(s->id) || !(f = fopen(path, "re")))
		return false;
	while (fgets(line, sizeof(line), f)) {
		line[strcspn(line, "\r\n")] = 0;
		if (line[0] == '[')
			in = !strcmp(line, "[Desktop Entry]");
		else if (!in)
			continue;
		else if (!strncmp(line, "Name=", 5))
			snprintf(s->name, sizeof(s->name), "%s", line + 5);
		else if (!strncmp(line, "Exec=", 5))
			snprintf(s->exec, sizeof(s->exec), "%s", line + 5);
		else if (!strncmp(line, "DesktopNames=", 13))
			snprintf(s->desktop, sizeof(s->desktop), "%s", line + 13);
		else if (!strcmp(line, "Hidden=true") || !strcmp(line, "NoDisplay=true"))
			hidden = true;
	}
	fclose(f);
	for (char *c = s->desktop; *c; c++)	/* a list; the environment wants colons */
		if (*c == ';')
			*c = c[1] ? ':' : 0;
	return s->exec[0] && !hidden;
}

/* Every Wayland desktop that is installed, however it got there. */
static int sessions(struct session *list, int max)
{
	static const char *const dirs[] = {
		"/usr/share/wayland-sessions", "/usr/local/share/wayland-sessions",
	};
	int n = 0;

	for (int d = 0; d < 2; d++) {
		DIR *dir = opendir(dirs[d]);
		struct dirent *e;

		while (dir && n < max && (e = readdir(dir))) {
			size_t l = strlen(e->d_name);

			if (l > 8 && !strcmp(e->d_name + l - 8, ".desktop") &&
			    read_session(dirs[d], e->d_name, &list[n]))
				n++;
		}
		if (dir)
			closedir(dir);
	}
	return n;
}

static bool systemd(void) { return !access("/run/systemd/system", F_OK); }

static bool active(void)
{
	return !run(systemd() ? (char *[]){ "systemctl", "-q", "is-active", UNIT, NULL }
		: (char *[]){ DESKTOP, "active", NULL }, NULL, 0);
}

static void stop(void)
{
	run(systemd() ? (char *[]){ "systemctl", "stop", UNIT, NULL } : (char *[]){ DESKTOP, "stop", NULL }, NULL, 0);
}

static void started(int fd)
{
	char why[200] = "";

	sleep(2);
	if (active()) {
		say(fd, "OK\n");
		return;
	}
	run(systemd() ? (char *[]){ "sh", "-c", "journalctl -b -o cat -n 30 -u " UNIT
		" | grep -v '^saltioid-session\\|^pam_unix\\|^St[ao]' | tail -n 1", NULL }
		: (char *[]){ "tail", "-n", "1", "/var/log/saltioid-desktop.log", NULL }, why, sizeof(why));
	say(fd, "ERR The desktop stopped. %s\n", why);
}

static void login(int fd, const char *user, const char *pass, const char *id)
{
	static struct session list[64];
	int n = sessions(list, 64), i;
	char why[200] = "";
	FILE *f;

	if (!password_ok(user, pass)) {
		say(fd, "ERR Wrong password\n");
		return;
	}
	for (i = 0; i < n && strcmp(list[i].id, id); i++)
		;
	if (i == n) {
		say(fd, "ERR %s is not installed\n", id);
		return;
	}
	if (run((char *[]){ "/usr/lib/saltioid/repair", (char *)id, NULL }, NULL, 0)) {
		say(fd, "ERR A missing part could not be downloaded\n");
		return;
	}
	stop();
	if (!systemd()) {
		if (run((char *[]){ DESKTOP, "start", (char *)user, (char *)id, list[i].desktop[0] ? list[i].desktop : (char *)id, NULL }, NULL, 0))
			say(fd, "ERR The desktop did not start\n");
		else
			started(fd);
		return;
	}
	f = fopen(UNIT_PATH, "we");
	if (!f) {
		say(fd, "ERR %s\n", strerror(errno));
		return;
	}
	/* A real logind session on seat0, as a display manager would open one */
	fprintf(f, "[Unit]\nDescription=Saltioid desktop\n"
		"After=systemd-user-sessions.service systemd-logind.service dbus.socket\n"
		"Wants=dbus.socket systemd-logind.service\n"
		"[Service]\nUser=%s\nPAMName=saltioid\nWorkingDirectory=~\n"
		"UtmpIdentifier=seat0\nUtmpMode=user\n"
		"Environment=XDG_SEAT=seat0 XDG_SESSION_TYPE=wayland XDG_SESSION_CLASS=user\n"
		"Environment=GMOBILE_DT_COMPATIBLES=saltioid "
		"G_RESOURCE_OVERLAYS=/org/gnome/gmobile/devices=" PANEL ":/mobi/phosh/gmobile/devices=" PANEL "\n"
		"Environment=XDG_SESSION_DESKTOP=%s \"XDG_CURRENT_DESKTOP=%s\" \"DESKTOP_SESSION=%s\"\n"
		"ExecStart=/usr/lib/saltioid/session %s\n"
		"StandardOutput=journal+console\nStandardError=inherit\n"
		"KillMode=mixed\nTimeoutStopSec=8\n",
		user, id, list[i].desktop[0] ? list[i].desktop : id, id, id);
	fclose(f);
	run((char *[]){ "systemctl", "daemon-reload", NULL }, NULL, 0);
	if (run((char *[]){ "systemctl", "start", UNIT, NULL }, why, sizeof(why)))
		say(fd, "ERR The desktop did not start\n");
	else
		started(fd);
}

/*
 * The phone's camera hole and round corners, for Phosh. It looks its panel up by
 * the board's name among the ones built into gmobile; GLib can add files to those.
 */
#define OURS "# Written by Saltioid"

/* To write a file of settings anew, unless the user has taken it over */
static FILE *settings(const char *path)
{
	char line[64] = "";
	FILE *f = fopen(path, "re");

	if (f) {
		if (!fgets(line, sizeof(line), f))
			line[0] = 0;
		fclose(f);
		if (strncmp(line, OURS, sizeof(OURS) - 1))
			return NULL;
	}
	f = fopen(path, "we");
	if (f)
		fprintf(f, OURS " at every log-in. Remove this line to keep your changes.\n");
	return f;
}

/* Phosh's own may know another phone's DSI-1. Ours take the size the screen really has. */
static void phoc_ini(int scale)
{
	FILE *f;

	mkdir("/etc/phosh", 0755);
	f = settings("/etc/phosh/phoc.ini");
	if (!f)
		return;
	fprintf(f, "[output:DSI-1]\nscale = %d\n", scale);
	fclose(f);
}

/*
 * Plasma Mobile: a bar as high as the camera's hole reaches down, all in pixels
 * of the screen. Newer ones have presets for phones, with a gap for the camera;
 * older ones only a factor for the bar and what is in it. No hole: 0.
 */
static void plasma_bar(int bottom, int gap, int scale)
{
	bool presets = !access("/usr/share/plasma-mobile-device-presets", F_OK);
	double k = (bottom / (double)scale - 4) / 18;	/* the bar is 18 k + 4 high */
	FILE *f;

	if (access("/usr/bin/startplasmamobile", F_OK))
		return;
	if (presets) {
		mkdir("/usr/local/share/plasma-mobile-device-presets", 0755);
		f = settings("/usr/local/share/plasma-mobile-device-presets/default.conf");
		if (f) {
			fprintf(f, "[Device]\nname=Saltioid\n");
			if (bottom)
				fprintf(f, "\n[Panels]\nstatusBarHeight=%d\n\n[Panels][Top]\ncenterSpacing=%d\n",
					bottom > 22 * scale ? bottom : 22 * scale, gap);
			fclose(f);
		}
	}
	/* It reads this only from the user's own settings: the session script puts it there */
	f = fopen("/run/saltioid/bar", "we");
	if (!f)
		return;
	fprintf(f, "%.2f\n", presets || k < 1 ? 1 : k < 2.2 ? k : 2.2);
	fclose(f);
}

/*
 * KDE knows the phone's battery, and with a low one or after a while without a
 * touch it would darken its picture or turn it off. The phone does that itself,
 * with its real light. The user's own settings still come before these.
 */
static void plasma_power(void)
{
	static const char *const when[] = { "AC", "Battery", "LowBattery" };
	FILE *f;

	if (access("/usr/bin/startplasma-wayland", F_OK) && access("/usr/bin/startplasmamobile", F_OK))
		return;
	mkdir("/etc/xdg", 0755);
	f = settings("/etc/xdg/powerdevilrc");
	if (!f)
		return;
	for (int i = 0; i < 3; i++)
		fprintf(f, "\n[%s][Display]\nDimDisplayWhenIdle=false\nTurnOffDisplayWhenIdle=false\n"
			"UseProfileSpecificDisplayBrightness=false\n\n[%s][SuspendAndShutdown]\nAutoSuspendAction=0\n",
			when[i], when[i]);
	fclose(f);
}

static bool panel(char *text)
{
	int w, h, mw, mh, r, scale, n, x, y, cw, ch, count = 0, bottom = 0, gap = 0;
	FILE *f;

	if (sscanf(text, "%d %d %d %d %d %d%n", &w, &h, &mw, &mh, &r, &scale, &n) != 6 || scale < 1)
		return false;
	phoc_ini(scale);
	mkdir("/run/saltioid", 0755);
	mkdir(PANEL, 0755);
	mkdir(PANEL "/display-panels", 0755);
	f = fopen(PANEL "/display-panels/saltioid.json", "we");
	if (!f)
		return false;
	fprintf(f, "{\"name\": \"Saltioid\", \"x-res\": %d, \"y-res\": %d, \"width\": %d, \"height\": %d, "
		"\"border-radius\": %d, \"cutouts\": [", w, h, mw, mh, r);
	for (text += n; sscanf(text, "%d %d %d %d%n", &x, &y, &cw, &ch, &n) == 4; text += n) {
		fprintf(f, "%s{\"name\": \"notch\", \"path\": \"M %d,%d H %d V %d H %d Z\"}",
			count++ ? ", " : "", x, y, x + cw, y + ch, x);
		if (y + ch < h / 8 && y + ch > bottom) {	/* at the top */
			bottom = y + ch;
			gap = x < w / 2 && x + cw > w / 2 ? cw : 0;
		}
	}
	fprintf(f, "]}\n");
	fclose(f);
	plasma_bar(bottom, gap, scale);
	plasma_power();
	return true;
}

/* The kernel's battery is one for tests: it has whatever charge it is told */
static void battery(const char *what, const char *value)
{
	char path[100];
	int fd;

	snprintf(path, sizeof(path), "/sys/module/test_power/parameters/%s", what);
	fd = open(path, O_WRONLY | O_CLOEXEC);
	if (fd >= 0 && write(fd, value, strlen(value)) < 0)
		perror(what);
	if (fd >= 0)
		close(fd);
}

static bool clip_set(const char *text)
{
	int p[2], st = -1;
	pid_t pid;

	if (pipe2(p, O_CLOEXEC))
		return false;
	pid = fork();
	if (!pid) {
		dup2(p[0], 0);
		execl("/usr/lib/saltioid/clip", "clip", "set", NULL);
		_exit(127);
	}
	close(p[0]);
	for (size_t n = strlen(text), o = 0; o < n;) {
		ssize_t r = write(p[1], text + o, n - o);

		if (r <= 0)
			break;
		o += r;
	}
	close(p[1]);
	return pid > 0 && waitpid(pid, &st, 0) == pid && WIFEXITED(st) && !WEXITSTATUS(st);
}

static const char *only_files;	/* the root of a system that is not running */

static void control(int fd)
{
	static char b[1 << 20];
	char *l[4] = { "", "", "", "" }, *save = NULL, *t, st[160] = "";
	size_t n = 0;
	ssize_t r;
	int i = 0;

	/* The app shuts its side down after the request */
	while (n < sizeof(b) - 1 && (r = read(fd, b + n, sizeof(b) - 1 - n)) > 0)
		n += r;
	b[n] = 0;
	if (!strncmp(b, "PANEL\n", 6)) {
		say(fd, panel(b + 6) ? "OK\n" : "ERR No panel\n");
		return;
	}
	if (!strncmp(b, "CLIPSET\n", 8)) {
		say(fd, clip_set(b + 8) ? "OK\n" : "ERR No clipboard\n");
		return;
	}
	for (t = strtok_r(b, "\n", &save); t && i < 4; t = strtok_r(NULL, "\n", &save))
		l[i++] = t;
	if (!strcmp(l[0], "PING")) {
		say(fd, "OK\n");
	} else if (only_files) {
		say(fd, strcmp(l[0], "POWEROFF") ? "ERR Not running\n" : "OK\n");
		if (!strcmp(l[0], "POWEROFF"))
			kill(getppid(), SIGTERM);	/* init goes on */
	} else if (!strcmp(l[0], "SESSIONS")) {
		static struct session list[64];

		n = sessions(list, 64);
		for (i = 0; i < (int)n; i++)
			say(fd, "%s\t%s\n", list[i].id, list[i].name[0] ? list[i].name : list[i].id);
	} else if (!strcmp(l[0], "STATUS")) {
		say(fd, active() ? "active\n" : "inactive\n");
	} else if (!strcmp(l[0], "RENDERER")) {	/* as wlroots or KWin says; empty for other desktops */
		run((char *[]){ "/usr/lib/saltioid/renderer", NULL }, st, sizeof(st));
		say(fd, "%s\n", st);
	} else if (!strcmp(l[0], "LOGIN")) {
		login(fd, l[1], l[2], l[3]);
	} else if (!strcmp(l[0], "ADD")) {
		if (!name_ok(l[1]) || !name_ok(l[2])) {
			say(fd, "ERR No such desktop\n");
			return;
		}
		say(fd, "OK\n");
		shutdown(fd, SHUT_RDWR);
		setsid();
		run((char *[]){ "/usr/lib/saltioid/add", l[1], l[2], NULL }, NULL, 0);
	} else if (!strcmp(l[0], "ADDING")) {
		run((char *[]){ "cat", "/run/saltioid/adding", NULL }, st, sizeof(st));
		say(fd, "%s\n", st);
	} else if (!strcmp(l[0], "SPEED")) {
		speed(fd);
	} else if (!strcmp(l[0], "GPUTEST")) {	/* as gpu_check says it; nobody's files are at risk */
		if (access("/dev/kgsl-3d0", F_OK)) {
			say(fd, "no\tLinux has the GPU\tTurn on direct access and start Linux again\n");
			return;
		}
		pid_t pid = fork();

		if (!pid) {
			dup2(fd, 1);
			dup2(fd, 2);
			execl("/usr/lib/saltioid/gpu/vk_check", "vk_check", "/usr/lib/saltioid/gpu/libvulkan_freedreno.so", NULL);
			dprintf(1, "no\tThe test\t%s\n", strerror(errno));
			_exit(0);
		}
		waitpid(pid, &i, 0);
		if (WIFSIGNALED(i))
			say(fd, "no\tThe test\t%s\n", WTERMSIG(i) == SIGALRM ? "took too long" : strsignal(WTERMSIG(i)));
	} else if (!strcmp(l[0], "BATTERY")) {
		battery("battery_capacity", l[1]);
		battery("battery_status", l[2]);
		battery("ac_online", l[3]);
		battery("usb_online", "off");
		say(fd, "OK\n");
	} else if (!strcmp(l[0], "CLIPGET")) {
		pid_t pid = fork();

		if (!pid) {
			dup2(fd, 1);
			execl("/usr/lib/saltioid/clip", "clip", "get", NULL);
			_exit(127);
		}
		waitpid(pid, NULL, 0);
	} else if (!strcmp(l[0], "LOGOUT")) {
		stop();
		say(fd, "OK\n");
	} else if (!strcmp(l[0], "POWEROFF")) {
		say(fd, "OK\n");
		if (!systemd())
			stop();
		run(systemd() ? (char *[]){ "systemctl", "poweroff", NULL } : (char *[]){ "poweroff", NULL }, NULL, 0);
	} else {
		say(fd, "ERR Unknown request\n");
	}
}

/* ---- terminal ---- */

static bool read_line(int fd, char *b, size_t max)
{
	size_t n = 0;

	while (n < max - 1) {
		if (read(fd, b + n, 1) != 1)
			return false;
		if (b[n] == '\n') {
			b[n] = 0;
			return true;
		}
		n++;
	}
	return false;
}

static bool read_all(int fd, void *b, size_t n)
{
	for (size_t o = 0; o < n;) {
		ssize_t r = read(fd, (char *)b + o, n - o);

		if (r <= 0)
			return false;
		o += r;
	}
	return true;
}

static bool write_all(int fd, const void *b, size_t n)
{
	for (size_t o = 0; o < n;) {
		ssize_t r = write(fd, (const char *)b + o, n - o);

		if (r <= 0)
			return false;
		o += r;
	}
	return true;
}

static void terminal(int fd)
{
	char cmd[16], user[80], pass[512], size[32];
	struct winsize ws = { 24, 80, 0, 0 };
	uint8_t buf[65536];
	int m;
	pid_t pid;

	if (!read_line(fd, cmd, sizeof(cmd)) || strcmp(cmd, "SHELL") ||
	    !read_line(fd, user, sizeof(user)) || !read_line(fd, pass, sizeof(pass)) ||
	    !read_line(fd, size, sizeof(size)))
		return;
	sscanf(size, "%hu %hu", &ws.ws_col, &ws.ws_row);
	if (!password_ok(user, pass)) {
		say(fd, "ERR Wrong password\n");
		return;
	}
	memset(pass, 0, sizeof(pass));
	pid = forkpty(&m, NULL, NULL, &ws);
	if (!pid) {
		setenv("TERM", "xterm-256color", 1);
		unsetenv("HOME");	/* login -p would keep root's */
		unsetenv("USER");
		unsetenv("LOGNAME");
		unsetenv("SHELL");
		execlp("login", "login", "-p", "-f", user, NULL);
		execlp("su", "su", "-", user, NULL);
		_exit(127);
	}
	if (pid < 0) {
		say(fd, "ERR %s\n", strerror(errno));
		return;
	}
	say(fd, "OK\n");
	for (;;) {
		struct pollfd p[2] = { { fd, POLLIN, 0 }, { m, POLLIN, 0 } };

		if (poll(p, 2, -1) < 0)
			break;
		if (p[1].revents) {
			ssize_t r = read(m, buf, sizeof(buf));

			/* login(1) hangs the terminal up and opens it again */
			if (r < 0 && errno == EIO && !waitpid(pid, NULL, WNOHANG)) {
				usleep(20000);
				goto input;
			}
			if (r <= 0 || !write_all(fd, buf, r))
				break;
		}
input:
		if (p[0].revents) {
			uint8_t h[3];
			unsigned n;

			if (!read_all(fd, h, 3))
				break;
			n = h[1] << 8 | h[2];
			if (!read_all(fd, buf, n))
				break;
			if (h[0] == 0 && !write_all(m, buf, n))
				break;
			if (h[0] == 1 && n == 4) {
				ws.ws_col = buf[0] << 8 | buf[1];
				ws.ws_row = buf[2] << 8 | buf[3];
				ioctl(m, TIOCSWINSZ, &ws);
			}
		}
	}
	close(m);		/* hangs the shell up */
	kill(pid, SIGHUP);
	waitpid(pid, NULL, 0);
}

/* ---- */

static int listen_on(unsigned port)
{
	struct sockaddr_vm a = { .svm_family = AF_VSOCK, .svm_port = port, .svm_cid = VMADDR_CID_ANY };
	int fd = socket(AF_VSOCK, SOCK_STREAM | SOCK_CLOEXEC, 0);

	if (fd < 0 || bind(fd, (void *)&a, sizeof(a)) || listen(fd, 16)) {
		perror("saltioid-agent: vsock");
		exit(1);
	}
	return fd;
}

int main(int argc, char **argv)
{
	/* "agent plain <command>": systemd lets a session wake the machine up, and
	 * bubblewrap, so Flatpak and newer GTK's icons, refuses to run with any privilege */
	if (argc > 2 && !strcmp(argv[1], "plain")) {
		prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);
		execvp(argv[2], argv + 2);
		return 127;
	}

	struct pollfd p[3] = { { listen_on(5000), POLLIN, 0 }, { listen_on(5001), POLLIN, 0 }, { listen_on(5002), POLLIN, 0 } };

	signal(SIGPIPE, SIG_IGN);
	if (argc == 3 && !strcmp(argv[1], "files")) {
		only_files = argv[2];
		close(p[1].fd);
		p[1].fd = -1;
	}
	if (!only_files && !fork()) {
		for (int i = 0; i < 3; i++)
			close(p[i].fd);
		follow_screen();
		_exit(1);
	}
	for (;;) {
		if (poll(p, 3, 1000) < 0 && errno != EINTR)
			return 1;
		while (waitpid(-1, NULL, WNOHANG) > 0)
			;
		for (int i = 0; i < 3; i++) {
			struct sockaddr_vm a;
			socklen_t l = sizeof(a);
			int fd;

			if (!(p[i].revents & POLLIN))
				continue;
			fd = accept4(p[i].fd, (void *)&a, &l, SOCK_CLOEXEC);
			if (fd < 0)
				continue;
			if (a.svm_cid == VMADDR_CID_HOST && !fork()) {
				for (int k = 0; k < 3; k++)
					close(p[k].fd);
				if (i == 2)
					files(fd, only_files ? only_files : "/");
				else if (i)
					terminal(fd);
				else
					control(fd);
				shutdown(fd, SHUT_RDWR);
				_exit(0);
			}
			close(fd);
		}
	}
}
