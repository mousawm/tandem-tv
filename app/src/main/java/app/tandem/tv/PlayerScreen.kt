package app.tandem.tv

import android.app.Activity
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import okhttp3.Request
import androidx.media3.common.C as M


/** Turns a source into an address a player can open. */
class Opened(val url: String, val hash: String, val file: Int, val files: List<TorrentFile>)

/** `during` is the torrent of the film that's playing meanwhile, when this is only getting the next one ready. Nothing may disturb that one. */
suspend fun open(app: App, r: PlayRequest, during: String? = null, onSwarm: (Swarm) -> Unit): Opened {
    val s = r.source; if (during == null) app.leaving?.join()
    if (!s.torrent) { if (during == null) app.engine.cool(); return Opened(s.url, "", -1, emptyList()) }
    if (during == null) app.engine.freshen()
    val hash = app.engine.add(magnet = s.url.takeIf { it.startsWith("magnet:") }.orEmpty(), hash = s.hash, trackers = s.trackers, torrent = r.torrent)
    if (during == null) { app.engine.asked = hash; if (app.engine.warm == hash) app.engine.warm = "" else app.engine.cool() }
    try {
        val end = System.currentTimeMillis() + 90_000
        var w = app.engine.swarm(hash)
        while (!w.ready) {
            onSwarm(w)
            if (System.currentTimeMillis() > end || w.known == 0 && System.currentTimeMillis() > end - 50_000) throw java.io.IOException(if (w.known == 0) "Nobody is sharing this torrent right now." else "Couldn't read this torrent from the people sharing it.")
            delay(400); w = app.engine.swarm(hash)
        }
        onSwarm(w)
        val videos = w.files.filter { it.video }
        val f = when {
            s.fileIndex in w.files.indices && w.files[s.fileIndex].video -> s.fileIndex
            r.episode != null && !r.episode.loose && videos.size > 1 -> Parse.episodeFile(videos.map { it.index to it.path }, r.episode.season, r.episode.number)
                ?: videos.firstOrNull { s.filename.isNotEmpty() && it.name == s.filename }?.index ?: throw java.io.IOException("${r.episode.code} isn't in this torrent.")
            else -> videos.maxByOrNull { it.size }?.index
        } ?: throw java.io.IOException("There's no video in this torrent.")
        return Opened(app.engine.streamUrl(hash, f), hash, f, w.files)
    } catch (e: Throwable) { if (hash != during && (during == null || hash != app.engine.asked)) withContext(NonCancellable) { app.engine.drop(hash) }; throw e }
}

/** Opens the next episode and loads its beginning, so it can start right away. When its source doesn't work this finds one that does. `during` is the torrent that's playing now. */
suspend fun ready(app: App, n: PlayRequest, during: String): PlayRequest {
    if (!app.settings[P.prefetchNext]) return n
    for (x in (listOf(n.source) + n.others.filter { it.external.isEmpty() }).take(3)) {
        val r = if (x === n.source) n else n.copy(source = x, others = n.others - x)
        if (!x.torrent) return r
        try { val o = open(app, r, during) {}; if (o.hash != during) app.engine.warm = o.hash; app.engine.ahead(o.hash, o.file); return r }
        catch (e: java.io.IOException) { Log.add("Player", "Next episode: ${e.message}") }
    }
    return n
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable fun PlayerScreen(app: App, request: PlayRequest, onNext: (PlayRequest) -> Unit, onExit: () -> Unit, /** Only the picture, in a corner: no controls, no choices. */ tiny: Boolean = false, onCast: ((PlayRequest, Device) -> Unit)? = null, onBeside: (Title) -> Unit = {}, onShrink: () -> Unit = {}) {
    val context = LocalContext.current
    val s = app.settings
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf(request.source) }
    val tried = remember { mutableSetOf<String>() }
    var opened by remember { mutableStateOf<Opened?>(null) }
    var player by remember { mutableStateOf<Player?>(null) }
    var swarm by remember { mutableStateOf<Swarm?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf("") }
    var buffering by remember { mutableStateOf(true) }
    var playing by remember { mutableStateOf(false) }; SideEffect { app.playing = playing }; DisposableEffect(Unit) { onDispose { app.playing = false } }
    var began by remember { mutableStateOf(false) }
    var pos by remember { mutableLongStateOf(0L) }; var dur by remember { mutableLongStateOf(0L) }; var ahead by remember { mutableLongStateOf(0L) }
    var controls by remember { mutableStateOf(true) }; var touched by remember { mutableLongStateOf(0L) }
    var scrub by remember { mutableStateOf<Long?>(null) }
    var panel by remember { mutableStateOf("") }
    var cues by remember { mutableStateOf<List<androidx.media3.common.text.Cue>>(emptyList()) }
    var side by remember { mutableStateOf<SideSub?>(null) }; var shift by remember { mutableLongStateOf(0L) }
    var second by remember { mutableStateOf<SideSub?>(null) }; var topShift by remember { mutableLongStateOf(0L) } // shown at the top
    var found by remember { mutableStateOf<List<ExtraSub>>(emptyList()) }; var own by remember { mutableStateOf(OwnSubs.list(app, request.video)) }
    val dials = remember { Dials() }; var topCues by remember { mutableStateOf<List<androidx.media3.common.text.Cue>>(emptyList()) }; var topIn by remember { mutableStateOf("") } // a second track from inside the video
    var fixing by remember { mutableStateOf("") }; val fixer = remember { arrayOf<Job?>(null) }
    var segments by remember { mutableStateOf<List<Segment>>(emptyList()) }; var skipped by remember { mutableStateOf<Segment?>(null) }
    val pace = remember { Pace() }; var slow by remember { mutableStateOf(false) }
    var previews by remember { mutableStateOf<Previews?>(null) }; var picture by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var sleepy by remember { mutableStateOf(false) }; var on by remember { mutableStateOf<Programme?>(null) }
    var fit by remember { mutableStateOf(s[P.fit]) }; var speed by remember { mutableFloatStateOf(1f) }
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var next by remember { mutableStateOf<PlayRequest?>(null) }; var nextLooked by remember { mutableStateOf(false) }; var nextHidden by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf(request.title.type == "tv") } // a channel: no length, no place to come back to
    val keep = remember { arrayOf("") } // a torrent the next request still needs
    val ep = request.episode

    fun save(force: Boolean = false) {
        val p = player ?: return
        val d = p.duration.takeIf { it > 0 } ?: return
        if (live || !began || (!force && p.currentPosition < 5_000)) return
        app.progress(request, source, p.currentPosition, d)
    }
    fun percent(): Float = player?.let { p -> if (p.duration > 0) p.currentPosition * 100f / p.duration else 0f } ?: 0f

    var chosen by remember { mutableStateOf(request.vlc ?: (s.player(request.title) == "vlc")) } // VLC rather than ExoPlayer
    val vlc = player as? VlcPlayer
    var audioShift by remember { mutableLongStateOf(0L) }
    val restart = remember { arrayOf<CompletableDeferred<Fault>?>(null) }
    /** Reopens the same file at the same place. */
    fun reopen(note: String) { restart[0]?.complete(Fault(note, code = "REOPEN")) }

    // Where to carry on when changing decoder or source.
    val carry = remember { longArrayOf(-1L) }

    fun failed(f: Fault) {
        // Another torrent wouldn't be any safer.
        if (f.code == "VPN") { error = f.message; return }
        tried += source.key
        val another = if (s[P.autoRetry] && tried.size < 4) request.others.firstOrNull { it.key !in tried && it.external.isEmpty() } else null
        Log.add("Player", "${f.message} (${listOf(source.addon, f.code, f.decoder).filter { it.isNotEmpty() }.joinToString()})")
        if (another != null) { note = "${f.message} Trying the next source."; source = another }
        else error = if (tried.size > 1) "Tried ${tried.size} sources. The last one: ${f.message}" else f.message
    }
    fun swapSlow() {
        slow = false; pace.forget(); tried += source.key
        lighter(source, request.others.filter { it.key !in tried && it.external.isEmpty() })?.let { x -> player?.let { p -> if (p.currentPosition > 0) carry[0] = p.currentPosition }; save(true); note = "That source was too slow. Trying another."; source = x }
    }

    /** Plays until something goes wrong, and says what. Never returns while all is well. */
    suspend fun run(o: Opened, setup: Decoding, useVlc: Boolean, hls: Boolean): Fault = coroutineScope {
        val p: Player = if (useVlc) VlcPlayer(context, s, source.headers) else Players.build(context, app, source.headers, setup, live, dials) { topCues = it }
        app.status.film(p)
        try {
            val saved = app.library[request.title].videos[request.video]
            var fraction = -1f; var begin = M.TIME_UNSET
            if (live) begin = M.TIME_UNSET
            else if (carry[0] > 0) begin = carry[0]
            else if (request.from > 0) begin = request.from
            else if (request.from < 0 && saved?.started == true) { if (saved.rough) fraction = saved.part else begin = (saved.pos - 3_000).coerceAtLeast(0) }
            val done = CompletableDeferred<Fault>(); restart[0] = done
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    buffering = state == Player.STATE_BUFFERING
                    if (state == Player.STATE_READY && !done.isCompleted) {
                        if (fraction > 0 && p.duration > 0) { p.seekTo((p.duration * fraction).toLong()); fraction = -1f }
                        if (!began) { began = true; note = ""; touched = System.currentTimeMillis(); app.scrobble("start", request, percent()) }
                    }
                    if (state == Player.STATE_ENDED) ended = true
                    // The remote's Stop key, or a smart home, stops the player itself. Nothing is left to show then.
                    if (state == Player.STATE_IDLE && player === p && p.playerError == null && !done.isCompleted) launch(scope.coroutineContext) { onExit() }
                }
                override fun onIsPlayingChanged(on: Boolean) { playing = on; if (began && !on && !ended) save() }
                override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) { if (began) app.scrobble(if (on) "start" else "pause", request, percent()) }
                override fun onCues(g: androidx.media3.common.text.CueGroup) { if (side == null) cues = g.cues }
                override fun onTracksChanged(t: Tracks) { tracks = t; if (!useVlc) Faults.noPicture(t)?.let { done.complete(it) } }
                override fun onPlayerError(e: PlaybackException) {
                    // Paused for longer than the channel keeps: go back to what's on now.
                    if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) { p.seekToDefaultPosition(); p.prepare() } else done.complete(Faults.of(e))
                }
            })
            p.setMediaItem(MediaItem.Builder().setUri(o.url).setMimeType(if (hls) MimeTypes.APPLICATION_M3U8 else null).setMediaMetadata(MediaMetadata.Builder().setTitle(request.title.name).setSubtitle(ep?.let { it.label }).setArtworkUri(android.net.Uri.parse(request.title.poster)).build()).build(), begin) // a seek made before this would be forgotten
            p.playWhenReady = true; p.prepare(); player = p
            launch { // clock, side subtitles, progress and the swarm display
                var n = 0; val stall = Stall()
                // A sleep timer that ran out while nothing was playing has done its job.
                if (app.sleepAt in 1 until System.currentTimeMillis() - 60_000) app.sleepAt = 0
                while (true) {
                    if (n % 10 == 0) {
                        if (p.isPlaying) app.watching(request.title)
                        if (o.hash.isNotEmpty() && app.engine.exposed) done.complete(Fault(NoVpn().message!!, code = "VPN"))
                        if (began && !live && !slow && s[P.slow] != "off" && pace.check(android.os.SystemClock.elapsedRealtime(), p.playbackState == Player.STATE_BUFFERING && p.playWhenReady) && tried.size < 4 && request.others.any { it.key !in tried && it.key != source.key && it.external.isEmpty() }) {
                            Log.add("Player", "Too slow (${source.addon})"); if (s[P.slow] == "auto") launch(scope.coroutineContext) { swapSlow() } else { slow = true; pace.forget() }
                        }
                        val end = app.sleepAt
                        if (end > 0) { val to = end - System.currentTimeMillis(); sleepy = to < 60_000 && p.playWhenReady; if (to <= 0) { app.sleepAt = 0; p.pause(); save(true); launch(scope.coroutineContext) { onExit() } } } else sleepy = false
                    }
                    if (!live && began && (p.isCurrentMediaItemLive || o.hash.isEmpty() && p.playbackState == Player.STATE_READY && p.duration <= 0 && p.currentPosition > 3_000)) live = true
                    pos = p.currentPosition; dur = p.duration.coerceAtLeast(0); ahead = p.bufferedPosition
                    side?.let { cues = it.at(p.currentPosition - shift) }
                    if (n % 10 == 0 && o.hash.isNotEmpty()) launch { runCatching { app.engine.swarm(o.hash) }.getOrNull()?.let { w ->
                        swarm = w
                        // Waiting on the player itself doesn't count, only on parts nobody has sent.
                        val waiting = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady && w.ahead < 2_000_000
                        if (stall.check(android.os.SystemClock.elapsedRealtime(), waiting, w.downloaded, if (began) Stall.PLAYING else Stall.STARTING)) done.complete(Fault("Nobody is sending this torrent right now.", code = "STALLED"))
                    } }
                    if (n % 100 == 99 && p.isPlaying) save()
                    if (n % 50 == 49 && p is VlcPlayer && p.pictureless) done.complete(Fault("This file has no picture.", code = "NO_PICTURE"))
                    n++; delay(100)
                }
            }
            if (s[P.frameRate]) launch {
                fun fps() = if (p is ExoPlayer) p.videoFormat?.frameRate else p.currentTracks.groups.firstOrNull { it.type == M.TRACK_TYPE_VIDEO }?.getTrackFormat(0)?.frameRate
                while (fps() == null) delay(200)
                val a = context as Activity
                @Suppress("DEPRECATION") Players.modeFor(a.windowManager.defaultDisplay, fps() ?: 0f)?.let { m -> p.pause(); a.window.attributes = a.window.attributes.apply { preferredDisplayModeId = m }; delay(2000); p.play() }
            }
            val f = done.await()
            if (!live && began && p.currentPosition > 0) carry[0] = p.currentPosition // a source that never played says nothing about the place
            f
        } finally {
            coroutineContext.cancelChildren(); restart[0] = null
            save(true)
            if (began) app.scrobble("stop", request, percent())
            player = null; app.status.film(null); p.release()
        }
    }

    LaunchedEffect(scrub) { if (scrub != null) pace.jumped(android.os.SystemClock.elapsedRealtime()) }
    // Open the source and play it, changing decoder when one fails. Changing `source` starts this over.
    LaunchedEffect(source) {
        buffering = true; began = false; ended = false; error = null; side = null; second = null; cues = emptyList(); topCues = emptyList(); topIn = ""; dials.top = null; fixer[0]?.cancel(); fixing = ""; pace.forget(); slow = false; shift = 0; topShift = 0
        val o = try { open(app, request.copy(source = source, torrent = if (source.key == request.source.key) request.torrent else null)) { swarm = it } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { failed(Fault(e.message ?: "This source couldn't be opened.", code = if (e is NoVpn) "VPN" else "")); return@LaunchedEffect }
        opened = o; if (!live && s[P.previews]) previews = Previews(app, o, source.headers)
        try {
            var setup = Decoding(); var useVlc = chosen; var hls = false
            while (true) {
                val f = run(o, setup, useVlc, hls)
                fun again(why: String) { note = why; buffering = true; began = false; ended = false; cues = emptyList(); topCues = emptyList(); topIn = ""; dials.top = null }
                if (f.code == "REOPEN") { useVlc = chosen; again(f.message); continue }
                // Channel addresses often don't say they're a playlist, and ExoPlayer has to be told.
                if (!useVlc && !hls && f.code.startsWith("PARSING") && Faults.mayBePlaylist(o)) { hls = true; again(""); continue }
                val next = if (useVlc) null else setup.after(f, s[P.tunnel], s[P.dvFallback], s[P.softAudio] == "app", Faults.others(f, setup))
                // VLC decodes big files in software when the TV can't, which is too slow while other sources are left.
                val alone = request.others.none { it.key !in tried && it.key != source.key && it.external.isEmpty() }
                if (next == null && !useVlc && s[P.vlcBackup] && f.vlcMightPlay && (f.pixels <= Faults.SOFTWARE_PIXELS || alone)) {
                    Log.add("Player", "${f.message} (${f.code} ${f.decoder}) Handing over to VLC"); useVlc = true; again("ExoPlayer couldn't play this file. Trying VLC."); continue
                }
                if (next == null) { failed(f); break }
                Log.add("Player", "${f.message} (${f.code} ${f.decoder}) Retrying with $next")
                setup = next; again("This TV had trouble with the ${if (f.audio) "sound" else "picture"}. Trying another way to play it.")
            }
        } finally {
            opened = null; previews?.close(); previews = null; picture = null
            if (o.hash.isNotEmpty() && keep[0] != o.hash) app.scope.launch { app.engine.drop(o.hash) }
        }
    }
    DisposableEffect(Unit) { onDispose { (context as Activity).window.let { w -> w.attributes = w.attributes.apply { preferredDisplayModeId = 0 } }; app.publishWatchNext() } }

    if (request.video.startsWith("rec:")) DisposableEffect(request.video) { val id = request.video.drop(4); app.plans.open = id; onDispose { if (app.plans.open == id) app.plans.open = ""; app.plans.tidy() } }

    // Pause when the app is left.
    val screen = remember { arrayOf<org.videolan.libvlc.util.VLCVideoLayout?>(null) }
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(life) { val o = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) { player?.pause(); save(); (player as? VlcPlayer)?.detach() } else if (e == androidx.lifecycle.Lifecycle.Event.ON_START) screen[0]?.let { (player as? VlcPlayer)?.attach(it) } }; life.lifecycle.addObserver(o); onDispose { life.lifecycle.removeObserver(o) } }

    /** Reads a subtitle file from an address or from this TV. */
    suspend fun text(url: String, lang: String): String = SideSub.decode(withContext(Dispatchers.IO) {
        if (url.startsWith("/")) java.io.File(url).readBytes()
        else app.net.client.newBuilder().readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).build()).execute().use { r -> if (!r.isSuccessful) throw java.io.IOException("the server answered ${r.code}"); r.body.bytes() }
    }, lang)
    fun say(what: String, ms: Long = 4000) { scope.launch { note = what; delay(ms); if (note == what) note = "" } }
    suspend fun couldnt(label: String, e: Exception) { note = "Couldn't load ${label.raw}. ${e.message}"; Log.add("Subtitles", "Couldn't load $label: ${e.message}"); delay(4000); note = "" }

    fun move(x: SideSub, f: Align.Fix) {
        if (side !== x) return
        if (f.scale != 1.0) side = x.paced(f.scale); shift = f.shift
        Log.add("Subtitles", "Moved ${f.shift} ms, speed ${"%.4f".format(java.util.Locale.US, f.scale)}, fit ${"%.2f".format(java.util.Locale.US, f.fit)}")
        if (kotlin.math.abs(f.shift) >= 300 || f.scale != 1.0) say(if (f.scale != 1.0) "Subtitles put back in step" else "Subtitles moved ${"%.1f".format(kotlin.math.abs(f.shift) / 1000.0)} seconds ${if (f.shift > 0) "later" else "earlier"}")
    }
    /** Puts a subtitle file in step, by a file made for this very video or else by listening for voices. */
    fun fix(x: SideSub, asked: Boolean) {
        fixer[0]?.cancel(); fixing = ""; dials.ear.on = false
        fixer[0] = scope.launch { var along: Along? = null; var after: Job? = null; try {
            found.firstOrNull { it.exact && !it.url.endsWith("#${x.label}") && langName(it.lang) != x.label }?.let { g -> runCatching { withContext(Dispatchers.Default) { Align.toLines(SideSub.parse("", text(g.url, g.lang)).lines, x.lines) } }.getOrNull()?.takeIf { it.sure }?.let { f -> move(x, f); fixing = "In step with a file made for this video"; return@launch } }
            if (vlc != null) {
                // A torrent is already here, so reading it twice is free. A file on a website would be downloaded twice, so only when asked.
                while (!began) delay(500); val o = opened ?: return@launch; if (!asked && o.hash.isEmpty()) return@launch
                val a = Along(app, o.url, if (o.hash.isEmpty()) source.headers else emptyMap(), s[P.audioLang], dials.ear, vlc.currentPosition); along = a; after = launch { while (true) { a.follow(vlc.currentPosition); delay(500) } }
            }
            dials.ear.on = true; var deaf = 0; var last: Long? = null; val start = dials.ear.heardMs
            while (true) {
                delay(5000); val heard = dials.ear.heardMs
                if (along != null && (along.failed || !dials.ear.able && ++deaf > 6)) { fixing = "Couldn't listen to this file. Set it by hand."; return@launch }
                if (along != null && !dials.ear.able) continue
                if (!dials.ear.able) { if (asked) fixing = "The sound goes straight to your receiver, so the app can't listen. Set it by hand."; if (began && !buffering) return@launch; continue }
                fixing = "Listening for voices, ${clock(heard)} so far"
                if (heard < 150_000 || (heard / 5000) % 4 != 0L) continue
                val (v, seen, from) = dials.ear.voices() ?: continue
                val f = withContext(Dispatchers.Default) { Align.toSound(v, seen, from, x.lines) }
                // The same answer twice, so one odd scene can't move them.
                if (f.sure && last != null && kotlin.math.abs(last - f.shift) <= 300) { if (kotlin.math.abs(f.shift - shift) >= 400) move(x, f); fixing = "In step with the voices"; return@launch }
                last = if (f.sure) f.shift else null
                if (heard > 15 * 60_000) { fixing = "Couldn't tell from the voices. Set it by hand."; return@launch }
            }
        } finally { dials.ear.on = false; after?.cancel(); along?.close() } }
    }

    suspend fun loadSub(label: String, url: String, lang: String = "", exact: Boolean = false) {
        try {
            val text = text(url, lang); fixer[0]?.cancel(); fixing = ""; shift = 0
            (player as? VlcPlayer)?.takeIf { "[Events]" in text }?.let { v -> // VLC draws styled subtitles as their author meant them
                val f = java.io.File(context.cacheDir, "styled.ass"); withContext(Dispatchers.IO) { f.writeText(text) }
                side = null; cues = emptyList(); v.addSubtitle(label, f); return
            }
            val x = SideSub.parse(label, text)
            if (x.size == 0) throw java.io.IOException("The file has no text")
            player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(M.TRACK_TYPE_TEXT, true).build() }
            side = x; cues = emptyList(); note = ""
            if (s[P.subFix] && !exact) fix(x, false)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { couldnt(label, e) }
    }
    suspend fun loadSecond(label: String, url: String, lang: String = "") {
        try { second = SideSub.parse(label, text(url, lang)).also { if (it.size == 0) throw java.io.IOException("The file has no text") }; dials.showTop(null); topIn = ""; topCues = emptyList() }
        catch (e: CancellationException) { throw e } catch (e: Exception) { couldnt(label, e) }
    }
    fun pickIn(g: Tracks.Group, i: Int) { fixer[0]?.cancel(); side = null; cues = emptyList(); shift = 0; player?.let { p -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(M.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build() } }
    fun noSubs() { fixer[0]?.cancel(); side = null; cues = emptyList(); player?.let { p -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(M.TRACK_TYPE_TEXT, true).build() } }
    fun inside() = tracks.groups.filter { it.type == M.TRACK_TYPE_TEXT && !it.mediaTrackGroup.id.startsWith("x") }.flatMap { g -> (0 until g.length).map { g to it } }
    fun nameOf(f: Format) = f.label?.let { "${langName(f.language ?: "")}, ${it.raw}" } ?: langName(f.language ?: "")
    fun labelOf(x: ExtraSub) = x.name.ifEmpty { langName(x.lang) }
    fun keepSub(kind: String, lang: String = "", name: String = "") = Choices.put(s, request.title) { put("sub", kind).put("subLang", lang2(lang)).put("subName", name) }

    // Subtitles from add-ons and from files next to the video. Asked twice: at once, and again when the file itself can be described.
    LaunchedEffect(source) {
        val langs = listOf(s[P.subLang], s[P.subLang2]).filter { it.isNotEmpty() }; val asks = request.title.type in setOf("movie", "series")
        fun file() = opened?.let { o -> o.files.firstOrNull { it.index == o.file }?.name } ?: source.filename.ifEmpty { source.url.substringBefore('?').substringAfterLast('/').takeIf { '.' in it && !source.torrent }.orEmpty() }
        val name = source.filename; val first = source.subs + (if (asks) app.addons.subtitles(request.title.type, request.video, listOf("filename" to name, "videoSize" to if (source.size > 0 && name.isNotEmpty()) "${source.size}" else "", "videoHash" to source.print).filter { it.second.isNotEmpty() }) else emptyList())
        found = Match.rank(first.distinctBy { it.url }, name, langs)
        if (!asks || live) return@LaunchedEffect
        while (!began) delay(500)
        delay(3000) // let the picture settle before asking for more of the file
        val o = opened ?: return@LaunchedEffect; val print = if (source.print.isNotEmpty()) source.print to source.size else try { Match.fingerprint(app.net, o.url, source.headers) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        val better = app.addons.subtitles(request.title.type, request.video, listOf("videoHash" to print?.first.orEmpty(), "videoSize" to print?.second?.toString().orEmpty(), "filename" to file()).filter { it.second.isNotEmpty() })
        found = Match.rank((better + first).distinctBy { it.url }, file(), langs)
    }
    // Turns on what was chosen last time for this show, or what Settings say.
    LaunchedEffect(player, began, found.isNotEmpty()) {
        if (!began || live || side != null) return@LaunchedEffect
        delay(500) // give subtitles inside the video first claim
        val was = Choices.of(s, request.title); val kind = was?.str("sub").orEmpty()
        was?.str("audio")?.takeIf { it.isNotEmpty() }?.let { l -> val all = tracks.groups.filter { it.type == M.TRACK_TYPE_AUDIO }.flatMap { g -> (0 until g.length).map { g to it } }.filter { (g, i) -> lang2(g.getTrackFormat(i).language ?: "") == l && g.isTrackSupported(i) }
            (all.firstOrNull { (g, i) -> g.getTrackFormat(i).label.orEmpty() == was.str("audioName") } ?: all.firstOrNull())?.let { (g, i) -> if (!g.isTrackSelected(i)) player?.let { p -> p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build() } } }
        val langs = if (kind.isEmpty() || kind == "off") listOf(s[P.subLang], s[P.subLang2]).filter { it.isNotEmpty() } else listOf(was!!.str("subLang"))
        if (kind == "off") { noSubs(); return@LaunchedEffect }
        if (kind.isEmpty() && !s[P.subsOn]) return@LaunchedEffect
        if (kind == "own" || kind.isEmpty()) own.firstOrNull()?.let { loadSub(it.name, it.path); return@LaunchedEffect }
        val mine = inside().filter { (g, i) -> lang2(g.getTrackFormat(i).language ?: "") == langs.firstOrNull() }
        if (kind != "add" && mine.isNotEmpty()) { val (g, i) = mine.firstOrNull { (g, i) -> g.getTrackFormat(i).label.orEmpty() == was?.str("subName") } ?: mine.first(); if (kind == "in" || !g.isTrackSelected(i) && mine.none { it.first.isTrackSelected(it.second) }) pickIn(g, i); return@LaunchedEffect }
        langs.firstNotNullOfOrNull { l -> found.firstOrNull { lang2(it.lang) == l } }?.let { loadSub(labelOf(it), it.url, it.lang, it.exact) }
    }
    LaunchedEffect(found, began) { val l = s[P.subTwo]; if (l.isNotEmpty() && began && second == null && topIn.isEmpty()) {
        val mine = if (vlc != null) null else inside().firstOrNull { (g, i) -> lang2(g.getTrackFormat(i).language ?: "") == l && !g.isTrackSelected(i) }
        if (mine != null) { topIn = nameOf(mine.first.getTrackFormat(mine.second)); dials.showTop(mine.first.mediaTrackGroup to mine.second) } else found.firstOrNull { lang2(it.lang) == l }?.let { loadSecond(labelOf(it), it.url, it.lang) }
    } }
    LaunchedEffect(vlc, shift, side) { vlc?.subDelay(if (side == null) shift else 0); dials.shiftUs = if (side == null) shift * 1000 else 0 }
    LaunchedEffect(topShift) { dials.topShiftUs = topShift * 1000 }
    LaunchedEffect(vlc, audioShift) { vlc?.audioDelay(audioShift) }
    LaunchedEffect(player) { if (speed != 1f) player?.setPlaybackSpeed(speed) }

    // Intros, recaps and credits.
    LaunchedEffect(began, dur > 0) { if (began && dur > 0 && !live && segments.isEmpty() && s[P.skipIntro] != "off") { vlc?.let { segments = Skips.chapters(it.chapters(), dur) }; if (segments.isEmpty()) segments = Skips.find(app, request, dur) } }
    val segment = segments.firstOrNull { it.kind != "outro" && pos in it.from until it.to - 1500 }?.takeIf { it != skipped && !live }
    fun skip() { segment?.let { g -> skipped = g; pace.jumped(android.os.SystemClock.elapsedRealtime()); player?.seekTo(g.to); pos = g.to; if (g.kind == "intro") segments.firstOrNull { it.kind == "recap" && g.to in it.from until it.to }?.let { r -> player?.seekTo(r.to) } } }
    LaunchedEffect(segment) { if (segment != null) { if (s[P.skipIntro] == "auto") { val what = if (segment.kind == "recap") "Skipped the recap" else "Skipped the intro"; skip(); say(what, 2500) } else { delay(12_000); skipped = segment } } }

    // Pictures while moving through the film.
    // A 4K film takes all of the TV's decoder, and a second one for the pictures would hold everything up.
    val small = tracks.groups.filter { it.type == M.TRACK_TYPE_VIDEO }.all { g -> (0 until g.length).all { g.getTrackFormat(it).width <= 1920 } }
    LaunchedEffect(scrub) { val t = scrub; if (t == null) { picture = null; previews?.retry() } else previews?.takeIf { small }?.let { v -> v.at(t).let { b -> picture = b } } }
    LaunchedEffect(live) { if (live) while (true) { on = app.live.now(request.title); delay(30_000) } }

    // Work out the next episode near the end.
    val looking = remember { arrayOf<Job?>(null) }; val gone = remember { booleanArrayOf(false) }
    fun look(): Job = looking[0] ?: scope.launch {
        val n = try { nextOf(app, request, source, chosen) } catch (e: java.io.IOException) { null }
        next = n; nextLooked = true; if (n != null) next = ready(app, n, opened?.hash.orEmpty())
    }.also { looking[0] = it }
    DisposableEffect(Unit) { onDispose { if (!gone[0]) app.scope.launch { app.engine.cool() } } }
    fun goNext() { next?.let { n -> gone[0] = true; app.engine.asked = n.source.hash; if (n.source.hash.isNotEmpty() && n.source.hash == opened?.hash) keep[0] = n.source.hash; onNext(n) } }
    val left = if (dur > 0) dur - pos else Long.MAX_VALUE
    val credits = segments.firstOrNull { it.kind == "outro" }?.takeIf { dur > 0 && dur - it.from < 600_000 }
    val card = maxOf(s.int(P.nextCard) * 1000L, credits?.let { dur - it.from } ?: 0)
    val early = if (s[P.prefetchNext]) maxOf(180_000L, card + 60_000) else card
    LaunchedEffect(dur > 0 && left < early || ended) { if ((dur > 0 && left < early || ended) && !nextLooked) look() }
    LaunchedEffect(ended, nextLooked) { if (ended && ep != null && !nextLooked && s[P.nextAuto]) note = "Finding the next episode" else if (note == "Finding the next episode") note = "" }
    LaunchedEffect(ended, next, nextLooked) { if (ended) { if (app.sleepAfter) { app.sleepAfter = false; onExit() } else if (next != null && s[P.nextAuto]) goNext() else if (ep == null || (nextLooked && next == null)) { delay(1500); if (next == null) onExit() } } }
    val offer = next != null && !nextHidden && (ended || left < card) && !app.sleepAfter

    LaunchedEffect(controls, touched, playing, panel, scrub) { if (controls && playing && panel.isEmpty() && scrub == null) { delay(4000); controls = false } }
    LaunchedEffect(scrub) { scrub?.let { t -> delay(if (previews == null || !small) 550 else 900); pace.jumped(android.os.SystemClock.elapsedRealtime()); player?.seekTo(t); pos = t; scrub = null; touched = System.currentTimeMillis() } }

    var onBar by remember { mutableStateOf(true) } // up and down open the controls on the buttons, left and right on the seek bar
    fun nudge(dir: Int, repeat: Int) { if (!controls) onBar = true; val k = when { repeat > 40 -> 12; repeat > 20 -> 6; repeat > 8 -> 3; else -> 1 }; if (dur > 0) scrub = ((scrub ?: pos) + dir * s.int(if (dir < 0) P.seekBack else P.seekStep) * 1000L * k).coerceIn(0, (dur - 2000).coerceAtLeast(0)); controls = true; touched = System.currentTimeMillis() }
    fun toggle() { player?.let { if (it.playWhenReady) it.pause() else it.play() }; controls = true; touched = System.currentTimeMillis() }

    // Channels: up and down go to the one before or after.
    val line = app.live.line.takeIf { live && it.any { x -> x.key == request.title.key } }.orEmpty()
    fun tune(t: Title) { note = "Finding ${ChannelName.tidy(t.name).raw}"; scope.launch { val r = try { app.live.request(t, s) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }; if (r == null) say("${ChannelName.tidy(t.name).opening} isn't available right now") else { Live.watched(s, t); onNext(r.copy(vlc = request.vlc)) } } }
    fun zap(by: Int) { if (line.size > 1) tune(line[(line.indexOfFirst { it.key == request.title.key } + by).mod(line.size)]) }
    fun stay() { app.sleepAt = System.currentTimeMillis() + 30 * 60_000; sleepy = false }

    fun back() { if (scrub != null) scrub = null else if (controls && playing) controls = false else if (s[P.cornerBack] && began && error == null) onShrink() else onExit() }
    BackHandler(panel.isEmpty() && !tiny, ::back)
    LaunchedEffect(tiny) { if (tiny) { controls = false; panel = ""; scrub = null } }

    val keys = remember { FocusRequester() }
    LaunchedEffect(controls, error, offer, slow, tiny) { if (!tiny && !controls && error == null && !offer && !slow) runCatching { keys.requestFocus() } }
    // When the chosen button goes away, the choice falls to the screen behind it or to nothing, and left and right would do nothing. Give it back to the controls.
    val onControls = remember { FocusRequester() }; var behind by remember { mutableStateOf(false) }; var anywhere by remember { mutableStateOf(true) }
    LaunchedEffect(behind, anywhere, tiny, controls || scrub != null, panel, offer, slow, error, began) {
        if (tiny || !began || panel.isNotEmpty() || error != null || offer || slow) return@LaunchedEffect
        delay(120)
        if (behind || !anywhere) runCatching { (if (controls || scrub != null) onControls else keys).requestFocus() }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e ->
        val n = e.nativeKeyEvent
        // One press leaves, instead of first only taking the highlight off the button.
        if (error != null) return@onPreviewKeyEvent (n.keyCode == KeyEvent.KEYCODE_BACK && panel.isEmpty()).also { if (it && n.action == KeyEvent.ACTION_UP && !n.isCanceled) onExit() }
        val downPress = n.action == KeyEvent.ACTION_DOWN
        if (sleepy && n.keyCode != KeyEvent.KEYCODE_BACK) { if (downPress && n.repeatCount == 0) stay(); return@onPreviewKeyEvent true }
        when (n.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { if (downPress && n.repeatCount == 0) toggle(); true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (downPress) player?.play(); true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (downPress) player?.pause(); true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (downPress) nudge(1, n.repeatCount); true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { if (downPress) nudge(-1, n.repeatCount); true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (downPress && n.repeatCount == 0) { if (next != null) goNext() else scope.launch { note = "Finding the next episode"; look(); while (!nextLooked) delay(100); note = ""; goNext() } }; true }
            KeyEvent.KEYCODE_CHANNEL_UP -> { if (downPress && n.repeatCount == 0) zap(1); true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (downPress && n.repeatCount == 0) zap(-1); true }
            KeyEvent.KEYCODE_CAPTIONS -> { if (downPress) panel = "subs"; true }
            // Taken here, because the first press would otherwise only let go of the chosen button.
            KeyEvent.KEYCODE_BACK -> if (panel.isNotEmpty()) false else { if (n.action == KeyEvent.ACTION_UP && !n.isCanceled) back(); true }
            else -> if (!controls && !offer && !slow && panel.isEmpty()) {
                if (downPress) when (n.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> nudge(-1, n.repeatCount); KeyEvent.KEYCODE_DPAD_RIGHT -> nudge(1, n.repeatCount)
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (n.repeatCount == 0) { if (segment != null) skip() else if (live) { controls = true; touched = System.currentTimeMillis() } else toggle() }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (line.size > 1) { if (n.repeatCount == 0) zap(if (n.keyCode == KeyEvent.KEYCODE_DPAD_UP) 1 else -1) } else { onBar = false; controls = true; touched = System.currentTimeMillis() }
                    else -> return@onPreviewKeyEvent false
                }
                true
            } else { if (downPress) touched = System.currentTimeMillis(); false }
        }
    }.onFocusChanged { behind = it.isFocused; anywhere = it.hasFocus }.focusRequester(keys).focusable(!tiny)) {
        if (vlc != null) {
            key(vlc) { AndroidView({ c -> org.videolan.libvlc.util.VLCVideoLayout(c).apply { setBackgroundColor(android.graphics.Color.BLACK); keepScreenOn = true; isFocusable = false; descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS; screen[0] = this; if (life.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) vlc.attach(this) } }, Modifier.fillMaxSize()) { vlc.fit(fit) } }
            AndroidView({ c -> androidx.media3.ui.SubtitleView(c) }, Modifier.fillMaxSize()) { v -> Players.style(v, s); v.setCues(cues) }
        } else AndroidView({ c -> PlayerView(c).apply { useController = false; setShutterBackgroundColor(android.graphics.Color.BLACK); keepScreenOn = true; isFocusable = false; descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS } }, Modifier.fillMaxSize()) { v ->
            if (v.player !== player) v.player = player
            v.resizeMode = when (fit) { "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
            v.subtitleView?.let { Players.style(it, s); it.setCues(cues) }
        }
        second?.let { x -> AndroidView({ c -> androidx.media3.ui.SubtitleView(c) }, Modifier.fillMaxSize()) { v -> Players.style(v, s); v.setCues(x.at(pos - topShift).map(Players::atTop)) } }
        if (topCues.isNotEmpty()) AndroidView({ c -> androidx.media3.ui.SubtitleView(c) }, Modifier.fillMaxSize()) { v -> Players.style(v, s); v.setCues(topCues.map(Players::atTop)) }
        // For a finger: once shows the controls or puts them away, twice at a side goes back or on.
        if (!Form.tv && !tiny) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onDoubleTap = { o -> nudge(if (o.x < size.width / 2) -1 else 1, 0) }) { if (sleepy) stay() else { controls = !controls; touched = System.currentTimeMillis() } } })
        when {
            tiny -> if (error != null || !began || buffering) T(if (error != null) "This didn't play" else "Loading", Modifier.align(Alignment.Center).background(Color(0xB0000000), RoundedCornerShape(6.dp)).padding(10.dp, 6.dp), 13)
            error != null -> Reading { Box(Modifier.fillMaxSize().background(C.curtain).padding(48.dp), Alignment.CenterStart) { FocusScope { Notice("This didn't play", error!!) {
                Acts {
                    Btn("Choose another source", { Chosen.list = true; onExit() }, main = true, first = true)
                    Btn("Try again", { tried.clear(); error = null; val again = source; source = again.copy(order = again.order + 1_000_000) })
                }
            } } } }
            !began -> Reading { Opening(request, source, swarm, note) }
            else -> {
                if (buffering) Column(Modifier.align(Alignment.Center).rise(0.dp).background(Color(0xB0000000), RoundedCornerShape(8.dp)).padding(22.dp, 16.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                    Spinner(28.dp); T("Buffering", size = 18, weight = FontWeight.SemiBold); swarm?.let { T(speedLine(it), size = 14, color = C.dust) }
                }
                androidx.compose.animation.AnimatedVisibility(controls || scrub != null, enter = androidx.compose.animation.fadeIn(Motion.of(260)), exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(240))) { Box(Modifier.fillMaxSize()) { if (!Form.tv) TouchControls(request, live, scrub ?: pos, dur, ahead, playing || buffering && player?.playWhenReady == true, s.int(P.seekBack), s.int(P.seekStep), next != null, line.size > 1, if (live) on else null, picture?.asImageBitmap(), { if (s[P.cornerBack] && began) onShrink() else onExit() }, { nudge(it, 0) }, ::toggle, { t -> onBar = true; scrub = t.coerceIn(0, (dur - 2000).coerceAtLeast(0)); controls = true; touched = System.currentTimeMillis() }, { goNext() }, if (onCast != null && !live) ({ panel = "cast" }) else null, { panel = it }) else Controls(request, live, scrub ?: pos, dur, ahead, playing || buffering && player?.playWhenReady == true, onBar, onControls, swarm.takeIf { opened?.hash?.isNotEmpty() == true }, next != null, scrub != null, ::nudge, ::toggle, { goNext() }, picture, if (live) on else null, line.size > 1, { panel = it }) } }
                if (segment != null && !offer && s[P.skipIntro] == "button") Box(Modifier.align(Alignment.BottomEnd).padding(48.dp, if (controls || scrub != null) 170.dp else 40.dp)) { if (controls || !Form.tv) Btn(segment.name, ::skip, key = "skip", icon = "next", main = true) else Row(Modifier.rise().background(C.linen, RoundedCornerShape(6.dp)).padding(18.dp, 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { Icon("next", C.ink, 18.dp); T(segment.name, weight = FontWeight.Medium, color = C.ink) } }
                if (slow && !offer) FocusScope { Row(Modifier.align(Alignment.BottomEnd).rise(24.dp, 420).padding(48.dp, if (controls) 170.dp else 40.dp).background(C.fold, RoundedCornerShape(10.dp)).padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    T("This source keeps stopping", Modifier.widthIn(max = 260.dp), weight = FontWeight.SemiBold); Btn("Try another", ::swapSlow, main = true, first = true); Btn("Keep it", { slow = false })
                } }
                if (sleepy) T("Stopping in a minute. Press any button to keep watching.", Modifier.align(Alignment.Center).rise().background(C.fold, RoundedCornerShape(6.dp)).padding(20.dp, 14.dp), 18)
                if (offer) FocusScope { Row(Modifier.align(Alignment.BottomEnd).rise(24.dp, 420).padding(48.dp, if (controls) 170.dp else 40.dp).background(C.fold, RoundedCornerShape(10.dp)).padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.widthIn(max = 260.dp)) { T("Next episode", size = 14, color = C.dust); T(next!!.episode!!.label.raw, weight = FontWeight.SemiBold, lines = 2) }
                    Btn("Play now", { goNext() }, main = true, first = true); Btn("Hide", { nextHidden = true })
                } }
                if (note.isNotEmpty()) T(note, Modifier.align(Alignment.TopCenter).rise((-14).dp).padding(30.dp).background(C.fold, RoundedCornerShape(6.dp)).padding(16.dp, 10.dp).spoken())
            }
        }
    }
    val p = player
    fun close() { panel = ""; touched = System.currentTimeMillis() }
    Step(above(panel)?.let { up -> { panel = up; touched = System.currentTimeMillis() } }) { if (p != null && " in " in panel) { val two = panel.startsWith("subs2"); val l = panel.substringAfterLast(' ')
        Pick(langName(l), found.filter { lang2(it.lang) == l }.take(40).mapIndexed { n, x -> Item(if (x.name.isEmpty()) "${langName(x.lang)} ${n + 1}" else x.name.raw, (if (two) second else side)?.label == labelOf(x), x.from.raw) { scope.launch { if (two) loadSecond(labelOf(x), x.url, x.lang) else { keepSub("add", x.lang, x.name); loadSub(labelOf(x), x.url, x.lang, x.exact) } } } }, ::close) }
    else if (p != null) when (panel) {
        "subs", "subs all" -> {
            val text = tracks.groups.filter { it.type == M.TRACK_TYPE_TEXT }
            fun styled(l: String) = side == null && text.any { it.isSelected && it.mediaTrackGroup.id.startsWith("x") && it.getTrackFormat(0).label == l }
            fun on(l: String) = side?.label == l || styled(l)
            val files = opened?.files.orEmpty().filter { it.subtitle }; val was = Choices.of(s, request.title)?.str("subLang").orEmpty()
            val mine = listOf(s[P.subLang], s[P.subLang2], was).filter { it.isNotEmpty() }.toSet(); val near = found.filter { lang2(it.lang) in mine }; val far = found.filter { lang2(it.lang) !in mine }
            fun add(x: ExtraSub, n: Int) = Item(if (x.name.isEmpty()) "${langName(x.lang)} $n" else x.name.raw, on(labelOf(x)), listOf(langName(x.lang), x.from.raw, if (x.exact) "made for this file" else if (x.fit >= 45) "fits this file" else "").filter { it.isNotEmpty() }.joinToString(", ")) { scope.launch { keepSub("add", x.lang, x.name); loadSub(labelOf(x), x.url, x.lang, x.exact) } }
            Pick("Subtitles", buildList {
                add(Item("Off", side == null && text.none { it.isSelected }) { noSubs(); keepSub("off") })
                add(Item("Second subtitles", second != null || topIn.isNotEmpty(), second?.label?.raw ?: topIn.ifEmpty { "Shown at the top as well" }) { panel = "subs2" })
                for (f in own) add(Item(f.name.raw, on(f.name), "Your file") { scope.launch { keepSub("own"); loadSub(f.name, f.path) } })
                for ((g, i) in inside()) { val f = g.getTrackFormat(i); add(Item(nameOf(f), side == null && g.isTrackSelected(i), "In the video") { pickIn(g, i); keepSub("in", f.language ?: "", f.label.orEmpty()) }) }
                for (f in files) add(Item(f.name.raw, on(f.name), "In the torrent") { scope.launch { loadSub(f.name, app.engine.streamUrl(opened!!.hash, f.index)) } })
                near.groupBy { lang2(it.lang) }.values.forEach { l -> l.take(20).forEachIndexed { n, x -> add(add(x, n + 1)) } }
                if (far.isNotEmpty()) add(Item("Other languages", note = "${far.map { lang2(it.lang) }.distinct().size} more") { panel = "subs far" })
                add(Item("Use your own file", note = "From your phone or this TV") { panel = "subs own" })
            }, ::close, if (side != null) "Out of step? Use Subtitle timing in Options." else "")
        }
        "subs far", "subs2 far" -> { val mine = listOf(s[P.subLang], s[P.subLang2], Choices.of(s, request.title)?.str("subLang").orEmpty()); val far = found.groupBy { lang2(it.lang) }.filterKeys { panel == "subs2 far" || it.isEmpty() || it !in mine }; Pick("Language", far.entries.sortedBy { langName(it.key) }.map { (l, all) -> val to = panel.substringBefore(' '); Item(langName(l), note = if (all.size == 1) "1 file" else "${all.size} files") { panel = "$to in $l" } }, ::close) }
        "subs own" -> {
            suspend fun take(name: String, b: ByteArray) { try { val f = withContext(Dispatchers.IO) { OwnSubs.keep(app, request.video, name, b) }; own = OwnSubs.list(app, request.video); close(); keepSub("own"); loadSub(f.name, f.path) } catch (e: CancellationException) { throw e } catch (e: Exception) { close(); say(e.message ?: "That file didn't open.") } }
            val find = fileFinder(OwnSubs.kinds + "zip", { close(); say(it) }, ::take)
            Panel(::close, 560.dp) {
                T("Use your own file", size = 20, weight = FontWeight.SemiBold); T("Send a subtitle file from your phone, or open one from this TV or a USB drive.", Modifier.padding(top = 4.dp, bottom = 14.dp), 14, color = C.dust)
                PhoneCode(app, subs = true) { r -> if (r is FromPhone.Subs) scope.launch { take(r.name, r.data) } }
                Spacer(Modifier.height(14.dp)); Acts { Btn("Find a file on this TV", find, first = true); Btn("Cancel", ::close) }
            }
        }
        "subs2" -> { val l = s[P.subTwo]; Pick("Second subtitles", buildList {
            add(Item("Off", second == null && topIn.isEmpty()) { second = null; topIn = ""; topCues = emptyList(); dials.showTop(null) })
            if (vlc == null) for ((g, i) in inside()) if (!(side == null && g.isTrackSelected(i))) { val n = nameOf(g.getTrackFormat(i)); add(Item(n, topIn == n, "In the video") { second = null; topIn = n; dials.showTop(g.mediaTrackGroup to i) }) }
            for (f in own) add(Item(f.name.raw, second?.label == f.name, "Your file") { scope.launch { loadSecond(f.name, f.path) } })
            for (f in opened?.files.orEmpty().filter { it.subtitle }) add(Item(f.name.raw, second?.label == f.name, "In the torrent") { scope.launch { loadSecond(f.name, app.engine.streamUrl(opened!!.hash, f.index)) } })
            found.filter { lang2(it.lang) == l }.take(10).forEach { x -> add(Item(labelOf(x).raw, second?.label == labelOf(x), "${langName(x.lang)}, ${x.from.raw}") { scope.launch { loadSecond(labelOf(x), x.url, x.lang) } }) }
            if (found.isNotEmpty()) add(Item(if (l.isEmpty()) "From your add-ons" else "Other languages", note = "Choose a language") { panel = "subs2 far" })
        }, ::close, if (vlc != null && inside().isNotEmpty()) "Shown at the top of the picture. Tracks inside the video need ExoPlayer." else "Shown at the top of the picture.") }
        "cast" -> DevicePick(app, ::close) { d -> panel = ""; onCast?.invoke(request.copy(source = source, from = -1), d) }
        "channels" -> { val now = line.indexOfFirst { it.key == request.title.key }; Pick("Channels", line.drop((now - 100).coerceAtLeast(0)).take(300).map { t -> Item(ChannelName.tidy(t.name).raw, t.key == request.title.key) { if (t.key != request.title.key) tune(t) } }, ::close) }
        "beside" -> Beside(app, request.title, ::close) { onBeside(it) }
        "audio" -> Pick("Audio", tracks.groups.filter { it.type == M.TRACK_TYPE_AUDIO }.flatMap { g -> (0 until g.length).map { i -> val f = g.getTrackFormat(i)
            Item(listOfNotNull(langName(f.language ?: ""), f.label).joinToString(", "), g.isTrackSelected(i), listOf(f.sampleMimeType?.substringAfter('/')?.uppercase().orEmpty(), when (f.channelCount) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "" }, if (g.isTrackSupported(i)) "" else "not supported on this TV").filter { it.isNotEmpty() }.joinToString(", ")) {
                Choices.put(s, request.title) { put("audio", lang2(f.language ?: "")).put("audioName", f.label.orEmpty()) }
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build() } } }, ::close)
        "more" -> Pick("Options", listOfNotNull(
            Item("Keep watching in a corner", note = "The rest of Tandem stays free to use") { panel = ""; onShrink() },
            if (live && request.title.type == "tv") Item("Watch another channel beside it") { panel = "beside" } else null,
            Item("Speed", note = "${speed}x") { panel = "speed" }, Item("Sleep timer", note = if (app.sleepAfter) (if (ep == null) "At the end" else "After this episode") else if (app.sleepAt > 0) "Stops at ${hour(app.sleepAt)}" else "Off") { panel = "sleep" }, Item("Picture size", note = P.fit.options.first { it.first == fit }.second) { panel = "fit" },
            Item("Subtitle timing", note = if (shift == 0L) "In step" else "%+.1f seconds".format(shift / 1000.0)) { panel = "shift" },
            (second?.label ?: topIn.ifEmpty { null })?.let { Item("Second subtitle timing", note = "%+.1f seconds".format(topShift / 1000.0)) { panel = "shift2" } },
            vlc?.let { Item("Sound timing", note = "%+.2f seconds".format(audioShift / 1000.0)) { panel = "ashift" } }, vlc?.let { Item("Equalizer", note = s.label(P.vlcEq)) { panel = "eq" } }, vlc?.let { Item("Volume boost", note = s.label(P.vlcBoost)) { panel = "boost" } },
            vlc?.chapters()?.takeIf { it.size > 1 }?.let { Item("Chapters", note = "${it.size} in this film") { panel = "chapters" } },
            vlc?.let { Item("Deinterlace", note = if (s[P.vlcDeint]) "Always" else "Automatic") { s.set(P.vlcDeint, !s[P.vlcDeint]); chosen = true; reopen("Changing the picture") } },
            Item("Player", note = if (vlc != null) "VLC" else "ExoPlayer") { panel = "player" }, Item("Details", note = "Video, audio and torrent information") { panel = "info" }), ::close)
        "sleep" -> Pick("Sleep timer", listOf(Item("Off", app.sleepAt == 0L && !app.sleepAfter) { app.sleepAt = 0; app.sleepAfter = false }) + listOfNotNull(if (live) null else Item(if (ep == null) "At the end" else "After this episode", app.sleepAfter) { app.sleepAfter = true; app.sleepAt = 0 }) +
            listOf(15, 30, 45, 60, 90, 120).map { m -> Item("$m minutes") { app.sleepAfter = false; app.sleepAt = System.currentTimeMillis() + m * 60_000L } }, ::close, "Your place is saved when it stops.")
        "speed" -> Pick("Speed", listOf(0.5f, 0.75f, 1f, 1.1f, 1.25f, 1.5f, 2f).map { v -> Item("${v}x", speed == v) { speed = v; p.setPlaybackSpeed(v) } }, ::close)
        "player" -> Pick("Player", listOf(Item("ExoPlayer", vlc == null, "Best for 4K and HDR") { if (vlc != null) { chosen = false; reopen("Switching to ExoPlayer") } }, Item("VLC", vlc != null, "More file types and options") { if (vlc == null) { chosen = true; reopen("Switching to VLC") } }), ::close, "Change the usual one in Settings, under Playback.")
        "eq" -> Pick("Equalizer", P.vlcEq.options.map { (k, n) -> Item(n, s[P.vlcEq] == k) { s.set(P.vlcEq, k); vlc?.equalize() } }, ::close)
        "boost" -> Pick("Volume boost", P.vlcBoost.options.map { (k, n) -> Item(n, s[P.vlcBoost] == k) { s.set(P.vlcBoost, k); vlc?.boost() } }, ::close, P.vlcBoost.help)
        "chapters" -> { val list = vlc?.chapters().orEmpty(); val at = list.indexOfLast { it.first <= pos }; Pick("Chapters", list.mapIndexed { i, (t, n) -> Item(n, i == at, clock(t)) { p.seekTo(t); pos = t } }, ::close) }
        "ashift" -> Panel(::close, 420.dp) {
            T("Sound timing", size = 20, weight = FontWeight.SemiBold); T(if (audioShift == 0L) "In step" else "%.2f seconds %s".format(kotlin.math.abs(audioShift) / 1000.0, if (audioShift > 0) "later" else "earlier"), Modifier.padding(vertical = 12.dp), 18)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Btn("Earlier", { audioShift -= 50 }); Btn("Later", { audioShift += 50 }, first = true); Btn("Reset", { audioShift = 0 }) }
        }
        "fit" -> Pick("Picture size", P.fit.options.map { (k, n) -> Item(n, fit == k) { fit = k } }, ::close)
        "shift" -> Panel(::close, 420.dp) {
            T("Subtitle timing", size = 20, weight = FontWeight.SemiBold); T(if (shift == 0L) "In step" else "%.1f seconds %s".format(kotlin.math.abs(shift) / 1000.0, if (shift > 0) "later" else "earlier"), Modifier.padding(vertical = 12.dp), 18)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Btn("Earlier", { fixer[0]?.cancel(); fixing = ""; shift -= 250 }); Btn("Later", { fixer[0]?.cancel(); fixing = ""; shift += 250 }, first = true); Btn("Reset", { fixer[0]?.cancel(); fixing = ""; shift = 0 }) }
            side?.let { x -> Spacer(Modifier.height(10.dp)); Btn("Match the voices", { fix(x, true) }) }
            T(fixing.ifEmpty { if (side != null) "Listens for a few minutes, then moves them by itself." else "Press Earlier or Later until the words fit." }, Modifier.padding(top = 10.dp), 14, color = C.dust)
        }
        "shift2" -> Panel(::close, 420.dp) {
            T("Second subtitle timing", size = 20, weight = FontWeight.SemiBold); T(if (topShift == 0L) "In step" else "%.1f seconds %s".format(kotlin.math.abs(topShift) / 1000.0, if (topShift > 0) "later" else "earlier"), Modifier.padding(vertical = 12.dp), 18)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Btn("Earlier", { topShift -= 250 }); Btn("Later", { topShift += 250 }, first = true); Btn("Reset", { topShift = 0 }) }
        }
        "info" -> Panel(::close, 560.dp) {
            T("Details", size = 20, weight = FontWeight.SemiBold); Spacer(Modifier.height(10.dp))
            val x = p as? ExoPlayer; fun shown(t: Int) = tracks.groups.firstOrNull { it.type == t && it.isSelected }?.getTrackFormat(0)
            val v = if (x != null) x.videoFormat else shown(M.TRACK_TYPE_VIDEO); val a = if (x != null) x.audioFormat else shown(M.TRACK_TYPE_AUDIO)
            val rows = listOfNotNull(
                v?.let { "Video" to listOf("${it.width}×${it.height}", it.sampleMimeType?.substringAfter('/')?.uppercase().orEmpty(), if (it.frameRate > 0) "%.3f fps".format(it.frameRate) else "", if (ColorInfo.isTransferHdr(it.colorInfo)) "HDR" else "").filter { x -> x.isNotEmpty() }.joinToString(", ") },
                a?.let { "Audio" to "${it.sampleMimeType?.substringAfter('/')?.uppercase()}, ${it.channelCount} channels, ${it.sampleRate / 1000} kHz" }, "Dropped frames" to "${if (vlc != null) vlc.dropped else x?.videoDecoderCounters?.droppedBufferCount ?: 0}", "Player" to if (vlc != null) "VLC" else "ExoPlayer", "Source" to "${source.addon}: ${source.name.replace('\n', ' ')}".raw,
                swarm?.takeIf { opened?.hash?.isNotEmpty() == true }?.let { "Torrent" to it.name.raw }, swarm?.takeIf { opened?.hash?.isNotEmpty() == true }?.let { "Buffer" to "${bytes(it.buffer)} of ${bytes(it.limit)} held, ${bytes(it.ahead)} ready to play" }, swarm?.takeIf { opened?.hash?.isNotEmpty() == true }?.let { "Shared" to "${bytes(it.uploaded)} sent, ${bytes(it.downloaded)} received" })
            for ((k, x) in rows) Row(Modifier.padding(vertical = 3.dp)) { T(k, Modifier.width(130.dp), 15, color = C.dust); T(x, size = 15, lines = 2) }
            Spacer(Modifier.height(12.dp)); Btn("Close", ::close, first = true)
        }
    } }
}

/** The menu each of the player's menus is opened from. */
private fun above(panel: String): String? = when (panel) {
    "", "subs", "subs all", "audio", "more", "channels", "cast" -> null
    "subs2", "subs far", "subs own" -> "subs"; "subs2 far" -> "subs2"
    else -> if (" in " in panel) (if (panel.startsWith("subs2")) "subs2 far" else "subs far") else "more"
}

fun speedLine(w: Swarm) = "${bytes(w.down.toLong())}/s from ${w.peers} ${if (w.peers == 1) "peer" else "peers"}"

@Composable private fun Opening(r: PlayRequest, source: Source, w: Swarm?, note: String) = Box(Modifier.fillMaxSize().background(C.curtain)) {
    if (r.title.background.isNotEmpty()) coil3.compose.AsyncImage(r.title.background, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop, alpha = .35f)
    Column(Modifier.align(Alignment.BottomStart).rise(20.dp, 420).padding(48.dp, 40.dp).widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (note.isNotEmpty()) T(note, color = C.dust)
        T(if (r.title.live) ChannelName.tidy(r.title.name).raw else r.title.name.raw, size = 32, weight = FontWeight.Bold, lines = 2)
        r.episode?.let { T(it.label.raw, size = 18, lines = 1) }
        T(when { !source.torrent -> "Opening ${source.addon.raw}"; w == null -> "Starting the torrent engine"; !w.ready && w.known == 0 -> "Looking for people sharing this"; !w.ready -> "Found ${w.known} ${if (w.known == 1) "person" else "people"}, reading the torrent"; else -> "Filling the buffer, ${speedLine(w)}" }, color = C.dust)
    }
}

/**
 * The seek bar. Under the played line it draws the rolling buffer as film frames: lit frames are
 * the sections held right now, dark ones are watched and deleted or still to come.
 */
@Composable private fun Reel(pos: Long, dur: Long, ahead: Long, held: List<Pair<Float, Float>>?, modifier: Modifier) {
    val accent = LocalAccent.current
    Canvas(modifier.height(22.dp).semantics { contentDescription = tr("${clock(pos)} of ${clock(dur)}") }) {
        val at = if (dur > 0) pos.toFloat() / dur else 0f
        val bar = 5.dp.toPx(); val top = size.height - bar
        drawRoundRect(Color(0x55FFFFFF), Offset(0f, top), Size(size.width, bar), CornerRadius(bar / 2))
        if (held == null && dur > 0) drawRoundRect(Color(0x88FFFFFF), Offset(0f, top), Size(size.width * (ahead.toFloat() / dur).coerceIn(0f, 1f), bar), CornerRadius(bar / 2))
        drawRoundRect(accent, Offset(0f, top), Size(size.width * at, bar), CornerRadius(bar / 2))
        if (held != null) {
            val n = 96; val gap = 2.dp.toPx(); val w = (size.width - gap * (n - 1)) / n; val h = 9.dp.toPx()
            for (i in 0 until n) { val a = i / n.toFloat(); val b = (i + 1) / n.toFloat()
                val cover = held.sumOf { (f, t) -> (minOf(b, t) - maxOf(a, f)).coerceAtLeast(0f).toDouble() }.toFloat() * n
                drawRect(if (cover > .02f) C.linen.copy(alpha = .3f + .7f * cover.coerceIn(0f, 1f)) else Color(0x26FFFFFF), Offset(i * (w + gap), 2.dp.toPx()), Size(w, h)) }
        }
        drawCircle(accent, 7.dp.toPx(), Offset((size.width * at).coerceIn(7.dp.toPx(), size.width - 7.dp.toPx()), top + bar / 2))
    }
}

@Composable private fun BoxScope.Controls(r: PlayRequest, live: Boolean, pos: Long, dur: Long, ahead: Long, playing: Boolean, onBar: Boolean, focus: FocusRequester, w: Swarm?, hasNext: Boolean, scrubbing: Boolean, nudge: (Int, Int) -> Unit, toggle: () -> Unit, next: () -> Unit, picture: android.graphics.Bitmap?, on: Programme?, channels: Boolean, open: (String) -> Unit) {
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x99000000), .3f to Color.Transparent, .55f to Color.Transparent, 1f to Color(0xE6000000))))
    Column(Modifier.align(Alignment.TopStart).rise((-18).dp, 380).padding(48.dp, 28.dp)) { T(if (live) ChannelName.tidy(r.title.name).raw else r.title.name.raw, size = 24, weight = FontWeight.SemiBold, lines = 1); r.episode?.let { T(it.label.raw, color = C.dust, lines = 1) }; on?.let { T("${it.name}   ${hour(it.start)} – ${hour(it.stop)}".raw, color = C.dust, lines = 1) } }
    FocusScope { Column(Modifier.align(Alignment.BottomStart).rise(26.dp, 380).fillMaxWidth().padding(48.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Down from the bar goes to Pause, not to whichever button lies under its middle.
        var held by remember { mutableStateOf(false) }; val pause = remember { FocusRequester() }
        if (picture != null && dur > 0) BoxWithConstraints(Modifier.fillMaxWidth()) { val h = 118.dp; val wide = h * (picture.width.toFloat() / picture.height).coerceIn(.5f, 2.6f)
            Image(picture.asImageBitmap(), null, Modifier.padding(start = (maxWidth * (pos.toFloat() / dur) - wide / 2).coerceIn(0.dp, maxWidth - wide)).size(wide, h).clip(RoundedCornerShape(6.dp)).border(2.dp, C.linen, RoundedCornerShape(6.dp)), contentScale = androidx.compose.ui.layout.ContentScale.Crop) }
        Box(Modifier.fillMaxWidth().onPreviewKeyEvent { e -> val n = e.nativeKeyEvent; if (!held || n.keyCode !in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) false else { if (n.action == KeyEvent.ACTION_DOWN) nudge(if (n.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1, n.repeatCount); true } }) {
            Press("bar", toggle, Modifier.fillMaxWidth().focusProperties { down = pause }.then(if (onBar) Modifier.focusRequester(focus) else Modifier), first = onBar, back = Color.Transparent, backFocused = Color(0x33FFFFFF), label = "Position") { f -> SideEffect { held = f }; Reel(pos, dur, ahead, w?.held, Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (playing) "Pause" else "Play", toggle, Modifier.focusRequester(pause).then(if (onBar) Modifier else Modifier.focusRequester(focus)), key = "pp", first = !onBar, icon = if (playing) "pause" else "play")
            Btn("Subtitles", { open("subs") }, icon = "subs"); Btn("Audio", { open("audio") }); Btn("Options", { open("more") }, icon = "more")
            if (channels) Btn("Channels", { open("channels") }, icon = "live")
            if (hasNext) Btn("Next episode", next, icon = "next")
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) { T(if (!live) "${clock(pos)} / ${clock(dur)}" else if (dur - pos > 45_000) "Live, ${clock(dur - pos)} behind" else "Live", size = 18, weight = if (scrubbing) FontWeight.Bold else FontWeight.Normal); w?.let { T(speedLine(it), size = 13, color = C.dust) } }
        }
    } }
}
