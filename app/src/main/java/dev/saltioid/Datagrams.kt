package dev.saltioid

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/*
 * Video for the tablet in datagrams. In a TCP stream one lost packet holds up all
 * that comes after it, and after a still moment TCP starts slowly again: a large
 * frame then takes several trips. Here a frame leaves at once, a lost packet is
 * mended from the others or asked for again, and only that frame waits for it.
 *
 * A frame is encrypted as a whole and then cut: "SV", frame number, piece, pieces,
 * length of the frame. Pieces from [pieces] on are parity: the n-th of p is the XOR
 * of every p-th piece from the n-th on.
 */
object Datagrams {
    const val PIECE = 1380
    const val HEAD = 14
    private const val GROUP = 10

    fun pieces(size: Int) = (size + PIECE - 1) / PIECE
    fun parities(pieces: Int) = (pieces + GROUP - 1) / GROUP

    fun head(b: ByteBuffer, frame: Int, piece: Int, pieces: Int, size: Int) {
        b.put('S'.code.toByte()).put('V'.code.toByte()).putInt(frame).putShort(piece.toShort()).putShort(pieces.toShort()).putInt(size)
    }

    fun parity(data: ByteArray, n: Int, of: Int): ByteArray {
        val x = ByteArray(PIECE)
        for (i in n until pieces(data.size) step of) {
            val at = i * PIECE
            for (k in 0 until minOf(PIECE, data.size - at)) x[k] = (x[k].toInt() xor data[at + k].toInt()).toByte()
        }
        return x
    }
}

/** On the phone. [send] is called for one frame after another, [again] from any thread. */
class VideoSender(private val sock: DatagramSocket, private val to: SocketAddress) {
    internal class Kept(val frame: Int, val data: ByteArray)
    private val kept = arrayOfNulls<Kept>(64)
    private val buf = ByteArray(Datagrams.HEAD + Datagrams.PIECE)
    private val packet = DatagramPacket(buf, buf.size, to)
    @Volatile var packets = 0L
        private set
    @Volatile var repeats = 0L
        private set

    @Synchronized
    private fun one(frame: Int, piece: Int, pieces: Int, size: Int, from: ByteArray, at: Int, n: Int) {
        val b = ByteBuffer.wrap(buf)
        Datagrams.head(b, frame, piece, pieces, size)
        b.put(from, at, n)
        packet.length = Datagrams.HEAD + n
        // One that cannot leave is as good as lost on the way
        try { sock.send(packet) } catch (e: java.io.IOException) { if (sock.isClosed) throw e }
        packets++
    }

    private fun piece(k: Kept, i: Int) {
        val n = Datagrams.pieces(k.data.size)
        one(k.frame, i, n, k.data.size, k.data, i * Datagrams.PIECE, minOf(Datagrams.PIECE, k.data.size - i * Datagrams.PIECE))
    }

    internal fun keep(frame: Int, data: ByteArray) = Kept(frame, data).also { synchronized(kept) { kept[frame and 63] = it } }

    fun send(frame: Int, data: ByteArray) {
        val k = keep(frame, data)
        val n = Datagrams.pieces(data.size)
        for (i in 0 until n) piece(k, i)
        val p = Datagrams.parities(n)
        for (i in 0 until p) one(frame, n + i, n, data.size, Datagrams.parity(data, i, p), 0, Datagrams.PIECE)
    }

    /** One piece of it once more: who got nothing of the last frames learns that there were any, and asks. */
    fun nudge(frame: Int) {
        val k = synchronized(kept) { kept[frame and 63] }?.takeIf { it.frame == frame } ?: return
        piece(k, 0)
    }

    /** No pieces named: all of it, as nothing has come. */
    fun again(frame: Int, pieces: List<Int>) {
        val k = synchronized(kept) { kept[frame and 63] }?.takeIf { it.frame == frame } ?: return
        val n = Datagrams.pieces(k.data.size)
        for (i in pieces.ifEmpty { (0 until n).toList() }) if (i in 0 until n) { piece(k, i); repeats++ }
    }
}

/**
 * On the tablet: gives frames to [deliver] whole and in order; it says whether it
 * could use one (it is encrypted) and whether that one can be shown without those before it.
 */
class VideoReceiver(
    private val sock: DatagramSocket,
    private val deliver: (Int, ByteArray) -> Boolean,
    private val startsAnew: (Int, ByteArray) -> Boolean,
    private val ask: (Int, List<Int>) -> Unit,
    private val askAnew: () -> Unit,
    private val now: () -> Long = System::nanoTime,
) {
    private class Part(val pieces: Int, val size: Int, val since: Long) {
        val data = ByteArray(pieces * Datagrams.PIECE)
        val have = BooleanArray(pieces)
        val parity = arrayOfNulls<ByteArray>(Datagrams.parities(pieces))
        var left = pieces
        var asked = 0L
        var last = since
        val whole get() = left == 0

        fun put(i: Int, b: ByteArray, at: Int, n: Int): Boolean {
            if (i < pieces) {
                if (have[i] || n != minOf(Datagrams.PIECE, size - i * Datagrams.PIECE)) return false
                System.arraycopy(b, at, data, i * Datagrams.PIECE, n)
                have[i] = true
                left--
                mend(i % parity.size)
            } else {
                val p = i - pieces
                if (p >= parity.size || parity[p] != null || n != Datagrams.PIECE) return false
                parity[p] = b.copyOfRange(at, at + n)
                mend(p)
            }
            return true
        }

        private fun mend(p: Int) {
            val x = parity[p] ?: return
            var gone = -1
            for (i in p until pieces step parity.size) if (!have[i]) { if (gone >= 0) return; gone = i }
            if (gone < 0) return
            val out = x.copyOf()
            for (i in p until pieces step parity.size) if (i != gone) {
                val at = i * Datagrams.PIECE
                for (k in 0 until Datagrams.PIECE) out[k] = (out[k].toInt() xor data[at + k].toInt()).toByte()
            }
            System.arraycopy(out, 0, data, gone * Datagrams.PIECE, Datagrams.PIECE)
            have[gone] = true
            left--
            mended++
        }

        var mended = 0
    }

    private val parts = java.util.TreeMap<Int, Part>()
    private var next = 0
    private var anew = false // nothing can be shown before a whole picture comes
    private var askedAnew = 0L
    private val none = java.util.TreeMap<Int, Long>() // when it was asked for those of which nothing came
    /** What was lost on the way and what the others told of it. */
    var mended = 0L
        private set
    var asked = 0L
        private set

    /** Until the socket is closed. */
    fun run() {
        val p = DatagramPacket(ByteArray(2048), 2048)
        while (!sock.isClosed) {
            sock.soTimeout = if (parts.isEmpty() && !anew) 0 else 3
            p.length = 2048
            try {
                sock.receive(p)
                take(p.data, p.length)
            } catch (e: SocketTimeoutException) { /* time to ask */
            } catch (e: java.net.PortUnreachableException) { /* the stream knows better whether the phone is gone */ }
            look()
        }
    }

    /** Something has come at all. */
    @Volatile var came = false
        private set

    fun take(b: ByteArray, len: Int) {
        if (len <= Datagrams.HEAD || b[0] != 'S'.code.toByte() || b[1] != 'V'.code.toByte()) return
        val h = ByteBuffer.wrap(b, 2, Datagrams.HEAD - 2)
        val frame = h.int
        val piece = h.short.toInt() and 0xffff
        val pieces = h.short.toInt() and 0xffff
        val size = h.int
        if (frame < next || frame > next + 256 || size !in 1..(8 shl 20) || pieces != Datagrams.pieces(size)) return
        came = true
        val t = now()
        val part = parts.getOrPut(frame) { Part(pieces, size, t) }
        if (part.pieces != pieces || part.size != size) return
        if (part.put(piece, b, Datagrams.HEAD, len - Datagrams.HEAD)) part.last = t
        flush()
    }

    private fun flush() {
        while (true) {
            val (n, p) = parts.firstEntry() ?: return
            if (!p.whole) {
                // Waiting for one that starts anew, whole ones after it may be it
                if (anew) parts.entries.firstOrNull { it.value.whole && startsAnew(it.key, it.value.data.copyOf(it.value.size)) }?.let { parts.headMap(it.key).clear(); next = it.key; continue }
                return
            }
            if (n != next && !anew) return
            val d = p.data.copyOf(p.size)
            parts.remove(n)
            mended += p.mended
            if (anew && !startsAnew(n, d)) { next = n + 1; continue }
            next = n + 1
            if (deliver(n, d)) anew = false else giveUp(now())
        }
    }

    private fun giveUp(t: Long) {
        anew = true
        askedAnew = t
        askAnew()
    }

    /** Asks for what is missing: soon, but not while it may still be on its way. */
    fun look() {
        val t = now()
        if (anew) {
            if (t - askedAnew > 200_000_000) giveUp(t)
            // Only what may start anew is worth anything now, and that asks for itself below
        }
        none.headMap(next).clear()
        val newest = parts.lastEntry()?.key ?: return
        val oldest = parts.firstEntry()!!
        if (!anew && t - minOf(oldest.value.since, oldest.value.last) > 250_000_000) { parts.clear(); next = newest + 1; return giveUp(t) }
        if (!anew) for (n in next until minOf(newest, next + 8)) if (n !in parts) {
            // Not a single piece of it came
            val after = parts.higherEntry(n)!!.value
            if (t - after.since > 2_000_000 && t - (none[n] ?: 0) > 25_000_000) { none[n] = t; asked++; ask(n, emptyList()) }
        }
        for ((n, p) in parts) {
            if (p.whole) continue
            val quiet = t - p.last > if (newest > n) 1_000_000 else 4_000_000
            if (!quiet || t - p.asked < 20_000_000) continue
            p.asked = t
            val gone = p.have.indices.filter { !p.have[it] }.take(300)
            asked += gone.size
            ask(n, gone)
        }
        if (anew) while (parts.size > 32) parts.pollFirstEntry()
    }
}
