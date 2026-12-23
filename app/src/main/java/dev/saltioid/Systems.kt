package dev.saltioid

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

data class Desktop(val id: String, val name: String, val about: String)

val DESKTOPS = listOf(
    Desktop("phosh", "Phosh", "GNOME for phones"),
    Desktop("gnome", "GNOME", "Clean, works well with touch"),
    Desktop("plasma", "KDE Plasma", "A classic desktop, best on a monitor"),
    Desktop("plasma-mobile", "Plasma Mobile", "KDE for phones"),
    Desktop("xfce", "Xfce", "Light and traditional"),
    Desktop("sway", "Sway", "Tiling, for keyboards"),
    Desktop("terminal", "Custom", "Just a terminal: install your own"),
)

/** [fresh]: its packages are checked, but few people have tried it here. */
data class Distro(val id: String, val name: String, val about: String, val desktops: List<String>? = null, val group: String = POPULAR, val hue: Float = 265f, val fresh: Boolean = true) {
    val choices get() = DESKTOPS.filter { desktops == null || it.id in desktops }
}

const val POPULAR = "Popular"
private const val DEBIANS = "Debian, Ubuntu and relatives"
private const val ROLLING = "Independent"
private const val SERVERS = "Long support, made for work"
private val NO_PHOSH = DESKTOPS.map { it.id } - "phosh"
private val EL = listOf("gnome", "plasma", "plasma-mobile", "terminal")

/** The packages behind each are in guest/packages.sh; test/packages.sh checks them. */
val DISTROS = listOf(
    Distro("debian", "Debian 13", "Steady, runs everything", hue = 340f, fresh = false),
    Distro("holo", "Arch Linux (Holo Core)", "Valve's ARM64 port of Arch, an early preview", listOf("plasma", "terminal"), hue = 225f, fresh = false),
    Distro("archarm", "Arch Linux ARM", "The community's port, with every desktop", hue = 200f, fresh = false),
    Distro("fedora", "Fedora 44", "New and polished", hue = 218f, fresh = false),
    Distro("ubuntu", "Ubuntu 26.04", "Familiar", hue = 18f, fresh = false),
    Distro(ANDROID, "Android 17", "A second, separate phone in this one. Experimental", emptyList(), hue = 135f),
    Distro("tumbleweed", "openSUSE Tumbleweed", "Always the newest, well tested", NO_PHOSH, hue = 95f),
    Distro("alpine", "Alpine 3.25", "Tiny and quick to start", hue = 205f),
    Distro("kali", "Kali", "Security tools", group = DEBIANS, hue = 212f, fresh = false),
    Distro("debian-testing", "Debian 14 (testing)", "The next Debian, still changing", group = DEBIANS, hue = 330f),
    Distro("debian-12", "Debian 12", "The one before, steady as a rock", DESKTOPS.map { it.id } - "xfce" - "sway", DEBIANS, 350f),
    Distro("ubuntu-new", "Ubuntu 26.10", "The newest Ubuntu", group = DEBIANS, hue = 28f),
    Distro("ubuntu-24", "Ubuntu 24.04", "Long support", NO_PHOSH, DEBIANS, 12f),
    Distro("devuan", "Devuan 6", "Debian without systemd", group = DEBIANS, hue = 275f),
    Distro("fedora-45", "Fedora 45", "The newest Fedora", group = ROLLING, hue = 228f),
    Distro("void", "Void", "Independent, quick, without systemd", listOf("gnome", "plasma", "xfce", "sway", "terminal"), ROLLING, 145f),
    Distro("alpine-edge", "Alpine Edge", "Alpine's newest packages", group = ROLLING, hue = 190f),
    Distro("gentoo", "Gentoo", "Built from source, by you", listOf("terminal"), ROLLING, 255f),
    Distro("leap", "openSUSE Leap 16.1", "Steady openSUSE", NO_PHOSH, SERVERS, 120f),
    Distro("alma", "AlmaLinux 10", "Works like Red Hat's", EL, SERVERS, 215f),
    Distro("rocky", "Rocky Linux 10", "Works like Red Hat's", EL, SERVERS, 160f),
    Distro("centos", "CentOS Stream 10", "What the next Red Hat will be", EL, SERVERS, 300f),
    Distro("oracle", "Oracle Linux 10", "Works like Red Hat's", EL, SERVERS, 5f),
    Distro("openeuler", "openEuler 24.03", "From China, for servers", listOf("terminal"), SERVERS, 235f),
)

fun distroName(id: String) = DISTROS.find { it.id == id }?.name ?: id

data class LinuxSystem(
    val id: String,
    val name: String,
    val distro: String,
    val desktop: String,
    val user: String,
    val ready: Boolean,
    val root: Boolean = false, // Android with Magisk
)

class Systems(private val context: Context) {
    val list = MutableStateFlow<List<LinuxSystem>>(emptyList())
    private val root = File(context.filesDir, "systems")

    init { reload() }

    fun dir(id: String) = File(root, id)
    fun disk(id: String) = File(dir(id), "disk.img")

    private fun reload() {
        FilesProvider.changed(context)
        list.value = root.listFiles().orEmpty().sortedBy { it.lastModified() }.mapNotNull { d ->
            runCatching {
                val j = JSONObject(File(d, "system.json").readText())
                LinuxSystem(
                    // Up to 0.3 the name ended in the first desktop; a system can have several
                    d.name, j.getString("name").let { n -> if (DESKTOPS.any { n == "${distroName(j.getString("distro"))} · ${it.name}" }) n.substringBeforeLast(" · ") else n }, j.getString("distro"), j.getString("desktop"),
                    j.getString("user"), j.getBoolean("ready"), j.optBoolean("root"),
                )
            }.getOrNull()
        }
    }

    private fun save(s: LinuxSystem) {
        val d = dir(s.id).apply { mkdirs() }
        val j = JSONObject().put("name", s.name).put("distro", s.distro).put("desktop", s.desktop)
            .put("user", s.user).put("ready", s.ready).put("root", s.root)
        File(d, "system.json").writeText(j.toString())
        reload()
    }

    /** The disk only takes the room that is used. */
    fun create(distro: Distro, desktop: String, user: String, gb: Int, root: Boolean = false): LinuxSystem {
        val s = LinuxSystem(UUID.randomUUID().toString().take(8), freeName(distro.name), distro.id, desktop, user, false, root)
        save(s)
        RandomAccessFile(disk(s.id), "rw").use { it.setLength(gb.toLong() shl 30) }
        return s
    }

    private fun freeName(base: String): String {
        val taken = list.value.map { it.name }
        return if (base !in taken) base else generateSequence(2) { it + 1 }.map { "$base ($it)" }.first { it !in taken }
    }

    fun rename(id: String, name: String) {
        val n = name.trim().ifEmpty { return }
        list.value.find { it.id == id }?.let { save(it.copy(name = n)) }
    }

    /** Which ramdisk an Android starts from, so it counts from the next start on. */
    fun setRoot(id: String, on: Boolean) = list.value.find { it.id == id }?.let { save(it.copy(root = on)) }

    fun markReady(id: String) = list.value.find { it.id == id }?.let { save(it.copy(ready = true)) }

    fun delete(id: String) {
        dir(id).deleteRecursively()
        reload()
    }

    /** All Androids share what they start from: with the last one it goes. */
    fun tidyAndroid(alsoDownload: Boolean = true) {
        val image = AndroidImage(context)
        val old = System.currentTimeMillis() - image.dir.lastModified() > 3 * 86_400_000L
        if (list.value.none { it.distro == ANDROID } && (alsoDownload || old)) image.delete()
    }

    /** What an install that was cut short leaves behind; a download can go on for some days. */
    fun dropUnfinished() {
        list.value.filter { !it.ready }.forEach { delete(it.id) }
        tidyAndroid(alsoDownload = false)
    }
}
