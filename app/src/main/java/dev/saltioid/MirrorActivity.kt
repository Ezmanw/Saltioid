package dev.saltioid

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.InetAddress

/** Why there is no picture yet: a title and maybe a line below it. Gone when [text] is empty. */
@Composable
fun Waiting(text: StateFlow<String>) {
    val now by text.collectAsState()
    var last by remember { mutableStateOf(now) } // still there while it fades
    if (now.isNotEmpty()) last = now
    AnimatedVisibility(now.isNotEmpty(), enter = fadeIn(), exit = fadeOut()) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                CircularProgressIndicator(Modifier.padding(bottom = 16.dp).size(64.dp))
                Text(last.substringBefore('\n'), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                last.substringAfter('\n', "").ifEmpty { null }?.let {
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** A tablet as the screen of a phone's Linux. */
class MirrorActivity : ComponentActivity() {
    private var client: MirrorClient? = null
    private val waiting = MutableStateFlow("Connecting to your phone")
    private lateinit var view: DisplayView
    private var wifi: QuickWifi? = null
    private val typist = Typist { code, down -> client?.key(code, down) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        goFullscreen()
        val sink = object : InputSink {
            override fun touch(slot: Int, x: Int, y: Int, action: Int) { client?.touch(slot, x, y, action) }
            override fun key(code: Int, down: Boolean) { client?.key(code, down) }
            override fun pointer(x: Int, y: Int, buttons: Int) { client?.pointer(x, y, buttons) }
            override fun scroll(dx: Int, dy: Int) { client?.scroll(dx, dy) }
        }
        view = DisplayView(this, sink)
        setContentView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(-1, -1))
            addView(ComposeView(context).apply { setContent { SaltioidTheme { Waiting(waiting) } } }, FrameLayout.LayoutParams(-1, -1))
        })
        wifi = QuickWifi(this)
        // The faster the screen, the sooner it shows a frame that has just come; and no TV-like polishing
        window.attributes = window.attributes.apply {
            preferredRefreshRate = runCatching { display?.supportedModes?.maxOfOrNull { it.refreshRate } }.getOrNull() ?: 0f
            preferMinimalPostProcessing = true
        }
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                @Suppress("DEPRECATION") // whole, as an IPv6 address may only work with its network interface
                val address = intent.getSerializableExtra("address") as InetAddress
                // The phone makes its picture for the way this is held now
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
                val mode = Mode(view.width, view.height, 0, 0).let { m ->
                    val d = resources.displayMetrics
                    m.copy(mmW = (m.w / d.xdpi * 25.4f).toInt(), mmH = (m.h / d.ydpi * 25.4f).toInt())
                }
                val hz = (runCatching { display?.supportedModes?.maxOfOrNull { it.refreshRate } }.getOrNull() ?: 60f).toInt()
                fun connect() {
                    client = MirrorClient(address, intent.getIntExtra("port", 0), intent.getStringExtra("code")!!, intent.getStringExtra("phone"), mode, h.surface, hz, ::showCursor, { waiting.value = it }) { why, lost ->
                        runOnUiThread { ended(why, lost, ::connect) }
                    }.also { it.start() }
                }
                connect()
            }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Unit
            override fun surfaceDestroyed(h: SurfaceHolder) {
                gone = true
                client?.stop()
            }
        })
    }

    private var gone = false
    private var giveUpAt = 0L // while it tries to come back

    /** A Wi-Fi that was away for a moment is no reason to start over. */
    private fun ended(why: String?, lost: Boolean, again: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (why == null && lost) giveUpAt = now + 30_000 // it had a picture until now
        if (!gone && lost && now < giveUpAt) {
            if (why == null) Toast.makeText(this, "The connection was lost. Trying again", Toast.LENGTH_SHORT).show()
            view.postDelayed({ if (!gone && !isFinishing) again() }, 700)
            return
        }
        if (why != null && !gone) Toast.makeText(this, if (giveUpAt != 0L) "The phone cannot be reached any more" else why, Toast.LENGTH_LONG).show()
        finish()
    }

    /** Linux' pointer as this tablet's own: it moves with the mouse, not with the video. */
    private fun showCursor(c: IntArray?) {
        val icon = c?.let { runCatching { pointerPicture(it, client?.scale ?: 1f) }.getOrNull() }
        runOnUiThread {
            view.pointerIcon = icon?.let { (b, x, y) -> PointerIcon.create(b, x, y) } ?: PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL)
        }
    }

    override fun dispatchKeyEvent(e: KeyEvent) = typist.type(e) || super.dispatchKeyEvent(e)

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        grabSuperKey(has)
        if (!has) typist.releaseAll()
    }

    override fun onDestroy() {
        wifi?.release()
        super.onDestroy()
    }
}

/** [Native.cursor]'s picture and its hot spot. */
fun pointerPicture(c: IntArray, scale: Float): Triple<Bitmap, Float, Float> {
    val (w, h, x, y) = c
    val px = IntArray(w * h) { i ->
        val p = c[4 + i]
        val a = p ushr 24
        fun part(shift: Int) = if (a == 0) 0 else minOf(255, ((p ushr shift and 255) * 255 + a / 2) / a) shl shift
        a shl 24 or part(16) or part(8) or part(0)
    }
    val b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    val sw = (w * scale).toInt().coerceAtLeast(1)
    val sh = (h * scale).toInt().coerceAtLeast(1)
    return Triple(if (sw == w && sh == h) b else Bitmap.createScaledBitmap(b, sw, sh, true),
        (x * scale).coerceIn(0f, sw - 1f), (y * scale).coerceIn(0f, sh - 1f))
}
