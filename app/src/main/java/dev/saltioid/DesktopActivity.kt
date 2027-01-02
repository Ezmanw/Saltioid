package dev.saltioid

import java.io.File
import android.system.OsConstants
import android.system.Os
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Resources
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DeviceProductInfo
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.Surface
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
import androidx.compose.material3.Surface as M3Surface
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

fun Activity.goFullscreen() {
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window.setDecorFitsSystemWindows(false)
    window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
    window.decorView // before there is one, insetsController throws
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

/** Processor time so far, in ticks: of the system that runs, all of whose programs are processes of this app, and of the app itself. */
data class Load(val at: Long, val system: Long, val app: Long, val busiest: Map<Int, Long>) {
    fun since(b: Load, hz: Long = Os.sysconf(OsConstants._SC_CLK_TCK)): String {
        val s = (at - b.at) / 1e9f * hz
        val one = busiest.maxOfOrNull { (id, t) -> t - (b.busiest[id] ?: t) } ?: 0
        return "processor: %.1f cores for the system, %.1f for its picture; busiest thread %.0f %%".format((system - b.system).coerceAtLeast(0) / s, (app - b.app) / s, one * 100 / s)
    }

    companion object {
        /** User and system time out of a stat file; the name in it may hold anything. */
        fun ticks(stat: String) = stat.substringAfterLast(')').trim().split(' ').let { (it.getOrNull(11)?.toLongOrNull() ?: 0) + (it.getOrNull(12)?.toLongOrNull() ?: 0) }

        private fun read(f: File) = runCatching { ticks(f.readText()) }.getOrDefault(0)

        fun now(): Load {
            val me = android.os.Process.myPid()
            var system = 0L
            File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.forEach { if (it != me) system += read(File("/proc/$it/stat")) }
            val threads = File("/proc/self/task").list().orEmpty().mapNotNull { it.toIntOrNull() }.associateWith { read(File("/proc/self/task/$it/stat")) }
            return Load(System.nanoTime(), system, read(File("/proc/self/stat")), threads)
        }
    }
}

/** How many pictures a second the screen Linux is on can show, as far as it is worth the power. */
fun Context.linuxHz(): Int {
    MirrorHost.client.value?.let { return atMost(MirrorHost.hz, Prefs.fps) }
    return ownHz()
}

/** The same without a tablet. */
fun Context.ownHz(): Int {
    val d = Outside.find(this)?.takeIf { Outside.wanted.value ?: Outside.isMonitor(it) }
        ?: getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return 60
    val most = d.supportedModes.maxOfOrNull { it.refreshRate }?.roundToInt() ?: 60
    val hz = atMost(if (d.displayId == Display.DEFAULT_DISPLAY) allowed(most, Prefs.shown) else most, Prefs.fps)
    return if (Engine.android) minOf(hz, 120) else hz // that image knows no more
}

/** [most] is what a screen has modes for. Android's settings, power saving or heat may keep it below that: then it is what was [shown], 0: not seen yet. */
fun allowed(most: Int, shown: Int) = if (shown in 30..most) shown else most

/**
 * What the screen has to be taken for, when it was taken for [known] and runs at [now]; [drawn]: new pictures in the last second.
 * It slows down by itself when nothing moves, and that is no limit: only slower while there is more to show is one.
 */
fun paced(known: Int, now: Int, drawn: Long) = if (now > known || (now in 30 until known && drawn > now / 2)) now else known

/** What a screen can do, and what the user wants at most (0: all of it). */
fun atMost(screen: Int, wanted: Int) = screen.coerceIn(30, if (wanted == 0) 165 else wanted.coerceIn(30, 165))

/** The slider's places: 0 is what the screen says. */
fun frameRates(screen: Int) = listOf(0) + (listOf(30, 45, 60, 75, 90, 120, 144, 165).filter { it < screen } + screen.coerceIn(30, 165)).distinct()

/** For the screen itself: the slowest of its rates in which each picture lasts equally long, or else the fastest. */
fun screenRate(rates: List<Float>, wanted: Int): Float =
    rates.takeIf { wanted > 0 }?.filter { r -> (r / wanted).let { it > 0.97f && kotlin.math.abs(it - Math.round(it)) < 0.03f * it } }?.minOrNull() ?: rates.maxOrNull() ?: 0f

/** The size of whatever Linux is on, now: a tablet, a monitor or this screen. */
fun Context.linuxMode(): Mode = MirrorHost.client.value
    ?: Outside.find(this)?.takeIf { Outside.wanted.value ?: Outside.isMonitor(it) }?.mode?.run { Mode(physicalWidth, physicalHeight, 0, 0) }
    ?: screenMode()

/** Where [r] is with the phone upright, when it is turned by [rotation] and [w] x [h]: Phosh wants to know it that way. */
fun upright(r: IntArray, rotation: Int, w: Int, h: Int): IntArray {
    val (x, y, rw, rh) = r
    return when (rotation) {
        Surface.ROTATION_90 -> intArrayOf(h - y - rh, x, rh, rw)
        Surface.ROTATION_180 -> intArrayOf(w - x - rw, h - y - rh, rw, rh)
        Surface.ROTATION_270 -> intArrayOf(y, w - x - rw, rh, rw)
        else -> r
    }
}

/** Of a tablet that is the screen: all Linux needs to know, as this phone's camera and corners are not on it. */
fun panelOf(m: Mode): List<String> {
    // Android calls it a tablet from 600 dp on; here only its size in mm says so
    val across = if (minOf(m.mmW, m.mmH) >= 100) 720 else 360
    return listOf("${m.w} ${m.h} ${m.mmW} ${m.mmH} 0 ${(minOf(m.w, m.h).toFloat() / across).roundToInt().coerceAtLeast(1)}")
}

/** The camera and the round corners, for the desktop: "w h mmw mmh radius scale" and a line for each cutout, "x y w h". */
fun Activity.panel(): List<String> {
    MirrorHost.client.value?.let { return panelOf(it) }
    val m = screenMode()
    val d = display
    val monitor = Outside.find(this)?.takeIf { Outside.wanted.value ?: Outside.isMonitor(it) }
    if (monitor != null) return monitor.mode.run { listOf("$physicalWidth $physicalHeight 0 0 0 ${if (physicalHeight >= 2000) 2 else 1}") }
    // Phosh is drawn for 360 across; tablets have room for more
    val across = if (resources.configuration.smallestScreenWidthDp >= 600) 720 else 360
    val scale = (minOf(m.w, m.h).toFloat() / across).roundToInt().coerceAtLeast(1)
    if (d == null) return listOf("${m.w} ${m.h} ${m.mmW} ${m.mmH} 0 $scale")
    val radius = d.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
    val turned = d.rotation == Surface.ROTATION_90 || d.rotation == Surface.ROTATION_270
    val size = if (turned) "${m.h} ${m.w} ${m.mmH} ${m.mmW}" else "${m.w} ${m.h} ${m.mmW} ${m.mmH}"
    return listOf("$size $radius $scale") + d.cutout?.boundingRects.orEmpty().map {
        upright(intArrayOf(it.left, it.top, it.width(), it.height()), d.rotation, m.w, m.h).joinToString(" ")
    }
}

private fun guestPicture() = Native.pictureSize().let { (it shr 32).toInt() to it.toInt() }

fun View.showKeyboard() {
    requestFocus()
    context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
}

/**
 * The screen beside this one, if there is any. The outer screen of a folding phone
 * looks like one to an app but never counts. Recorders and casting tools have
 * invisible ones, so Linux only goes by itself to a monitor that says who made it.
 */
object Outside {
    /** What the user said; null: decide by the display. */
    val wanted = MutableStateFlow<Boolean?>(null)

    fun find(c: Context): Display? {
        val all = c.getSystemService(DisplayManager::class.java).getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).filterNot(::isBuiltIn)
        return all.firstOrNull(::isMonitor) ?: all.firstOrNull()
    }

    /** Android has no public word for it, but gives all of them the same name. */
    private val builtInName by lazy {
        val r = Resources.getSystem()
        r.getIdentifier("display_manager_built_in_display_name", "string", "android").takeIf { it != 0 }?.let(r::getString)
    }

    fun isBuiltIn(name: String, info: DeviceProductInfo?) =
        info?.connectionToSinkType == DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN ||
            name.startsWith(builtInName ?: "Built-in", true) || name.startsWith("Built-in", true)

    private fun isBuiltIn(d: Display) = isBuiltIn(d.name, d.deviceProductInfo)

    fun isMonitor(d: Display) = d.deviceProductInfo != null && !isBuiltIn(d)
}

@Composable
fun Opening(name: String, distro: String) = M3Surface(Modifier.fillMaxSize()) {
    Column(Modifier.padding(32.dp), Arrangement.spacedBy(20.dp, androidx.compose.ui.Alignment.CenterVertically), androidx.compose.ui.Alignment.CenterHorizontally) {
        Badge(distro, 144.dp, busy = true)
        Text("Opening $name", style = MaterialTheme.typography.headlineMedium)
        Text("The first time can take a minute or two.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Linux, fullscreen: here, or on a monitor or tablet with this screen as its touchpad. */
class DesktopActivity : ComponentActivity(), DisplayManager.DisplayListener {
    private lateinit var root: FrameLayout
    private var monitor: Presentation? = null
    private var elsewhere: Boolean? = null
    private var hinge: Rect? = null // across the screen, half opened: a laptop
    private var deck: View? = null
    private val displays by lazy { getSystemService(DisplayManager::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        setContentView(root)
        goFullscreen()
        window.attributes = window.attributes.apply {
            preferredRefreshRate = runCatching { screenRate(display!!.supportedModes.map { it.refreshRate }, Prefs.fps) }.getOrDefault(0f)
        }
        if (Engine.android) holdStill()
        if (savedInstanceState == null) waitForPicture()
        displays.registerDisplayListener(this, null)
        lifecycleScope.launch { Outside.wanted.collect { arrange() } }
        lifecycleScope.launch { MirrorHost.client.collect { arrange() } }
        lifecycleScope.launch {
            WindowInfoTracker.getOrCreate(this@DesktopActivity).windowLayoutInfo(this@DesktopActivity).collect { i ->
                hinge = i.displayFeatures.filterIsInstance<FoldingFeature>()
                    .firstOrNull { it.state == FoldingFeature.State.HALF_OPENED && it.orientation == FoldingFeature.Orientation.HORIZONTAL }?.bounds
                fold()
            }
        }
        if (!Engine.android) lifecycleScope.launch {
            var drawn: String? = null
            var n = 0
            while (true) { // logged out, or the desktop crashed
                delay(3000)
                if (drawn == null && ++n < 40) drawn = Engine.request("RENDERER")?.also { Engine.renderer = it; Engine.log("Linux draws with: $it") }
                if (Engine.desktopEnded()) finish()
            }
        }
        if (!Engine.android) lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { keepPace() }
        }
        if (Prefs.speed) lifecycleScope.launch {
            Native.speed(true)
            var before: Load? = null
            var busy = ""
            while (true) {
                delay(1000)
                val l = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Load.now() }
                before?.let { busy = l.since(it) }
                before = l
                numbers?.text = "${Engine.renderer.ifEmpty { if (Engine.android) "Android 17" else "?" }}\n${Engine.speed.replace("; ", "\n")}\n$busy"
            }
        }
        lifecycleScope.launch { Engine.state.collect { if (it is State.Off || it is State.Stopping || it is State.Failed) finish() } }
    }

    /** Linux draws as many pictures as the screen shows, no matter what its modes promise: more of them are drawn for nothing, and those left out make movement uneven. */
    private suspend fun keepPace() {
        var before = Native.frames()
        var slower = 0
        while (true) {
            delay(1000)
            val drawn = Native.frames() - before
            before += drawn
            if (elsewhere != false) continue
            val d = display ?: continue
            val rates = d.supportedModes.map { it.refreshRate }
            val known = allowed(rates.max().roundToInt(), Prefs.shown)
            val now = d.mode.refreshRate.roundToInt()
            // As slow as the user asked for is no limit of the screen
            val hz = if (now == screenRate(rates, Prefs.fps).roundToInt()) maxOf(known, now) else paced(known, now, drawn)
            slower = if (hz < known) slower + 1 else 0
            if (hz == known || slower in 1..2) continue // for a moment only, as after a touch
            Prefs.shown = hz
            slower = 0
            Engine.log("This screen shows $hz pictures a second now")
            Native.refresh(linuxHz())
        }
    }

    override fun onDestroy() {
        displays.unregisterDisplayListener(this)
        monitor?.dismiss()
        if (Prefs.speed) Native.speed(false)
        super.onDestroy()
    }

    override fun onDisplayAdded(id: Int) = arrange()
    override fun onDisplayRemoved(id: Int) = arrange()
    override fun onDisplayChanged(id: Int) = Unit

    private fun arrange() {
        val d = Outside.find(this)?.takeIf { Outside.wanted.value ?: Outside.isMonitor(it) }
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
        curtain = null
        deck = null
        root.addView(if (away) touchpad() else phone())
        fold()
        if (Prefs.speed && !away) numbers = android.widget.TextView(this).apply {
            textSize = 11f
            setTextColor(android.graphics.Color.WHITE)
            setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
            setPadding(24, 120, 24, 0)
            root.addView(this, FrameLayout.LayoutParams(-1, -2))
        }
        if (waiting && !away) curtain = curtain().also { root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
    }

    /** Something to look at until the desktop has drawn, which can take a minute the first time. */
    private var waiting = false
    private var curtain: View? = null
    private var numbers: android.widget.TextView? = null

    private fun waitForPicture() {
        val before = intent.getLongExtra("frames", -1)
        if (before < 0) return // opened again: it is there
        waiting = true
        lifecycleScope.launch {
            while (Native.frames() < before + FIRST_FRAMES) delay(100)
            waiting = false
            curtain?.animate()?.alpha(0f)?.setDuration(350)?.withEndAction { curtain?.let(root::removeView); curtain = null }
        }
    }

    private fun curtain() = ComposeView(this).apply {
        setContent { SaltioidTheme { Opening(intent.getStringExtra("name").orEmpty(), intent.getStringExtra("distro").orEmpty()) } }
    }

    /** Linux takes the part above the hinge as its whole screen, or all of it. */
    private fun fold() {
        val h = hinge.takeIf { elsewhere == false && !Engine.android } // Android has a keyboard, and one size
        val screen = root.getChildAt(0) ?: return
        deck?.let(root::removeView)
        deck = null
        screen.layoutParams = FrameLayout.LayoutParams(-1, h?.top ?: -1)
        if (h == null) return
        deck = laptopDeck(this).also { root.addView(it, FrameLayout.LayoutParams(-1, -1).apply { topMargin = h.bottom }) }
    }

    private fun phone() = DisplayView(this, GuestInput, ::guestPicture).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                // Or Android guesses from what Linux draws, and a quiet moment would slow the screen down
                runCatching { h.surface.setFrameRate(screenRate(display!!.supportedModes.map { it.refreshRate }, Prefs.fps), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
                Native.setSurface(Native.PHONE, h.surface)
                val m = resources.displayMetrics
                Engine.size(Mode(w, hh, (w / m.xdpi * 25.4f).toInt(), (hh / m.ydpi * 25.4f).toInt()))
            }
            override fun surfaceDestroyed(h: SurfaceHolder) = Native.setSurface(Native.PHONE, null)
        })
        requestFocus()
    }

    private fun here() {
        Outside.wanted.value = false
        MirrorHost.stop()
    }

    private fun touchpad(): View {
        val pad = TouchpadView(this)
        return ComposeView(this).apply {
            setContent { SaltioidTheme { Touchpad(pad, onKeyboard = { pad.showKeyboard() }, onHere = ::here, onClose = ::finish) } }
        }
    }

    private val typist = Typist(GuestInput::key)

    /** Linux gets every key but volume, mute and the like. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (typist.type(e)) return true
        val volume = when (e.keyCode) { KeyEvent.KEYCODE_VOLUME_UP -> Keys.VOLUME_UP; KeyEvent.KEYCODE_VOLUME_DOWN -> Keys.VOLUME_DOWN; else -> 0 }
        if (volume != 0 && Engine.android) {
            if (e.repeatCount == 0) Native.key(volume, e.action == KeyEvent.ACTION_DOWN)
            return true
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.source and android.view.InputDevice.SOURCE_KEYBOARD == 0) {
            if (e.repeatCount == 0) Native.key(Keys.BACK, e.action == KeyEvent.ACTION_DOWN)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        grabSuperKey(has)
        if (!has) typist.releaseAll()
        if (has) Bridge.toGuest() else Bridge.fromGuest()
    }

    // ---- an Android guest ----

    /** Android guests turn their own picture: they are told how this device is held. */
    private fun holdStill() {
        val (w, h) = guestPicture().let { if (it.first > 0) it else androidMode().run { this.w to this.h } }
        requestedOrientation = if (h >= w) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        val m = getSystemService(SensorManager::class.java)
        val hinge = m.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) ?: return
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                angle = e.values[0]
                if (hidden) shut()
            }
            override fun onAccuracyChanged(s: Sensor, a: Int) = Unit
        }
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(o: androidx.lifecycle.LifecycleOwner) {
                hidden = false
                m.registerListener(l, hinge, SensorManager.SENSOR_DELAY_NORMAL)
                if (isShut) Bridge.android?.folded(false)
                isShut = false
            }
            override fun onStop(o: androidx.lifecycle.LifecycleOwner) { hidden = true; shut() }
            override fun onDestroy(o: androidx.lifecycle.LifecycleOwner) = m.unregisterListener(l)
        })
    }

    private var angle = 180f
    private var hidden = false
    private var isShut = false

    private fun shut() {
        if (isShut || angle >= 20) return
        isShut = true
        Bridge.android?.folded(true)
    }
}

/** The whole of an external display. */
private class Monitor(context: Context, display: Display) : Presentation(context, display) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val v = DisplayView(context, GuestInput, ::guestPicture)
        v.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                Native.setSurface(Native.MONITOR, h.surface)
                Engine.size(Mode(w, hh, 0, 0))
            }
            override fun surfaceDestroyed(h: SurfaceHolder) = Native.setSurface(Native.MONITOR, null)
        })
        setContentView(v)
        window?.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent) = super.dispatchGenericMotionEvent(ev)
}

@Composable
private fun Touchpad(pad: View, onKeyboard: () -> Unit, onHere: () -> Unit, onClose: () -> Unit) {
    M3Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Text("Linux is on the other screen. Tap to click, two fingers to scroll or right-click, tap and hold to drag.")
            val timing by MirrorHost.timing.collectAsState()
            val logs by Engine.logs.collectAsState()
            val slow by MirrorHost.slow.collectAsState()
            if (slow && timing.isNotEmpty()) Text("This Wi-Fi is on 2.4 GHz. On 5 or 6 GHz the tablet lags far less.", color = MaterialTheme.colorScheme.error)
            if (timing.isNotEmpty()) {
                val screen = remember(logs) { logs.lastOrNull { "screen: " in it && "per frame" in it }?.substringAfter("screen: ") }
                Text(listOfNotNull(timing, screen).joinToString("\n"), style = MaterialTheme.typography.bodySmall)
            }
            Card(Modifier.fillMaxWidth().weight(1f)) { AndroidView({ pad }, Modifier.fillMaxSize()) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onKeyboard) { Text("Keyboard") }
                FilledTonalButton(onHere) { Text("Show here") }
                FilledTonalButton(onClose) { Text("Close") }
            }
        }
    }
}
