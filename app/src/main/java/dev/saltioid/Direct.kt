package dev.saltioid

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.InetAddress
import java.security.SecureRandom

/**
 * Wi-Fi Direct: phone and tablet without a router between them. The phone opens a
 * network of its own; how to join it the tablet has learned when they were connected
 * the usual way ([SecureChannel.DIRECT]), so nobody has to confirm anything.
 */
@SuppressLint("MissingPermission") // asked for where it is turned on; without it Android just says no
object Direct {
    /** A phone's own network. */
    data class Net(val name: String, val password: String, val port: Int, val phone: String) {
        override fun toString() = "$name\n$password\n$port\n$phone"
        companion object {
            /** null: not one. */
            fun of(s: String): Net? {
                val l = s.split('\n')
                val port = l.getOrNull(2)?.toIntOrNull() ?: return null
                // What Android takes, or it throws
                if (l.size != 4 || !Regex("DIRECT-[A-Za-z0-9]{2}.{0,20}").matches(l[0]) || l[1].length !in 8..63 || port !in 1..65535) return null
                return Net(l[0], l[1], port, l[3])
            }
        }
    }

    /** The first is the one that counts; Android 12 does not ask for it alone. */
    val permissions = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    fun allowed(c: Context) = c.checkSelfPermission(permissions[0]) == PackageManager.PERMISSION_GRANTED
    fun possible(c: Context) = c.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    /** On the phone: how it goes, for people. */
    val state = MutableStateFlow("")

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null

    private fun start(c: Context): Pair<WifiP2pManager, WifiP2pManager.Channel>? {
        val m = manager ?: c.applicationContext.getSystemService(WifiP2pManager::class.java) ?: return null
        val ch = channel ?: m.initialize(c.applicationContext, Looper.getMainLooper()) { channel = null } ?: return null
        manager = m
        channel = ch
        return m to ch
    }

    private fun answer(then: (Int?) -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = then(null)
        override fun onFailure(why: Int) = then(why)
    }

    private fun words(why: Int) = when (why) {
        WifiP2pManager.P2P_UNSUPPORTED -> "this device has no Wi-Fi Direct"
        WifiP2pManager.BUSY -> "Wi-Fi is busy or off"
        else -> "Android refused"
    }

    private fun config(n: Net, host: Boolean) = WifiP2pConfig.Builder().setNetworkName(n.name).setPassphrase(n.password).apply {
        // Where the tablet looks for it: everywhere
        if (host) setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
    }.build()

    /** On the phone: opens the network. */
    fun host(c: Context, n: Net) {
        if (!allowed(c)) { state.value = "Not allowed"; return }
        val (m, ch) = start(c) ?: run { state.value = "Not possible here"; return }
        // One of before may still be there
        m.removeGroup(ch, answer {
            runCatching {
                m.createGroup(ch, config(n, true), answer { why ->
                    state.value = if (why == null) "Ready" else "Did not start: ${words(why)}"
                    Engine.log("direct: ${state.value}")
                })
            }.onFailure { state.value = "Did not start"; Engine.log("direct: $it") }
        })
    }

    /** On the tablet: joins it, and says where the phone is, or why not. */
    fun join(c: Context, n: Net, done: (InetAddress?, String?) -> Unit) {
        val (m, ch) = start(c) ?: return done(null, "This device has no Wi-Fi Direct")
        val app = c.applicationContext
        val main = Handler(Looper.getMainLooper())
        var ended = false
        var asked = false
        lateinit var changes: BroadcastReceiver
        fun end(a: InetAddress?, why: String?) {
            if (ended) return
            ended = true
            main.removeCallbacksAndMessages(null)
            runCatching { app.unregisterReceiver(changes) }
            if (a == null) leave()
            done(a, why)
        }
        fun look() = m.requestConnectionInfo(ch) { i ->
            // The phone always opens the network; not one of another app
            if (asked && i != null && i.groupFormed && !i.isGroupOwner && i.groupOwnerAddress != null) end(i.groupOwnerAddress, null)
        }
        changes = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = look()
        }
        val f = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(changes, f, Context.RECEIVER_EXPORTED) else app.registerReceiver(changes, f)
        main.postDelayed({ end(null, "The phone was not found. Is \"Tablet\" on there, with Wi-Fi Direct?") }, 25_000)
        m.removeGroup(ch, answer {
            runCatching {
                m.connect(ch, config(n, false), answer { why ->
                    if (why != null) end(null, "Wi-Fi Direct did not start: ${words(why)}") else { asked = true; look() }
                })
            }.onFailure { Engine.log("direct: $it"); end(null, "Wi-Fi Direct did not start") }
        })
    }

    /** Closes or leaves it; normal Wi-Fi is as before. */
    fun leave() {
        state.value = ""
        val m = manager ?: return
        channel?.let { ch -> m.removeGroup(ch, answer { }) }
    }

    // ---- kept ----

    private val p get() = Prefs.context().getSharedPreferences("direct", Context.MODE_PRIVATE)
    private fun word(n: Int): String {
        val abc = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        val r = SecureRandom()
        return (1..n).map { abc[r.nextInt(abc.length)] }.joinToString("")
    }

    /** On the phone: turned on by the user. */
    var on: Boolean
        get() = p.getBoolean("on", false)
        set(v) = p.edit().putBoolean("on", v).apply()

    /** This phone's: always the same, so that a tablet finds it again. */
    fun mine(port: Int): Net {
        val name = p.getString("name", null) ?: "DIRECT-${word(2)}-Saltioid".also { p.edit().putString("name", it).apply() }
        val password = p.getString("password", null) ?: word(20).also { p.edit().putString("password", it).apply() }
        return Net(name, password, port, Build.MODEL.replace('\n', ' '))
    }

    /** On the tablet: phones it can reach this way, by [Pairs.id]. */
    fun phones(): Map<String, Net> = p.all.mapNotNull { (k, v) -> if (k.startsWith("phone-")) Net.of(v.toString())?.let { k.removePrefix("phone-") to it } else null }.toMap()
    fun learn(phone: String, said: String) {
        val n = Net.of(said)
        p.edit().apply { if (n == null) remove("phone-$phone") else putString("phone-$phone", n.toString()) }.apply()
    }
}
