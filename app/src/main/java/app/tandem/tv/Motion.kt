package app.tandem.tv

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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import coil3.SingletonImageLoader
import coil3.compose.asPainter
import coil3.request.ImageRequest
import coil3.request.SuccessResult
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

/** The large picture behind Home and behind a title's pages. It lies under all of them, so it stays up and only changes its shape while one page gives way to the next. */
@Stable class Stage { var url by mutableStateOf(""); var full by mutableStateOf(false); var owner: Any? = null }
val LocalStage = staticCompositionLocalOf { Stage() }

/** Puts a picture on the stage for as long as this is on screen: over the whole of it, or as on Home, in the upper corner. */
@Composable fun Behind(url: String, full: Boolean) {
    val stage = LocalStage.current; val me = remember { Any() }
    SideEffect { stage.owner = me; stage.url = url; stage.full = full }
    DisposableEffect(stage) { onDispose { if (stage.owner === me) { stage.owner = null; stage.url = "" } } }
}

private class Shot(val url: String, val art: Painter) { val light = Animatable(0f); val near = Animatable(1f) }

@Composable fun StageView(stage: Stage) {
    val context = LocalContext.current; val shots = remember { mutableStateListOf<Shot>() }; val open = remember { Animatable(0f) }; val empty = stage.url.isEmpty()
    LaunchedEffect(stage.full, empty) { if (!empty) { val to = if (stage.full) 1f else 0f; if (shots.none { it.light.value > .05f }) open.snapTo(to) else open.animateTo(to, Motion.of(620)) } }
    LaunchedEffect(stage.url) {
        val url = stage.url
        suspend fun dark() { coroutineScope { shots.toList().forEach { s -> launch { s.light.animateTo(0f, tween(260)) } } }; shots.clear() }
        if (url.isEmpty()) { dark(); return@LaunchedEffect }
        shots.lastOrNull()?.takeIf { it.url == url }?.let { s -> s.light.animateTo(1f, tween(260)); shots.removeAll { it !== s }; return@LaunchedEffect }
        // The one before stays until this one is ready, but not for long: it belongs to something else.
        val late = launch { delay(500); dark() }
        val size = context.resources.displayMetrics.let { coil3.size.Size(it.widthPixels, it.heightPixels) }
        val art = (SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(url).size(size).build()) as? SuccessResult)?.image?.asPainter(context)
        late.cancelAndJoin()
        if (art == null) { dark(); return@LaunchedEffect }
        val s = Shot(url, art); shots += s; launch { s.near.animateTo(0f, Motion.of(1600)) }
        s.light.animateTo(1f, tween(420)); shots.removeAll { it !== s }
    }
    if (shots.isEmpty()) return
    val c = C.curtain; val none = c.copy(alpha = 0f)
    Box(Modifier.fillMaxSize()) { Box(Modifier.align(Alignment.TopEnd).layout { m, k ->
        val o = open.value; val w = (k.maxWidth * (.8f + .2f * o)).toInt(); val h = 400.dp.roundToPx().let { it + (k.maxHeight - it) * o }.toInt(); val p = m.measure(Constraints.fixed(w, h)); layout(w, h) { p.place(0, 0) }
    }.clipToBounds()) {
        for (s in shots) Image(s.art, null, Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.ModulateAlpha; alpha = s.light.value; val z = 1 + .04f * s.near.value; scaleX = z; scaleY = z }, Alignment.TopCenter, ContentScale.Crop)
        // Its edges stay soft for as long as they can be seen.
        Box(Modifier.fillMaxSize().graphicsLayer { val o = open.value; alpha = if (o <= 0f || o >= 1f) 0f else ((1 - o) * 30).coerceAtMost(1f) }.background(fade(0f to c, .2f to none)).background(Brush.verticalGradient(.78f to none, 1f to c)))
        // As on Home: the picture runs out toward the words and the rows.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1 - open.value }.background(fade(.01f to c, .28f to c.copy(alpha = .78f), .75f to none)).background(Brush.verticalGradient(.2f to none, .56f to c.copy(alpha = .72f), .98f to c)))
        // As on a title's pages: all of it, with the words on top.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = open.value }.background(fade(0f to c.copy(alpha = .97f), .55f to c.copy(alpha = .82f), 1f to c.copy(alpha = .45f))).background(Brush.verticalGradient(.3f to none, .85f to c)))
    } }
}
