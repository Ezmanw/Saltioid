// SPDX-License-Identifier: GPL-2.0-or-later
#include <aaudio/AAudio.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include "snd_core.h"
#include "sound.h"

/* Opening and closing takes Android a while: a thread of its own does it, so
 * that neither the card nor AAudio's callbacks ever wait. */
static struct {
	pthread_mutex_t lock;
	pthread_cond_t wake;
	bool up, playing, elsewhere, broken, recording, allowed, deaf;
	void (*log)(const char *msg);
	void (*away)(const int16_t *s, int frames);
} S = { .lock = PTHREAD_MUTEX_INITIALIZER, .wake = PTHREAD_COND_INITIALIZER };

/* The same as S.elsewhere, for the callback, which must not wait for the lock */
static atomic_bool away_now;

static void set(bool *what, bool on)
{
	pthread_mutex_lock(&S.lock);
	*what = on;
	pthread_cond_signal(&S.wake);
	pthread_mutex_unlock(&S.lock);
}

static aaudio_data_callback_result_t pull(AAudioStream *s, void *ctx, void *data, int32_t frames)
{
	/* What is taken here is gone for the tablet. Closing the stream takes a while,
	 * and not every Android does it when told: so it ends itself as well */
	if (atomic_load(&away_now)) {
		memset(data, 0, (size_t)frames * SND_CHANNELS * sizeof(int16_t));
		return AAUDIO_CALLBACK_RESULT_STOP;
	}
	snd_pull(data, frames);
	return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static aaudio_data_callback_result_t push(AAudioStream *s, void *ctx, void *data, int32_t frames)
{
	snd_push(data, frames);
	return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void lost_mic(AAudioStream *s, void *ctx, aaudio_result_t why) { set(&S.deaf, true); }

/* The headphones came out, say: Android wants a new stream for the new place */
static void lost(AAudioStream *s, void *ctx, aaudio_result_t why) { set(&S.broken, true); }

static AAudioStream *open_stream(bool mic)
{
	AAudioStreamBuilder *b;
	AAudioStream *s = NULL;
	aaudio_result_t r = AAudio_createStreamBuilder(&b);

	if (r != AAUDIO_OK)
		return NULL;
	AAudioStreamBuilder_setSampleRate(b, SND_RATE);
	AAudioStreamBuilder_setChannelCount(b, mic ? 1 : SND_CHANNELS);
	AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
	AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
	if (mic) {
		AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_INPUT);
		/* without the echo of what Linux plays, for calls */
		AAudioStreamBuilder_setInputPreset(b, AAUDIO_INPUT_PRESET_VOICE_COMMUNICATION);
	} else {
		AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
	}
	AAudioStreamBuilder_setDataCallback(b, mic ? push : pull, NULL);
	AAudioStreamBuilder_setErrorCallback(b, mic ? lost_mic : lost, NULL);
	r = AAudioStreamBuilder_openStream(b, &s);
	AAudioStreamBuilder_delete(b);
	if (r == AAUDIO_OK) {
		/* Two bursts: one plays while the other is filled */
		AAudioStream_setBufferSizeInFrames(s, AAudioStream_getFramesPerBurst(s) * 2);
		r = AAudioStream_requestStart(s);
	}
	if (r != AAUDIO_OK) {
		char m[100];

		snprintf(m, sizeof(m), "%s: %s", mic ? "microphone" : "sound", AAudio_convertResultToText(r));
		S.log(m);
		if (s)
			AAudioStream_close(s);
		return NULL;
	}
	return s;
}

/* Opens and closes one of the two as wanted. Returns true if it had to let go of the lock */
static bool tend(AAudioStream **s, bool *tried, bool want, bool *broken, bool mic)
{
	bool lost = *broken;

	*broken = false;
	if (lost || !want)
		*tried = false;
	if (*s ? want && !lost : !want || *tried)
		return false;
	pthread_mutex_unlock(&S.lock);
	if (*s) {
		AAudioStream_requestStop(*s);
		AAudioStream_close(*s);
		*s = NULL;
	} else {
		*s = open_stream(mic);
		*tried = true;
	}
	pthread_mutex_lock(&S.lock);
	return true;
}

static void *thread(void *unused)
{
	AAudioStream *out = NULL, *in = NULL;
	bool tried_out = false, tried_in = false;	/* once for each time the guest plays or records */

	pthread_mutex_lock(&S.lock);
	for (;;) {
		if (tend(&out, &tried_out, S.playing && !S.elsewhere, &S.broken, false) |
		    tend(&in, &tried_in, S.recording && S.allowed, &S.deaf, true))
			continue;
		pthread_cond_wait(&S.wake, &S.lock);
	}
	return NULL;
}

static void running(bool on) { set(&S.playing, on); }

static void heard(const int16_t *s, int frames)
{
	if (atomic_load(&away_now))
		S.away(s, frames);
}

static void listening(bool on) { set(&S.recording, on); }

void sound_mic(bool on) { set(&S.allowed, on); }

void sound_elsewhere(bool on)
{
	atomic_store(&away_now, on);
	set(&S.elsewhere, on);
}

int sound_start(const char *path, void (*log)(const char *msg), void (*away)(const int16_t *s, int frames))
{
	pthread_t t;

	S.log = log;
	S.away = away;
	if (!S.up && !pthread_create(&t, NULL, thread, NULL))
		S.up = true;
	return snd_start(path, log, running, heard, listening);
}
