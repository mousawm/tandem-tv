package app.tandem.tv

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import coil3.SingletonImageLoader
import coil3.compose.asPainter
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.*

/**
 * How Tandem moves: quick to start and soft to stop. Only light, size and place change, and only when drawing, so a list never shifts because of it and
 * slow TVs keep up. "Remove animations" in Android's settings turns all of it off.
 */
object Motion {
    private val soft = CubicBezierEasing(.16f, 1f, .3f, 1f)
    fun <T> of(ms: Int) = tween<T>(ms, easing = soft)
}

/** A page comes in from where it belongs: closer when going into something (`depth` 1), from the front when coming back (-1), or from below or above beside its neighbours in the menu (`rise`). */
@Composable fun Arrive(depth: Int = 1, rise: Dp = 0.dp, content: @Composable BoxScope.() -> Unit) {
    val at = remember { Animatable(0f) }; val from = remember { if (depth > 0) .965f else if (depth < 0) 1.03f else 1f }; val by = remember { rise }
    LaunchedEffect(Unit) { at.animateTo(1f, Motion.of(420)) }
    Box(Modifier.fillMaxSize().graphicsLayer { val p = at.value; alpha = (p * 1.25f).coerceAtMost(1f); val s = from + (1 - from) * p; scaleX = s; scaleY = s; translationY = by.toPx() * (1 - p) }, content = content)
}

/** For small things that turn up on a page: they lift into place. */
@Composable fun Modifier.rise(by: Dp = 14.dp, ms: Int = 320): Modifier {
    val at = remember { Animatable(0f) }; LaunchedEffect(Unit) { at.animateTo(1f, Motion.of(ms)) }
    return graphicsLayer { alpha = at.value; translationY = (1 - at.value) * by.toPx() }
}

/** Words that follow the highlight fade over to the next ones, and wait out of sight while it hurries along. `key` says when it's about something else. */
@Composable fun <T> Swap(value: T, key: (T) -> Any?, content: @Composable (T) -> Unit) {
    var shown by remember { mutableStateOf(value) }; val light = remember { Animatable(1f) }; val same = key(shown) == key(value)
    LaunchedEffect(key(value)) { if (key(shown) != key(value)) { light.animateTo(0f, tween(90)); shown = value }; light.animateTo(1f, tween(240)) }
    Box(Modifier.graphicsLayer { alpha = light.value }) { content(if (same) value else shown) }
}

/** The light of a placeholder comes and goes while its picture is on the way. */
@Composable fun Modifier.breathing(): Modifier {
    val light = rememberInfiniteTransition(label = "wait").animateFloat(.45f, 1f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), "light")
    return graphicsLayer { alpha = light.value }
}

@Composable fun Spinner(size: Dp = 20.dp) {
    val turn = rememberInfiniteTransition(label = "busy").animateFloat(0f, 360f, infiniteRepeatable(tween(1000, easing = LinearEasing)), "turn"); val accent = LocalAccent.current
    Canvas(Modifier.size(size)) { val w = 2.5.dp.toPx(); drawArc(accent, turn.value, 270f, false, Offset(w / 2, w / 2), Size(this.size.width - w, this.size.height - w), style = Stroke(w, cap = StrokeCap.Round)) }
}

/** Darkens everything behind a menu. Going from one menu to the next keeps it dark, where Android would lighten it for a moment. */
@Stable class Veil { var menus by mutableIntStateOf(0) }
val LocalVeil = staticCompositionLocalOf { Veil() }
@Composable fun Modifier.veiled(veil: Veil): Modifier { val dark = animateFloatAsState(if (veil.menus > 0) .62f else 0f, tween(220), label = "veil"); return drawWithContent { drawContent(); if (dark.value > 0f) drawRect(Color.Black, alpha = dark.value) } }

/** What a film's picture lends its page: a dark colour of its own, and how bright it is where the words go. */
class Tone(val page: Color, val glare: Float) {
    companion object {
        private val known = java.util.concurrent.ConcurrentHashMap<String, Tone>()
        fun had(url: String) = known[url]?.page
        fun of(px: IntArray, w: Int): Tone {
            var r = 0.0; var g = 0.0; var b = 0.0; var all = 0.0; var light = 0.0; var n = 0; val h = px.size / w
            px.forEachIndexed { i, c -> val x = i % w; val y = i / w; val cr = c shr 16 and 255; val cg = c shr 8 and 255; val cb = c and 255; val top = maxOf(cr, cg, cb); val low = minOf(cr, cg, cb)
                // Strong colours say more about a film than its greys. The lower half counts double, since that's what runs into the page.
                val much = (.04 + (top - low) / 255.0) * if (y > h / 2) 2 else 1; r += cr * much; g += cg * much; b += cb * much; all += much
                if (x < w * .45f && y < h * .7f) { light += (.299 * cr + .587 * cg + .114 * cb) / 255; n++ } }
            r /= all; g /= all; b /= all; val top = maxOf(r, g, b).coerceAtLeast(1.0); val low = minOf(r, g, b); val full = ((top - low) / top).toFloat()
            // Same hue, but deep enough for light letters, and never gaudy.
            val keep = minOf(1f, .62f / full.coerceAtLeast(.01f)); fun side(v: Double) = ((top - (top - v) * keep) / top * .165).toFloat().coerceIn(0f, 1f)
            return Tone(Color(side(r), side(g), side(b)), if (n == 0) 0f else (light / n).toFloat())
        }
        suspend fun read(c: android.content.Context, url: String): Tone? = known[url] ?: withContext(Dispatchers.Default) { runCatching {
            val b = ((SingletonImageLoader.get(c).execute(ImageRequest.Builder(c).data(url).size(64).allowHardware(false).build()) as? SuccessResult)?.image?.toBitmap()) ?: return@runCatching null
            val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height); of(px, b.width).also { if (known.size > 300) known.clear(); known[url] = it }
        }.getOrNull() }
    }
}
/** The colour a page takes from a picture, once it's known. */
@Composable fun toneOf(url: String): Color { val c = LocalContext.current; var tone by remember { mutableStateOf(Tone.had(url)) }; LaunchedEffect(url) { tone = if (url.isEmpty()) null else Tone.read(c, url)?.page }; return animateColorAsState(tone ?: C.curtain, tween(500), label = "tone").value }

/** How the large picture is shown: clear, with room for rows below, clear with words at its side, or far back behind a list. */
enum class Look { HOME, PAGE, FAR }
/** The large picture behind Home and behind a title's pages. It lies under all of them, so it stays up while one page gives way to the next. */
@Stable class Stage { var url by mutableStateOf(""); var look by mutableStateOf(Look.HOME); var tone by mutableStateOf<Color?>(null); var glare by mutableFloatStateOf(0f); var owner: Any? = null }
val LocalStage = staticCompositionLocalOf { Stage() }

/** Puts a picture on the stage for as long as this is on screen. On a phone the pages show their own. */
@Composable fun Behind(url: String, look: Look) {
    val stage = LocalStage.current; val me = remember { Any() }
    SideEffect { stage.owner = me; stage.url = url; stage.look = look }
    DisposableEffect(stage) { onDispose { if (stage.owner === me) { stage.owner = null; stage.url = "" } } }
}

private class Shot(val url: String, val art: Painter) { val light = Animatable(0f); val near = Animatable(1f) }

@Composable fun StageView(stage: Stage) {
    val context = LocalContext.current; val shots = remember { mutableStateListOf<Shot>() }; val empty = stage.url.isEmpty()
    val home = animateFloatAsState(if (stage.look == Look.HOME) 1f else 0f, Motion.of(620), label = "home"); val page = animateFloatAsState(if (stage.look == Look.PAGE) 1f else 0f, Motion.of(620), label = "page"); val far = animateFloatAsState(if (stage.look == Look.FAR) 1f else 0f, Motion.of(620), label = "far")
    LaunchedEffect(stage.url) {
        val url = stage.url
        suspend fun dark() { coroutineScope { shots.toList().forEach { s -> launch { s.light.animateTo(0f, tween(260)) } } }; shots.clear() }
        if (url.isEmpty()) { dark(); stage.tone = null; return@LaunchedEffect }
        shots.lastOrNull()?.takeIf { it.url == url }?.let { s -> s.light.animateTo(1f, tween(260)); shots.removeAll { it !== s }; return@LaunchedEffect }
        // The one before stays until this one is ready, but not for long: it belongs to something else.
        val late = launch { delay(500); dark() }; val tone = async { Tone.read(context, url) }
        val size = context.resources.displayMetrics.let { coil3.size.Size(it.widthPixels, it.heightPixels) }
        val art = (SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(url).size(size).build()) as? SuccessResult)?.image?.asPainter(context); val t = tone.await()
        late.cancelAndJoin(); stage.tone = t?.page; stage.glare = t?.glare ?: 0f
        if (art == null) { dark(); return@LaunchedEffect }
        val s = Shot(url, art); shots += s; launch { s.near.animateTo(0f, Motion.of(1600)) }
        s.light.animateTo(1f, tween(420)); shots.removeAll { it !== s }
    }
    val tone = animateColorAsState(stage.tone ?: C.curtain, tween(600), label = "tone"); val glare = animateFloatAsState(stage.glare, tween(600), label = "glare")
    if (empty && shots.isEmpty()) return
    Box(Modifier.fillMaxSize().drawBehind { drawRect(tone.value) }) {
        for (s in shots) Image(s.art, null, Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.ModulateAlpha; alpha = s.light.value; val z = 1 + .04f * s.near.value; scaleX = z; scaleY = z }, Alignment.TopCenter, ContentScale.Crop)
        Box(Modifier.fillMaxSize().drawBehind {
            val c = tone.value; val none = c.copy(alpha = 0f); val g = glare.value
            // Behind the words it's only as dark as this picture needs to be.
            val behind = (.18f + g * 1.25f).coerceAtMost(.86f)
            // The time is in the corner, and it has to be readable on a bright sky too.
            if (home.value > 0) { drawRect(Brush.verticalGradient(0f to c.copy(alpha = .62f), .2f to none), alpha = home.value); drawRect(fade(0f to c.copy(alpha = behind), .30f to c.copy(alpha = behind * .82f), .62f to none), alpha = home.value); drawRect(Brush.verticalGradient(.34f to none, .56f to c.copy(alpha = .62f), .72f to c.copy(alpha = .92f), .94f to c), alpha = home.value) }
            if (page.value > 0) { val b = behind.coerceAtLeast(.68f); drawRect(fade(0f to c.copy(alpha = (b + .16f).coerceAtMost(.94f)), .34f to c.copy(alpha = b), .5f to c.copy(alpha = b * .62f), .74f to none), alpha = page.value); drawRect(Brush.verticalGradient(.5f to none, .74f to c.copy(alpha = .6f), .97f to c.copy(alpha = .97f)), alpha = page.value) }
            if (far.value > 0) drawRect(c, alpha = .88f * far.value)
        })
    }
}
