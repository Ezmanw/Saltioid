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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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
    data class Stopping(val id: String) : State
    /** The agent answers: people can log in. */
    data class Ready(val id: String, val sessions: List<Session>) : State
    /** [install]: the system is gone again. */
    data class Failed(val id: String, val why: String, val install: Boolean = false) : State
}

/** Which system the engine is busy with, if any: only one is at a time. */
val State.busyWith get() = when (this) {
    is State.Starting -> id
    is State.Ready -> id
    is State.Stopping -> id
    else -> null
}

/** What a tablet that is the screen has to wait for, and what to do about it; empty when there is a picture. [drawn]: pictures since it started or somebody logged in, null: nobody has. */
fun State.waitingFor(name: String, android: Boolean, drawn: Long?): String = when (this) {
    is State.Installing -> "$name is being installed\nYour phone shows how far it is"
    is State.Starting -> if (android && (drawn ?: 0) >= FIRST_FRAMES) "" else "$name is starting\nThis can take a minute"
    is State.Stopping -> "$name is shutting down"
    is State.Ready -> when {
        drawn == null -> "Waiting for login\nEnter your password on your phone"
        drawn < FIRST_FRAMES -> if (android) "$name is starting\nThis can take a minute" else "Waiting for the desktop\nThe first time can take a minute or two"
        else -> ""
    }
    is State.Failed, State.Off -> "Nothing is running\nStart a system on your phone"
}

/** The first frame or two are often only black. */
const val FIRST_FRAMES = 3L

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

    /** The system that runs is an Android: its screen keeps the size it started with. */
    @Volatile var android = false
        private set
    /** The camera and the corners of this screen, for an Android guest ([androidEdges]). */
    @Volatile var edges: List<String>? = null
    /** Pictures drawn before this start. */
    @Volatile var framesBefore = 0L
        private set

    /** Pictures drawn before the desktop that runs; null: nobody is logged in. */
    @Volatile private var desktopFrom: Long? = null

    /** For a tablet that is the screen: [waitingFor]. */
    fun waiting(): String {
        val s = state.value
        val id = s.busyWith ?: (s as? State.Installing)?.id
        val name = App.systems.list.value.find { it.id == id }?.name ?: "Linux"
        return s.waitingFor(name, android, (if (android) framesBefore else desktopFrom)?.let { Native.frames() - it })
    }

    /** Is the desktop still there? It ends with a logout or a crash. */
    suspend fun desktopEnded(): Boolean {
        val from = desktopFrom
        val gone = request("STATUS") in listOf("inactive", "failed")
        if (gone && desktopFrom == from) desktopFrom = null // and not of a login meanwhile
        return gone
    }

    /** The display Linux is on has another size now. */
    fun size(m: Mode) { if (!android) Native.setSize(m.w, m.h, m.mmW, m.mmH) }

    /** What Linux does while it starts, as systemd says it. */
    val doing = MutableStateFlow("")
    /** What the desktop draws with, and the last word on how fast. */
    @Volatile var renderer = ""
    @Volatile var speed = ""
    @Volatile var startedAt = 0L
        private set
    private val news = Regex("(?:Started|Finished|Reached target|Mounted|Starting) (.{3,80})")
    private val androidNews = listOf(
        "init first stage started" to "Android wakes up", "Loading SELinux policy" to "Loading the security rules",
        "init second stage started" to "Mounting the disks", "starting service 'surfaceflinger'" to "Starting the display",
        "starting service 'zygote'" to "Starting the apps' home", "starting service 'bootanim'" to "Almost there: Android starts its services",
    )
    private val colours = Regex("\u001b?\\[[0-9;]*[A-Za-z]")

    /** "Started avahi-daemon.service - Avahi mDNS/DNS-SD Stack." is "Avahi mDNS/DNS-SD Stack" */
    fun newsIn(line: String) = androidNews.firstOrNull { it.first in line }?.second ?: news.find(colours.replace(line, ""))?.groupValues?.get(1)?.substringAfter(" - ")?.trim(' ', '.', '\u2026')

    fun log(line: String) {
        if (line.startsWith("screen: ")) speed = line.removePrefix("screen: ")
        if (state.value is State.Starting) newsIn(line)?.let { doing.value = it }
        if (line.isNotBlank() && !noise.containsMatchIn(line)) logs.update { (it + line).takeLast(400) }
    }

    /** After it took the app down once it stays off; the user may ask for another try. */
    fun retryGpu(c: Context) { File(runDir(c), "gpu-share.try").delete() }

    /** An update may have ended the app in the middle of a try, and a new version may do better: it gets tries of its own. */
    internal fun freshGpuTries(c: Context) {
        val me = c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime.toString()
        val f = File(runDir(c), "gpu-share.version")
        if (f.exists() && f.readText() == me) return
        retryGpu(c)
        f.writeText(me)
    }

    private fun runDir(c: Context) = File(c.cacheDir, "run").apply { mkdirs() }

    private fun kernel(c: Context, id: String, mode: String, memory: Int, display: Boolean, files: Boolean = false): Process {
        val lib = c.applicationInfo.nativeLibraryDir
        val run = runDir(c)
        val initramfs = File(c.filesDir, "initramfs.img")
        c.assets.open("initramfs.img").use { a -> initramfs.outputStream().use { a.copyTo(it) } }
        val cpus = Prefs.cores.let { if (it == 0) allCores() else minOf(it, allCores()) }
        val args = mutableListOf(
            "$lib/liblinux.so", "mem=${memory}M", "ncpus=$cpus", "seccomp=on", "stub_exe=$lib/libumlstub.so",
            "uml_dir=$run", "con0=fd:0,fd:1", "con=null", "initrd=$initramfs", "ubd0=${App.systems.disk(id)}",
            "net.ifnames=0", "quiet", "saltioid.mode=$mode",
        )
        if (!files) args += "virtio_uml.device=$run/net:1"
        if (files) args += "virtio_uml.device=$run/vsock:19"
        if (display && Prefs.directGpu) args += "kgsl=on"
        if (display) {
            args += "virtio_uml.device=$run/gpu:16"
            args += "virtio_gpu.panel=1" // built in, or Phosh ignores the camera cutout
            for (d in listOf("touch", "kbd", "mouse", "pointer")) args += "virtio_uml.device=$run/$d:18"
            args += "virtio_uml.device=$run/snd:25"
            args += "virtio_uml.device=$run/vsock:19"
        }
        return ProcessBuilder(args).redirectErrorStream(true).directory(run).apply {
            environment()["TMPDIR"] = run.path
            environment()["HOME"] = run.path
        }.start()
    }

    private fun androidKernel(c: Context, s: LinuxSystem, m: Mode, hz: Int): Process {
        val lib = c.applicationInfo.nativeLibraryDir
        val run = runDir(c)
        // The display and the GPU's translator need a core or two for themselves
        val cpus = Prefs.cores.let { if (it == 0) (allCores() - 2).coerceAtLeast(1) else minOf(it, allCores()) }
        val args = mutableListOf("$lib/libandroidlinux.so") + AndroidImage(c).args(App.systems.disk(s.id), s.root) + AndroidImage.ownArgs(s.id, cpus) + listOfNotNull(
            "mem=${androidMemory(Prefs.memory, totalMemory(c))}M", "ncpus=$cpus", "seccomp=on", "stub_exe=$lib/libandroidstub.so", "uml_dir=$run", "con0=fd:0,fd:1",
            "androidboot.lcd_density=${c.androidDensity(m)}",
            edges?.takeIf { m.w == c.androidMode().w && MirrorHost.client.value == null }?.let { "androidboot.kernarium.edges=1/${m.w}x${m.h}/${it[0]}/-/${it[1]}/${it[2]}/${it[3]}" },
            // Only this app can reach it: nobody else needs to be kept out
            "androidboot.kernarium.adb_auth=0", "androidboot.kernarium.adb_tcp=0",
            "androidboot.product.hardware.sku=haptics", "androidboot.kernarium.orientation=1", "androidboot.kernarium.compass=1",
            if (Prefs.clipboard) "androidboot.kernarium.clipboard=1" else null,
            if (hz >= 100) "androidboot.kernarium.high_refresh=1" else null,
            TimeZone.getDefault().id.takeIf { Regex("[A-Za-z0-9][A-Za-z0-9_+/-]{0,63}").matches(it) }?.let { "androidboot.kernarium.timezone=$it" },
            // First of all devices: Android's rules only let its display use this one
            "virtio_uml.device=$run/gpu:16",
        ) + listOf("touch:18", "keys:18", "kbd:18", "mouse:18", "pointer:18", "vsock:19", "net:1", "snd:25").map { "virtio_uml.device=$run/$it" }
        return ProcessBuilder(args).redirectErrorStream(true).directory(run).apply {
            environment()["TMPDIR"] = run.path
            environment()["HOME"] = run.path
            environment()["UML_REBOOT_EXIT"] = "1" // with 99, so that its devices are new as well
        }.start()
    }

    /** Android is at home in 4 GB, and wants at least 2.5. */
    fun androidMemory(gb: Int, total: Int) = if (gb == 0) (total * 3 / 8).coerceIn(2560, 6144) else (minOf(gb, mostMemory(total)) * 1024).coerceAtLeast(2560)

    /** RAM for the guest: a good share, but Android must keep breathing. */
    private fun memory(c: Context): Int {
        val gb = Prefs.memory
        return if (gb == 0) autoMemory(totalMemory(c)) else minOf(gb, mostMemory(totalMemory(c))) * 1024
    }

    /** In MB, a little less than the phone is sold with. */
    fun totalMemory(c: Context): Int {
        val m = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java).getMemoryInfo(m)
        return (m.totalMem / 1048576).toInt()
    }

    /** The kernel is built for 8. */
    fun allCores() = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    fun autoMemory(total: Int) = (total / 2).coerceIn(1200, 8192)

    /** In GB: what is left when Android has the 3 it cannot do without. */
    fun mostMemory(total: Int) = (Math.ceil(total / 1024.0).toInt() - 3).coerceAtLeast(2)

    /** Device threads that wait for a kernel that never came would block the next start. */
    private fun unstick(c: Context) {
        for (n in listOf("gpu", "touch", "keys", "kbd", "mouse", "pointer", "vsock", "net", "snd")) runCatching {
            LocalSocket().use { it.connect(LocalSocketAddress("${runDir(c)}/$n", LocalSocketAddress.Namespace.FILESYSTEM)) }
        }
    }

    // ---- installing ----

    fun install(c: Context, s: LinuxSystem, password: String, gb: Int = 0, mobileData: Boolean = false) {
        val before = state.value
        val mine = turn.incrementAndGet()
        logs.value = emptyList()
        state.value = State.Installing(s.id, 1, "Starting")
        EngineService.start(c)
        scope.launch {
            claimDisks()
            if (before.busyWith != null) endAll(mine)
            state.value = State.Installing(s.id, 1, "Starting")
            val r = runCatching {
                if (s.distro != ANDROID) return@runCatching runInstall(c, s, password)
                AndroidImage(c).install(App.systems.disk(s.id), gb, mobileData) { n, text -> state.value = State.Installing(s.id, n, text) }
                null
            }
            process = null
            unstick(c)
            releaseDisks()
            r.exceptionOrNull()?.let { log("install: ${it.stackTraceToString()}") }
            val why = r.exceptionOrNull()?.let { if (it is java.io.FileNotFoundException) "Missing: ${it.message}" else it.message ?: "$it" } ?: r.getOrNull()
            if (why == null) {
                App.systems.markReady(s.id)
                state.value = State.Off
            } else {
                App.systems.delete(s.id)
                state.value = State.Failed(s.id, why, true)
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

    private val oneRuns = Mutex()

    /** Goes up with every start and stop that is asked for: only the last one counts. */
    private val turn = AtomicInteger()

    fun boot(c: Context, id: String, mode: Mode) {
        val now = state.value
        if (now is State.Installing || (now is State.Starting && now.id == id) || (now is State.Ready && now.id == id)) return
        val mine = turn.incrementAndGet()
        startedAt = System.nanoTime()
        doing.value = ""
        state.value = State.Starting(id)
        scope.launch {
            claimDisks()
            try {
                // The one before takes its devices down when its kernel has ended
                while (!oneRuns.tryLock()) {
                    if (turn.get() != mine) return@launch
                    shutdown(mine)
                    delay(50)
                }
                try {
                    if (turn.get() == mine) run(c, id, mode, mine)
                } catch (e: Throwable) { // or it would say "Starting" for ever
                    log("start: ${e.stackTraceToString()}")
                    process?.destroyForcibly()?.waitFor()
                    process = null
                    unstick(c)
                    if (turn.get() == mine) {
                        state.value = State.Failed(id, "It could not start: ${e.message ?: e}")
                        EngineService.stop(c)
                    }
                } finally {
                    oneRuns.unlock()
                }
            } finally {
                releaseDisks()
            }
        }
    }

    private suspend fun run(c: Context, id: String, mode: Mode, mine: Int) {
        fun now(s: State) { if (turn.get() == mine) state.value = s }
        up = false
        logs.value = emptyList()
        doing.value = ""
        renderer = ""
        speed = ""
        startedAt = System.nanoTime()
        now(State.Starting(id))
        EngineService.start(c)
        val sys = App.systems.list.value.find { it.id == id }
        android = sys?.distro == ANDROID
        framesBefore = Native.frames()
        desktopFrom = null
        val hz = c.linuxHz()
        Native.refresh(if (android && hz < 100) 60 else hz)
        runCatching { freshGpuTries(c) }
        Native.keepOnGpu(Prefs.keepOnGpu)
        Native.microphone(Prefs.microphone)
        val err = Native.start(runDir(c).path, true, mode.w, mode.h, true)
        if (err != 0) {
            now(State.Failed(id, "The devices did not start: ${Os.strerror(-err)}"))
            return EngineService.stop(c)
        }
        Native.setSize(mode.w, mode.h, mode.mmW, mode.mmH)
        MirrorHost.client.value?.let(::size) // it came in the meantime
        val p = runCatching { if (android) androidKernel(c, sys!!, mode, hz) else kernel(c, id, "boot", memory(c), true) }.getOrElse {
            now(State.Failed(id, "Linux did not start: ${it.message}"))
            unstick(c)
            return EngineService.stop(c)
        }
        synchronized(turn) {
            process = p
            startedIn = mine
        }
        if (turn.get() != mine) p.destroyForcibly() // turned off in the meantime
        val link = if (android) AndroidLink(c, sys!!) else null
        if (link != null) link.start { if (p.isAlive && process === p) isUp(c, id, emptyList(), link) } else scope.launch { waitForAgent(c, id, p) }
        runCatching { p.inputStream.bufferedReader().forEachLine { log(it) } }
        val code = p.waitFor()
        link?.stop()
        Bridge.stop(c)
        unstick(c)
        if (process === p && android && code == 99) { // it wants to start again, unless it does so over and over
            val soon = System.nanoTime() - startedAt < 90_000_000_000
            restarts = if (soon) restarts + 1 else 0
            if (restarts < 3 && turn.get() == mine) return run(c, id, mode, mine)
            restarts = 0
        }
        if (process === p) {
            process = null
            if (turn.get() != mine) return
            state.value = if (code == 0) State.Off else State.Failed(id, "Linux stopped ($code)")
            EngineService.stop(c)
        }
    }

    private var restarts = 0

    private fun isUp(c: Context, id: String, s: List<Session>, link: AndroidLink?) {
        Prefs.startTime(id, ((System.nanoTime() - startedAt) / 1_000_000).toInt())
        up = true
        state.value = State.Ready(id, s)
        Bridge.start(c, link)
    }

    private suspend fun waitForAgent(c: Context, id: String, p: Process) {
        while (p.isAlive) {
            if (request("PING") == "OK") {
                val s = sessions()
                return if (process === p) isUp(c, id, s, null) else Unit
            }
            delay(700)
        }
    }

    /** There may be more desktops now. */
    suspend fun lookAgain() {
        val s = state.value as? State.Ready ?: return
        state.value = s.copy(sessions = sessions())
    }

    private suspend fun sessions() = request("SESSIONS").orEmpty().lines().filter { '\t' in it }.map {
        val (sid, name) = it.split('\t', limit = 2)
        Session(sid, name)
    }

    /** One question to the agent; null when it does not answer. */
    suspend fun request(vararg lines: String): String? = ask(lines)

    /** Tests have no guest that answers. */
    internal var ask: suspend (Array<out String>) -> String? = ::askGuest

    private suspend fun askGuest(lines: Array<out String>): String? = withContext(Dispatchers.IO) {
        val fd = Native.vsockConnect(5000)
        if (fd < 0) return@withContext null
        val pfd = ParcelFileDescriptor.adoptFd(fd)
        runCatching {
            val b = lines.joinToString("\n").toByteArray()
            var at = 0
            while (at < b.size) at += Os.write(pfd.fileDescriptor, b, at, b.size - at)
            Os.shutdown(pfd.fileDescriptor, OsConstants.SHUT_WR)
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString().trim() }
        }.getOrNull()?.ifEmpty { null }
    }

    /** null when the desktop starts, else why not. */
    suspend fun login(user: String, password: String, session: String, panel: List<String> = emptyList()): String? {
        if (panel.isNotEmpty()) request("PANEL", *panel.toTypedArray())
        val before = Native.frames()
        val a = request("LOGIN", user, password, session) ?: return "Linux does not answer"
        if (a != "OK") return a.removePrefix("ERR ")
        desktopFrom = before
        return null
    }

    // ---- files of systems that are not running ----

    private class Lender(val id: String, val process: Process) {
        val users = AtomicInteger()
        @Volatile var lastUse = System.nanoTime()
    }

    private val filesLock = Mutex()
    private var lender: Lender? = null

    /** Systems that are installed, started or stopped right now. Two kernels must never have the same disk. */
    private var kernels = 0

    /** Before anything else uses a disk; until [releaseDisks] nobody gets files of a system that is not running. */
    private suspend fun claimDisks() = filesLock.withLock { kernels++; endLending() }
    private suspend fun releaseDisks() = withContext(NonCancellable) { filesLock.withLock { kernels-- } }

    /** A stream to a system's files, see guest/files.h. */
    class Lent internal constructor(val fd: ParcelFileDescriptor, private val done: () -> Unit) : java.io.Closeable {
        override fun close() {
            runCatching { fd.close() }
            done()
        }
    }

    suspend fun filesOf(c: Context, id: String): Lent = filesLock.withLock {
        val s = state.value
        val running = (s as? State.Ready)?.id
        val l = if (running == id) null else {
            if (running != null) throw java.io.IOException("Shut down ${App.systems.list.value.find { it.id == running }?.name} first: one system can be open at a time")
            if (kernels > 0) throw java.io.IOException("Linux is starting or stopping. Try again in a moment")
            lend(c, id)
        }
        val fd = Native.vsockConnect(5002)
        if (fd < 0) throw java.io.IOException("Linux does not answer")
        l?.users?.incrementAndGet()
        Lent(ParcelFileDescriptor.adoptFd(fd)) {
            l?.lastUse = System.nanoTime()
            l?.users?.decrementAndGet()
        }
    }

    private suspend fun lend(c: Context, id: String): Lender {
        lender?.let { if (it.id == id && it.process.isAlive) return it else endLending() }
        val err = Native.startFiles(runDir(c).path)
        if (err != 0) throw java.io.IOException(Os.strerror(-err))
        val p = kernel(c, id, "files", 256, display = false, files = true)
        val l = Lender(id, p)
        lender = l
        scope.launch { runCatching { p.inputStream.bufferedReader().forEachLine { log(it) } } }
        val up = withTimeoutOrNull(20_000) {
            while (p.isAlive && request("PING") != "OK") delay(150)
            p.isAlive
        }
        if (up != true) {
            endLending()
            throw java.io.IOException("The system's disk could not be opened")
        }
        l.lastUse = System.nanoTime()
        scope.launch {
            while (true) {
                delay(5000)
                filesLock.withLock {
                    if (lender !== l) return@launch
                    if (!p.isAlive || (l.users.get() == 0 && System.nanoTime() - l.lastUse > 45_000_000_000)) return@launch endLending()
                }
            }
        }
        return l
    }

    private suspend fun endLending() {
        val l = lender ?: return
        lender = null
        if (l.process.isAlive) withTimeoutOrNull(3000) { request("POWEROFF") }
        if (!withContext(Dispatchers.IO) { l.process.waitFor(10, TimeUnit.SECONDS) }) l.process.destroyForcibly().waitFor()
        unstick(App.app)
    }

    suspend fun closeFiles() = filesLock.withLock { endLending() }

    @Volatile private var up = false

    /** Whose [process] is: the turn it was started in. */
    @Volatile private var startedIn = 0

    /** What was started before turn [mine] ends, and nothing newer; what [state] says about it is for the caller. */
    private suspend fun shutdown(mine: Int) {
        val p = synchronized(turn) { process.takeIf { startedIn < mine }?.also { process = null } } ?: return
        if (android) thread(isDaemon = true) { runCatching { Adb.shell("sync; reboot -p") } } // its answer never comes
        else withTimeoutOrNull(if (up) 5000 else 1500) { request("POWEROFF") }
        // While it starts there is nobody yet to ask, and nothing of the user's to lose
        if (!withContext(Dispatchers.IO) { p.waitFor(if (up) 25 else 4, TimeUnit.SECONDS) }) p.destroyForcibly().waitFor()
    }

    /** Waits until nothing runs that was started before turn [mine], or until something newer was asked for. */
    private suspend fun endAll(mine: Int) {
        while (!oneRuns.tryLock()) {
            if (turn.get() != mine) return
            shutdown(mine)
            delay(50)
        }
        oneRuns.unlock()
    }

    fun stop(c: Context) {
        val id = state.value.busyWith ?: return
        val mine = turn.incrementAndGet()
        state.value = State.Stopping(id)
        scope.launch {
            endAll(mine)
            if (turn.get() != mine) return@launch
            state.value = State.Off
            EngineService.stop(c)
        }
    }

    /** For good, before its disk goes. */
    suspend fun stopAndWait(c: Context, id: String) {
        if (state.value.busyWith != id) return
        stop(c)
        awaitOff()
    }

    suspend fun awaitOff() = state.first { it is State.Off || it is State.Failed }
}
