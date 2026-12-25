package app.tandem.tv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import okhttp3.Request
import java.io.IOException

/** The address of a source, for copying or handing on. */
fun link(s: Source): String = when {
    s.url.isNotEmpty() -> s.url
    s.hash.isNotEmpty() -> "magnet:?xt=urn:btih:${s.hash}" + (if (s.filename.isEmpty()) "" else "&dn=${Uri.encode(s.filename)}") + s.trackers.filter { it.startsWith("udp") || it.startsWith("http") }.take(4).joinToString("") { "&tr=${Uri.encode(it)}" }
    else -> s.external
}

/** What can be done with a source, on a long press. */
@Composable fun SourceMenu(app: App, x: Source, minutes: Int, request: PlayRequest, play: (PlayRequest) -> Unit, onClose: () -> Unit) {
    var sub by remember { mutableStateOf("") }; val context = LocalContext.current; val playable = x.torrent || x.url.isNotEmpty()
    fun via(how: String) { onClose(); play(request.copy(via = how, vlc = if (how == "in" || how == "vlc") how == "vlc" else null)) }
    Step(if (sub.isEmpty()) null else ({ sub = "" })) { when (sub) {
        "" -> Pick(x.called(listOfNotNull(request.title.name, request.episode?.code).joinToString("  ")).raw, buildList {
            add(Item("Play") { onClose(); play(request) })
            if (playable) {
                add(Item("Play with", note = "ExoPlayer, VLC, Kodi or another app, just this once") { sub = "with" })
                add(Item("Play on another device", note = "Chromecast, or Kodi in another room") { sub = "device" })
                add(Item("Test the speed", note = "Reads it for about ten seconds") { sub = "speed" })
            }
            add(Item("Copy the link") { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Link", link(x))); sub = "copied" })
            add(Item("Show the link as a code", note = "To open it on your phone") { sub = "code" })
        }, onClose, keep = true)
        "with" -> Pick("Play with", listOf(Item("ExoPlayer") { via("in") }, Item("VLC") { via("vlc") }, Item("Kodi", note = "On this TV") { via("kodi") }) + OtherApps.list(context).map { a -> Item(a.name.raw, note = "Another app on this TV") { via("app:${a.pkg}") } }, onClose, keep = true)
        "device" -> DevicePick(app, onClose) { d -> onClose(); play(request.copy(on = d)) }
        "speed" -> SpeedPanel(app, x, minutes, request, onClose)
        "copied" -> Confirm("Link copied", "Other apps on this TV can paste it now.", "OK", onClose, no = "Close") {}
        "code" -> Panel(onClose, 420.dp) { T("Scan with your phone", size = 20, weight = FontWeight.SemiBold); T(if (x.torrent) "It opens in a torrent app on your phone." else "It opens in your phone's browser.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust); Qr(link(x), 240.dp); Spacer(Modifier.height(14.dp)); Btn("Close", onClose, first = true) }
    } }
}

@Composable private fun SpeedPanel(app: App, x: Source, minutes: Int, r: PlayRequest, onClose: () -> Unit) {
    var text by remember { mutableStateOf(if (x.torrent) "Starting the torrent engine" else "Connecting") }; var speed by remember { mutableDoubleStateOf(-1.0) }; var error by remember { mutableStateOf("") }; var peers by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        try {
            val o = open(app, r.copy(source = x)) { w -> text = if (w.ready) "Reading the film" else "Found ${w.known} people sharing this" }
            try {
                text = "Measuring"
                speed = measure(app, o.url, x.headers) { text = "Measuring, %.0f Mbps so far".format(it) }
                if (o.hash.isNotEmpty()) peers = app.engine.swarm(o.hash).peers
            } finally { withContext(NonCancellable) { if (o.hash.isNotEmpty()) app.engine.drop(o.hash) } }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "This source couldn't be opened." }
    }
    Panel(onClose, 460.dp) {
        T("Speed of this source", size = 20, weight = FontWeight.SemiBold)
        if (speed >= 0) {
            val need = Rank.bitrate(x, minutes)
            T("%.0f Mbps".format(speed), Modifier.padding(top = 12.dp), 32, FontWeight.Bold, LocalAccent.current)
            T(when { need <= 0 -> "The film's own bitrate isn't known, so there's nothing to compare it with."; speed >= need * 1.3 -> "Fast enough. This film needs about %.0f Mbps.".format(need); speed >= need * .9 -> "Only just enough. This film needs about %.0f Mbps, so it may pause now and then.".format(need); else -> "Too slow. This film needs about %.0f Mbps.".format(need) } +
                if (peers > 0) " $peers ${if (peers == 1) "person was" else "people were"} sending it." else "", Modifier.padding(vertical = 12.dp), color = C.dust)
        } else T(error.ifEmpty { text }, Modifier.padding(vertical = 14.dp), color = if (error.isEmpty()) C.dust else C.bad)
        Btn(if (speed >= 0 || error.isNotEmpty()) "Close" else "Cancel", onClose, key = "end", first = true)
    }
}

/** Megabits per second once it has got going. */
private suspend fun measure(app: App, url: String, headers: Map<String, String>, onNow: (Double) -> Unit): Double = withContext(Dispatchers.IO) {
    val call = app.net.client.newBuilder().cache(null).readTimeout(40, java.util.concurrent.TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build())
    val stop = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
    try { call.execute().use { res ->
        if (!res.isSuccessful) throw IOException("The server answered ${res.code}")
        val i = res.body.byteStream(); val b = ByteArray(1 shl 16)
        var n = i.read(b).toLong().coerceAtLeast(0); val begun = System.nanoTime(); var from = begun; var said = begun
        fun rate() = n * 8 / ((System.nanoTime() - from) / 1e9).coerceAtLeast(.05) / 1e6
        var settled = false
        while (System.nanoTime() - begun < 11e9) {
            ensureActive(); val k = i.read(b); if (k < 0) break; n += k; val now = System.nanoTime()
            if (!settled && now - begun > 3e9) { settled = true; n = 0; from = now } // the first seconds are spent finding who's fast
            if (now - said > 5e8) { said = now; onNow(rate()) }
        }
        rate()
    } } finally { stop?.dispose() }
}

/** Finds and lists devices to play on, with a way to type an address for the shy ones. */
@Composable fun DevicePick(app: App, onClose: () -> Unit, onPick: (Device) -> Unit) {
    val found = remember { mutableStateMapOf<String, Device>() }; var adding by remember { mutableStateOf(false) }; var slow by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { val f = Finder(app) { d -> app.onMain { found[d.key] = d } }; f.start(); onDispose { f.stop() } }
    LaunchedEffect(Unit) { delay(6000); slow = true }
    if (adding) { Step({ adding = false }) { AddDevice(app, onClose, onPick) }; return }
    val saved = Device.saved(app.settings); val list = saved + found.values.filter { d -> saved.none { it.key == d.key } }.sortedBy { it.name }
    Pick("Play on", list.map { d -> Item(d.name, note = if (d.name.startsWith(d.what)) "" else d.what) { onPick(d) } } + Item("Add by address") { adding = true }, onClose,
        if (list.isEmpty()) (if (slow) "Nothing answered. Check that it's on and on the same network, or add it by address." else "Looking for devices") else "", keep = true)
}

@Composable fun AddDevice(app: App, onClose: () -> Unit, onAdded: (Device) -> Unit) {
    var kind by remember { mutableStateOf("") }; var d by remember { mutableStateOf<Device?>(null) }; var user by remember { mutableStateOf<String?>(null) }; var bad by remember { mutableStateOf(false) }
    // Each question closes itself before saying what was answered, so closing only counts when nothing followed.
    val scope = rememberCoroutineScope();
    val at = remember { intArrayOf(0) }
    fun closing() { val n = at[0]; scope.launch { delay(80); if (at[0] == n) onClose() } }
    fun done(x: Device) { at[0]++; Device.save(app.settings, x); onAdded(x) }
    when {
        bad -> Step({ at[0]++; bad = false }) { Confirm("That isn't an address", "It looks like 192.168.1.20, which the device shows in its network settings.", "Try again", ::closing) { at[0]++; bad = false } }
        kind.isEmpty() -> Pick("What is it?", listOf(Item("Kodi", note = "Turn on remote control via HTTP in Kodi's settings, under Services and Control") { kind = "kodi" }, Item("Chromecast") { kind = "cast" }), onClose, keep = true)
        d == null -> key("address") { Step({ at[0]++; kind = "" }) { Ask(if (kind == "kodi") "Kodi's address" else "Chromecast's address", "192.168.1.20", ::closing, help = if (kind == "kodi") "Add a port after a colon if you changed it from 8080." else "", save = "Next") { v -> at[0]++; val x = Device.typed(kind, v); if (x == null) bad = true else if (kind == "kodi") d = x else done(x) } } }
        user == null -> key("user") { Step({ at[0]++; d = null }) { Ask("Kodi's user name", "kodi", ::closing, "kodi", "From the same page in Kodi's settings.", "Next") { at[0]++; user = it.trim() } } }
        else -> key("pass") { Step({ at[0]++; user = null }) { Ask("Kodi's password", "Password", ::closing, help = "Leave it empty if Kodi doesn't ask for one.", secret = true) { done(d!!.copy(user = if (it.isEmpty() && user == "kodi") "" else user!!, pass = it)) } } }
    }
}

/** The remote for a film playing somewhere else. The film passes through this TV, so leaving stops it. */
@Composable fun RemoteScreen(app: App, first: PlayRequest, onExit: () -> Unit) {
    var r by remember { mutableStateOf(first) }; var parts by remember { mutableStateOf<List<Segment>>(emptyList()) }; var skipped by remember { mutableStateOf<Set<Segment>>(emptySet()) }
    val d = first.on!!; val s = app.settings; val scope = rememberCoroutineScope()
    var far by remember { mutableStateOf<Far?>(null) }; var st by remember { mutableStateOf(FarState(waiting = true)) }; var note by remember { mutableStateOf("Starting") }; var error by remember { mutableStateOf("") }; var again by remember { mutableIntStateOf(0) }; var ask by remember { mutableStateOf(false) }; var jump by remember { mutableStateOf<Long?>(null) }
    fun request(n: PlayRequest) { r = n }
    fun percent() = if (st.dur > 0) st.pos * 100f / st.dur else 0f
    LaunchedEffect(again) { while (true) {
        error = ""; st = FarState(waiting = true); parts = emptyList(); skipped = emptySet(); var hash = ""; var f: Far? = null; var began = false; var over = false; var ahead: Deferred<PlayRequest?>? = null; val r = r
        fun look() { if (ahead == null && r.episode != null && s[P.nextAuto] && !app.sleepAfter) ahead = app.scope.async { try { nextOf(app, r)?.copy(on = d) } catch (e: IOException) { null } } }
        fun save() { if (began && st.dur > 0 && st.pos > 5_000 && r.title.type != "tv") app.progress(r, r.source, st.pos, st.dur) }
        try {
            note = if (r.source.torrent) "Starting the torrent engine" else "Connecting to ${d.name}"
            val o = open(app, r) { w -> note = if (w.ready) "Connecting to ${d.name}" else "Found ${w.known} people sharing this" }; hash = o.hash
            if (r.source.headers.isNotEmpty()) throw IOException("This source only works on this TV. Try another one.")
            KeepAlive.start(app); app.handedOver = true
            val url = if (o.hash.isNotEmpty()) app.engine.openLan(o.hash, o.file) else o.url
            val place = if (d.kind == "kodi" && !url.contains(".m3u8") && !url.contains(".mpd")) app.kodi.open(r, o, url) else null
            f = if (d.kind == "kodi") KodiFar(app.net, d).also { it.feed = place?.feed.orEmpty() } else CastFar(d); note = "Opening on ${d.name}"
            val saved = app.library[r.title].videos[r.video]?.takeIf { it.started && it.dur != 100_000L }
            f.load(place?.url ?: url, r.title.name, r.episode?.let { "${it.code}  ${it.name}" }.orEmpty(), r.title.poster, mimeOf(o.files.getOrNull(o.file)?.name ?: o.url), if (r.from == 0L || saved == null) 0 else saved.pos)
            far = f; note = ""; var misses = 0; var n = 0; val tongues = (f as? KodiFar)?.let { Tongues(app, r, it) }; var still = 0; suspend fun languages() { try { tongues?.set() } catch (e: IOException) { Log.add("Kodi", "Languages: ${e.message}") } }
            while (true) {
                delay(1000)
                val x = try { f.state().also { misses = 0 } } catch (e: IOException) { if (++misses > 5) throw e; continue }
                if (x.error.isNotEmpty()) throw IOException(x.error)
                // Neither Kodi over the network nor a Chromecast says whether a film ran out or was stopped, but one that ran out was at its end.
                if (x.ended) { over = began && st.dur > 0 && st.dur - st.pos < 15_000; if (over) st = st.copy(pos = st.dur); break }
                if (x.playing && !x.waiting) app.watching(r)
                if (x.dur > 0) { val was = st; st = x; still = if (x.playing && !x.waiting && x.pos == was.pos) still + 1 else 0; if (still == 0) { if (note.isNotEmpty()) note = "" } else if (still % 15 == 6 && o.hash.isNotEmpty()) { val w = app.engine.swarm(o.hash); note = "Waiting for the torrent"; (f as? KodiFar)?.say(tr(note), tr(speedLine(w)), 6000) }
                    if (s[P.prefetchNext] && x.dur - x.pos < 180_000) look()
                    if (!began) { began = true; languages(); if (r.episode != null && s[P.skipIntro] != "off") launch { parts = Skips.find(app, r, x.dur).filter { it.kind != "outro" } }; app.scrobble("start", r, percent()) } else if (was.playing != x.playing && !x.waiting) app.scrobble(if (x.playing) "start" else "pause", r, percent()) } else st = st.copy(waiting = true)
                if (++n % 10 == 0) save(); if (n % 30 == 0) languages()
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "It couldn't be opened there." }
        finally {
            far = null; save(); if (began) app.scrobble("stop", r, percent())
            withContext(NonCancellable) { f?.let { x -> withTimeoutOrNull(4000) { runCatching { x.stop() } }; x.close(); if (d.kind == "kodi") app.kodi.shut() }; app.engine.closeLan(); if (hash.isNotEmpty()) app.engine.drop(hash) }
            KeepAlive.stop(app); app.handedOver = false; if (!over) ahead?.cancel()
        }
        if (error.isNotEmpty()) break
        note = "Next episode"; if (over) look(); val next = if (over) ahead?.await() else null; app.sleepAfter = false
        if (next == null) { onExit(); break }
        this@LaunchedEffect.ensureActive(); request(next)
    } }
    fun act(f: suspend (Far) -> Unit) { val x = far ?: return; scope.launch { runCatching { f(x) }.onFailure { if (it is CancellationException) throw it; Log.add("Devices", "${it.message}") } } }
    fun skip(by: Long) { if (st.dur > 0) jump = ((jump ?: st.pos) + by).coerceIn(0, st.dur - 2000) }
    val part = parts.firstOrNull { it !in skipped && st.playing && st.pos in it.from until it.to - 3000 }
    fun leap(g: Segment) { skipped = skipped + g; st = st.copy(pos = g.to); act { it.seek(g.to) } }
    LaunchedEffect(part) { if (part != null && s[P.skipIntro] == "auto") leap(part) }
    LaunchedEffect(jump) { jump?.let { t -> delay(600); st = st.copy(pos = t); act { it.seek(t) }; delay(900); jump = null } }
    BackHandler { if (error.isNotEmpty()) onExit() else ask = true }
    Box(Modifier.fillMaxSize()) {
        Backdrop(r.title)
        Column(Modifier.align(Alignment.CenterStart).padding(48.dp).widthIn(max = 700.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            T(r.title.name, size = 36, weight = FontWeight.Bold, lines = 2); r.episode?.let { T("${it.code}  ${it.name}", size = 18) }
            if (error.isNotEmpty()) { T(error, Modifier.padding(vertical = 8.dp), color = C.bad); Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { Btn("Choose another source", onExit, main = true, first = true); Btn("Try again", { again++ }) } }
            else {
                T(note.ifEmpty { if (st.waiting) "Buffering on ${d.name}" else if (st.playing) "Playing on ${d.name}" else "Paused on ${d.name}" }, Modifier.spoken(), color = C.dust)
                val pos = jump ?: st.pos
                Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(6.dp).background(C.raised, RoundedCornerShape(3.dp))) { if (st.dur > 0) Box(Modifier.fillMaxHeight().fillMaxWidth((pos.toFloat() / st.dur).coerceIn(0f, 1f)).background(LocalAccent.current, RoundedCornerShape(3.dp))) }
                T(if (st.dur > 0) "${clock(pos)} of ${clock(st.dur)}" else " ", size = 14, color = C.dust)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Btn(if (st.playing) "Pause" else "Play", { val on = !st.playing; st = st.copy(playing = on); act { it.play(on) } }, key = "toggle", icon = if (st.playing) "pause" else "play", main = true, first = true)
                    Btn("Back ${s.label(P.seekBack)}", { skip(-s.int(P.seekBack) * 1000L) }, key = "back"); Btn("Forward ${s.label(P.seekStep)}", { skip(s.int(P.seekStep) * 1000L) }, key = "on"); Btn("Stop", { ask = true })
                    if (part != null && s[P.skipIntro] == "button") Btn(part.name, { leap(part) }, key = "part")
                }
                if (r.source.torrent) T("The film passes through this TV, so keep it switched on.", Modifier.padding(top = 8.dp), 14, color = C.dust)
            }
        }
    }
    if (ask) Confirm("Stop playing on ${d.name}?", "Your place is saved.", "Stop", { ask = false }, no = "Keep playing", act = onExit)
}

/** Newer TVs may send a web link to a stand-in that only says there's no app for it, even with YouTube there. YouTube is then asked by name. */
fun watchClip(context: Context, c: Clip): Boolean = Intent(Intent.ACTION_VIEW, Uri.parse(c.url)).let { i ->
    if (i.resolveActivity(context.packageManager)?.packageName?.endsWith("packagestubs") == true) i.setPackage("com.google.android.youtube.tv")
    runCatching { context.startActivity(i) }.isSuccess }
const val NO_YOUTUBE = "Install YouTube on this TV to watch trailers."

private val clipNames = java.util.concurrent.ConcurrentHashMap<String, String>()
private fun Clip.named() = clipNames[id]?.let { copy(name = it) } ?: this
/** Most add-ons only number the trailers, so YouTube is asked what they're really called. The official one comes first. */
suspend fun nameClips(net: Net, l: List<Clip>): List<Clip> = coroutineScope {
    l.take(12).filter { Regex(".* \\d+").matches(it.name) && it.name.startsWith(it.kind) && !clipNames.containsKey(it.id) }
        .map { c -> async { runCatching { org.json.JSONObject(net.text("https://www.youtube.com/oembed?format=json&url=" + Uri.encode(c.url), 6)).getString("title") }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { clipNames[c.id] = it } } }.awaitAll()
    Clip.order(l.map { it.named() })
}

@Composable fun ClipsScreen(nav: Nav, title: Title, given: List<Clip>) {
    val context = LocalContext.current; var bad by remember { mutableStateOf(false) }
    var clips by remember { mutableStateOf(Clip.order(given.map { it.named() })) }; LaunchedEffect(Unit) { clips = nameClips((context.applicationContext as App).net, given) }
    Box(Modifier.fillMaxSize()) {
        Backdrop(title)
        Column(Modifier.padding(top = 36.dp)) {
            T(title.name, Modifier.padding(horizontal = 48.dp), 26, FontWeight.Bold, lines = 1)
            T(if (bad) NO_YOUTUBE else if ((context.applicationContext as App).settings[P.trailers] == "out") "${clips.size} trailers and clips. They open in YouTube." else "${clips.size} trailers and clips", Modifier.padding(48.dp, 4.dp), 14, color = if (bad) C.bad else C.dust)
            PosterGrid(210.dp, edge = 48.dp, top = 14.dp, gap = 16.dp) {
                itemsIndexed(clips, key = { _, c -> c.id }) { i, c -> Column {
                    Press("clip${c.id}", { bad = !nav.watch(context, c) }, Modifier.fillMaxWidth().aspectRatio(16 / 9f), first = i == 0, round = 5.dp, grow = 1.05f, back = C.fold, ring = true, label = c.name) { AsyncImage(c.still, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    Spacer(Modifier.height(8.dp)); T(c.name, size = 14, lines = 2); if (!c.name.startsWith(c.kind)) T(c.kind, size = 13, color = C.dust, lines = 1)
                } }
            }
        }
    }
}

/** Chooses which other profiles are watching along. */
@Composable fun TogetherPick(app: App, onClose: () -> Unit) {
    var asking by remember { mutableStateOf<Profile?>(null) }
    val p = asking
    if (p != null) Unlock(p, { asking = null }) { app.together += p.id }
    else Pick("Who else is watching?", app.profiles.list.filter { it.id != app.profile?.id }.map { x -> Item(x.name, x.id in app.together, if (x.locked && x.id !in app.together) "Locked" else "") { if (x.id in app.together) app.together -= x.id else if (x.locked) asking = x else app.together += x.id } } + Item("Done", act = onClose),
        onClose, "Their place and what they've watched are saved too, until you change this or switch profile.", keep = true)
}
