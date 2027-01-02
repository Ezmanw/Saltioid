package dev.saltioid

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import android.widget.Toast
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private val AUTHORITY get() = "${App.app.packageName}.files"

data class GuestFile(val name: String, val folder: Boolean, val size: Long, val modified: Long, val writable: Boolean)

/** The app's side of guest/files.h, on one connection. */
class GuestFiles(input: InputStream, output: OutputStream) {
    private val rx = DataInputStream(input.buffered(1 shl 17))
    private val tx = DataOutputStream(output.buffered(1 shl 17))

    private fun text(): String? {
        val b = java.io.ByteArrayOutputStream()
        while (true) {
            val c = rx.read()
            if (c < 0) return null
            if (c == 0) return b.toString("UTF-8")
            b.write(c)
        }
    }

    fun ask(vararg fields: String) {
        for (f in fields) {
            require('\u0000' !in f)
            tx.write(f.toByteArray())
            tx.write(0)
        }
        tx.flush()
        val a = text() ?: throw IOException("Linux does not answer")
        if (a != "OK") throw ErrnoException(fields[1], a.toIntOrNull() ?: OsConstants.EIO)
    }

    fun entries(): List<GuestFile> = generateSequence { text() }.map { e ->
        val (kind, size, time, w) = e.substringBefore('\t').split(' ')
        GuestFile(e.substringAfter('\t'), kind == "d", size.toLong(), time.toLong() * 1000, w == "w")
    }.toList()

    /** After OPEN: 0 read, 1 write, 2 size, 3 truncate, 4 sync. */
    @Synchronized
    fun file(op: Int, offset: Long, size: Int, data: ByteArray?): Long {
        tx.writeByte(op)
        tx.writeLong(offset)
        tx.writeInt(size)
        if (op == 1) tx.write(data!!, 0, size)
        tx.flush()
        val r = rx.readLong()
        if (r < 0) throw ErrnoException("file", (-r).toInt())
        if (op == 0) rx.readFully(data!!, 0, r.toInt())
        return r
    }
}

/**
 * Linux' files in Android's Files app: a folder for each system, by its name.
 * Documents are "" (all systems), "<id>" (one), and "<id>:<path>".
 */
class FilesProvider : DocumentsProvider() {
    private lateinit var io: Handler

    override fun onCreate(): Boolean {
        io = Handler(HandlerThread("files").apply { start() }.looper)
        return true
    }

    private val docColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    private fun systems() = App.systems.list.value.filter { it.ready }

    private fun <T> talk(id: String, vararg fields: String, then: (GuestFiles) -> T): T {
        val s = systems().find { it.id == id } ?: throw FileNotFoundException(id)
        return runBlocking { Engine.filesOf(context!!, id) }.use {
            val g = GuestFiles(java.io.FileInputStream(it.fd.fileDescriptor), java.io.FileOutputStream(it.fd.fileDescriptor))
            g.ask(s.user, *fields)
            then(g)
        }
    }

    private fun isAndroid(id: String) = systems().find { it.id == id }?.distro == ANDROID

    private fun stat(id: String, path: String) =
        if (isAndroid(id)) AndroidFiles.stat(id, path) else talk(id, "STAT", path) { it.entries() }.firstOrNull()

    private fun list(id: String, path: String) = if (isAndroid(id)) AndroidFiles.list(id, path) else talk(id, "LIST", path) { it.entries() }

    /** MKDIR, CREATE, DELETE or RENAME */
    private fun change(id: String, what: String, vararg paths: String) =
        if (isAndroid(id)) AndroidFiles.change(id, what, *paths) else talk(id, what, *paths) { }

    /** Android expects this kind of exception; others would end the app. */
    private fun <T> orNotFound(what: () -> T): T = try {
        what()
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: ErrnoException) {
        throw FileNotFoundException(Os.strerror(e.errno))
    } catch (e: IOException) {
        throw FileNotFoundException(e.message)
    }

    override fun queryRoots(projection: Array<String>?) = MatrixCursor(projection ?: arrayOf(
        Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS)).apply {
        newRow().add(Root.COLUMN_ROOT_ID, "systems").add(Root.COLUMN_DOCUMENT_ID, ROOT).add(Root.COLUMN_TITLE, "Saltioid")
            .add(Root.COLUMN_SUMMARY, "Linux files").add(Root.COLUMN_ICON, R.mipmap.icon)
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
    }

    private fun MatrixCursor.folder(id: String, name: String, flags: Int = 0) {
        newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, name)
            .add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR).add(Document.COLUMN_FLAGS, flags)
    }

    private fun MatrixCursor.file(id: String, f: GuestFile, inWritable: Boolean) {
        var flags = 0
        if (f.writable) flags = flags or if (f.folder) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
        if (inWritable) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, f.name)
            .add(Document.COLUMN_MIME_TYPE, if (f.folder) Document.MIME_TYPE_DIR else mime(f.name)).add(Document.COLUMN_FLAGS, flags)
            .add(Document.COLUMN_SIZE, f.size).add(Document.COLUMN_LAST_MODIFIED, f.modified)
    }

    private fun mime(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor = orNotFound {
        val c = MatrixCursor(projection ?: docColumns)
        val (id, path) = split(documentId)
        when {
            documentId == ROOT -> c.folder(ROOT, "Saltioid")
            path == null -> c.folder(id, systems().find { it.id == id }?.name ?: throw FileNotFoundException(id))
            path == HOME -> c.folder(documentId, if (isAndroid(id)) "Storage" else "Home", Document.FLAG_DIR_SUPPORTS_CREATE)
            path == "/" -> c.folder(documentId, "All files")
            else -> c.file(documentId, stat(id, path) ?: throw FileNotFoundException(path), true)
        }
        c
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(projection ?: docColumns)
        val (id, path) = split(parentDocumentId)
        if (parentDocumentId == ROOT) {
            systems().forEach { c.folder(it.id, it.name) }
        } else if (path == null) {
            c.folder("$id:$HOME", if (isAndroid(id)) "Storage" else "Home", Document.FLAG_DIR_SUPPORTS_CREATE)
            if (!isAndroid(id)) c.folder("$id:/", "All files")
        } else {
            try {
                val w = path == HOME || (path != "/" && stat(id, path)?.writable == true)
                for (f in list(id, path)) c.file("$id:${path.trimEnd('/')}/${f.name}", f, w)
            } catch (e: Exception) { // said in the folder itself
                val why = if (e is ErrnoException) Os.strerror(e.errno) else e.message
                c.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, why) }
            }
        }
        c.setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId))
        return c
    }

    private fun changedIn(parent: String) =
        context!!.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTHORITY, parent), null)

    override fun isChildDocument(parentDocumentId: String, documentId: String) = inside(parentDocumentId, documentId)

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String = orNotFound {
        val (id, path) = split(parentDocumentId)
        if (path == null) throw FileNotFoundException("Open one of the folders first")
        val folder = mimeType == Document.MIME_TYPE_DIR
        val made = names(displayName.replace('/', '_'), folder).first { n ->
            try {
                change(id, if (folder) "MKDIR" else "CREATE", "${path.trimEnd('/')}/$n")
                true
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EEXIST) throw e
                false
            }
        }
        changedIn(parentDocumentId)
        "$id:${path.trimEnd('/')}/$made"
    }

    override fun deleteDocument(documentId: String) = orNotFound {
        val (id, path) = split(documentId)
        if (path == null || path == HOME || path == "/") throw FileNotFoundException("This cannot be deleted")
        change(id, "DELETE", path)
        revokeDocumentPermission(documentId)
        changedIn(parentOf(documentId))
    }

    override fun renameDocument(documentId: String, displayName: String): String = orNotFound {
        val (id, path) = split(documentId)
        if (path == null || path == HOME || path == "/") throw FileNotFoundException("Rename systems in Saltioid")
        val to = path.substringBeforeLast('/') + "/" + displayName.replace('/', '_')
        change(id, "RENAME", path, to)
        changedIn(parentOf(documentId))
        "$id:$to"
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = orNotFound {
        val (id, path) = split(documentId)
        val s = systems().find { it.id == id } ?: throw FileNotFoundException(id)
        if (path == null) throw FileNotFoundException(documentId)
        if (s.distro == ANDROID) return@orNotFound AndroidFiles.open(context!!, id, path, mode, signal) { changedIn(parentOf(documentId)) }
        val lent = runBlocking { Engine.filesOf(context!!, id) }
        val fd = lent.fd
        var given = false
        try {
            val g = GuestFiles(java.io.FileInputStream(fd.fileDescriptor), java.io.FileOutputStream(fd.fileDescriptor))
            // "w" has emptied files in every Android before 10 and still does in most apps' minds
            g.ask(s.user, "OPEN", path, if ('t' in mode || mode == "w") "w" else if ('w' in mode) "rw" else "r")
            val writes = 'w' in mode
            context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                // It has been emptied above; only read and write may be asked for here
                ParcelFileDescriptor.parseMode(mode) and ParcelFileDescriptor.MODE_READ_WRITE, object : ProxyFileDescriptorCallback() {
                private fun ask(op: Int, offset: Long, size: Int, data: ByteArray?) = try {
                    g.file(op, offset, size, data)
                } catch (e: IOException) {
                    throw ErrnoException("file", OsConstants.EIO)
                }
                private fun parts(op: Int, offset: Long, size: Int, data: ByteArray): Int {
                    if (size <= PART) return ask(op, offset, size, data).toInt()
                    var n = 0
                    while (n < size) {
                        val part = ByteArray(minOf(PART, size - n)).also { if (op == 1) System.arraycopy(data, n, it, 0, it.size) }
                        val r = ask(op, offset + n, part.size, part).toInt()
                        if (op == 0) System.arraycopy(part, 0, data, n, r)
                        n += r
                        if (r < part.size) break
                    }
                    return n
                }
                override fun onGetSize() = ask(2, 0, 0, null)
                override fun onRead(offset: Long, size: Int, data: ByteArray) = parts(0, offset, size, data)
                override fun onWrite(offset: Long, size: Int, data: ByteArray) = parts(1, offset, size, data)
                override fun onFsync() { ask(4, 0, 0, null) }
                override fun onRelease() {
                    if (writes) runCatching { ask(4, 0, 0, null) }
                    lent.close()
                    if (writes) changedIn(parentOf(documentId))
                }
            }, io).also { given = true }
        } finally {
            if (!given) lent.close()
        }
    }

    companion object {
        const val ROOT = "systems"
        const val HOME = "~"
        private const val PART = 1 shl 20

        /** System and path; no path for the system itself. */
        fun split(document: String): Pair<String, String?> =
            document.substringBefore(':') to if (':' in document) document.substringAfter(':') else null

        fun inside(parent: String, child: String): Boolean {
            if (child == parent) return true
            if (parent == ROOT) return true
            val (id, path) = split(parent)
            val (cid, cpath) = split(child)
            if (id != cid || cpath == null || "/../" in "$cpath/") return false
            return path == null || cpath.startsWith(path.trimEnd('/') + "/")
        }

        fun parentOf(document: String): String {
            val (id, path) = split(document)
            val p = path!!.substringBeforeLast('/')
            return "$id:${p.ifEmpty { "/" }}"
        }

        /** a.txt, a (1).txt, a (2).txt ... */
        fun names(name: String, folder: Boolean): Sequence<String> {
            val dot = if (folder) -1 else name.lastIndexOf('.').let { if (it > 0) it else -1 }
            val base = if (dot < 0) name else name.substring(0, dot)
            val end = if (dot < 0) "" else name.substring(dot)
            return sequenceOf(name) + (1..99).asSequence().map { "$base ($it)$end" }
        }

        fun changed(c: Context) = runCatching {
            c.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTHORITY, ROOT), null)
        }
    }
}

/** Android's own Files app, at this system. */
fun openFiles(c: Context, id: String) {
    val i = Intent(Intent.ACTION_VIEW)
        .setDataAndType(DocumentsContract.buildDocumentUri(AUTHORITY, "$id:${FilesProvider.HOME}"), Document.MIME_TYPE_DIR)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        c.startActivity(i)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(c, "Open the Files app and pick Saltioid in its menu", Toast.LENGTH_LONG).show()
    }
}
