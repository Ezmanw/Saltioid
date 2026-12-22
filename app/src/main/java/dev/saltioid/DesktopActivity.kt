package dev.saltioid

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

fun Activity.goFullscreen() {
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window.setDecorFitsSystemWindows(false)
    window.insetsController?.apply {
        hide(WindowInsets.Type.systemBars())
        systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

fun Context.screenMode(): Mode {
    val b = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    val m = resources.displayMetrics
    return Mode(b.width(), b.height(), (b.width() / m.xdpi * 25.4f).toInt(), (b.height() / m.ydpi * 25.4f).toInt())
}

fun View.showKeyboard() {
    requestFocus()
    context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
}

/** Linux, fullscreen: here, or on a monitor or tablet with this screen as its touchpad. */
class DesktopActivity : ComponentActivity(), DisplayManager.DisplayListener {
    private lateinit var root: FrameLayout
    private var monitor: Presentation? = null
    private var elsewhere: Boolean? = null
    private val displays by lazy { getSystemService(DisplayManager::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        setContentView(root)
        goFullscreen()
        displays.registerDisplayListener(this, null)
        lifecycleScope.launch { MirrorHost.client.collect { arrange() } }
        lifecycleScope.launch { Engine.state.collect { if (it is State.Off || it is State.Failed) finish() } }
    }

    override fun onDestroy() {
        displays.unregisterDisplayListener(this)
        monitor?.dismiss()
        super.onDestroy()
    }

    override fun onDisplayAdded(id: Int) = arrange()
    override fun onDisplayRemoved(id: Int) = arrange()
    override fun onDisplayChanged(id: Int) = Unit

    private fun arrange() {
        val d = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()
        if (monitor != null && monitor?.display?.displayId != d?.displayId) {
            monitor?.dismiss()
            monitor = null
        }
        if (d != null && monitor == null) {
            monitor = runCatching { Monitor(this, d).apply { show() } }.getOrNull()
        }
        val away = monitor != null || MirrorHost.client.value != null
        if (away == elsewhere) return
        elsewhere = away
        root.removeAllViews()
        root.addView(if (away) touchpad() else phone())
    }

    private fun phone() = DisplayView(this, GuestInput).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                Native.setSurface(Native.PHONE, h.surface)
                val m = resources.displayMetrics
                Native.setSize(w, hh, (w / m.xdpi * 25.4f).toInt(), (hh / m.ydpi * 25.4f).toInt())
            }
            override fun surfaceDestroyed(h: SurfaceHolder) = Native.setSurface(Native.PHONE, null)
        })
        requestFocus()
    }

    private fun touchpad(): View {
        val pad = TouchpadView(this)
        return ComposeView(this).apply {
            setContent { SaltioidTheme { Touchpad(pad, onKeyboard = { pad.showKeyboard() }, onClose = ::finish) } }
        }
    }

    /** Linux gets every key but volume, mute and the like. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.source and android.view.InputDevice.SOURCE_KEYBOARD == 0) {
            if (e.repeatCount == 0) Native.key(Keys.BACK, e.action == KeyEvent.ACTION_DOWN)
            return true
        }
        val code = if (e.isSystem) 0 else Keys.of(e)
        if (code == 0) return super.dispatchKeyEvent(e)
        if (e.repeatCount > 0) return true // the desktop repeats keys itself
        // On-screen keyboards say "capital A" without ever pressing shift
        val shift = e.isShiftPressed && e.scanCode == 0 && code != Keys.SHIFT
        if (shift && e.action == KeyEvent.ACTION_DOWN) Native.key(Keys.SHIFT, true)
        Native.key(code, e.action == KeyEvent.ACTION_DOWN)
        if (shift && e.action == KeyEvent.ACTION_UP) Native.key(Keys.SHIFT, false)
        return true
    }
}

/** The whole of an external display. */
private class Monitor(context: Context, display: Display) : Presentation(context, display) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val v = DisplayView(context, GuestInput)
        v.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                Native.setSurface(Native.MONITOR, h.surface)
                Native.setSize(w, hh, 0, 0)
            }
            override fun surfaceDestroyed(h: SurfaceHolder) = Native.setSurface(Native.MONITOR, null)
        })
        setContentView(v)
        window?.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent) = super.dispatchGenericMotionEvent(ev)
}

@Composable
private fun Touchpad(pad: View, onKeyboard: () -> Unit, onClose: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Text("Linux is on the other screen. Tap to click, two fingers to scroll or right-click, tap and hold to drag.")
            Card(Modifier.fillMaxWidth().weight(1f)) { AndroidView({ pad }, Modifier.fillMaxSize()) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onKeyboard) { Text("Keyboard") }
                FilledTonalButton(onClose) { Text("Back to Saltioid") }
            }
        }
    }
}
