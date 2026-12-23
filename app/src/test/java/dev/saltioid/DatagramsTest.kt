package dev.saltioid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DatagramsTest {
    private val home = InetAddress.getLoopbackAddress()
    private fun frame(n: Int) = Random(n.toLong()).let { r -> ByteArray(5 + r.nextInt(if (n % 30 == 0) 300_000 else 60_000)).also(r::nextBytes).also { it[0] = (n % 30 == 0).compareTo(false).toByte() } }

    /** Sends [count] frames through a network that loses and swaps packets; how many arrived, and the worst wait in ms. */
    private fun run(count: Int, loss: Double, dead: IntRange = IntRange.EMPTY): Triple<List<Int>, Double, VideoReceiver> {
        val rx = DatagramSocket(0, home).apply { receiveBufferSize = 1 shl 22 }
        val relay = DatagramSocket(0, home).apply { receiveBufferSize = 1 shl 22 }
        val tx = DatagramSocket(0, home)
        val sender = VideoSender(tx, InetSocketAddress(home, relay.localPort))
        val got = Collections.synchronizedList(ArrayList<Int>())
        val sent = LongArray(count + 100)
        var worst = 0L
        val end = CountDownLatch(1)
        val key = java.util.concurrent.atomic.AtomicBoolean()
        val asks = java.util.concurrent.Executors.newScheduledThreadPool(1)
        val kinds = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
        val r = VideoReceiver(rx, { n, b ->
            assertArrayEquals(frame(n), b)
            got += n
            worst = maxOf(worst, System.nanoTime() - sent[n])
            if (n >= count - 1) end.countDown()
            true
        }, { n, b -> b[0] == 1.toByte() && kinds[n] != null }, { n, p -> asks.schedule({ sender.again(n, p) }, 2, TimeUnit.MILLISECONDS) }, { key.set(true) })
        val t = thread { runCatching { r.run() }.onFailure { if (!rx.isClosed) it.printStackTrace() } }
        thread {
            val rnd = Random(7)
            val p = DatagramPacket(ByteArray(2048), 2048)
            var late: DatagramPacket? = null
            runCatching {
                while (true) {
                    p.length = 2048
                    relay.receive(p)
                    val n = java.nio.ByteBuffer.wrap(p.data, 2, 4).int
                    if (n in dead || rnd.nextDouble() < loss) continue
                    val q = DatagramPacket(p.data.copyOf(p.length), p.length, home, rx.localPort)
                    if (late == null && rnd.nextInt(50) == 0) { late = q; continue }
                    rx@ while (true) { relay.send(q); break }
                    late?.let { relay.send(it); late = null }
                }
            }
        }
        for (n in 0 until count) {
            if (n % 30 == 0) kinds[n] = true
            sent[n] = System.nanoTime()
            sender.send(n, frame(n))
            Thread.sleep(8)
        }
        for (n in count until count + 60) { // what the encoder repeats while nothing moves
            if (end.await(8, TimeUnit.MILLISECONDS)) break
            sent[n] = System.nanoTime()
            if (n % 30 == 0) kinds[n] = true
            sender.send(n, frame(n))
        }
        end.await(3, TimeUnit.SECONDS)
        rx.close(); relay.close(); tx.close(); t.join(2000); asks.shutdownNow()
        println("loss $loss dead $dead: ${got.size} of $count frames, worst ${worst / 1e6} ms, ${r.mended} mended, ${r.asked} asked for, anew ${key.get()}")
        return Triple(got.toList(), worst / 1e6, r)
    }

    @Test fun nothingLost() {
        val (got, _, r) = run(150, 0.0)
        assertEquals((0 until 150).toList(), got.take(150))
        assertEquals(0L, r.asked)
    }

    @Test fun aBadNetworkLosesNoFrame() {
        val (got, _, r) = run(200, 0.03)
        assertEquals((0 until 200).toList(), got.take(200))
        assertTrue(r.mended > r.asked) // most without asking
    }

    @Test fun aVeryBadOne() {
        val (got, _, _) = run(150, 0.15)
        assertEquals(got.sorted(), got)
        assertTrue(got.size > 100)
    }

    /** Too much is lost: it goes on with the next whole picture, never with half of one. */
    @Test fun goesOnAfterAGap() {
        val (got, _, _) = run(200, 0.0, 40..75)
        assertEquals(got.distinct().sorted(), got)
        assertEquals((0 until 40).toList(), got.takeWhile { it < 40 })
        val after = got.first { it >= 40 }
        assertEquals("begins with a whole picture", 0, after % 30)
        assertTrue(got.containsAll((after until 200).toList()))
    }

    /** The last frames get lost and nothing follows: one piece is enough to get them all. */
    @Test fun theLastFramesAreNotForgotten() {
        val rx = DatagramSocket(0, home)
        val tx = DatagramSocket(0, home)
        val sender = VideoSender(tx, InetSocketAddress(home, rx.localPort))
        val nowhere = DatagramSocket(0, home)
        val got = Collections.synchronizedList(ArrayList<Int>())
        val r = VideoReceiver(rx, { n, b -> assertArrayEquals(frame(n), b); got += n; true }, { _, _ -> false }, { n, p -> sender.again(n, p) }, { error("nothing is lost for good") })
        thread { runCatching { r.run() } }
        for (n in 0..4) sender.send(n, frame(n))
        /* A busy computer may need its time; a frame that is forgotten never comes */
        fun all(n: Int) { val end = System.nanoTime() + 3_000_000_000; while (got.size < n && System.nanoTime() < end) Thread.sleep(5) }
        all(5)
        assertEquals((0..4).toList(), got.toList())
        // 5 to 7 go where nobody is, but the sender has them
        val far = VideoSender(tx, InetSocketAddress(home, nowhere.localPort))
        for (n in 5..7) { far.send(n, frame(n)); sender.keep(n, frame(n)) }
        Thread.sleep(50)
        assertEquals("nothing of them came yet", 5, got.size)
        sender.nudge(7)
        all(8)
        assertEquals((0..7).toList(), got.toList())
        rx.close(); tx.close(); nowhere.close()
    }

    @Test fun overdueFramesAreNoticed() {
        var t = 1_000_000_000L
        val held = ArrayList<Boolean>()
        val p = Pace(10_000_000, { t }, { held += it }, {})
        assertEquals(null, p.overdue())
        for (n in 1..3) p.sending(1000, n)
        assertEquals(listOf(true), held)
        assertEquals(null, p.overdue())
        t += 70_000_000
        assertEquals(3, p.overdue())
        assertEquals("not at once again", null, p.overdue())
        t += 45_000_000
        assertEquals(3, p.overdue())
        p.arrived(3)
        assertEquals(listOf(true, false), held)
        t += 500_000_000
        assertEquals(null, p.overdue())
    }

    @Test fun rubbishIsIgnored() {
        val s = DatagramSocket(0, home)
        val r = VideoReceiver(s, { _, _ -> error("") }, { _, _ -> false }, { _, _ -> }, {})
        val rnd = Random(1)
        repeat(20_000) {
            val b = ByteArray(rnd.nextInt(1500)).also(rnd::nextBytes)
            if (b.size > 14) { b[0] = 'S'.code.toByte(); b[1] = 'V'.code.toByte(); for (i in 2..5) b[i] = 0; if (it % 2 == 0) { b[8] = 0; b[10] = 0; b[11] = 0 } }
            r.take(b, b.size)
        }
        s.close()
    }
}
