package dev.saltioid

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** As Android numbers it: [status] 2 charging, 3 discharging, 5 full; [plugged] 1 charger, 2 USB, 4 wireless. */
data class Battery(val percent: Int, val status: Int, val plugged: Int) {
    val linux get() = listOf("$percent", when (status) { 2 -> "charging"; 5 -> "full"; 4 -> "not-charging"; else -> "discharging" }, if (plugged != 0) "on" else "off")
}

/** What this device and the system that runs on it share: the battery and the clipboard. */
object Bridge {
    private val scope = CoroutineScope(Dispatchers.IO)
    private var receiver: BroadcastReceiver? = null
    @Volatile var android: AndroidLink? = null
        private set
    @Volatile private var last: String? = null // the same text on both sides
    private var seen = 0L

    fun start(c: Context, link: AndroidLink?) {
        android = link
        last = null
        seen = 0
        var sent: Battery? = null
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                if (level < 0) return
                val b = Battery(level * 100 / scale, i.getIntExtra(BatteryManager.EXTRA_STATUS, 3), i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
                if (b == sent) return
                sent = b
                if (link != null) link.battery(b) else scope.launch { Engine.request("BATTERY", *b.linux.toTypedArray()) }
            }
        }.also { c.registerReceiver(it, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
    }

    fun stop(c: Context) {
        receiver?.let { runCatching { c.unregisterReceiver(it) } }
        receiver = null
        android = null
    }

    private fun board() = App.app.getSystemService(ClipboardManager::class.java)

    /** The desktop comes into view: Android only lets an app look at the clipboard then. */
    fun toGuest() {
        if (!Prefs.clipboard) return
        val b = board()
        val about = b.primaryClipDescription ?: return
        // Reading makes Android show a message, so only when there is something new
        if (about.timestamp == seen || !(about.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || about.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML))) return
        seen = about.timestamp
        val t = runCatching { b.primaryClip?.getItemAt(0)?.coerceToText(App.app)?.toString() }.getOrNull()?.takeIf { it.isNotEmpty() && it != last && it.length < 120_000 } ?: return
        last = t
        val a = android
        if (a != null) a.clip(t) else scope.launch {
            // A desktop that is only just starting has no clipboard yet
            for (n in 1..20) {
                if (last != t || !Engine.running || Engine.request("CLIPSET", t) == "OK") return@launch
                delay(3000)
            }
        }
    }

    /** It goes out of view: Linux is asked what was copied. Android guests say so by themselves. */
    fun fromGuest() {
        if (!Prefs.clipboard || android != null) return
        scope.launch { Engine.request("CLIPGET")?.let(::toPhone) }
    }

    fun toPhone(t: String) {
        if (!Prefs.clipboard || t.isEmpty() || t == last) return
        last = t
        Handler(Looper.getMainLooper()).post {
            runCatching {
                board().setPrimaryClip(ClipData.newPlainText("Linux", t))
                seen = board().primaryClipDescription?.timestamp ?: seen
            }
        }
    }
}

/** A desktop on its way into a system that runs: guest/add does it, and says how far it is. */
object Adding {
    data class Now(val system: String, val desktop: String, val percent: Int, val text: String, val failed: Boolean = false)

    val state = MutableStateFlow<Now?>(null)
    private val scope = CoroutineScope(Dispatchers.IO)

    /** "37 Unpacking foot", "done" or "failed <why>" */
    fun read(s: String, before: Now): Now? = when {
        s == "done" -> null
        s.startsWith("failed") -> before.copy(text = s.removePrefix("failed").trim(), failed = true)
        else -> before.copy(percent = s.substringBefore(' ').toIntOrNull() ?: before.percent, text = s.substringAfter(' ', before.text))
    }

    suspend fun start(sys: LinuxSystem, d: Desktop) {
        if (state.value?.failed == false) return
        var now = Now(sys.id, d.name, 0, "Starting")
        state.value = now
        val a = Engine.request("ADD", sys.distro, d.id)
        if (a != "OK") {
            state.value = now.copy(text = a?.removePrefix("ERR ") ?: "Linux does not answer", failed = true)
            return
        }
        scope.launch {
            delay(1500) // what it said last time is gone by then
            while (true) {
                if ((Engine.state.value as? State.Ready)?.id != sys.id) { state.value = null; return@launch }
                val s = Engine.request("ADDING")
                if (s != null) {
                    val n = read(s, now)
                    state.value = n
                    if (n == null) { Engine.lookAgain(); return@launch }
                    if (n.failed) return@launch
                    now = n
                }
                delay(1000)
            }
        }
    }
}
