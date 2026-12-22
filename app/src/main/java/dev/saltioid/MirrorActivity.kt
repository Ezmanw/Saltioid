package dev.saltioid

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.net.InetAddress

/** A tablet as the screen of a phone's Linux. */
class MirrorActivity : ComponentActivity() {
    private var client: MirrorClient? = null
    private lateinit var view: DisplayView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        goFullscreen()
        val sink = object : InputSink {
            override fun touch(slot: Int, x: Int, y: Int, action: Int) { client?.touch(slot, x, y, action) }
            override fun key(code: Int, down: Boolean) { client?.key(code, down) }
        }
        view = DisplayView(this, sink)
        setContentView(view)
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
                client = MirrorClient(address, intent.getIntExtra("port", 0), intent.getStringExtra("code")!!, mode, h.surface) { why ->
                    runOnUiThread {
                        if (why != null) Toast.makeText(this@MirrorActivity, why, Toast.LENGTH_LONG).show()
                        finish()
                    }
                }.also { it.start() }
            }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Unit
            override fun surfaceDestroyed(h: SurfaceHolder) { client?.stop() }
        })
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = if (e.isSystem) 0 else Keys.of(e)
        if (code == 0) return super.dispatchKeyEvent(e)
        if (e.repeatCount == 0) client?.key(code, e.action == KeyEvent.ACTION_DOWN)
        return true
    }
}
