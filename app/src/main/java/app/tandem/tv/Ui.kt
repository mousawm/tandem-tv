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
        "curtain" to Theme(Color(0xFF1D1426), Color(0xFF2B2036), Color(0xFF3D2E4C), Color(0xFFF6EFE4), Color(0xFFBFB0C9)),
        "blackout" to Theme(Color(0xFF000000), Color(0xFF171717), Color(0xFF2B2B2B), Color(0xFFF4F1EC), Color(0xFFB4B1AC)),
        "midnight" to Theme(Color(0xFF0F1A33), Color(0xFF1A2848), Color(0xFF2A3C64), Color(0xFFECF1FA), Color(0xFFABBAD6)),
        "forest" to Theme(Color(0xFF10211A), Color(0xFF1A3128), Color(0xFF2A483B), Color(0xFFF0F5EC), Color(0xFFABC4B6)),
        "slate" to Theme(Color(0xFF1F2427), Color(0xFF2C3337), Color(0xFF414B51), Color(0xFFF2F4F5), Color(0xFFB6C0C6)),
    )
    var theme by mutableStateOf(themes.getValue("curtain"))
    val curtain get() = theme.curtain; val fold get() = theme.fold; val raised get() = theme.raised
    val linen get() = theme.linen; val dust get() = theme.dust; val ink = Color(0xFF1A1100)
    val good = Color(0xFF6FD3A8); val bad = Color(0xFFFF8E8E)
    val accents = mapOf("bulb" to Color(0xFFFFC84A), "velvet" to Color(0xFFFF9BB3), "exit" to Color(0xFF7FE0A6), "screen" to Color(0xFF9CC7FF))
    val avatars = listOf(Color(0xFFFFC84A), Color(0xFFFF9BB3), Color(0xFF7FE0A6), Color(0xFF9CC7FF), Color(0xFFFFA366), Color(0xFFD3B2FF))
}
val LocalAccent = compositionLocalOf { C.accents.getValue("bulb") }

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

@Composable fun T(text: String, modifier: Modifier = Modifier, size: Int = 16, weight: FontWeight = FontWeight.Normal, color: Color = C.linen, lines: Int = Int.MAX_VALUE, center: Boolean = false) =
    BasicText(tr(text), if (size >= 18 && weight >= FontWeight.SemiBold) modifier.semantics { heading() } else modifier, TextStyle(color = color, fontSize = size.sp, fontWeight = weight, lineHeight = (size * 1.35f).sp, letterSpacing = if (size >= 24) (-0.3).sp else 0.sp,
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
    key: String, onClick: () -> Unit, modifier: Modifier = Modifier, onLong: (() -> Unit)? = null, first: Boolean = false, round: Dp = 6.dp, grow: Float = 1f,
    back: Color = Color.Transparent, backFocused: Color = C.linen, ring: Boolean = false, label: String? = null, on: Boolean? = null, onFocus: () -> Unit = {}, content: @Composable BoxScope.(Boolean) -> Unit,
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
    val list = LocalPinnableContainer.current; val safe = remember(list) { list?.let { SafePin(it) } }
    CompositionLocalProvider(LocalPinnableContainer provides safe) { Box(
        // What grows is only the picture. Lists measure the part that keeps its size, or they would keep moving to make room for it.
        modifier.focusRequester(ask).onFocusChanged { if (it.isFocused != focused) { focused = it.isFocused; val on = focused; scope.launch { if (!on) { held[0]?.cancel(); push.snapTo(0f) }; if (!ring) lit.snapTo(if (on) maxOf(.5f, lit.value) else minOf(.4f, lit.value)); lit.animateTo(if (on) 1f else 0f, Motion.of(if (ring) 260 else if (on) 140 else 110)) }; if (focused) { if (Keys.moved > memory.born) memory.claimed = true; if (memory.claimed) memory.last = key; onFocus() } } }
            .then(tr(label.orEmpty()).let { l -> Modifier.semantics { role = Role.Button; if (l.isNotEmpty()) contentDescription = l; if (on != null) selected = on } })
            .onPreviewKeyEvent(own::other)
            .combinedClickable(null, null, onLongClick = onLong, onClick = onClick)
            .graphicsLayer { val s = 1 + (grow - 1) * lit.value - push.value * (7.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.08f); scaleX = s; scaleY = s }
            .clip(shape).drawWithContent {
                drawRect(back); if (!ring) drawRect(backFocused, alpha = lit.value)
                drawContent()
                if (ring && lit.value > 0) { val w = 3.dp.toPx(); drawRoundRect(accent, androidx.compose.ui.geometry.Offset(w / 2, w / 2), androidx.compose.ui.geometry.Size(size.width - w, size.height - w), androidx.compose.ui.geometry.CornerRadius(round.toPx() - w / 2), androidx.compose.ui.graphics.drawscope.Stroke(w), lit.value) }
            },
    ) { content(focused) } }
}

@Composable fun Btn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, key: String = text, icon: String? = null, main: Boolean = false, first: Boolean = false, onLong: (() -> Unit)? = null) =
    Press(key, onClick, modifier, onLong, first, back = if (main) LocalAccent.current else C.raised) { f ->
        Row(Modifier.padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val c = if (f || main) C.ink else C.linen
            if (icon != null) Icon(icon, c, 18.dp)
            T(text, size = 16, weight = FontWeight.Medium, color = c, lines = 1)
        }
    }

private val paths = mapOf(
    "home" to "M4 11 L12 4 L20 11 V20 H14 V14 H10 V20 H4 Z",
    "discover" to "M3 5 H11 V11 H3 Z M13 5 H21 V11 H13 Z M3 13 H11 V19 H3 Z M13 13 H21 V19 H13 Z",
    "bell" to "M12 2 A1.5 1.5 0 0 1 13.5 3.5 V4.2 A6 6 0 0 1 18 10 V15 L20 17 V18 H4 V17 L6 15 V10 A6 6 0 0 1 10.5 4.2 V3.5 A1.5 1.5 0 0 1 12 2 Z M10 19.5 H14 A2 2 0 0 1 10 19.5 Z",
    "rec" to "M12 3 A9 9 0 1 0 12 21 A9 9 0 1 0 12 3 Z M12 5 A7 7 0 1 1 12 19 A7 7 0 1 1 12 5 Z M12 8 A4 4 0 1 0 12 16 A4 4 0 1 0 12 8 Z",
    "live" to "M7.4 2 L12 6 L16.6 2 L18 3.4 L15.4 6 H21 V19 H3 V6 H8.6 L6 3.4 Z M5 8 V17 H19 V8 Z M10 9.5 L15 12.5 L10 15.5 Z",
    "search" to "M10 4 A6 6 0 1 0 10 16 A6 6 0 1 0 10 4 Z M10 6 A4 4 0 1 1 10 14 A4 4 0 1 1 10 6 Z M14.2 15.6 L15.6 14.2 L21 19.6 L19.6 21 Z",
    "library" to "M4 4 H7 V20 H4 Z M9 4 H12 V20 H9 Z M14 5 L17 4.2 L21 19 L18.1 19.8 Z",
    "calendar" to "M4 6 H7 V4 H9 V6 H15 V4 H17 V6 H20 V20 H4 Z M6 10 V18 H18 V10 Z",
    "open" to "M11 4 H13 V13 L16.5 9.5 L18 11 L12 17 L6 11 L7.5 9.5 L11 13 Z M4 18 H20 V20 H4 Z",
    "settings" to "M4 6 H13 V4 H16 V6 H20 V8 H16 V10 H13 V8 H4 Z M4 15 H8 V13 H11 V15 H20 V17 H11 V19 H8 V17 H4 Z",
    "play" to "M7 4 L20 12 L7 20 Z", "pause" to "M6 5 H10 V19 H6 Z M14 5 H18 V19 H14 Z",
    "next" to "M5 5 L15 12 L5 19 Z M16 5 H19 V19 H16 Z", "check" to "M4 12.5 L5.8 10.7 L10 14.9 L18.7 6.2 L20.5 8 L10 18.5 Z",
    "grow" to "M3 5 H21 V19 H3 Z M5 7 V17 H19 V7 Z M7 9 H13 V11 H9 V15 H7 Z", "close" to "M6.4 5 L12 10.6 L17.6 5 L19 6.4 L13.4 12 L19 17.6 L17.6 19 L12 13.4 L6.4 19 L5 17.6 L10.6 12 L5 6.4 Z",
    "plus" to "M11 5 H13 V11 H19 V13 H13 V19 H11 V13 H5 V11 H11 Z", "mic" to "M12 3 A3 3 0 0 1 15 6 V11 A3 3 0 0 1 9 11 V6 A3 3 0 0 1 12 3 Z M6 11 H8 A4 4 0 0 0 16 11 H18 A6 6 0 0 1 13 16.9 V20 H11 V16.9 A6 6 0 0 1 6 11 Z",
    "subs" to "M3 5 H21 V19 H3 Z M6 11 V13 H11 V11 Z M13 11 V13 H18 V11 Z M6 14.5 V16.5 H14 V14.5 Z M16 14.5 V16.5 H18 V14.5 Z", "more" to "M4 10 H8 V14 H4 Z M10 10 H14 V14 H10 Z M16 10 H20 V14 H16 Z",
    "up" to "M12 5 L20 17 H4 Z", "down" to "M12 19 L4 7 H20 Z", "left" to "M5 12 L17 4 V20 Z", "right" to "M19 12 L7 20 V4 Z", "ok" to "M12 6 A6 6 0 1 0 12 18 A6 6 0 1 0 12 6 Z",
    "lock" to "M7 10 V7 A5 5 0 0 1 17 7 V10 H19 V20 H5 V10 Z M9.5 10 H14.5 V7 A2.5 2.5 0 0 0 9.5 7 Z",
)
@Composable fun Icon(name: String, color: Color, size: Dp = 22.dp) {
    val path = remember(name) { PathParser().parsePathString(paths.getValue(name)).toPath().apply { fillType = PathFillType.EvenOdd } }
    Canvas(Modifier.size(size)) { val s = this.size.width / 24f; drawScale(s, s, androidx.compose.ui.geometry.Offset.Zero) { drawPath(path, color) } }
}

val posterDp = mapOf("s" to 92, "m" to 112, "l" to 138)
/** A page's own poster size, or Home's when it hasn't been given one. */
fun Settings.poster(page: Choice) = get(page).ifEmpty { get(P.posterSize) }

@Composable fun Poster(t: Title, key: String, settings: Settings, onClick: () -> Unit, modifier: Modifier = Modifier, onLong: (() -> Unit)? = null, onFocus: () -> Unit = {}, first: Boolean = false,
    wide: Boolean = settings[P.backdrops], entry: Entry? = null, caption: String = "", size: String = settings[P.posterSize]) {
    if (t.live) { ChannelTile(androidx.compose.ui.platform.LocalContext.current.applicationContext as App, t, key, onClick, modifier.width(158.dp), onLong, onFocus, first); return }
    val h = posterDp.getValue(size).dp * 1.5f
    val width = if (wide) h * 0.78f * 16 / 9 else h / 1.5f
    val height = if (wide) h * 0.78f else h
    Column(modifier.width(width)) {
        Press(key, onClick, Modifier.size(width, height), onLong, first, round = 5.dp, grow = 1.07f, back = C.fold, ring = true, label = listOf(t.name.raw, caption, entry?.videos?.get(entry.lastVideo)?.let { if (it.watched && entry.next == null && entry.title.type != "series") tr("Watched") else "" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(", "), onFocus = onFocus) {
            T(t.name.raw, Modifier.align(Alignment.Center).padding(8.dp), 14, color = C.dust, lines = 4, center = true)
            val art = if (wide) t.background.ifEmpty { t.poster } else t.poster.ifEmpty { t.background }
            if (art.isNotEmpty()) AsyncImage(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            val p = entry?.videos?.get(entry.lastVideo)
            if (entry != null && entry.title.type != "series" && entry.next == null && p?.watched == true) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).background(LocalAccent.current, RoundedCornerShape(3.dp)).padding(2.dp)) { Icon("check", C.ink, 14.dp) }
            if ((androidx.compose.ui.platform.LocalContext.current.applicationContext as? App)?.see(t) == See.ASK) Box(Modifier.fillMaxSize().background(Color(0x99000000)), Alignment.Center) { Icon("lock", C.linen, 30.dp) }
            if (p?.started == true) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(5.dp).background(Color(0xCC000000))) { Box(Modifier.fillMaxHeight().fillMaxWidth(p.part).background(LocalAccent.current)) }
        }
        if (caption.isNotEmpty() || settings[P.titles] || wide) {
            Spacer(Modifier.height(8.dp))
            T(t.name.raw, size = 14, lines = 1)
            if (caption.isNotEmpty()) T(caption, size = 13, color = C.dust, lines = 1)
        }
    }
}

/** Posters in rows and columns. The chosen row always rests at the top, so going sideways never moves the page and going down moves it by one whole row. */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun PosterGrid(min: Dp, modifier: Modifier = Modifier, state: androidx.compose.foundation.lazy.grid.LazyGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState(), edge: Dp = 32.dp, top: Dp = 10.dp, gap: Dp = 14.dp, content: androidx.compose.foundation.lazy.grid.LazyGridScope.() -> Unit) {
    val rest = with(androidx.compose.ui.platform.LocalDensity.current) { top.toPx() }
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides remember(rest) { RestAt(rest) }) {
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(androidx.compose.foundation.lazy.grid.GridCells.Adaptive(min), modifier, state, PaddingValues(edge, top, 48.dp, 40.dp), horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(18.dp), content = content)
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
@Composable fun NameArt(t: Title, height: Dp, size: Int, modifier: Modifier = Modifier) {
    var ok by remember(t.key, t.logo) { mutableStateOf(t.logo.isNotEmpty() && !t.live) }; val behind = C.curtain
    Box(modifier.height(height).semantics { heading() }, Alignment.CenterStart) {
        if (ok) AsyncImage(coil3.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current).data(t.logo).allowHardware(false).size(640).transformations(Trim).build(), t.name, Modifier.height(height).widthIn(max = 340.dp), alignment = Alignment.CenterStart, contentScale = ContentScale.Fit, onState = { s ->
            if (s is coil3.compose.AsyncImagePainter.State.Error) ok = false
            else if (s is coil3.compose.AsyncImagePainter.State.Success) runCatching { val b = s.result.image.toBitmap(); val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height); if (Plate.behind(px, b.width, b.height, behind.toArgb()) != null) ok = false }
        }) else T((if (t.live) ChannelName.tidy(t.name) else t.name).raw, size = size, weight = FontWeight.Bold, lines = 2)
    }
}

@Composable fun Heading(text: String, modifier: Modifier = Modifier) = T(text, modifier, 18, FontWeight.SemiBold)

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
@Composable fun Panel(onClose: () -> Unit, width: Dp = 460.dp, name: String = "", high: Boolean = false, content: @Composable ColumnScope.() -> Unit) { val leave = leaving(onClose); val veil = LocalVeil.current; DisposableEffect(veil) { veil.menus++; onDispose { veil.menus-- } }; Dialog(leave, DialogProperties(usePlatformDefaultWidth = false)) {
    val frame = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window; SideEffect { frame?.setDimAmount(0f) }
    // Up high, so the TV keyboard doesn't cover what it writes.
    if (high) { val w = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window; val y = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.roundToPx() }; SideEffect { w?.setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL); w?.attributes = w?.attributes?.also { it.y = y } } }
    BackHandler(onBack = leave)
    val come = remember { Animatable(0f) }; LaunchedEffect(Unit) { come.animateTo(1f, Motion.of(280)) }
    Step(null) { Reading { FocusScope { Column(Modifier.graphicsLayer { alpha = come.value; val s = .94f + .06f * come.value; scaleX = s; scaleY = s }.width(width).heightIn(max = 470.dp).clip(RoundedCornerShape(10.dp)).background(C.fold).then(tr(name).let { n -> if (n.isEmpty()) Modifier else Modifier.semantics { paneTitle = n } }).padding(24.dp), content = content) } } }
} }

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
                Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(26.dp)) { if (it.chosen) Icon("check", if (f) C.ink else LocalAccent.current, 17.dp) }
                    Column { T(it.label, color = if (f) C.ink else C.linen, lines = 2); if (it.note.isNotEmpty()) T(it.note, size = 13, color = if (f) C.ink else C.dust, lines = 2) }
                }
            }
        }
    }
}

@Composable fun Confirm(title: String, text: String, yes: String, onClose: () -> Unit, no: String = "Cancel", act: () -> Unit) { val cancel = leaving(onClose); Panel(onClose, name = "${tr(title)}. ${tr(text)}".raw) {
    T(title, size = 20, weight = FontWeight.SemiBold); T(text, Modifier.padding(top = 6.dp, bottom = 18.dp), color = C.dust)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Btn(yes, { onClose(); act() }, main = true, first = true); Btn(no, cancel) }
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
        .border(2.dp, if (focused) LocalAccent.current else C.raised, RoundedCornerShape(6.dp)).background(C.curtain, RoundedCornerShape(6.dp)).padding(14.dp, 12.dp),
        textStyle = TextStyle(C.linen, 18.sp), singleLine = true, cursorBrush = SolidColor(LocalAccent.current),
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
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Btn(save, { onClose(); act(v) }, main = true); Btn("Cancel", cancel) }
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
    Panel(onClose, 400.dp) {
        LaunchedEffect(Unit) { delay(60); runCatching { ask.requestFocus() } }
        Column(Modifier.focusRequester(ask).onPreviewKeyEvent { e ->
            val n = e.nativeKeyEvent; val k = lockKeys[n.keyCode] ?: return@onPreviewKeyEvent false
            if (n.action == android.view.KeyEvent.ACTION_DOWN && n.repeatCount == 0) {
                wrong = ""; got += k.first
                if (got.length == 4) { val r = act(got); got = ""; if (r == null) onClose() else wrong = r }
            }
            true
        }.focusable().semantics { contentDescription = tr("${tr(title).opening}. ${got.length} of 4 pressed") }) {
            T(title, size = 20, weight = FontWeight.SemiBold)
            T(wrong.ifEmpty { "Press four buttons: up, down, left, right or OK. Back cancels." }, Modifier.padding(top = 4.dp, bottom = 16.dp), 14, color = if (wrong.isEmpty()) C.dust else C.bad)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { for (i in 0..3) Box(Modifier.size(64.dp).clip(RoundedCornerShape(6.dp)).background(C.raised), Alignment.Center) {
                val c = got.getOrNull(i)
                if (c != null) Icon(if (show) lockKeys.values.first { it.first == c }.second else "ok", LocalAccent.current, if (show) 28.dp else 18.dp)
            } }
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

/** Runs the phone page for as long as this is on screen. */
@Composable fun PhoneCode(app: App, subs: Boolean = false, page: String = "", onReceive: (FromPhone) -> Unit) {
    val phone = remember { Phone(app, subs) { app.onMain { onReceive(it) } } }
    var url by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { runCatching { phone.start(30_000, true); url = phone.address()?.let { if (page.isEmpty()) it else "$it/$page" } }.onFailure { Log.add("Phone", "${it.message}") }; onDispose { phone.stop() } }
    val u = url
    if (u == null) T("Connect this TV to your network to use your phone.", color = C.dust)
    else Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Qr(u)
        Column(Modifier.widthIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { T("Scan with your phone", size = 18, weight = FontWeight.SemiBold); T("Your phone must be on the same Wi-Fi as the TV. Or open this address:", size = 14, color = C.dust); T(u.removePrefix("http://").raw, size = 14) }
    }
}
