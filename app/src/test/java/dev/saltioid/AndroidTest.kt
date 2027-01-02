package dev.saltioid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/** The frames are Kernarium's golden ones (tests/unit/andarium/fixtures), which its Android image is tested with. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class AndroidTest {
    private fun hex(s: String) = s.split(' ').map { it.toInt(16).toByte() }.toByteArray()
    private val who = "88 77 66 55 44 33 22 11 08 07 06 05 04 03 02 01"
    private val epoch = 0x1122334455667788L
    private val session = 0x0102030405060708L

    @Test fun clipboardFrames() {
        assertArrayEquals(hex("28 00 00 00 01 01 00 00 $who 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"), ClipWire.frame(ClipWire.HELLO_H, epoch, session, 0, null))
        assertArrayEquals(hex("31 00 00 00 01 02 00 00 $who 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 05 00 00 00 68 65 6c 6c 6f"), ClipWire.frame(ClipWire.SET, epoch, session, 1, "hello"))
        assertArrayEquals(hex("36 00 00 00 01 02 00 00 $who 05 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 0a 00 00 00 61 c3 a9 e2 82 ac f0 9f 99 82"), ClipWire.frame(ClipWire.SET, epoch, session, 5, "aé€🙂"))
        val f = ClipWire.parse(hex("01 13 03 00 $who 09 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 01 00 00 06 00 00 00 73 65 63 72 65 74 3c 69 3e 73 65 63 72 65 74 3c 2f 69 3e"))
        assertEquals(ClipWire.Frame(19, 3, epoch, session, 9, 0, 0, 1, 0, "secret"), f)
        val refused = ClipWire.parse(hex("01 15 00 00 $who 13 00 00 00 00 00 00 00 03 00 00 00 00 00 00 00 00 01 04 00"))
        assertEquals("21 0 3 4", refused.run { "$kind $flags $ref $reason" })
    }

    @Test fun clipboardTalk() {
        val toUs = PipedOutputStream()
        val fromUs = PipedOutputStream()
        val guest = DataInputStream(PipedInputStream(fromUs, 1 shl 16))
        val got = ArrayList<String>()
        val w = ClipWire(PipedInputStream(toUs, 1 shl 16), fromUs) { synchronized(got) { got += it } }
        w.set("before it was there")
        val t = thread { runCatching { w.serve() } }
        fun guestSays(s: String) { toUs.write(hex(s)); toUs.flush() }
        fun heard(): ClipWire.Frame {
            val n = Integer.reverseBytes(guest.readInt())
            return ClipWire.parse(ByteArray(n).also(guest::readFully))
        }
        guestSays("28 00 00 00 01 11 00 00 $who 07 00 00 00 00 00 00 00 03 00 00 00 00 00 00 00 00 01 00 00")
        assertEquals(ClipWire.HELLO_H, heard().kind)
        assertEquals("before it was there", heard().text)
        // Refused by the lock screen: again once it is open
        guestSays("28 00 00 00 01 15 00 00 $who 13 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00 00 01 04 00")
        guestSays("28 00 00 00 01 12 00 00 $who 07 00 00 00 00 00 00 00 04 00 00 00 00 00 00 00 00 01 00 00")
        heard().run { assertEquals("before it was there", text); assertEquals(2L, id) }
        // What it had before is not news; what was copied is
        guestSays("31 00 00 00 01 13 08 00 $who 0a 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 01 00 00 05 00 00 00 61 67 61 69 6e")
        guestSays("38 00 00 00 01 13 00 00 $who 08 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 01 00 00 0c 00 00 00 66 72 6f 6d 20 61 6e 64 72 6f 69 64")
        toUs.close()
        t.join(5000)
        assertEquals(listOf("from android"), got)
    }

    @Test fun motion() {
        assertArrayEquals(hex("41 4e 53 31 1b 00 00 00 00 00 40 40 00 00 00 00 00 00 00 00"), MotionWire.record(MotionWire.ORIENTATION, 3f, 0f, 0f))
        assertArrayEquals(hex("41 4e 53 31 02 00 03 00 00 00 00 00 00 00 c8 41 00 00 20 c2"), MotionWire.record(MotionWire.MAGNET, 0f, 25f, -40f, 3))
        fun ask(version: Int, vararg v: Int) = MotionWire.read(DataInputStream(ByteArrayInputStream(
            ByteBuffer.allocate(4 + v.size * 4).order(ByteOrder.LITTLE_ENDIAN).put("ANC$version".toByteArray()).apply { v.forEach(::putInt) }.array())))
        assertEquals(MotionWire.Demand(20000, 0, 0, false), ask(1, 1, 20000, 10000))
        assertEquals(MotionWire.Demand(5000, 10000, 100000, true), ask(3, 0b11011, 2000, 10000, 100000))
        assertTrue(runCatching { ask(4, 0, 0, 0) }.isFailure)
        assertTrue(runCatching { MotionWire.read(DataInputStream(ByteArrayInputStream(ByteArray(3)))) }.exceptionOrNull() is EOFException)
    }

    @Test fun turning() {
        assertEquals(0, MotionWire.turned(10, 0))
        assertEquals(3, MotionWire.turned(90, 0)) // clockwise
        assertEquals(1, MotionWire.turned(270, 0))
        assertEquals(2, MotionWire.turned(180, 0))
        assertEquals("held askew it stays", 0, MotionWire.turned(50, 0))
        assertEquals(3, MotionWire.turned(50, 3))
        assertEquals(0, MotionWire.turned(355, 3))
        assertEquals("flat", 3, MotionWire.turned(-1, 3))
        assertEquals(1, MotionWire.turned(300, 1))
    }

    @Test fun kernelLine() {
        assertEquals(listOf("root=/dev/ram0", "androidboot.hardware=andarium", "virtio_snd.pcm_buffer_ms=320"),
            AndroidImage.bootArgs(" console=hvc0 root=/dev/ram0 androidboot.console=hvc0  panic=-1 8250.nr_uarts=0\nandroidboot.hardware=andarium virtio_snd.pcm_buffer_ms=320\n"))
    }

    @Test fun whatItsLauncherAdds() {
        assertEquals(listOf("quiet"), AndroidImage.bootArgs("androidboot.serialno=umlandroid17 quiet androidboot.hw_timeout_multiplier=5"))
        assertEquals(listOf("androidboot.serialno=SALTAB12CD34", "androidboot.hw_timeout_multiplier=3"), AndroidImage.ownArgs("ab12cd34", 6))
        assertEquals("androidboot.hw_timeout_multiplier=5", AndroidImage.ownArgs("a", 5)[1])
    }

    @Test fun archive() {
        val base = "Payload/Andarium.app/"
        assertEquals("guest/system.img", AndroidImage.wanted("${base}guest/system.img", base))
        assertEquals("root/Magisk.apk", AndroidImage.wanted("${base}root/Magisk.apk", base))
        assertNull(AndroidImage.wanted("${base}Info.plist", base))
        assertNull(AndroidImage.wanted("${base}guest/../../evil", base))
        assertNull(AndroidImage.wanted("guest/system.img", base))
    }

    @Test fun release() {
        val r = JSONArray("""[{"draft":false,"tag_name":"mac-3","assets":[{"name":"Kernarium.dmg","size":1,"browser_download_url":"https://x/a"}]},
            {"draft":false,"tag_name":"v9","assets":[{"name":"notes.txt","size":2,"browser_download_url":"https://x/b"},
            {"name":"Andarium.ipa","size":690000000,"digest":"sha256:ABCD","browser_download_url":"https://x/c"}]}]""")
        assertEquals(AndroidImage.Asset("v9/Andarium.ipa", "https://x/c", 690000000, "abcd"), AndroidImage.newest(r))
        assertNull(AndroidImage.newest(JSONArray("[]")))
    }

    /** Another program (test/gpt.sh: sgdisk) reads the same file, where there is one. */
    @Test fun dataDisk() {
        val f = File.createTempFile("data", ".img")
        try {
            val fs = ByteArray(8192) { (it / 7).toByte() }
            val z = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(fs) } }.toByteArray()
            AndroidImage.dataDisk(f, 1L shl 30, JSONObject(AndroidImage.DATA_DISK), ByteArrayInputStream(z))
            assertEquals(1048576L, AndroidImage.partition(f, "misc"))
            assertEquals(2097152L, AndroidImage.partition(f, "metadata"))
            assertEquals(67108864L, AndroidImage.partition(f, "userdata"))
            assertTrue(runCatching { AndroidImage.partition(f, "nothing") }.isFailure)
            f.inputStream().use { it.skip(2097152); assertArrayEquals(fs, it.readNBytes(8192)) }
            System.getenv("GPT_OUT")?.let { f.copyTo(File(it), true) }
        } finally { f.delete() }
        assertArrayEquals(hex("af 3d c6 0f 83 84 72 47 8e 79 3d 69 d8 47 7d e4"), AndroidImage.guid("0fc63daf-8483-4772-8e79-3d69d8477de4"))
    }

    @Test fun ramdisk() {
        val f = File.createTempFile("boot", ".img")
        val o = File.createTempFile("ramdisk", ".img")
        try {
            val b = ByteBuffer.allocate(512 + 4096 + 8192 + 100).order(ByteOrder.LITTLE_ENDIAN)
            b.position(512)
            b.put("ANDROID!".toByteArray()).putInt(5000).putInt(100)
            b.putInt(512 + 40, 4)
            for (i in 0 until 100) b.put(512 + 4096 + 8192 + i, i.toByte())
            f.writeBytes(b.array())
            AndroidImage.ramdisk(f, 512, o)
            assertArrayEquals(ByteArray(100) { it.toByte() }, o.readBytes())
        } finally { f.delete(); o.delete() }
    }

    @Test fun files() {
        assertEquals("/sdcard", AndroidFiles.real("~"))
        assertEquals("/sdcard/a b/c", AndroidFiles.real("~/a b/c"))
        for (bad in listOf("/data", "~/../data", "~/a\nb")) assertTrue(runCatching { AndroidFiles.real(bad) }.exceptionOrNull() is FileNotFoundException)
        assertEquals(GuestFile("a|b.txt", false, 12, 1_700_000_000_000, true), AndroidFiles.entry("regular file|12|1700000000|./a|b.txt"))
        assertEquals(GuestFile("DCIM", true, 0, 1000, true), AndroidFiles.entry("directory|4096|1|/sdcard/DCIM"))
        assertNull(AndroidFiles.entry("stat: './x': No such file or directory"))
    }

    @Test fun installAnswers() {
        assertNull(AndroidLink.result("Success"))
        assertEquals("This app is not made for 64-bit ARM", AndroidLink.result("Failure [INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract native libraries, res=-113]"))
        assertEquals("ODD: thing", AndroidLink.result("Failure [ODD: thing]"))
    }

    @Test fun sharing() {
        assertEquals(listOf("80", "charging", "on"), Battery(80, 2, 1).linux)
        assertEquals(listOf("7", "discharging", "off"), Battery(7, 3, 0).linux)
        val n = Adding.Now("a", "KDE", 5, "x")
        assertEquals(n.copy(percent = 37, text = "Unpacking foot"), Adding.read("37 Unpacking foot", n))
        assertNull(Adding.read("done", n))
        assertTrue(Adding.read("failed The packages", n)!!.failed)
        val sys = LinuxSystem("a", "a", "debian", "phosh", "u", true)
        assertEquals(listOf("gnome", "plasma", "xfce", "sway"), missing(sys, listOf(Session("phosh", ""), Session("plasma-mobile", ""))).map { it.id })
        assertEquals(listOf("phosh", "gnome", "plasma-mobile", "xfce", "sway"), missing(sys, listOf(Session("plasmawayland", ""))).map { it.id })
    }

    @Test fun memory() {
        assertEquals(6000, Engine.androidMemory(0, 16000))
        assertEquals(2560, Engine.androidMemory(0, 5000))
        assertEquals(8192, Engine.androidMemory(8, 16000))
        assertEquals(2560, Engine.androidMemory(2, 16000))
    }

    @Test fun microgsNewestFile() {
        val x = JSONObject("""{"packages":{"a.b":[
            {"versionCode":3,"apkName":"a.b-3.apk","hash":"AB","hashType":"sha256","nativecode":["x86"]},
            {"versionCode":1,"apkName":"a.b-1.apk","hash":"01","hashType":"sha256"},
            {"versionCode":2,"apkName":"a.b-2.apk","hash":"CD","hashType":"sha256","nativecode":["x86","arm64-v8a"]},
            {"versionCode":4,"apkName":"../evil.apk","hash":"EF","hashType":"sha256"}]}}""")
        assertEquals("a.b-2.apk" to "cd", AndroidLink.newestOf(x, "a.b"))
        assertNull(AndroidLink.newestOf(x, "c.d"))
        System.getenv("MICROG_INDEX")?.let { f ->
            val real = JSONObject(java.io.File(f).readText())
            assertEquals("com.google.android.gms-252432038.apk", AndroidLink.newestOf(real, "com.google.android.gms")!!.first)
            assertEquals("com.android.vending-85222538.apk", AndroidLink.newestOf(real, "com.android.vending")!!.first)
            assertEquals("com.google.android.gsf-8.apk", AndroidLink.newestOf(real, "com.google.android.gsf")!!.first)
        }
    }

    /** The build tools unpack what ends in .gz and rename it: the app would not find it. */
    @Test fun assetsKeepTheirNames() {
        val main = java.io.File("src/main")
        java.io.File(main, "assets").walk().filter { it.isFile }.forEach { assertFalse(it.name, it.name.endsWith(".gz")) }
        java.io.File(main, "java").walk().filter { it.extension == "kt" }.forEach { f ->
            Regex("""asset(?:s\.open)?\("([^"$]+)"\)""").findAll(f.readText()).forEach { assertTrue(it.value, java.io.File(main, "assets/${it.groupValues[1]}").exists()) }
        }
    }

    /** All of an installation but the download, with the layout that comes with the image and the app's own file. */
    @Test fun installsWhatIsThere() {
        val c = object : android.content.ContextWrapper(org.robolectric.RuntimeEnvironment.getApplication()) {
            override fun getAssets() = throw AssertionError()
        }
        val image = AndroidImage(c) { java.io.File("src/main/assets/$it").inputStream() }
        java.io.File(image.dir, "guest").mkdirs()
        java.io.File(image.dir, "guest/system.img").writeText("x")
        java.io.File(image.dir, "guest/partition-layout.json").writeText("""{"data_disk":{"layout_version":1,"alignment_bytes":1048576,"partition_entry_count":128,"disk_guid":"6917c8fc-d2af-5438-8fec-68f845a8d595","trailing_free_bytes":1048576,"capacity_gib":{"minimum":4,"default":8,"maximum":128},"partitions":[{"name":"misc","start_bytes":1048576,"size_bytes":1048576,"type_guid":"0fc63daf-8483-4772-8e79-3d69d8477de4","unique_guid":"0c75e9c7-83e5-5561-b210-8392111fdb97"},{"name":"metadata","start_bytes":2097152,"size_bytes":16777216,"type_guid":"0fc63daf-8483-4772-8e79-3d69d8477de4","unique_guid":"936c6b70-34c2-5de7-94cf-ea7180856311"},{"name":"userdata","start_bytes":67108864,"size_bytes":null,"type_guid":"0fc63daf-8483-4772-8e79-3d69d8477de4","unique_guid":"523abb36-1f98-5d08-92d0-31c3c8a47304"}]}}""")
        java.io.File(image.dir, ".complete").createNewFile()
        val f = File.createTempFile("data", ".img")
        try {
            val said = ArrayList<String>()
            image.install(f, 32, false) { _, t -> said += t }
            assertEquals(listOf("Making its disk"), said)
            assertEquals(32L shl 30, f.length())
            assertEquals(67108864L, AndroidImage.partition(f, "userdata"))
            java.io.RandomAccessFile(f, "r").use { it.seek(2097152 + 1024 + 56); assertEquals(0x53, it.read()); assertEquals(0xEF, it.read()) } // ext4
        } finally { f.delete(); image.delete() }
    }

    @Test fun framesPerSecond() {
        assertEquals(165, atMost(165, 0))
        assertEquals(60, atMost(60, 0)) // a tablet's own
        assertEquals(60, atMost(60, 120))
        assertEquals(90, atMost(165, 90))
        assertEquals(165, atMost(240, 0))
        assertEquals(listOf(0, 30, 45, 60, 75, 90, 120, 144, 165), frameRates(165))
        assertEquals(listOf(0, 30, 45, 60), frameRates(60))
        val moto = listOf(60f, 90f, 120f, 165f)
        assertEquals(165f, screenRate(moto, 0))
        assertEquals(60f, screenRate(moto, 60))
        assertEquals(90f, screenRate(moto, 45))
        assertEquals(165f, screenRate(moto, 144))
        assertEquals(59.94f, screenRate(listOf(59.94f), 60))
        assertEquals(0f, screenRate(emptyList(), 0))
        // A screen with a 165 Hz mode that Android keeps at 120
        assertEquals(165, allowed(165, 0))
        assertEquals(120, allowed(165, 120))
        assertEquals(60, allowed(60, 120)) // another screen
        assertEquals(120, paced(165, 120, 160))
        assertEquals(165, paced(165, 60, 2)) // nothing moves, so it rests
        assertEquals(165, paced(165, 24, 100)) // no screen shows a desktop that slowly for long
        assertEquals(165, paced(120, 165, 0))
        assertEquals(120, paced(120, 120, 119))
    }
}
