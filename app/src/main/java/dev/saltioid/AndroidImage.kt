package dev.saltioid

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

const val ANDROID = "android"

/**
 * LineageOS 24 (Android 17). Kernarium's Andarium release, an archive for iOS,
 * carries the image: a read-only system disk, which all Androids here share, and
 * what a boot needs. Each Android has a data disk of its own.
 */
class AndroidImage(private val c: Context, private val asset: (String) -> InputStream = { c.assets.open(it) }) {
    val dir = File(c.filesDir, "android")
    private val system get() = File(dir, "guest/system.img")
    private val bootLine get() = File(dir, "boot/kernel-command-line.txt")
    private val archive get() = File(dir, "download.zip")
    private val complete get() = File(dir, ".complete")

    val installed get() = complete.exists() && system.length() > 0

    /** Magisk's app, which manages root. */
    val rootApp get() = File(dir, "root").listFiles()?.firstOrNull { it.name.endsWith(".apk", true) }
    val hasRoot get() = File(dir, "root/init_boot-magisk.img").exists()

    /** Blocks. [step] gets a percentage and what is going on. */
    fun install(data: File, gb: Int, mobileData: Boolean, step: (Int, String) -> Unit) {
        dir.mkdirs()
        if (!installed) {
            download(mobileData, step)
            unpack(step)
            archive.delete()
            step(92, "Preparing the start of Android")
            ramdisk(system, partition(system, "init_boot"), File(dir, "ramdisk.img"))
            File(dir, "root/init_boot-magisk.img").takeIf { it.exists() }?.let { ramdisk(it, 0, File(dir, "ramdisk-root.img")) }
            complete.createNewFile()
        }
        step(96, "Making its disk")
        val layout = runCatching { find(JSONObject(File(dir, "guest/partition-layout.json").readText()), "data_disk") }.getOrNull() ?: JSONObject(DATA_DISK)
        // Not .gz: the build tools unpack such a file and take the ending off
        dataDisk(data, gb.toLong() shl 30, layout, asset("metadata.ext4.gzip"))
    }

    fun delete() { dir.deleteRecursively() }

    // ---- download ----

    private fun metered(): Boolean {
        val m = c.getSystemService(ConnectivityManager::class.java)
        return m.getNetworkCapabilities(m.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
    }

    private fun open(url: String, from: Long = 0) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 20_000
        readTimeout = 60_000
        if (from > 0) setRequestProperty("Range", "bytes=$from-")
    }

    private fun download(mobileData: Boolean, step: (Int, String) -> Unit) {
        step(1, "Looking for the newest LineageOS 24")
        val list = open(RELEASES).run {
            if (responseCode != 200) throw IOException("The download list answers $responseCode")
            inputStream.use { it.readBytes().decodeToString() }
        }
        val a = newest(JSONArray(list)) ?: throw IOException("The download is not where it used to be")
        Engine.log("android: ${a.name}, ${a.size shr 20} MB")
        val need = a.size * 5 - archive.length()
        if (dir.usableSpace < need) throw IOException("No space: Android needs about ${(need shr 30) + 1} GB, ${dir.usableSpace shr 30} GB are free")
        // A new release has come since half of the old one: that half is no use
        val which = File(dir, "download.name")
        if (which.takeIf { it.exists() }?.readText() != a.url) archive.delete()
        which.writeText(a.url)
        var tries = 0
        while (archive.length() < a.size) {
            if (metered() && !mobileData) throw IOException("Not on Wi-Fi: the download goes on from here when you try again")
            val before = archive.length()
            val r = runCatching { more(a, mobileData, step) }
            if (archive.length() > before) tries = 0
            r.onFailure { if (++tries > 4) throw it else Thread.sleep(2000L * tries) }
        }
        if (archive.length() != a.size) {
            archive.delete()
            throw IOException("The download has the wrong size")
        }
        step(70, "Checking the download")
        if (a.sha256 != null && sha256(archive) != a.sha256) {
            archive.delete()
            throw IOException("The download's checksum is wrong")
        }
    }

    private fun more(a: Asset, mobileData: Boolean, step: (Int, String) -> Unit) {
        val h = open(a.url, archive.length())
        val fresh = when (h.responseCode) {
            206 -> false
            200 -> true // it starts from the beginning whatever it was asked
            else -> throw IOException("The download answers ${h.responseCode}")
        }
        h.inputStream.use { i ->
            FileOutputStream(archive, !fresh).use { o ->
                val b = ByteArray(1 shl 17)
                var done = if (fresh) 0 else archive.length()
                var said = 0L
                while (true) {
                    val n = i.read(b)
                    if (n < 0) break
                    o.write(b, 0, n)
                    done += n
                    if (done - said > 4 shl 20) {
                        said = done
                        step(2 + (done * 67 / a.size).toInt(), "Downloading Android, ${done shr 20} of ${a.size shr 20} MB")
                        if (metered() && !mobileData) throw IOException("Not on Wi-Fi")
                    }
                }
            }
        }
    }

    private fun sha256(f: File): String {
        val m = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val b = ByteArray(1 shl 17)
            while (true) i.read(b).let { if (it < 0) return m.digest().joinToString("") { x -> "%02x".format(x) } else m.update(b, 0, it) }
        }
    }

    // ---- unpack ----

    private fun unpack(step: (Int, String) -> Unit) = ZipFile(archive).use { z ->
        val all = z.entries().toList().filter { !it.isDirectory }
        val base = all.find { it.name.endsWith("guest/system.img") }?.name?.removeSuffix("guest/system.img")
            ?: throw IOException("The download has no Android in it: its layout has changed")
        val some = all.mapNotNull { e -> wanted(e.name, base)?.let { e to it } }
        val total = some.sumOf { it.first.size }.coerceAtLeast(1)
        var done = 0L
        for ((e, name) in some) {
            val to = File(dir, name).apply { parentFile!!.mkdirs() }
            val part = File(dir, "$name.part")
            z.getInputStream(e).use { i ->
                part.outputStream().use { o ->
                    val b = ByteArray(1 shl 17)
                    var said = done
                    while (true) {
                        val n = i.read(b)
                        if (n < 0) break
                        o.write(b, 0, n)
                        done += n
                        if (done - said > 32 shl 20) {
                            said = done
                            step(72 + (done * 20 / total).toInt(), "Unpacking Android, ${done shr 20} of ${total shr 20} MB")
                        }
                    }
                }
            }
            if (!part.renameTo(to)) throw IOException("The disk refuses ${to.name}")
        }
    }

    /** What the kernel is told: the image's own words, and where its disks are. */
    fun args(data: File, root: Boolean): List<String> {
        val ramdisk = File(dir, "ramdisk-root.img").takeIf { root && it.exists() } ?: File(dir, "ramdisk.img")
        return bootArgs(bootLine.readText()) + listOf("ubd0r=$system", "ubd1=$data", "initrd=$ramdisk")
    }

    data class Asset(val name: String, val url: String, val size: Long, val sha256: String?)

    companion object {
        private const val RELEASES = "https://api.github.com/repos/imxieyi/Kernarium/releases?per_page=10"

        fun newest(releases: JSONArray): Asset? {
            for (i in 0 until releases.length()) {
                val r = releases.getJSONObject(i)
                if (r.optBoolean("draft")) continue
                val assets = r.getJSONArray("assets")
                val apps = (0 until assets.length()).map(assets::getJSONObject).filter { it.getString("name").endsWith(".ipa", true) }
                val a = apps.firstOrNull { it.getString("name").contains("andarium", true) } ?: apps.firstOrNull() ?: continue
                return Asset(
                    "${r.getString("tag_name")}/${a.getString("name")}", a.getString("browser_download_url"), a.getLong("size"),
                    a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
                )
            }
            return null
        }

        /** The name under which a file of the archive is kept, or null. */
        fun wanted(name: String, base: String): String? {
            val n = name.removePrefix(base).takeIf { name.startsWith(base) } ?: return null
            if (n.split('/').any { it == ".." || it.isEmpty() }) return null
            return n.takeIf { it.startsWith("guest/") || it.startsWith("boot/") || it.startsWith("root/") }
        }

        /**
         * What Kernarium's own launcher adds for each: a serial number of its own, and more
         * patience. Without that Android takes a slow first start for one that hangs, and starts over.
         */
        fun ownArgs(id: String, cpus: Int) = listOf(
            "androidboot.serialno=SALT" + id.filter(Char::isLetterOrDigit).uppercase().padEnd(8, '0').take(12),
            "androidboot.hw_timeout_multiplier=${if (cpus >= 6) 3 else 5}",
        )

        /** Without what is only right for the machine it was made for, and what is said here: Android takes the first. */
        fun bootArgs(line: String) = line.trim().split(Regex("\\s+")).filterNot { a ->
            a.isEmpty() || listOf("console=", "androidboot.console=", "panic=", "8250.", "androidboot.serialno=", "androidboot.hw_timeout_multiplier=", "androidboot.lcd_density=").any(a::startsWith)
        }

        private fun find(o: JSONObject, key: String): JSONObject? =
            o.optJSONObject(key) ?: o.keys().asSequence().firstNotNullOfOrNull { k -> o.optJSONObject(k)?.let { find(it, key) } }

        // ---- disks ----

        private const val SECTOR = 512

        /** Where a partition begins, in bytes. */
        fun partition(disk: File, name: String): Long = RandomAccessFile(disk, "r").use { r ->
            val h = ByteArray(92)
            r.seek(SECTOR.toLong())
            r.readFully(h)
            if (String(h, 0, 8, Charsets.US_ASCII) != "EFI PART") throw IOException("Android's disk has no partitions")
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            val e = ByteArray(b.getInt(84))
            for (i in 0 until b.getInt(80)) {
                r.seek(b.getLong(72) * SECTOR + i.toLong() * e.size)
                r.readFully(e)
                if (String(e, 56, 72, Charsets.UTF_16LE).trimEnd('\u0000') == name) return ByteBuffer.wrap(e).order(ByteOrder.LITTLE_ENDIAN).getLong(32) * SECTOR
            }
            throw IOException("Android's disk has no $name")
        }

        /** Out of an Android boot image, version 3 or 4: pages of 4 KiB, the ramdisk after the kernel. */
        fun ramdisk(from: File, at: Long, to: File) = RandomAccessFile(from, "r").use { r ->
            val h = ByteArray(64)
            r.seek(at)
            r.readFully(h)
            if (String(h, 0, 8, Charsets.US_ASCII) != "ANDROID!") throw IOException("${from.name} is not a boot image")
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            if (b.getInt(40) < 3) throw IOException("A boot image of version ${b.getInt(40)}")
            val d = ByteArray(b.getInt(12))
            r.seek(at + 4096 + ((b.getInt(8) + 4095L) and 4095L.inv()))
            r.readFully(d)
            to.writeBytes(d)
        }

        /** GPT keeps the first three fields the other way round. */
        fun guid(s: String): ByteArray {
            val u = UUID.fromString(s)
            val hi = u.mostSignificantBits
            return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt((hi ushr 32).toInt()).putShort((hi ushr 16).toShort()).putShort(hi.toShort())
                .order(ByteOrder.BIG_ENDIAN).putLong(u.leastSignificantBits).array()
        }

        /** Empty but for its partitions, and a file system where Android expects one before it can make any. */
        fun dataDisk(f: File, size: Long, layout: JSONObject, metadata: InputStream) {
            val align = layout.optLong("alignment_bytes", 1 shl 20)
            val end = size - layout.optLong("trailing_free_bytes", 1 shl 20)
            val parts = layout.getJSONArray("partitions").let { a -> (0 until a.length()).map(a::getJSONObject) }
            val entries = ByteBuffer.allocate(128 * 128).order(ByteOrder.LITTLE_ENDIAN)
            var meta = -1L
            parts.forEachIndexed { i, p ->
                val start = p.getLong("start_bytes")
                val len = if (p.isNull("size_bytes")) (end - start) / align * align else p.getLong("size_bytes")
                if (p.getString("name") == "metadata") meta = start
                entries.position(i * 128)
                entries.put(guid(p.getString("type_guid"))).put(guid(p.getString("unique_guid")))
                    .putLong(start / SECTOR).putLong((start + len) / SECTOR - 1).putLong(0)
                entries.put(p.getString("name").toByteArray(Charsets.UTF_16LE).take(72).toByteArray())
            }
            val crc = CRC32().apply { update(entries.array()) }.value.toInt()
            val last = size / SECTOR - 1
            val disk = guid(layout.optString("disk_guid").ifEmpty { UUID.randomUUID().toString() })
            RandomAccessFile(f, "rw").use { r ->
                r.setLength(size)
                val mbr = ByteBuffer.allocate(SECTOR).order(ByteOrder.LITTLE_ENDIAN)
                mbr.position(446)
                mbr.put(byteArrayOf(0, 0, 2, 0, 0xEE.toByte(), -1, -1, -1)).putInt(1).putInt(minOf(last, 0xffffffffL).toInt())
                mbr.position(510)
                mbr.put(0x55).put(0xAA.toByte())
                r.seek(0)
                r.write(mbr.array())
                for ((here, other, table) in listOf(Triple(1L, last, 2L), Triple(last, 1L, last - 32))) {
                    val h = ByteBuffer.allocate(SECTOR).order(ByteOrder.LITTLE_ENDIAN)
                    h.put("EFI PART".toByteArray()).putInt(0x00010000).putInt(92).putInt(0).putInt(0)
                        .putLong(here).putLong(other).putLong(34).putLong(last - 33).put(disk).putLong(table).putInt(128).putInt(128).putInt(crc)
                    h.putInt(16, CRC32().apply { update(h.array(), 0, 92) }.value.toInt())
                    r.seek(table * SECTOR)
                    r.write(entries.array())
                    r.seek(here * SECTOR)
                    r.write(h.array())
                }
                if (meta >= 0) GZIPInputStream(metadata).use { i ->
                    val b = ByteArray(1 shl 16)
                    r.seek(meta)
                    while (true) i.read(b).let { if (it < 0) return@use else r.write(b, 0, it) }
                }
            }
        }

        const val DATA_DISK = """{"alignment_bytes":1048576,"trailing_free_bytes":1048576,"disk_guid":"6917c8fc-d2af-5438-8fec-68f845a8d595","partitions":[
{"name":"misc","start_bytes":1048576,"size_bytes":1048576,"type_guid":"0fc63daf-8483-4772-8e79-3d69d8477de4","unique_guid":"0c75e9c7-83e5-5561-b210-8392111fdb97"},
{"name":"metadata","start_bytes":2097152,"size_bytes":16777216,"type_guid":"0fc63daf-8483-4772-8e79-3d69d8477de4","unique_guid":"936c6b70-34c2-5de7-94cf-ea7180856311"},
{"name":"userdata","start_bytes":67108864,"size_bytes":null,"type_guid":"0fc63daf-8483-4772-8e79-3d69d8477de4","unique_guid":"523abb36-1f98-5d08-92d0-31c3c8a47304"}]}"""
    }
}
