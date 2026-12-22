package dev.saltioid

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun SaltioidTheme(content: @Composable () -> Unit) {
    val c = LocalContext.current
    val dark = isSystemInDarkTheme()
    MaterialTheme(if (dark) dynamicDarkColorScheme(c) else dynamicLightColorScheme(c), content = content)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { SaltioidTheme { Surface(Modifier.fillMaxSize()) { Root() } } }
    }
}

private enum class Page { Home, Distro, Desktop, Account, Mirror, Settings }

@Composable
fun Root() {
    val c = LocalContext.current
    val list by App.systems.list.collectAsState()
    val state by Engine.state.collectAsState()
    val ready = list.filter { it.ready }
    var page by rememberSaveable { mutableStateOf(if (Prefs.mirrorFirst) Page.Mirror else Page.Home) }
    var distro by rememberSaveable { mutableStateOf("") }
    var desktop by rememberSaveable { mutableStateOf("") }
    var current by rememberSaveable { mutableStateOf<String?>(null) }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS) }

    val first = ready.isEmpty()
    BackHandler(page != Page.Home) {
        page = when (page) {
            Page.Desktop -> if (first) Page.Home else Page.Distro
            Page.Account -> Page.Desktop
            else -> Page.Home
        }
    }
    val s = state
    when {
        s is State.Installing -> InstallScreen(s)
        page == Page.Mirror -> MirrorScreen { page = Page.Home }
        page == Page.Settings -> SettingsScreen { page = Page.Home }
        page == Page.Distro || (page == Page.Home && first) -> {
            val failed = (s as? State.Failed)?.why
            WelcomeScreen(first, failed, { page = Page.Home }, { page = Page.Mirror }) { distro = it.id; page = Page.Desktop }
        }
        page == Page.Desktop -> DesktopScreen(DISTROS.first { it.id == distro }, { page = if (first) Page.Home else Page.Distro }) {
            desktop = it.id
            page = Page.Account
        }
        page == Page.Account -> AccountScreen({ page = Page.Desktop }) { user, password, gb ->
            val go = {
                val n = App.systems.create(DISTROS.first { it.id == distro }, DESKTOPS.first { it.id == desktop }, user, gb)
                current = n.id
                page = Page.Home
                Engine.install(c.applicationContext, n, password)
            }
            go()
        }
        else -> {
            val sys = ready.find { it.id == current } ?: ready.last()
            LaunchedEffect(sys.id) { Engine.boot(c.applicationContext, sys.id, c.linuxMode()) }
            LoginScreen(sys, ready, s, { current = it }, { page = Page.Distro }, { page = Page.Mirror }, { page = Page.Settings })
        }
    }
}

/** Title, back or another button, and a scrolling column that stays narrow on tablets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Page(title: String, nav: @Composable () -> Unit = {}, action: @Composable () -> Unit = {}, pinned: @Composable ColumnScope.() -> Unit = {}, body: @Composable ColumnScope.() -> Unit) {
    // pinned: stays in view while the rest scrolls
    Scaffold(topBar = {
        Column {
            LargeTopAppBar({ Text(title) }, navigationIcon = nav, actions = { action() })
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp), Arrangement.spacedBy(12.dp), content = pinned)
        }
    }) { pad ->
        Column(
            Modifier.padding(pad).imePadding().fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(), Arrangement.spacedBy(12.dp), content = body)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Back(on: () -> Unit) = IconButton(on) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }

@Composable
private fun Choice(name: String, about: String, onClick: () -> Unit) {
    Card(onClick, Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Problem(text: String) = Card(
    Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(MaterialTheme.colorScheme.errorContainer),
) { Text(text, Modifier.padding(16.dp)) }

@Composable
fun WelcomeScreen(first: Boolean, failed: String?, onBack: () -> Unit, onMirror: () -> Unit, onPick: (Distro) -> Unit) {
    Page(if (first) "Welcome to Saltioid" else "Add a system", { if (!first) Back(onBack) }) {
        if (failed != null) Problem(failed)
        Text("Which Linux would you like to use?", style = MaterialTheme.typography.titleLarge)
        for (d in DISTROS) Choice(d.name, d.about) { onPick(d) }
        if (first) TextButton(onMirror) { Text("Use this device as another phone's screen") }
    }
}

@Composable
fun DesktopScreen(distro: Distro, onBack: () -> Unit, onPick: (Desktop) -> Unit) {
    Page(distro.name, { Back(onBack) }) {
        Text("Which Desktop would you like to use?", style = MaterialTheme.typography.titleLarge)
        for (d in distro.choices) Choice(d.name, d.about) { onPick(d) }
    }
}

@Composable
private fun Password(value: String, label: String, last: Boolean, error: Boolean = false, onDone: () -> Unit = {}, on: (String) -> Unit) =
    OutlinedTextField(
        value, on, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, isError = error,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (last) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
    )

@Composable
fun AccountScreen(onBack: () -> Unit, onDone: (String, String, Int) -> Unit) {
    var user by rememberSaveable { mutableStateOf("user") }
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var gb by rememberSaveable { mutableIntStateOf(32) }
    val userOk = Regex("[a-z][a-z0-9_-]{0,30}").matches(user) && user != "root"
    Page("Set a password", { Back(onBack) }) {
        Text("You log in with it, and Linux asks for it before installing things.")
        OutlinedTextField(
            user, { user = it }, Modifier.fillMaxWidth(), label = { Text("User name") }, singleLine = true, isError = !userOk,
            supportingText = { if (!userOk) Text("Lower-case letters and digits, starting with a letter") },
        )
        Password(p1, "Password", false) { p1 = it }
        Password(p2, "Password again", true, p2.isNotEmpty() && p1 != p2) { p2 = it }
        Text("Room for Linux, at most", style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            val sizes = listOf(16, 32, 64, 128)
            sizes.forEachIndexed { i, n -> SegmentedButton(gb == n, { gb = n }, SegmentedButtonDefaults.itemShape(i, sizes.size)) { Text("$n GB") } }
        }
        Button({ onDone(user, p1, gb) }, Modifier.fillMaxWidth(), enabled = userOk && p1.isNotEmpty() && p1 == p2) { Text("Install") }
        Text(
            "Downloads up to 2 GB. Wi-Fi is a good idea.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun InstallScreen(s: State.Installing) {
    val logs by Engine.logs.collectAsState()
    Page("Installing", pinned = {
        LinearProgressIndicator({ s.percent / 100f }, Modifier.fillMaxWidth())
        Text("${s.percent}% · ${s.text}")
    }) {
        Text("You can leave the app. Linux goes on installing.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Logs(logs)
    }
}

@Composable
private fun Logs(lines: List<String>) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton({ open = !open }) { Text(if (open) "Hide details" else "Show details") }
    if (open) Text(lines.takeLast(80).joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
}

/** Android 12+ kills apps with many processes; a desktop has far more than its 32. */
@Composable
private fun ProcessLimitHint() {
    val c = LocalContext.current
    val limited = remember {
        runCatching { Settings.Global.getString(c.contentResolver, "settings_enable_monitor_phantom_procs") != "false" }.getOrDefault(true)
    }
    var hidden by rememberSaveable { mutableStateOf(false) }
    if (!limited || hidden) return
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            Text("If Linux closes by itself", style = MaterialTheme.typography.titleMedium)
            Text("Android stops apps that run many programs. In Developer options, turn on \"Disable child process restrictions\".")
            Row {
                TextButton({ runCatching { c.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) } }) { Text("Developer options") }
                TextButton({ hidden = true }) { Text("Hide") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    sys: LinuxSystem, all: List<LinuxSystem>, state: State,
    onSwitch: (String) -> Unit, onAdd: () -> Unit, onMirror: () -> Unit, onSettings: () -> Unit,
    tablet: Boolean = remember { Prefs.tablet },
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var sheet by remember { mutableStateOf(false) }
    var password by remember(sys.id) { mutableStateOf("") }
    var error by remember(sys.id) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var terminal by remember(sys.id) { mutableStateOf(false) }
    val ready = (state as? State.Ready)?.takeIf { it.id == sys.id }
    val sessions = ready?.sessions.orEmpty() + Session("terminal", "Terminal")
    var picked by rememberSaveable(sys.id) { mutableStateOf<String?>(null) }
    val wanted = mapOf("phosh" to "phosh", "gnome" to "gnome", "plasma" to "plasma", "plasma-mobile" to "plasma-mobile", "xfce" to "xfce", "sway" to "sway")[sys.desktop]
    val session = sessions.find { it.id == picked }
        ?: sessions.find { it.id == wanted } ?: sessions.find { wanted != null && it.id.startsWith(wanted) } ?: sessions.first()

    if (terminal && ready != null) {
        return TerminalScreen(sys.name, sys.user, password) { why -> terminal = false; error = why; password = "" }
    }
    fun login() {
        if (ready == null || busy || password.isEmpty()) return
        error = null
        if (session.id == "terminal") { terminal = true; return }
        busy = true
        scope.launch {
            // A desktop must start at the size of the screen it is for, not find out later
            c.linuxMode().run { Native.setSize(w, h, mmW, mmH) }
            error = Engine.login(sys.user, password, session.id, (c as? Activity)?.panel().orEmpty())
            busy = false
            if (error == null) {
                password = ""
                c.startActivity(Intent(c, DesktopActivity::class.java))
            }
        }
    }
    Page(
        "Hello, ${sys.user}",
        { IconButton({ sheet = true }) { Icon(Icons.Default.Add, "Systems") } },
        { IconButton(onSettings) { Icon(Icons.Default.Settings, "Settings") } },
    ) {
        Text(sys.name, style = MaterialTheme.typography.titleMedium)
        when {
            state is State.Failed && state.id == sys.id -> {
                Problem(state.why)
                FilledTonalButton({ Engine.boot(c.applicationContext, sys.id, c.linuxMode()) }) { Text("Start again") }
            }
            state is State.Off -> FilledTonalButton({ Engine.boot(c.applicationContext, sys.id, c.linuxMode()) }) { Text("Start Linux") }
            ready == null -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Starting Linux")
            }
        }
        Password(password, "Password", true, error != null, ::login) { password = it; error = null }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        var menu by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(menu, { menu = it }) {
            OutlinedTextField(
                session.name, {}, Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                readOnly = true, label = { Text("Desktop") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(menu) },
            )
            ExposedDropdownMenu(menu, { menu = false }) {
                for (x in sessions) DropdownMenuItem({ Text(x.name) }, { picked = x.id; menu = false })
            }
        }
        Button(::login, Modifier.fillMaxWidth(), enabled = ready != null && !busy && password.isNotEmpty()) {
            Text(if (busy) "Logging in" else "Log in")
        }
        if (busy) Text("The first log-in can take a few minutes.")
        OutsideSwitch()
        if (tablet && ready != null) TabletSwitch()
        ProcessLimitHint()
        val logs by Engine.logs.collectAsState()
        Logs(logs)
    }
    if (sheet) ModalBottomSheet({ sheet = false }) {
        SystemsSheet(sys, all, { sheet = false; onSwitch(it) }, { sheet = false; onAdd() }, { sheet = false; onMirror() })
    }
}

/** Only here while another screen is connected. */
@Composable
private fun OutsideSwitch() {
    val c = LocalContext.current
    var d by remember { mutableStateOf(Outside.find(c)) }
    DisposableEffect(Unit) {
        val m = c.getSystemService(DisplayManager::class.java)
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) { d = Outside.find(c) }
            override fun onDisplayRemoved(id: Int) { d = Outside.find(c) }
            override fun onDisplayChanged(id: Int) = Unit
        }
        m.registerDisplayListener(l, null)
        onDispose { m.unregisterDisplayListener(l) }
    }
    val wanted by Outside.wanted.collectAsState()
    d?.let {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Text("Show on ${it.name}", Modifier.weight(1f))
            Switch(wanted ?: Outside.isMonitor(it), { on -> Outside.wanted.value = on })
        }
    }
}

/** Only here when Settings says so. */
@Composable
private fun TabletSwitch() {
    val c = LocalContext.current
    val code by MirrorHost.code.collectAsState()
    val client by MirrorHost.client.collectAsState()
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Text("Tablet", Modifier.weight(1f))
        Text(if (client != null) "Connected" else code.orEmpty(), color = MaterialTheme.colorScheme.primary)
        Switch(code != null, { if (it) MirrorHost.start(c.applicationContext) else MirrorHost.stop() })
    }
}

object Prefs {
    var context: () -> android.content.Context = { App.app } // tests have another
    private val p get() = context().getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)

    /** GB for Linux, 0: decide for me. */
    var memory: Int
        get() = p.getInt("memory", 0)
        set(v) = p.edit().putInt("memory", v).apply()

    /** This device is a screen for another one: open there. */
    var mirrorFirst: Boolean
        get() = p.getBoolean("mirrorFirst", false)
        set(v) = p.edit().putBoolean("mirrorFirst", v).apply()

    /** Finished frames go to the screen without passing the CPU. */
    var keepOnGpu: Boolean
        get() = p.getBoolean("keepOnGpu", true)
        set(v) = p.edit().putBoolean("keepOnGpu", v).apply()

    /** Processor cores for Linux, 0: all. */
    var cores: Int
        get() = p.getInt("cores", 0)
        set(v) = p.edit().putInt("cores", v).apply()
    var tablet: Boolean
        get() = p.getBoolean("tablet", false)
        set(v) = p.edit().putBoolean("tablet", v).apply()
}

@Composable
private fun Amount(name: String, now: String, about: String, value: Int, range: IntRange, onChange: (Int) -> Unit, onDone: () -> Unit) = ListItem(
    { Text(name) },
    supportingContent = {
        Column {
            Text(now)
            Slider(
                value.toFloat(), { onChange(Math.round(it)) }, Modifier.semantics { contentDescription = name },
                valueRange = range.first.toFloat()..range.last.toFloat(), steps = (range.last - range.first - 1).coerceAtLeast(0), onValueChangeFinished = onDone,
            )
            Text(about)
        }
    },
)

@Composable
fun SettingsScreen(initial: Boolean = Prefs.tablet, save: (Boolean) -> Unit = { Prefs.tablet = it }, onBack: () -> Unit) {
    var tablet by remember { mutableStateOf(initial) }
    fun set(on: Boolean) {
        tablet = on
        save(on)
        if (!on) MirrorHost.stop()
    }
    Page("Settings", { Back(onBack) }) {
        ListItem(
            { Text("Tablet as the screen") },
            Modifier.toggleable(tablet, role = Role.Switch, onValueChange = ::set),
            supportingContent = { Text("Adds a switch to the log-in screen. Open Saltioid on the tablet and enter the code beside it. It is only needed the first time.") },
            trailingContent = { Switch(tablet, null) },
        )
        val c = LocalContext.current
        val total = remember { Engine.totalMemory(c) }
        var gb by remember { mutableIntStateOf(Prefs.memory) }
        val most = Engine.mostMemory(total)
        Amount(
            "Memory for Linux", if (gb == 0) "Automatic: %.1f GB".format(Engine.autoMemory(total) / 1024f) else "${minOf(gb, most)} GB",
            "From the next start of a system. If Android closes Saltioid or other apps, use less.",
            if (gb == 0) 1 else minOf(gb, most), 1..most, { gb = if (it < 2) 0 else it }, // the leftmost place is automatic
        ) { Prefs.memory = gb }
        val all = Engine.allCores()
        var cores by remember { mutableIntStateOf(Prefs.cores.let { if (it == 0) all else minOf(it, all) }) }
        if (all > 1) Amount(
            "Processor cores for Linux", if (cores == all) "All $all" else "$cores of $all", "From the next start of a system. Fewer keep the phone cooler.",
            cores, 1..all, { cores = it },
        ) { Prefs.cores = if (cores == all) 0 else cores }
        var gpu by remember { mutableStateOf(Prefs.keepOnGpu) }
        ListItem(
            { Text("Keep frames on the GPU") },
            Modifier.toggleable(gpu, role = Role.Switch, onValueChange = { gpu = it; Prefs.keepOnGpu = it; if (it) Engine.retryGpu(c) }),
            supportingContent = { Text("Faster. From the next start of a system. Turn it off if the picture looks wrong.") },
            trailingContent = { Switch(gpu, null) },
        )
        var tablets by remember { mutableStateOf(Pairs.tablets().size) }
        if (tablets > 0) ListItem(
            { Text("Forget tablets") }, Modifier.clickable { Pairs.forgetTablets(); tablets = 0 },
            supportingContent = { Text("$tablets can connect without the code") },
        )
    }
}

/** Material's "folder"; the small icon set does not have it. */
private val FolderIcon = androidx.compose.ui.graphics.vector.ImageVector.Builder("folder", 24.dp, 24.dp, 24f, 24f).addPath(
    androidx.compose.ui.graphics.vector.addPathNodes("M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z"),
    fill = androidx.compose.ui.graphics.SolidColor(androidx.compose.ui.graphics.Color.Black),
).build()

@Composable
fun SystemsSheet(
    sys: LinuxSystem, all: List<LinuxSystem>, onSwitch: (String) -> Unit, onAdd: () -> Unit, onMirror: () -> Unit,
    onRename: (String, String) -> Unit = { id, name -> App.systems.rename(id, name) },
) {
    val c = LocalContext.current
    var doomed by remember { mutableStateOf<LinuxSystem?>(null) }
    var renamed by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(bottom = 24.dp)) {
        for (s in all) {
            if (s.id == renamed) {
                fun done() {
                    onRename(s.id, name)
                    renamed = null
                }
                OutlinedTextField(
                    name, { name = it.take(40) }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    label = { Text("Name") }, singleLine = true,
                    trailingIcon = { IconButton(::done, enabled = name.isNotBlank()) { Icon(Icons.Default.Check, "Save name") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions { if (name.isNotBlank()) done() },
                )
                continue
            }
            ListItem(
                { Text(s.name) }, Modifier.selectable(s.id == sys.id, role = Role.RadioButton) { onSwitch(s.id) },
                supportingContent = { Text(if (s.name == distroName(s.distro)) s.user else "${distroName(s.distro)} · ${s.user}") },
                leadingContent = { RadioButton(s.id == sys.id, null) },
                trailingContent = {
                    Row {
                        IconButton({ openFiles(c, s.id) }, enabled = s.ready) { Icon(FolderIcon, "Files of ${s.name}") }
                        IconButton({ name = s.name; renamed = s.id }) { Icon(Icons.Default.Edit, "Rename ${s.name}") }
                        IconButton({ doomed = s }) { Icon(Icons.Default.Delete, "Delete ${s.name}") }
                    }
                },
            )
        }
        ListItem({ Text("Add a system") }, Modifier.clickable(onClick = onAdd), leadingContent = { Icon(Icons.Default.Add, null) })
        ListItem({ Text("Use this device as another phone's screen") }, Modifier.clickable(onClick = onMirror))
    }
    doomed?.let { s ->
        AlertDialog(
            { doomed = null }, title = { Text("Delete ${s.name}?") }, text = { Text("Its files are deleted too. This cannot be undone.") },
            confirmButton = {
                TextButton({
                    doomed = null
                    scope.launch {
                        Engine.closeFiles()
                        if (s.id == sys.id) Engine.shutdown()
                        App.systems.delete(s.id)
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton({ doomed = null }) { Text("Keep") } },
        )
    }
}

@Composable
fun MirrorScreen(onBack: () -> Unit) {
    val c = LocalContext.current
    val finder = remember { PhoneFinder(c) }
    DisposableEffect(Unit) { finder.start(); onDispose { finder.stop() } }
    val phones by finder.phones.collectAsState()
    var code by rememberSaveable { mutableStateOf("") }
    Page("Mirror mode", { Back(onBack) }) {
        var known by remember { mutableStateOf(emptySet<String>()) }
        // Also after coming back, when they have just met
        var always by remember { mutableStateOf(Prefs.mirrorFirst) }
        val auto = remember { AutoConnect() }
        fun connect(p: Phone) = c.startActivity(
            Intent(c, MirrorActivity::class.java).putExtra("address", p.address).putExtra("port", p.port).putExtra("code", code).putExtra("phone", p.id),
        )
        androidx.lifecycle.compose.LifecycleResumeEffect(phones) {
            known = phones.mapNotNull { p -> p.id?.takeIf { Pairs.phone(it) != null } }.toSet()
            auto.pick(phones, known)?.let { if (always) connect(it) }
            onPauseOrDispose { }
        }
        Text("This device becomes the screen. The phone still runs everything.")
        Text("On the phone, turn on \"Tablet as the screen\" in Settings, then the Tablet switch on the log-in screen. Both need the same Wi-Fi.")
        OutlinedTextField(code, { code = it.uppercase() }, Modifier.fillMaxWidth(), label = { Text("Code from the phone") },
            supportingText = { Text("Only the first time") }, singleLine = true)
        if (phones.isEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Looking for phones")
        }
        for (p in phones) Button({ connect(p) }, Modifier.fillMaxWidth(), enabled = p.id in known || code.count { it.isLetterOrDigit() } == 8) { Text(p.name) }
        ListItem(
            { Text("Always start as a screen") },
            Modifier.toggleable(always, role = Role.Switch) { always = it; Prefs.mirrorFirst = it },
            supportingContent = { Text("Saltioid opens here and connects by itself to a phone it knows.") },
            trailingContent = { Switch(always, null) },
        )
    }
}

/** Each known phone once when it appears, so that leaving it does not bring it right back. */
class AutoConnect {
    private var seen = emptySet<String>()
    fun pick(phones: List<Phone>, known: Set<String>): Phone? {
        val new = phones.firstOrNull { it.id != null && it.id in known && it.id !in seen }
        seen = phones.mapNotNull { it.id }.toSet()
        return new
    }
}
