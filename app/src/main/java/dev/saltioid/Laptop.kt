package dev.saltioid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout

/** A key: its label and Linux code, the label with shift, and what it is with Fn held. */
class DeckKey(val label: String, val code: Int, val shifted: String? = null, val fn: DeckKey? = null, val width: Float = 1f)

/** What the keyboard's fingers do. Ctrl, Alt, Shift and Fn also work when tapped before the next key. */
class DeckState(private val send: (Int, Boolean) -> Unit) {
    companion object {
        const val FN = -1
        private val sticky = setOf(FN, Keys.SHIFT, Keys.CTRL, Keys.ALT)
    }

    private val held = HashMap<Int, Boolean>() // modifier under a finger: was another key pressed meanwhile?
    private val latched = HashSet<Int>()
    private val down = HashMap<DeckKey, Int>() // a key goes up as what it went down as

    fun active(code: Int) = code in held || code in latched
    fun pressed(k: DeckKey) = k in down || k.code in held

    private fun out(code: Int, d: Boolean) {
        if (code != FN) send(code, d)
    }

    fun press(k: DeckKey) {
        if (k.code in sticky) {
            if (k.code in held) return
            // A second tap takes the first one back
            held[k.code] = latched.remove(k.code)
            if (held[k.code] == false) out(k.code, true)
            return
        }
        if (k in down) return
        val code = if (active(FN)) k.fn?.code ?: k.code else k.code
        down[k] = code
        for (m in held.keys) held[m] = true
        out(code, true)
    }

    fun release(k: DeckKey) {
        if (k.code in sticky) {
            val used = held.remove(k.code) ?: return
            if (used) out(k.code, false) else latched += k.code
            return
        }
        out(down.remove(k) ?: return, false)
        if (down.isEmpty()) {
            latched.forEach { out(it, false) }
            latched.clear()
        }
    }

    fun releaseAll() {
        down.values.forEach { out(it, false) }
        (held.keys + latched).forEach { out(it, false) }
        down.clear(); held.clear(); latched.clear()
    }
}

/** The keyboard of the laptop mode, US layout. */
class DeckKeyboard(context: Context) : View(context) {
    companion object {
        private fun k(label: String, code: Int, shifted: String? = null, fn: DeckKey? = null, width: Float = 1f) = DeckKey(label, code, shifted, fn, width)
        private fun letters(s: String, codes: Int, fn: Map<Char, DeckKey> = emptyMap()) =
            s.mapIndexed { i, c -> k(c.toString(), codes + i, c.uppercase(), fn[c]) }

        val rows: List<List<DeckKey>> = listOf(
            listOf(k("Esc", 1), k("Tab", 15), k("Ctrl", Keys.CTRL), k("Alt", Keys.ALT), k("Super", Keys.META), k("Del", 111),
                k("←", 105, fn = k("Home", 102)), k("↓", 108, fn = k("PgDn", 109)), k("↑", 103, fn = k("PgUp", 104)), k("→", 106, fn = k("End", 107))),
            "1!2@3#4$5%6^7&8*9(0)".chunked(2).mapIndexed { i, s -> k(s.take(1), 2 + i, s.drop(1), k("F${i + 1}", 59 + i)) },
            letters("qwertyuiop", 16, mapOf('q' to k("`", 41, "~"), 'w' to k("-", 12, "_"), 'e' to k("=", 13, "+"),
                'r' to k("[", 26, "{"), 't' to k("]", 27, "}"), 'y' to k("\\", 43, "|"), 'o' to k("F11", 87), 'p' to k("F12", 88))),
            letters("asdfghjkl", 30) + k(";", 39, ":", k("'", 40, "\"")),
            listOf(k("Shift", Keys.SHIFT, width = 1.5f)) + letters("zxcvbnm", 44) + k("⌫", 14, width = 1.5f),
            listOf(k("Fn", DeckState.FN, width = 1.5f), k(",", 51, "<"), k("", 57, width = 3.5f), k(".", 52, ">"), k("/", 53, "?"), k("Enter", 28, width = 2f)),
        )
    }

    private val state = DeckState { c, d -> Native.key(c, d) }
    private val places = LinkedHashMap<DeckKey, RectF>()
    private val fingers = HashMap<Int, DeckKey>()
    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private fun color(id: Int) = context.getColor(id)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        places.clear()
        val all = rows.size - 0.3f // the first row is lower
        var y = 0f
        rows.forEachIndexed { i, row ->
            val rh = h / all * if (i == 0) 0.7f else 1f
            val unit = w / row.sumOf { it.width.toDouble() }.toFloat()
            var x = 0f
            for (key in row) {
                places[key] = RectF(x, y, x + key.width * unit, y + rh)
                x += key.width * unit
            }
            y += rh
        }
    }

    override fun onDraw(c: Canvas) {
        val fn = state.active(DeckState.FN)
        val shift = state.active(Keys.SHIFT)
        for ((key, r) in places) {
            val shown = if (fn) key.fn ?: key else key
            val on = state.pressed(key) || state.active(key.code)
            val plain = key.shifted != null || key.code == 57
            fill.color = color(if (on) android.R.color.system_accent1_200 else if (plain) android.R.color.system_neutral1_700 else android.R.color.system_neutral2_800)
            val gap = 2.5f * dp
            c.drawRoundRect(r.left + gap, r.top + gap, r.right - gap, r.bottom - gap, 8 * dp, 8 * dp, fill)
            text.color = color(if (on) android.R.color.system_accent1_900 else android.R.color.system_neutral1_50)
            val label = if (shift) shown.shifted ?: shown.label else shown.label
            text.textSize = minOf(r.height() * 0.42f, (if (label.length > 1) 12 else 20) * dp)
            c.drawText(label, r.centerX(), r.centerY() - (text.ascent() + text.descent()) / 2, text)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val id = e.getPointerId(e.actionIndex)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = e.getX(e.actionIndex)
                val y = e.getY(e.actionIndex)
                places.entries.firstOrNull { it.value.contains(x, y) }?.key?.let {
                    fingers[id] = it
                    state.press(it)
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_PRESS)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> fingers.remove(id)?.let {
                if (it !in fingers.values) state.release(it)
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_RELEASE)
            }
            MotionEvent.ACTION_CANCEL -> letGo()
        }
        invalidate()
        return true
    }

    private fun letGo() {
        fingers.clear()
        state.releaseAll()
    }

    /** Nothing stays pressed when the phone is opened with a finger on a key. */
    override fun onDetachedFromWindow() {
        letGo()
        super.onDetachedFromWindow()
    }
}

/** The lower half of a half-opened phone: a keyboard and a touchpad. Linux has the upper half to itself. */
fun laptopDeck(context: Context) = LinearLayout(context).apply {
    val dp = resources.displayMetrics.density
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(context.getColor(android.R.color.system_neutral1_900))
    setPadding((6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (14 * dp).toInt())
    addView(DeckKeyboard(context), LinearLayout.LayoutParams(-1, 0, 3f))
    val pad = TouchpadView(context).apply {
        background = GradientDrawable().apply {
            cornerRadius = 16 * dp
            setColor(context.getColor(android.R.color.system_neutral1_800))
        }
        // Moving the pointer near the edge is not "back"
        addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> v.systemGestureExclusionRects = listOf(Rect(0, 0, r - l, b - t)) }
    }
    addView(pad, LinearLayout.LayoutParams(-1, 0, 2f).apply { setMargins((3 * dp).toInt(), (6 * dp).toInt(), (3 * dp).toInt(), 0) })
}
