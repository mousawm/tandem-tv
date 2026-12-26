@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.tandem.tv

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import androidx.media3.common.C as M

/** Two channels to watch at once. `second` says which has the sound, `large` which is drawn larger, if any. */
class Two(first: Title, other: Title) {
    val shown = mutableStateListOf(first, other); var second by mutableStateOf(false); var large by mutableStateOf<Boolean?>(null)
}

/** The channels to offer first: watched lately, favourites, then the list someone was in. */
fun beside(app: App, t: Title, line: List<Title> = app.live.line): List<Title> = (Live.recent(app.settings) + Live.favourites(app.settings) + line).distinctBy { it.key }.filter { it.key != t.key && it.type == "tv" && app.mayShow(it) && app.live.still(it) }.take(300)
@Composable fun Beside(app: App, t: Title, onClose: () -> Unit, line: List<Title> = app.live.line, pick: (Title) -> Unit) = remember { beside(app, t, line) }.let { l -> Pick("Beside ${ChannelName.tidy(t.name).raw}", l.map { x -> Item(ChannelName.tidy(x.name).raw) { pick(x) } }, onClose, if (l.isEmpty()) "Add more channels first." else "Many TV providers allow one stream at a time. Then only one of the two will play.", keep = true) }

@Composable fun PairScreen(app: App, nav: Nav, two: Two) {
    val tall = Form.phone; val line = remember { app.live.line.filter { it.type == "tv" } }; var menu by remember { mutableStateOf("") }
    val players = remember { mutableStateMapOf<Int, ExoPlayer>() }; val at = if (two.second) 1 else 0
    // Out of sight both stop. A channel goes on without waiting, so coming back starts them again where they are by then.
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current; var seen by remember { mutableStateOf(life.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(life) { val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) seen = false else if (e == Lifecycle.Event.ON_START) seen = true }; life.lifecycle.addObserver(o); onDispose { life.lifecycle.removeObserver(o) } }
    DisposableEffect(Unit) { app.playing = true; onDispose { app.playing = false; app.status.film(null) } }
    val loud = players[at]; LaunchedEffect(loud) { app.status.film(loud) }
    LaunchedEffect(Unit) { while (true) { delay(1000); players[if (two.second) 1 else 0]?.takeIf { it.isPlaying }?.let { app.watching(two.shown[if (two.second) 1 else 0]) }; if (app.sleepAt in 1..System.currentTimeMillis()) { app.sleepAt = 0; nav.back() } } }
    fun zap(by: Int) { val i = line.indexOfFirst { it.key == two.shown[at].key }; if (line.size > 2) { var n = i; do n = (n + by).mod(line.size) while (line[n].key == two.shown[1 - at].key); two.shown[at] = line[n] } }

    @Composable fun half(i: Int, m: Modifier) = Column(m, verticalArrangement = Arrangement.spacedBy(12.dp)) { val t = two.shown[i]; val mine = two.second == (i == 1)
        val on by produceState<Programme?>(null, t.key) { value = null; while (true) { value = app.live.now(t); delay(60_000) } }
        Box(Modifier.fillMaxWidth().aspectRatio(16 / 9f).background(Color.Black)) {
            if (seen) Half(app, t, mine) { p -> if (p == null) players -= i else players[i] = p }
            Press("half$i", { if (mine) menu = "options" else two.second = i == 1 }, Modifier.fillMaxSize(), { two.second = i == 1; menu = "options" }, first = i == at, round = 2.dp, backFocused = Color.Transparent, ring = true, label = ChannelName.tidy(t.name), on = mine, onFocus = { two.second = i == 1 }) {}
        }
        Row(Modifier.padding(horizontal = if (tall) wideSide else 0.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (mine) Icon("sound", LocalAccent.current, 20.dp)
            Column { T(ChannelName.tidy(t.name).raw, size = 17, weight = FontWeight.SemiBold, color = if (mine) C.linen else C.dust, lines = 1); T((on?.name ?: " ").raw, size = 14, color = C.dust, lines = 1) }
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e -> val n = e.nativeKeyEvent
        val by = when (n.keyCode) { KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> 1; KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> -1; else -> 0 }
        if (by == 0 || menu.isNotEmpty()) false else { if (n.action == KeyEvent.ACTION_DOWN && n.repeatCount == 0) zap(by); true }
    }, Alignment.Center) {
        // The pictures only move, they are never made anew: that would start both over.
        val one = two.large?.let { if (it) 1f else 2f } ?: 1f; val other = two.large?.let { if (it) 2f else 1f } ?: 1f
        if (tall) Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(28.dp)) { half(0, Modifier.fillMaxWidth()); half(1, Modifier.fillMaxWidth()) }
        else Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) { half(0, Modifier.weight(one)); half(1, Modifier.weight(other)) }
    }
    val t = two.shown[at]
    if (menu == "options") Pick(ChannelName.tidy(t.name).raw, listOfNotNull(
        Item("Full screen") { menu = ""; nav.swap(Route.Tune(t)) }, Item("Change the channel") { menu = "channels" },
        if (tall) null else if (two.large == two.second) Item("Same size") { two.large = null; menu = "" } else Item("Make this one larger") { two.large = two.second; menu = "" },
        Item("Stop") { menu = ""; nav.back() }), { menu = "" }, "Left and right move the sound. Up and down change the channel.".takeIf { Form.tv }.orEmpty(), keep = true)
    if (menu == "channels") Step({ menu = "options" }) { Pick("Channels", beside(app, t).filter { it.key != two.shown[1 - at].key }.map { x -> Item(ChannelName.tidy(x.name).raw) { two.shown[at] = x; menu = "" } }, { menu = "" }, keep = true) }
}

/** One of the two pictures. Only the one with the sound decodes any: sound that goes straight to a receiver can't be turned down. */
@Composable private fun Half(app: App, t: Title, sound: Boolean, onPlayer: (ExoPlayer?) -> Unit) {
    val context = LocalContext.current; var player by remember { mutableStateOf<ExoPlayer?>(null) }; var bad by remember { mutableStateOf("") }; var wait by remember { mutableStateOf(true) }; val loud by rememberUpdatedState(sound)
    fun hear(p: ExoPlayer, on: Boolean) { p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(M.TRACK_TYPE_AUDIO, !on).build(); p.setAudioAttributes(p.audioAttributes, on) }
    LaunchedEffect(player, sound) { player?.let { hear(it, sound) } }

    /** Plays until something goes wrong, and says what. */
    suspend fun run(url: String, headers: Map<String, String>, setup: Decoding, hls: Boolean): Fault {
        val p = Players.build(context, app, headers, setup, live = true, half = true); val done = CompletableDeferred<Fault>()
        try {
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) { wait = state == Player.STATE_BUFFERING; if (state == Player.STATE_READY) bad = ""; if (state == Player.STATE_ENDED) done.complete(Fault("The channel stopped.", code = "ENDED")) }
                override fun onTracksChanged(x: Tracks) { Faults.noPicture(x)?.let { done.complete(it) } }
                override fun onPlayerError(e: PlaybackException) { if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) { p.seekToDefaultPosition(); p.prepare() } else done.complete(Faults.of(e)) }
            })
            p.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(if (hls) MimeTypes.APPLICATION_M3U8 else null).setMediaMetadata(MediaMetadata.Builder().setTitle(t.name).build()).build())
            hear(p, loud); p.playWhenReady = true; p.prepare(); player = p; onPlayer(p)
            return done.await()
        } finally { player = null; onPlayer(null); p.release() }
    }
    LaunchedEffect(t.key) {
        // Someone who's passing channels gets none of them until they stop at one.
        wait = true; bad = ""; delay(350); var tries = 0
        while (true) {
            val r = try { app.live.request(t, app.settings) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            var last: Fault? = null; val from = System.currentTimeMillis()
            for (x in r?.let { listOf(it.source) + it.others }.orEmpty().filter { !it.torrent && it.external.isEmpty() }.take(4)) {
                var setup = Decoding(); var hls = false; val o = Opened(x.url, "", -1, emptyList())
                while (true) {
                    val f = run(x.url, x.headers, setup, hls); last = f; wait = true
                    if (!hls && f.code.startsWith("PARSING") && Faults.mayBePlaylist(o)) { hls = true; continue }
                    setup = setup.after(f, app.settings[P.tunnel], app.settings[P.dvFallback], app.settings[P.softAudio] == "app", Faults.others(f, setup)) ?: break
                }
                Log.add("Two channels", "${ChannelName.tidy(t.name)}: ${last?.message} (${last?.code})")
            }
            // A stream that broke off after a while is worth asking for again. One that never came isn't, for long.
            tries = if (System.currentTimeMillis() - from > 60_000) 0 else tries + 1; wait = false
            bad = if (last == null) "This channel isn't available right now." else if (last.decoding) "${last.message} It may not manage two pictures at once." else last.message
            if (tries > 3) awaitCancellation(); delay(3000L * tries + 1000); wait = true
        }
    }
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        AndroidView({ c -> PlayerView(c).apply { useController = false; setShutterBackgroundColor(android.graphics.Color.BLACK); keepScreenOn = true; isFocusable = false; descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS } }, Modifier.fillMaxSize()) { v -> v.player = player }
        if (bad.isNotEmpty()) T(bad, Modifier.background(Color(0xB3000000)).padding(20.dp, 12.dp).spoken(), 15, center = true, lines = 5) else if (wait) Spinner(28.dp)
    }
}
