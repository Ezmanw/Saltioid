/* SPDX-License-Identifier: GPL-2.0-or-later */
/*
 * The system's files for the app, on vsock port 5002, as its first user would
 * see them. One request per connection: <user> <op> <path> [<second path>],
 * each ended by a zero byte; "~" at the start of a path is the user's home.
 *   LIST, STAT     OK\0, then for each file: "<d|f> <size> <mtime> <w|r>\t<name>\0"
 *   MKDIR, CREATE, DELETE, RENAME    OK\0
 *   OPEN           second field r, w (makes it empty) or rw. OK\0, then any number of
 *                  u8 op (0 read, 1 write, 2 size, 3 truncate, 4 sync), u64 offset,
 *                  u32 length [data], answered by s64 result [data]; big endian
 * Anything else is an errno as text, then a zero byte.
 */
#include <endian.h>
#include <ftw.h>
#include <grp.h>

#define FILES_MAX (1 << 20)

static bool read_all(int fd, void *b, size_t n);
static bool write_all(int fd, const void *b, size_t n);

static bool field(int fd, char *b, size_t max)
{
	for (size_t n = 0; n < max; n++) {
		if (read(fd, b + n, 1) != 1)
			return false;
		if (!b[n])
			return true;
	}
	return false;
}

static bool answer(int fd, int err)
{
	char b[16];

	return write_all(fd, b, (err ? snprintf(b, sizeof(b), "%d", err) : snprintf(b, sizeof(b), "OK")) + 1) && !err;
}

/* Not getpwnam(): the C library in here is not the system's own */
static bool find_user(const char *user, uid_t *uid, gid_t *gid, char *home, size_t max)
{
	char line[1024], *f[7], *s;
	FILE *p = fopen("/etc/passwd", "re");
	bool ok = false;
	int i;

	while (p && !ok && fgets(line, sizeof(line), p)) {
		line[strcspn(line, "\n")] = 0;
		for (s = line, i = 0; i < 7 && s; i++)
			f[i] = strsep(&s, ":");
		if (i < 6 || strcmp(f[0], user))
			continue;
		*uid = strtoul(f[2], NULL, 10);
		*gid = strtoul(f[3], NULL, 10);
		snprintf(home, max, "%s", f[5]);
		ok = *uid && *home == '/';
	}
	if (p)
		fclose(p);
	return ok;
}

static bool describe(int fd, const char *path, const char *name)
{
	struct stat st;
	char b[400];
	int n;

	if (stat(path, &st) && lstat(path, &st))
		return true;
	if (!S_ISDIR(st.st_mode) && !S_ISREG(st.st_mode) && !S_ISLNK(st.st_mode))
		return true;	/* reading a device or a pipe could wait for ever */
	n = snprintf(b, sizeof(b), "%c %lld %lld %c\t%s", S_ISDIR(st.st_mode) ? 'd' : 'f', (long long)st.st_size,
		     (long long)st.st_mtime, access(path, W_OK) ? 'r' : 'w', name);
	return n >= (int)sizeof(b) || write_all(fd, b, n + 1);
}

static int remove_one(const char *p, const struct stat *st, int what, struct FTW *f)
{
	return remove(p) ? -1 : 0;
}

static void serve_file(int fd, int file)
{
	static uint8_t buf[FILES_MAX];
	uint8_t h[13];

	while (read_all(fd, h, sizeof(h))) {
		uint64_t off;
		uint32_t len;
		int64_t r = 0, be;
		struct stat st;

		memcpy(&off, h + 1, 8);
		memcpy(&len, h + 9, 4);
		off = be64toh(off);
		len = be32toh(len);
		if (len > FILES_MAX || (h[0] == 1 && !read_all(fd, buf, len)))
			return;
		if (h[0] <= 1)
			for (uint32_t n = 0; n < len; r = n) {
				ssize_t k = h[0] ? pwrite(file, buf + n, len - n, off + n) : pread(file, buf + n, len - n, off + n);

				if (k < 0 && !n)
					r = -1;
				if (k <= 0)
					break;
				n += k;
			}
		else if (h[0] == 2)
			r = fstat(file, &st) ? -1 : st.st_size;
		else
			r = h[0] == 3 ? ftruncate(file, off) : fsync(file);
		if (r < 0)
			r = -errno;
		be = htobe64(r);
		if (!write_all(fd, &be, 8) || (!h[0] && r > 0 && !write_all(fd, buf, r)))
			return;
	}
}

static void files(int fd, const char *root)
{
	static char user[80], op[16], arg[2][4200], path[2][8400], home[1024];
	uid_t uid = -1;
	gid_t gid = -1;
	int two, i, f = -1, flags;

	if (!field(fd, user, sizeof(user)) || !field(fd, op, sizeof(op)) || !field(fd, arg[0], sizeof(arg[0])))
		return;
	two = !strcmp(op, "RENAME") || !strcmp(op, "OPEN");
	if (two && !field(fd, arg[1], sizeof(arg[1])))
		return;
	if (chroot(root) || chdir("/") || !find_user(user, &uid, &gid, home, sizeof(home)) ||
	    setgroups(0, NULL) || setgid(gid) || setuid(uid)) {
		answer(fd, EACCES);
		return;
	}
	umask(022);
	for (i = 0; i <= two; i++) {
		if (arg[i][0] == '~' && (!arg[i][1] || arg[i][1] == '/'))
			snprintf(path[i], sizeof(path[i]), "%s%s", home, arg[i] + 1);
		else
			snprintf(path[i], sizeof(path[i]), "%s", arg[i]);
	}
	if (!strcmp(op, "LIST")) {
		DIR *d = opendir(path[0]);
		struct dirent *e;

		if (!answer(fd, d ? 0 : errno) || chdir(path[0]))
			return;
		while ((e = readdir(d)))
			if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..") && !describe(fd, e->d_name, e->d_name))
				return;
	} else if (!strcmp(op, "STAT")) {
		const char *name = strrchr(path[0], '/');

		if (answer(fd, access(path[0], F_OK) ? errno : 0))
			describe(fd, path[0], name ? name + 1 : path[0]);
	} else if (!strcmp(op, "MKDIR")) {
		answer(fd, mkdir(path[0], 0755) ? errno : 0);
	} else if (!strcmp(op, "CREATE")) {
		f = open(path[0], O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0644);
		answer(fd, f < 0 ? errno : 0);
	} else if (!strcmp(op, "DELETE")) {	/* does not follow links out of the folder */
		answer(fd, nftw(path[0], remove_one, 32, FTW_DEPTH | FTW_PHYS) ? errno : 0);
	} else if (!strcmp(op, "RENAME")) {
		answer(fd, !access(path[1], F_OK) ? EEXIST : rename(path[0], path[1]) ? errno : 0);
	} else if (!strcmp(op, "OPEN")) {
		struct stat st;

		flags = arg[1][0] == 'w' ? O_RDWR | O_TRUNC : arg[1][1] ? O_RDWR : O_RDONLY;
		f = stat(path[0], &st) ? -1 : S_ISREG(st.st_mode) ? open(path[0], flags | O_CLOEXEC) : (errno = EINVAL, -1);
		if (f < 0 && flags != O_RDONLY && errno == EACCES)	/* may be write only */
			f = open(path[0], (flags & ~O_ACCMODE) | O_WRONLY | O_CLOEXEC);
		if (answer(fd, f < 0 ? errno : 0))
			serve_file(fd, f);
	} else {
		answer(fd, ENOSYS);
	}
}
