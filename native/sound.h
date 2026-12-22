/* SPDX-License-Identifier: GPL-2.0-or-later */
#ifndef SALTIOID_SOUND_H
#define SALTIOID_SOUND_H
#include <stdbool.h>
#include <stdint.h>

/* The guest's sound card on the phone's speaker, headphones or whatever Android plays to. */
int sound_start(const char *path, void (*log)(const char *msg), void (*away)(const int16_t *s, int frames));
/* Not here but to away(), 10 ms at a time: a tablet plays it */
void sound_elsewhere(bool on);
#endif
