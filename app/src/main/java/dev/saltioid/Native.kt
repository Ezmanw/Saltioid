package dev.saltioid

import android.view.Surface

/** Chlorioid's devices (native/jni.c). */
object Native {
    const val PHONE = 0
    const val MONITOR = 1
    const val ENCODER = 2

    const val MOVE = 0
    const val DOWN = 1
    const val UP = 2
    const val CANCEL = 3
    const val TOUCH_MAX = 32767
    const val BTN_LEFT = 0x110
    const val BTN_RIGHT = 0x111

    init { System.loadLibrary("saltioid") }

    external fun start(dir: String, display: Boolean, w: Int, h: Int, gpu: Boolean): Int
    external fun setSurface(out: Int, surface: Surface?)
    external fun setSize(w: Int, h: Int, mmW: Int, mmH: Int)
    external fun touch(slot: Int, x: Int, y: Int, action: Int)
    external fun key(code: Int, down: Boolean)
    external fun mouse(dx: Int, dy: Int)
    external fun button(code: Int, down: Boolean)
    external fun scroll(dx: Int, dy: Int)
    external fun vsockConnect(port: Int): Int
    external fun frames(): Long

    /** Width shl 32 or height of the last frame, 0 before the first. */
    external fun pictureSize(): Long

    @JvmStatic
    fun onLog(line: String) = Engine.log(line)
}
