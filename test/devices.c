// SPDX-License-Identifier: GPL-2.0-or-later
/* For EngineTest: dev.saltioid.Native without any devices. */
#include <jni.h>
#define F(ret, name) JNIEXPORT ret JNICALL Java_dev_saltioid_Native_##name
F(jint, start)(JNIEnv *e, jobject c, jstring d, jboolean display, jint w, jint h, jboolean g) { return 0; }
F(jint, startFiles)(JNIEnv *e, jobject c, jstring d) { return 0; }
F(void, setSize)(JNIEnv *e, jobject c, jint w, jint h, jint a, jint b) { }
F(void, refresh)(JNIEnv *e, jobject c, jint hz) { }
F(void, microphone)(JNIEnv *e, jobject c, jboolean on) { }
F(void, keepOnGpu)(JNIEnv *e, jobject c, jboolean on) { }
F(jint, vsockConnect)(JNIEnv *e, jobject c, jint port) { return -1; }
F(jlong, frames)(JNIEnv *e, jobject c) { return 0; }
