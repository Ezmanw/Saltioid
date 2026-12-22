/* SPDX-License-Identifier: GPL-2.0-or-later */
#ifndef SALTIOID_SCREEN_H
#define SALTIOID_SCREEN_H
#include <android/native_window.h>
#include <stdint.h>
#include "gpu_core.h"

/* Everywhere the guest's display is shown, each scaled to fit. */
enum screen_out { SCREEN_PHONE, SCREEN_MONITOR, SCREEN_ENCODER, SCREEN_OUTS };

extern const struct gpu_sink screen_sink;
void screen_init(void (*log)(const char *msg));
/* Takes over the caller's reference; NULL detaches. When it returns, the
 * previous window is no longer used. */
void screen_attach(enum screen_out out, ANativeWindow *win);
unsigned long screen_frames(void);
uint64_t screen_picture(void);		/* width << 32 | height of the last frame */
#endif
