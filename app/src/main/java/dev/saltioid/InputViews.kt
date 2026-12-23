package dev.saltioid

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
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

    /** A mouse, placed like a touch; bit n of [buttons] is BTN_LEFT + n. */
    fun pointer(x: Int, y: Int, buttons: Int)

    /** 120 for each notch, up and right. */
    fun scroll(dx: Int, dy: Int)
}

object GuestInput : InputSink {
    override fun touch(slot: Int, x: Int, y: Int, action: Int) = Native.touch(slot, x, y, action)
    override fun key(code: Int, down: Boolean) = Native.key(code, down)
    override fun pointer(x: Int, y: Int, buttons: Int) = Native.pointer(x, y, buttons)
    override fun scroll(dx: Int, dy: Int) = Native.scroll(dx, dy)
}

/** A keyboard's keys as Linux knows them. */
class Typist(private val send: (Int, Boolean) -> Unit) {
    private val down = LinkedHashSet<Int>()

    private fun key(code: Int, d: Boolean) {
        if (if (d) down.add(code) else down.remove(code)) send(code, d)
    }

    /** false: not a key for Linux, such as volume. */
    fun type(e: KeyEvent): Boolean {
        // Android's stand-in for a mouse's right button, which arrives by itself as well
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        // Tablet keyboards may call Esc "back"
        val esc = e.keyCode == KeyEvent.KEYCODE_BACK && e.scanCode == 1
        val code = if (esc) 1 else if (e.isSystem) 0 else Keys.of(e)
        if (code == 0) return false
        if (e.repeatCount > 0) return true // the desktop repeats keys itself
        // On-screen keyboards say "capital A" without ever pressing shift
        val shift = e.isShiftPressed && e.scanCode == 0 && code != Keys.SHIFT && Keys.SHIFT !in down
        if (shift && e.action == KeyEvent.ACTION_DOWN) send(Keys.SHIFT, true)
        key(code, e.action == KeyEvent.ACTION_DOWN)
        if (shift && e.action == KeyEvent.ACTION_DOWN) send(Keys.SHIFT, false)
        return true
    }

    /** Whoever takes the keyboard away does not say which keys are let go. */
    fun releaseAll() {
        down.reversed().forEach { send(it, false) }
        down.clear()
    }
}

/** Samsung lets an app have the Super key, which opens the launcher otherwise. */
fun Activity.grabSuperKey(on: Boolean) {
    runCatching {
        val c = Class.forName("com.samsung.android.view.SemWindowManager")
        c.getMethod("requestMetaKeyEvent", ComponentName::class.java, Boolean::class.javaPrimitiveType)
            .invoke(c.getMethod("getInstance").invoke(null), componentName, on)
    }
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

/**
 * What a tablet of w x h sends, as a place on the guest's picture: an Android keeps
 * its own shape there, with bars beside it.
 */
fun pastBars(type: Int, v: IntArray, w: Int, h: Int, pw: Int, ph: Int) {
    val i = when (type) { SecureChannel.TOUCH -> 1; SecureChannel.POINTER -> 0; else -> return }
    if (v.size < i + 2 || pw <= 0 || ph <= 0 || Math.abs(pw.toLong() * h - ph.toLong() * w) * 100 <= pw.toLong() * h) return
    val (x, y) = onPicture(v[i].toFloat() * w / Native.TOUCH_MAX, v[i + 1].toFloat() * h / Native.TOUCH_MAX, w, h, pw, ph)
    v[i] = x
    v[i + 1] = y
}

/** The guest's display with ten fingers. Nothing is ever drawn on top of it. */
class DisplayView(context: Context, private val sink: InputSink, private val picture: () -> Pair<Int, Int> = { 0 to 0 }) : SurfaceView(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // Linux has its own pointer; a second one would only confuse
        pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER) // at once, not with the next frame
    }

    private var lx = 0f
    private var ly = 0f
    private var sweeping = false

    private fun isMouse(e: MotionEvent) = e.isFromSource(InputDevice.SOURCE_MOUSE) && e.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS

    private fun mouse(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                sink.scroll((e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120).toInt(), (e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120).toInt())
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> return true // also comes before every click
        }
        // Two fingers on a touchpad: Android makes it a finger dragging the page
        val sweep = Build.VERSION.SDK_INT >= 34 && e.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE
        if (sweep || sweeping) {
            if (e.actionMasked == MotionEvent.ACTION_MOVE && sweeping) sink.scroll((-(e.x - lx) * 2).toInt(), ((e.y - ly) * 2).toInt())
            sweeping = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
            lx = e.x
            ly = e.y
            return true
        }
        val (w, h) = picture()
        val (x, y) = onPicture(e.x, e.y, width, height, w, h)
        // Android counts them in Linux' order: left, right, middle, back, forward
        val held = if (e.actionMasked == MotionEvent.ACTION_CANCEL) 0 else e.buttonState and 31
        val pressed = e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE
        sink.pointer(x, y, if (held == 0 && pressed) 1 else held)
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent) = if (isMouse(e)) mouse(e) else super.onGenericMotionEvent(e)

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

    private var four = false

    /** Four fingers put down at once are for this device: they open its keyboard. Linux is told that they were none. */
    private fun keyboardTap(e: MotionEvent): Boolean {
        if (four) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                four = false
                if (e.actionMasked == MotionEvent.ACTION_UP && e.eventTime - e.downTime < 600) onKeyboard(this)
            }
            return true
        }
        if (e.actionMasked != MotionEvent.ACTION_POINTER_DOWN || e.pointerCount != 4 || e.eventTime - e.downTime > 250) return false
        four = true
        for (i in 0 until e.pointerCount) if (i != e.actionIndex) send(e, i, Native.CANCEL)
        return true
    }

    var onKeyboard: (View) -> Unit = { it.showKeyboard() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (isMouse(e)) return mouse(e)
        if (keyboardTap(e)) return true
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

    // A mouse cannot reach the other screen by itself, so take its movements
    private fun takeMouse(e: MotionEvent): Boolean {
        val mouse = e.isFromSource(InputDevice.SOURCE_MOUSE) && e.device?.supportsSource(InputDevice.SOURCE_TOUCHPAD) != true
        if (mouse && !hasPointerCapture()) requestPointerCapture()
        return mouse
    }

    override fun onGenericMotionEvent(e: MotionEvent) = takeMouse(e) || super.onGenericMotionEvent(e)

    private var held = 0

    override fun onCapturedPointerEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) return false
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            Native.scroll((e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120).toInt(), (e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120).toInt())
            return true
        }
        if (e.actionMasked == MotionEvent.ACTION_MOVE || e.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            restX += (0 until e.historySize).sumOf { e.getHistoricalX(it).toDouble() }.toFloat() + e.x
            restY += (0 until e.historySize).sumOf { e.getHistoricalY(it).toDouble() }.toFloat() + e.y
            Native.mouse(restX.toInt(), restY.toInt())
            restX -= restX.toInt()
            restY -= restY.toInt()
        }
        hold(e.buttonState and 31)
        return true
    }

    private fun hold(buttons: Int) {
        for (i in 0..4) if ((buttons xor held) shr i and 1 != 0) Native.button(Native.BTN_LEFT + i, buttons shr i and 1 != 0)
        held = buttons
    }

    override fun onPointerCaptureChange(has: Boolean) {
        super.onPointerCaptureChange(has)
        if (!has) hold(0)
    }

    private fun click(button: Int) {
        feel(HapticFeedbackConstants.CONTEXT_CLICK)
        Native.button(button, true)
        Native.button(button, false)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (takeMouse(e)) return true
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
