package dev.saltioid

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

private const val SERVICE = "_saltioid._tcp"

/**
 * Both ends know the code shown on the phone, or a long random key they agreed
 * on when they first met with one ([pairs]: the tablet's for this phone, or all
 * of the phone's). Everything after the two salts is encrypted with keys made
 * from it, one for each direction, so nobody else on the Wi-Fi can watch or type.
 */
class SecureChannel(input: InputStream, output: OutputStream, private val code: String, private val host: Boolean, private val pairs: List<ByteArray> = emptyList()) {
    private val rx = DataInputStream(input.buffered(1 shl 16))
    private val tx = DataOutputStream(output.buffered(1 shl 16))
    private val salt: ByteArray
    private var rxKey: SecretKeySpec? = null // the phone's come with the first record
    private var txKey: SecretKeySpec? = null
    private var rxCount = 0L
    private var txCount = 0L

    /** They have met before. */
    var paired = false
        private set

    init {
        val mine = ByteArray(16).also { SecureRandom().nextBytes(it) }
        tx.write(mine)
        tx.flush()
        val theirs = ByteArray(16).also { rx.readFully(it) }
        salt = if (host) mine + theirs else theirs + mine
        if (!host) {
            paired = pairs.isNotEmpty()
            use(if (paired) fromPair(pairs[0]) else fromCode())
        }
    }

    private fun fromCode(): ByteArray {
        val spec = PBEKeySpec(code.uppercase().filter { it.isLetterOrDigit() }.toCharArray(), salt, 100_000, 512)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun fromPair(key: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return m.doFinal(salt + 1) + m.doFinal(salt + 2)
    }

    private fun use(k: ByteArray) {
        val toHost = SecretKeySpec(k, 0, 32, "AES")
        val toClient = SecretKeySpec(k, 32, 32, "AES")
        rxKey = if (host) toHost else toClient
        txKey = if (host) toClient else toHost
    }

    /** The first record says which key the tablet has. */
    private fun open(first: ByteArray): ByteArray {
        for (p in pairs) {
            use(fromPair(p))
            runCatching { cipher(Cipher.DECRYPT_MODE, rxKey!!, 0).doFinal(first) }.getOrNull()?.let { paired = true; return it }
        }
        use(fromCode())
        return cipher(Cipher.DECRYPT_MODE, rxKey!!, 0).doFinal(first)
    }

    private fun cipher(mode: Int, key: SecretKeySpec, n: Long) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(n).array()))
    }

    /** For what goes beside this stream: [kind] and [n] are never used twice. */
    fun seal(kind: Int, n: Long, body: ByteArray): ByteArray = beside(Cipher.ENCRYPT_MODE, txKey!!, kind, n).doFinal(body)
    fun unseal(kind: Int, n: Long, body: ByteArray): ByteArray? = runCatching { beside(Cipher.DECRYPT_MODE, rxKey!!, kind, n).doFinal(body) }.getOrNull()
    private fun beside(mode: Int, key: SecretKeySpec, kind: Int, n: Long) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(kind).putLong(n).array()))
    }

    @Synchronized
    fun send(type: Int, body: ByteArray) {
        val c = cipher(Cipher.ENCRYPT_MODE, txKey!!, txCount++)
        c.update(byteArrayOf(type.toByte())).let { first ->
            val rest = c.doFinal(body)
            tx.writeInt((first?.size ?: 0) + rest.size)
            first?.let { tx.write(it) }
            tx.write(rest)
        }
        tx.flush()
    }

    /** Throws when the other end has another code. */
    fun receive(): Pair<Int, ByteArray> {
        val n = rx.readInt()
        require(n in 17..(16 shl 20)) { "bad record" }
        val b = ByteArray(n).also { rx.readFully(it) }
        val plain = if (rxKey == null) open(b) else cipher(Cipher.DECRYPT_MODE, rxKey!!, rxCount).doFinal(b)
        rxCount++
        return plain[0].toInt() to plain.copyOfRange(1, plain.size)
    }

    companion object {
        const val HELLO = 1 // w, h, mm w, mm h: the client's screen; version and whether it has H.265, not sent before 1.1; pictures a second from version 4 on
        const val TOUCH = 2 // slot, x, y, action
        const val KEY = 3 // code, down
        const val VIDEO = 4 // codec flags, then H.264 or H.265
        const val SIZE = 5 // w, h, 1 for H.265: the video that follows
        const val ACK = 6 // one VIDEO has reached the decoder: how long it takes; its number if it came as datagrams
        const val POINTER = 7 // x, y, buttons
        const val SCROLL = 8 // dx, dy
        const val CURSOR = 9 // w, h, hot x, hot y, pixels; nothing: no pointer to draw
        const val WELCOME = 10 // the tablet is let in; a key for next time, if it came with a code
        const val SOUND = 11 // 48 kHz, stereo, 16 bits little endian; from version 3 on
        const val PORT = 12 // send a greeting there, and the video comes back as datagrams
        const val MISSING = 13 // frame, its pieces; none: all
        const val ANEW = 14 // a whole picture, please: too much is lost
        const val HERE = 15 // every second, both ways: silence means that the other one is gone
        const val STATE = 16 // what the tablet waits for, see [waitingFor]; empty: there is a picture
        const val DIRECT = 17 // how to join the phone's own network, [Direct.Net]; empty: it has none
        const val SILENCE = 5000
        const val VERSION = 4

        /** What [seal] is for. */
        const val FRAME = 2
        const val GREETING = 3

        fun ints(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 4).apply { v.forEach(::putInt) }.array()
        fun ints(b: ByteArray): IntArray = IntArray(b.size / 4).also { ByteBuffer.wrap(b).asIntBuffer().get(it) }
    }
}

/**
 * Lets only a few frames travel at once. More would wait in the Wi-Fi's queues,
 * and everything on the tablet would be that much older. While the tablet is
 * behind, the encoder gets nothing; it then goes on with the newest frame.
 */
class Pace(private val most: Int, private val now: () -> Long = System::nanoTime, private val hold: (Boolean) -> Unit, private val rate: (Int) -> Unit) {
    private val sent = ArrayDeque<Pair<Int, Long>>()
    private var bits = most
    private var limit = 3
    private var quickest = Long.MAX_VALUE // trip, this second
    private var second60 = 0 // frames in it
    private var missing = 0
    private var held = 0L // since when, or 0
    private var heldFor = 0L
    private var second = now()
    private var since = second
    private var frames = 0
    private var bytes = 0L
    private var acks = 0
    private var trip = 0L

    @Synchronized
    fun sending(size: Int, frame: Int = 0) {
        sent.addLast(frame to now())
        frames++
        second60++
        bytes += size
        if (sent.size >= limit && held == 0L) {
            held = now()
            hold(true)
        }
        adjust()
    }

    /** With a [frame]'s number all before it count as well. How long it was under way, in microseconds; 0: nothing was. */
    @Synchronized
    fun arrived(frame: Int? = null): Long {
        var at = 0L
        if (frame == null) at = sent.removeFirstOrNull()?.second ?: 0
        else while (sent.isNotEmpty() && sent.first().first <= frame) at = sent.removeFirst().second
        if (at == 0L) return 0
        val took = now() - at
        trip += took
        acks++
        quickest = minOf(quickest, took)
        usual = (usual * 7 + took) / 8
        go()
        return took / 1000
    }

    private var nudged = 0L
    private var usual = 30_000_000L // trip

    /** The newest frame under way if it is high time that one had arrived, at most every 40 ms. */
    @Synchronized
    fun overdue(): Int? {
        val t = now()
        val oldest = sent.firstOrNull() ?: return null
        if (t - oldest.second < maxOf(60_000_000, usual * 2) || t - nudged < 40_000_000) return null
        nudged = t
        return sent.last().first
    }

    private fun go() {
        if (sent.size >= limit || held == 0L) return
        heldFor += now() - held
        held = 0L
        hold(false)
    }

    /** What was on its way is of no use any more. */
    @Synchronized
    fun lost() {
        sent.clear()
        missing += 20
        go()
    }

    /** Pieces that had to go again. */
    @Synchronized
    fun again(pieces: Int) { missing += pieces }

    /** Fewer bits when the Wi-Fi cannot keep up, slowly more when it can. */
    private fun adjust() {
        val t = now()
        if (t - second < 1_000_000_000) return
        val waited = heldFor + if (held != 0L) t - held else 0
        if (held != 0L) held = t
        // A fast screen has more frames under way at once, without any of them being late
        if (quickest != Long.MAX_VALUE) limit = (2 + Math.ceil(quickest.toDouble() * second60 / (t - second))).toInt().coerceIn(3, 8)
        quickest = Long.MAX_VALUE
        second60 = 0
        val bad = missing > 40
        missing = 0
        val want = if (bad || waited > (t - second) / 5) bits * 7L / 10 else bits * 21L / 20
        val b = want.coerceIn(minOf(4_000_000, most).toLong(), most.toLong()).toInt()
        if (b != bits) rate(b)
        bits = b
        heldFor = 0
        second = t
    }

    /** What to tell whoever wonders why it is slow; null: too soon. */
    @Synchronized
    fun report(): String? {
        val t = now() - since
        if (t < 30_000_000_000 || acks == 0) return null
        val s = "%.0f frames/s, %.1f of %.1f Mbit/s, %.0f ms to the tablet and back".format(
            java.util.Locale.ROOT, frames * 1e9 / t, bytes * 8e3 / t, bits / 1e6, trip / 1e6 / acks)
        since = now()
        frames = 0
        bytes = 0
        acks = 0
        trip = 0
        return s
    }
}

/** Where a frame's time goes, on average over two seconds, for whoever looks at the touchpad screen. */
class Timing(private val now: () -> Long = System::nanoTime) {
    private var since = now()
    private var frames = 0
    private var bytes = 0L
    private var encode = 0L
    private var send = 0L
    private var trip = 0L
    private var acks = 0
    private var decode = 0

    /** All in microseconds: drawn to encoded, and how long the network took to accept it. */
    @Synchronized
    fun sent(encodeUs: Long, sendUs: Long, size: Int) {
        frames++
        encode += encodeUs
        send += sendUs
        bytes += size
    }

    /** The answer to a frame, with how long the tablet takes to decode one; 0: it does not say. */
    @Synchronized
    fun arrived(tripUs: Long, decodeUs: Int) {
        acks++
        trip += tripUs
        decode = decodeUs
    }

    /** null: too soon. */
    @Synchronized
    fun report(): String? {
        val t = now() - since
        if (t < 2_000_000_000 || frames == 0 || acks == 0) return null
        fun ms(us: Long, n: Int) = "%.1f ms".format(java.util.Locale.ROOT, us / 1e3 / n)
        val s = "Encode ${ms(encode, frames)}, send ${ms(send, frames)}, Wi-Fi there and back ${ms(trip, acks)}, " +
            "decode ${if (decode > 0) ms(decode.toLong(), 1) else "?"}. " +
            "%.0f frames/s, %.1f Mbit/s".format(java.util.Locale.ROOT, frames * 1e9 / t, bytes * 8e3 / t)
        since = now()
        frames = 0; bytes = 0; encode = 0; send = 0; trip = 0; acks = 0
        return s
    }
}

/** The keys of devices that have met. */
object Pairs {
    private val p get() = Prefs.context().getSharedPreferences("pairs", Context.MODE_PRIVATE)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun bytes(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** What tablets recognise this phone by, whatever its address. */
    val id: String get() = p.getString("id", null) ?: hex(ByteArray(8).also { SecureRandom().nextBytes(it) }).also { p.edit().putString("id", it).apply() }

    /** On the phone: the tablets, newest first. */
    fun tablets(): List<ByteArray> = p.getString("tablets", "")!!.split(',').filter { it.isNotEmpty() }.map(::bytes)
    fun newTablet(): ByteArray {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        p.edit().putString("tablets", (listOf(key) + tablets()).take(8).joinToString(",", transform = ::hex)).apply()
        return key
    }
    fun forgetTablets() = p.edit().remove("tablets").apply()

    /** On the tablet: the key for a phone. */
    fun phone(id: String?): ByteArray? = id?.let { p.getString("phone-$it", null) }?.let(::bytes)
    fun setPhone(id: String, key: ByteArray?) = p.edit().putString("phone-$id", key?.let(::hex)).apply()
}

/** What the tablet sends, and letting go of it all when the tablet is gone. */
class RemoteInput(private val to: InputSink) {
    private val keys = LinkedHashSet<Int>()
    private val fingers = HashSet<Int>()
    private var mouse: IntArray? = null

    fun take(type: Int, v: IntArray) {
        when (type) {
            SecureChannel.TOUCH -> {
                if (v[3] == Native.DOWN) fingers += v[0] else if (v[3] != Native.MOVE) fingers -= v[0]
                to.touch(v[0], v[1], v[2], v[3])
            }
            SecureChannel.KEY -> {
                if (v[1] != 0) keys += v[0] else keys -= v[0]
                to.key(v[0], v[1] != 0)
            }
            SecureChannel.POINTER -> {
                mouse = v
                to.pointer(v[0], v[1], v[2])
            }
            SecureChannel.SCROLL -> to.scroll(v[0], v[1])
        }
    }

    fun letGo() {
        keys.reversed().forEach { to.key(it, false) }
        fingers.forEach { to.touch(it, 0, 0, Native.CANCEL) }
        mouse?.let { if (it[2] != 0) to.pointer(it[0], it[1], 0) }
        keys.clear()
        fingers.clear()
        mouse = null
    }
}

private fun videoType(h265: Boolean) = if (h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

/** Without the chip for it, a codec is far too slow. */
private fun hasHardware(type: String, encoder: Boolean) = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isEncoder == encoder && it.isHardwareAccelerated && type in it.supportedTypes }
}.getOrDefault(false)

/** Android's Wi-Fi naps between packets to save power; not while this is held. */
class QuickWifi(c: Context) {
    @Suppress("DEPRECATION") // the newer one only counts while the app is on the screen
    private val locks = c.applicationContext.getSystemService(WifiManager::class.java).let { w ->
        listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiManager.WIFI_MODE_FULL_LOW_LATENCY).map { w.createWifiLock(it, "saltioid:mirror") }
    }

    init { locks.forEach { l -> runCatching { l.setReferenceCounted(false); l.acquire() } } }

    @Suppress("DEPRECATION")
    private val now = runCatching { c.applicationContext.getSystemService(WifiManager::class.java).connectionInfo }.getOrNull()
    val band = now?.run { "Wi-Fi at $frequency MHz, $linkSpeed Mbit/s" } ?: "Wi-Fi unknown"
    val slow = now?.frequency in 2000..3000
    fun release() = locks.forEach { l -> runCatching { l.release() } }
}

/**
 * A little sound in stock, as Wi-Fi delivers in bursts: play starts with [start]
 * pieces of 10 ms, and with more than [most] the oldest go, or it would lag behind
 * the picture for good.
 */
class SoundStock(private val start: Int = 3, private val most: Int = 9) {
    private val q = ArrayDeque<ByteArray>()
    private var flowing = false

    @Synchronized
    fun put(b: ByteArray) {
        q.addLast(b)
        if (q.size > most) while (q.size > start) q.removeFirst()
        (this as Object).notifyAll()
    }

    /** null: nothing came for a while. */
    @Synchronized
    fun take(waitMs: Long = 500): ByteArray? {
        val end = System.nanoTime() + waitMs * 1_000_000
        if (q.isEmpty()) flowing = false
        while (q.size < if (flowing) 1 else start) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return q.removeFirstOrNull().also { flowing = false }
            (this as Object).wait(left)
        }
        flowing = true
        return q.removeFirst()
    }
}

/** The tablet's speaker. */
private class Speaker {
    private val stock = SoundStock()
    @Volatile private var open = true
    private val player = thread(name = "mirror-sound") {
        runCatching {
            val format = AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(format).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(AudioTrack.getMinBufferSize(48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)).build()
            var playing = false
            while (open) {
                val b = stock.take()
                if (b == null) {
                    if (playing) track.pause()
                    playing = false
                    continue
                }
                if (!playing) track.play()
                playing = true
                track.write(b, 0, b.size)
            }
            track.release()
        }.onFailure { Engine.log("mirror: no sound ($it)") }
    }

    fun play(b: ByteArray) = stock.put(b)
    fun close() {
        open = false
        player.interrupt()
    }
}

/** On the phone: lends the guest's display to one tablet, which becomes the screen. */
object MirrorHost {
    val code = MutableStateFlow<String?>(null)
    val client = MutableStateFlow<Mode?>(null)
    /** How many pictures a second the tablet can show. */
    @Volatile var hz = 60
        private set
    /** Where the time goes, while there is a tablet. */
    val timing = MutableStateFlow("")
    private var server: ServerSocket? = null
    private var nsd: Pair<NsdManager, NsdManager.RegistrationListener>? = null

    private const val PORT = 47126

    /** The user has turned Wi-Fi Direct on or off. */
    fun direct(c: Context, on: Boolean) {
        Direct.on = on
        val s = server ?: return
        if (on) Direct.host(c, Direct.mine(s.localPort)) else Direct.leave()
    }

    fun newCode(): String {
        val abc = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // nothing that looks alike
        val r = SecureRandom()
        return (1..8).map { abc[r.nextInt(abc.length)] }.joinToString("").chunked(4).joinToString("-")
    }

    fun start(c: Context) {
        if (server != null) return
        // Over Wi-Fi Direct nobody announces the port: the same one each time, if it is free
        val s = runCatching { ServerSocket(PORT) }.getOrElse { ServerSocket(0) }
        server = s
        code.value = newCode()
        if (Direct.on) Direct.host(c, Direct.mine(s.localPort))
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) = Engine.log("mirror: not announced ($e)")
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) = Unit
        }
        val m = c.getSystemService(NsdManager::class.java)
        m.registerService(
            NsdServiceInfo().apply { serviceName = "Saltioid on ${Build.MODEL}"; serviceType = SERVICE; port = s.localPort; setAttribute("id", Pairs.id) },
            NsdManager.PROTOCOL_DNS_SD, listener,
        )
        nsd = m to listener
        thread(name = "mirror") {
            val app = c.applicationContext
            var wrong = 0
            while (!s.isClosed) {
                val sock = runCatching { s.accept() }.getOrNull() ?: break
                val known = runCatching { sock.use { serve(app, it, code.value ?: return@use false) } }
                    .getOrElse { Engine.log("mirror: $it"); true }
                client.value = null
                Native.setSurface(Native.ENCODER, null)
                if (!known) {
                    Thread.sleep(1000)
                    if (++wrong >= 5) { // somebody is guessing
                        code.value = newCode()
                        wrong = 0
                    }
                }
            }
        }
    }

    fun stop() {
        if (Direct.on) Direct.leave()
        nsd?.let { (m, l) -> runCatching { m.unregisterService(l) } }
        nsd = null
        runCatching { server?.close() }
        server = null
        code.value = null
        live?.let { runCatching { it.close() } }
    }

    @Volatile private var live: Socket? = null

    /** false: the client did not know the code. */
    private fun serve(app: Context, sock: Socket, code: String): Boolean {
        sock.tcpNoDelay = true
        runCatching { sock.trafficClass = 0xC0 } // first in the Wi-Fi's queues
        sock.soTimeout = 10_000
        val ch = SecureChannel(sock.getInputStream(), sock.getOutputStream(), code, true, Pairs.tablets())
        val (type, body) = runCatching { ch.receive() }.getOrElse { return false }
        if (type != SecureChannel.HELLO) return false
        sock.soTimeout = 0
        live = sock
        val hello = SecureChannel.ints(body)
        val (w0, h0, mmw, mmh) = hello
        val new = hello.size > 4 // it says when frames arrive
        hz = hello.getOrElse(6) { 60 }.let { atMost(it, Prefs.fps) }
        if (new) ch.send(SecureChannel.WELCOME, if (ch.paired) ByteArray(0) else Pairs.newTablet())
        // Older tablets ignore it
        if (new) ch.send(SecureChannel.DIRECT, (server?.takeIf { Direct.on }?.let { Direct.mine(it.localPort).toString() } ?: "").toByteArray())
        // Every pixel of the tablet if the encoder can, and H.265, which needs about half the bits
        val kinds = if (hello.size > 5 && hello[5] == 1) listOf(true, false) else listOf(false)
        val tries = listOf(4096, 2560, 1920, 1280).flatMap { m -> kinds.flatMap { k -> listOf(Triple(m, k, true), Triple(m, k, false)) } }
        for ((most, h265, quick) in tries) {
            if (h265 && !hasHardware(MediaFormat.MIMETYPE_VIDEO_HEVC, true)) continue
            val enc = MediaCodec.createEncoderByType(videoType(h265))
            val scale = minOf(1f, most.toFloat() / maxOf(w0, h0))
            val size = runCatching { configure(enc, w0, h0, scale, h265, quick) }.getOrElse {
                enc.release()
                Engine.log("mirror: no ${if (quick) "quick " else ""}${videoType(h265)} of $most ($it)")
                null
            } ?: continue
            val wifi = QuickWifi(app)
            try {
                show(sock, ch, enc, size.first, size.second, mmw, mmh, new, h265, wifi, if (new) hello[4] else 0)
            } finally {
                wifi.release()
                live = null
                runCatching { enc.stop() }
                enc.release()
            }
            return true
        }
        return true
    }

    /** Where the tablet's greeting comes from is where the video goes; null when none comes: it stays in the stream. */
    private fun datagrams(sock: Socket, ch: SecureChannel): Pair<DatagramSocket, VideoSender>? {
        val d = runCatching { DatagramSocket(0, sock.localAddress) }.getOrNull() ?: return null
        ch.send(SecureChannel.PORT, SecureChannel.ints(d.localPort))
        val b = DatagramPacket(ByteArray(200), 200)
        val end = System.nanoTime() + 700_000_000
        while (true) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0 || runCatching { d.soTimeout = left.toInt() + 1; b.length = 200; d.receive(b) }.isFailure) { d.close(); return null }
            if (b.length < 10 || ch.unseal(SecureChannel.GREETING, ByteBuffer.wrap(b.data, 2, 8).long, b.data.copyOfRange(10, b.length)) == null) continue
            runCatching { d.sendBufferSize = 1 shl 21; d.trafficClass = 0xA0 }
            return d to VideoSender(d, b.socketAddress)
        }
    }

    /** The Wi-Fi is on the slow band. */
    val slow = MutableStateFlow(false)

    private fun configure(enc: MediaCodec, w0: Int, h0: Int, scale: Float, h265: Boolean, quick: Boolean): Pair<Int, Int> {
        // Encoders want even sizes
        val w = (w0 * scale).toInt().coerceAtLeast(64) and 1.inv()
        val h = (h0 * scale).toInt().coerceAtLeast(64) and 1.inv()
        val f = MediaFormat.createVideoFormat(videoType(h265), w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate(w, h, h265))
            setInteger(MediaFormat.KEY_FRAME_RATE, hz)
            // Whole pictures are many times larger, and each would be a hiccup. The tablet
            // asks for one when it needs it
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, -1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            if (quick) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // those wait for the frame after them
                setInteger(MediaFormat.KEY_OPERATING_RATE, 2 * hz) // done in half a frame's time
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1) // a whole picture needs nothing before it
                setInteger("vendor.qti-ext-enc-low-latency.enable", 1) // others ignore it
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
        }
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return w to h
    }

    /** Twice the frames are more alike: they do not need twice the bits. */
    private fun bitRate(w: Int, h: Int, h265: Boolean) = (w * h * (if (h265) 4L else 6L) * (60 + hz) / 120).coerceIn(6_000_000L, 60_000_000L).toInt()

    /** Sends the pointer's picture; not on the caller's thread, which draws Linux. */
    @Volatile private var sendSound: ((ByteArray) -> Unit)? = null
    fun sound(pcm: ByteArray) { sendSound?.invoke(pcm) }

    @Volatile private var sendCursor: (() -> Unit)? = null
    fun cursorChanged() { sendCursor?.invoke() }

    private fun show(sock: Socket, ch: SecureChannel, enc: MediaCodec, w: Int, h: Int, mmw: Int, mmh: Int, new: Boolean, h265: Boolean, wifi: QuickWifi, version: Int) {
        val band = wifi.band
        val sound = version >= 3
        val times = Timing()
        val pace = if (!new) null else Pace(bitRate(w, h, h265), hold = Native::hold) { b ->
            runCatching { enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, b) }) }
        }
        val cursors = Executors.newSingleThreadExecutor()
        val input = RemoteInput(GuestInput)
        val surface = enc.createInputSurface()
        enc.start()
        ch.send(SecureChannel.SIZE, SecureChannel.ints(w, h, if (h265) 1 else 0))
        val quick = if (version >= 4) datagrams(sock, ch) else null
        val direct = AtomicReference(quick?.second) // null: in the stream
        val config = AtomicReference<ByteArray>()
        val seen = AtomicBoolean() // a datagram has arrived
        fun whole() {
            pace?.lost()
            runCatching { enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
            Native.again() // even if nothing moves
        }
        if (version >= 4) {
            sock.soTimeout = SecureChannel.SILENCE
            thread(name = "mirror-here") {
                var n = 0
                var waiting = 0
                while (!sock.isClosed) {
                    if (n++ % 50 == 0) runCatching { ch.send(SecureChannel.HERE, ByteArray(0)) }
                    Thread.sleep(20)
                    val q = direct.get() ?: continue
                    val late = pace?.overdue()
                    if (late != null) runCatching { q.nudge(late) }
                    if (seen.get() || late == null || ++waiting < 40) continue
                    // The greeting came through, but nothing goes the other way
                    Engine.log("mirror: datagrams do not arrive, the stream has to do")
                    direct.set(null)
                    runCatching { config.get()?.let { ch.send(SecureChannel.VIDEO, it) } }
                    whole()
                }
            }
        }
        // Older tablets ignore it
        if (new) thread(name = "mirror-state") {
            var said: String? = null
            var n = 0
            while (!sock.isClosed) {
                // The phone may show something else, and nobody there notices a logout
                if (++n % 10 == 0 && !Engine.android && Engine.state.value is State.Ready) runCatching { runBlocking { Engine.desktopEnded() } }
                val now = Engine.waiting()
                if (now != said && runCatching { ch.send(SecureChannel.STATE, now.toByteArray()) }.isSuccess) said = now
                Thread.sleep(300)
            }
        }
        var number = 0
        slow.value = wifi.slow
        Native.refresh(hz)
        client.value = Mode(w, h, mmw, mmh) // first: Engine looks at it after setting a size
        Engine.size(Mode(w, h, mmw, mmh))
        Native.setSurface(Native.ENCODER, surface)
        Engine.log("mirror: ${w}x$h at $hz Hz with ${enc.name}, ${if (quick != null) "datagrams" else "a stream"}, $band")
        if (new) {
            sendCursor = {
                runCatching { cursors.execute { runCatching { ch.send(SecureChannel.CURSOR, Native.cursor()?.let { SecureChannel.ints(*it) } ?: ByteArray(0)) } } }
            }
            cursorChanged()
        }
        val sounds = Executors.newSingleThreadExecutor()
        if (!sound) Engine.log("mirror: the tablet's version is too old for sound")
        if (sound) {
            val waiting = AtomicInteger()
            val first = AtomicBoolean(true)
            sendSound = { b ->
                if (first.getAndSet(false)) Engine.log("mirror: sound goes to the tablet")
                // The card must not wait for the Wi-Fi; what cannot leave now is too late anyway
                if (waiting.get() < 10) runCatching {
                    waiting.incrementAndGet()
                    sounds.execute { waiting.decrementAndGet(); runCatching { ch.send(SecureChannel.SOUND, b) } }
                }
            }
            Native.soundAway(true)
        }
        thread(name = "mirror-video") {
            runCatching {
                val info = MediaCodec.BufferInfo()
                while (!sock.isClosed) {
                    val i = enc.dequeueOutputBuffer(info, 200_000)
                    if (i < 0) continue
                    val out = ByteArray(info.size + 4)
                    ByteBuffer.wrap(out).putInt(info.flags)
                    enc.getOutputBuffer(i)!!.apply { position(info.offset) }.get(out, 4, info.size)
                    enc.releaseOutputBuffer(i, false)
                    val n = number++
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) pace?.sending(info.size, n)
                    val drawn = info.presentationTimeUs
                    val ready = System.nanoTime() / 1000
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) config.set(out)
                    val q = direct.get()
                    if (q != null) q.send(n, ch.seal(SecureChannel.FRAME, n.toLong(), out)) else ch.send(SecureChannel.VIDEO, out)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) times.sent(ready - drawn, System.nanoTime() / 1000 - ready, out.size)
                    times.report()?.let { timing.value = "$it\n${w}x$h, ${enc.name}, $band" }
                    pace?.report()?.let { Engine.log("mirror: $it") }
                }
            }
            runCatching { sock.close() }
        }.let { video ->
            runCatching {
                while (true) {
                    val (t, b) = ch.receive()
                    val v = SecureChannel.ints(b)
                    if (t == SecureChannel.MISSING) {
                        pace?.again(v.size)
                        quick?.second?.again(v[0], v.drop(1))
                    } else if (t == SecureChannel.ANEW) {
                        whole()
                    } else if (t == SecureChannel.ACK) {
                        if (v.size > 1) seen.set(true)
                        pace?.arrived(v.getOrNull(1))?.let { if (it > 0) times.arrived(it, v.firstOrNull() ?: 0) }
                    } else {
                        if (t == SecureChannel.POINTER) Native.bare(true) // the tablet draws it, without the video's delay
                        Native.pictureSize().let { p -> pastBars(t, v, w, h, (p shr 32).toInt(), p.toInt()) }
                        input.take(t, v)
                    }
                }
            }
            sock.close()
            video.join()
        }
        quick?.first?.close()
        Native.refresh(App.app.ownHz())
        timing.value = ""
        sendCursor = null
        cursors.shutdownNow()
        if (sound) Native.soundAway(false)
        sendSound = null
        sounds.shutdownNow()
        input.letGo()
        Native.bare(false)
        Native.hold(false)
        Native.setSurface(Native.ENCODER, null)
        surface.release()
    }
}

/** On the tablet: shows a phone's Linux and sends back touches and keys. */
class MirrorClient(
    private val address: java.net.InetAddress,
    private val port: Int,
    private val code: String,
    private val phone: String?,
    private val mode: Mode,
    private val surface: Surface,
    private val hz: Int = 60,
    private val onCursor: (IntArray?) -> Unit = {},
    /** What the phone says there is to wait for; empty: there is a picture. */
    private val onState: (String) -> Unit = {},
    /** What to tell, and whether the connection was lost and not ended. */
    private val onEnd: (String?, Boolean) -> Unit,
) : InputSink {
    @Volatile private var ch: SecureChannel? = null
    private val sock = Socket()
    private val sender = Executors.newSingleThreadExecutor()

    fun start() = thread(name = "mirror") {
        var shown = false
        var met = false // it answered
        var welcome = false
        val key = Pairs.phone(phone)
        var dec: MediaCodec? = null
        var show: Thread? = null
        var speaker: Speaker? = null
        var beside: DatagramSocket? = null
        val r = runCatching {
            sock.tcpNoDelay = true
            runCatching { sock.trafficClass = 0xC0 }
            sock.connect(java.net.InetSocketAddress(address, port), 8000)
            sock.soTimeout = 15_000 // the phone may still wait for the one before
            val c = SecureChannel(sock.getInputStream(), sock.getOutputStream(), code, false, listOfNotNull(key))
            met = true
            c.send(SecureChannel.HELLO, SecureChannel.ints(mode.w, mode.h, mode.mmW, mode.mmH, SecureChannel.VERSION,
                if (hasHardware(MediaFormat.MIMETYPE_VIDEO_HEVC, false)) 1 else 0, hz))
            while (true) {
                val (t, b) = c.receive()
                if (!welcome) sock.soTimeout = 0 // a phone with an older version may have nothing to say
                welcome = true
                if (t == SecureChannel.WELCOME) {
                    if (b.size == 32 && phone != null) Pairs.setPhone(phone, b)
                } else if (t == SecureChannel.SIZE) {
                    val v = SecureChannel.ints(b)
                    val (w, h) = v
                    val type = videoType(v.size > 2 && v[2] == 1)
                    val d = decoder(type, w, h, true) ?: decoder(type, w, h, false) ?: error("no decoder for ${w}x$h")
                    dec = d
                    scale = mode.w.toFloat() / w
                    show = thread(name = "mirror-show") { show(d) }
                    ch = c
                    shown = true
                } else if (t == SecureChannel.HERE) {
                    sock.soTimeout = SecureChannel.SILENCE
                    post(SecureChannel.HERE)
                } else if (t == SecureChannel.VIDEO) {
                    if (feed(dec ?: continue, b)) post(SecureChannel.ACK, decodeUs)
                } else if (t == SecureChannel.PORT) {
                    val d = dec ?: continue
                    beside = datagrams(c, d, SecureChannel.ints(b)[0])
                } else if (t == SecureChannel.SOUND) {
                    (speaker ?: Speaker().also { speaker = it }).play(b)
                } else if (t == SecureChannel.DIRECT) {
                    if (phone != null) Direct.learn(phone, b.decodeToString())
                } else if (t == SecureChannel.STATE) {
                    told = true
                    onState(b.decodeToString())
                } else if (t == SecureChannel.CURSOR) {
                    onCursor(if (b.isEmpty()) null else SecureChannel.ints(b))
                }
            }
        }
        ch = null
        done = true
        speaker?.close()
        beside?.close()
        show?.join()
        runCatching { dec?.stop() }
        dec?.release()
        runCatching { sock.close() }
        sender.shutdownNow()
        Engine.log("mirror: ${r.exceptionOrNull()}")
        if (key != null && met && !welcome) {
            Pairs.setPhone(phone!!, null)
            return@thread onEnd("The phone does not know this tablet any more. Enter its code once", false)
        }
        onEnd(if (shown) null else "Could not connect. Check the code and that both devices are on the same Wi-Fi.", !stopped && r.exceptionOrNull() !is java.io.EOFException)
    }

    @Volatile private var done = false

    /** true: a picture, not only what the decoder has to know. */
    private fun feed(d: MediaCodec, b: ByteArray): Boolean {
        var i = d.dequeueInputBuffer(100_000)
        while (i < 0) i = d.dequeueInputBuffer(100_000)
        d.getInputBuffer(i)!!.apply { clear(); put(b, 4, b.size - 4) }
        val config = ByteBuffer.wrap(b).int and MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        d.queueInputBuffer(i, 0, b.size - 4, System.nanoTime() / 1000, config)
        return config == 0
    }

    private fun datagrams(c: SecureChannel, d: MediaCodec, port: Int): DatagramSocket {
        val s = DatagramSocket()
        runCatching { s.receiveBufferSize = 1 shl 22 }
        s.connect(address, port)
        val r = VideoReceiver(s,
            deliver = { n, sealed ->
                val b = c.unseal(SecureChannel.FRAME, n.toLong(), sealed)
                if (b != null && feed(d, b)) post(SecureChannel.ACK, decodeUs, n)
                b != null
            },
            startsAnew = { n, sealed -> c.unseal(SecureChannel.FRAME, n.toLong(), sealed)?.let { ByteBuffer.wrap(it).int and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 } ?: false },
            ask = { n, pieces -> post(SecureChannel.MISSING, n, *pieces.toIntArray()) },
            askAnew = { post(SecureChannel.ANEW) },
        )
        thread(name = "mirror-packets", priority = Thread.MAX_PRIORITY) {
            runCatching { r.run() }.onFailure { if (!done) { Engine.log("mirror: $it"); runCatching { sock.close() } } }
        }
        thread(name = "mirror-greeting") {
            for (n in 1L..20) {
                if (done || r.came) break
                val g = c.seal(SecureChannel.GREETING, n, "hello".toByteArray())
                val b = ByteBuffer.allocate(10 + g.size).put("SH".toByteArray()).putLong(n).put(g).array()
                runCatching { s.send(DatagramPacket(b, b.size)) }
                Thread.sleep(40)
            }
        }
        return s
    }

    /** How much larger this screen is than the video. */
    @Volatile var scale = 1f
        private set

    private fun decoder(type: String, w: Int, h: Int, quick: Boolean): MediaCodec? {
        val f = MediaFormat.createVideoFormat(type, w, h)
        if (quick) {
            f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(120, 2 * hz))
            // What chip makers called it before Android had a name for it; the others ignore it
            f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            f.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
            f.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
            f.setInteger("vdec-lowlatency", 1)
        }
        val d = MediaCodec.createDecoderByType(type)
        return runCatching { d.apply { configure(f, surface, null, 0); start() } }.getOrElse { d.release(); null }
    }

    @Volatile private var told = false // a phone with an older version does not say what it waits for
    @Volatile private var decodeUs = 0 // on average

    /** Each frame the moment it is ready; of several, only the newest. */
    private fun show(d: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        runCatching {
            while (!done) {
                var o = d.dequeueOutputBuffer(info, 50_000)
                if (o < 0) continue
                while (true) {
                    val next = d.dequeueOutputBuffer(info, 0)
                    if (next >= 0) {
                        d.releaseOutputBuffer(o, false)
                        o = next
                    } else if (next != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) break
                }
                val took = (System.nanoTime() / 1000 - info.presentationTimeUs).coerceIn(1, 1_000_000).toInt()
                decodeUs = if (decodeUs == 0) took else (decodeUs * 7 + took) / 8
                d.releaseOutputBuffer(o, true)
                if (!told) { told = true; onState("") }
            }
        }.onFailure { runCatching { sock.close() } }
    }

    private fun post(type: Int, vararg v: Int) {
        val c = ch ?: return
        runCatching { sender.execute { runCatching { c.send(type, SecureChannel.ints(*v)) } } }
    }

    override fun touch(slot: Int, x: Int, y: Int, action: Int) = post(SecureChannel.TOUCH, slot, x, y, action)
    override fun key(code: Int, down: Boolean) = post(SecureChannel.KEY, code, if (down) 1 else 0)
    override fun pointer(x: Int, y: Int, buttons: Int) = post(SecureChannel.POINTER, x, y, buttons)
    override fun scroll(dx: Int, dy: Int) = post(SecureChannel.SCROLL, dx, dy)
    @Volatile private var stopped = false
    fun stop() {
        stopped = true
        runCatching { sock.close() }
    }
}

data class Phone(val name: String, val address: java.net.InetAddress, val port: Int, val id: String? = null)

/** Phones on this network that offer their Linux. */
class PhoneFinder(context: Context) : NsdManager.DiscoveryListener {
    val phones = MutableStateFlow<List<Phone>>(emptyList())
    private val nsd = context.getSystemService(NsdManager::class.java)

    fun start() = nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, this)
    fun stop() { runCatching { nsd.stopServiceDiscovery(this) } }

    @Suppress("DEPRECATION")
    override fun onServiceFound(s: NsdServiceInfo) = nsd.resolveService(s, object : NsdManager.ResolveListener {
        override fun onResolveFailed(i: NsdServiceInfo, e: Int) = Unit
        override fun onServiceResolved(i: NsdServiceInfo) {
            val all = if (Build.VERSION.SDK_INT >= 34) i.hostAddresses else listOfNotNull(i.host)
            val address = all.firstOrNull { it is java.net.Inet4Address } ?: all.firstOrNull() ?: return
            phones.value = phones.value.filter { it.name != i.serviceName } + Phone(i.serviceName, address, i.port, i.attributes["id"]?.decodeToString())
        }
    })

    override fun onServiceLost(s: NsdServiceInfo) { phones.value = phones.value.filter { it.name != s.serviceName } }
    override fun onDiscoveryStarted(t: String) = Unit
    override fun onDiscoveryStopped(t: String) = Unit
    override fun onStartDiscoveryFailed(t: String, e: Int) = Unit
    override fun onStopDiscoveryFailed(t: String, e: Int) = Unit
}
