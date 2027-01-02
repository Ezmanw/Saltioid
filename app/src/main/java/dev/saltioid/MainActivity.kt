package dev.saltioid

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.ComposeUiFlags
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        noAutofill(window)
        setContent { SaltioidTheme { Surface(Modifier.fillMaxSize()) { Root() } } }
    }
}

/** The passwords here are those of the systems: no password manager needs to ask about them at each login. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun noAutofill(w: Window) {
    ComposeUiFlags.isSemanticAutofillEnabled = false
    w.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
}

/** In order of depth: going further slides one way, coming back the other. */
private enum class Page { Home, Install, Distro, Desktop, Android, Account, Mirror, Settings }

@Composable
fun Root() {
    val c = LocalContext.current
    val list by App.systems.list.collectAsState()
    val state by Engine.state.collectAsState()
    val ready = list.filter { it.ready }
    var page by rememberSaveable { mutableStateOf(if (Prefs.mirrorFirst) Page.Mirror else Page.Home) }
    var distro by rememberSaveable { mutableStateOf("") }
    var desktop by rememberSaveable { mutableStateOf("") }
    // What runs, or else what was looked at last. Nothing starts by itself
    var current by rememberSaveable { mutableStateOf(state.busyWith ?: Prefs.last) }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS) }

    // Of an installation that failed there is nothing left but the reason. It stays until it has been read
    val lost = (state as? State.Failed)?.takeIf { it.install }
    var seen by remember { mutableStateOf<State?>(null) }
    val first = ready.isEmpty()
    BackHandler(page != Page.Home || (!first && lost != null && lost !== seen)) {
        seen = lost
        page = when (page) {
            Page.Desktop, Page.Android -> if (first) Page.Home else Page.Distro
            Page.Account -> Page.Desktop
            else -> Page.Home
        }
    }
    val s = state
    // Screens on their way out still draw: they need what they showed last
    var installing by remember { mutableStateOf(State.Installing("", 0, "")) }
    if (s is State.Installing) installing = s
    var shown by remember { mutableStateOf<LinuxSystem?>(null) }
    (ready.find { it.id == current } ?: ready.lastOrNull())?.let { shown = it }

    val at = when {
        s is State.Installing -> Page.Install
        page == Page.Home && (first || (lost != null && lost !== seen)) -> Page.Distro
        else -> page
    }
    AnimatedContent(at, label = "page", transitionSpec = {
        val way = if (targetState > initialState) 1 else -1
        val move = spring<androidx.compose.ui.unit.IntOffset>(0.85f, Spring.StiffnessMediumLow)
        (slideInHorizontally(move) { way * it / 4 } + fadeIn()) togetherWith (slideOutHorizontally(move) { -way * it / 4 } + fadeOut())
    }) { p ->
        when (p) {
            Page.Install -> InstallScreen(installing, if (list.find { it.id == installing.id }?.distro == ANDROID) ANDROID_STAGES else STAGES)
            Page.Mirror -> MirrorScreen { page = Page.Home }
            Page.Settings -> SettingsScreen { page = Page.Home }
            Page.Distro -> WelcomeScreen(first, (s as? State.Failed)?.why, { seen = lost; page = Page.Home }, { page = Page.Mirror }) { distro = it.id; page = if (it.id == ANDROID) Page.Android else Page.Desktop }
            Page.Desktop -> DISTROS.find { it.id == distro }?.let { d ->
                DesktopScreen(d, { page = if (first) Page.Home else Page.Distro }) { desktop = it.id; page = Page.Account }
            }
            Page.Android -> AndroidScreen({ page = if (first) Page.Home else Page.Distro }) { gb, root, mobileData ->
                val n = App.systems.create(DISTROS.first { it.id == ANDROID }, ANDROID, "", gb, root)
                current = n.id
                page = Page.Home
                Engine.install(c.applicationContext, n, "", gb, mobileData)
            }
            Page.Account -> AccountScreen({ page = Page.Desktop }) { user, password, gb ->
                val n = App.systems.create(DISTROS.first { it.id == distro }, desktop, user, gb)
                current = n.id
                page = Page.Home
                Engine.install(c.applicationContext, n, password)
            }
            Page.Home -> shown?.let { sys ->
                LoginScreen(sys, ready, s, { current = it; Prefs.last = it }, { page = Page.Distro }, { page = Page.Mirror }, { page = Page.Settings })
            }
        }
    }
}

fun Context.boot(sys: LinuxSystem) {
    Prefs.last = sys.id
    (this as? Activity)?.androidEdges()?.let { Engine.edges = it }
    Engine.boot(applicationContext, sys.id, if (sys.distro == ANDROID) androidMode() else linuxMode())
}

/** Title, back or another button, and a scrolling column that stays narrow on tablets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Page(title: String, nav: @Composable () -> Unit = {}, action: @Composable () -> Unit = {}, bottom: (@Composable ColumnScope.() -> Unit)? = null, body: @Composable ColumnScope.() -> Unit) {
    val bar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        Modifier.nestedScroll(bar.nestedScrollConnection),
        topBar = { LargeTopAppBar({ Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = nav, actions = { action() }, scrollBehavior = bar) },
        // bottom: the next step, always within the thumb's reach
        bottomBar = {
            if (bottom != null) Surface(color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(16.dp), Alignment.Center) {
                    Column(Modifier.widthIn(max = 560.dp), Arrangement.spacedBy(8.dp), content = bottom)
                }
            }
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).then(if (bottom == null) Modifier.imePadding() else Modifier).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(), Arrangement.spacedBy(12.dp), content = body)
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun Back(on: () -> Unit) = FilledTonalIconButton(on, Modifier.padding(start = 8.dp, end = 12.dp).size(48.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }

private fun Context.copyDetails() = getSystemService(ClipboardManager::class.java)
    .setPrimaryClip(ClipData.newPlainText("Saltioid", Engine.logs.value.joinToString("\n")))

@Composable
private fun Problem(why: String, retry: (() -> Unit)? = null) {
    val c = LocalContext.current
    val (title, advice) = explain(why)
    val col = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth().appear(0), colors = CardDefaults.cardColors(col.errorContainer, col.onErrorContainer), shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, null)
                Text(title, style = MaterialTheme.typography.titleLarge)
            }
            Text(advice)
            Text(why, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (retry != null) Button(retry, colors = ButtonDefaults.buttonColors(col.error, col.onError)) { Text("Try again") }
                TextButton({ c.copyDetails() }, colors = ButtonDefaults.textButtonColors(contentColor = col.onErrorContainer)) { Text("Copy details") }
            }
        }
    }
}

@Composable
fun WelcomeScreen(first: Boolean, failed: String?, onBack: () -> Unit, onMirror: () -> Unit, onPick: (Distro) -> Unit) {
    var all by rememberSaveable { mutableStateOf(false) }
    Page(if (first) "Welcome to Saltioid" else "Add a system", { if (!first) Back(onBack) }) {
        if (failed != null) Problem(failed)
        Text("Which system would you like to use?", Modifier.appear(0), style = MaterialTheme.typography.titleLarge)
        @Composable
        fun one(d: Distro, i: Int) = Choice(d.name, d.about, Modifier.appear(i), if (d.fresh) "New" else null, { Badge(d.id, 56.dp) }) { onPick(d) }
        DISTROS.filter { it.group == POPULAR }.forEachIndexed { i, d -> one(d, i + 1) }
        if (!all) BigButton("Show ${DISTROS.count { it.group != POPULAR }} more", { all = true }, Modifier.appear(8), icon = Icons.Default.KeyboardArrowDown, tonal = true)
        else DISTROS.filter { it.group != POPULAR }.groupBy { it.group }.entries.fold(0) { n, (group, some) ->
            Text(group, Modifier.padding(top = 12.dp).appear(n), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            some.forEachIndexed { i, d -> one(d, n + i + 1) }
            n + some.size + 1
        }
        if (first) Choice("Be a screen", "Use this device as another phone's screen", Modifier.appear(9), sign = { Sign(Pics.Tablet) }, onClick = onMirror)
    }
}

@Composable
private fun Sign(icon: androidx.compose.ui.graphics.vector.ImageVector) =
    Surface(Modifier.size(56.dp), CircleShape, MaterialTheme.colorScheme.tertiaryContainer) { Icon(icon, null, Modifier.padding(16.dp)) }

@Composable
fun DesktopScreen(distro: Distro, onBack: () -> Unit, onPick: (Desktop) -> Unit) {
    Page(distro.name, { Back(onBack) }, { Badge(distro.id, 44.dp, Modifier.padding(end = 12.dp)) }) {
        Text("Which Desktop would you like to use?", Modifier.appear(0), style = MaterialTheme.typography.titleLarge)
        Text("You can add others later.", Modifier.appear(0), color = MaterialTheme.colorScheme.onSurfaceVariant)
        distro.choices.forEachIndexed { i, d -> Choice(d.name, d.about, Modifier.appear(i + 1), sign = { DesktopSign(d.id) }) { onPick(d) } }
    }
}

@Composable
private fun Password(value: String, label: String, last: Boolean, error: Boolean = false, onDone: () -> Unit = {}, on: (String) -> Unit) {
    var see by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, on, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, isError = error, shape = MaterialTheme.shapes.medium,
        leadingIcon = { Icon(Icons.Default.Lock, null) },
        trailingIcon = { if (value.isNotEmpty()) IconButton({ see = !see }) { Icon(Pics.Eye, if (see) "Hide" else "Show", tint = if (see) MaterialTheme.colorScheme.primary else LocalContentColor.current) } },
        visualTransformation = if (see) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (last) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
    )
}

@Composable
fun AccountScreen(onBack: () -> Unit, onDone: (String, String, Int) -> Unit) {
    var user by rememberSaveable { mutableStateOf("user") }
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var gb by rememberSaveable { mutableIntStateOf(32) }
    val userOk = Regex("[a-z][a-z0-9_-]{0,30}").matches(user) && user != "root"
    val ok = userOk && p1.isNotEmpty() && p1 == p2
    Page("Set a password", { Back(onBack) }, bottom = {
        BigButton("Install", { onDone(user, p1, gb) }, enabled = ok, icon = Icons.Default.Check)
        Centered("Downloads up to 2 GB. Wi-Fi is a good idea.")
    }) {
        Text("You log in with it, and Linux asks for it before installing things.", Modifier.appear(0))
        OutlinedTextField(
            user, { user = it }, Modifier.fillMaxWidth().appear(1), label = { Text("User name") }, singleLine = true, isError = !userOk, shape = MaterialTheme.shapes.medium,
            leadingIcon = { Icon(Icons.Default.Person, null) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            supportingText = if (userOk) null else ({ Text("Lower-case letters and digits, starting with a letter") }),
        )
        Password(p1, "Password", false) { p1 = it }
        Password(p2, "Password again", true, p2.isNotEmpty() && !p1.startsWith(p2), { if (ok) onDone(user, p1, gb) }) { p2 = it }
        Text("Room for Linux, at most", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            val sizes = listOf(16, 32, 64, 128)
            sizes.forEachIndexed { i, n -> SegmentedButton(gb == n, { gb = n }, SegmentedButtonDefaults.itemShape(i, sizes.size), Modifier.heightIn(min = 52.dp)) { Text("$n GB") } }
        }
        Text("Only what Linux uses is taken from this device.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** What an Android needs to know: it asks for the rest itself. */
@Composable
fun AndroidScreen(onBack: () -> Unit, onDone: (Int, Boolean, Boolean) -> Unit) {
    var gb by rememberSaveable { mutableIntStateOf(32) }
    var root by rememberSaveable { mutableStateOf(false) }
    var mobile by rememberSaveable { mutableStateOf(false) }
    val image = remember { runCatching { AndroidImage(App.app) }.getOrNull() }
    val here = image?.installed == true
    Page("Android 17", { Back(onBack) }, { Badge(ANDROID, 44.dp, Modifier.padding(end = 12.dp)) }, bottom = {
        BigButton("Install", { onDone(gb, root, mobile) }, icon = Icons.Default.Check)
        Centered(if (here) "Nothing to download: it is on this device already." else "Downloads about 660 MB once.")
    }) {
        Text("LineageOS 24, a whole Android of its own: other apps, other accounts, other settings. Nothing in it can see this device's.", Modifier.appear(0))
        Text("Room for it, at most", Modifier.padding(top = 8.dp).appear(1), style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().appear(1)) {
            val sizes = listOf(16, 32, 64, 128)
            sizes.forEachIndexed { i, n -> SegmentedButton(gb == n, { gb = n }, SegmentedButtonDefaults.itemShape(i, sizes.size), Modifier.heightIn(min = 52.dp)) { Text("$n GB") } }
        }
        Text("Only what it uses is taken from this device, and about 3 GB for Android itself.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Section("Options", 2) {
            Toggle("Root", "With Magisk. Only inside this Android, never on your device.", Icons.Default.Lock, root) { root = it }
            if (!here) Toggle("Download on mobile data", "Otherwise only on Wi-Fi", Icons.Default.Warning, mobile) { mobile = it }
        }
        Text("The image comes from Kernarium's Andarium project on GitHub. Google services can be added once it runs, in the form of microG. 32-bit apps do not run.", Modifier.appear(3), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

val ANDROID_STAGES = listOf(0 to "Find the newest", 2 to "Download", 70 to "Check it", 72 to "Unpack", 92 to "Make its disk")

/** The parts of an installation and the percentage each begins at, as in guest/install.sh. */
val STAGES = listOf(0 to "Prepare the disk", 4 to "Download", 26 to "Unpack", 30 to "Install the desktop", 92 to "Create your account", 95 to "Finish")

@Composable
private fun since(start: Long): Int {
    var now by remember(start) { mutableLongStateOf(System.nanoTime()) }
    LaunchedEffect(start) { while (true) { delay(500); now = System.nanoTime() } }
    return ((now - start) / 1_000_000_000).toInt().coerceAtLeast(0)
}

@Composable
fun InstallScreen(s: State.Installing, stages: List<Pair<Int, String>> = STAGES) {
    val logs by Engine.logs.collectAsState()
    val start = rememberSaveable { System.nanoTime() }
    Page("Installing") {
        Ring(s.percent / 100f, Modifier.align(Alignment.CenterHorizontally).padding(8.dp).size(240.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${s.percent}%", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
                val m = since(start) / 60
                Text(if (m == 0) "just started" else "$m min so far", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Centered(s.text, Modifier.heightIn(min = 40.dp))
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(20.dp), Arrangement.spacedBy(14.dp)) {
                val now = stages.indexOfLast { s.percent >= it.first }
                stages.forEachIndexed { i, (_, name) -> Stage(name, i < now || s.percent == 100, i == now && s.percent < 100) }
            }
        }
        Centered("You can leave the app. It goes on installing.")
        Logs(logs)
    }
}

@Composable
private fun Stage(name: String, done: Boolean, now: Boolean) = Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.size(26.dp), Alignment.Center) {
        AnimatedContent(if (done) 2 else if (now) 1 else 0, label = "stage", transitionSpec = { (scaleIn(spring(Spring.DampingRatioMediumBouncy)) + fadeIn()) togetherWith fadeOut() }) {
            when (it) {
                2 -> Surface(Modifier.size(26.dp), CircleShape, c.primary) { Icon(Icons.Default.Check, "Done", Modifier.padding(4.dp), c.onPrimary) }
                1 -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                else -> Box(Modifier.size(12.dp).background(c.outlineVariant, CircleShape))
            }
        }
    }
    Text(name, style = MaterialTheme.typography.titleMedium, color = if (done || now) c.onSurface else c.onSurfaceVariant, fontWeight = if (now) FontWeight.Bold else null)
}

@Composable
private fun Logs(lines: List<String>) {
    var open by rememberSaveable { mutableStateOf(false) }
    val c = LocalContext.current
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row {
            TextButton({ open = !open }) { Text(if (open) "Hide details" else "Show details") }
            if (open) TextButton({ c.copyDetails() }) { Text("Copy details") }
        }
        if (open) Text(lines.takeLast(80).joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

/** Android 12+ kills apps with many processes; a desktop has far more than its 32. */
@Composable
private fun ProcessLimitHint() {
    val c = LocalContext.current
    val limited = remember {
        runCatching { Settings.Global.getString(c.contentResolver, "settings_enable_monitor_phantom_procs") != "false" }.getOrDefault(true)
    }
    var hidden by rememberSaveable { mutableStateOf(false) }
    AnimatedVisibility(limited && !hidden) {
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.tertiaryContainer), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(20.dp), Arrangement.spacedBy(8.dp)) {
                Text("If Linux closes by itself", style = MaterialTheme.typography.titleMedium)
                Text("Android stops apps that run many programs. In Developer options, turn on \"Disable child process restrictions\".")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ runCatching { c.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) } }) { Text("Developer options") }
                    TextButton({ hidden = true }) { Text("Hide") }
                }
            }
        }
    }
}

/** How far a start is, going by how long the last one took: never quite there before it is. */
fun startPart(seconds: Float, last: Float): Float = if (last <= 0) 0f else (seconds / last).let { if (it < 0.9f) it else 1 - 0.1f / (1 + (it - 0.9f) * 10) }

@Composable
private fun Hero(sys: LinuxSystem, state: State, all: List<LinuxSystem>, start: () -> Unit, stop: () -> Unit) {
    val c = MaterialTheme.colorScheme
    if (state is State.Failed && state.id == sys.id) return Problem(state.why, start)
    val mine = state.takeIf { it.busyWith == sys.id }
    // Only one at a time: another may be in the way
    val other = state.busyWith?.takeIf { it != sys.id }?.let { id -> all.find { it.id == id }?.name ?: "Another system" }
    val kind = if (sys.distro == ANDROID) "Android" else "Linux"
    val doing by Engine.doing.collectAsState()
    Card(Modifier.fillMaxWidth().animateContentSize(spring(0.8f, Spring.StiffnessMediumLow)), colors = CardDefaults.cardColors(c.primaryContainer, c.onPrimaryContainer), shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Badge(sys.distro, 72.dp, busy = mine is State.Starting || mine is State.Stopping)
                Column(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) {
                    Text(sys.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    AnimatedContent(status(state, sys.id), label = "status") {
                        if (it == "Ready") Pill(it, c.primary, c.onPrimary) else Pill(it, c.surface, c.onSurface)
                    }
                }
            }
            if (mine is State.Starting) {
                val last = remember(sys.id) { runCatching { Prefs.startTime(sys.id) }.getOrDefault(0) / 1000f }
                val sec = since(Engine.startedAt)
                if (last > 0) {
                    val p by animateFloatAsState(startPart(sec.toFloat(), last), spring(1f, Spring.StiffnessVeryLow), label = "start")
                    LinearProgressIndicator({ p }, Modifier.fillMaxWidth().height(10.dp))
                } else LinearProgressIndicator(Modifier.fillMaxWidth().height(10.dp))
                val left = (last - sec).toInt()
                Text(
                    doing.ifEmpty { "Starting $kind" } + if (left > 2) " · about $left s" else if (last == 0f) " · $sec s" else "",
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (mine is State.Stopping) LinearProgressIndicator(Modifier.fillMaxWidth().height(10.dp))
            if (mine is State.Starting || mine is State.Ready) BigButton(if (mine is State.Ready) "Shut down" else "Stop", stop, icon = Pics.Power, tonal = mine is State.Ready, plain = true)
            if (mine == null && state !is State.Installing) {
                if (other != null) Text("$other is running. One system runs at a time.", style = MaterialTheme.typography.bodyMedium)
                BigButton(if (other != null) "Stop it and start this" else "Start $kind", start, icon = Icons.Default.PlayArrow)
            }
        }
    }
}

fun status(state: State, id: String) = when (state.takeIf { it.busyWith == id }) {
    is State.Starting -> "Starting"
    is State.Ready -> "Ready"
    is State.Stopping -> "Shutting down"
    else -> "Off"
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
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
    val wanted = sys.desktop.takeIf { it != "terminal" }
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
            Engine.size(c.linuxMode())
            Native.refresh(c.linuxHz())
            val before = Native.frames()
            error = Engine.login(sys.user, password, session.id, (c as? Activity)?.panel().orEmpty())
            busy = false
            if (error == null) {
                password = ""
                c.startActivity(Intent(c, DesktopActivity::class.java).putExtra("name", session.name).putExtra("distro", sys.distro).putExtra("frames", before))
            }
        }
    }
    Page(
        if (sys.distro == ANDROID) "Android" else "Hello, ${sys.user}",
        { FilledTonalIconButton({ sheet = true }, Modifier.padding(start = 8.dp, end = 12.dp).size(48.dp)) { Icon(Icons.Default.Add, "Systems") } },
        { FilledTonalIconButton(onSettings, Modifier.padding(end = 8.dp).size(48.dp)) { Icon(Icons.Default.Settings, "Settings") } },
    ) {
        if (all.size > 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            for (s in all) FilterChip(
                s.id == sys.id, { onSwitch(s.id) }, { Text(s.name, style = MaterialTheme.typography.titleSmall) }, Modifier.height(52.dp),
                leadingIcon = { Badge(s.distro, 32.dp) }, shape = CircleShape,
            )
        }
        Hero(sys, state, all, { c.boot(sys) }) { Engine.stop(c.applicationContext) }
        if (sys.distro == ANDROID) AndroidPart(sys, ready != null, (state as? State.Starting)?.id == sys.id) else AnimatedVisibility(ready != null, enter = expandVertically(spring(0.8f, Spring.StiffnessMediumLow)) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Open", style = MaterialTheme.typography.titleMedium)
                FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
                    for (x in sessions) FilterChip(
                        x.id == session.id, { picked = x.id }, { Text(x.name, style = MaterialTheme.typography.titleSmall) }, Modifier.height(48.dp), shape = MaterialTheme.shapes.medium,
                        leadingIcon = { Icon(if (x.id == session.id) Icons.Default.Check else if (x.id == "terminal") Pics.Terminal else Pics.Monitor, null, Modifier.size(20.dp)) },
                    )
                }
            }
        }
        if (sys.distro != ANDROID) Password(password, "Password", true, error != null, ::login) { password = it; error = null }
        AnimatedVisibility(error != null) { Text(error.orEmpty(), color = MaterialTheme.colorScheme.error) }
        if (sys.distro != ANDROID) BigButton(if (busy) "Logging in" else "Log in", ::login, enabled = ready != null && !busy && password.isNotEmpty(), busy = busy, icon = Icons.AutoMirrored.Filled.ArrowForward)
        AnimatedVisibility(busy) { Centered("The first log-in can take a few minutes.") }
        AddingCard(sys, ready != null)
        OutsideSwitch()
        if (tablet && ready != null) TabletSwitch()
        Tiles(
            { m -> Tile("Files", Pics.Folder, m) { openFiles(c, sys.id) } },
            if (ready != null && sys.distro != ANDROID) ({ m -> AddDesktopTile(sys, sessions, m) }) else null,
            { m -> Tile("New system", Icons.Default.Add, m, onClick = onAdd) },
            { m -> Tile("Be a screen", Pics.Tablet, m, onClick = onMirror) },
        )
        ProcessLimitHint()
        val logs by Engine.logs.collectAsState()
        Logs(logs)
    }
    if (sheet) ModalBottomSheet({ sheet = false }) {
        SystemsSheet(sys, all, { sheet = false; onSwitch(it) }, { sheet = false; onAdd() }, { sheet = false; onMirror() })
    }
}

/** Android asks for no password: it has a lock screen of its own. */
@Composable
private fun AndroidPart(sys: LinuxSystem, ready: Boolean, starting: Boolean) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var said by remember(sys.id) { mutableStateOf<String?>(null) }
    fun work(what: String, done: String, job: () -> String?) {
        if (busy != null) return
        busy = what
        said = null
        scope.launch {
            said = withContext(Dispatchers.IO) { job() } ?: done
            busy = null
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) work("Installing the app", "The app is installed") { AndroidLink.install(c.applicationContext, u) } }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ready || starting) BigButton(if (ready) "Open Android" else "Watch it start", {
            c.startActivity(Intent(c, DesktopActivity::class.java).putExtra("name", sys.name).putExtra("distro", sys.distro).putExtra("frames", Engine.framesBefore))
        }, icon = Icons.AutoMirrored.Filled.ArrowForward, tonal = !ready)
        if (ready) {
            Tiles(
                { m -> Tile("Install an app", Icons.Default.Add, m, busy == null) { pick.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "application/zip", "application/*")) } },
                { m -> Tile("Get F-Droid", Icons.Default.ShoppingCart, m, busy == null) { work("Getting F-Droid, a store of free apps", "F-Droid is installed") { AndroidLink.installStore(c.applicationContext) } } },
                { m -> Tile("Google services", Icons.Default.AccountCircle, m, busy == null) { work("Getting microG, 110 MB. It takes the place of Google Play services", "Installed. Open microG Settings in Android to log in to Google") { AndroidLink.installGoogle(c.applicationContext) } } },
                { m -> Tile("Google Play apps", Icons.Default.PlayArrow, m, busy == null) { work("Getting Aurora Store, which has the apps from Google Play", "Aurora Store is installed") { AndroidLink.installAurora(c.applicationContext) } } },
                { m -> Tile("Speed up apps", Pics.Bolt, m, busy == null) {
                    work("Compiling the apps for this processor. It takes some minutes", "The apps are compiled") {
                        runCatching { Adb.shell("cmd package compile -m speed-profile -a; cmd package compile -m speed com.android.systemui") }.exceptionOrNull()?.message
                    }
                } },
            )
        }
        if (sys.ready) Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
            Toggle("Root", if (ready || starting) "With Magisk, only inside this Android. Counts from its next start on" else "With Magisk. Only inside this Android, never on your device.", Icons.Default.Lock, sys.root) { App.systems.setRoot(sys.id, it) }
        }
        AnimatedVisibility(busy != null || said != null) {
            Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Row(Modifier.padding(20.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                    if (busy != null) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp) else Icon(Icons.Default.Info, null)
                    Text(busy ?: said.orEmpty())
                }
            }
        }
    }
}

/** One more desktop for a system that runs. */
@Composable
private fun AddDesktopTile(sys: LinuxSystem, sessions: List<Session>, m: Modifier) {
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Tile("Add a desktop", Pics.Monitor, m, Adding.state.collectAsState().value == null) { open = true }
    if (open) AlertDialog(
        { open = false }, icon = { Icon(Pics.Monitor, null) }, title = { Text("Add a desktop") }, confirmButton = {}, dismissButton = { TextButton({ open = false }) { Text("Close") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                val more = missing(sys, sessions)
                if (more.isEmpty()) Text("It has all there are for it.")
                for (d in more) Choice(d.name, d.about, sign = { DesktopSign(d.id) }) { open = false; scope.launch { Adding.start(sys, d) } }
            }
        },
    )
}

/** The desktops a system could have and does not; a session's name begins like its desktop's. */
fun missing(sys: LinuxSystem, sessions: List<Session>): List<Desktop> = DISTROS.find { it.id == sys.distro }?.choices.orEmpty().filter { d ->
    d.id != "terminal" && sessions.none { it.id == d.id || (it.id.startsWith(d.id) && !(d.id == "plasma" && "mobile" in it.id)) }
}

@Composable
private fun AddingCard(sys: LinuxSystem, ready: Boolean) {
    val a by Adding.state.collectAsState()
    val now = a?.takeIf { it.system == sys.id } ?: return
    if (!ready) return
    val col = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth().appear(0), colors = CardDefaults.cardColors(if (now.failed) col.errorContainer else col.tertiaryContainer), shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(10.dp)) {
            Text(if (now.failed) "${now.desktop} could not be added" else "Adding ${now.desktop}", style = MaterialTheme.typography.titleMedium)
            if (!now.failed) LinearProgressIndicator({ now.percent / 100f }, Modifier.fillMaxWidth().height(10.dp))
            Text(now.text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (now.failed) TextButton({ Adding.state.value = null }) { Text("Close") }
        }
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
        Card(Modifier.fillMaxWidth().appear(0), shape = MaterialTheme.shapes.large) {
            Toggle("Show on ${it.name}", "This screen becomes the touchpad", Pics.Monitor, wanted ?: Outside.isMonitor(it)) { on -> Outside.wanted.value = on }
        }
    }
}

/** Only here when Settings says so. */
@Composable
private fun TabletSwitch() {
    val c = LocalContext.current
    val code by MirrorHost.code.collectAsState()
    val client by MirrorHost.client.collectAsState()
    val slow by MirrorHost.slow.collectAsState()
    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Toggle("Tablet", if (client != null) (if (slow) "Connected, but on slow 2.4 GHz Wi-Fi. 5 GHz lags far less" else "Connected") else code?.let { "Code $it" } ?: "Show Linux on it", Pics.Tablet, code != null) {
            if (it) MirrorHost.start(c.applicationContext) else MirrorHost.stop()
        }
        if (remember { Direct.possible(c) }) {
            var direct by remember { mutableStateOf(Direct.on && Direct.allowed(c)) }
            val how by Direct.state.collectAsState()
            fun set(on: Boolean) { direct = on; MirrorHost.direct(c.applicationContext, on) }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { set(Direct.allowed(c)) }
            Toggle(
                "Wi-Fi Direct (experimental)",
                if (direct && how.isNotEmpty()) how else "Tablet and phone without a router. Connect once the usual way, then the tablet can do it. Normal Wi-Fi may pause meanwhile.",
                Pics.Bolt, direct,
            ) { if (it && !Direct.allowed(c)) ask.launch(Direct.permissions) else set(it) }
        }
    }
}

object Prefs {
    var context: () -> android.content.Context = { App.app } // tests have another
    private val p get() = context().getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)

    /** GB for Linux, 0: decide for me. */
    var memory: Int
        get() = p.getInt("memory", 0)
        set(v) = p.edit().putInt("memory", v).apply()

    /** The system that was looked at or started last. */
    var last: String?
        get() = p.getString("last", null)
        set(v) = p.edit().putString("last", v).apply()

    /** This device is a screen for another one: open there. */
    var mirrorFirst: Boolean
        get() = p.getBoolean("mirrorFirst", false)
        set(v) = p.edit().putBoolean("mirrorFirst", v).apply()

    /** Finished frames go to the screen without passing the CPU. */
    var keepOnGpu: Boolean
        get() = p.getBoolean("keepOnGpu", true)
        set(v) = p.edit().putBoolean("keepOnGpu", v).apply()

    /** Linux has the GPU itself, see [GpuCheck]. */
    var directGpu: Boolean
        get() = p.getBoolean("directGpu", false)
        set(v) = p.edit().putBoolean("directGpu", v).apply()

    /** How many pictures a second this device's own screen really showed, 0: not seen yet. */
    var shown: Int
        get() = p.getInt("shown", 0)
        set(v) = p.edit().putInt("shown", v).apply()

    /** Processor cores for Linux, 0: all. */
    var cores: Int
        get() = p.getInt("cores", 0)
        set(v) = p.edit().putInt("cores", v).apply()
    /** How long the last start of a system took, in ms; 0: it never did. */
    fun startTime(id: String) = p.getInt("start-$id", 0)
    fun startTime(id: String, ms: Int) = p.edit().putInt("start-$id", ms).apply()

    /** How fast the picture comes, in a corner of it. */
    var speed: Boolean
        get() = p.getBoolean("speed", false)
        set(v) = p.edit().putBoolean("speed", v).apply()

    /** What is copied on one side can be pasted on the other. */
    var clipboard: Boolean
        get() = p.getBoolean("clipboard", true)
        set(v) = p.edit().putBoolean("clipboard", v).apply()

    var microphone: Boolean
        get() = p.getBoolean("microphone", false)
        set(v) = p.edit().putBoolean("microphone", v).apply()

    /** Pictures a second at most, 0: as many as the screen can show. Up to 2.0 there was only a switch for 60. */
    var fps: Int
        get() = p.getInt("fps", if (p.getBoolean("smooth", true)) 0 else 60)
        set(v) = p.edit().putInt("fps", v).apply()

    /** A switch for a tablet on the log-in screen. */
    var tablet: Boolean
        get() = p.getBoolean("tablet", false)
        set(v) = p.edit().putBoolean("tablet", v).apply()
}

@Composable
private fun Amount(name: String, now: String, about: String, icon: androidx.compose.ui.graphics.vector.ImageVector, value: Int, range: IntRange, onChange: (Int) -> Unit, onDone: () -> Unit) =
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        }
        Text(now, Modifier.padding(start = 40.dp), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
        Slider(
            value.toFloat(), { onChange(Math.round(it)) }, Modifier.semantics { contentDescription = name },
            valueRange = range.first.toFloat()..range.last.toFloat(), steps = (range.last - range.first - 1).coerceAtLeast(0), onValueChangeFinished = onDone,
        )
        Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

/** The agent's answer to SPEED: a name and one or two numbers per line. */
fun speedRows(answer: String): List<List<String>> = answer.lines().map { it.split('\t') }.filter { it.size in 2..3 }

@Composable
fun SpeedTest(running: Boolean = Engine.running && !Engine.android, test: suspend () -> String? = { Engine.request("SPEED") }) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf<List<List<String>>?>(null) }
    Action(
        "Test the speed", when {
            busy -> "Testing, up to a minute…"
            !running -> "Start a Linux system first, not Android"
            else -> "How long Linux takes for the things programs do all the time"
        }, Pics.Bolt,
    ) {
        if (running && !busy) scope.launch {
            busy = true
            rows = speedRows(test().orEmpty())
            busy = false
            Engine.log("Speed: ${rows.orEmpty().joinToString("; ") { it.joinToString(" ") }}")
        }
    }
    val r = rows ?: return
    AlertDialog(
        { rows = null }, icon = { Icon(Pics.Bolt, null) }, title = { Text("Speed") }, confirmButton = { TextButton({ rows = null }) { Text("Close") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                if (r.isEmpty()) Text("Linux did not answer.")
                val (times, gains) = r.partition { it.size == 3 }
                if (times.isNotEmpty()) SpeedRow("Millionths of a second", "before", "now")
                for (t in times) SpeedRow(t[0], t[1], t[2])
                if (gains.isNotEmpty()) SpeedRow("Work done by four at once", "", "× one")
                for (g in gains) SpeedRow(g[0], "", g[1])
            }
        },
    )
}

/** A step of gpu_check: whether it went well, what it was, and more about it. */
fun gpuSteps(said: String): List<Triple<Boolean, String, String>> =
    said.lines().map { it.split('\t') }.filter { it.size >= 2 && it[0] in setOf("ok", "no") }.map { Triple(it[0] == "ok", it[1], it.getOrElse(2) { "" }) }

private suspend fun runGpuCheck(c: Context): String = withContext(Dispatchers.IO) {
    runCatching {
        val p = ProcessBuilder("${c.applicationInfo.nativeLibraryDir}/libgpucheck.so").redirectErrorStream(true).start()
        p.outputStream.close()
        val said = p.inputStream.bufferedReader().readText()
        val end = p.waitFor()
        if (end == 0) said else "$said\nno\tThe check\tended with $end"
    }.getOrElse { "no\tThe check\t${it.message}" }
}

/** The phone's part, and then, when a Linux runs that may have the GPU, whether it can really draw with it. */
private suspend fun checkGpu(c: Context): String {
    val phone = runGpuCheck(c)
    if (!Prefs.directGpu || !Engine.running || Engine.android) return phone
    val linux = Engine.request("GPUTEST") ?: "no\tLinux\tdoes not answer"
    return phone + "\n" + linux.lines().joinToString("\n") { if (it.startsWith("ok\t") || it.startsWith("no\t")) it.replaceFirst("\t", "\tIn Linux: ") else it }
}

/** What it takes to give Linux the GPU without anything in between. */
@Composable
fun GpuCheck(test: (suspend () -> String)? = null) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var steps by remember { mutableStateOf<List<Triple<Boolean, String, String>>?>(null) }
    Action("Check direct GPU access", if (busy) "Checking…" else "Whether Linux could use this device's GPU directly, which would be faster. Changes nothing.", Pics.Bolt) {
        if (!busy) scope.launch {
            busy = true
            val said = test?.invoke() ?: checkGpu(c)
            said.lines().filter { it.isNotBlank() }.forEach { Engine.log("direct GPU: ${it.replace('\t', ' ')}") }
            steps = gpuSteps(said)
            busy = false
        }
    }
    val r = steps ?: return
    AlertDialog(
        { steps = null }, icon = { Icon(Pics.Bolt, null) }, title = { Text(if (r.isNotEmpty() && r.all { it.first }) "All of it works" else "Not all of it works") },
        confirmButton = { TextButton({ steps = null }) { Text("Close") } }, dismissButton = { TextButton({ c.copyDetails() }) { Text("Copy details") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
                for ((ok, what, more) in r) Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (ok) Icons.Default.Check else Icons.Default.Close, if (ok) "Works" else "Does not work", tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    Column {
                        Text(what)
                        if (more.isNotEmpty()) Text(more, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
    )
}

@Composable
private fun SpeedRow(name: String, a: String, b: String) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
    Text(name, Modifier.weight(1f))
    Text(a, Modifier.width(64.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
    Text(b, Modifier.width(64.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
}

@Composable
fun SettingsScreen(initial: Boolean = Prefs.tablet, save: (Boolean) -> Unit = { Prefs.tablet = it }, onBack: () -> Unit) {
    var tablet by remember { mutableStateOf(initial) }
    val c = LocalContext.current
    Page("Settings", { Back(onBack) }) {
        Section("Screens", 0) {
            Toggle("Tablet as the screen", "Adds a switch to the log-in screen. Open Saltioid on the tablet and enter the code. It is only needed the first time.", Pics.Tablet, tablet) {
                tablet = it
                save(it)
                if (!it) MirrorHost.stop()
            }
            var tablets by remember { mutableIntStateOf(Pairs.tablets().size) }
            if (tablets > 0) Action("Forget tablets", "$tablets can connect without the code", Icons.Default.Delete) { Pairs.forgetTablets(); tablets = 0 }
        }
        Section("Performance", 1) {
            val total = remember { Engine.totalMemory(c) }
            var gb by remember { mutableIntStateOf(Prefs.memory) }
            val most = Engine.mostMemory(total)
            Amount(
                "Memory for Linux", if (gb == 0) "Automatic: %.1f GB".format(Engine.autoMemory(total) / 1024f) else "${minOf(gb, most)} GB",
                "From the next start of a system. If Android closes Saltioid or other apps, use less.", Pics.Memory,
                if (gb == 0) 1 else minOf(gb, most), 1..most, { gb = if (it < 2) 0 else it }, // the leftmost place is automatic
            ) { Prefs.memory = gb }
            val all = Engine.allCores()
            var cores by remember { mutableIntStateOf(Prefs.cores.let { if (it == 0) all else minOf(it, all) }) }
            if (all > 1) Amount(
                "Processor cores for Linux", if (cores == all) "All $all" else "$cores of $all", "From the next start of a system. Fewer keep the phone cooler.", Pics.Bolt,
                cores, 1..all, { cores = it },
            ) { Prefs.cores = if (cores == all) 0 else cores }
            val screen = remember { runCatching { c.display!!.supportedModes.maxOf { it.refreshRate }.let(Math::round) }.getOrDefault(60) }
            val rates = remember { frameRates(screen) }
            var fps by remember { mutableIntStateOf(rates.indexOf(Prefs.fps).coerceAtLeast(0)) }
            if (rates.size > 2) Amount(
                "Frames per second", if (fps == 0) "Automatic: ${allowed(screen, Prefs.shown)} here" else "${rates[fps]}", "Automatic is as many as the screen can show; a tablet or monitor says so itself. Fewer keep the phone cooler.", Pics.Monitor,
                fps, 0..rates.lastIndex, { fps = it },
            ) {
                Prefs.fps = rates[fps]
                if (Engine.running && !Engine.android) Native.refresh(c.linuxHz())
            }
            var gpu by remember { mutableStateOf(Prefs.keepOnGpu) }
            Toggle("Keep frames on the GPU", "Faster. From the next start of a system. Turn it off if the picture looks wrong.", Pics.Monitor, gpu) {
                gpu = it
                Prefs.keepOnGpu = it
                if (it) Engine.retryGpu(c)
            }
            var direct by remember { mutableStateOf(Prefs.directGpu) }
            if (remember { java.io.File("/dev/kgsl-3d0").exists() }) Toggle(
                "Direct GPU access (experimental)", "Linux may use the GPU itself. From its next start. So far only the check under Help does, so nothing is faster yet.", Pics.Bolt, direct,
            ) { direct = it; Prefs.directGpu = it }
        }
        Section("Shared with this device", 2) {
            var clip by remember { mutableStateOf(Prefs.clipboard) }
            Toggle("Clipboard", "Copy here, paste there, and the other way round", Pics.Copy, clip) { clip = it; Prefs.clipboard = it }
            var mic by remember { mutableStateOf(Prefs.microphone) }
            fun mic(on: Boolean) { mic = on; Prefs.microphone = on; if (Engine.running) Native.microphone(on) }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mic(it) }
            Toggle("Microphone", "Only open while something in the system records", Pics.Mic, mic) {
                if (it && c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.RECORD_AUDIO) else mic(it)
            }
        }
        Section("Help", 3) {
            Line("Keyboard", "Tap the desktop with four fingers at once to type, here or on a tablet", Icons.Default.Edit)
            Action("Developer options", "\"Disable child process restrictions\" keeps Android from closing Linux", Icons.Default.Build) {
                runCatching { c.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            }
            var speed by remember { mutableStateOf(Prefs.speed) }
            Toggle("Show speed", "Small numbers on top of the desktop. If something lags, a screenshot of them says why.", Pics.Bolt, speed) { speed = it; Prefs.speed = it }
            SpeedTest()
            GpuCheck()
            Action("Copy details", "What Linux and Saltioid said since the last start", Pics.Copy) { c.copyDetails() }
            val version = remember { runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() }
            Line("Saltioid ${version.orEmpty()}", "Runs on Chlorioid", Icons.Default.Info)
        }
    }
}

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
    val state by Engine.state.collectAsState()
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp), Arrangement.spacedBy(10.dp)) {
        for (s in all) {
            if (s.id == renamed) {
                fun done() {
                    onRename(s.id, name)
                    renamed = null
                }
                OutlinedTextField(
                    name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, shape = MaterialTheme.shapes.medium,
                    trailingIcon = { IconButton(::done, enabled = name.isNotBlank()) { Icon(Icons.Default.Check, "Save name") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions { if (name.isNotBlank()) done() },
                )
                continue
            }
            val on = s.id == sys.id
            val col = MaterialTheme.colorScheme
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(if (on) col.primaryContainer else col.surfaceContainerHighest), shape = MaterialTheme.shapes.large) {
                Row(Modifier.selectable(on, role = Role.RadioButton) { onSwitch(s.id) }.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    Badge(s.distro, 48.dp)
                    Column(Modifier.weight(1f)) {
                        Text(s.name, style = MaterialTheme.typography.titleMedium)
                        if (state.busyWith == s.id) Text(status(state, s.id), style = MaterialTheme.typography.labelLarge, color = col.primary)
                        Text(if (s.distro == ANDROID) (if (s.root) "LineageOS 24 with root" else "LineageOS 24") else if (s.name == distroName(s.distro)) s.user else "${distroName(s.distro)} · ${s.user}", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (state is State.Starting && state.busyWith == s.id || state is State.Ready && state.busyWith == s.id)
                        IconButton({ Engine.stop(c.applicationContext) }) { Icon(Pics.Power, "Stop ${s.name}") }
                    IconButton({ openFiles(c, s.id) }, enabled = s.ready) { Icon(Pics.Folder, "Files of ${s.name}") }
                    IconButton({ name = s.name; renamed = s.id }) { Icon(Icons.Default.Edit, "Rename ${s.name}") }
                    IconButton({ doomed = s }) { Icon(Icons.Default.Delete, "Delete ${s.name}") }
                }
            }
        }
        BigButton("Add a system", onAdd, icon = Icons.Default.Add)
        BigButton("Be another phone's screen", onMirror, icon = Pics.Tablet, tonal = true)
    }
    doomed?.let { s ->
        AlertDialog(
            { doomed = null }, icon = { Icon(Icons.Default.Delete, null) }, title = { Text("Delete ${s.name}?") }, text = { Text("Its files are deleted too. This cannot be undone.") },
            confirmButton = {
                Button({
                    doomed = null
                    scope.launch {
                        Engine.closeFiles()
                        Engine.stopAndWait(c.applicationContext, s.id)
                        App.systems.delete(s.id)
                        App.systems.tidyAndroid()
                    }
                }, colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError)) { Text("Delete") }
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
        Text("This device becomes the screen. The phone still runs everything.", style = MaterialTheme.typography.titleMedium)
        if (phones.isEmpty()) Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
            Ring(null, Modifier.size(96.dp)) { Icon(Pics.Tablet, null, tint = MaterialTheme.colorScheme.primary) }
            Column(Modifier.weight(1f)) {
                Text("Looking for phones", style = MaterialTheme.typography.titleLarge)
                Text("Both need the same Wi-Fi.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        var joining by remember { mutableStateOf<String?>(null) }
        var why by remember { mutableStateOf<String?>(null) }
        val nets = remember(known) { Direct.phones().filter { Pairs.phone(it.key) != null } }
        fun join(id: String) {
            val n = nets[id] ?: return
            joining = id
            why = null
            Direct.join(c, n) { a, w ->
                joining = null
                why = w
                if (a != null) connect(Phone(n.phone, a, n.port, id))
            }
        }
        var wanted by remember { mutableStateOf("") }
        val askDirect = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { if (Direct.allowed(c)) join(wanted) else why = "Android needs this permission for Wi-Fi Direct" }
        DisposableEffect(Unit) { onDispose { if (nets.isNotEmpty()) Direct.leave() } }
        for ((id, n) in nets) BigButton(if (joining == id) "Connecting to ${n.phone}" else "${n.phone}, directly", {
            wanted = id
            if (Direct.allowed(c)) join(id) else askDirect.launch(Direct.permissions)
        }, enabled = joining == null, icon = Pics.Bolt)
        why?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        for (p in phones) BigButton(p.name, { connect(p) }, Modifier.appear(0), enabled = p.id in known || code.count { it.isLetterOrDigit() } == 8, icon = Icons.Default.Phone)
        OutlinedTextField(code, { code = it.uppercase() }, Modifier.fillMaxWidth(), label = { Text("Code from the phone") },
            supportingText = { Text("Only the first time") }, singleLine = true, shape = MaterialTheme.shapes.medium, leadingIcon = { Icon(Icons.Default.Lock, null) })
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(20.dp), Arrangement.spacedBy(8.dp)) {
                Text("On the phone", style = MaterialTheme.typography.titleMedium)
                Text("1.  Open Settings and turn on \"Tablet as the screen\"")
                Text("2.  Go back and turn on Tablet")
                Text("3.  Enter the code it shows here")
            }
        }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh), shape = MaterialTheme.shapes.large) {
            Toggle("Always start as a screen", "Saltioid opens here and connects by itself to a phone it knows.", null, always) { always = it; Prefs.mirrorFirst = it }
        }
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
