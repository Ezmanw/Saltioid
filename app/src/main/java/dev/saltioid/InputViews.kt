package dev.saltioid

import android.content.Context
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlin.math.abs

/** Where input goes: the guest here, or the phone when this device is its mirror. */
interface InputSink {
    fun touch(slot: Int, x: Int, y: Int, action: Int)
    fun key(code: Int, down: Boolean)
}

object GuestInput : InputSink {
    override fun touch(slot: Int, x: Int, y: Int, action: Int) = Native.touch(slot, x, y, action)
    override fun key(code: Int, down: Boolean) = Native.key(code, down)
}

/**
 * A point of the view as one of the touchscreen. A picture of another shape has
 * black bars beside it, as native/screen.c draws it; pw = 0: it fills the view.
 */
fun onPicture(x: Float, y: Float, w: Int, h: Int, pw: Int, ph: Int): Pair<Int, Int> {
    var vw = w.toFloat()
    var vh = h.toFloat()
    if (pw > 0 && ph > 0) {
        vh = vw * ph / pw
        if (vh > h) {
            vh = h.toFloat()
            vw = vh * pw / ph
        }
    }
    fun at(p: Float, size: Float, all: Int) = ((p - (all - size) / 2) * Native.TOUCH_MAX / size).toInt().coerceIn(0, Native.TOUCH_MAX)
    return at(x, vw, w) to at(y, vh, h)
}

/** The guest's display with ten fingers. Nothing is ever drawn on top of it. */
class DisplayView(context: Context, private val sink: InputSink, private val picture: () -> Pair<Int, Int> = { 0 to 0 }) : SurfaceView(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    // On-screen keyboards then send plain keys
    override fun onCheckIsTextEditor() = true
    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        info.inputType = InputType.TYPE_NULL
        info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return BaseInputConnection(this, false)
    }

    private fun send(e: MotionEvent, i: Int, action: Int) {
        val (w, h) = picture()
        val (x, y) = onPicture(e.getX(i), e.getY(i), width, height, w, h)
        sink.touch(e.getPointerId(i), x, y, action)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> send(e, e.actionIndex, Native.DOWN)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> send(e, e.actionIndex, Native.UP)
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) send(e, i, Native.MOVE)
            MotionEvent.ACTION_CANCEL -> for (i in 0 until e.pointerCount) send(e, i, Native.CANCEL)
        }
        return true
    }
}

/** The phone while Linux is on another screen: a touchpad. */
class TouchpadView(context: Context) : View(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var x0 = 0f
    private var y0 = 0f
    private var lx = 0f
    private var ly = 0f
    private var restX = 0f
    private var restY = 0f
    private var fingers = 0
    private var moved = false
    private var dragging = false
    private var lastTap = 0L
    private var scrolled = 0f
    private val notch = 24 * resources.displayMetrics.density

    private fun feel(what: Int) = performHapticFeedback(what)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true
    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        info.inputType = InputType.TYPE_NULL
        return BaseInputConnection(this, false)
    }

    private fun click(button: Int) {
        feel(HapticFeedbackConstants.CONTEXT_CLICK)
        Native.button(button, true)
        Native.button(button, false)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
        val y = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x0 = x; y0 = y
                fingers = 1
                moved = false
                // A tap and then a finger that stays: drag
                dragging = e.eventTime - lastTap < 250
                scrolled = 0f
                if (dragging) {
                    feel(HapticFeedbackConstants.LONG_PRESS)
                    Native.button(Native.BTN_LEFT, true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> fingers = maxOf(fingers, e.pointerCount)
            MotionEvent.ACTION_MOVE -> {
                if (abs(x - x0) > slop || abs(y - y0) > slop) moved = true
                if (e.pointerCount > 1) {
                    Native.scroll((-(x - lx) * 2).toInt(), ((y - ly) * 2).toInt())
                    scrolled += abs(x - lx) + abs(y - ly) // like a wheel
                    if (scrolled >= notch) {
                        scrolled %= notch
                        feel(HapticFeedbackConstants.CLOCK_TICK)
                    }
                } else if (moved && fingers == 1) {
                    restX += (x - lx) * 1.4f
                    restY += (y - ly) * 1.4f
                    Native.mouse(restX.toInt(), restY.toInt())
                    restX -= restX.toInt()
                    restY -= restY.toInt()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    Native.button(Native.BTN_LEFT, false)
                    feel(HapticFeedbackConstants.CONTEXT_CLICK)
                } else if (!moved) {
                    click(if (fingers > 1) Native.BTN_RIGHT else Native.BTN_LEFT)
                    if (fingers == 1) lastTap = e.eventTime
                }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) Native.button(Native.BTN_LEFT, false)
        }
        lx = x
        ly = y
        // The fingers' centre jumps when their number changes
        if (e.actionMasked == MotionEvent.ACTION_POINTER_UP || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val left = (0 until e.pointerCount).filter { e.actionMasked == MotionEvent.ACTION_POINTER_DOWN || it != e.actionIndex }
            lx = left.map { e.getX(it) }.average().toFloat()
            ly = left.map { e.getY(it) }.average().toFloat()
        }
        return true
    }
}
