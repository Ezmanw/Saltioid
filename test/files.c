// SPDX-License-Identifier: GPL-2.0-or-later
/* guest/files.h on stdin and stdout, for the app's guestFiles test (needs root):
 * gcc -o test/out/files test/files.c; FILES_TEST=$PWD/test/out/files ./gradlew testDebugUnitTest */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include "../guest/files.h"

static bool read_all(int fd, void *b, size_t n)
{
	for (ssize_t r; n; n -= r, b = (char *)b + r)
		if ((r = read(fd, b, n)) <= 0)
			return false;
	return true;
}

static bool write_all(int fd, const void *b, size_t n)
{
	for (ssize_t r; n; n -= r, b = (const char *)b + r)
		if ((r = write(fd == 0 ? 1 : fd, b, n)) <= 0)
			return false;
	return true;
}

int main(int argc, char **argv)
{
	files(0, argv[1]);
	return 0;
}
