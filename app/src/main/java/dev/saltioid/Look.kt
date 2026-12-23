package dev.saltioid

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun SaltioidTheme(content: @Composable () -> Unit) {
    val c = LocalContext.current
    val dark = isSystemInDarkTheme()
    MaterialTheme(
        if (dark) dynamicDarkColorScheme(c) else dynamicLightColorScheme(c),
        Shapes(RoundedCornerShape(12.dp), RoundedCornerShape(16.dp), RoundedCornerShape(24.dp), RoundedCornerShape(28.dp), RoundedCornerShape(36.dp)),
        content = content,
    )
}

// ---- icons the small Material set does not have ----

object Pics {
    private fun pic(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black)).build()

    val Folder = pic("folder", "M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z")
    val Terminal = pic("terminal", "M20 4H4c-1.11 0-2 .9-2 2v12c0 1.1.89 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.89-2-2-2zm0 14H4V8h16v10zm-2-1h-6v-2h6v2zM7.5 17l-1.41-1.41L8.67 13l-2.59-2.59L7.5 9l4 4-4 4z")
    val Tablet = pic("tablet", "M18 0H6C4.34 0 3 1.34 3 3v18c0 1.66 1.34 3 3 3h12c1.66 0 3-1.34 3-3V3c0-1.66-1.34-3-3-3zm-4 22h-4v-1h4v1zm5.25-3H4.75V3h14.5v16z")
    val Monitor = pic("monitor", "M21 2H3c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h7v2H8v2h8v-2h-2v-2h7c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H3V4h18v12z")
    val Memory = pic("memory", "M15 9H9v6h6V9zm-2 4h-2v-2h2v2zm8-2V9h-2V7c0-1.1-.9-2-2-2h-2V3h-2v2h-2V3H9v2H7c-1.1 0-2 .9-2 2v2H3v2h2v2H3v2h2v2c0 1.1.9 2 2 2h2v2h2v-2h2v2h2v-2h2c1.1 0 2-.9 2-2v-2h2v-2h-2v-2h2zm-4 6H7V7h10v10z")
    val Bolt = pic("bolt", "M11 21h-1l1-7H7.5c-.58 0-.57-.32-.38-.66.19-.34.05-.08.07-.12C8.48 10.94 10.42 7.54 13 3h1l-1 7h3.5c.49 0 .56.33.47.51l-.07.15C12.96 17.55 11 21 11 21z")
    val Power = pic("power", "M13 3h-2v10h2V3zm4.83 2.17l-1.42 1.42C17.99 7.86 19 9.81 19 12c0 3.87-3.13 7-7 7s-7-3.13-7-7c0-2.19 1.01-4.14 2.58-5.42L6.17 5.17C4.23 6.82 3 9.26 3 12c0 4.97 4.03 9 9 9s9-4.03 9-9c0-2.74-1.23-5.18-3.17-6.83z")
    val Mic = pic("mic", "M12 14c1.66 0 3-1.34 3-3V5c0-1.66-1.34-3-3-3S9 3.34 9 5v6c0 1.66 1.34 3 3 3zm5-3c0 2.76-2.24 5-5 5s-5-2.24-5-5H5c0 3.53 2.61 6.43 6 6.92V21h2v-3.08c3.39-.49 6-3.39 6-6.92h-2z")
    val Eye = pic("eye", "M12 4.5C7 4.5 2.73 7.61 1 12c1.73 4.39 6 7.5 11 7.5s9.27-3.11 11-7.5c-1.73-4.39-6-7.5-11-7.5zM12 17c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5zm0-8c-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3-1.34-3-3-3z")
    val Copy = pic("copy", "M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z")
}

// ---- motion ----

/** Gives way under the finger. */
@Composable
fun Modifier.bouncy(source: InteractionSource, to: Float = 0.96f): Modifier {
    val down by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) to else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), label = "press")
    return graphicsLayer { scaleX = s; scaleY = s }
}

/** Slides up into place, each a little after the one above it. */
@Composable
fun Modifier.appear(order: Int): Modifier {
    val a = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(35L * order.coerceAtMost(12))
        a.animateTo(1f, spring(0.75f, Spring.StiffnessMediumLow))
    }
    return graphicsLayer {
        alpha = a.value.coerceIn(0f, 1f)
        translationY = (1 - a.value) * 36.dp.toPx()
    }
}

// ---- pieces ----

private fun cookie(size: Size, lobes: Int, turn: Float, depth: Float = 0.075f) = Path().apply {
    val r = size.minDimension / 2 / (1 + depth)
    for (i in 0 until 180) {
        val t = 2 * PI * i / 180
        val q = r * (1 + depth * cos(lobes * t)).toFloat()
        val a = t + turn
        val x = size.width / 2 + q * cos(a).toFloat()
        val y = size.height / 2 + q * sin(a).toFloat()
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

/** A system's sign: its letter on a scalloped shape of its own colour. It turns while [busy]. */
@Composable
fun Badge(distro: String, size: Dp, modifier: Modifier = Modifier, busy: Boolean = false) {
    val d = DISTROS.find { it.id == distro }
    val dark = isSystemInDarkTheme()
    val back = Color.hsl(d?.hue ?: 265f, 0.55f, if (dark) 0.30f else 0.86f)
    val front = Color.hsl(d?.hue ?: 265f, 0.65f, if (dark) 0.88f else 0.24f)
    val turn = if (busy) {
        rememberInfiniteTransition(label = "badge").animateFloat(0f, 2 * PI.toFloat(), infiniteRepeatable(tween(9000, easing = LinearEasing)), label = "turn").value
    } else 0f
    Box(modifier.size(size), Alignment.Center) {
        Canvas(Modifier.size(size)) { drawPath(cookie(this.size, 6 + (d?.name?.length ?: 0) % 5, turn), back) }
        Text((d?.name ?: "S").take(1).uppercase(), color = front, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.Bold)
    }
}

/** The main thing to do on a screen: impossible to miss. Its corners tighten when pressed. */
@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, icon: ImageVector? = null, tonal: Boolean = false, plain: Boolean = false) {
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState()
    val corner by animateDpAsState(if (down) 16.dp else 32.dp, spring(0.6f, Spring.StiffnessMedium), label = "corner")
    val haptic = LocalHapticFeedback.current
    val c = MaterialTheme.colorScheme
    androidx.compose.material3.Button(
        { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onClick() }, modifier.fillMaxWidth().heightIn(min = 64.dp).bouncy(source, 0.98f), enabled,
        shape = RoundedCornerShape(corner), interactionSource = source,
        colors = if (tonal && plain) ButtonDefaults.buttonColors(c.surface, c.onSurface) else if (tonal) ButtonDefaults.buttonColors(c.secondaryContainer, c.onSecondaryContainer) else ButtonDefaults.buttonColors(),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(22.dp), LocalContentColor.current, 3.dp)
            Spacer(Modifier.width(12.dp))
        } else if (icon != null) {
            Icon(icon, null)
            Spacer(Modifier.width(10.dp))
        }
        AnimatedContent(text, label = "button") { Text(it, style = MaterialTheme.typography.titleMedium) }
    }
}

/** A square button with a picture, for what is needed now and then. */
@Composable
fun Tile(text: String, icon: ImageVector, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val c = MaterialTheme.colorScheme
    Surface(
        onClick, modifier.bouncy(source), enabled, MaterialTheme.shapes.large, c.surfaceContainerHigh,
        if (enabled) c.onSurface else c.onSurface.copy(alpha = 0.38f), interactionSource = source,
    ) {
        Column(Modifier.heightIn(min = 104.dp).padding(16.dp), Arrangement.SpaceBetween) {
            Surface(shape = CircleShape, color = c.secondaryContainer, contentColor = c.onSecondaryContainer) { Icon(icon, null, Modifier.padding(10.dp).size(22.dp)) }
            Spacer(Modifier.size(10.dp))
            Text(text, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
fun Tiles(vararg all: (@Composable (Modifier) -> Unit)?) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    for (row in all.filterNotNull().chunked(2)) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        for (t in row) t(Modifier.weight(1f))
    }
}

/** One of several things to pick. */
@Composable
fun Choice(name: String, about: String, modifier: Modifier = Modifier, note: String? = null, sign: @Composable () -> Unit, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val c = MaterialTheme.colorScheme
    Card(onClick, modifier.fillMaxWidth().bouncy(source), colors = CardDefaults.cardColors(c.surfaceContainerHigh), interactionSource = source, shape = MaterialTheme.shapes.large) {
        Row(Modifier.padding(16.dp).heightIn(min = 60.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            sign()
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge)
                Text(about, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            if (note != null) Pill(note)
        }
    }
}

@Composable
fun Pill(text: String, back: Color = MaterialTheme.colorScheme.tertiaryContainer, front: Color = MaterialTheme.colorScheme.onTertiaryContainer) =
    Surface(shape = CircleShape, color = back, contentColor = front) { Text(text, Modifier.padding(horizontal = 12.dp, vertical = 5.dp), style = MaterialTheme.typography.labelLarge) }

/** Settings that belong together. */
@Composable
fun Section(title: String, order: Int = 0, body: @Composable ColumnScope.() -> Unit) = Column(Modifier.appear(order)) {
    Text(title, Modifier.padding(start = 8.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh), shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(vertical = 8.dp), content = body)
    }
}

@Composable
fun Line(name: String, about: String?, icon: ImageVector?, modifier: Modifier = Modifier, end: @Composable () -> Unit = {}) =
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            if (about != null) Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        end()
    }

@Composable
fun Toggle(name: String, about: String?, icon: ImageVector?, on: Boolean, set: (Boolean) -> Unit) =
    Line(name, about, icon, Modifier.toggleable(on, role = Role.Switch, onValueChange = set)) {
        Switch(on, null, thumbContent = if (on) ({ Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }) else null)
    }

@Composable
fun Action(name: String, about: String?, icon: ImageVector?, on: () -> Unit) = Line(name, about, icon, Modifier.clickable(role = Role.Button, onClick = on))

/** How a desktop looks, in a few strokes. */
@Composable
fun DesktopSign(id: String, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val back = c.primaryContainer
    val ink = c.onPrimaryContainer
    val phone = id == "phosh" || id == "plasma-mobile"
    Box(modifier.size(64.dp, 60.dp), Alignment.Center) {
        Canvas(Modifier.size(if (phone) 32.dp else 64.dp, if (phone) 58.dp else 44.dp)) {
            val u = 1.dp.toPx()
            fun box(x: Float, y: Float, w: Float, h: Float, color: Color = ink, r: Float = 2f) =
                drawRoundRect(color, Offset(x * u, y * u), Size(w * u, h * u), CornerRadius(r * u))
            drawRoundRect(back, cornerRadius = CornerRadius(7 * u))
            val soft = ink.copy(alpha = 0.35f)
            when (id) {
                "phosh" -> {
                    box(11f, 4f, 10f, 2f)
                    for (y in 0..2) for (x in 0..2) box(6f + x * 7.5f, 13f + y * 9f, 5f, 5f, soft, 1.5f)
                    box(10f, 51f, 12f, 2f)
                }
                "plasma-mobile" -> {
                    box(4f, 4f, 24f, 9f, soft)
                    for (x in 0..3) box(5f + x * 6f, 42f, 4f, 4f, ink, 2f)
                    box(4f, 50f, 24f, 4f, soft)
                }
                "gnome" -> {
                    box(0f, 0f, 64f, 4f, soft, 0f)
                    box(14f, 9f, 36f, 21f, soft, 3f)
                    box(17f, 35f, 30f, 5f, ink, 2.5f)
                }
                "plasma" -> {
                    box(8f, 6f, 30f, 20f, soft)
                    box(27f, 13f, 28f, 17f, ink.copy(alpha = 0.6f))
                    box(3f, 36f, 58f, 5f)
                }
                "xfce" -> {
                    box(0f, 0f, 64f, 4f, ink, 0f)
                    for (y in 0..2) box(5f, 9f + y * 10, 6f, 6f, soft, 1f)
                    box(20f, 11f, 34f, 22f, soft)
                }
                "sway" -> {
                    box(3f, 3f, 28f, 38f, soft)
                    box(33f, 3f, 28f, 18f, ink.copy(alpha = 0.6f))
                    box(33f, 23f, 28f, 18f, soft)
                }
                else -> {
                    val p = Path().apply { moveTo(12 * u, 14 * u); lineTo(20 * u, 22 * u); lineTo(12 * u, 30 * u) }
                    drawPath(p, ink, style = Stroke(3.5f * u, cap = StrokeCap.Round))
                    box(25f, 29f, 16f, 3.5f)
                }
            }
        }
    }
}

/** A thick ring that fills up, the number inside. */
@Composable
fun Ring(part: Float?, modifier: Modifier = Modifier, middle: @Composable () -> Unit) {
    val c = MaterialTheme.colorScheme
    val p by animateFloatAsState(part ?: 0f, spring(1f, Spring.StiffnessVeryLow), label = "ring")
    val wave by rememberInfiniteTransition(label = "ring").animateFloat(0f, 360f, infiniteRepeatable(tween(if (part == null) 1600 else 24000, easing = LinearEasing), RepeatMode.Restart), label = "turn")
    Box(modifier, Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.minDimension / 15
            val at = Offset(w / 2, w / 2)
            val s = Size(size.width - w, size.height - w)
            drawPath(cookie(size, 12, wave * PI.toFloat() / 180, 0.03f), c.surfaceContainerHigh)
            val inset = w * 1.4f
            val o = at + Offset(inset, inset)
            val z = Size(s.width - 2 * inset, s.height - 2 * inset)
            drawArc(c.secondaryContainer, 0f, 360f, false, o, z, style = Stroke(w))
            drawArc(c.primary, if (part == null) wave - 90 else -90f, if (part == null) 90f else 360 * p, false, o, z, style = Stroke(w, cap = StrokeCap.Round))
        }
        middle()
    }
}

/** What went wrong in words people use, and what to do about it. */
fun explain(why: String): Pair<String, String> = when {
    Regex("""\((137|9)\)""").containsMatchIn(why) ->
        "Android closed Linux" to "It ran short of memory or allows too few programs. Give Linux less memory in Settings, close other apps, and turn on \"Disable child process restrictions\" in Developer options."
    Regex("online|download|package lists|does not answer|checksum", RegexOption.IGNORE_CASE).containsMatchIn(why) && !why.startsWith("Linux does") ->
        "The download did not work" to "Check that this device is online, best on Wi-Fi and without a VPN, then try again."
    why.startsWith("Not on Wi-Fi") -> "Waiting for Wi-Fi" to "What has come so far is kept: the download goes on from there. Or allow mobile data when you install it."
    why.contains("No space", true) || why.contains("disk", true) -> "There is a problem with the disk" to "Check that this device has a few GB free, then try again."
    why.contains("packages", true) -> "Some packages could not be installed" to "Often the distribution's servers are being updated. Try again in a while, or pick another desktop."
    else -> "Linux stopped" to "Try again. If it keeps happening, copy the details and send them along."
}

@Composable
fun Centered(text: String, modifier: Modifier = Modifier) = Text(text, modifier.fillMaxWidth(), textAlign = TextAlign.Center)
