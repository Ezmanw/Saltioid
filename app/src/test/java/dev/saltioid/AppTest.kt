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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        ui.onNodeWithText("Install").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Password again").performTextInput("t")
        shot("account")
        ui.onNodeWithText("Install").performScrollTo().assertIsEnabled().performClick()
        assertEquals("user", done?.first)
        assertEquals(32, done?.third)
    }

    @Test fun installing() {
        ui.setContent { SaltioidTheme { InstallScreen(State.Installing("a", 42, "Setting up phosh")) } }
        ui.onNodeWithText("42% · Setting up phosh").assertIsDisplayed()
        shot("installing")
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
        s.markReady(s.create(DISTROS[0], DESKTOPS[0], "u", 1).id)
        s.rename("old", "  Couch ")
        s.rename("old", " ")
        assertEquals(setOf("Couch", "Debian 13 (2)"), Systems(c).list.value.map { it.name }.toSet())
    }

    @Test fun touchFollowsThePicture() {
        assertEquals(0 to Native.TOUCH_MAX, onPicture(0f, 2640f, 1080, 2640, 0, 0))
        assertEquals(0 to 0, onPicture(0f, 240f, 1080, 2640, 720, 1440)) // below the bar
        assertEquals(Native.TOUCH_MAX to Native.TOUCH_MAX, onPicture(1080f, 2640f, 1080, 2640, 720, 1440))
    }

    /** A recorder's display is offered but not used by itself. */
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

    @Test fun settings() {
        var on = false
        ui.setContent { SaltioidTheme { SettingsScreen(false, { on = it }) {} } }
        ui.onNodeWithText("Tablet as the screen").performClick()
        assertTrue(on)
        shot("settings")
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
}
