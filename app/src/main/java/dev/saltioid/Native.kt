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
    /** For a system that only lends out its files. */
    external fun startFiles(dir: String): Int
    external fun setSurface(out: Int, surface: Surface?)
    external fun setSize(w: Int, h: Int, mmW: Int, mmH: Int)
    /** How many pictures a second the display can show. */
    external fun refresh(hz: Int)
    /** Whether the system may hear the microphone. */
    external fun microphone(on: Boolean)
    /** Before start: finished frames go to the screen without passing the CPU, if the phone can. */
    external fun keepOnGpu(on: Boolean)
    external fun touch(slot: Int, x: Int, y: Int, action: Int)
    external fun key(code: Int, down: Boolean)
    external fun mouse(dx: Int, dy: Int)
    external fun button(code: Int, down: Boolean)
    /** A mouse at a place on the screen, 0..TOUCH_MAX; bit n of [buttons]: BTN_LEFT + n. */
    external fun pointer(x: Int, y: Int, buttons: Int)

    /** Holds the encoder's picture back; it then goes on with the newest frame. */
    external fun hold(on: Boolean)

    /** Gives the encoder the last picture once more. */
    external fun again()

    /** Leaves the pointer out of the encoder's picture. */
    external fun bare(on: Boolean)

    /** The pointer: width, height, hot x, hot y, then premultiplied ARGB. */
    external fun cursor(): IntArray?
    external fun scroll(dx: Int, dy: Int)
    external fun vsockConnect(port: Int): Int
    external fun frames(): Long

    /** Width shl 32 or height of the last frame, 0 before the first. */
    external fun pictureSize(): Long

    @JvmStatic
    fun onLog(line: String) = Engine.log(line)

    /** The log says every second how long frames take. */
    external fun speed(on: Boolean)

    /** Linux' sound comes to [onSound] and not out of this device. */
    external fun soundAway(on: Boolean)

    @JvmStatic
    fun onSound(pcm: ByteArray) = MirrorHost.sound(pcm)

    @JvmStatic
    fun onCursor() = MirrorHost.cursorChanged()
}
