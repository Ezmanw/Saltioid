package dev.saltioid

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The clipboard, as the Android image speaks it on port 5562: version 1 of Kernarium's clipboard wire. */
class ClipWire(input: InputStream, private val out: OutputStream, private val got: (String) -> Unit) {
    private val rx = DataInputStream(input.buffered())
    private var epoch = 0L
    private var session = 0L
    private var id = 0L
    private var open = false
    private var waiting: String? = null // not taken yet: the guest is locked or not there
    private var sent: String? = null

    data class Frame(val kind: Int, val flags: Int, val epoch: Long, val session: Long, val id: Long, val ref: Long, val elig: Int, val clip: Int, val reason: Int, val text: String?)

    /** Until the other end closes. */
    fun serve() {
        val hello = read()
        if (hello.kind != HELLO_G) throw IOException("The clipboard begins with ${hello.kind}")
        synchronized(this) {
            epoch = hello.epoch
            session = hello.session
            out.write(frame(HELLO_H, epoch, session, 0, null))
            out.flush()
            open = true
            waiting?.let(::send)
        }
        while (true) {
            val f = read()
            if (f.epoch != epoch) throw IOException("The clipboard has another epoch")
            when (f.kind) {
                // What it had before this connection is old news, unless a lock held it back
                CLIP -> if (f.flags and RECONCILE == 0 || f.flags and RELEASE != 0) got(f.text!!)
                ACK -> synchronized(this) { if (f.ref == id) waiting = if (f.flags and APPLIED == 0 && f.reason in 4..7) sent else null }
                STATE -> synchronized(this) { if (f.elig == 0) waiting?.let(::send) }
            }
        }
    }

    @Synchronized
    fun set(text: String) {
        if (text.length > MOST) return
        waiting = text
        if (open) send(text)
    }

    private fun send(text: String) {
        sent = text
        out.write(frame(SET, epoch, session, ++id, text))
        out.flush()
    }

    private fun read(): Frame {
        val n = ByteArray(4).also(rx::readFully).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int }
        if (n !in 40..MOST_BYTES) throw IOException("The clipboard has a frame of $n bytes")
        return parse(ByteArray(n).also(rx::readFully))
    }

    companion object {
        const val HELLO_H = 1
        const val SET = 2
        const val HELLO_G = 17
        const val STATE = 18
        const val CLIP = 19
        const val ACK = 21
        private const val HTML = 2
        private const val APPLIED = 4
        private const val RECONCILE = 8
        private const val RELEASE = 64
        private const val MOST = 131_072
        private const val MOST_BYTES = 393_260

        fun frame(kind: Int, epoch: Long, session: Long, id: Long, text: String?): ByteArray {
            val t = text?.toByteArray()
            val n = 40 + if (t != null) 4 + t.size else 0
            return ByteBuffer.allocate(4 + n).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(n).put(1).put(kind.toByte()).putShort(0).putLong(epoch).putLong(session).putLong(id).putLong(0).putInt(0)
                if (t != null) putInt(t.size).put(t)
            }.array()
        }

        /** After the length. HTML is left out: plain text always comes with it. */
        fun parse(b: ByteArray): Frame {
            val r = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            if (r.get().toInt() != 1) throw IOException("The clipboard has another version")
            val kind = r.get().toInt()
            val flags = r.short.toInt()
            val (epoch, session, id, ref) = LongArray(4) { r.long }.toList()
            val elig = r.get().toInt()
            val clip = r.get().toInt()
            val reason = r.get().toInt()
            r.get()
            val text = if (kind != CLIP && kind != SET) null else {
                val n = if (b.size >= 44) r.int else -1
                if (n < 0 || n > r.remaining() || (flags and HTML == 0 && n != r.remaining())) throw IOException("The clipboard has a broken text")
                String(b, 44, n)
            }
            return Frame(kind, flags, epoch, session, id, ref, elig, clip, reason, text)
        }
    }
}

/** Movement for the Android guest, port 5556. It says which sensors its apps want, and how often. */
object MotionWire {
    const val ACCELEROMETER = 1
    const val MAGNET = 2
    const val GYROSCOPE = 4
    const val ORIENTATION = 27

    /** Periods in microseconds; 0: nobody wants it. */
    data class Demand(val accelerometer: Int, val gyroscope: Int, val magnet: Int, val orientation: Boolean)

    fun record(sensor: Int, x: Float, y: Float, z: Float, status: Int = 0): ByteArray =
        ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).put("ANS1".toByteArray()).putShort(sensor.toShort()).put(status.toByte()).put(0)
            .putFloat(x).putFloat(y).putFloat(z).array()

    fun read(i: DataInputStream): Demand {
        val head = ByteArray(16).also(i::readFully)
        val v = head[3] - '0'.code.toByte()
        if (String(head, 0, 3) != "ANC" || v !in 1..3) throw IOException("The sensors speak another language")
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val mask = b.getInt(4)
        val magnet = if (v == 3) ByteArray(4).also(i::readFully).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int } else 0
        fun on(bit: Int, period: Int) = if (mask shr bit and 1 != 0) period.coerceAtLeast(5000) else 0 // faster needs a permission
        return Demand(on(0, b.getInt(8)), on(1, b.getInt(12)), if (v == 3) on(3, magnet) else 0, v >= 2 && mask and 16 != 0)
    }

    /** Which way up, as Surface.ROTATION_*: [degrees] clockwise from upright. Near the diagonal it stays as it was. */
    fun turned(degrees: Int, before: Int): Int {
        if (degrees < 0) return before // lying flat
        val now = (4 - ((degrees + 45) / 90) % 4) % 4
        val from = Math.floorMod(degrees - (4 - before) % 4 * 90 + 180, 360) - 180
        return if (Math.abs(from) < 60) before else now
    }
}
