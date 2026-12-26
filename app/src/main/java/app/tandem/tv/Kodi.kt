package app.tandem.tv

import androidx.compose.ui.graphics.toArgb
import android.content.Context
import android.content.Intent
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

const val KODI = "org.xbmc.kodi"
/** Kodi's remote control for apps on the same TV, on unless someone turned it off in Kodi. */
val KodiHere = Device("kodi", "Kodi on this TV", "127.0.0.1", 9090)

/** Names for a film that Kodi and its subtitle add-ons understand. */
object KodiName {
    private val kinds = setOf("mkv", "mp4", "avi", "mov", "m4v", "webm", "ts", "m2ts", "mpg", "mpeg", "wmv", "flv", "ogv", "ogm", "divx", "3gp")
    private val code = Regex("""(?i)s\d{1,2}[ ._-]*e\d{1,3}|(?<!\d)\d{1,2}x\d{2,3}(?!\d)""")
    private fun simple(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("""\p{M}+"""), "").replace("'", "").replace("’", "").replace(Regex("[^A-Za-z0-9_-]+"), ".").replace(".-.", ".").replace("-.", "-").trim('.', '-')
    private fun words(s: String) = simple(s).lowercase().split('.', '-', '_').filter { it.length > 1 && it != "the" }

    /** The file's own name, which says which release it is, with what the film is added when it doesn't say. */
    fun of(title: String, year: String, episode: String, file: String): String {
        val tail = file.substringBefore('?').substringAfterLast('/'); val ext = tail.substringAfterLast('.', "").lowercase().takeIf { it in kinds }
        val stem = simple(if (ext != null) tail.substringBeforeLast('.') else tail); val name = simple(title); val y = Regex("""\d{4}""").find(year)?.value.orEmpty()
        val known = words(title).let { w -> w.isEmpty() || w.any { it in words(stem) } }
        // A film's file that says "Name.2026" names itself, even when that isn't the name Tandem has.
        val own = y.isNotEmpty() && stem.split('.', '-', '_').let { l -> val at = l.indexOf(y); at > 0 && l.take(at).any { w -> w.length > 1 && w.all(Char::isLetter) } }
        val out = when {
            episode.isNotEmpty() && (!code.containsMatchIn(stem) || !known) -> listOf(name, episode, stem.takeIf { !code.containsMatchIn(it) }.orEmpty())
            episode.isEmpty() && !known && !own -> listOf(name, y, stem)
            else -> listOf(stem)
        }
        return out.filter { it.isNotEmpty() }.joinToString(".").ifEmpty { "video" }.take(180).trim('.', '-') + "." + (ext ?: "mkv")
    }

    /** The language a subtitle file's name mentions, or nothing. */
    fun langIn(name: String): String = simple(name.substringBeforeLast('.')).lowercase().split('.', '-', '_').reversed().firstNotNullOfOrNull { w ->
        languages.firstOrNull { (c, _) -> c.isNotEmpty() && (w == c && w !in setOf("it", "is", "no", "so", "he") || w.length == 3 && lang2(w) == c || w == java.util.Locale(c).getDisplayLanguage(java.util.Locale.ENGLISH).lowercase()) }?.first
    }.orEmpty()
}

/** Gives Kodi a film under its real name, with its details and subtitles beside it, as if it were in a folder at home. */
class KodiDoor(private val app: App) : NanoHTTPD(0) {
    private class Sub(val name: String, val lang: String, val load: suspend () -> String)
    private class Film(val key: String, val id: String, val name: String, val target: String, val feed: String) { val read = HashMap<String, ByteArray>(); var asking: Job? = null; @Volatile var subs: List<Sub> = emptyList(); @Volatile var shown: List<Sub>? = null }
    @Volatile private var film: Film? = null

    companion object {
        /** What a source wants to be asked with, the way Kodi reads it at the end of an address. */
        fun headers(h: Map<String, String>) = if (h.isEmpty()) "" else "|" + h.entries.joinToString("&") { (k, v) -> "$k=${java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")}" }
    }

    /** The film's address, and the address of a page with its details. */
    class Place(val url: String, val feed: String)

    /** `here` is for Kodi on this TV, and not one in another room. */
    fun open(r: PlayRequest, o: Opened, target: String, here: Boolean = false): Place {
        if (!isAlive) start(SOCKET_READ_TIMEOUT, true)
        val file = o.files.firstOrNull { it.index == o.file }?.name ?: r.source.filename.ifEmpty { android.net.Uri.decode(r.source.url.substringBefore('?').substringAfterLast('/')) }
        val name = KodiName.of(r.title.name, r.title.year, r.episode?.code.orEmpty(), file)
        val key = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        // Kodi's subtitle add-ons look for the film's IMDb number in the address.
        val id = Regex("""tt\d{7,}""").find(r.video.ifEmpty { r.title.id })?.value ?: Regex("""tt\d{7,}""").find(r.title.id)?.value ?: "film"
        // Kodi only looks for subtitles beside a film when the address is on the home network. It doesn't count the TV it's on,
        // unless the address is written as one number. This one is 127.0.0.1.
        val at = "http://${if (here) "2130706433" else Phone.localIp(app) ?: "127.0.0.1"}:$listeningPort/$key"; val url = "$at/$id/$name"
        film?.asking?.cancel()
        film = Film(key, id, name, target, feed(r, url)).also { f -> f.asking = app.scope.launch(Dispatchers.IO) { try { subs(r, o, name, file.substringAfterLast('/')) { f.subs = it } } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.add("Kodi", "No subtitles: ${e.message}") } } }
        return Place(url, "$at/film.xml")
    }
    /** The subtitles beside the film, for players that want a list of them. */
    suspend fun beside(seconds: Int): List<OtherApps.Side> { val f = film ?: return emptyList(); val all = f.shown ?: run { withTimeoutOrNull(seconds * 1000L) { f.asking?.join() }; f.subs }.also { f.shown = it }; return all.map { OtherApps.Side("http://127.0.0.1:$listeningPort/${f.key}/${f.id}/${it.name}", it.name, it.lang) } }
    private fun read(f: Film, x: Sub) = synchronized(f.read) { f.read.getOrPut(x.name) { SideSub.file(runBlocking { x.load() }, x.name).toByteArray() } }
    fun read(name: String): ByteArray { val f = film; val x = f?.shown?.firstOrNull { it.name == name } ?: throw IOException("they're gone"); return read(f, x) }
    fun shut() { film?.asking?.cancel(); film = null; stop() }

    private fun feed(r: PlayRequest, url: String): String {
        fun x(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        val e = r.episode; val art = e?.still.orEmpty().ifEmpty { r.title.poster }
        return """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/" xmlns:boxee="http://boxee.tv/rss" xmlns:voddler="http://voddler.com/rss"><channel><title>Tandem</title><item>""" +
            "<title>${x(e?.name?.ifEmpty { e.code } ?: r.title.name)}</title><guid>${x(url)}</guid><description>${x(e?.about.orEmpty().ifEmpty { r.title.about })}</description>" +
            (if (e != null && !e.loose) "<boxee:tv-show-title>${x(r.title.name)}</boxee:tv-show-title><boxee:season>${e.season}</boxee:season><boxee:episode>${e.number}</boxee:episode>" else Regex("""\d{4}""").find(r.title.year)?.let { "<voddler:year>${it.value}</voddler:year>" }.orEmpty()) +
            (if (art.isNotEmpty()) "<media:thumbnail url=\"${x(art)}\"/>" else "") + "<enclosure url=\"${x(url + headers(r.source.headers))}\" length=\"1\" type=\"${mimeOf(url)}\"/></item></channel></rss>"
    }

    /** The best few subtitles in the viewer's languages: their own file, then the torrent's, then the add-ons'. Tells what there is so far each time an add-on answers. */
    private suspend fun subs(r: PlayRequest, o: Opened, name: String, file: String, onPart: (List<Sub>) -> Unit) {
        val asks = r.title.type in setOf("movie", "series"); val found = r.source.subs.toMutableList()
        fun tell() = onPart(list(r, o, name, file, synchronized(found) { found.toList() }))
        tell()
        if (asks) app.addons.subtitles(r.title.type, r.video, listOf("filename" to file, "videoSize" to if (r.source.size > 0) "${r.source.size}" else "", "videoHash" to r.source.print).filter { it.second.isNotEmpty() }) { l -> if (l.isNotEmpty()) { synchronized(found) { found += l }; tell() } }
    }
    private fun list(r: PlayRequest, o: Opened, name: String, file: String, found: List<ExtraSub>): List<Sub> {
        val s = app.settings; val langs = listOf(s[P.subLang], s[P.subLang2]).filter { it.isNotEmpty() }.distinct().ifEmpty { listOf("en") }; val base = name.substringBeforeLast('.')
        val out = mutableListOf<Sub>(); val count = HashMap<String, Int>()
        fun add(lang: String, kind: String, load: suspend () -> String) { val n = count.merge(lang, 1, Int::plus)!!; if (n <= 4) out += Sub(base + (if (n > 1) ".$n" else "") + (if (lang.isEmpty()) "" else ".$lang") + ".$kind", lang, load) }
        fun kindOf(f: String) = if (f.substringAfterLast('.').lowercase() in setOf("ass", "ssa")) "ass" else "srt"
        for (f in OwnSubs.list(app, r.video)) add(KodiName.langIn(f.name).ifEmpty { langs.first() }, kindOf(f.name)) { SideSub.decode(f.readBytes(), langs.first()) }
        val alone = o.files.count { it.video } == 1; val stem = file.substringBeforeLast('.').lowercase()
        for (f in o.files.filter { it.subtitle && (alone || it.name.lowercase().startsWith(stem)) }) { val l = KodiName.langIn(f.name); if (l in langs || l.isEmpty() && alone) add(l, kindOf(f.name)) { fetch(app.engine.streamUrl(o.hash, f.index), l) } }
        val ranked = Match.rank(found.distinctBy { it.url }, file, langs)
        for (l in langs) ranked.filter { lang2(it.lang) == l }.take(3).forEach { x -> add(l, "srt") { fetch(x.url, x.lang) } }
        return out
    }
    private suspend fun fetch(url: String, lang: String): String = withContext(Dispatchers.IO) {
        app.net.client.newBuilder().readTimeout(30, TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).build()).execute().use { a -> if (!a.isSuccessful) throw IOException("the server answered ${a.code}"); SideSub.decode(a.body.bytes(), lang) }
    }

    override fun useGzipWhenAccepted(r: Response) = false
    override fun serve(s: IHTTPSession): Response {
        val f = film; val p = s.uri.trim('/').split('/')
        fun none() = newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
        if (f == null || p.size < 2 || p[0] != f.key || s.method != Method.GET && s.method != Method.HEAD) return none()
        // Kodi is waiting to play, so it gets what the add-ons have answered by now. What it was shown keeps its name.
        fun all() = f.shown ?: runBlocking { withTimeoutOrNull(5000) { f.asking?.join() }; f.subs }.also { f.shown = it }
        fun send(kind: String, b: ByteArray) = newFixedLengthResponse(Response.Status.OK, kind, b.inputStream(), b.size.toLong())
        return when {
            p.size == 2 && p[1] == "film.xml" -> send("application/rss+xml", f.feed.toByteArray())
            p[1] != f.id -> none()
            p.size == 2 -> send("text/html", (listOf(f.name) + all().map { it.name }).joinToString("", "<html><body>", "</body></html>") { "<a href=\"$it\">$it</a><br>\n" }.toByteArray())
            p.size == 3 && p[2] == f.name -> newFixedLengthResponse(Response.Status.FOUND, mimeOf(f.name), "").apply { addHeader("Location", f.target) }
            p.size == 3 -> all().firstOrNull { it.name == p[2] }?.let { x -> try { send("text/plain", read(f, x)) } catch (e: Exception) { Log.add("Kodi", "Couldn't get ${x.name}: ${e.message}"); none() } } ?: none()
            else -> none()
        }
    }
}

/**
 * Loads the first part another player will ask for, before it's opened. Kodi, for one, doesn't answer the remote until its first picture is there.
 * Gives up quietly on a slow torrent, which the player can then wait for itself.
 */
suspend fun prefill(app: App, r: PlayRequest, o: Opened, onPart: (Int) -> Unit) {
    val size = o.files.firstOrNull { it.index == o.file }?.size ?: return; if (o.hash.isEmpty() || size < 50_000_000) return
    val at = if (r.from == 0L) null else app.library[r.title].videos[r.video]?.takeIf { it.started }; val from = if (at == null) 0L else (size * at.part - 3_000_000).toLong().coerceIn(0, size - 1)
    val length = at?.dur?.takeIf { it > 100_000 } ?: (minutesOf(r.meta?.runtime.orEmpty()).takeIf { it > 0 } ?: 100) * 60_000L
    val want = (size.toDouble() / length * 1000 * app.settings.int(P.startBuffer)).toLong().coerceIn(12_000_000, 60_000_000).coerceAtMost(size - from)
    withTimeoutOrNull(60_000) {
        // The beginning and end hold what a player needs to find its way around the film.
        for ((a, n) in listOf(0L to 1_000_000L, size - 200_000 to 200_000L, from to want)) withContext(Dispatchers.IO) {
            val call = app.net.client.newBuilder().cache(null).readTimeout(70, TimeUnit.SECONDS).build().newCall(Request.Builder().url(o.url).header("Range", "bytes=$a-${a + n - 1}").build())
            val guard = launch { try { awaitCancellation() } finally { call.cancel() } }
            try { call.execute().use { x -> val s = x.body.byteStream(); val b = ByteArray(65536); var got = 0L; while (got < n) { val k = s.read(b); if (k < 0) break; got += k; if (n == want) onPart((got * 100 / want).toInt()) } } } catch (e: IOException) { ensureActive() } finally { guard.cancel() }
        }
    }
}

/** Kodi's remote control over a plain connection that stays open, so Kodi can also tell what happens by itself. */
class KodiWire(private val host: String, private val port: Int) {
    private class Link(val socket: Socket) { val waiting = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>() }
    private val gate = Mutex(); private val count = AtomicInteger(); @Volatile private var link: Link? = null
    /** What Kodi announces: started, paused, jumped, stopped. */
    val news = Channel<JSONObject>(64, BufferOverflow.DROP_OLDEST)

    suspend fun ask(method: String, params: JSONObject, seconds: Int = 15): JSONObject {
        val id = count.incrementAndGet(); val w = CompletableDeferred<JSONObject>()
        val l = withContext(Dispatchers.IO) { gate.withLock {
            val l = link ?: join(); l.waiting[id] = w
            try { l.socket.getOutputStream().run { write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params).toString().toByteArray()); flush() } } catch (e: IOException) { drop(l); throw e }
            l
        } }
        try { return withTimeoutOrNull(seconds * 1000L) { w.await() } ?: throw Silent() } finally { l.waiting.remove(id) }
    }
    private fun join(): Link {
        val s = Socket(); try { s.connect(InetSocketAddress(host, port), 1500); s.tcpNoDelay = true } catch (e: IOException) { runCatching { s.close() }; throw e }
        val l = Link(s); link = l
        kotlin.concurrent.thread(isDaemon = true, name = "kodi") {
            try { val i = s.getInputStream().buffered(); while (true) { val o = JSONObject(next(i)); if (o.has("id")) l.waiting[o.optInt("id", -1)]?.complete(o) else news.trySend(o) } } catch (_: Exception) {} finally { drop(l) }
        }
        return l
    }
    private fun drop(l: Link) { if (link === l) link = null; runCatching { l.socket.close() }; l.waiting.values.forEach { it.completeExceptionally(IOException("Kodi closed the connection.")) } }
    fun shut() { link?.let(::drop) }
    companion object {
        /** Reads one whole message. */
        fun next(i: InputStream): String {
            val b = java.io.ByteArrayOutputStream(); var deep = 0; var quoted = false; var escaped = false
            while (true) {
                val c = i.read(); if (c < 0) throw IOException("Kodi closed the connection.")
                if (deep == 0 && c != '{'.code) continue
                b.write(c)
                if (escaped) escaped = false else if (quoted) { if (c == '\\'.code) escaped = true else if (c == '"'.code) quoted = false }
                else when (c) { '"'.code -> quoted = true; '{'.code -> deep++; '}'.code -> if (--deep == 0) return b.toString("UTF-8") }
            }
        }
    }
}

/** Whether a silent Kodi hangs on a film that isn't coming, as opposed to a slow TV or a jump that still loads. */
fun starved(mute: Long, ahead: Long, down: Long) = ahead < 2_000_000 && (mute > 3500 && down < 50_000 || mute > 12_000)

/** Kodi is there but doesn't answer, which it doesn't while it closes a film. */
class Silent : IOException("Kodi stopped answering.")

/** Which of the sounds and subtitles in Kodi to turn on, from what was chosen for this title before and in the settings. */
object KodiPick {
    class Track(val index: Int, val lang: String, val name: String, val forced: Boolean = false) { val beside get() = "(External)" in name }
    /** `subNow` is -1 when subtitles are off. */
    class Tracks(val audio: List<Track>, val audioNow: Int, val subs: List<Track>, val subNow: Int)

    fun read(o: JSONObject): Tracks {
        fun list(k: String) = o.optJSONArray(k).objects().map { Track(it.optInt("index"), lang2(it.str("language")), it.str("name"), it.optBoolean("isforced")) }
        return Tracks(list("audiostreams"), o.optJSONObject("currentaudiostream")?.optInt("index", -1) ?: -1, list("subtitles"), if (o.optBoolean("subtitleenabled")) o.optJSONObject("currentsubtitle")?.optInt("index", -1) ?: -1 else -1)
    }
    /** The sound to change to, or null to leave it. */
    fun audio(t: Tracks, lang: String, name: String): Int? {
        if (lang.isEmpty()) return null; val fit = t.audio.filter { it.lang == lang }; if (fit.isEmpty()) return null
        val named = fit.firstOrNull { name.isNotEmpty() && it.name == name }
        return (named ?: fit.firstOrNull { it.index == t.audioNow } ?: fit.first()).index.takeIf { it != t.audioNow }
    }
    /** The subtitles to change to, -1 to turn them off, or null to leave them. */
    fun sub(t: Tracks, on: Boolean, langs: List<String>, name: String): Int? {
        if (!on) return if (t.subNow >= 0) -1 else null
        for (l in langs) {
            val fit = t.subs.filter { it.lang == l && !it.forced }; if (fit.isEmpty()) continue
            // Subtitles inside the film are always in step with it.
            return (fit.firstOrNull { name.isNotEmpty() && it.name == name } ?: fit.firstOrNull { it.index == t.subNow } ?: fit.firstOrNull { !it.beside } ?: fit.first()).index.takeIf { it != t.subNow }
        }
        return null
    }
}

/** How a film came to its end in Kodi. */
private enum class End { OVER, STOPPED, LOST }

/**
 * Plays a film in Kodi on this TV and follows it, so its place is kept here, and the next episode follows.
 * Kodi is told what the film is through its remote control. If that's off, it only gets the address, which still carries the film's name and number.
 */
suspend fun playInKodi(app: App, context: Context, r: PlayRequest, o: Opened, at: Long, onLeave: () -> Unit, onNext: (PlayRequest, Opened) -> Unit, onFail: (String) -> Unit): Job {
    val s = app.settings; val far = KodiFar(app.net, KodiHere)
    fun place(r: PlayRequest, o: Opened): KodiDoor.Place {
        // Playlists are read piece by piece from where they are, so they keep their own address.
        val plain = r.title.type in setOf("tv", "past") || Regex("""\.(m3u8|mpd)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(o.url)
        return if (plain) KodiDoor.Place(o.url + KodiDoor.headers(r.source.headers), "") else app.kodi.open(r, o, o.url, here = true)
    }
    var now = place(r, o); val up = far.answers(); val kodi = OtherApps.kodi(app); onLeave()
    coil3.SingletonImageLoader.get(context).memoryCache?.clear()
    if (!up && s.raw("kodi.here") != "1") context.startActivity(externalPlayer(now.url, r.title.name, at).setPackage(kodi).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    else context.startActivity((context.packageManager.getLeanbackLaunchIntentForPackage(kodi) ?: context.packageManager.getLaunchIntentForPackage(kodi) ?: throw android.content.ActivityNotFoundException()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    val told = up || s.raw("kodi.here") == "1"
    return app.scope.launch {
        try {
            if (told) {
                if (!far.ready(45)) { s.put("kodi.here", ""); onFail("Kodi opened but didn't answer. Try again, and Tandem will hand the film over another way."); return@launch }
                try { far.feed = now.feed; far.load(now.url, r.title.name, "", "", "", at) } catch (e: IOException) { Log.add("Kodi", "${e.message}"); onFail(e.message ?: "Kodi couldn't open the film."); return@launch }
            } else if (far.ready(60)) s.put("kodi.here", "1")
            var cur = r; var file = o; var first = true
            while (true) {
                var ahead: Deferred<PlayRequest?>? = null
                val during = file.hash; suspend fun seek(q: PlayRequest) = try { nextOf(app, q)?.let { ready(app, it, during) } } catch (e: IOException) { null }
                val playing = cur
                val end = follow(app, playing, file, far, now.url, if (told || !first) 0 else at) { if (ahead == null && s[P.nextAuto] && !app.sleepAfter) ahead = async { seek(playing) } }
                first = false; if (end == End.LOST) { ahead?.cancel(); break }
                // Someone who chose something else in Kodi wants to stay there.
                delay(1200); if (far.busy()) { ahead?.cancel(); break }
                val n = if (end == End.OVER && s[P.nextAuto] && !app.sleepAfter && cur.episode != null) (ahead ?: async { seek(playing) }).await() else { ahead?.cancel(); null }
                if (end == End.OVER) app.sleepAfter = false
                val (r2, o2) = n?.let { nextInKodi(app, far, it) } ?: run { comeBack(app, context, far); null } ?: break
                onNext(r2, o2); if (far.busy()) break
                cur = r2; file = o2; now = place(r2, o2)
                try { far.feed = now.feed; far.load(now.url, r2.title.name, "", "", "", 0) } catch (e: IOException) { Log.add("Kodi", "${e.message}"); comeBack(app, context, far); break }
            }
        } finally { withContext(NonCancellable) { withTimeoutOrNull(3000) { runCatching { if (far.has(now.url)) far.stop() } }; far.close(); app.engine.cool() } }
    }
}

/** Opens the next episode's source while Kodi waits, trying a few before giving up. */
private suspend fun nextInKodi(app: App, far: KodiFar, n: PlayRequest): Pair<PlayRequest, Opened>? {
    val name = n.episode?.label.orEmpty().trim()
    for (x in (listOf(n.source) + n.others.filter { it.external.isEmpty() }).take(3)) {
        far.say(tr("Next episode"), name, 9000)
        val r = n.copy(source = x, others = n.others - x)
        try { val o = open(app, r) {}; var told = 0; prefill(app, r, o) { p -> if (p >= told + 30) { told = p; app.scope.launch { far.say(name, tr("Filling the buffer, $p%"), 4000) } } }; return r to o } catch (e: IOException) { Log.add("Kodi", "Next episode: ${e.message}") }
    }
    far.say(tr("Next episode"), tr("None of its sources could be opened."), 6000); return null
}

/** Returns to Tandem once a film has ended. Newer Androids only let an app come forward when it may show over others. Without that, Kodi is closed, which leaves Tandem in front. */
private suspend fun comeBack(app: App, context: Context, far: KodiFar) {
    if (!app.settings[P.kodiBack] || app.front) return
    runCatching { context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
    var n = 0; while (!app.front && n++ < 8) delay(200)
    if (!app.front) runCatching { far.ask("Application.Quit") }
}

/** Keeps the film's place, hears at once when it's paused, moved or stopped, and helps where Kodi can't: languages, intros, and why it's waiting. */
private suspend fun follow(app: App, r: PlayRequest, o: Opened, far: KodiFar, url: String, at: Long, onNearEnd: () -> Unit): End {
    val s = app.settings; val clock = android.os.SystemClock::elapsedRealtime; val live = r.title.type == "tv"
    var last = FarState(); var seen = 0L; var moved = at <= 0; var began = false; var n = 0; var quiet = 0; var stuck = 0L; var told = 0L; val start = clock()
    var parts: List<Segment> = emptyList(); val skipped = HashSet<Segment>()
    fun here() = if (last.playing) minOf(last.pos + minOf(clock() - seen, 6000), last.dur) else last.pos
    fun save(pos: Long = here()) { if (last.dur > 0 && pos > 5000 && !live) app.progress(r, r.source, pos, last.dur) }
    fun tell(what: String, pos: Long = here()) { if (!live && last.dur > 0) app.scrobble(what, r, pos * 100f / last.dur) }
    // The people sharing it can be slow, which looks like a fault in Kodi when nobody says so.
    suspend fun explain() { if (o.hash.isEmpty() || clock() - told < 15_000) return; told = clock(); val w = runCatching { app.engine.swarm(o.hash) }.getOrNull() ?: return; far.say(tr("Waiting for the torrent"), tr(speedLine(w)), 6000) }
    val tongues = Tongues(app, r, far); val button = SkipButton(app); var mute = 0L; var freed = false; var had = 0L; var hadAt = 0L
    /** Told to close a film it's still waiting for, Kodi freezes until it gets something. When nothing is coming, the film is let go to free it. */
    suspend fun free(mute: Long) {
        if (freed || o.hash.isEmpty()) return; val w = runCatching { app.engine.swarm(o.hash) }.getOrNull() ?: return
        // The engine's own speed is an average, which still looks fine for a while after the last byte came in.
        if (hadAt == 0L) { hadAt = clock(); had = w.downloaded; return }
        val speed = (w.downloaded - had) * 1000 / (clock() - hadAt).coerceAtLeast(1); Log.add("Kodi", "No answer for $mute ms, ${bytes(w.ahead)} ready, ${bytes(speed)}/s")
        if (!starved(mute, w.ahead, speed)) return
        freed = true; save(); Log.add("Kodi", "It stopped answering for ${mute / 1000} s while waiting for the torrent, so the film was let go"); app.engine.drop(o.hash)
    }
    try { while (true) {
        val e = withTimeoutOrNull(if (began && quiet > 0) 600 else if (stuck > 0) 1000 else if (began) 2500 else 1500) { far.news?.receive() ?: awaitCancellation() }
        if (e?.str("method") == "Player.OnStop" && began) {
            val pos = here(); val over = e.optJSONObject("params")?.optJSONObject("data")?.optBoolean("end") == true
            // A film that breaks off half way also counts as ended for Kodi.
            if (over && (last.dur - pos < 60_000 || pos > last.dur * .95)) { last = last.copy(pos = last.dur, playing = false); tell("stop"); return End.OVER }
            last = last.copy(pos = pos, playing = false); tell("stop"); return End.STOPPED
        }
        if (e != null) { if (!e.str("method").startsWith("Player.On")) continue; delay(150) }
        var gone = false; far.patience = 2; val asked = clock()
        val x = try { far.state().let { if (it.dur > 0 && !far.has(url)) { gone = true; FarState() } else it } } catch (e: Silent) { button.hide(); if (mute == 0L) mute = asked; free(clock() - mute); if (clock() - mute > 90_000) { tell("stop"); return End.LOST }; continue } catch (e: IOException) { gone = true; FarState() }
        mute = 0; hadAt = 0; if (freed && x.dur <= 0) { tell("stop"); return End.STOPPED }
        if (x.dur <= 0) {
            if (began) { if (quiet == 0) save(); if (++quiet > 3) { tell("stop"); return if (gone) End.LOST else End.STOPPED } } else { if (++quiet > 80) return End.LOST; if (clock() - start > 8000) explain() }
            continue
        }
        quiet = 0
        if (!moved) { moved = true; runCatching { far.seek(at) }; continue }
        if (x.playing && last.playing && kotlin.math.abs(x.pos - last.pos) < 250 && clock() - seen > 1000) { if (stuck == 0L) stuck = clock(); if (clock() - stuck > 5000) explain() } else stuck = 0
        val turned = began && x.playing != last.playing; last = x; seen = clock()
        if (!began) {
            began = true; tell("start"); try { tongues.set() } catch (e: IOException) { Log.add("Kodi", "Languages: ${e.message}") }
            if (r.episode != null && s[P.skipIntro] != "off") parts = Skips.find(app, r, x.dur).filter { it.kind != "outro" }
        }
        if (turned) { tell(if (x.playing) "start" else "pause"); save() }
        val part = parts.firstOrNull { it !in skipped && x.pos in it.from until it.to - 3000 }
        if (part == null || !x.playing) button.hide()
        else if (s[P.skipIntro] == "auto") { skipped += part; far.seek(part.to); far.say("Tandem", tr(if (part.kind == "recap") "Skipped the recap" else "Skipped the intro"), 2500) }
        else button.show(part, { skipped += part; far.seek(part.to) }) { act -> skipped += part; if (act.isNotEmpty()) far.ask("Input.ExecuteAction", JSONObject().put("action", act)) }
        if (r.episode != null && s[P.prefetchNext] && x.dur - x.pos < 180_000) onNearEnd()
        if (++n % 6 == 0) { save(); runCatching { tongues.set() }.onFailure { if (it is CancellationException) throw it } }
    } } finally { button.hide(); far.patience = 15; save(); Log.add("Kodi", "The film was closed in Kodi") }
    @Suppress("UNREACHABLE_CODE") return End.LOST
}

/** Turns on the right sound and subtitles in Kodi once, then remembers what's changed there. */
class Tongues(private val app: App, private val r: PlayRequest, private val far: KodiFar) {
    private var had: KodiPick.Tracks? = null
    suspend fun set() {
        val s = app.settings; val t = far.tracks() ?: return; val was = Choices.of(s, r.title); val old = had
        if (old == null) {
            val kind = was?.str("sub").orEmpty(); val mine = was?.str("subLang").orEmpty()
            val a = KodiPick.audio(t, was?.str("audio").orEmpty().ifEmpty { s[P.audioLang] }, was?.str("audioName").orEmpty()); if (a != null) far.audio(a)
            val b = KodiPick.sub(t, if (kind.isEmpty()) s[P.subsOn] else kind != "off", (listOf(mine) + s[P.subLang] + s[P.subLang2]).filter { it.isNotEmpty() }, was?.str("subName").orEmpty()); if (b != null) far.sub(b)
            had = KodiPick.Tracks(t.audio, a ?: t.audioNow, t.subs, b ?: t.subNow)
        } else {
            if (t.audioNow != old.audioNow) t.audio.firstOrNull { it.index == t.audioNow }?.let { x -> Choices.put(s, r.title) { put("audio", x.lang).put("audioName", x.name) } }
            if (t.subNow != old.subNow) t.subs.firstOrNull { it.index == t.subNow }.let { x -> Choices.put(s, r.title) { put("sub", if (x == null) "off" else if (x.beside) "add" else "in").put("subLang", x?.lang.orEmpty()).put("subName", x?.name.orEmpty()) } }
            had = t
        }
    }
}

/** A Skip intro button over Kodi, which has no way to show one for another app. Needs the permission to show over other apps. */
private class SkipButton(private val app: App) {
    private var view: android.view.View? = null; private var timer: Job? = null; private val windows = app.getSystemService(android.view.WindowManager::class.java)
    /** `onOther` gets what the pressed key would have done in Kodi, since the button has the remote's attention for as long as it's there. */
    fun show(part: Segment, onSkip: suspend () -> Unit, onOther: suspend (String) -> Unit) {
        if (view != null || !android.provider.Settings.canDrawOverlays(app)) return
        fun done(f: suspend () -> Unit) { hide(); app.scope.launch { try { f() } catch (e: IOException) { Log.add("Kodi", "${e.message}") } } }
        val dp = app.resources.displayMetrics.density; val v = android.widget.TextView(app).apply {
            text = tr(part.name); textSize = 18f; setTextColor(C.ink.toArgb()); typeface = runCatching { androidx.core.content.res.ResourcesCompat.getFont(context, R.font.alexandria_medium) }.getOrNull(); setPadding((22 * dp).toInt(), (12 * dp).toInt(), (22 * dp).toInt(), (12 * dp).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { setColor(C.accents.getValue(app.settings[P.accent]).toArgb()); cornerRadius = 6 * dp }; isFocusable = true; isFocusableInTouchMode = true
            setOnClickListener { done(onSkip) }
            setOnKeyListener { _, k, e ->
                val act = when (k) { android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> null; android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "stepback"; android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> "stepforward"; android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "osd"; android.view.KeyEvent.KEYCODE_BACK -> ""; else -> return@setOnKeyListener false }
                if (e.action == android.view.KeyEvent.ACTION_UP) done { if (act == null) onSkip() else onOther(act) }; true
            }
        }
        @Suppress("DEPRECATION") val kind = if (android.os.Build.VERSION.SDK_INT >= 26) android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else android.view.WindowManager.LayoutParams.TYPE_PHONE
        val at = android.view.WindowManager.LayoutParams(-2, -2, kind, android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, android.graphics.PixelFormat.TRANSLUCENT).apply { gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END; x = (48 * dp).toInt(); y = (64 * dp).toInt() }
        if (runCatching { windows.addView(v, at) }.onFailure { Log.add("Kodi", "No skip button: ${it.message}") }.isFailure) return
        view = v; v.requestFocus(); timer = app.scope.launch { delay(12_000); done { onOther("") } }
    }
    fun hide() { timer?.cancel(); timer = null; view?.let { v -> runCatching { windows.removeView(v) } }; view = null }
}
