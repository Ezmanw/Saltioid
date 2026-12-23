package dev.saltioid

import android.app.Application
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Starting, stopping and changing systems, by the engine as it is: only the
 * kernels are scripts that note when they start, and the devices do nothing
 * (test/devices.c). Linux answers and ends when asked to; Android does neither.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EngineTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val notes = File("build/tmp/kernels.txt").absoluteFile
    private val mode = Mode(1080, 2400, 70, 150)
    private lateinit var linux: LinuxSystem
    private lateinit var android: LinuxSystem

    @Before fun prepare() {
        assertTrue("needs a C compiler, see build.gradle.kts", File("build/devices/libsaltioid.so").exists())
        App.systems = Systems(c)
        Prefs.context = { c }
        linux = App.systems.create(DISTROS.first { it.id == "debian" }, "phosh", "x", 1).also { App.systems.markReady(it.id) }
        android = App.systems.create(DISTROS.first { it.id == ANDROID }, ANDROID, "", 1).also { App.systems.markReady(it.id) }
        File(c.filesDir, "android/boot").mkdirs()
        File(c.filesDir, "android/boot/kernel-command-line.txt").writeText("console=tty0")
        val lib = File("build/tmp/kernels").absoluteFile.apply { mkdirs() }
        c.applicationInfo.nativeLibraryDir = lib.path
        notes.parentFile!!.mkdirs()
        notes.writeText("")
        for ((file, name) in listOf("liblinux.so" to "linux", "libandroidlinux.so" to "android")) File(lib, file).apply {
            writeText("#!/bin/sh\necho $name $$ >> $notes\necho hello\nexec sleep 600\n")
            setExecutable(true)
        }
        Engine.ask = { q ->
            val pid = alive("linux").firstOrNull()
            when {
                pid == null -> { delay(20); null }
                q[0] == "PING" -> "OK"
                q[0] == "SESSIONS" -> "phosh\tPhosh"
                q[0] == "POWEROFF" -> { kill(pid, "TERM"); "OK" }
                else -> "OK"
            }
        }
    }

    private fun kill(pid: Long, how: String) = ProcessBuilder("kill", "-$how", "$pid").start().waitFor()
    private fun started() = notes.readLines().map { it.substringBefore(' ') }
    private fun alive(name: String) = notes.readLines().filter { it.startsWith("$name ") }.map { it.substringAfter(' ').toLong() }.filter { File("/proc/$it").exists() }

    private fun until(what: String, seconds: Int = 20, ok: () -> Boolean) = runBlocking {
        val r = withTimeoutOrNull(seconds * 1000L) { while (!ok()) delay(20); true }
        assertTrue("$what; it is ${Engine.state.value}, started ${started()}, log ${Engine.logs.value.takeLast(5)}", r == true)
    }

    private fun ready(s: LinuxSystem) = (Engine.state.value as? State.Ready)?.id == s.id

    private fun off() {
        Engine.stop(c)
        until("off") { Engine.state.value is State.Off }
        assertEquals(0, alive("linux").size + alive("android").size)
    }

    /** Android has not come up yet: stop it, then start Linux. */
    @Test fun stopThenOther() {
        Engine.boot(c, android.id, mode)
        until("Android starts") { alive("android").size == 1 }
        off()
        Engine.boot(c, linux.id, mode)
        until("Linux is up") { ready(linux) }
        assertEquals(0, alive("android").size)
        off()
        Engine.boot(c, linux.id, mode)
        until("Linux is up again") { ready(linux) }
        off()
    }

    /** Stop, and start the other while the first is still shutting down: the stop must not end that one too. */
    @Test fun otherWhileStopping() {
        Engine.boot(c, android.id, mode)
        until("Android starts") { alive("android").size == 1 }
        Engine.stop(c)
        Thread.sleep(300)
        assertEquals(State.Stopping(android.id), Engine.state.value)
        Engine.boot(c, linux.id, mode)
        until("Linux is up") { ready(linux) }
        Thread.sleep(3000)
        assertTrue(ready(linux))
        assertEquals(1, alive("linux").size)
        assertEquals(listOf("android", "linux"), started())
        off()
    }

    /** The button "Stop it and start this", both ways. */
    @Test fun straightOver() {
        Engine.boot(c, android.id, mode)
        until("Android starts") { alive("android").size == 1 }
        Engine.boot(c, linux.id, mode)
        assertEquals(State.Starting(linux.id), Engine.state.value)
        until("Linux is up") { ready(linux) }
        assertEquals(0, alive("android").size)
        Engine.boot(c, android.id, mode)
        until("Android starts") { alive("android").size == 1 }
        assertEquals(0, alive("linux").size)
        assertEquals(State.Starting(android.id), Engine.state.value)
        off()
    }

    /** Somebody who does not wait: only the last thing asked for counts. */
    @Test fun impatient() {
        repeat(4) {
            Engine.boot(c, android.id, mode)
            Engine.stop(c)
            Engine.boot(c, linux.id, mode)
            Engine.boot(c, android.id, mode)
            Engine.boot(c, linux.id, mode)
        }
        until("Linux is up", 60) { ready(linux) }
        assertEquals(1, alive("linux").size)
        assertEquals(0, alive("android").size)
        off()
        Thread.sleep(1500)
        assertEquals(State.Off, Engine.state.value)
        assertEquals(0, alive("linux").size)
    }

    /** It ends by itself: off, and it can be started again. */
    @Test fun endsByItself() {
        Engine.boot(c, linux.id, mode)
        until("Linux is up") { ready(linux) }
        kill(alive("linux").single(), "KILL")
        until("it is noticed") { Engine.state.value is State.Failed }
        Engine.boot(c, linux.id, mode)
        until("Linux is up again") { ready(linux) }
        off()
    }
}
