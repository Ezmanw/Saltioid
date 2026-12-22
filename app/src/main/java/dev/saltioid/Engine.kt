package dev.saltioid

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        systems = Systems(this)
        systems.dropUnfinished()
    }

    companion object {
        lateinit var app: App
        lateinit var systems: Systems
    }
}

sealed interface State {
    data object Off : State
    data class Installing(val id: String, val percent: Int, val text: String) : State
    data class Starting(val id: String) : State
    /** The agent answers: people can log in. */
    data class Ready(val id: String, val sessions: List<Session>) : State
    data class Failed(val id: String, val why: String) : State
}

data class Session(val id: String, val name: String)

data class Mode(val w: Int, val h: Int, val mmW: Int, val mmH: Int)

/** Runs one Linux system at a time: the kernel is a child process of the app. */
object Engine {
    val state = MutableStateFlow<State>(State.Off)
    val logs = MutableStateFlow<List<String>>(emptyList())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    val running get() = process?.isAlive == true

    // The kernel mentions every finished program's process; that is not news
    private val noise = Regex("host child \\d+ killed by signal 9")

    fun log(line: String) {
        if (line.isNotBlank() && !noise.containsMatchIn(line)) logs.update { (it + line).takeLast(400) }
    }

    private fun runDir(c: Context) = File(c.cacheDir, "run").apply { mkdirs() }

    private fun kernel(c: Context, id: String, mode: String, memory: Int, display: Boolean): Process {
        val lib = c.applicationInfo.nativeLibraryDir
        val run = runDir(c)
        val initramfs = File(c.filesDir, "initramfs.img")
        c.assets.open("initramfs.img").use { a -> initramfs.outputStream().use { a.copyTo(it) } }
        val cpus = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val args = mutableListOf(
            "$lib/liblinux.so", "mem=${memory}M", "ncpus=$cpus", "seccomp=on", "stub_exe=$lib/libumlstub.so",
            "uml_dir=$run", "con0=fd:0,fd:1", "con=null", "initrd=$initramfs", "ubd0=${App.systems.disk(id)}",
            "virtio_uml.device=$run/net:1", "net.ifnames=0", "quiet", "saltioid.mode=$mode",
        )
        if (display) {
            args += "virtio_uml.device=$run/gpu:16"
            args += "virtio_gpu.panel=1" // built in, or Phosh ignores the camera cutout
            for (d in listOf("touch", "kbd", "mouse")) args += "virtio_uml.device=$run/$d:18"
            args += "virtio_uml.device=$run/vsock:19"
        }
        return ProcessBuilder(args).redirectErrorStream(true).directory(run).apply {
            environment()["TMPDIR"] = run.path
            environment()["HOME"] = run.path
        }.start()
    }

    /** RAM for the guest: a good share, but Android must keep breathing. */
    private fun memory(c: Context): Int {
        val m = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java).getMemoryInfo(m)
        return (m.totalMem / 1048576 / 2).toInt().coerceIn(1200, 8192)
    }

    /** Device threads that wait for a kernel that never came would block the next start. */
    private fun unstick(c: Context) {
        for (n in listOf("gpu", "touch", "kbd", "mouse", "vsock", "net")) runCatching {
            LocalSocket().use { it.connect(LocalSocketAddress("${runDir(c)}/$n", LocalSocketAddress.Namespace.FILESYSTEM)) }
        }
    }

    // ---- installing ----

    fun install(c: Context, s: LinuxSystem, password: String) {
        logs.value = emptyList()
        state.value = State.Installing(s.id, 1, "Starting")
        EngineService.start(c)
        scope.launch {
            val r = runCatching { runInstall(c, s, password) }
            process = null
            unstick(c)
            val why = r.exceptionOrNull()?.message ?: r.getOrNull()
            if (why == null) {
                App.systems.markReady(s.id)
                state.value = State.Off
            } else {
                App.systems.delete(s.id)
                state.value = State.Failed(s.id, why)
            }
            EngineService.stop(c)
        }
    }

    /** null when it worked, else what went wrong. */
    private fun runInstall(c: Context, s: LinuxSystem, password: String): String? {
        val err = Native.start(runDir(c).path, false, 0, 0, false)
        if (err != 0) return "The network could not be set up: ${Os.strerror(-err)}"
        val p = kernel(c, s.id, "install", 2048.coerceAtMost(memory(c)), false)
        process = p
        var error: String? = null
        var done = false
        p.inputStream.bufferedReader().forEachLine { raw ->
            val line = raw.trimEnd()
            val at = line.indexOf("@@ ")
            if (at < 0) return@forEachLine log(line)
            val word = line.substring(at + 3)
            when {
                word == "READY" -> p.outputStream.apply {
                    val answers = mapOf(
                        "distro" to s.distro, "desktop" to s.desktop, "user" to s.user, "password" to password,
                        "hostname" to "saltioid", "timezone" to TimeZone.getDefault().id,
                    )
                    write("\n".toByteArray()) // the console swallows its first line
                    for ((k, v) in answers) write("$k=${Base64.encodeToString(v.toByteArray(), Base64.NO_WRAP)}\n".toByteArray())
                    write("go\n".toByteArray())
                    flush()
                }
                word.startsWith("STEP ") -> {
                    val (pct, text) = (word.drop(5) + " ").split(' ', limit = 2)
                    state.value = State.Installing(s.id, pct.toIntOrNull() ?: 0, text.trim())
                }
                word.startsWith("ERR ") -> error = word.drop(4)
                word == "DONE 0" -> done = true
            }
        }
        p.waitFor()
        return error ?: if (done) null else "Linux stopped unexpectedly (${p.exitValue()})"
    }

    // ---- running ----

    fun boot(c: Context, id: String, mode: Mode) {
        val now = state.value
        if (now is State.Installing || (now is State.Starting && now.id == id) || (now is State.Ready && now.id == id)) return
        scope.launch {
            shutdown()
            logs.value = emptyList()
            state.value = State.Starting(id)
            EngineService.start(c)
            val err = Native.start(runDir(c).path, true, mode.w, mode.h, true)
            if (err != 0) {
                state.value = State.Failed(id, "The devices did not start: ${Os.strerror(-err)}")
                return@launch EngineService.stop(c)
            }
            Native.setSize(mode.w, mode.h, mode.mmW, mode.mmH)
            val p = runCatching { kernel(c, id, "boot", memory(c), true) }.getOrElse {
                state.value = State.Failed(id, "Linux did not start: ${it.message}")
                unstick(c)
                return@launch EngineService.stop(c)
            }
            process = p
            scope.launch { waitForAgent(id, p) }
            runCatching { p.inputStream.bufferedReader().forEachLine { log(it) } }
            val code = p.waitFor()
            unstick(c)
            if (process === p) {
                process = null
                state.value = if (code == 0) State.Off else State.Failed(id, "Linux stopped ($code)")
                EngineService.stop(c)
            }
        }
    }

    private suspend fun waitForAgent(id: String, p: Process) {
        while (p.isAlive) {
            if (request("PING") == "OK") {
                state.value = State.Ready(id, sessions())
                return
            }
            delay(700)
        }
    }

    private suspend fun sessions() = request("SESSIONS").orEmpty().lines().filter { '\t' in it }.map {
        val (sid, name) = it.split('\t', limit = 2)
        Session(sid, name)
    }

    /** One question to the agent; null when it does not answer. */
    suspend fun request(vararg lines: String): String? = withContext(Dispatchers.IO) {
        val fd = Native.vsockConnect(5000)
        if (fd < 0) return@withContext null
        val pfd = ParcelFileDescriptor.adoptFd(fd)
        runCatching {
            Os.write(pfd.fileDescriptor, lines.joinToString("\n").toByteArray(), 0, lines.joinToString("\n").toByteArray().size)
            Os.shutdown(pfd.fileDescriptor, OsConstants.SHUT_WR)
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString().trim() }
        }.getOrNull()?.ifEmpty { null }
    }

    /** null when the desktop starts, else why not. */
    suspend fun login(user: String, password: String, session: String, panel: List<String> = emptyList()): String? {
        if (panel.isNotEmpty()) request("PANEL", *panel.toTypedArray())
        val a = request("LOGIN", user, password, session) ?: return "Linux does not answer"
        return if (a == "OK") null else a.removePrefix("ERR ")
    }

    suspend fun shutdown() {
        val p = process ?: return
        process = null
        withTimeoutOrNull(5000) { request("POWEROFF") }
        if (!withContext(Dispatchers.IO) { p.waitFor(25, TimeUnit.SECONDS) }) p.destroyForcibly().waitFor()
        state.value = State.Off
    }

    fun shutdownAsync(c: Context) = scope.launch {
        shutdown()
        EngineService.stop(c)
    }

    suspend fun awaitOff() = state.first { it is State.Off || it is State.Failed }
}
