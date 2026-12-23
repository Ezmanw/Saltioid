// SPDX-License-Identifier: GPL-2.0-or-later
/*
 * Init of the arm64 test VM. Plays the part of the phone: the engine's devices
 * (display without 3D, touch, keyboard, mouse, vsock, network) in this process,
 * and the kernel as an unprivileged child under Android's app seccomp policy.
 * /dev/vda is the system's disk, frames go to /dev/vdb as a PPM.
 * Kernel command line after "--": arguments for the guest's kernel.
 * Standard input, one command a line:
 *   ctl <words>        a request to the agent, "\" for a line break
 *   shell <user> <password> <command>    in a terminal
 *   key <code> | tap <x> <y> (0..32767) | mouse <dx> <dy> | size <w> <h>
 *   sizes <w> <h> <us>  that size, and so soon after it 2560x1600
 *   frame              write the display to /dev/vdb
 *   anything after ">" goes to the guest's console
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <net/if.h>
#include <net/route.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/reboot.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "android_allow.h"
#include "gpu_core.h"
#include "input_core.h"
#include "net_core.h"
#include "snd_core.h"
#include "vsock_core.h"

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static unsigned char *frame;
static uint32_t fw, fh;
static unsigned long frames;

static void say(const char *m) { printf("[dev] %s\n", m); fflush(stdout); }
static void slog(void *c, const char *m) { say(m); }

static void present(void *ctx, const void *px, uint32_t w, uint32_t h, int32_t stride, uint32_t fmt)
{
	pthread_mutex_lock(&lock);
	if (w != fw || h != fh)
		frame = realloc(frame, (size_t)w * h * 3);
	fw = w;
	fh = h;
	for (uint32_t y = 0; y < h; y++) {
		const unsigned char *s = (const unsigned char *)px + (ptrdiff_t)y * stride;
		unsigned char *d = frame + (size_t)y * w * 3;
		int bgr = fmt == 1 || fmt == 2;

		for (uint32_t x = 0; x < w; x++, s += 4, d += 3) {
			d[0] = s[bgr ? 2 : 0];
			d[1] = s[1];
			d[2] = s[bgr ? 0 : 2];
		}
	}
	pthread_mutex_unlock(&lock);
	if (++frames == 1 || frames % 100 == 0) {
		printf("[dev] frame %lu %ux%u\n", frames, w, h);
		fflush(stdout);
	}
}

static void cursor(void *c, const void *p, uint32_t w, uint32_t h, uint32_t hx, uint32_t hy)
{
	printf("[dev] pointer %s %ux%u hot %u,%u\n", p ? "image" : "hidden", w, h, hx, hy);
	fflush(stdout);
}

static void playing(bool on) { say(on ? "sound starts" : "sound stops"); }

/* Every second: how loud it is and how often it crosses zero, which gives a tone's pitch */
static void heard(const int16_t *s, int frames)
{
	static int n, up[2], last[2], peak[2];

	for (int i = 0; i < frames * 2; i++) {
		int c = i & 1, v = s[i];

		up[c] += last[c] < 0 && v >= 0;
		last[c] = v;
		if (abs(v) > peak[c])
			peak[c] = abs(v);
	}
	if ((n += frames) < SND_RATE)
		return;
	printf("[dev] heard left %d Hz peak %d, right %d Hz peak %d\n", up[0], peak[0], up[1], peak[1]);
	fflush(stdout);
	n = up[0] = up[1] = peak[0] = peak[1] = 0;
}

/* The microphone hears 700 Hz while something records */
static volatile bool hearing;
static void *whistle(void *unused)
{
	int16_t b[480];
	static double at;
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	while (hearing) {
		for (int i = 0; i < 480; i++, at += 700.0 / SND_RATE)
			b[i] = at - (long)at < .5 ? 12000 : -12000;
		snd_push(b, 480);
		t.tv_nsec += 10000000;
		if (t.tv_nsec >= 1000000000) {
			t.tv_nsec -= 1000000000;
			t.tv_sec++;
		}
		clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL);
	}
	return NULL;
}

static void listening(bool on)
{
	pthread_t t;

	say(on ? "recording starts" : "recording stops");
	hearing = on;
	if (on && !pthread_create(&t, NULL, whistle, NULL))
		pthread_detach(t);
}

/* As Android's audio output does: small bites, by its own clock */
static volatile bool pulling;
static void *output(void *unused)
{
	struct timespec t;
	int16_t b[192 * 2];

	clock_gettime(CLOCK_MONOTONIC, &t);
	while (pulling) {
		snd_pull(b, 192);
		heard(b, 192);
		t.tv_nsec += 4000000;
		if (t.tv_nsec >= 1000000000) {
			t.tv_nsec -= 1000000000;
			t.tv_sec++;
		}
		clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL);
	}
	return NULL;
}

static const struct gpu_sink sink = { .present = present, .log = slog, .cursor = cursor };
static int gpu_fd;

static void *gpu(void *a)
{
	gpu_serve(gpu_fd, 720, 1440, &sink);
	return NULL;
}

static void save(void)
{
	FILE *f = fopen("/dev/vdb", "r+b");

	pthread_mutex_lock(&lock);
	if (f && frame) {
		fprintf(f, "P6\n%u %u\n255\n", fw, fh);
		fwrite(frame, 3, (size_t)fw * fh, f);
		fflush(f);
		fsync(fileno(f));
	}
	printf("[dev] saved %ux%u after %lu frames\n", fw, fh, frames);
	pthread_mutex_unlock(&lock);
	if (f)
		fclose(f);
	fflush(stdout);
}

static void copy_out(int fd, int ms)
{
	struct pollfd p = { fd, POLLIN, 0 };
	char b[4096];
	ssize_t n;

	while (poll(&p, 1, ms) > 0 && (n = read(fd, b, sizeof(b))) > 0)
		fwrite(b, 1, n, stdout);
	printf("\n[dev] end\n");
	fflush(stdout);
}

static void ctl(char *t)
{
	int fd = vsock_connect(5000);

	if (fd < 0) {
		say("no channel");
		return;
	}
	for (char *c = t; *c; c++)
		if (*c == '\\')
			*c = '\n';
	if (write(fd, t, strlen(t)) < 0)
		return;
	shutdown(fd, SHUT_WR);
	copy_out(fd, 120000);
	close(fd);
}

static bool all(int fd, void *b, size_t n)
{
	for (ssize_t r; n; n -= r, b = (char *)b + r)
		if ((r = read(fd, b, n)) <= 0)
			return false;
	return true;
}

static int file_op(int fd, int op, uint64_t off, uint32_t len, unsigned char *data)
{
	unsigned char h[13] = { op }, r[8];
	int64_t v = 0;

	for (int i = 0; i < 8; i++)
		h[1 + i] = off >> (56 - 8 * i);
	for (int i = 0; i < 4; i++)
		h[9 + i] = len >> (24 - 8 * i);
	if (write(fd, h, 13) != 13)
		return -1000;
	for (uint32_t o = 0; op == 1 && o < len;) {
		ssize_t k = write(fd, data + o, len - o);

		if (k <= 0)
			return -1000;
		o += k;
	}
	if (!all(fd, r, 8))
		return -1000;
	for (int i = 0; i < 8; i++)
		v = v << 8 | r[i];
	if (!op && v > 0 && !all(fd, data, v))
		return -1000;
	return v;
}

/* "files <user> <op> <path> [<path>]"; op COPY writes 40 MB and reads them back */
static void files(char *t)
{
	bool copy = strstr(t, " COPY ");
	int fd = vsock_connect(5002), n = strlen(t), bad = 0, r;
	static unsigned char w[1 << 17], b[1 << 17];
	struct timespec t0, t1, t2;
	char ok[8] = "";

	if (fd < 0)
		return say("no channel");
	if (copy)
		memcpy(strstr(t, " COPY "), " OPEN ", 6);
	for (char *c = t; *c; c++)
		if (*c == ' ')
			*c = 0;
	if (write(fd, t, n + 1) < 0)
		return;
	if (!copy) {
		struct pollfd p = { fd, POLLIN, 0 };
		char c;

		while (poll(&p, 1, 20000) > 0 && read(fd, &c, 1) == 1)
			putchar(c ? c : '|');
		printf("\n[dev] end\n");
		close(fd);
		return;
	}
	all(fd, ok, 3);
	clock_gettime(CLOCK_MONOTONIC, &t0);
	for (int i = 0; i < 320; i++) {
		for (int k = 0; k < (int)sizeof(w); k++)
			w[k] = i * 7 + k * 31 + (k >> 8);
		bad += file_op(fd, 1, (uint64_t)i << 17, sizeof(w), w) != sizeof(w);
	}
	clock_gettime(CLOCK_MONOTONIC, &t1);
	r = file_op(fd, 2, 0, 0, NULL);
	for (int i = 319; i >= 0; i--) {
		for (int k = 0; k < (int)sizeof(w); k++)
			w[k] = i * 7 + k * 31 + (k >> 8);
		bad += file_op(fd, 0, (uint64_t)i << 17, sizeof(b), b) != sizeof(b) || memcmp(b, w, sizeof(b));
	}
	clock_gettime(CLOCK_MONOTONIC, &t2);
	printf("[dev] copy %s: size %d, %d bad, past the end %d, sync %d, truncate %d; %ld s, %ld s\n", ok, r, bad,
	       file_op(fd, 0, 1ull << 30, 10, b), file_op(fd, 4, 0, 0, NULL), file_op(fd, 3, 5, 0, NULL),
	       (long)(t1.tv_sec - t0.tv_sec), (long)(t2.tv_sec - t1.tv_sec));
	fflush(stdout);
	close(fd);
}

static void shell(char *t)
{
	char user[80], pass[80], cmd[600];
	unsigned char h[3] = { 0 };
	int fd, n;

	if (sscanf(t, "%79s %79s %598[^\n]", user, pass, cmd) != 3 || (fd = vsock_connect(5001)) < 0)
		return;
	dprintf(fd, "SHELL\n%s\n%s\n100 30\n", user, pass);
	n = strlen(cmd);
	cmd[n++] = '\n';
	h[1] = n >> 8;
	h[2] = n;
	/* Up to the prompt: login(1) throws away what is typed before */
	for (struct pollfd p = { fd, POLLIN, 0 }; poll(&p, 1, 90000) > 0;) {
		char b[2048];
		ssize_t r = read(fd, b, sizeof(b));

		if (r <= 0 || memmem(b, r, "$ ", 2))
			break;
	}
	if (write(fd, h, 3) < 0 || write(fd, cmd, n) < 0)
		return;
	copy_out(fd, 30000);
	close(fd);
}

static void net_up(void)
{
	int s = socket(AF_INET, SOCK_DGRAM, 0);
	struct ifreq r = { .ifr_name = "eth0" };
	struct sockaddr_in *a = (void *)&r.ifr_addr;
	struct rtentry rt = { .rt_flags = RTF_UP | RTF_GATEWAY };

	a->sin_family = AF_INET;
	a->sin_addr.s_addr = inet_addr("10.0.9.15");
	ioctl(s, SIOCSIFADDR, &r);
	a->sin_addr.s_addr = inet_addr("255.255.255.0");
	ioctl(s, SIOCSIFNETMASK, &r);
	r.ifr_flags = IFF_UP | IFF_RUNNING;
	ioctl(s, SIOCSIFFLAGS, &r);
	a = (void *)&rt.rt_gateway;
	a->sin_family = AF_INET;
	a->sin_addr.s_addr = inet_addr("10.0.9.2");
	rt.rt_dst.sa_family = rt.rt_genmask.sa_family = AF_INET;
	if (ioctl(s, SIOCADDRT, &rt))
		perror("[dev] route");
	close(s);
}

static void android_filter(void)
{
	int n = sizeof(android_app_allowed) / sizeof(android_app_allowed[0]), k = 0;
	static struct sock_filter f[2000];
	struct sock_fprog prog;

	f[k++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr));
	for (int i = 0; i < n; i++)
		f[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, android_app_allowed[i], 1, 0),
		f[k++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JA, 1, 0, 0),
		f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
	f[k++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP);
	prog = (struct sock_fprog){ k, f };
	prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
	if (syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog))
		perror("[dev] seccomp");
}

static pthread_t gpu_thread;

static void devices(void)
{
	static bool before;

	if (before) {
		pthread_join(gpu_thread, NULL);
		close(gpu_fd);
	}
	before = true;
	gpu_fd = gpu_listen("/tmp/gpu");
	pthread_create(&gpu_thread, NULL, gpu, NULL);
	if (gpu_fd < 0 || input_start(INPUT_TOUCH, "/tmp/touch", say) || input_start(INPUT_KEYBOARD, "/tmp/kbd", say) ||
	    input_start(INPUT_MOUSE, "/tmp/mouse", say) ||
	    input_start(INPUT_POINTER, "/tmp/pointer", say) || vsock_start("/tmp/vsock", say) || net_start("/tmp/net", say) || snd_start("/tmp/snd", say, playing, heard, listening))
		say("a device did not start");
}

/* As Engine.unstick() */
static void unstick(void)
{
	static const char *all[] = { "gpu", "touch", "kbd", "mouse", "pointer", "vsock", "net", "snd" };

	for (int i = 0; i < 8; i++) {
		struct sockaddr_un a = { .sun_family = AF_UNIX };
		int s = socket(AF_UNIX, SOCK_STREAM, 0);

		snprintf(a.sun_path, sizeof(a.sun_path), "/tmp/%s", all[i]);
		connect(s, (struct sockaddr *)&a, sizeof(a));
		close(s);
	}
}

static pid_t launch(char **argv, char *stub, int *in)
{
	pid_t pid;

	if (pipe(in))
		return -1;
	argv[2] = stub;
	pid = fork();
	if (!pid) {
		char *env[] = { "TMPDIR=/tmp", "HOME=/tmp", NULL };

		dup2(in[0], 0);
		for (int fd = 3; fd < 100; fd++)
			close(fd);
		if (setgid(10000) || setuid(10000))
			_exit(1);
		android_filter();
		execve(argv[0], argv, env);
		_exit(127);
	}
	return pid;
}

int main(void)
{
	static char cmd[4096], l[1200];
	char *argv[64] = { "/linux", "seccomp=on", "stub_exe=/stub", "uml_dir=/tmp", "con0=fd:0,fd:1",
		"con=null", "initrd=/initramfs.img", "ubd0=/dev/vda", "virtio_uml.device=/tmp/gpu:16",
		"virtio_uml.device=/tmp/touch:18", "virtio_uml.device=/tmp/kbd:18",
		"virtio_uml.device=/tmp/mouse:18", "virtio_uml.device=/tmp/pointer:18", "virtio_uml.device=/tmp/vsock:19",
		"virtio_uml.device=/tmp/net:1", "virtio_uml.device=/tmp/snd:25", "net.ifnames=0" }, *a;
	int n = 0, in[2], fd, st;
	pid_t pid;

	mount("proc", "/proc", "proc", 0, 0);
	mount("sys", "/sys", "sysfs", 0, 0);
	mount("dev", "/dev", "devtmpfs", 0, 0);
	mkdir("/tmp", 01777);
	mount("tmp", "/tmp", "tmpfs", 0, "size=90%");
	chmod("/tmp", 01777);
	mkdir("/dev/shm", 01777);
	mount("shm", "/dev/shm", "tmpfs", 0, "size=90%");
	chmod("/dev/shm", 01777);
	chmod("/dev/vda", 0666);
	net_up();
	fd = open("/proc/cmdline", O_RDONLY);
	if (read(fd, cmd, sizeof(cmd) - 1) < 0)
		return 1;
	close(fd);
	if ((a = strstr(cmd, "epoch="))) {	/* the VM has no clock */
		struct timespec now = { atol(a + 6), 0 };

		clock_settime(CLOCK_REALTIME, &now);
	}
	setenv("RIG_DNS", "10.0.9.3", 1);
	setvbuf(stdin, NULL, _IONBF, 0);	/* or poll() misses lines already read */
	while (argv[n])
		n++;
	a = strstr(cmd, " -- ");
	for (a = a ? strtok(a + 4, " \n") : NULL; a && n < 63; a = strtok(NULL, " \n"))
		argv[n++] = a;

	umask(0);
	/* first=<seconds>: another system before, cut off after that time as the app does it */
	for (int i = 0; i < n; i++)
		if (sscanf(argv[i], "first=%d", &fd) == 1) {
			char *one[64];
			int k = 0, secs = fd;

			memmove(argv + i, argv + i + 1, (--n - i + 1) * sizeof(*argv));
			for (; argv[k] && strncmp(argv[k], "saltioid.", 9); k++)
				one[k] = !strncmp(argv[k], "initrd=", 7) ? "initrd=/first.img" : argv[k];
			one[k++] = "rdinit=/init";
			one[k] = NULL;
			one[0] = "/first";
			devices();
			pid = launch(one, "stub_exe=/firststub", in);
			sleep(secs);
			say("the first system is cut off");
			kill(pid, SIGKILL);
			waitpid(pid, &st, 0);
			close(in[0]);
			close(in[1]);
			unstick();
			say("the second system starts");
		}
	devices();
	pid = launch(argv, "stub_exe=/stub", in);
	for (;;) {
		struct pollfd p = { 0, POLLIN, 0 };
		int x, y, b;

		if (waitpid(pid, &st, WNOHANG) == pid)
			break;
		if (poll(&p, 1, 500) <= 0 || !fgets(l, sizeof(l), stdin))
			continue;
		l[strcspn(l, "\r")] = 0;
		printf("[dev] > %s", l);
		if (l[0] == '>') {
			if (write(in[1], l + 1, strlen(l + 1)) < 0)
				say("console closed");
		} else if (!strncmp(l, "ctl ", 4)) {
			l[strcspn(l, "\r\n")] = 0;
			ctl(l + 4);
		} else if (!strncmp(l, "files ", 6)) {
			l[strcspn(l, "\r\n")] = 0;
			files(l + 6);
		} else if (!strncmp(l, "shell ", 6)) {
			shell(l + 6);
		} else if (!strncmp(l, "frame", 5)) {
			save();
		} else if (sscanf(l, "pull %d", &x) == 1) {
			pthread_t t;

			if (x && !pulling) {
				pulling = true;
				pthread_create(&t, NULL, output, NULL);
				pthread_detach(t);
			}
			pulling = x;
		} else if (sscanf(l, "key %d", &x) == 1) {
			input_key(x, 1);
			usleep(50000);
			input_key(x, 0);
		} else if (sscanf(l, "tap %d %d", &x, &y) == 2) {
			input_touch(0, x, y, TOUCH_DOWN);
			usleep(100000);
			input_touch(0, x, y, TOUCH_UP);
		} else if (sscanf(l, "mouse %d %d", &x, &y) == 2) {
			input_mouse(x, y);
		} else if (sscanf(l, "point %d %d %d", &x, &y, &b) == 3) {
			input_pointer(x, y, b);
		} else if (sscanf(l, "sizes %d %d %d", &x, &y, &b) == 3) {
			/* one while Linux takes the other, b microseconds apart, tablet last */
			gpu_set_size(x, y, 0, 0);
			usleep(b);
			gpu_set_size(2560, 1600, 0, 0);
		} else if (sscanf(l, "size %d %d", &x, &y) == 2) {
			gpu_set_size(x, y, 0, 0);
		}
	}
	printf("[dev] kernel ended: %s %d\n", WIFEXITED(st) ? "status" : "signal", WIFEXITED(st) ? WEXITSTATUS(st) : WTERMSIG(st));
	fflush(stdout);
	sync();
	reboot(RB_POWER_OFF);
}
