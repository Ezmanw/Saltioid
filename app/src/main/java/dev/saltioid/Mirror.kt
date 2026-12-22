package dev.saltioid

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

private const val SERVICE = "_saltioid._tcp"

/**
 * Both ends know the code shown on the phone; everything after the two salts is
 * encrypted with keys made from it, one for each direction, so nobody else on
 * the Wi-Fi can watch or type.
 */
class SecureChannel(input: InputStream, output: OutputStream, code: String, host: Boolean) {
    private val rx = DataInputStream(input.buffered(1 shl 16))
    private val tx = DataOutputStream(output.buffered(1 shl 16))
    private val rxKey: SecretKeySpec
    private val txKey: SecretKeySpec
    private var rxCount = 0L
    private var txCount = 0L

    init {
        val mine = ByteArray(16).also { SecureRandom().nextBytes(it) }
        tx.write(mine)
        tx.flush()
        val theirs = ByteArray(16).also { rx.readFully(it) }
        val salt = if (host) mine + theirs else theirs + mine
        val spec = PBEKeySpec(code.uppercase().filter { it.isLetterOrDigit() }.toCharArray(), salt, 100_000, 512)
        val k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val toHost = SecretKeySpec(k, 0, 32, "AES")
        val toClient = SecretKeySpec(k, 32, 32, "AES")
        rxKey = if (host) toHost else toClient
        txKey = if (host) toClient else toHost
    }

    private fun cipher(mode: Int, key: SecretKeySpec, n: Long) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(n).array()))
    }

    @Synchronized
    fun send(type: Int, body: ByteArray) {
        val c = cipher(Cipher.ENCRYPT_MODE, txKey, txCount++)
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
        val plain = cipher(Cipher.DECRYPT_MODE, rxKey, rxCount++).doFinal(b)
        return plain[0].toInt() to plain.copyOfRange(1, plain.size)
    }

    companion object {
        const val HELLO = 1 // w, h, mm w, mm h: the client's screen
        const val TOUCH = 2 // slot, x, y, action
        const val KEY = 3 // code, down
        const val VIDEO = 4 // codec flags, then H.264
        const val SIZE = 5 // w, h of the video that follows

        fun ints(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 4).apply { v.forEach(::putInt) }.array()
        fun ints(b: ByteArray): IntArray = IntArray(b.size / 4).also { ByteBuffer.wrap(b).asIntBuffer().get(it) }
    }
}

/** On the phone: lends the guest's display to one tablet, which becomes the screen. */
object MirrorHost {
    val code = MutableStateFlow<String?>(null)
    val client = MutableStateFlow<Mode?>(null)
    private var server: ServerSocket? = null
    private var nsd: Pair<NsdManager, NsdManager.RegistrationListener>? = null

    fun newCode(): String {
        val abc = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // nothing that looks alike
        val r = SecureRandom()
        return (1..8).map { abc[r.nextInt(abc.length)] }.joinToString("").chunked(4).joinToString("-")
    }

    fun start(c: Context) {
        if (server != null) return
        val s = ServerSocket(0)
        server = s
        code.value = newCode()
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) = Engine.log("mirror: not announced ($e)")
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) = Unit
        }
        val m = c.getSystemService(NsdManager::class.java)
        m.registerService(
            NsdServiceInfo().apply { serviceName = "Saltioid on ${Build.MODEL}"; serviceType = SERVICE; port = s.localPort },
            NsdManager.PROTOCOL_DNS_SD, listener,
        )
        nsd = m to listener
        thread(name = "mirror") {
            var wrong = 0
            while (!s.isClosed) {
                val sock = runCatching { s.accept() }.getOrNull() ?: break
                val known = runCatching { sock.use { serve(it, code.value ?: return@use false) } }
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
        nsd?.let { (m, l) -> runCatching { m.unregisterService(l) } }
        nsd = null
        runCatching { server?.close() }
        server = null
        code.value = null
        live?.let { runCatching { it.close() } }
    }

    @Volatile private var live: Socket? = null

    /** false: the client did not know the code. */
    private fun serve(sock: Socket, code: String): Boolean {
        sock.tcpNoDelay = true
        sock.soTimeout = 10_000
        val ch = SecureChannel(sock.getInputStream(), sock.getOutputStream(), code, true)
        val (type, body) = runCatching { ch.receive() }.getOrElse { return false }
        if (type != SecureChannel.HELLO) return false
        sock.soTimeout = 0
        live = sock
        val (w0, h0, mmw, mmh) = SecureChannel.ints(body)
        // Few encoders go beyond the first, and some not that far
        for (most in listOf(2560, 1920, 1280)) {
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val scale = minOf(1f, most.toFloat() / maxOf(w0, h0))
            val size = runCatching { configure(enc, w0, h0, scale) }.getOrElse {
                enc.release()
                Engine.log("mirror: no video of $most ($it)")
                null
            } ?: continue
            try {
                show(sock, ch, enc, size.first, size.second, mmw, mmh)
            } finally {
                live = null
                runCatching { enc.stop() }
                enc.release()
            }
            return true
        }
        return true
    }

    private fun configure(enc: MediaCodec, w0: Int, h0: Int, scale: Float): Pair<Int, Int> {
        // Encoders want even sizes
        val w = (w0 * scale).toInt().coerceAtLeast(64) and 1.inv()
        val h = (h0 * scale).toInt().coerceAtLeast(64) and 1.inv()
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (w * h * 5).coerceIn(6_000_000, 30_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return w to h
    }

    private fun show(sock: Socket, ch: SecureChannel, enc: MediaCodec, w: Int, h: Int, mmw: Int, mmh: Int) {
        val surface = enc.createInputSurface()
        enc.start()
        ch.send(SecureChannel.SIZE, SecureChannel.ints(w, h))
        Native.setSize(w, h, mmw, mmh)
        Native.setSurface(Native.ENCODER, surface)
        client.value = Mode(w, h, mmw, mmh)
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
                    ch.send(SecureChannel.VIDEO, out)
                }
            }
            runCatching { sock.close() }
        }.let { video ->
            runCatching {
                while (true) {
                    val (t, b) = ch.receive()
                    val v = SecureChannel.ints(b)
                    when (t) {
                        SecureChannel.TOUCH -> Native.touch(v[0], v[1], v[2], v[3])
                        SecureChannel.KEY -> Native.key(v[0], v[1] != 0)
                    }
                }
            }
            sock.close()
            video.join()
        }
        Native.setSurface(Native.ENCODER, null)
        surface.release()
    }
}

/** On the tablet: shows a phone's Linux and sends back touches and keys. */
class MirrorClient(
    private val address: java.net.InetAddress,
    private val port: Int,
    private val code: String,
    private val mode: Mode,
    private val surface: Surface,
    private val onEnd: (String?) -> Unit,
) : InputSink {
    @Volatile private var ch: SecureChannel? = null
    private val sock = Socket()
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun start() = thread(name = "mirror") {
        var shown = false
        var dec: MediaCodec? = null
        val r = runCatching {
            sock.tcpNoDelay = true
            sock.connect(java.net.InetSocketAddress(address, port), 8000)
            val c = SecureChannel(sock.getInputStream(), sock.getOutputStream(), code, false)
            c.send(SecureChannel.HELLO, SecureChannel.ints(mode.w, mode.h, mode.mmW, mode.mmH))
            val info = MediaCodec.BufferInfo()
            while (true) {
                val (t, b) = c.receive()
                if (t == SecureChannel.SIZE) {
                    val (w, h) = SecureChannel.ints(b)
                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
                    if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                        configure(f, surface, null, 0)
                        start()
                    }
                    ch = c
                    shown = true
                } else if (t == SecureChannel.VIDEO) {
                    val d = dec ?: continue
                    var i = d.dequeueInputBuffer(0)
                    while (i < 0) {
                        drain(d, info)
                        i = d.dequeueInputBuffer(5_000)
                    }
                    d.getInputBuffer(i)!!.apply { clear(); put(b, 4, b.size - 4) }
                    val config = ByteBuffer.wrap(b).int and MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    d.queueInputBuffer(i, 0, b.size - 4, System.nanoTime() / 1000, config)
                    drain(d, info)
                }
            }
        }
        ch = null
        runCatching { dec?.stop() }
        dec?.release()
        runCatching { sock.close() }
        sender.shutdownNow()
        Engine.log("mirror: ${r.exceptionOrNull()}")
        onEnd(if (shown) null else "Could not connect. Check the code and that both devices are on the same Wi-Fi.")
    }

    private fun drain(d: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val o = d.dequeueOutputBuffer(info, 0)
            if (o >= 0) d.releaseOutputBuffer(o, true) else if (o != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return
        }
    }

    private fun post(type: Int, vararg v: Int) {
        val c = ch ?: return
        runCatching { sender.execute { runCatching { c.send(type, SecureChannel.ints(*v)) } } }
    }

    override fun touch(slot: Int, x: Int, y: Int, action: Int) = post(SecureChannel.TOUCH, slot, x, y, action)
    override fun key(code: Int, down: Boolean) = post(SecureChannel.KEY, code, if (down) 1 else 0)
    fun stop() { runCatching { sock.close() } }
}

data class Phone(val name: String, val address: java.net.InetAddress, val port: Int)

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
            phones.value = phones.value.filter { it.name != i.serviceName } + Phone(i.serviceName, address, i.port)
        }
    })

    override fun onServiceLost(s: NsdServiceInfo) { phones.value = phones.value.filter { it.name != s.serviceName } }
    override fun onDiscoveryStarted(t: String) = Unit
    override fun onDiscoveryStopped(t: String) = Unit
    override fun onStartDiscoveryFailed(t: String, e: Int) = Unit
    override fun onStopDiscoveryFailed(t: String, e: Int) = Unit
}
