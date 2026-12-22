/* SPDX-License-Identifier: GPL-2.0-or-later */
#ifndef SALTIOID_SCREEN_H
#define SALTIOID_SCREEN_H
#include <android/native_window.h>
#include <stdbool.h>
#include <stdint.h>
#include "gpu_core.h"

/* Everywhere the guest's display is shown, each scaled to fit. */
enum screen_out { SCREEN_PHONE, SCREEN_MONITOR, SCREEN_ENCODER, SCREEN_OUTS };

extern const struct gpu_sink screen_sink;
/* cursor: its image has changed; called on the engine's thread */
void screen_init(void (*log)(const char *msg), void (*cursor)(void));
/* Takes over the caller's reference; NULL detaches. When it returns, the
 * previous window is no longer used. */
void screen_attach(enum screen_out out, ANativeWindow *win);
/* The encoder's picture: hold it while the network is behind (it then gets the
 * newest frame), and leave the pointer out when the other end draws its own */
void screen_hold(bool on);
void screen_bare(bool on);
/* The encoder gets the last picture once more */
void screen_again(void);
/* The pointer's image, premultiplied 0xAARRGGBB, to free(); NULL: hidden, or part of the frame */
uint32_t *screen_cursor(uint32_t *w, uint32_t *h, uint32_t *hot_x, uint32_t *hot_y);
unsigned long screen_frames(void);
uint64_t screen_picture(void);		/* width << 32 | height of the last frame */
#endif
