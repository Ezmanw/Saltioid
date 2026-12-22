package dev.saltioid

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** The shared storage of an Android guest, over adb, while it runs. */
object AndroidFiles {
    private const val TOP = "/sdcard"
    private const val SEEKABLE = 256L shl 20

    /** "~/a" is "/sdcard/a". Nothing outside it is anybody's business. */
    fun real(path: String): String {
        val p = if (path == FilesProvider.HOME) TOP else TOP + "/" + path.removePrefix(FilesProvider.HOME + "/")
        if (!path.startsWith(FilesProvider.HOME) || "/../" in "$p/" || p.any { it == '\n' || it == '\u0000' }) throw FileNotFoundException(path)
        return p
    }

    private fun shell(id: String, command: String): String {
        if ((Engine.state.value as? State.Ready)?.id != id) throw IOException("Start Android first")
        return Adb.shell(command)
    }

    /** "directory|4096|1700000000|./name", as stat says it. */
    fun entry(line: String): GuestFile? {
        val f = line.split('|', limit = 4)
        if (f.size != 4) return null
        val folder = f[0] == "directory"
        return GuestFile(f[3].substringAfterLast('/'), folder, if (folder) 0 else f[1].toLongOrNull() ?: 0, (f[2].toLongOrNull() ?: 0) * 1000, true)
    }

    fun stat(id: String, path: String): GuestFile? = entry(shell(id, "stat -L -c '%F|%s|%Y|%n' ${Adb.quote(real(path))}"))

    fun list(id: String, path: String): List<GuestFile> =
        shell(id, "cd ${Adb.quote(real(path))} && find . -mindepth 1 -maxdepth 1 -exec stat -L -c '%F|%s|%Y|%n' {} +").lines().mapNotNull(::entry)

    fun change(id: String, what: String, vararg paths: String) {
        val q = paths.map { Adb.quote(real(it)) }
        val new = q.last()
        val r = shell(id, when (what) {
            "MKDIR" -> "[ -e $new ] && echo there || mkdir $new && echo done"
            "CREATE" -> "[ -e $new ] && echo there || touch $new && echo done"
            "RENAME" -> "[ -e $new ] && echo there || mv ${q[0]} $new && echo done"
            "DELETE" -> "rm -rf $new && echo done"
            else -> error(what)
        })
        if (r.startsWith("there")) throw ErrnoException(what, OsConstants.EEXIST)
        if (!r.endsWith("done")) throw IOException(r)
    }

    private fun InputStream.into(o: OutputStream, stop: CancellationSignal?) {
        val b = ByteArray(1 shl 16)
        while (true) {
            val n = read(b)
            if (n < 0) return
            stop?.throwIfCanceled()
            o.write(b, 0, n)
        }
    }

    fun open(c: Context, id: String, path: String, mode: String, stop: CancellationSignal?, changed: () -> Unit): ParcelFileDescriptor {
        val p = real(path)
        if ('w' in mode) {
            if ('r' in mode) throw FileNotFoundException("Files in Android are opened for reading or for writing")
            val (from, to) = ParcelFileDescriptor.createReliablePipe()
            thread(name = "android-save") {
                runCatching { save(c, from, p, 'a' in mode) }.onFailure { Engine.log("android: $p was not saved: $it") }
                changed()
            }
            return to
        }
        val size = stat(id, path)?.takeIf { !it.folder }?.size ?: throw FileNotFoundException(path)
        if (size > SEEKABLE) {
            val (from, to) = ParcelFileDescriptor.createReliablePipe()
            thread(name = "android-read") {
                runCatching { Adb.get().exec("cat ${Adb.quote(p)}").use { s -> ParcelFileDescriptor.AutoCloseOutputStream(to).use { s.`in`.into(it, stop) } } }
                    .onFailure { runCatching { to.closeWithError("$it") } }
            }
            return from
        }
        // Viewers jump around in a file: they get a copy that is gone once they close it
        val f = File.createTempFile("android", null, c.cacheDir)
        try {
            Adb.get().exec("cat ${Adb.quote(p)}").use { s -> f.outputStream().use { s.`in`.into(it, stop) } }
            if (f.length() != size) throw FileNotFoundException("Only a part of the file came")
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally { f.delete() }
    }

    /** There is no end of input here, so the guest hears the size first. */
    private fun save(c: Context, from: ParcelFileDescriptor, p: String, more: Boolean) {
        val f = File.createTempFile("android", null, c.cacheDir)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(from).use { i ->
                f.outputStream().use { i.into(it, null) }
                from.checkError()
            }
            Adb.get().exec("head -c ${f.length()} ${if (more) ">>" else ">"} ${Adb.quote(p)} && echo done").use { s ->
                f.inputStream().use { i ->
                    val b = ByteArray(1 shl 16)
                    while (true) i.read(b).let { if (it < 0) return@use else s.write(b, it) }
                }
                if (!s.`in`.readBytes().decodeToString().startsWith("done")) throw IOException("Android could not write it")
            }
        } finally { f.delete() }
    }
}
