package dev.saltioid

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.util.Base64
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** A shell in the guest (agent port 5001), drawn by xterm.js. */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class TerminalView(context: android.content.Context, private val user: String, private val password: String, private val onEnd: (String?) -> Unit) : WebView(context) {
    private val ui = Handler(Looper.getMainLooper())
    private val out = Executors.newSingleThreadExecutor()
    private var fd: ParcelFileDescriptor? = null
    private var writer: ParcelFileDescriptor.AutoCloseOutputStream? = null

    private fun frame(type: Int, body: ByteArray) {
        runCatching {
            out.execute {
                runCatching {
                    for (part in body.asList().chunked(32768)) {
                        writer?.write(ByteBuffer.allocate(3 + part.size).put(type.toByte()).putShort(part.size.toShort()).put(part.toByteArray()).array())
                    }
                }
            }
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun input(s: String) = frame(0, s.toByteArray())

        @JavascriptInterface
        fun size(cols: Int, rows: Int) = frame(1, ByteBuffer.allocate(4).putShort(cols.toShort()).putShort(rows.toShort()).array())

        @JavascriptInterface
        fun ready(cols: Int, rows: Int) {
            thread(name = "terminal") {
                val n = Native.vsockConnect(5001)
                if (n < 0) return@thread end("Linux does not answer")
                val p = ParcelFileDescriptor.adoptFd(n)
                fd = p
                writer = ParcelFileDescriptor.AutoCloseOutputStream(p)
                val why = runCatching {
                    writer!!.write("SHELL\n$user\n$password\n$cols $rows\n".toByteArray())
                    val r = ParcelFileDescriptor.AutoCloseInputStream(p)
                    val first = StringBuilder()
                    while (true) {
                        val c = r.read()
                        if (c < 0 || c == '\n'.code) break
                        first.append(c.toChar())
                    }
                    if (first.toString() != "OK") return@runCatching first.removePrefix("ERR ").toString().ifEmpty { "The terminal did not start" }
                    val b = ByteArray(32768)
                    while (true) {
                        val k = r.read(b)
                        if (k <= 0) break
                        val s = Base64.encodeToString(b, 0, k, Base64.NO_WRAP)
                        ui.post { evaluateJavascript("out('$s')", null) }
                    }
                    null
                }.getOrNull()
                end(why)
            }
        }

        private fun end(why: String?) { ui.post { onEnd(why) } }
    }

    init {
        // Anything else and the page believes it has no height
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        settings.javaScriptEnabled = true
        addJavascriptInterface(Bridge(), "app")
        loadUrl("file:///android_asset/term/index.html")
    }

    /** As for a password that is shown: a keyboard that holds words back to correct them makes xterm.js type letters twice. */
    override fun onCreateInputConnection(info: EditorInfo): InputConnection? = super.onCreateInputConnection(info)?.also {
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    fun close() {
        out.shutdownNow()
        thread { runCatching { fd?.close() } }
        destroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(title: String, user: String, password: String, onClose: (String?) -> Unit) {
    BackHandler { onClose(null) }
    Scaffold(topBar = {
        TopAppBar({ Text(title) }, navigationIcon = {
            IconButton({ onClose(null) }) { Icon(Icons.Default.Close, "Close the terminal") }
        })
    }) { pad ->
        AndroidView(
            { TerminalView(it, user, password, onClose) },
            Modifier.fillMaxSize().padding(pad).imePadding(),
            onRelease = { it.close() },
        )
    }
}
