// SPDX-License-Identifier: GPL-2.0-or-later
/*
 * Shows the guest's frames and pointer on several surfaces at once. One thread
 * owns an OpenGL ES context; the engine hands it frames and waits only until
 * the pixels are uploaded.
 */
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "screen.h"

static struct {
	pthread_mutex_t lock;
	pthread_cond_t wake, done;
	bool up;
	void (*log)(const char *msg);
	void (*changed)(void);

	/* requests */
	bool want[SCREEN_OUTS];
	ANativeWindow *next[SCREEN_OUTS];
	const void *px;			/* a frame waiting to be uploaded */
	uint32_t w, h, fmt;
	int32_t stride;
	uint32_t *cur;			/* a pointer image waiting, or NULL */
	bool cur_new, cur_moved;
	uint32_t cw, ch;
	int32_t cx, cy;
	bool hold, bare, missed;	/* of the encoder */
	uint32_t *img, iw, ih, hx, hy;	/* the pointer, for screen_cursor() */

	/* the thread's own */
	EGLDisplay dpy;
	EGLConfig cfg;
	EGLContext ctx;
	EGLSurface none, surf[SCREEN_OUTS];
	ANativeWindow *win[SCREEN_OUTS];
	PFNEGLPRESENTATIONTIMEANDROIDPROC stamp;
	GLuint prog, tex, cur_tex;
	GLint u_rect, u_flip, u_bgr;
	uint32_t tw, th;		/* the texture's size */
	bool flip, bgr, have, cur_on;
	unsigned long frames;
} S = { .lock = PTHREAD_MUTEX_INITIALIZER, .wake = PTHREAD_COND_INITIALIZER, .done = PTHREAD_COND_INITIALIZER };

static const char vs[] = "#version 300 es\n"
	"uniform vec4 rect; uniform float flip; out vec2 t;\n"
	"void main() { vec2 p = vec2(gl_VertexID & 1, gl_VertexID >> 1);\n"
	" t = vec2(p.x, mix(p.y, 1.0 - p.y, flip));\n"
	" gl_Position = vec4((rect.xy + p * rect.zw) * vec2(2, -2) + vec2(-1, 1), 0, 1); }";
static const char fs[] = "#version 300 es\n"
	"precision mediump float; uniform sampler2D s; uniform float bgr; in vec2 t; out vec4 c;\n"
	"void main() { vec4 v = texture(s, t); c = bgr > 0.5 ? v.bgra : v; }";

static GLuint shader(GLenum type, const char *src)
{
	GLuint s = glCreateShader(type);
	GLint ok;

	glShaderSource(s, 1, &src, NULL);
	glCompileShader(s);
	glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
	if (!ok) {
		char m[300] = "screen: ";

		glGetShaderInfoLog(s, sizeof(m) - 8, NULL, m + 8);
		S.log(m);
	}
	return s;
}

static GLuint texture(void)
{
	GLuint t;

	glGenTextures(1, &t);
	glBindTexture(GL_TEXTURE_2D, t);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
	return t;
}

static bool gl_start(void)
{
	/* RECORDABLE: the same context draws into the video encoder's surface */
	static const EGLint cfg[] = {
		EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
		EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_RECORDABLE_ANDROID, 1, EGL_NONE,
	};
	static const EGLint ctx[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
	static const EGLint one[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
	EGLint n = 0;

	S.dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
	if (!eglInitialize(S.dpy, NULL, NULL) || !eglChooseConfig(S.dpy, cfg, &S.cfg, 1, &n) || n < 1)
		return false;
	eglBindAPI(EGL_OPENGL_ES_API);
	S.ctx = eglCreateContext(S.dpy, S.cfg, EGL_NO_CONTEXT, ctx);
	S.none = eglCreatePbufferSurface(S.dpy, S.cfg, one);
	if (!eglMakeCurrent(S.dpy, S.none, S.none, S.ctx))
		return false;
	S.stamp = (PFNEGLPRESENTATIONTIMEANDROIDPROC)eglGetProcAddress("eglPresentationTimeANDROID");
	S.prog = glCreateProgram();
	glAttachShader(S.prog, shader(GL_VERTEX_SHADER, vs));
	glAttachShader(S.prog, shader(GL_FRAGMENT_SHADER, fs));
	glLinkProgram(S.prog);
	glUseProgram(S.prog);
	S.u_rect = glGetUniformLocation(S.prog, "rect");
	S.u_flip = glGetUniformLocation(S.prog, "flip");
	S.u_bgr = glGetUniformLocation(S.prog, "bgr");
	S.tex = texture();
	S.cur_tex = texture();
	glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
	return true;
}

static void swap_window(int i)
{
	eglMakeCurrent(S.dpy, S.none, S.none, S.ctx);
	if (S.surf[i])
		eglDestroySurface(S.dpy, S.surf[i]);
	if (S.win[i])
		ANativeWindow_release(S.win[i]);
	S.surf[i] = EGL_NO_SURFACE;
	S.win[i] = S.next[i];
	S.next[i] = NULL;
	if (S.win[i]) {
		S.surf[i] = eglCreateWindowSurface(S.dpy, S.cfg, S.win[i], NULL);
		if (!S.surf[i])
			S.log("screen: a surface could not be used");
		else if (eglMakeCurrent(S.dpy, S.surf[i], S.surf[i], S.ctx))
			eglSwapInterval(S.dpy, 0);	/* one slow output must not hold up the others */
	}
}

/* Called with the lock: the frame is only lent */
static void upload(void)
{
	uint32_t row = (uint32_t)(S.stride < 0 ? -S.stride : S.stride);
	const uint8_t *px = S.px;

	S.flip = S.stride < 0;
	if (S.flip)			/* the lowest address holds the last row */
		px += (ptrdiff_t)(S.h - 1) * S.stride;
	S.bgr = S.fmt == 1 || S.fmt == 2;	/* VIRTIO_GPU_FORMAT_B8G8R8{A8,X8}_UNORM */
	glBindTexture(GL_TEXTURE_2D, S.tex);
	glPixelStorei(GL_UNPACK_ROW_LENGTH, row / 4);
	if (S.tw != S.w || S.th != S.h)
		glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, S.w, S.h, 0, GL_RGBA, GL_UNSIGNED_BYTE, px);
	else
		glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, S.w, S.h, GL_RGBA, GL_UNSIGNED_BYTE, px);
	glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
	S.tw = S.w;
	S.th = S.h;
	S.have = true;
}

static void draw(int i, bool pointer, int32_t cx, int32_t cy, uint32_t cw, uint32_t ch)
{
	EGLint w = 0, h = 0, vw, vh;
	struct timespec t;

	if (!S.surf[i] || !eglMakeCurrent(S.dpy, S.surf[i], S.surf[i], S.ctx))
		return;
	eglQuerySurface(S.dpy, S.surf[i], EGL_WIDTH, &w);
	eglQuerySurface(S.dpy, S.surf[i], EGL_HEIGHT, &h);
	vw = w;
	vh = (EGLint)((int64_t)w * S.th / S.tw);
	if (vh > h) {
		vh = h;
		vw = (EGLint)((int64_t)h * S.tw / S.th);
	}
	glViewport(0, 0, w, h);
	glClearColor(0, 0, 0, 1);
	glClear(GL_COLOR_BUFFER_BIT);
	glViewport((w - vw) / 2, (h - vh) / 2, vw, vh);
	glDisable(GL_BLEND);
	glBindTexture(GL_TEXTURE_2D, S.tex);
	glUniform4f(S.u_rect, 0, 0, 1, 1);
	glUniform1f(S.u_flip, S.flip);
	glUniform1f(S.u_bgr, S.bgr);
	glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
	if (S.cur_on && pointer) {
		glEnable(GL_BLEND);
		glBindTexture(GL_TEXTURE_2D, S.cur_tex);
		glUniform4f(S.u_rect, (float)cx / S.tw, (float)cy / S.th, (float)cw / S.tw, (float)ch / S.th);
		glUniform1f(S.u_flip, 0);
		glUniform1f(S.u_bgr, 1);
		glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
	}
	if (i == SCREEN_ENCODER && S.stamp) {
		clock_gettime(CLOCK_MONOTONIC, &t);
		S.stamp(S.dpy, S.surf[i], t.tv_sec * 1000000000LL + t.tv_nsec);
	}
	eglSwapBuffers(S.dpy, S.surf[i]);
}

static void *thread(void *unused)
{
	bool ok = gl_start();

	if (!ok)
		S.log("screen: OpenGL ES did not start");
	pthread_mutex_lock(&S.lock);
	for (;;) {
		bool dirty = false, moved = false, bare, encode;	/* moved: only the pointer */
		int32_t cx, cy;
		uint32_t cw, ch;

		for (int i = 0; i < SCREEN_OUTS; i++)
			if (S.want[i]) {
				if (ok)
					swap_window(i);
				S.want[i] = false;
				dirty = true;
			}
		if (S.px) {
			if (ok)
				upload();
			S.px = NULL;
			dirty = true;
		}
		if (S.cur_new) {
			S.cur_on = S.cur != NULL;
			if (S.cur && ok) {
				glBindTexture(GL_TEXTURE_2D, S.cur_tex);
				glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, S.cw, S.ch, 0, GL_RGBA, GL_UNSIGNED_BYTE, S.cur);
			}
			free(S.cur);
			S.cur = NULL;
			S.cur_new = false;
			moved = true;
		}
		if (S.cur_moved)
			moved = true;
		S.cur_moved = false;
		cx = S.cx;
		cy = S.cy;
		cw = S.cw;
		ch = S.ch;
		pthread_cond_broadcast(&S.done);
		bare = S.bare;
		if (dirty || (moved && !bare))
			S.missed = true;
		encode = S.missed && !S.hold;
		if (encode)
			S.missed = false;
		if (!dirty && !moved && !encode) {
			pthread_cond_wait(&S.wake, &S.lock);
			continue;
		}
		pthread_mutex_unlock(&S.lock);
		for (int i = 0; ok && S.have && i < SCREEN_OUTS; i++)
			if (i == SCREEN_ENCODER ? encode : dirty || moved)
				draw(i, i != SCREEN_ENCODER || !bare, cx, cy, cw, ch);
		pthread_mutex_lock(&S.lock);
	}
	return NULL;
}

void screen_init(void (*log)(const char *msg), void (*cursor)(void))
{
	pthread_t t;

	S.log = log;
	S.changed = cursor;
	if (!S.up && !pthread_create(&t, NULL, thread, NULL))
		S.up = true;
}

void screen_attach(enum screen_out out, ANativeWindow *win)
{
	pthread_mutex_lock(&S.lock);
	while (S.want[out])
		pthread_cond_wait(&S.done, &S.lock);
	S.next[out] = win;
	S.want[out] = true;
	pthread_cond_signal(&S.wake);
	while (S.want[out])
		pthread_cond_wait(&S.done, &S.lock);
	pthread_mutex_unlock(&S.lock);
}

uint64_t screen_picture(void)
{
	uint64_t r;

	pthread_mutex_lock(&S.lock);
	r = (uint64_t)S.tw << 32 | S.th;
	pthread_mutex_unlock(&S.lock);
	return r;
}

static void set(bool *what, bool on)
{
	pthread_mutex_lock(&S.lock);
	if (*what != on) {
		*what = on;
		if (what == &S.bare)
			S.cur_moved = S.missed = true;	/* with or without it now */
		pthread_cond_signal(&S.wake);
	}
	pthread_mutex_unlock(&S.lock);
}

void screen_hold(bool on) { set(&S.hold, on); }
void screen_bare(bool on) { set(&S.bare, on); }

uint32_t *screen_cursor(uint32_t *w, uint32_t *h, uint32_t *hot_x, uint32_t *hot_y)
{
	uint32_t *p = NULL;

	pthread_mutex_lock(&S.lock);
	if (S.img && (p = malloc((size_t)S.iw * S.ih * 4))) {
		memcpy(p, S.img, (size_t)S.iw * S.ih * 4);
		*w = S.iw;
		*h = S.ih;
		*hot_x = S.hx;
		*hot_y = S.hy;
	}
	pthread_mutex_unlock(&S.lock);
	return p;
}

unsigned long screen_frames(void) { return S.frames; }

static void present(void *ctx, const void *pixels, uint32_t w, uint32_t h, int32_t stride, uint32_t fmt)
{
	pthread_mutex_lock(&S.lock);
	S.px = pixels;
	S.w = w;
	S.h = h;
	S.stride = stride;
	S.fmt = fmt;
	S.frames++;
	pthread_cond_signal(&S.wake);
	while (S.px)
		pthread_cond_wait(&S.done, &S.lock);
	pthread_mutex_unlock(&S.lock);
}

static void log_line(void *ctx, const char *msg) { S.log(msg); }

static void cursor(void *ctx, const void *bgra, uint32_t w, uint32_t h, uint32_t hot_x, uint32_t hot_y)
{
	pthread_mutex_lock(&S.lock);
	free(S.cur);
	S.cur = bgra ? malloc((size_t)w * h * 4) : NULL;
	if (S.cur) {
		memcpy(S.cur, bgra, (size_t)w * h * 4);
		S.cw = w;
		S.ch = h;
	}
	S.cur_new = true;
	free(S.img);
	S.img = S.cur ? malloc((size_t)w * h * 4) : NULL;
	if (S.img) {
		memcpy(S.img, bgra, (size_t)w * h * 4);
		S.iw = w;
		S.ih = h;
		S.hx = hot_x;
		S.hy = hot_y;
	}
	pthread_cond_signal(&S.wake);
	pthread_mutex_unlock(&S.lock);
	if (S.changed)
		S.changed();
}

static void cursor_at(void *ctx, int32_t x, int32_t y)
{
	pthread_mutex_lock(&S.lock);
	S.cur_moved = S.cur_moved || x != S.cx || y != S.cy;
	S.cx = x;
	S.cy = y;
	pthread_cond_signal(&S.wake);
	pthread_mutex_unlock(&S.lock);
}

const struct gpu_sink screen_sink = {
	.present = present, .log = log_line, .cursor = cursor, .cursor_at = cursor_at,
};
