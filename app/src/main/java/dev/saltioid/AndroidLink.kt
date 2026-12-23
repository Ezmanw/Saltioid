package dev.saltioid

import android.app.Activity
import android.content.Context
import android.graphics.Point
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.OrientationEventListener
import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** An Android that runs: this device's battery, network, vibration, sensors, clipboard and the shape of its screen, for the guest. */
class AndroidLink(private val c: Context, private val s: LinuxSystem) {
    private val work = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "android-link").apply { isDaemon = true } }
    private val prefs = c.getSharedPreferences("android-${s.id}", Context.MODE_PRIVATE)
    @Volatile private var stopped = false
    @Volatile var booted = false
        private set
    private val clip = object { @Volatile var wire: ClipWire? = null; @Volatile var last: String? = null }

    fun start(ready: () -> Unit) {
        channel("vibration", 3000) { Haptics(c).serve() }
        channel("clipboard", 2000) {
            if (!Prefs.clipboard) return@channel
            connect(5562)?.let { fd ->
                fd.use {
                    val w = ClipWire(ParcelFileDescriptor.AutoCloseInputStream(it.dup()), ParcelFileDescriptor.AutoCloseOutputStream(it.dup())) { t -> Bridge.toPhone(t) }
                    clip.wire = w
                    clip.last?.let(w::set)
                    w.serve()
                }
            }
        }
        channel("sensors", 2000) { motion() }
        soon { waitForBoot(ready) }
    }

    fun stop() {
        stopped = true
        runCatching { c.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        work.shutdownNow()
    }

    private fun connect(port: Int): ParcelFileDescriptor? = Native.vsockConnect(port).takeIf { it >= 0 }?.let(ParcelFileDescriptor::adoptFd)

    /** Something of its own that is tried again whenever it ends. */
    private fun channel(name: String, pause: Long, body: () -> Unit) = thread(name = "android-$name", isDaemon = true) {
        while (!stopped) {
            runCatching { body() }
            Thread.sleep(pause)
        }
    }

    private fun soon(ms: Long = 0, what: () -> Unit) {
        try {
            work.schedule({ if (!stopped) runCatching(what).onFailure { Engine.log("android: $it") } }, ms, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) { /* it has ended */ }
    }

    private fun run(what: String, command: String): String? = try {
        Adb.shell(command).also { if (it.isNotEmpty()) Engine.log("android: $what: ${it.take(600)}") }
    } catch (e: IOException) {
        Engine.log("android: $what failed: ${e.message}")
        null
    }

    private fun once(what: String, command: String) {
        if (!prefs.getBoolean(what, false) && run(what, command) != null) prefs.edit().putBoolean(what, true).apply()
    }

    private fun waitForBoot(ready: () -> Unit) {
        while (!stopped) {
            if (runCatching { Adb.shell("getprop sys.boot_completed") }.getOrNull() == "1") break
            Thread.sleep(700)
        }
        if (stopped) return
        booted = true
        ready()
        // This device decides when the screen sleeps, and its keyboard is no reason to hide the guest's own
        run("settings", "settings put system screen_off_timeout 2147483647; settings put global stay_on_while_plugged_in 15; " +
            "settings put secure show_ime_with_hard_keyboard 1")
        // The most expensive thing Android draws. Once: its developer options can turn it back on
        once("blur off", "settings put global disable_window_blurs 1")
        battery?.let(::battery)
        watchNetwork()
        shape()
        if (s.root) AndroidImage(c).rootApp?.let { if (!prefs.getBoolean("root app", false) && install(it) == null) prefs.edit().putBoolean("root app", true).apply() }
    }

    // ---- battery ----

    private var battery: Battery? = null
    private var batterySent = emptyList<String>()

    fun battery(b: Battery) {
        battery = b
        if (!booted) return
        soon {
            // Each counts at once, and a battery that is there, empty and not charging turns
            // Android off: so the charge first and never 0, and that it is there last
            val v = b.android()
            if (v != batterySent && run("battery", v.joinToString("; ") { "dumpsys battery $it" }) != null) batterySent = v
        }
    }

    private fun Battery.android(): List<String> = listOf("set level ${percent.coerceAtLeast(1)}", "set status $status", "set ac ${if (plugged == 1) 1 else 0}",
        "set usb ${if (plugged == 2) 1 else 0}", "set wireless ${if (plugged == 4) 1 else 0}", "set present 1")

    // ---- network: the guest's Wi-Fi is this device's connection ----

    @Volatile private var net = ""
    private var netSent = ""
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, k: NetworkCapabilities) = net(if (k.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "free" else "metered")
        override fun onLost(n: Network) = net("offline")
    }

    private fun watchNetwork() {
        val m = c.getSystemService(ConnectivityManager::class.java)
        if (m.activeNetwork == null) net("offline")
        m.registerDefaultNetworkCallback(network)
    }

    private fun net(now: String) {
        if (now == net) return
        net = now
        // Between Wi-Fi and mobile data there is a moment without either
        soon(if (now == "offline") 4000 else 0) {
            if (now != net || now == netSent) return@soon
            val r = run("network $now", if (now == "offline") {
                "if [ \"$(settings get global wifi_on)\" != 0 ]; then cmd wifi set-wifi-enabled disabled; echo turned off; fi"
            } else {
                // Only what was turned off from here comes back on, not what was turned off in the guest
                (if (prefs.getBoolean("wifi off", true)) "cmd wifi set-wifi-enabled enabled; " else "") +
                    "cmd netpolicy set metered-network VirtWifi ${now == "metered"}"
            }) ?: return@soon
            if (now != "offline") prefs.edit().putBoolean("wifi off", false).apply()
            else if ("turned off" in r) prefs.edit().putBoolean("wifi off", true).apply()
            netSent = now
        }
    }

    // ---- the camera and the round corners ----

    private val tag = "%08x".format(System.currentTimeMillis().toInt())
    private var shapeSent: String? = null
    private var shapeTries = 0
    private var shapes = 1

    private fun shape() {
        val e = Engine.edges ?: return
        val body = "top=${e[0]} bottom=- rt=${e[1]} rb=${e[2]} pad=${e[3]}"
        if (body == shapeSent || !booted) return
        // The kernel's arguments said it already. Asking again has it checked, which can fail on a busy guest
        if (shapeSent == null && shapeTries == 0) {
            if (run("screen shape at boot", "getprop sys.kernarium.edges.boot")?.startsWith("applied") == true) { shapeSent = body; return }
            shapeTries = 1
            return soon(45_000, ::shape)
        }
        val prefix = "v=1 n=$tag g=${shapes++} "
        // One that failed is refused from then on; with a corner a pixel rounder it is another
        val b = if (shapeTries < 2) body else body.replace(" rt=${e[1]} ", " rt=${e[1].toInt() + shapeTries - 1} ")
        run("screen shape", "settings put global kernarium_display_edges ${Adb.quote(prefix + "m=a " + b)}")
        soon(20_000) {
            val r = run("screen shape's answer", "getprop sys.kernarium.edges.state").orEmpty()
            if (r.startsWith(prefix) && "s=applied" in r) { shapeTries = 1; shapeSent = body } else if (shapeTries++ < 4) soon(30_000, ::shape)
        }
    }

    // ---- clipboard ----

    fun clip(text: String) {
        clip.last = text
        runCatching { clip.wire?.set(text) }
    }

    // ---- sensors ----

    private fun motion() {
        val fd = connect(5556) ?: return
        val m = c.getSystemService(SensorManager::class.java)
        val t = HandlerThread("android-motion").apply { start() }
        val h = Handler(t.looper)
        val out = ParcelFileDescriptor.AutoCloseOutputStream(fd.dup())
        fun send(b: ByteArray) { if (runCatching { out.write(b) }.isFailure) runCatching { fd.close() } }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val k = when (e.sensor.type) { Sensor.TYPE_ACCELEROMETER -> MotionWire.ACCELEROMETER; Sensor.TYPE_GYROSCOPE -> MotionWire.GYROSCOPE; else -> MotionWire.MAGNET }
                send(MotionWire.record(k, e.values[0], e.values[1], e.values[2], if (k == MotionWire.MAGNET) e.accuracy.coerceIn(0, 3) else 0))
            }
            override fun onAccuracyChanged(s: Sensor, a: Int) = Unit
        }
        var way = 0
        var turning: OrientationEventListener? = null
        try {
            val i = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(fd.dup()))
            var before: MotionWire.Demand? = null
            while (!stopped) {
                val d = MotionWire.read(i)
                if (d == before) continue
                before = d
                m.unregisterListener(listener)
                for ((type, period) in listOf(Sensor.TYPE_ACCELEROMETER to d.accelerometer, Sensor.TYPE_GYROSCOPE to d.gyroscope, Sensor.TYPE_MAGNETIC_FIELD to d.magnet))
                    if (period > 0) m.getDefaultSensor(type)?.let { m.registerListener(listener, it, period, h) }
                if (d.orientation && turning == null) {
                    h.post { send(MotionWire.record(MotionWire.ORIENTATION, 0f, 0f, 0f)) }
                    Handler(Looper.getMainLooper()).post {
                        if (stopped) return@post
                        turning = object : OrientationEventListener(c) {
                            override fun onOrientationChanged(degrees: Int) {
                                val now = MotionWire.turned(degrees, way)
                                if (now == way) return
                                way = now
                                h.post { send(MotionWire.record(MotionWire.ORIENTATION, now.toFloat(), 0f, 0f)) }
                            }
                        }.apply { enable() }
                    }
                }
            }
        } finally {
            m.unregisterListener(listener)
            Handler(Looper.getMainLooper()).post { turning?.disable() }
            t.quitSafely()
            runCatching { out.close() }
            runCatching { fd.close() }
        }
    }

    /** A folding phone shut: the guest is locked too. */
    fun folded(shut: Boolean) {
        if (booted) soon { run(if (shut) "closed" else "opened", if (shut) "input keyevent SLEEP" else "input keyevent WAKEUP; wm dismiss-keyguard") }
    }

    companion object {
        /** The ends of a file name an app may come in. */
        private val bundles = listOf(".xapk", ".apks", ".apkm")

        private fun InputStream.into(o: Adb.Stream) {
            val b = ByteArray(1 shl 16)
            while (true) read(b).let { if (it < 0) return else o.write(b, it) }
        }

        private fun answer(s: Adb.Stream) = s.`in`.readBytes().decodeToString().trim()

        /** null when it worked, else what Android said. Bundles hold an app in several parts. */
        fun install(f: File, name: String = f.name, how: String = "-r"): String? = try {
            if (bundles.none { name.endsWith(it, true) }) {
                Adb.get().exec("cmd package install $how -S ${f.length()} 2>&1").use { s -> f.inputStream().use { it.into(s) }; result(answer(s)) }
            } else ZipFile(f).use { z ->
                val parts = z.entries().toList().filter { it.name.endsWith(".apk", true) && it.size > 0 }
                if (parts.isEmpty()) return "There is no app in this file"
                val made = Adb.shell("cmd package install-create -r -S ${parts.sumOf { it.size }}")
                val id = Regex("\\[(\\d+)]").find(made)?.groupValues?.get(1) ?: return made
                parts.forEachIndexed { i, p ->
                    Adb.get().exec("cmd package install-write -S ${p.size} $id part$i.apk - 2>&1").use { s ->
                        z.getInputStream(p).use { it.into(s) }
                        result(answer(s))?.let { why -> Adb.shell("cmd package install-abandon $id"); return why }
                    }
                }
                result(Adb.shell("cmd package install-commit $id"))
            }
        } catch (e: IOException) { e.message ?: "$e" }

        /** "Failure [INSTALL_FAILED_NO_MATCHING_ABIS: ...]" in words. */
        fun result(said: String): String? = when {
            "Success" in said -> null
            "NO_MATCHING_ABIS" in said -> "This app is not made for 64-bit ARM"
            "INSUFFICIENT_STORAGE" in said -> "Android has no room left"
            "VERSION_DOWNGRADE" in said -> "A newer version is installed already"
            "UPDATE_INCOMPATIBLE" in said -> "Another version of it, from somewhere else, is installed already"
            "MISSING_SPLIT" in said -> "This is only one part of the app"
            else -> Regex("Failure \\[(.*)]").find(said)?.groupValues?.get(1) ?: said.ifEmpty { "Android does not answer" }
        }

        /** What the user picked, into the guest. */
        fun install(c: Context, from: Uri): String? {
            val name = runCatching { c.contentResolver.query(from, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: "app.apk"
            val f = File.createTempFile("app", null, c.cacheDir)
            return try {
                (c.contentResolver.openInputStream(from) ?: return "The file cannot be read").use { i -> f.outputStream().use { i.copyTo(it) } }
                install(f, name)
            } catch (e: IOException) { e.message ?: "$e" } finally { f.delete() }
        }

        private fun open(url: String): InputStream {
            val h = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 20_000; readTimeout = 60_000 }
            if (h.responseCode != 200) throw IOException("${h.url.host} answers ${h.responseCode}")
            return h.inputStream
        }

        /** An app from the internet, into the guest. [sha256] null: nobody says what it has to be. */
        private fun fetch(c: Context, url: String, sha256: String?, how: String = "-r"): String? {
            val f = File.createTempFile("app", null, c.cacheDir)
            return try {
                val m = MessageDigest.getInstance("SHA-256")
                DigestInputStream(open(url), m).use { i -> f.outputStream().use { i.copyTo(it) } }
                if (sha256 != null && m.digest().joinToString("") { "%02x".format(it) } != sha256) return "The download's checksum is wrong"
                install(f, "app.apk", how)
            } catch (e: IOException) { e.message ?: "$e" } finally { f.delete() }
        }

        /** LineageOS comes without a store. */
        fun installStore(c: Context): String? = fetch(c, "https://f-droid.org/F-Droid.apk", null)

        /** What is in Google Play, without an account of Google's. */
        fun installAurora(c: Context): String? = try {
            val v = JSONObject(open("https://f-droid.org/api/v1/packages/com.aurora.store").use { it.readBytes().decodeToString() }).getLong("suggestedVersionCode")
            fetch(c, "https://f-droid.org/repo/com.aurora.store_$v.apk", null)
        } catch (e: IOException) { e.message ?: "$e" } catch (e: JSONException) { "f-droid.org does not say which version" }

        private const val MICROG = "https://microg.org/fdroid/repo"

        /**
         * microG in the place of Google's services, which may not be passed on. This
         * LineageOS lets it, and nothing else, appear to apps as Google's.
         */
        fun installGoogle(c: Context): String? = try {
            val index = JSONObject(open("$MICROG/index-v1.json").use { it.readBytes().decodeToString() })
            val have = Adb.shell("cmd package list packages --show-versioncode")
            // The framework is a few lines for older apps, and so old itself that Android wants to be asked twice
            listOf("com.google.android.gms", "com.android.vending", "com.google.android.gsf").firstNotNullOfOrNull { p ->
                val (name, sum) = newestOf(index, p) ?: return "microg.org has no $p"
                val version = name.removePrefix("$p-").removeSuffix(".apk")
                if (Regex("package:${Regex.escape(p)} versionCode:$version\\b") in have) null
                else fetch(c, "$MICROG/$name", sum, if (p.endsWith("gsf")) "-r --bypass-low-target-sdk-block" else "-r")
            }.also {
                // Messages to apps come through it: it has to stay awake
                if (it == null) Adb.shell("cmd deviceidle whitelist +com.google.android.gms")
            }
        } catch (e: IOException) { e.message ?: "$e" } catch (e: JSONException) { "microg.org's list has changed" }

        /** Of an F-Droid repository's index: the file of a package's newest version and its SHA-256. */
        fun newestOf(index: JSONObject, name: String): Pair<String, String>? {
            val all = index.getJSONObject("packages").optJSONArray(name) ?: return null
            val v = (0 until all.length()).map(all::getJSONObject).filter { v ->
                v.optJSONArray("nativecode")?.let { n -> (0 until n.length()).any { n.getString(it) == "arm64-v8a" } } != false &&
                    v.optString("hashType") == "sha256" && Regex("[\\w.-]+\\.apk").matches(v.getString("apkName"))
            }.maxByOrNull { it.getLong("versionCode") } ?: return null
            return v.getString("apkName") to v.getString("hash").lowercase()
        }
    }
}

/** The natural way up of this device, with a width Android's display can have. */
fun Context.androidMode(): Mode {
    val m = linuxMode()
    val own = m == screenMode()
    val turned = own && (display()?.rotation ?: 0) % 2 == 1
    return (if (turned) Mode(m.h, m.w, m.mmH, m.mmW) else m).let { it.copy(w = it.w and 7.inv()) }
}

private fun Context.display() = runCatching { display }.getOrNull()

/** How large things are: as on this device, or fitting for a tablet or monitor. */
fun Context.androidDensity(m: Mode): Int {
    val own = screenMode()
    if (minOf(m.w, m.h) == (minOf(own.w, own.h) and 7.inv())) return resources.displayMetrics.densityDpi
    val across = if (minOf(m.mmW, m.mmH) in 1..99) 360 else 720
    return (160f * minOf(m.w, m.h) / across).roundToInt().coerceIn(120, 640)
}

/** The camera and the corners as the image wants them: top ("-" or "x,y,w,h", x from the middle), the corners' radius above and below, padding. */
fun Activity.androidEdges(): List<String>? {
    val d = display ?: return null
    if (d.rotation != 0) return null
    fun dimen(name: String) = resources.getIdentifier(name, "dimen", "android").let { if (it == 0) 0 else resources.getDimensionPixelSize(it) }
    @Suppress("DEPRECATION")
    val size = Point().also(d::getRealSize)
    val r = (0..3).map { d.getRoundedCorner(it)?.radius ?: 0 } // from top left, clockwise
    val above = maxOf(r[0], r[1])
    val below = maxOf(r[2], r[3])
    val most = maxOf(above, below)
    val pad = minOf(most, maxOf(dimen("rounded_corner_content_padding"), (most * 0.3f).roundToInt()))
    val t = d.cutout?.boundingRectTop?.takeIf { !it.isEmpty }
    val top = if (t == null) "-" else {
        val h = maxOf(t.bottom, dimen("status_bar_height")) - t.top // the guest's status bar is then as tall
        "${t.centerX() - size.x / 2},${t.top},${maxOf(t.width(), h)},$h"
    }
    return listOf(top, "$above", "$below", "$pad")
}
