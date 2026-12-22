package dev.saltioid

import android.content.Context
import android.text.InputType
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

/** The guest's display with ten fingers. Nothing is ever drawn on top of it. */
class DisplayView(context: Context, private val sink: InputSink) : SurfaceView(context) {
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

    private fun send(e: MotionEvent, i: Int, action: Int) = sink.touch(
        e.getPointerId(i),
        (e.getX(i) * Native.TOUCH_MAX / width).toInt(),
        (e.getY(i) * Native.TOUCH_MAX / height).toInt(),
        action,
    )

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
                if (dragging) Native.button(Native.BTN_LEFT, true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> fingers = maxOf(fingers, e.pointerCount)
            MotionEvent.ACTION_MOVE -> {
                if (abs(x - x0) > slop || abs(y - y0) > slop) moved = true
                if (e.pointerCount > 1) {
                    Native.scroll((-(x - lx) * 2).toInt(), ((y - ly) * 2).toInt())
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
