// SPDX-License-Identifier: GPL-2.0-or-later
/* What the things that programs do all the time cost in here, each with the
 * kernel's waiting as it was (sleep at once) and as it is (watch first). */
#include <pthread.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>

#define SPIN "/sys/module/kernel/parameters/uml_spin_us"

static double now_us(void)
{
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1e6 + t.tv_nsec / 1e3;
}

static double t_call(void)
{
	double t = now_us();

	for (int i = 0; i < 5000; i++)
		syscall(SYS_getppid);
	return (now_us() - t) / 5000;
}

static double t_clock(void)
{
	double t = now_us();
	struct timespec s;

	for (int i = 0; i < 5000; i++)
		clock_gettime(CLOCK_MONOTONIC, &s);
	return (now_us() - t) / 5000;
}

static double fill(int fd)
{
	size_t n = 8 << 20;
	double t = now_us();
	char *p = mmap(NULL, n, PROT_READ | PROT_WRITE, fd < 0 ? MAP_PRIVATE | MAP_ANONYMOUS : MAP_SHARED, fd, 0);

	if (p == MAP_FAILED)
		return 0;
	for (size_t i = 0; i < n; i += 4096)
		p[i] = 1;
	/* None may be missing, mixed up or anything but new */
	for (size_t i = 0; i < n; i += 4096)
		if (p[i] != 1 || p[i + 1] || p[i + 4095])
			return -1;
	munmap(p, n);
	return (now_us() - t) / (n / 4096);
}

static double t_page(void)
{
	return fill(-1);
}

/* What programs draw their windows into */
static double t_window(void)
{
	int fd = memfd_create("speed", MFD_CLOEXEC);
	double t = ftruncate(fd, 8 << 20) ? 0 : fill(fd);

	close(fd);
	return t;
}

/* There and back between two programs, as between an app and the display */
static double t_talk(void)
{
	int a[2], b[2], k = 1500;
	double t;
	char c = 0;
	pid_t pid;

	if (pipe(a) || pipe(b))
		return 0;
	pid = fork();
	if (!pid) {
		for (int i = 0; i < k; i++)
			if (read(a[0], &c, 1) != 1 || write(b[1], &c, 1) != 1)
				break;
		_exit(0);
	}
	t = now_us();
	for (int i = 0; i < k; i++)
		if (write(a[1], &c, 1) != 1 || read(b[0], &c, 1) != 1)
			break;
	t = (now_us() - t) / k;
	waitpid(pid, NULL, 0);
	close(a[0]); close(a[1]); close(b[0]); close(b[1]);
	return t;
}

static double t_fork(void)
{
	double t = now_us();

	for (int i = 0; i < 30; i++) {
		pid_t pid = fork();

		if (!pid)
			_exit(0);
		waitpid(pid, NULL, 0);
	}
	return (now_us() - t) / 30;
}

static void *work(void *unused)
{
	volatile unsigned long x = 1;

	for (long i = 0; i < 60000000; i++)
		x = x * 3 + 1;
	return NULL;
}

/* How much more four get done than one: threads of one program, or four programs */
static double t_four(bool threads)
{
	pthread_t t[4];
	double one = now_us(), four;

	work(NULL);
	one = now_us() - one;
	four = now_us();
	for (int i = 0; i < 4; i++)
		if (threads)
			pthread_create(&t[i], NULL, work, NULL);
		else if (!fork())
			work(NULL), _exit(0);
	for (int i = 0; i < 4; i++)
		if (threads)
			pthread_join(t[i], NULL);
		else
			wait(NULL);
	return 4 * one / (now_us() - four);
}

static void spin(const char *us)
{
	int fd = open(SPIN, O_WRONLY | O_CLOEXEC);

	if (fd >= 0) {
		if (write(fd, us, strlen(us)) < 0)
			perror(SPIN);
		close(fd);
	}
}

/* The middle one of five */
static double mid(double (*f)(void))
{
	double v[5];

	for (int i = 0; i < 5; i++) {
		int k = i;
		double x = f();

		for (; k && v[k - 1] > x; k--)
			v[k] = v[k - 1];
		v[k] = x;
	}
	return v[2];
}

static void speed(int fd)
{
	static const struct { const char *name; double (*f)(void); } all[] = {
		{ "Ask the kernel", t_call }, { "Read the clock", t_clock }, { "New memory, 4 KB", t_page },
		{ "New picture, 4 KB", t_window },
		{ "Program to program", t_talk }, { "Start a program", t_fork },
	};
	char was[16] = "20";
	int s = open(SPIN, O_RDONLY | O_CLOEXEC);
	bool can = s >= 0;

	if (can) {
		ssize_t n = read(s, was, sizeof(was) - 1);

		was[n > 0 ? n : 0] = 0;
		close(s);
	}
	for (size_t i = 0; i < sizeof(all) / sizeof(*all); i++) {
		double a, b;

		spin("0");
		a = mid(all[i].f);
		spin(was);
		b = mid(all[i].f);
		say(fd, "%s\t%.1f\t%.1f\n", all[i].name, a, can ? b : a);
	}
	say(fd, "Four programs\t%.1f\n", t_four(false));
	say(fd, "Four threads\t%.1f\n", t_four(true));
}
