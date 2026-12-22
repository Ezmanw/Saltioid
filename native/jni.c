// SPDX-License-Identifier: GPL-2.0-or-later
/* dev.saltioid.Native: Chlorioid's devices, for the app. */
#include <android/log.h>
#include <android/native_window_jni.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include "input_core.h"
#include "net_core.h"
#include "screen.h"
#include "sound.h"
#include "gpu_present.h"
#include "vsock_core.h"

#define F(ret, name) JNIEXPORT ret JNICALL Java_dev_saltioid_Native_##name

static JavaVM *jvm;
static jclass cls;
static jmethodID on_log, on_cursor, on_sound;
static int listen_fd = -1;
static uint32_t width, height;

static void say(const char *msg)
{
	JNIEnv *env;
	bool attached = false;
	jstring s;

	__android_log_write(ANDROID_LOG_INFO, "Saltioid", msg);
	if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
		if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK)
			return;
		attached = true;
	}
	s = (*env)->NewStringUTF(env, msg);
	(*env)->CallStaticVoidMethod(env, cls, on_log, s);
	(*env)->DeleteLocalRef(env, s);
	if (attached)
		(*jvm)->DetachCurrentThread(jvm);
}

static void cursor_changed(void)
{
	JNIEnv *env;
	bool attached = false;

	if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
		if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK)
			return;
		attached = true;
	}
	(*env)->CallStaticVoidMethod(env, cls, on_cursor);
	if (attached)
		(*jvm)->DetachCurrentThread(jvm);
}

/* For the tablet; on the sound card's thread, which stays attached until it ends */
static void sound_away(const int16_t *s, int frames)
{
	JNIEnv *env;
	bool attached = false;
	jbyteArray b;

	if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
		if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK)
			return;
		attached = true;
	}
	b = (*env)->NewByteArray(env, frames * 4);
	if (b) {
		(*env)->SetByteArrayRegion(env, b, 0, frames * 4, (const jbyte *)s);
		(*env)->CallStaticVoidMethod(env, cls, on_sound, b);
		(*env)->DeleteLocalRef(env, b);
	}
	if (attached)
		(*jvm)->DetachCurrentThread(jvm);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
	JNIEnv *env;

	jvm = vm;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
		return -1;
	cls = (*env)->NewGlobalRef(env, (*env)->FindClass(env, "dev/saltioid/Native"));
	on_log = (*env)->GetStaticMethodID(env, cls, "onLog", "(Ljava/lang/String;)V");
	on_cursor = (*env)->GetStaticMethodID(env, cls, "onCursor", "()V");
	on_sound = (*env)->GetStaticMethodID(env, cls, "onSound", "([B)V");
	screen_init(say, cursor_changed);
	return JNI_VERSION_1_6;
}

static void *serve(void *arg)
{
	int fd = listen_fd;

	gpu_serve(fd, width, height, &screen_sink);
	return NULL;
}

/* Sockets for one guest in dir. display: with screen, input and the agent's channel */
F(jint, start)(JNIEnv *env, jclass c, jstring dir, jboolean display, jint w, jint h, jboolean gpu3d)
{
	static pthread_t gpu;
	static bool running;
	const char *d = (*env)->GetStringUTFChars(env, dir, NULL);
	char p[200];
	int r = 0;

#define AT(name) (snprintf(p, sizeof(p), "%s/" name, d), p)
	if (running) {		/* it ends with the previous guest's kernel */
		pthread_join(gpu, NULL);
		running = false;
	}
	if (display) {
		if (listen_fd >= 0)
			close(listen_fd);
		listen_fd = gpu_listen(AT("gpu"));
		r = listen_fd < 0 ? listen_fd : 0;
		width = w;
		height = h;
		gpu_allow_3d(gpu3d);
		if (!r)
			r = input_start(INPUT_TOUCH, AT("touch"), say);
		if (!r)
			r = input_start(INPUT_KEYBOARD, AT("kbd"), say);
		if (!r)
			r = input_start(INPUT_MOUSE, AT("mouse"), say);
		if (!r)		/* volume, power, back: Android looks for them on this one */
			r = input_start(INPUT_KEYS, AT("keys"), say);
		if (!r)
			r = input_start(INPUT_POINTER, AT("pointer"), say);
		if (!r)
			r = vsock_start(AT("vsock"), say);
		if (!r)
			r = sound_start(AT("snd"), say, sound_away);
		if (!r)
			r = pthread_create(&gpu, NULL, serve, NULL) ? -EAGAIN : 0;
		running = !r;
	}
	if (!r)
		r = net_start(AT("net"), say);
	(*env)->ReleaseStringUTFChars(env, dir, d);
	return r;
}

/* Only the agent's channel */
F(jint, startFiles)(JNIEnv *env, jclass c, jstring dir)
{
	const char *d = (*env)->GetStringUTFChars(env, dir, NULL);
	char p[200];
	int r = vsock_start(AT("vsock"), say);

	(*env)->ReleaseStringUTFChars(env, dir, d);
	return r;
}

F(void, setSurface)(JNIEnv *env, jclass c, jint out, jobject surface)
{
	if (out >= 0 && out < SCREEN_OUTS)
		screen_attach(out, surface ? ANativeWindow_fromSurface(env, surface) : NULL);
}

F(void, setSize)(JNIEnv *env, jclass c, jint w, jint h, jint mmw, jint mmh) { gpu_set_size(w, h, mmw, mmh); }
F(void, refresh)(JNIEnv *env, jclass c, jint hz) { gpu_set_refresh(hz); }
F(void, keepOnGpu)(JNIEnv *env, jclass c, jboolean on) { gpu_allow_share(on); }
F(void, speed)(JNIEnv *env, jclass c, jboolean on) { present_often(on); }
F(void, soundAway)(JNIEnv *env, jclass c, jboolean on) { sound_elsewhere(on); }
F(void, microphone)(JNIEnv *env, jclass c, jboolean on) { sound_mic(on); }
F(void, touch)(JNIEnv *env, jclass c, jint slot, jint x, jint y, jint action) { input_touch(slot, x, y, action); }
F(void, key)(JNIEnv *env, jclass c, jint code, jboolean down) { input_key(code, down); }
F(void, mouse)(JNIEnv *env, jclass c, jint dx, jint dy)
{
	screen_bare(false);	/* moved from here: the other end cannot know where it is */
	input_mouse(dx, dy);
}
F(void, pointer)(JNIEnv *env, jclass c, jint x, jint y, jint buttons) { input_pointer(x, y, buttons); }
F(void, hold)(JNIEnv *env, jclass c, jboolean on) { screen_hold(on); }
F(void, again)(JNIEnv *env, jclass c) { screen_again(); }
F(void, bare)(JNIEnv *env, jclass c, jboolean on) { screen_bare(on); }

/* width, height, hot x, hot y, then the pixels; NULL: none */
F(jintArray, cursor)(JNIEnv *env, jclass c)
{
	uint32_t s[4], *p = screen_cursor(&s[0], &s[1], &s[2], &s[3]);
	jintArray a = p ? (*env)->NewIntArray(env, 4 + s[0] * s[1]) : NULL;

	if (a) {
		(*env)->SetIntArrayRegion(env, a, 0, 4, (jint *)s);
		(*env)->SetIntArrayRegion(env, a, 4, s[0] * s[1], (jint *)p);
	}
	free(p);
	return a;
}
F(void, button)(JNIEnv *env, jclass c, jint code, jboolean down) { input_button(code, down); }
F(void, scroll)(JNIEnv *env, jclass c, jint dx, jint dy) { input_scroll(dx, dy); }
F(jint, vsockConnect)(JNIEnv *env, jclass c, jint port) { return vsock_connect(port); }
F(jlong, pictureSize)(JNIEnv *env, jclass c) { return (jlong)screen_picture(); }
F(jlong, frames)(JNIEnv *env, jclass c) { return (jlong)screen_frames(); }
