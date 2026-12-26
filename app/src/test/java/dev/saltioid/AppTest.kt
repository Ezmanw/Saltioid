package dev.saltioid

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = android.app.Application::class, qualifiers = "w400dp-h850dp-xhdpi")
class AppTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String) {
        ui.waitForIdle()
        val v = ui.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { v.draw(Canvas(b)) }
        File("build/shots").mkdirs()
        File("build/shots/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val sys = LinuxSystem("a", "Debian 13", "debian", "phosh", "ethan", true)

    @Test fun welcome() {
        var picked: Distro? = null
        ui.setContent { SaltioidTheme { WelcomeScreen(true, null, {}, {}) { picked = it } } }
        shot("welcome")
        ui.onNodeWithText("Arch Linux (Holo Core)").performClick()
        assertEquals("holo", picked?.id)
    }

    /** No password manager may ask to keep the password of a system. */
    @Test fun noAutofill() {
        ui.setContent { AccountScreen({}) { _, _, _ -> } }
        ui.waitForIdle()
        fun asked(v: android.view.View): Boolean = v.isImportantForAutofill || (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).any { asked(g.getChildAt(it)) } } == true
        val w = ui.activity.window
        assertTrue(asked(w.decorView))
        ui.runOnUiThread { noAutofill(w) }
        assertFalse(asked(w.decorView))
    }

    @Test fun desktops() {
        ui.setContent { SaltioidTheme { DesktopScreen(DISTROS[0], {}) {} } }
        ui.onNodeWithText("Which Desktop would you like to use?").assertIsDisplayed()
        shot("desktops")
    }

    @Test fun holoOnlyOffersWhatItHas() =
        assertEquals(listOf("plasma", "terminal"), DISTROS.first { it.id == "holo" }.choices.map { it.id })

    @Test fun passwordsMustMatch() {
        var done: Triple<String, String, Int>? = null
        ui.setContent { SaltioidTheme { AccountScreen({}) { u, p, g -> done = Triple(u, p, g) } } }
        ui.onNodeWithText("Password").performTextInput("secret")
        ui.onNodeWithText("Password again").performTextInput("secre")
        ui.onNodeWithText("Install").assertIsNotEnabled()
        ui.onNodeWithText("Password again").performTextInput("t")
        shot("account")
        ui.onNodeWithText("Install").assertIsEnabled().performClick()
        assertEquals("user", done?.first)
        assertEquals(32, done?.third)
    }

    /** With another system there, it used to start that one and forget why. */
    @Test fun aFailedInstallSaysWhy() {
        val x = App()
        android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", android.content.Context::class.java).apply { isAccessible = true }.invoke(x, ui.activity.applicationContext)
        App.app = x
        App.systems = Systems(ui.activity.applicationContext)
        val d = App.systems.create(DISTROS[0], "phosh", "ethan", 1)
        App.systems.markReady(d.id)
        Engine.state.value = State.Failed("gone", "Missing: metadata", true)
        try {
            ui.setContent { SaltioidTheme { Root() } }
            shot("install-failed")
            ui.onNodeWithText("Missing: metadata").assertIsDisplayed()
            assertTrue(Engine.state.value is State.Failed) // Debian was not started over it
        } finally {
            Engine.state.value = State.Off
            App.systems.delete(d.id)
        }
    }

    /** Two systems: only the one that starts says so, and it can be stopped. */
    @Test fun oneAtATime() {
        val a = LinuxSystem("b", "Android 17", ANDROID, "", "", true)
        val both = listOf(sys, a)
        val shown = androidx.compose.runtime.mutableStateOf(sys)
        ui.setContent { SaltioidTheme { LoginScreen(shown.value, both, State.Starting("b"), { id -> shown.value = both.first { it.id == id } }, {}, {}, {}, tablet = false) } }
        ui.onNodeWithText("Starting").assertDoesNotExist()
        ui.onNodeWithText("Android 17 is running. One system runs at a time.").assertExists()
        ui.onNodeWithText("Stop it and start this").assertExists()
        shot("two-other")
        shown.value = a
        ui.onNodeWithText("Starting").assertExists()
        ui.onNodeWithText("Stop").assertExists().assertIsEnabled()
        shot("two-starting")
    }

    @Test fun processorTime() {
        assertEquals(30L, Load.ticks("12 (a) b) c) S 1 2 3 4 5 6 7 8 9 10 11 19 0 0"))
        assertEquals(0L, Load.ticks(""))
        val a = Load(0, 100, 50, mapOf(1 to 10L))
        val hz = 100L
        assertEquals("processor: 2.0 cores for the system, 0.5 for its picture; busiest thread 50 %", Load(1_000_000_000, 100 + 2 * hz, 50 + hz / 2, mapOf(1 to 10 + hz / 2, 2 to 5L)).since(a, hz))
    }

    @Test fun whatIsSaidOfWhich() {
        assertEquals("Starting", status(State.Starting("a"), "a"))
        assertEquals("Off", status(State.Starting("a"), "b"))
        assertEquals("Off", status(State.Ready("a", emptyList()), "b"))
        assertEquals("Shutting down", status(State.Stopping("a"), "a"))
        assertEquals("Off", status(State.Failed("a", "x"), "a"))
    }

    @Test fun installing() {
        ui.setContent { SaltioidTheme { InstallScreen(State.Installing("a", 42, "Setting up phosh")) } }
        ui.onNodeWithText("42%").assertIsDisplayed()
        ui.onNodeWithText("Setting up phosh").assertIsDisplayed()
        shot("installing")
    }

    @Test fun androidIsSetUp() {
        var got: Any? = null
        ui.setContent { SaltioidTheme { AndroidScreen({}) { gb, a, b -> got = Triple(gb, a, b) } } }
        shot("android")
        ui.onNodeWithText("Install").performClick()
        assertTrue(got != null)
    }

    @Test fun androidNeedsNoPassword() {
        val a = LinuxSystem("a", "Android", ANDROID, "", "", true)
        ui.setContent { SaltioidTheme { LoginScreen(a, listOf(a), State.Ready("a", listOf(Session("android", "Android"))), {}, {}, {}, {}, tablet = false) } }
        shot("android-home")
        ui.onNodeWithText("Password").assertDoesNotExist()
    }

    @Test fun login() {
        val ready = State.Ready("a", listOf(Session("sway", "Sway"), Session("phosh", "Phosh")))
        ui.setContent { SaltioidTheme { LoginScreen(sys, listOf(sys), ready, {}, {}, {}, {}, tablet = false) } }
        ui.onNodeWithText("Tablet").assertDoesNotExist()
        ui.onNodeWithText("Log in").assertIsNotEnabled()
        ui.onNodeWithText("Phosh").assertExists() // the one that was installed is chosen
        ui.onNodeWithText("Password").performTextInput("x")
        ui.onNodeWithText("Log in").assertIsEnabled()
        shot("login")
        ui.onNodeWithContentDescription("Systems").performClick()
        ui.onNodeWithText("Add a system").assertExists()
    }

    @Test fun renaming() {
        var to = ""
        ui.setContent { SaltioidTheme { SystemsSheet(sys, listOf(sys), {}, {}, {}) { _, n -> to = n } } }
        shot("systems")
        ui.onNodeWithContentDescription("Rename Debian 13").performClick()
        ui.onNode(hasSetTextAction()).performTextReplacement("Couch")
        ui.onNodeWithContentDescription("Save name").performClick()
        assertEquals("Couch", to)
    }

    @Test fun systemNames() {
        val c = ui.activity
        File(c.filesDir, "systems/old").mkdirs()
        File(c.filesDir, "systems/old/system.json")
            .writeText("""{"name":"Debian 13 · Phosh","distro":"debian","desktop":"phosh","user":"u","ready":true}""")
        val s = Systems(c)
        assertEquals("Debian 13", s.list.value.single().name)
        s.markReady(s.create(DISTROS[0], "phosh", "u", 1).id)
        s.rename("old", "  Couch ")
        s.rename("old", " ")
        assertEquals(setOf("Couch", "Debian 13 (2)"), Systems(c).list.value.map { it.name }.toSet())
    }

    @Test fun rootLater() {
        val s = Systems(ui.activity)
        val a = s.create(DISTROS.first { it.id == ANDROID }, ANDROID, "", 1)
        assertFalse(a.root)
        s.setRoot(a.id, true)
        assertTrue(Systems(ui.activity).list.value.first { it.id == a.id }.root)
        s.setRoot(a.id, false)
        assertFalse(Systems(ui.activity).list.value.first { it.id == a.id }.root)
    }

    @Test fun touchFollowsThePicture() {
        assertEquals(0 to Native.TOUCH_MAX, onPicture(0f, 2640f, 1080, 2640, 0, 0))
        assertEquals(0 to 0, onPicture(0f, 240f, 1080, 2640, 720, 1440)) // below the bar
        assertEquals(Native.TOUCH_MAX to Native.TOUCH_MAX, onPicture(1080f, 2640f, 1080, 2640, 720, 1440))
    }

    /** A recorder's display is offered but not used by itself. */
    @Test fun tabletTouchesPassTheBars() {
        val m = Native.TOUCH_MAX
        fun at(x: Int, y: Int, pw: Int, ph: Int) = intArrayOf(3, x, y, 0).also { pastBars(SecureChannel.TOUCH, it, 2000, 1000, pw, ph) }.toList()
        assertEquals(listOf(3, m / 2, m / 2, 0), at(m / 2, m / 2, 500, 1000).map { if (it in m / 2 - 40..m / 2 + 40) m / 2 else it })
        assertEquals(listOf(3, 0, m, 0), at(m * 3 / 8 - 20, m, 500, 1000)) // the picture begins at 750 of 2000
        assertEquals(listOf(3, 7, 9, 0), at(7, 9, 2000, 1000))
        assertEquals(listOf(3, 7, 9, 0), at(7, 9, 0, 0)) // nothing was shown yet
    }

    @Test fun virtualDisplayIsNoMonitor() {
        val m = ui.activity.getSystemService(android.hardware.display.DisplayManager::class.java)
        m.createVirtualDisplay("Recorder", 100, 100, 160, null, android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION)
        val d = m.displays.first { it.displayId != 0 }
        assertEquals(false, Outside.isMonitor(d))
        assertTrue(Outside.isBuiltIn("Built-in Screen", null)) // the outside of a flip phone
        assertTrue(!Outside.isBuiltIn("HDMI Screen", null))
    }

    @Test fun tabletSwitchWhenEnabled() {
        ui.setContent { SaltioidTheme { LoginScreen(sys, listOf(sys), State.Ready("a", emptyList()), {}, {}, {}, {}, tablet = true) } }
        ui.onNodeWithText("Tablet").assertExists()
        shot("login-tablet")
    }

    @org.junit.Before fun prefs() { Prefs.context = { org.robolectric.RuntimeEnvironment.getApplication() } }

    @Test fun memory() {
        assertEquals("sold as 16 GB", 12, Engine.mostMemory(15_300))
        assertEquals(7650, Engine.autoMemory(15_300))
        assertEquals("a small one", 2, Engine.mostMemory(3_600))
        val c = org.robolectric.RuntimeEnvironment.getApplication()
        val m = android.app.ActivityManager.MemoryInfo().apply { totalMem = 15_300L * 1048576 }
        org.robolectric.Shadows.shadowOf(c.getSystemService(android.app.ActivityManager::class.java)).setMemoryInfo(m)
        ui.setContent { SaltioidTheme { SettingsScreen(false, { }) {} } }
        ui.onNodeWithText("Automatic: 7.5 GB", substring = true).assertExists()
        ui.onNodeWithContentDescription("Memory for Linux").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(12f) }
        ui.onNodeWithText("12 GB").assertExists()
        ui.waitForIdle()
        shot("settings")
        assertEquals(12, Prefs.memory)
        val all = Engine.allCores()
        ui.onNodeWithText("All $all").assertExists()
        val slider = ui.onNodeWithContentDescription("Processor cores for Linux")
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(2f) }
        ui.waitForIdle()
        assertEquals(2, Prefs.cores)
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(all.toFloat()) }
        ui.waitForIdle()
        assertEquals("all, also on another phone", 0, Prefs.cores)
    }

    @Test fun speedTest() {
        val said = "Ask the kernel\t24.1\t3.0\nNew memory, 4 KB\t40.0\t18.2\nFour programs\t3.9\nFour threads\t0.8"
        assertEquals(4, speedRows(said).size)
        assertTrue(speedRows("ERR What?").isEmpty())
        ui.setContent { SaltioidTheme { SpeedTest(true) { said } } }
        ui.onNodeWithText("Test the speed").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("24.1").assertExists()
        ui.onNodeWithText("0.8").assertExists()
    }

    @Test fun settings() {
        var on = false
        ui.setContent { SaltioidTheme { SettingsScreen(false, { on = it }) {} } }
        ui.onNodeWithText("Tablet as the screen").performClick()
        shot("settings")
        assertTrue(on)
    }

    private fun pair(a: String, b: String): Pair<SecureChannel, SecureChannel> {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        val c = java.net.Socket(server.inetAddress, server.localPort)
        val h = server.accept()
        var host: SecureChannel? = null
        val t = thread { host = SecureChannel(h.getInputStream(), h.getOutputStream(), a, true) }
        val client = SecureChannel(c.getInputStream(), c.getOutputStream(), b, false)
        t.join()
        return host!! to client
    }

    @Test fun mirrorChannel() {
        val (host, client) = pair("ABCD-2345", "abcd2345")
        client.send(SecureChannel.HELLO, SecureChannel.ints(1, 2, 3, 4))
        val (t, b) = host.receive()
        assertEquals(SecureChannel.HELLO, t)
        assertArrayEquals(intArrayOf(1, 2, 3, 4), SecureChannel.ints(b))
        val big = ByteArray(300_000) { it.toByte() }
        repeat(2) {
            val t2 = thread { host.send(SecureChannel.VIDEO, big) }
            assertArrayEquals(big, client.receive().second)
            t2.join()
        }
    }

    @Test fun mirrorRefusesAWrongCode() {
        val (host, client) = pair("ABCD-2345", "ABCD-2346")
        client.send(SecureChannel.HELLO, SecureChannel.ints(1, 2, 3, 4))
        assertTrue(runCatching { host.receive() }.isFailure)
    }

    @Test fun keys() {
        // from linux/input-event-codes.h
        val want = mapOf(
            KeyEvent.KEYCODE_A to 30, KeyEvent.KEYCODE_Z to 44, KeyEvent.KEYCODE_Q to 16, KeyEvent.KEYCODE_M to 50,
            KeyEvent.KEYCODE_1 to 2, KeyEvent.KEYCODE_9 to 10, KeyEvent.KEYCODE_0 to 11, KeyEvent.KEYCODE_F10 to 68,
        )
        for ((k, v) in want) assertEquals(v, Keys.fromKeyCode(k))
    }

    @Test fun cameraIsWhereItIsWhenUpright() {
        val camera = listOf(490, 15, 110, 100) // on a 1080 x 2640 screen
        fun at(x: Int, y: Int, w: Int, h: Int, rotation: Int, sw: Int, sh: Int) = upright(intArrayOf(x, y, w, h), rotation, sw, sh).toList()
        assertEquals(camera, at(490, 15, 110, 100, android.view.Surface.ROTATION_0, 1080, 2640))
        assertEquals(camera, at(15, 480, 100, 110, android.view.Surface.ROTATION_90, 2640, 1080))
        assertEquals(camera, at(480, 2525, 110, 100, android.view.Surface.ROTATION_180, 1080, 2640))
        assertEquals(camera, at(2525, 490, 100, 110, android.view.Surface.ROTATION_270, 2640, 1080))
    }

    private fun typed(vararg steps: String): String { // "+a" presses the key labelled a, "-a" lets it go
        val out = StringBuilder()
        val st = DeckState { c, d -> out.append(if (d) "+" else "-").append(c).append(' ') }
        val keys = DeckKeyboard.rows.flatten()
        for (s in steps) keys.first { it.label == s.drop(1) }.let { if (s[0] == '+') st.press(it) else st.release(it) }
        return out.toString().trim()
    }

    @Test fun laptopKeys() {
        assertEquals("+30 -30", typed("+a", "-a"))
        assertEquals("held", "+29 +46 -46 -29", typed("+Ctrl", "+c", "-c", "-Ctrl"))
        assertEquals("tapped before", "+29 +46 -46 -29", typed("+Ctrl", "-Ctrl", "+c", "-c"))
        assertEquals("two of them", listOf("+29", "+42", "+20", "-20", "-29", "-42"), typed("+Ctrl", "-Ctrl", "+Shift", "-Shift", "+t", "-t").split(" ").let { it.take(4) + it.drop(4).sorted() })
        assertEquals("taken back", "+42 -42 +30 -30", typed("+Shift", "-Shift", "+Shift", "-Shift", "+a", "-a"))
        assertEquals("Fn is not sent", "+59 -59 +2 -2", typed("+Fn", "-Fn", "+1", "-1", "+1", "-1"))
        assertEquals("Fn let go first", "+12 -12", typed("+Fn", "+w", "-Fn", "-w"))
        val codes = DeckKeyboard.rows.flatten().flatMap { listOfNotNull(it.code, it.fn?.code) }
        assertEquals("no key twice", codes.size, codes.toSet().size)
    }

    @Test fun laptopDeckShot() {
        ui.runOnUiThread { ui.activity.setContentView(laptopDeck(ui.activity), android.view.ViewGroup.LayoutParams(-1, (425 * 2))) }
        shot("laptop")
    }

    /** What a tablet does when a phone is picked; nobody answers here, so it ends by itself. */
    @Test fun mirrorScreenOpens() {
        val address = java.net.InetAddress.getByName("127.0.0.1")
        val i = android.content.Intent(ui.activity, MirrorActivity::class.java)
            .putExtra("address", address).putExtra("port", 1).putExtra("code", "ABCD-EFGH")
        ui.runOnUiThread {
            val a = org.robolectric.Robolectric.buildActivity(MirrorActivity::class.java, i).setup().get()
            assertTrue(a.window.decorView.isAttachedToWindow)
        }
    }

    /** The phone's side of [channels] tries each key, as in MirrorHost. */
    private fun meet(code: String, hostPairs: List<ByteArray>, key: ByteArray?): Pair<SecureChannel, SecureChannel> {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        val c = java.net.Socket(server.inetAddress, server.localPort)
        val h = server.accept()
        var host: SecureChannel? = null
        val t = thread { host = SecureChannel(h.getInputStream(), h.getOutputStream(), "ABCD-2345", true, hostPairs) }
        val client = SecureChannel(c.getInputStream(), c.getOutputStream(), code, false, listOfNotNull(key))
        t.join()
        client.send(SecureChannel.HELLO, SecureChannel.ints(7))
        return host!! to client
    }

    @Test fun pairing() {
        val a = Pairs.newTablet()
        val b = Pairs.newTablet()
        assertArrayEquals("newest first", b, Pairs.tablets()[0])
        for (key in listOf(a, b)) {
            val (host, client) = meet("", Pairs.tablets(), key)
            assertArrayEquals(intArrayOf(7), SecureChannel.ints(host.receive().second))
            assertTrue(host.paired)
            repeat(2) { host.send(SecureChannel.WELCOME, byteArrayOf(5)); assertEquals(5, client.receive().second[0].toInt()) }
            repeat(2) { client.send(SecureChannel.KEY, byteArrayOf(6)); assertEquals(6, host.receive().second[0].toInt()) }
        }
        val (host, _) = meet("abcd2345", Pairs.tablets(), null)
        assertEquals("the code still works", SecureChannel.HELLO, host.receive().first)
        assertTrue(!host.paired)
        Pairs.forgetTablets()
        assertTrue("forgotten", runCatching { meet("", Pairs.tablets(), a).first.receive() }.isFailure)
        repeat(12) { Pairs.newTablet() }
        assertEquals(8, Pairs.tablets().size)
        Pairs.setPhone("x", a)
        assertArrayEquals(a, Pairs.phone("x"))
        Pairs.setPhone("x", null)
        assertEquals(null, Pairs.phone("x"))
        assertEquals(Pairs.id, Pairs.id)
        Pairs.forgetTablets()
    }

    private class Notes : InputSink {
        val all = mutableListOf<String>()
        override fun touch(slot: Int, x: Int, y: Int, action: Int) { all += "touch $slot $action" }
        override fun key(code: Int, down: Boolean) { all += (if (down) "+" else "-") + code }
        override fun pointer(x: Int, y: Int, buttons: Int) { all += "at $x $y $buttons" }
        override fun scroll(dx: Int, dy: Int) { all += "scroll $dx $dy" }
        fun take() = all.joinToString(", ").also { all.clear() }
    }

    private fun motion(action: Int, x: Float, y: Float, buttons: Int, source: Int, tool: Int, scroll: Float = 0f): android.view.MotionEvent {
        val p = android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = tool }
        val c = android.view.MotionEvent.PointerCoords().apply { this.x = x; this.y = y; setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, scroll) }
        return android.view.MotionEvent.obtain(0, 0, action, 1, arrayOf(p), arrayOf(c), 0, buttons, 1f, 1f, 1, 0, source, 0)
    }

    @Test fun fourFingersOpenTheKeyboard() {
        val n = Notes()
        var opened = 0
        val v = DisplayView(ui.activity, n).apply { layout(0, 0, 1001, 501); onKeyboard = { opened++ } }
        fun fingers(count: Int, action: Int, index: Int, time: Long) {
            val p = Array(count) { android.view.MotionEvent.PointerProperties().apply { id = it; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER } }
            val c = Array(count) { android.view.MotionEvent.PointerCoords().apply { x = 100f * it; y = 50f } }
            v.dispatchTouchEvent(android.view.MotionEvent.obtain(1000, 1000 + time, action or (index shl 8), count, p, c, 0, 0, 1f, 1f, 1, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0))
        }
        fun tap(most: Int, step: Long) {
            for (i in 1..most) fingers(i, if (i == 1) 0 else 5, i - 1, (i - 1) * step)
            for (i in most downTo 1) fingers(i, if (i == 1) 1 else 6, i - 1, most * step + 50)
        }
        tap(4, 20)
        assertEquals(1, opened)
        assertEquals("touch 0 1, touch 1 1, touch 2 1, touch 0 3, touch 1 3, touch 2 3", n.take())
        tap(3, 20)
        assertEquals("touch 0 1, touch 1 1, touch 2 1, touch 2 2, touch 1 2, touch 0 2", n.take())
        tap(4, 200) // slowly: they are Linux'
        assertEquals(1, opened)
        assertEquals(8, n.take().split(", ").size)
    }

    @Test fun aMouseIsNotAFinger() {
        val n = Notes()
        val v = DisplayView(ui.activity, n).apply { layout(0, 0, 1001, 501) }
        fun mouse(action: Int, x: Float, y: Float, buttons: Int, scroll: Float = 0f) =
            v.dispatchGenericOrTouch(motion(action, x, y, buttons, android.view.InputDevice.SOURCE_MOUSE, android.view.MotionEvent.TOOL_TYPE_MOUSE, scroll))
        val max = Native.TOUCH_MAX
        mouse(android.view.MotionEvent.ACTION_HOVER_MOVE, 1001f, 501f, 0)
        assertEquals("hovers", "at $max $max 0", n.take())
        mouse(android.view.MotionEvent.ACTION_HOVER_EXIT, 1000f, 500f, 0)
        mouse(android.view.MotionEvent.ACTION_DOWN, 0f, 0f, android.view.MotionEvent.BUTTON_SECONDARY)
        mouse(android.view.MotionEvent.ACTION_UP, 0f, 0f, 0)
        assertEquals("right click", "at 0 0 2, at 0 0 0", n.take())
        mouse(android.view.MotionEvent.ACTION_SCROLL, 0f, 0f, 0, -1f)
        assertEquals("wheel", "scroll 0 -120", n.take())
        v.dispatchGenericOrTouch(motion(android.view.MotionEvent.ACTION_DOWN, 5f, 5f, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, android.view.MotionEvent.TOOL_TYPE_FINGER))
        assertEquals("a finger still is one", "touch 0 ${Native.DOWN}", n.take())
    }

    private fun DisplayView.dispatchGenericOrTouch(e: android.view.MotionEvent) =
        if (e.actionMasked in listOf(android.view.MotionEvent.ACTION_SCROLL, android.view.MotionEvent.ACTION_HOVER_MOVE, android.view.MotionEvent.ACTION_HOVER_EXIT)) onGenericMotionEvent(e) else onTouchEvent(e)

    @Test fun typing() {
        val n = Notes()
        val t = Typist(n::key)
        fun key(action: Int, code: Int, scan: Int, meta: Int = 0, source: Int = android.view.InputDevice.SOURCE_KEYBOARD, repeat: Int = 0) =
            t.type(KeyEvent(0, 0, action, code, repeat, meta, 1, scan, 0, source))
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_SHIFT_ON)
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 0, KeyEvent.META_SHIFT_ON)
        assertEquals("capital from an on-screen keyboard", "+42, +30, -42, -30", n.take())
        assertTrue("right button's stand-in", key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, source = android.view.InputDevice.SOURCE_MOUSE))
        assertEquals("", n.take())
        assertTrue(!key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 115))
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 1)
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 1)
        assertEquals("Esc", "+1, -1", n.take())
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 56)
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 15)
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 15, repeat = 1)
        t.releaseAll()
        assertEquals("nothing stays down", "+56, +15, -15, -56", n.take())
    }

    @Test fun aLostTabletHoldsNothing() {
        val n = Notes()
        val r = RemoteInput(n)
        r.take(SecureChannel.KEY, intArrayOf(29, 1))
        r.take(SecureChannel.TOUCH, intArrayOf(3, 1, 1, Native.DOWN))
        r.take(SecureChannel.POINTER, intArrayOf(7, 8, 1))
        n.take()
        r.letGo()
        assertEquals("-29, touch 3 ${Native.CANCEL}, at 7 8 0", n.take())
        r.letGo()
        assertEquals("", n.take())
    }

    @Test fun framesDoNotPileUp() {
        var t = 1L
        val holds = mutableListOf<Boolean>()
        val rates = mutableListOf<Int>()
        val p = Pace(20_000_000, { t }, { holds += it }, { rates += it })
        fun ms(n: Int) { t += n * 1_000_000L }
        repeat(3) { p.sending(1000) }
        assertEquals(listOf(true), holds)
        p.arrived()
        assertEquals(listOf(true, false), holds)
        p.arrived(); p.arrived(); p.arrived() // one too many does no harm
        repeat(100) { p.sending(1000); ms(5); p.arrived(); ms(11) }
        assertEquals("good Wi-Fi: as it was", emptyList<Int>(), rates)
        repeat(60) { repeat(3) { p.sending(1000) }; ms(50); repeat(3) { p.arrived() } }
        assertTrue("bad Wi-Fi: less, $rates", rates.isNotEmpty() && rates.last() < 14_000_000 && rates.last() >= 4_000_000)
        val low = rates.last()
        repeat(600) { p.sending(1000); ms(5); p.arrived(); ms(11) }
        assertTrue("good again: more", rates.last() > low)
        repeat(2000) { p.sending(1000); ms(5); p.arrived(); ms(11) }
        assertTrue(p.report()!!.contains("frames/s"))
        assertEquals(null, p.report())
    }

    @Test fun pointerPictures() {
        val c = intArrayOf(2, 1, 1, 0, 0x80800000.toInt(), 0)
        val (b, x, _) = pointerPicture(c, 1f)
        assertEquals("not dark at the edges", 0x80ff0000.toInt(), b.getPixel(0, 0))
        assertEquals(1f, x)
        assertEquals(6, pointerPicture(c, 3f).first.width)
    }

    @Test fun connectsByItselfOnce() {
        val a = Phone("a", java.net.InetAddress.getLoopbackAddress(), 1, "a")
        val b = a.copy(name = "b", id = "b")
        val x = AutoConnect()
        assertEquals("a stranger", null, x.pick(listOf(b), setOf("a")))
        assertEquals(a, x.pick(listOf(b, a), setOf("a")))
        assertEquals("left it", null, x.pick(listOf(b, a), setOf("a")))
        assertEquals("just met by code", null, x.pick(listOf(b, a), setOf("a", "b")))
        assertEquals(null, x.pick(listOf(b), setOf("a")))
        assertEquals("back again", a, x.pick(listOf(a, b), setOf("a")))
    }

    @Test fun mirrorScreen() {
        ui.setContent { SaltioidTheme { MirrorScreen {} } }
        ui.onNodeWithText("Always start as a screen").performClick()
        ui.waitForIdle()
        shot("mirror")
        assertTrue(Prefs.mirrorFirst)
    }

    @Test fun filePaths() {
        assertEquals("ab" to null, FilesProvider.split("ab"))
        assertEquals("ab" to "~/a:b", FilesProvider.split("ab:~/a:b"))
        assertEquals("ab:~", FilesProvider.parentOf("ab:~/x"))
        assertEquals("ab:/", FilesProvider.parentOf("ab:/etc"))
        assertTrue(FilesProvider.inside("ab:~/x", "ab:~/x/y"))
        assertTrue(FilesProvider.inside("ab:/", "ab:/etc"))
        assertTrue(FilesProvider.inside("ab", "ab:~"))
        for ((p, c) in listOf("ab:~/x" to "ab:~/xy", "ab:~/x" to "ab:~/x/../y", "ab" to "cd:~", "ab:~" to "ab:/etc", "ab:~/x" to "ab:~"))
            assertTrue("$c is not in $p", !FilesProvider.inside(p, c))
        assertEquals(listOf("a.txt", "a (1).txt"), FilesProvider.names("a.txt", false).take(2).toList())
        assertEquals(listOf("a.b", "a.b (1)"), FilesProvider.names("a.b", true).take(2).toList())
        assertEquals(".x (1)", FilesProvider.names(".x", false).elementAt(1))
    }

    /** Against the guest's own code, built for this computer; skipped where there is no compiler. */
    @Test fun guestFiles() {
        val bin = System.getenv("FILES_TEST")
        org.junit.Assume.assumeTrue(bin != null)
        val dir = java.nio.file.Files.createTempDirectory("f").toFile()
        val home = java.io.File(dir, "home/me").apply { mkdirs() }
        java.io.File(dir, "etc").mkdirs()
        java.io.File(dir, "etc/passwd").writeText("root:x:0:0::/root:/bin/sh\nme:x:1000:1000:Me:/home/me:/bin/sh\n")
        Runtime.getRuntime().exec(arrayOf("chown", "-R", "1000:1000", home.path)).waitFor()
        dir.setExecutable(true, false); dir.setReadable(true, false)
        fun <T> talk(vararg f: String, user: String = "me", then: (GuestFiles) -> T): T {
            val p = ProcessBuilder(bin, dir.path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            try {
                val g = GuestFiles(p.inputStream, p.outputStream)
                g.ask(user, *f)
                return then(g)
            } finally { p.destroy() }
        }
        fun fails(vararg f: String, user: String = "me") = (runCatching { talk(*f, user = user) { } }.exceptionOrNull() as? android.system.ErrnoException)?.errno
        val odd = "~/new\nline ä \t.txt"
        talk("CREATE", odd) { }
        assertEquals(17, fails("CREATE", odd))
        val data = ByteArray(700_000) { (it * 31 + it / 256).toByte() }
        talk("OPEN", odd, "w") { g ->
            assertEquals(data.size.toLong(), g.file(1, 0, data.size, data))
            assertEquals(data.size.toLong(), g.file(2, 0, 0, null))
            val b = ByteArray(1000)
            assertEquals(1000L, g.file(0, 600_000, 1000, b))
            assertArrayEquals(data.copyOfRange(600_000, 601_000), b)
            assertEquals("the end", 0L, g.file(0, 700_000, 1000, b))
            g.file(4, 0, 0, null)
        }
        talk("OPEN", odd, "r") { g -> assertTrue(runCatching { g.file(1, 0, 1, byteArrayOf(1)) }.isFailure) }
        talk("MKDIR", "~/d") { }
        talk("CREATE", "~/d/x") { }
        val l = talk("LIST", "~") { it.entries() }.sortedBy { it.name }
        assertEquals(listOf("d", "new\nline ä \t.txt"), l.map { it.name })
        assertEquals(listOf(true, false), l.map { it.folder })
        assertEquals(700_000L, l[1].size)
        assertEquals(17, fails("RENAME", "~/d", odd))
        talk("RENAME", odd, "~/n") { }
        java.nio.file.Files.createSymbolicLink(java.io.File(home, "d/out").toPath(), java.nio.file.Path.of("/home/me/n"))
        talk("DELETE", "~/d") { }
        assertEquals("a link's target stays", listOf("n"), talk("LIST", "~") { it.entries() }.map { it.name })
        assertEquals("not root's", 13, fails("CREATE", "/etc/x"))
        assertEquals(13, fails("LIST", "~", user = "root"))
        assertEquals(13, fails("LIST", "~", user = "nobody-here"))
        assertEquals(2, fails("OPEN", "~/none", "r"))
        assertEquals("inside the system only", listOf("etc", "home"), talk("LIST", "/../..") { it.entries() }.map { it.name }.sorted())
        dir.deleteRecursively()
    }

    @Test fun aTabletLearnsThePhonesOwnNetwork() {
        val n = Direct.mine(47126)
        assertEquals("the same each time", n, Direct.mine(47126))
        assertEquals(n, Direct.Net.of(n.toString()))
        android.net.wifi.p2p.WifiP2pConfig.Builder().setNetworkName(n.name).setPassphrase(n.password).build() // throws if Android does not like it
        for (bad in listOf("", "Home\npassword1\n1\nx", "DIRECT-ab\nshort\n1\nx", "DIRECT-ab\npassword1\n0\nx", "DIRECT-ab\npassword1\n1")) assertEquals(bad, null, Direct.Net.of(bad))
        Direct.learn("p1", n.toString())
        assertEquals(mapOf("p1" to n), Direct.phones())
        Direct.learn("p1", "") // the phone has turned it off
        assertEquals(emptyMap<String, Direct.Net>(), Direct.phones())
    }

    @Test fun anUpdateTriesTheGpuAgain() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val tries = java.io.File(c.cacheDir, "run/gpu-share.try").apply { parentFile!!.mkdirs(); writeText("xx") }
        Engine.freshGpuTries(c)
        assertFalse("a new version starts without the old one's failures", tries.exists())
        tries.writeText("xx")
        Engine.freshGpuTries(c)
        assertTrue("but keeps its own", tries.exists())
        tries.delete()
    }

    @Test fun aTabletSaysWhatItWaitsFor() {
        val ready = State.Ready("a", emptyList())
        fun title(s: State, android: Boolean, drawn: Long?) = s.waitingFor("Debian", android, drawn).substringBefore('\n')
        assertEquals("Nothing is running", title(State.Off, false, null))
        assertEquals("Debian is starting", title(State.Starting("a"), false, null))
        assertEquals("Waiting for login", title(ready, false, null))
        assertEquals("Waiting for the desktop", title(ready, false, 0))
        assertEquals("the first ones are only black", "Waiting for the desktop", title(ready, false, 2))
        assertEquals("", title(ready, false, 3))
        assertEquals("nobody logs in to Android", "Debian is starting", title(ready, true, 0))
        assertEquals("its own start is a picture", "", title(State.Starting("a"), true, 3))
        assertEquals("Debian is shutting down", title(State.Stopping("a"), false, 500))
    }

    @Test fun aTabletThatIsTheScreenDecidesTheSize() {
        val c = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val phone = c.linuxMode()
        try {
            MirrorHost.client.value = Mode(2560, 1600, 236, 148)
            assertEquals(Mode(2560, 1600, 236, 148), c.linuxMode())
            // no camera, no round corners, and room for more than on a phone
            assertEquals(listOf("2560 1600 236 148 0 2"), c.panel())
            assertEquals(listOf("1080 2400 68 151 0 3"), panelOf(Mode(1080, 2400, 68, 151)))
        } finally {
            MirrorHost.client.value = null
        }
        assertEquals(phone, c.linuxMode())
    }

    @Test fun timingSaysWhereTheTimeGoes() {
        var t = 0L
        val x = Timing { t }
        assertEquals(null, x.report())
        repeat(100) { x.sent(8000, 500, 25_000); x.arrived(6000, 7000) }
        assertEquals("too soon", null, x.report())
        t = 2_000_000_000
        assertEquals("Encode 8.0 ms, send 0.5 ms, Wi-Fi there and back 6.0 ms, decode 7.0 ms. 50 frames/s, 10.0 Mbit/s", x.report())
        x.sent(1, 1, 1); x.arrived(1000, 0)
        t = 4_000_000_000
        assertTrue("an older tablet", x.report()!!.contains("decode ?"))
    }

    @Test fun framesStayOnTheGpuUnlessTurnedOff() {
        assertTrue(Prefs.keepOnGpu)
        val tried = java.io.File(Prefs.context().cacheDir, "run/gpu-share.try").apply { parentFile!!.mkdirs(); writeText("") }
        ui.setContent { SaltioidTheme { SettingsScreen(false, {}) {} } }
        ui.onNodeWithText("Keep frames on the GPU").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(!Prefs.keepOnGpu && tried.exists()) }
        ui.onNodeWithText("Keep frames on the GPU").performScrollTo().performClick()
        ui.runOnIdle { assertTrue("another try", Prefs.keepOnGpu && !tried.exists()) }
    }

    @Test fun soundStaysCloseToThePicture() {
        val s = SoundStock(start = 3, most = 9)
        fun b(i: Int) = byteArrayOf(i.toByte())
        s.put(b(1)); s.put(b(2))
        assertEquals("the end of a short sound still plays", 1, s.take(1)!![0].toInt())
        s.put(b(3)); s.put(b(4))
        assertEquals(listOf(2, 3, 4), List(3) { s.take(1)!![0].toInt() })
        assertEquals(null, s.take(1))
        for (i in 10..19) s.put(b(i)) // Wi-Fi was stuck: ten at once
        assertEquals("only the newest", listOf(17, 18, 19), List(3) { s.take(1)!![0].toInt() })
        s.put(b(20)); s.put(b(21))
        kotlin.concurrent.thread { Thread.sleep(30); s.put(b(22)) }
        assertEquals("waits for some in stock", 20, s.take(2000)!![0].toInt())
    }

    @Test fun starting() {
        assertEquals("Avahi mDNS/DNS-SD Stack", Engine.newsIn("[\u001b[0;32m  OK  \u001b[0m] Started \u001b[0;1;39mavahi-daemon.service\u001b[0m - Avahi mDNS/DNS-SD Stack."))
        assertEquals(null, Engine.newsIn("[    1.0] virtio-uml.7 id=25"))
        assertEquals(0.5f, startPart(10f, 20f), 0.001f)
        assertTrue("never there before it is", startPart(1000f, 20f) < 1f && startPart(25f, 20f) > startPart(18f, 20f))
        ui.setContent { SaltioidTheme { LoginScreen(sys, listOf(sys, sys.copy(id = "b", name = "Fedora 44", distro = "fedora")), State.Failed("a", "Linux stopped (137)"), {}, {}, {}, {}, tablet = false) } }
        ui.onNodeWithText("Android closed Linux").assertIsDisplayed()
        shot("failed")
    }

    @Test fun moreSystems() {
        var picked: Distro? = null
        ui.setContent { SaltioidTheme { WelcomeScreen(false, null, {}, {}) { picked = it } } }
        val more = DISTROS.filter { it.group != POPULAR }
        ui.onNodeWithText("Show ${more.size} more").performScrollTo().performClick()
        shot("more")
        ui.onNodeWithText(more.last().name).performScrollTo().performClick()
        assertEquals(more.last(), picked)
        assertEquals("every system has its own id", DISTROS.size, DISTROS.map { it.id }.toSet().size)
    }

    @Test fun directGpu() {
        val said = "ok\tOpen the GPU\nok\tWhich one\tchip 0x44050000\nno\tGPU memory in a Linux program\tPermission denied\nend\tnot all of it works\n"
        assertEquals(3, gpuSteps(said).size)
        ui.setContent { SaltioidTheme { GpuCheck { said } } }
        ui.onNodeWithText("Check direct GPU access").performClick()
        ui.waitUntil(5000) { ui.onAllNodes(androidx.compose.ui.test.hasText("Not all of it works")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Permission denied").assertExists()
        shot("gpucheck")
    }

    @Test fun opening() {
        ui.setContent { SaltioidTheme { Opening("KDE Plasma", "fedora") } }
        ui.onNodeWithText("Opening KDE Plasma").assertIsDisplayed()
        shot("opening")
    }
}
