package app.tandem.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.scale as drawScale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.request.allowHardware
import coil3.request.transformations
import coil3.toBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The colours that change with the theme. */
class Theme(val curtain: Color, val fold: Color, val raised: Color, val linen: Color, val dust: Color)

/** Colours of a dark auditorium: curtain folds, linen text, and one lit bulb. */
object C {
    val themes = mapOf(
        "night" to Theme(Color(0xFF0B1324), Color(0xFF18233B), Color(0xFF293757), Color(0xFFFFFAF0), Color(0xFFBCC5D8)),
        "curtain" to Theme(Color(0xFF1D1426), Color(0xFF2B2036), Color(0xFF3D2E4C), Color(0xFFF6EFE4), Color(0xFFBFB0C9)),
        "blackout" to Theme(Color(0xFF000000), Color(0xFF171717), Color(0xFF2B2B2B), Color(0xFFF4F1EC), Color(0xFFB4B1AC)),
        "midnight" to Theme(Color(0xFF0F1A33), Color(0xFF1A2848), Color(0xFF2A3C64), Color(0xFFECF1FA), Color(0xFFABBAD6)),
        "forest" to Theme(Color(0xFF10211A), Color(0xFF1A3128), Color(0xFF2A483B), Color(0xFFF0F5EC), Color(0xFFABC4B6)),
        "slate" to Theme(Color(0xFF1F2427), Color(0xFF2C3337), Color(0xFF414B51), Color(0xFFF2F4F5), Color(0xFFB6C0C6)),
    )
    var theme by mutableStateOf(themes.getValue("night"))
    val curtain get() = theme.curtain; val fold get() = theme.fold; val raised get() = theme.raised
    val linen get() = theme.linen; val dust get() = theme.dust; val ink = Color(0xFF141A2C)
    /** Rows and buttons are only a little light on whatever lies behind them. */
    val glass get() = linen.copy(alpha = .07f); val button get() = linen.copy(alpha = .16f); val cream = Color(0xFFFFFAF0)
    val good = Color(0xFF6FD3A8); val bad = Color(0xFFFF8E8E)
    val accents = mapOf("cream" to cream, "bulb" to Color(0xFFFFC84A), "velvet" to Color(0xFFFF9BB3), "exit" to Color(0xFF7FE0A6), "screen" to Color(0xFF9CC7FF))
    val avatars = listOf(Color(0xFFFFC84A), Color(0xFFFF9BB3), Color(0xFF7FE0A6), Color(0xFF9CC7FF), Color(0xFFFFA366), Color(0xFFD3B2FF))
}
val LocalAccent = compositionLocalOf { C.cream }

/** Remembers which control had focus on a screen, so Back lands where you left. */
@Stable class FocusMemory { var last: String? = null; var claimed = false; var born = 0L; var tick by mutableIntStateOf(0); 
    /** How far along its row the highlighted thing lies, and everything on the page by its key, so a row can hand the highlight to one of its own. */
    var lane: () -> Int? = { null }; val doors = mutableMapOf<String, FocusRequester>()
}
/** When a direction key was last pressed, to tell a person moving focus from Compose placing it. */
object Keys { @Volatile var moved = 0L }
val LocalFocus = compositionLocalOf { FocusMemory() }

@Composable fun FocusScope(memory: FocusMemory = remember { FocusMemory() }, content: @Composable () -> Unit) {
    remember(memory) { memory.born = android.os.SystemClock.uptimeMillis(); memory }
    DisposableEffect(memory) { onDispose { memory.claimed = false } }
    LaunchedEffect(memory) { delay(1200); if (!memory.claimed) { memory.last = null; memory.tick++ } }
    CompositionLocalProvider(LocalFocus provides memory, content = content)
}

/** Keeps the highlight in its row or list when the chosen thing leaves it, such as a show that was marked watched. It goes to whatever took its place, never to the side menu. */
@Composable fun Follow(keys: List<String>) {
    val memory = LocalFocus.current; val window = androidx.compose.ui.platform.LocalWindowInfo.current; val had = remember { arrayOf(keys) }
    LaunchedEffect(keys) {
        val was = had[0].indexOf(memory.last)
        if (was >= 0 && memory.last !in keys) {
            // The menu it was done from has to close first.
            val next = Focus.after(had[0], was, keys); snapshotFlow { window.isWindowFocused }.first { it }; delay(60)
            memory.last = next; memory.claimed = false; memory.tick++
        }
        had[0] = keys
    }
}

object Focus {
    /** What takes the place of number `was` of the old list: the next one that's still there, or else the last one before it. */
    fun after(old: List<String>, was: Int, now: List<String>): String? { val left = now.toHashSet(); return old.drop(was + 1).firstOrNull { it in left } ?: old.take(was).lastOrNull { it in left } ?: now.firstOrNull() }
}

/** Brings the highlighted thing back into view when it has moved to another place in its list, or has to be found again. */
@Composable fun Reach(keys: List<String>, shown: (Int) -> Boolean, go: suspend (Int) -> Unit) {
    val memory = LocalFocus.current; val at = remember { intArrayOf(-1, -1) }
    LaunchedEffect(memory.tick, keys) {
        val i = keys.indexOf(memory.last); val moved = at[0] >= 0 && i != at[0] || !memory.claimed || memory.tick != at[1]; at[1] = memory.tick
        if (i >= 0 && moved) { withFrameNanos { }; withFrameNanos { }; if (!shown(i)) go(i) }
        at[0] = i
    }
}

/** Tandem's own letters, Latin and Arabic alike. Android's stand in for whatever they don't have. */
val lettering = androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(R.font.alexandria_regular), androidx.compose.ui.text.font.Font(R.font.alexandria_medium, FontWeight.Medium), androidx.compose.ui.text.font.Font(R.font.alexandria_semibold, FontWeight.SemiBold), androidx.compose.ui.text.font.Font(R.font.alexandria_bold, FontWeight.Bold))
/** Times count up and down in place, so their figures must all be equally wide. */
private val ticking = Regex("(?<![\\d.])\\d{1,2}:\\d\\d(?!\\d)")

@Composable fun T(text: String, modifier: Modifier = Modifier, size: Int = 16, weight: FontWeight = FontWeight.Normal, color: Color = C.linen, lines: Int = Int.MAX_VALUE, center: Boolean = false) =
    BasicText(tr(text), if (size >= 18 && weight >= FontWeight.SemiBold) modifier.semantics { heading() } else modifier, TextStyle(color = color, fontFamily = lettering, fontFeatureSettings = if (ticking.containsMatchIn(text)) "tnum" else null, fontSize = size.sp, fontWeight = weight, lineHeight = (size * 1.35f).sp, letterSpacing = if (size >= 24) (-0.3).sp else 0.sp,
        textAlign = if (center) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start,
        // A sentence runs in its own direction, even where the page around it doesn't.
        textDirection = if (Lang.rtl) androidx.compose.ui.text.style.TextDirection.Content else androidx.compose.ui.text.style.TextDirection.Unspecified), overflow = TextOverflow.Ellipsis, maxLines = lines)

/**
 * Lists keep the item with the highlight alive, by "pinning" it. While a page closes, Compose can hand the highlight to a button of a list that's
 * already gone, and pinning that one throws, which closed the app. There's nothing left to keep alive then, so it's ignored.
 */
private class SafePin(private val list: PinnableContainer) : PinnableContainer {
    override fun pin(): PinnableContainer.PinnedHandle = try { list.pin() } catch (e: IllegalStateException) { PinnableContainer.PinnedHandle { } }
}

/** A held OK button keeps sending presses, also to a menu that opened meanwhile. Only a press that began on a button counts for it. */
private class OwnPress {
    private var began = false; var press: (Boolean) -> Unit = {}
    fun other(e: androidx.compose.ui.input.key.KeyEvent): Boolean {
        val n = e.nativeKeyEvent; if (n.keyCode !in setOf(android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER, android.view.KeyEvent.KEYCODE_SPACE)) return false
        if (n.action == android.view.KeyEvent.ACTION_DOWN) { if (n.repeatCount == 0) { began = true; press(true) }; return !began }
        press(false); return !began.also { began = false }
    }
}

/** The one focusable, clickable surface everything interactive is built on. */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun Press(
    key: String, onClick: () -> Unit, modifier: Modifier = Modifier, onLong: (() -> Unit)? = null, first: Boolean = false, round: Dp = 10.dp, grow: Float = 1f,
    back: Color = Color.Transparent, backFocused: Color = C.linen, ring: Boolean = false, halo: Boolean = false, label: String? = null, on: Boolean? = null, onFocus: () -> Unit = {}, /** Where and how large it's drawn, when that isn't where it is: the remote and the lists go by its real place. */ drawn: Modifier = Modifier, content: @Composable BoxScope.(Boolean) -> Unit,
) {
    val memory = LocalFocus.current
    val ask = remember { FocusRequester() }
    DisposableEffect(memory, key) { memory.doors[key] = ask; onDispose { if (memory.doors[key] === ask) memory.doors -= key } }
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(round); val scope = rememberCoroutineScope(); val window = androidx.compose.ui.platform.LocalWindowInfo.current; val accent = LocalAccent.current
    // `lit` is how far the highlight has come, `push` how far the button is pressed in. Both are only looked at when drawing.
    // The words change colour at once, so a filled button starts halfway: they can be read all along.
    val lit = remember { Animatable(0f) }; val push = remember { Animatable(0f) }
    val held = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    // A menu that opens over it takes the release of the button, so losing the window lets go of it too.
    fun press(on: Boolean) { held[0]?.cancel(); held[0] = scope.launch { if (on) { push.animateTo(1f, Motion.of(140)); snapshotFlow { window.isWindowFocused }.first { !it } }; push.animateTo(0f, Motion.of(220)) } }
    // A button that's built anew before it got the highlight leaves it to its successor.
    val waiting = remember { booleanArrayOf(false) }; DisposableEffect(memory) { onDispose { if (waiting[0]) memory.claimed = false } }
    LaunchedEffect(memory.tick, key) {
        if (!memory.claimed && (memory.last == key || (memory.last == null && first))) {
            memory.claimed = true; waiting[0] = true; withFrameNanos { }; waiting[0] = false; runCatching { ask.requestFocus() }
        }
    }
    val own = remember { OwnPress() }; own.press = ::press
    // A finger presses a button in too.
    val touch = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    if (!Form.tv) LaunchedEffect(touch) { touch.interactions.collect { when (it) { is androidx.compose.foundation.interaction.PressInteraction.Press -> press(true); is androidx.compose.foundation.interaction.PressInteraction.Release, is androidx.compose.foundation.interaction.PressInteraction.Cancel -> press(false); else -> {} } } }
    val list = LocalPinnableContainer.current; val safe = remember(list) { list?.let { SafePin(it) } }
    CompositionLocalProvider(LocalPinnableContainer provides safe) { Box(
        // What grows is only the picture. Lists measure the part that keeps its size, or they would keep moving to make room for it.
        modifier.focusRequester(ask).onFocusChanged { if (it.isFocused != focused) { focused = it.isFocused; val on = focused; scope.launch { if (!on) { held[0]?.cancel(); push.snapTo(0f) }; if (!ring) lit.snapTo(if (on) maxOf(.5f, lit.value) else minOf(.4f, lit.value)); lit.animateTo(if (on) 1f else 0f, Motion.of(if (ring) 260 else if (on) 140 else 110)) }; if (focused) { if (Keys.moved > memory.born) memory.claimed = true; if (memory.claimed) memory.last = key; onFocus() } } }
            .then(tr(label.orEmpty()).let { l -> Modifier.semantics { role = Role.Button; if (l.isNotEmpty()) contentDescription = l; if (on != null) selected = on } })
            .onPreviewKeyEvent(own::other)
            .combinedClickable(touch, null, onLongClick = onLong, onClick = onClick).then(drawn)
            .graphicsLayer { val s = 1 + (grow - 1) * lit.value - push.value * (7.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.08f); scaleX = s; scaleY = s }
            // The ring lies around it with a little air between, so it covers nothing of the picture.
            .then(if (ring || halo) Modifier.drawBehind { if (lit.value > 0) { val w = 2.5.dp.toPx(); val d = 2.5.dp.toPx() + w / 2; drawRoundRect(accent, androidx.compose.ui.geometry.Offset(-d, -d), androidx.compose.ui.geometry.Size(size.width + 2 * d, size.height + 2 * d), androidx.compose.ui.geometry.CornerRadius(minOf(round.toPx(), size.minDimension / 2) + d), androidx.compose.ui.graphics.drawscope.Stroke(w), lit.value) } } else Modifier)
            .clip(shape).drawWithContent {
                drawRect(back); if (!ring) drawRect(backFocused, alpha = lit.value)
                drawContent()
            },
    ) { content(focused) } }
}

/** A main button is filled with the accent. In cream it would look like the highlight, so on a TV it's only lighter than the others then. */
@Composable private fun full(main: Boolean) = main && (LocalAccent.current != C.cream || !Form.tv)
@Composable fun Btn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, key: String = text, icon: String? = null, main: Boolean = false, first: Boolean = false, tall: Boolean = false, onLong: (() -> Unit)? = null) { val full = full(main)
    Press(key, onClick, if (tall) modifier.height(if (Form.phone) 54.dp else 48.dp) else modifier, onLong, first, round = 28.dp, back = if (full) LocalAccent.current else if (main) C.linen.copy(alpha = .34f) else C.button, halo = main) { f ->
        Row(Modifier.align(Alignment.Center).padding(start = if (icon == null) 20.dp else if (tall) 20.dp else 16.dp, end = if (tall) 24.dp else 20.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tall) 10.dp else 8.dp)) {
            val c = if (f || full) C.ink else C.linen
            if (icon != null) Icon(icon, c, if (tall) 21.dp else 18.dp)
            T(text, size = if (tall) 17 else 15, weight = if (tall || main) FontWeight.SemiBold else FontWeight.Medium, color = c, lines = 1)
        }
    } }

/** A round button with only a picture on it. Its name shows under it while it's highlighted, and all the time on a phone. */
@Composable fun Round(icon: String, name: String, onClick: () -> Unit, modifier: Modifier = Modifier, key: String = name, onLong: (() -> Unit)? = null) {
    var lit by remember { mutableStateOf(false) }
    if (Form.phone) Press(key, onClick, modifier, onLong, round = 12.dp, label = name) { f -> Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) { Icon(icon, if (f) C.ink else C.linen, 24.dp); T(name, size = 12, color = if (f) C.ink else C.linen, lines = 1, center = true) } }
    else Box(modifier.size(44.dp)) {
        Press(key, onClick, Modifier.size(44.dp).onFocusChanged { lit = it.hasFocus }, onLong, round = 22.dp, back = C.button, halo = true, label = name) { f -> Box(Modifier.fillMaxSize(), Alignment.Center) { Icon(icon, if (f) C.ink else C.linen, 20.dp) } }
        if (lit) T(name, Modifier.align(Alignment.BottomCenter).wrapContentWidth(unbounded = true).offset(y = 26.dp).clearAndSetSemantics { }, 13, lines = 1)
    }
}

private val paths = mapOf(
    "bell" to "M12 2 A1.5 1.5 0 0 1 13.5 3.5 V4.2 A6 6 0 0 1 18 10 V15 L20 17 V18 H4 V17 L6 15 V10 A6 6 0 0 1 10.5 4.2 V3.5 A1.5 1.5 0 0 1 12 2 Z M10 19.5 H14 A2 2 0 0 1 10 19.5 Z",
    "rec" to "M12 3 A9 9 0 1 0 12 21 A9 9 0 1 0 12 3 Z M12 5 A7 7 0 1 1 12 19 A7 7 0 1 1 12 5 Z M12 8 A4 4 0 1 0 12 16 A4 4 0 1 0 12 8 Z",
    "play" to "M7 4 L20 12 L7 20 Z", "pause" to "M6 5 H10 V19 H6 Z M14 5 H18 V19 H14 Z",
    "next" to "M5 5 L15 12 L5 19 Z M16 5 H19 V19 H16 Z", "check" to "M4 12.5 L5.8 10.7 L10 14.9 L18.7 6.2 L20.5 8 L10 18.5 Z",
    "grow" to "M3 5 H21 V19 H3 Z M5 7 V17 H19 V7 Z M7 9 H13 V11 H9 V15 H7 Z", "close" to "M6.4 5 L12 10.6 L17.6 5 L19 6.4 L13.4 12 L19 17.6 L17.6 19 L12 13.4 L6.4 19 L5 17.6 L10.6 12 L5 6.4 Z",
    "plus" to "M11 5 H13 V11 H19 V13 H13 V19 H11 V13 H5 V11 H11 Z", "mic" to "M12 3 A3 3 0 0 1 15 6 V11 A3 3 0 0 1 9 11 V6 A3 3 0 0 1 12 3 Z M6 11 H8 A4 4 0 0 0 16 11 H18 A6 6 0 0 1 13 16.9 V20 H11 V16.9 A6 6 0 0 1 6 11 Z",
    "subs" to "M3 5 H21 V19 H3 Z M6 11 V13 H11 V11 Z M13 11 V13 H18 V11 Z M6 14.5 V16.5 H14 V14.5 Z M16 14.5 V16.5 H18 V14.5 Z", "more" to "M5 10.2 A1.8 1.8 0 1 0 5 13.8 A1.8 1.8 0 1 0 5 10.2 Z M12 10.2 A1.8 1.8 0 1 0 12 13.8 A1.8 1.8 0 1 0 12 10.2 Z M19 10.2 A1.8 1.8 0 1 0 19 13.8 A1.8 1.8 0 1 0 19 10.2 Z", "starred" to "M12 4 L14.5 9.2 L20.2 10 L16.1 14 L17.1 19.6 L12 16.9 L6.9 19.6 L7.9 14 L3.8 10 L9.5 9.2 Z",
    "up" to "M12 5 L20 17 H4 Z", "down" to "M12 19 L4 7 H20 Z", "left" to "M5 12 L17 4 V20 Z", "right" to "M19 12 L7 20 V4 Z", "ok" to "M12 6 A6 6 0 1 0 12 18 A6 6 0 1 0 12 6 Z",
    "lock" to "M7 10 V7 A5 5 0 0 1 17 7 V10 H19 V20 H5 V10 Z M9.5 10 H14.5 V7 A2.5 2.5 0 0 0 9.5 7 Z",
)
/** Pictures drawn with a line instead of filled in. */
private val lines = mapOf(
    "home" to "M4 11 L12 4 L20 11 V20 H14.5 V14 H9.5 V20 H4 Z", "live" to "M5 7 H19 A2 2 0 0 1 21 9 V18 A2 2 0 0 1 19 20 H5 A2 2 0 0 1 3 18 V9 A2 2 0 0 1 5 7 Z M8 3 L12 7 L16 3",
    "discover" to "M4 4 H11 V11 H4 Z M13 4 H20 V11 H13 Z M4 13 H11 V20 H4 Z M13 13 H20 V20 H13 Z", "search" to "M10.5 4.5 A6 6 0 1 0 10.5 16.5 A6 6 0 1 0 10.5 4.5 Z M15 15 L20.5 20.5",
    "library" to "M5 4 V20 M10 4 V20 M14.5 4.5 L19 19.5", "calendar" to "M5.5 5.5 H18.5 A1.5 1.5 0 0 1 20 7 V18.5 A1.5 1.5 0 0 1 18.5 20 H5.5 A1.5 1.5 0 0 1 4 18.5 V7 A1.5 1.5 0 0 1 5.5 5.5 Z M4 10 H20 M8 3 V7 M16 3 V7",
    "open" to "M12 4 V15 M7.5 10.5 L12 15 L16.5 10.5 M4.5 19.5 H19.5", "settings" to "M4 8 H13 M17 8 H20 M4 16 H7 M11 16 H20 M15 5.5 V10.5 M9 13.5 V18.5",
    "check" to "M4.5 12.5 L10 18 L19.5 7", "close" to "M6 6 L18 18 M18 6 L6 18", "plus" to "M12 5 V19 M5 12 H19", "grow" to "M9 4 H4 V9 M15 4 H20 V9 M9 20 H4 V15 M15 20 H20 V15",
    "subs" to "M5 5.5 H19 A2 2 0 0 1 21 7.5 V16.5 A2 2 0 0 1 19 18.5 H5 A2 2 0 0 1 3 16.5 V7.5 A2 2 0 0 1 5 5.5 Z M7 14.5 H12 M15 14.5 H17 M7 11 H9 M12 11 H17",
    "menu" to "M4 7 H20 M4 12 H20 M4 17 H14", "back" to "M15 5 L8 12 L15 19", "again" to "M4 12 A8 8 0 1 0 6.6 6.1 M4 4 V8.5 H8.5", "cast" to "M4 9 V6 H20 V18 H14 M4 13 A5 5 0 0 1 9 18 M4 17.2 V18 H4.8",
    "film" to "M5 5.5 H19 A1.5 1.5 0 0 1 20.5 7 V17 A1.5 1.5 0 0 1 19 18.5 H5 A1.5 1.5 0 0 1 3.5 17 V7 A1.5 1.5 0 0 1 5 5.5 Z M10 9.5 V14.5 L14.2 12 Z", "shuffle" to "M3.5 7 H7 L16 17 H20 M3.5 17 H7 L9.2 14.6 M13.6 9.7 L16 7 H20 M17.5 4.5 L20 7 L17.5 9.5 M17.5 14.5 L20 17 L17.5 19.5",
    "people" to "M9 5 A3.2 3.2 0 1 0 9 11.4 A3.2 3.2 0 1 0 9 5 Z M3 19 A6 6 0 0 1 15 19 M15.5 5.4 A3.2 3.2 0 0 1 15.5 11 M17.5 13.6 A6 6 0 0 1 21 19", "sound" to "M4 9.5 V14.5 H7.5 L12 18.5 V5.5 L7.5 9.5 Z M15.5 9 A4 4 0 0 1 15.5 15 M18 6.5 A8 8 0 0 1 18 17.5",
    "star" to "M12 4 L14.5 9.2 L20.2 10 L16.1 14 L17.1 19.6 L12 16.9 L6.9 19.6 L7.9 14 L3.8 10 L9.5 9.2 Z",
)
@Composable fun Icon(name: String, color: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) {
    val path = remember(name) { PathParser().parsePathString(lines[name] ?: paths.getValue(name)).toPath().apply { fillType = PathFillType.EvenOdd } }
    Canvas(modifier.size(size)) { val s = this.size.width / 24f; drawScale(s, s, androidx.compose.ui.geometry.Offset.Zero) { if (name in lines) drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round)) else drawPath(path, color) } }
}

val posterDp = mapOf("s" to 88, "m" to 104, "l" to 128)
/** A page's own poster size, or Home's when it hasn't been given one. */
fun Settings.poster(page: Choice) = get(page).ifEmpty { get(P.posterSize) }

/**
 * Lets the chosen poster of a row open out into a wide picture, and moves what comes after it aside. Only the drawing changes: to the row every poster
 * keeps its size, so nothing it measures can make it jump. `named` puts the title on the open picture, for rows with nothing else that says it.
 */
@Stable class Spread(private val scope: kotlinx.coroutines.CoroutineScope, val named: Boolean) {
    private val open = mutableStateMapOf<Int, Animatable<Float, androidx.compose.animation.core.AnimationVector1D>>(); var extra by mutableFloatStateOf(0f)
    fun chose(i: Int, on: Boolean) { val a = open.getOrPut(i) { Animatable(0f) }; scope.launch { a.animateTo(if (on) 1f else 0f, Motion.of(420)); if (!on) open -= i } }
    fun of(i: Int) = open[i]?.value ?: 0f
    fun aside(i: Int): Float { var x = 0f; for ((k, a) in open) if (k < i) x += a.value; return x * extra }
}
val LocalSpread = compositionLocalOf<Spread?> { null }

/** How far something has been watched. */
@Composable fun Played(part: Float, modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x66FFFFFF))) { Box(Modifier.fillMaxHeight().fillMaxWidth(part).background(LocalAccent.current)) }

@Composable fun Poster(t: Title, key: String, settings: Settings, onClick: () -> Unit, modifier: Modifier = Modifier, onLong: (() -> Unit)? = null, onFocus: () -> Unit = {}, first: Boolean = false,
    wide: Boolean = settings[P.backdrops], entry: Entry? = null, caption: String = "", size: String = settings[P.posterSize], /** Its number in a row whose posters open out. */ at: Int = -1, tall: Dp = posterDp.getValue(size).dp * 1.5f) {
    if (t.live) { ChannelTile(androidx.compose.ui.platform.LocalContext.current.applicationContext as App, t, key, onClick, modifier.width(158.dp), onLong, onFocus, first); return }
    val width = if (wide) tall * 0.78f * 16 / 9 else tall / 1.5f; val height = if (wide) tall * 0.78f else tall
    val spread = LocalSpread.current.takeIf { at >= 0 }; val opens = spread != null && !wide && t.background.isNotEmpty(); val flip = androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Rtl
    var chosen by remember { mutableStateOf(false) }
    // Not "if it's still chosen" when closing: by then it no longer is, and every poster passed would stay open and push the rest away.
    if (opens && chosen) DisposableEffect(spread, at) { spread!!.chose(at, true); onDispose { spread.chose(at, false) } }
    val showing by remember(spread, at) { derivedStateOf { (spread?.of(at) ?: 0f) > .01f } }; val p = entry?.videos?.get(entry.lastVideo); val under = !wide && (settings[P.titles] || /* Home says it beside its big picture. */ at < 0 && caption.isNotEmpty() && !Form.phone)
    val aside = if (spread != null) Modifier.graphicsLayer { translationX = spread.aside(at) * if (flip) -1 else 1 } else Modifier
    Column(modifier.width(width)) {
        Press(key, onClick, Modifier.size(width, height).then(if (opens) Modifier.onFocusChanged { chosen = it.hasFocus } else Modifier), drawn = aside.then(if (!opens) Modifier else Modifier.layout { m, _ -> val w = width.roundToPx(); val h = height.roundToPx(); val more = tall.toPx() * 16 / 9 - w; if (spread!!.extra != more) spread.extra = more
            val x = m.measure(Constraints.fixed(w + (more * spread.of(at)).toInt(), h)); layout(w, h) { x.placeRelative(0, 0) } }),
            onLong = onLong, first = first, round = 7.dp, grow = if (opens) 1f else 1 + minOf(.05f, /* A wide one grows as much as an upright one, or the highlight would run off the start of its row. */ 6.4f / width.value), back = C.fold, ring = true, label = listOf(t.name.raw, caption, p?.let { if (it.watched && entry.next == null && entry.title.type != "series") tr("Watched") else "" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(", "), onFocus = onFocus) {
            if (!wide) T(t.name.raw, Modifier.align(Alignment.Center).padding(8.dp), 14, color = C.dust, lines = 4, center = true)
            val art = if (wide) t.background.ifEmpty { t.poster } else t.poster.ifEmpty { t.background }
            if (art.isNotEmpty()) AsyncImage(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (opens && (chosen || showing)) AsyncImage(t.background, null, Modifier.fillMaxSize().graphicsLayer { alpha = spread!!.of(at) }, contentScale = ContentScale.Crop)
            if (entry != null && entry.title.type != "series" && entry.next == null && p?.watched == true) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).background(Color(0xE60B1324), RoundedCornerShape(10.dp)).padding(4.dp)) { Icon("check", LocalAccent.current, 12.dp) }
            if ((androidx.compose.ui.platform.LocalContext.current.applicationContext as? App)?.see(t) == See.ASK) Box(Modifier.fillMaxSize().background(Color(0x99000000)), Alignment.Center) { Icon("lock", C.linen, 30.dp) }
            val name = wide || spread?.named == true
            if ((wide || opens && showing) && (name || caption.isNotEmpty())) Column(Modifier.align(Alignment.BottomStart).graphicsLayer { alpha = if (wide) 1f else (spread!!.of(at) * 2 - 1).coerceAtLeast(0f) }.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9060A14)))).padding(12.dp, 22.dp, 12.dp, if (p?.started == true) 17.dp else 10.dp)) {
                if (name) T(t.name.raw, size = 14, weight = FontWeight.SemiBold, lines = 1); if (caption.isNotEmpty()) T(caption, size = if (name) 13 else 14, weight = if (name) FontWeight.Normal else FontWeight.Medium, lines = 1)
            }
            if (p?.started == true && !Form.phone) Played(p.part, Modifier.align(Alignment.BottomStart).padding(if (wide || opens && showing) 12.dp else 7.dp, 8.dp))
        }
        if (Form.phone && p?.started == true) Played(p.part, Modifier.padding(top = 6.dp))
        if (Form.phone && !under && !wide && caption.isNotEmpty()) T(caption, Modifier.padding(top = 6.dp), 12, color = C.dust, lines = 1)
        if (under) Column(aside) { Spacer(Modifier.height(9.dp)); T(t.name.raw, size = 14, lines = 1); if (at < 0 && caption.isNotEmpty()) T(caption, size = 13, color = C.dust, lines = 1) }
    }
}

/** Posters in rows and columns. The chosen row always rests at the top, so going sideways never moves the page and going down moves it by one whole row. */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun PosterGrid(min: Dp, modifier: Modifier = Modifier, state: androidx.compose.foundation.lazy.grid.LazyGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState(), edge: Dp = side, top: Dp = 10.dp, gap: Dp = if (Form.phone) 12.dp else 16.dp, content: androidx.compose.foundation.lazy.grid.LazyGridScope.() -> Unit) {
    val rest = with(androidx.compose.ui.platform.LocalDensity.current) { top.toPx() }
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides remember(rest) { RestAt(rest) }) {
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(androidx.compose.foundation.lazy.grid.GridCells.Adaptive(if (Form.phone) min(min, 104.dp) else min), modifier, state, PaddingValues(edge, top, wideSide, 40.dp), horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(18.dp), content = content)
    }
}

/** How menus, settings and button rows move: not at all while the choice is well in view, and only as far as needed when it nears an edge. */
@OptIn(ExperimentalFoundationApi::class)
object Calm : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val low = containerSize * .14f; val high = containerSize * .78f; val end = offset + size
        return when { offset < low -> offset - low; end > high -> minOf(end - high, offset - low); else -> 0f }
    }
}

/** Moves a list so that whatever is chosen always comes to rest `at` this far from where the list starts. Nothing before it is left cut in half. */
@OptIn(ExperimentalFoundationApi::class)
class RestAt(private val at: Float, private val fromRight: Boolean = false) : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = offset - if (fromRight) containerSize - at - size else at
}

/** Cuts the empty margins off a logo, so it lines up with the text under it. */
private object Trim : coil3.transform.Transformation() {
    override val cacheKey = "trim"
    override suspend fun transform(input: android.graphics.Bitmap, size: coil3.size.Size): android.graphics.Bitmap {
        val w = input.width; val h = input.height; val px = IntArray(w * h); input.getPixels(px, 0, w, 0, 0, w, h); var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) for (x in 0 until w) if ((px[y * w + x] ushr 24) > 40) { if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y }
        return if (r < l || r - l > w - 6 && b - t > h - 6) input else android.graphics.Bitmap.createBitmap(input, l, t, r - l + 1, b - t + 1)
    }
}

/** A film's own lettering, or its name when there's none or it can't be read against this background. */
@Composable fun NameArt(t: Title, height: Dp, size: Int, modifier: Modifier = Modifier, wide: Dp = 340.dp, low: Boolean = false) {
    var ok by remember(t.key, t.logo) { mutableStateOf(t.logo.isNotEmpty() && !t.live) }; val behind = LocalStage.current.tone ?: C.curtain; val seat = if (low) Alignment.BottomStart else Alignment.CenterStart
    Box(modifier.height(height).semantics { heading() }, seat) {
        if (ok) AsyncImage(coil3.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current).data(t.logo).allowHardware(false).size(640).transformations(Trim).build(), t.name, Modifier.height(height).widthIn(max = wide), alignment = seat, contentScale = ContentScale.Fit, onState = { s ->
            if (s is coil3.compose.AsyncImagePainter.State.Error) ok = false
            else if (s is coil3.compose.AsyncImagePainter.State.Success) runCatching { val b = s.result.image.toBitmap(); val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height); if (Plate.behind(px, b.width, b.height, behind.toArgb()) != null) ok = false }
        }) else T((if (t.live) ChannelName.tidy(t.name) else t.name).raw, size = size, weight = FontWeight.Bold, lines = 2)
    }
}

@Composable fun Heading(text: String, modifier: Modifier = Modifier) = T(text, modifier, 17, FontWeight.SemiBold)

@Composable fun Notice(title: String, text: String, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) = Column(modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    T(title, size = 22, weight = FontWeight.SemiBold); T(text, color = C.dust); Spacer(Modifier.height(4.dp)); action()
}

@Composable fun Loading(text: String = "Loading") {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(400); show = true }
    if (show) Row(Modifier.rise(0.dp).padding(4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Spinner(); T(text, Modifier.spoken(), color = C.dust) }
}

/** Lays its content out the way the chosen language is read, also inside the player. */
@Composable fun Reading(content: @Composable () -> Unit) = CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides if (Lang.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, content)

/** A fade that starts where reading starts. */
fun fade(vararg stops: Pair<Float, Color>) = Brush.horizontalGradient(*(if (Lang.rtl) stops.map { (at, c) -> 1f - at to c }.reversed().toTypedArray() else stops))

/** Has a screen reader say a line that changes by itself. */
fun Modifier.spoken() = semantics { liveRegion = LiveRegionMode.Polite }

private val LocalStep = compositionLocalOf<(() -> Unit)?> { null }
/** For a menu opened from another one: Back goes to that one, not all the way out. */
@Composable fun Step(back: (() -> Unit)?, content: @Composable () -> Unit) = CompositionLocalProvider(LocalStep provides back, content = content)
/** What was chosen in each list, so stepping back lands on the same line. */
private object Trail {
    private val at = HashMap<String, Int>(); private var back = 0L
    fun chose(list: String, i: Int) { at[list] = i }
    fun stepBack() { back = android.os.SystemClock.uptimeMillis() }
    fun take(list: String): Int? = at[list].takeIf { android.os.SystemClock.uptimeMillis() - back < 600 }.also { back = 0 }
}
@Composable fun leaving(onClose: () -> Unit): () -> Unit = LocalStep.current?.let { s -> { Trail.stepBack(); s() } } ?: onClose

/** `name` is what a screen reader says when it opens. */
@Composable fun Panel(onClose: () -> Unit, width: Dp = 460.dp, name: String = "", high: Boolean = false, content: @Composable ColumnScope.() -> Unit) { val leave = leaving(onClose); val veil = LocalVeil.current; DisposableEffect(veil) { veil.menus++; onDispose { veil.menus-- } }
    if (Form.phone) { LowPanel(leave, name, content); return }
    Dialog(leave, DialogProperties(usePlatformDefaultWidth = false)) {
    val frame = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window; SideEffect { frame?.setDimAmount(0f) }
    // Up high, so the TV keyboard doesn't cover what it writes.
    if (high) { val w = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window; val y = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.roundToPx() }; SideEffect { w?.setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL); w?.attributes = w?.attributes?.also { it.y = y } } }
    BackHandler(onBack = leave)
    val come = remember { Animatable(0f) }; LaunchedEffect(Unit) { come.animateTo(1f, Motion.of(280)) }
    Step(null) { Reading { FocusScope { Column(Modifier.graphicsLayer { alpha = come.value; val s = .94f + .06f * come.value; scaleX = s; scaleY = s }.width(width).heightIn(max = 470.dp).clip(RoundedCornerShape(18.dp)).background(C.fold).then(tr(name).let { n -> if (n.isEmpty()) Modifier else Modifier.semantics { paneTitle = n } }).padding(24.dp), content = content) } } }
} }

/** The same on a phone: a sheet from below, closed by tapping beside it or pushing it down. */
@Composable private fun LowPanel(leave: () -> Unit, name: String, content: @Composable ColumnScope.() -> Unit) = Dialog(leave, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val frame = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window; SideEffect { frame?.setDimAmount(0f) }
    BackHandler(onBack = leave)
    val come = remember { Animatable(0f) }; LaunchedEffect(Unit) { come.animateTo(1f, Motion.of(340)) }; val scope = rememberCoroutineScope(); val pull = remember { Animatable(0f) }; val density = androidx.compose.ui.platform.LocalDensity.current
    val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp); val high = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * .86f
    Step(null) { Reading { FocusScope { Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = .5f * come.value) }.pointerInput(Unit) { detectTapGestures { leave() } }, Alignment.BottomCenter) {
        Column(Modifier.graphicsLayer { translationY = (1 - come.value) * size.height + pull.value }.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = high).clip(shape).background(C.fold).pointerInput(Unit) { detectTapGestures { } }.then(tr(name).let { n -> if (n.isEmpty()) Modifier else Modifier.semantics { paneTitle = n } }).imePadding()) {
            Box(Modifier.fillMaxWidth().pointerInput(Unit) { detectVerticalDragGestures(onDragEnd = { if (pull.value > with(density) { 90.dp.toPx() }) leave() else scope.launch { pull.animateTo(0f, Motion.of(220)) } }) { c, d -> c.consume(); scope.launch { pull.snapTo((pull.value + d).coerceAtLeast(0f)) } } }.padding(top = 10.dp, bottom = 12.dp), Alignment.Center) { Box(Modifier.size(40.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(C.linen.copy(alpha = .35f))) }
            Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 18.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()), content = content)
        }
    } } } }
}

class Item(val label: String, val chosen: Boolean = false, val note: String = "", val act: () -> Unit)

/** A list to pick from. Stays open for multiple choices when `keep` is set. */
@Composable fun Pick(title: String, items: List<Item>, onClose: () -> Unit, help: String = "", keep: Boolean = false) = Panel(onClose, name = title) {
    T(title, size = 20, weight = FontWeight.SemiBold, lines = 2)
    if (help.isNotEmpty()) T(help, Modifier.padding(top = 4.dp), 14, color = C.dust)
    Spacer(Modifier.height(14.dp))
    val was = remember { Trail.take("$title|$help") }; val start = was?.takeIf { it in items.indices } ?: items.indexOfFirst { it.chosen }.coerceAtLeast(0)
    val state = androidx.compose.foundation.lazy.rememberLazyListState((start - 2).coerceAtLeast(0))
    LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        itemsIndexed(items) { i, it ->
            Press("pick$i", { Trail.chose("$title|$help", i); if (!keep) onClose(); it.act() }, Modifier.fillMaxWidth(), first = i == start, on = if (items.any { x -> x.chosen }) it.chosen else null) { f ->
                Row(if (Form.phone) Modifier.padding(vertical = 13.dp) else Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!Form.phone || items.any { x -> x.chosen }) Box(Modifier.width(26.dp)) { if (it.chosen) Icon("check", if (f) C.ink else LocalAccent.current, 17.dp) }
                    Column { T(it.label, color = if (f) C.ink else C.linen, lines = 2); if (it.note.isNotEmpty()) T(it.note, size = 13, color = if (f) C.ink else C.dust, lines = 2) }
                }
            }
        }
    }
}

@Composable fun Confirm(title: String, text: String, yes: String, onClose: () -> Unit, no: String = "Cancel", act: () -> Unit) { val cancel = leaving(onClose); Panel(onClose, name = "${tr(title)}. ${tr(text)}".raw) {
    T(title, size = 20, weight = FontWeight.SemiBold); T(text, Modifier.padding(top = 6.dp, bottom = 18.dp), color = C.dust)
    Acts { Btn(yes, { onClose(); act() }, main = true, first = true); Btn(no, cancel) }
} }

/** The way back to the side menu, for something with other choices lying lower on that side. */
val LocalMenu = staticCompositionLocalOf { FocusRequester.Default }
@Composable fun Field(value: String, onChange: (String) -> Unit, hint: String, onDone: () -> Unit, modifier: Modifier = Modifier, secret: Boolean = false, digits: Boolean = false, first: Boolean = false) {
    var focused by remember { mutableStateOf(false) }
    val ask = remember { FocusRequester() }
    val memory = LocalFocus.current; val mover = androidx.compose.ui.platform.LocalFocusManager.current
    if (first) LaunchedEffect(Unit) { if (!memory.claimed && memory.last == null) { memory.claimed = true; delay(150); runCatching { ask.requestFocus() } } }
    BasicTextField(value, onChange, modifier.fillMaxWidth().focusRequester(ask).onFocusChanged { focused = it.isFocused; if (it.isFocused) memory.claimed = true }.semantics { contentDescription = tr(hint) }
        // Compose only lets arrows leave a text field on a remote it knows as one. Phone apps and some remotes count as a keyboard.
        .onPreviewKeyEvent { e -> val n = e.nativeKeyEvent; n.action == android.view.KeyEvent.ACTION_DOWN && when (n.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP -> mover.moveFocus(FocusDirection.Up); android.view.KeyEvent.KEYCODE_DPAD_DOWN -> mover.moveFocus(FocusDirection.Down)
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> value.isEmpty() && mover.moveFocus(FocusDirection.Left); android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> value.isEmpty() && mover.moveFocus(FocusDirection.Right); else -> false
        } }
        .border(2.dp, if (focused) LocalAccent.current else Color.Transparent, RoundedCornerShape(24.dp)).background(C.button, RoundedCornerShape(24.dp)).padding(20.dp, 11.dp),
        textStyle = TextStyle(C.linen, 18.sp, fontFamily = lettering), singleLine = true, cursorBrush = SolidColor(LocalAccent.current),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (digits) KeyboardType.NumberPassword else if (secret) KeyboardType.Password else KeyboardType.Text, imeAction = ImeAction.Done, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onDone = { onDone() }), decorationBox = { inner -> Box { if (value.isEmpty()) T(hint, size = 18, color = C.dust); inner() } })
}

@Composable fun Ask(title: String, hint: String, onClose: () -> Unit, start: String = "", help: String = "", save: String = "Save", secret: Boolean = false, digits: Boolean = false, act: (String) -> Unit) {
    var v by remember { mutableStateOf(start) }; val cancel = leaving(onClose)
    Panel(onClose) {
        T(title, size = 20, weight = FontWeight.SemiBold); if (help.isNotEmpty()) T(help, Modifier.padding(top = 4.dp), 14, color = C.dust)
        Spacer(Modifier.height(14.dp))
        Field(v, { v = it }, hint, { onClose(); act(v) }, secret = secret, digits = digits, first = true)
        Spacer(Modifier.height(16.dp))
        Acts { Btn(save, { onClose(); act(v) }, main = true); Btn("Cancel", cancel) }
    }
}

/** Four digits on an on-screen pad, which is quicker than the TV keyboard. Remotes with number keys work too. */
@Composable fun PinPad(title: String, onClose: () -> Unit, act: (String) -> String?) {
    var pin by remember { mutableStateOf("") }; var wrong by remember { mutableStateOf("") }
    fun press(c: Char) {
        wrong = ""; pin = if (c == '⌫') pin.dropLast(1) else pin + c
        if (pin.length == 4) { val e = act(pin); if (e == null) onClose() else { wrong = e; pin = "" } }
    }
    Panel(onClose, 320.dp) { Column(Modifier.onPreviewKeyEvent { e -> val n = e.nativeKeyEvent; val d = n.keyCode - android.view.KeyEvent.KEYCODE_0; (d in 0..9).also { if (it && n.action == android.view.KeyEvent.ACTION_DOWN && n.repeatCount == 0) press('0' + d) } }) {
        T(title, size = 20, weight = FontWeight.SemiBold)
        T(wrong.ifEmpty { if (pin.isEmpty()) "Four digits" else "●".repeat(pin.length) }, Modifier.padding(vertical = 12.dp), 18, color = if (wrong.isEmpty()) C.dust else C.bad)
        // Number pads run 1 2 3 from left to right in every language.
        CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides LayoutDirection.Ltr) { Column { for (row in listOf("123", "456", "789", "⌫0")) Row(Modifier.padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (c in row) Press("pin$c", { press(c) }, Modifier.size(76.dp, 46.dp), first = c == '5', back = C.raised, label = if (c == '⌫') "Delete" else null) { f -> T("$c", Modifier.align(Alignment.Center), 20, color = if (f) C.ink else C.linen) }
        } } }
    } }
}

private val lockKeys = mapOf(
    android.view.KeyEvent.KEYCODE_DPAD_UP to ('U' to "up"), android.view.KeyEvent.KEYCODE_DPAD_DOWN to ('D' to "down"), android.view.KeyEvent.KEYCODE_DPAD_LEFT to ('L' to "left"),
    android.view.KeyEvent.KEYCODE_DPAD_RIGHT to ('R' to "right"), android.view.KeyEvent.KEYCODE_DPAD_CENTER to ('O' to "ok"), android.view.KeyEvent.KEYCODE_ENTER to ('O' to "ok"),
)

/** Four presses on the remote instead of digits. `show` draws each arrow, for choosing a lock; otherwise only a dot, so nobody in the room can read it. */
@Composable fun KeyPad(title: String, show: Boolean, onClose: () -> Unit, act: (String) -> String?) {
    var got by remember { mutableStateOf("") }; var wrong by remember { mutableStateOf("") }; val ask = remember { FocusRequester() }
    fun press(c: Char) { wrong = ""; got += c; if (got.length == 4) { val r = act(got); got = ""; if (r == null) onClose() else wrong = r } }
    Panel(onClose, 400.dp) {
        LaunchedEffect(Unit) { delay(60); runCatching { ask.requestFocus() } }
        Column(Modifier.focusRequester(ask).onPreviewKeyEvent { e ->
            val n = e.nativeKeyEvent; val k = lockKeys[n.keyCode] ?: return@onPreviewKeyEvent false
            if (n.action == android.view.KeyEvent.ACTION_DOWN && n.repeatCount == 0) {
                press(k.first)
            }
            true
        }.focusable().semantics { contentDescription = tr("${tr(title).opening}. ${got.length} of 4 pressed") }) {
            T(title, size = 20, weight = FontWeight.SemiBold)
            T(wrong.ifEmpty { "Press four buttons: up, down, left, right or OK. Back cancels." }, Modifier.padding(top = 4.dp, bottom = 16.dp), 14, color = if (wrong.isEmpty()) C.dust else C.bad)
            Acts { for (i in 0..3) Box(Modifier.size(64.dp).clip(RoundedCornerShape(6.dp)).background(C.raised), Alignment.Center) {
                val c = got.getOrNull(i)
                if (c != null) Icon(if (show) lockKeys.values.first { it.first == c }.second else "ok", LocalAccent.current, if (show) 28.dp else 18.dp)
            } }
            if (!Form.tv) CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides LayoutDirection.Ltr) { Row(Modifier.padding(top = 18.dp), Arrangement.spacedBy(8.dp)) { for ((c, i) in lockKeys.values.distinct()) Press("lock$i", { press(c) }, Modifier.size(52.dp), round = 26.dp, back = C.button, label = if (i == "ok") "OK" else i.replaceFirstChar { it.uppercase() }) { Icon(i, C.linen, 20.dp, Modifier.align(Alignment.Center)) } } }
        }
    }
}

/** Asks for a profile's lock, whichever kind it has. */
@Composable fun Unlock(p: Profile, onClose: () -> Unit, onOpen: () -> Unit) {
    val check: (String) -> String? = { Guard.check(p, it).also { r -> if (r == null) onOpen() } }
    if (p.keys) KeyPad("Unlock ${p.name.raw}", false, onClose, check) else PinPad("PIN for ${p.name.raw}", onClose, check)
}

/** Chooses a new lock and has it entered twice. */
@Composable fun NewLock(p: Profile, onClose: () -> Unit, onSet: (String, Boolean) -> Unit) {
    var kind by remember { mutableStateOf("") }; var once by remember { mutableStateOf("") }
    val done: (String) -> String? = { v -> when (once) { "" -> { once = v; "" }; v -> { onSet(v, kind == "keys"); null }; else -> { once = ""; "Those didn't match. Start again." } } }
    when (kind) {
        "" -> Pick("Lock this profile with", listOf(Item("PIN", note = "Four digits") { kind = "pin" }, Item("Remote buttons", note = "Four presses in an order you choose, such as up, up, left, OK") { kind = "keys" }), onClose, keep = true)
        else -> Step({ kind = ""; once = "" }) { if (kind == "keys") KeyPad(if (once.isEmpty()) "Choose four presses" else "Press them again", true, onClose, done) else PinPad(if (once.isEmpty()) "New PIN" else "Enter it again", onClose, done) }
    }
}

@Composable fun Qr(text: String, size: Dp = 190.dp) {
    val m = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2)) }
    Canvas(Modifier.size(size).clip(RoundedCornerShape(6.dp)).background(Color.White).semantics { contentDescription = tr("Code to scan with a phone") }) {
        val s = this.size.width / m.width
        for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) drawRect(Color.Black, androidx.compose.ui.geometry.Offset(x * s, y * s), androidx.compose.ui.geometry.Size(s + .5f, s + .5f))
    }
}

/** On a phone a page can simply be opened, where a TV shows a code to scan. */
@Composable fun OpenPage(url: String) { val context = androidx.compose.ui.platform.LocalContext.current; Btn("Open the page", { runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(if ("://" in url) url else "https://$url"))) } }, main = true) }

/** Runs the phone page for as long as this is on screen. */
@Composable fun PhoneCode(app: App, subs: Boolean = false, page: String = "", onReceive: (FromPhone) -> Unit) {
    val phone = remember { Phone(app, subs) { app.onMain { onReceive(it) } } }
    var url by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { runCatching { phone.start(30_000, true); url = phone.address()?.let { if (page.isEmpty()) it else "$it/$page" } }.onFailure { Log.add("Phone", "${it.message}") }; onDispose { phone.stop() } }
    val u = url
    if (u == null) T("Connect this TV to your network to use your phone.", color = C.dust)
    else if (Form.phone) { if (!subs) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { T("From a computer on the same Wi-Fi, open ${u.removePrefix("http://").raw}", size = 14, color = C.dust); OpenPage(u) } }
    else Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Qr(u)
        Column(Modifier.widthIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { T("Scan with your phone", size = 18, weight = FontWeight.SemiBold); T("Your phone must be on the same Wi-Fi as the TV. Or open this address:", size = 14, color = C.dust); T(u.removePrefix("http://").raw, size = 14) }
    }
}
