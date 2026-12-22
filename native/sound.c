// SPDX-License-Identifier: GPL-2.0-or-later
#include <aaudio/AAudio.h>
#include <pthread.h>
#include <stdio.h>
#include "snd_core.h"
#include "sound.h"

/* Opening and closing takes Android a while: a thread of its own does it, so
 * that neither the card nor AAudio's callbacks ever wait. */
static struct {
	pthread_mutex_t lock;
	pthread_cond_t wake;
	bool up, playing, elsewhere, broken;
	void (*log)(const char *msg);
	void (*away)(const int16_t *s, int frames);
} S = { .lock = PTHREAD_MUTEX_INITIALIZER, .wake = PTHREAD_COND_INITIALIZER };

static void set(bool *what, bool on)
{
	pthread_mutex_lock(&S.lock);
	*what = on;
	pthread_cond_signal(&S.wake);
	pthread_mutex_unlock(&S.lock);
}

static aaudio_data_callback_result_t pull(AAudioStream *s, void *ctx, void *data, int32_t frames)
{
	snd_pull(data, frames);
	return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

/* The headphones came out, say: Android wants a new stream for the new place */
static void lost(AAudioStream *s, void *ctx, aaudio_result_t why) { set(&S.broken, true); }

static AAudioStream *open_output(void)
{
	AAudioStreamBuilder *b;
	AAudioStream *s = NULL;
	aaudio_result_t r = AAudio_createStreamBuilder(&b);

	if (r != AAUDIO_OK)
		return NULL;
	AAudioStreamBuilder_setSampleRate(b, SND_RATE);
	AAudioStreamBuilder_setChannelCount(b, SND_CHANNELS);
	AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
	AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
	AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
	AAudioStreamBuilder_setDataCallback(b, pull, NULL);
	AAudioStreamBuilder_setErrorCallback(b, lost, NULL);
	r = AAudioStreamBuilder_openStream(b, &s);
	AAudioStreamBuilder_delete(b);
	if (r == AAUDIO_OK) {
		/* Two bursts: one plays while the other is filled */
		AAudioStream_setBufferSizeInFrames(s, AAudioStream_getFramesPerBurst(s) * 2);
		r = AAudioStream_requestStart(s);
	}
	if (r != AAUDIO_OK) {
		char m[100];

		snprintf(m, sizeof(m), "sound: %s", AAudio_convertResultToText(r));
		S.log(m);
		if (s)
			AAudioStream_close(s);
		return NULL;
	}
	return s;
}

static void *thread(void *unused)
{
	AAudioStream *s = NULL;
	bool tried = false;	/* once for each time the guest plays */

	pthread_mutex_lock(&S.lock);
	for (;;) {
		bool want = S.playing && !S.elsewhere, broken = S.broken;

		S.broken = false;
		if (broken)
			tried = false;
		if (!want)
			tried = false;
		if (s && (!want || broken)) {
			pthread_mutex_unlock(&S.lock);
			AAudioStream_requestStop(s);
			AAudioStream_close(s);
			s = NULL;
			pthread_mutex_lock(&S.lock);
			continue;
		}
		if (!s && want && !tried) {
			pthread_mutex_unlock(&S.lock);
			s = open_output();
			tried = true;
			pthread_mutex_lock(&S.lock);
			continue;
		}
		pthread_cond_wait(&S.wake, &S.lock);
	}
	return NULL;
}

static void running(bool on) { set(&S.playing, on); }

static void heard(const int16_t *s, int frames)
{
	bool away;

	pthread_mutex_lock(&S.lock);
	away = S.elsewhere;
	pthread_mutex_unlock(&S.lock);
	if (away)
		S.away(s, frames);
}

void sound_elsewhere(bool on) { set(&S.elsewhere, on); }

int sound_start(const char *path, void (*log)(const char *msg), void (*away)(const int16_t *s, int frames))
{
	pthread_t t;

	S.log = log;
	S.away = away;
	if (!S.up && !pthread_create(&t, NULL, thread, NULL))
		S.up = true;
	return snd_start(path, log, running, heard);
}
