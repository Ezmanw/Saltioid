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

data class Distro(val id: String, val name: String, val about: String, val desktops: List<String>? = null) {
    val choices get() = DESKTOPS.filter { desktops == null || it.id in desktops }
}

/** The packages behind each are in guest/install.sh; test/packages.sh checks them. */
val DISTROS = listOf(
    Distro("debian", "Debian 13", "Steady, runs everything"),
    Distro("holo", "Arch Linux (Holo Core)", "Valve's ARM64 port of Arch, an early preview", listOf("plasma", "terminal")),
    Distro("archarm", "Arch Linux ARM", "The community's port, with every desktop"),
    Distro("fedora", "Fedora 44", "New and polished"),
    Distro("ubuntu", "Ubuntu 26.04", "Familiar"),
    Distro("kali", "Kali", "Security tools"),
)

fun distroName(id: String) = DISTROS.find { it.id == id }?.name ?: id

data class LinuxSystem(
    val id: String,
    val name: String,
    val distro: String,
    val desktop: String,
    val user: String,
    val ready: Boolean,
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
                    j.getString("user"), j.getBoolean("ready"),
                )
            }.getOrNull()
        }
    }

    private fun save(s: LinuxSystem) {
        val d = dir(s.id).apply { mkdirs() }
        val j = JSONObject().put("name", s.name).put("distro", s.distro).put("desktop", s.desktop)
            .put("user", s.user).put("ready", s.ready)
        File(d, "system.json").writeText(j.toString())
        reload()
    }

    /** The disk only takes the room that is used. */
    fun create(distro: Distro, desktop: Desktop, user: String, gb: Int): LinuxSystem {
        val s = LinuxSystem(UUID.randomUUID().toString().take(8), freeName(distro.name), distro.id, desktop.id, user, false)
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

    fun markReady(id: String) = list.value.find { it.id == id }?.let { save(it.copy(ready = true)) }

    fun delete(id: String) {
        dir(id).deleteRecursively()
        reload()
    }

    /** What an install that was cut short leaves behind. */
    fun dropUnfinished() = list.value.filter { !it.ready }.forEach { delete(it.id) }
}
