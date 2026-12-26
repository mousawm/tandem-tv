package app.tandem.tv

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Add-ons use either word for something that's always on. */
/** Stremio's "channel" type is left out: those are online video channels with episodes, not television. */
val liveTypes = setOf("tv")
val Title.live get() = type in liveTypes

object ChannelName {
    private val marks = Regex("""\s*[(\[][^)\]]*[)\]]\s*""")
    private val quality = Regex("""\b(\d{3,4}[pi]|4k|uhd|fhd|hd|sd)\b""", RegexOption.IGNORE_CASE)
    /** "9X Jhakaas (1080p) [Not 24/7]" is a channel called 9X Jhakaas. */
    fun tidy(name: String) = name.replace(marks, " ").trim().ifEmpty { name.trim() }
    /** What the name says about the picture. */
    fun quality(name: String) = Regex("""\((\d{3,4}[pi])\)""").find(name)?.groupValues?.get(1).orEmpty()
    /** Guides and lists rarely spell a channel exactly alike. */
    fun key(name: String) = tidy(name).lowercase().replace(quality, " ").replace("&", "and").replace("+", "plus").filter { it.isLetterOrDigit() }
}

/** One channel from an M3U list. */
class Station(val title: Title, val url: String, val headers: Map<String, String>, val guide: String, val past: Past? = null)
class Playlist(val stations: List<Station>, val guides: List<String>) { val groups = stations.flatMap { it.title.genres }.distinct(); val days = stations.maxOfOrNull { it.past?.days ?: 0 } ?: 0 }

object M3u {
    private val attr = Regex("""([a-zA-Z0-9-]+)=("([^"]*)"|[^\s,"]+)""")
    private fun attrs(s: String) = attr.findAll(s).associate { m -> m.groupValues[1].lowercase() to if (m.groups[3] != null) m.groupValues[3] else m.groupValues[2] }
    private fun hash(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** The comma before the name is the first one outside quotes. */
    private fun split(line: String): Pair<String, String> { var quoted = false; line.forEachIndexed { i, c -> if (c == '"') quoted = !quoted else if (c == ',' && !quoted) return line.take(i) to line.drop(i + 1).trim() }; return line to "" }

    fun read(list: String, lines: Sequence<String>): Playlist {
        val out = LinkedHashMap<String, Station>(); val guides = mutableListOf<String>(); var top: Map<String, String> = emptyMap()
        var info: Map<String, String> = emptyMap(); var name = ""; var group = ""; var headers = mutableMapOf<String, String>()
        for (raw in lines) {
            val l = raw.trim().removePrefix("\uFEFF")
            when {
                l.isEmpty() -> {}
                l.startsWith("#EXTM3U") -> attrs(l).let { a -> top = a; (a["url-tvg"] ?: a["x-tvg-url"] ?: a["tvg-url"])?.split(',')?.map { it.trim() }?.filterTo(guides) { it.startsWith("http") } }
                l.startsWith("#EXTINF") -> { val (a, n) = split(l); info = attrs(a); name = n; group = "" }
                l.startsWith("#EXTGRP:") -> group = l.substringAfter(':').trim()
                l.startsWith("#EXTVLCOPT:") -> l.substringAfter(':').let { o -> when (o.substringBefore('=').trim().lowercase()) { "http-user-agent" -> headers["User-Agent"] = o.substringAfter('='); "http-referrer", "http-referer" -> headers["Referer"] = o.substringAfter('='); "http-origin" -> headers["Origin"] = o.substringAfter('=') } }
                l.startsWith("#") -> {}
                else -> {
                    val url = l.substringBefore('|')
                    // Kodi's way of adding headers to an address.
                    if ('|' in l) l.substringAfter('|').split('&').forEach { h -> if ('=' in h) headers[h.substringBefore('=')] = runCatching { java.net.URLDecoder.decode(h.substringAfter('='), "UTF-8") }.getOrDefault(h.substringAfter('=')) }
                    // Some providers put their films in the same list. Those aren't channels.
                    if (url.startsWith("http", true) && "/movie/" !in url && "/series/" !in url) {
                        val label = name.ifEmpty { info["tvg-name"].orEmpty() }.ifEmpty { url.substringAfterLast('/') }; val id = "m3u:$list:" + (info["tandem-id"]?.let { "x$it" } ?: hash("$url $label"))
                        val groups = (info["group-title"] ?: group).split(';').map { it.trim() }.filter { it.isNotEmpty() }
                        // The same channel listed under several groups is one channel in all of them.
                        val had = out[id]
                        out[id] = if (had != null) Station(had.title.copy(genres = (had.title.genres + groups).distinct()), url, had.headers, had.guide, had.past) else Station(Title("tv", id, plain(label), info["tvg-logo"].orEmpty().takeIf { it.startsWith("http") }.orEmpty(), genres = groups), url, headers, info["tvg-id"].orEmpty(), Catchup.of(info, top))
                    }
                    info = emptyMap(); name = ""; group = ""; headers = mutableMapOf()
                }
            }
        }
        return Playlist(out.values.toList(), guides.distinct())
    }
}

data class Programme(val start: Long, val stop: Long, val name: String, val about: String)

/** Reads an XMLTV guide as it arrives, since they can be far bigger than a TV's memory. */
object Xmltv {
    fun time(s: String): Long {
        val d = s.takeWhile { it.isDigit() }.padEnd(14, '0'); if (d.length < 14 || d.startsWith("0000")) return 0
        fun n(a: Int, b: Int) = d.substring(a, b).toInt()
        val zone = Regex("""([+-])(\d{2}):?(\d{2})""").find(s)?.let { (if (it.groupValues[1] == "-") -1 else 1) * (it.groupValues[2].toInt() * 60 + it.groupValues[3].toInt()) } ?: 0
        return runCatching { java.time.LocalDateTime.of(n(0, 4), n(4, 6), n(6, 8), n(8, 10), n(10, 12), n(12, 14)).toEpochSecond(java.time.ZoneOffset.UTC) * 1000 - zone * 60_000L }.getOrDefault(0)
    }

    fun read(raw: InputStream, from: Long, to: Long, channel: (String, List<String>) -> Unit, programme: (String, Programme) -> Unit) {
        val b = BufferedInputStream(raw, 1 shl 16); b.mark(4); val zipped = b.read() == 0x1f && b.read() == 0x8b; b.reset()
        val text = StringBuilder(); var ch = ""; val names = mutableListOf<String>(); var start = 0L; var stop = 0L; var title = ""; var about = ""; var keep = false
        val parser = javax.xml.parsers.SAXParserFactory.newInstance().newSAXParser().xmlReader
        parser.contentHandler = object : DefaultHandler() {
            override fun startElement(u: String?, local: String?, q: String?, a: Attributes) {
                text.setLength(0)
                when (q?.ifEmpty { local } ?: local) {
                    "channel" -> { ch = a.getValue("id").orEmpty(); names.clear() }
                    "programme" -> { ch = a.getValue("channel").orEmpty(); start = time(a.getValue("start").orEmpty()); stop = time(a.getValue("stop").orEmpty()).let { if (it > start) it else start + 3600_000 }; title = ""; about = ""; keep = stop > from && start < to }
                }
            }
            override fun characters(c: CharArray, s: Int, n: Int) { if (text.length < 600) text.append(c, s, n) }
            override fun endElement(u: String?, local: String?, q: String?) {
                if (Thread.interrupted()) throw IOException("Stopped")
                when (q?.ifEmpty { local } ?: local) {
                    "display-name" -> names += text.trim().toString(); "channel" -> channel(ch, names.toList())
                    "title" -> if (title.isEmpty()) title = text.trim().toString(); "desc" -> if (about.isEmpty()) about = text.trim().toString().take(500)
                    "programme" -> if (keep && title.isNotEmpty()) programme(ch, Programme(start, stop, title, about))
                }
            }
        }
        // The guide's own rules file isn't needed, and nothing it points to should be opened.
        parser.setEntityResolver { _, _ -> InputSource(java.io.StringReader("")) }
        parser.parse(InputSource(if (zipped) GZIPInputStream(b, 1 shl 16) else b))
    }
}

/** What's on, kept in a small database. */
class Guide(context: Context) : SQLiteOpenHelper(context, "guide.db", null, 1) {
    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }
    override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE TABLE prog(ch TEXT, start INTEGER, stop INTEGER, name TEXT, about TEXT)"); db.execSQL("CREATE INDEX at ON prog(ch, start)"); db.execSQL("CREATE TABLE names(k TEXT PRIMARY KEY, ch TEXT) WITHOUT ROWID") }
    override fun onUpgrade(db: SQLiteDatabase, a: Int, b: Int) {}

    /** Replaces everything, or leaves the old guide alone if reading fails. */
    fun fill(empty: Boolean = false, read: ((String, List<String>) -> Unit, (String, Programme) -> Unit) -> Unit): Int {
        val db = writableDatabase; var n = 0
        db.beginTransactionNonExclusive()
        try {
            db.delete("prog", null, null); db.delete("names", null, null)
            val p = db.compileStatement("INSERT INTO prog VALUES(?,?,?,?,?)"); val m = db.compileStatement("INSERT OR IGNORE INTO names VALUES(?,?)")
            fun name(k: String, ch: String) { if (k.isNotEmpty()) { m.bindString(1, k); m.bindString(2, ch); m.executeInsert() } }
            read({ ch, names -> val c = ch.lowercase(); name("id:$c", c); names.forEach { name(ChannelName.key(it), c) } }) { ch, x ->
                p.bindString(1, ch.lowercase()); p.bindLong(2, x.start); p.bindLong(3, x.stop); p.bindString(4, x.name); p.bindString(5, x.about); p.executeInsert(); n++
            }
            if (n > 0 || empty) db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return n
    }

    private fun channel(id: String, name: String): String? {
        val db = readableDatabase
        if (id.isNotEmpty()) db.rawQuery("SELECT ch FROM prog WHERE ch=? LIMIT 1", arrayOf(id.lowercase())).use { if (it.moveToFirst()) return it.getString(0) }
        return db.rawQuery("SELECT ch FROM names WHERE k=?", arrayOf(ChannelName.key(name))).use { if (it.moveToFirst()) it.getString(0) else null }
    }
    suspend fun programmes(id: String, name: String, from: Long, to: Long): List<Programme> = withContext(Dispatchers.IO) {
        val ch = channel(id, name) ?: return@withContext emptyList()
        readableDatabase.rawQuery("SELECT start, stop, name, about FROM prog WHERE ch=? AND stop>? AND start<? ORDER BY start", arrayOf(ch, "$from", "$to")).use { c -> buildList { while (c.moveToNext()) if (isEmpty() || c.getLong(0) >= last().stop - 60_000) add(Programme(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3))) } }
    }
}

data class ChannelList(val id: String, val name: String, val url: String, val at: Long = 0, val count: Int = 0, /** How many days back its channels go. */ val days: Int = 0)

/** The channel lists and guides someone added. Shared by all profiles, like add-ons. */
class Live(private val app: Context, private val net: () -> Net, private val addons: Addons, private val scope: CoroutineScope) {
    private val file = File(app.filesDir, "live.json"); private val dir = File(app.filesDir, "live").apply { mkdirs() }
    val lists = mutableStateListOf<ChannelList>(); val guides = mutableStateListOf<String>()
    private val read = mutableStateMapOf<String, Playlist>()
    val guide = Guide(app)
    /** Grows by one when there's a new guide, so what's on screen asks again. */
    var edition by mutableStateOf(0); private set
    var guideAt by mutableStateOf(0L); private set
    var status by mutableStateOf(""); private set
    private val gate = Mutex()
    /** What the channel buttons step through while watching. */
    var line: List<Title> = emptyList()

    init {
        runCatching { JSONObject(file.readText()) }.getOrNull()?.let { o ->
            o.optJSONArray("lists").objects().forEach { lists += ChannelList(it.str("id"), it.str("name"), it.str("url"), it.optLong("at"), it.optInt("count"), it.optInt("days")) }
            guides += o.optJSONArray("guides").strings(); guideAt = o.optLong("guideAt")
        }
    }
    fun export() = JSONObject().put("lists", JSONArray(lists.map { JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("at", it.at).put("count", it.count).put("days", it.days) })).put("guides", JSONArray(guides.toList())).put("guideAt", guideAt)
    private fun save() = writeSafely(file, export().toString())
    private fun textOf(l: ChannelList) = File(dir, "${l.id}.m3u")

    suspend fun playlist(l: ChannelList): Playlist = read[l.id] ?: withContext(Dispatchers.IO) { runCatching { textOf(l).useLines { M3u.read(l.id, it) } }.getOrDefault(Playlist(emptyList(), emptyList())) }.also { read[l.id] = it }
    private suspend fun station(id: String): Station? = lists.firstOrNull { it.id == id.split(':').getOrNull(1) }?.let { l -> playlist(l).stations.firstOrNull { it.title.id == id } }

    private suspend fun fetch(url: String, to: File) = withContext(Dispatchers.IO) {
        val call = net().client.newBuilder().cache(null).readTimeout(60, TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).build())
        val stop = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        try { call.execute().use { r -> if (!r.isSuccessful) throw IOException("The server answered ${r.code}"); to.outputStream().use { o -> r.body.byteStream().copyTo(o) } } } finally { stop?.dispose() }
    }

    /** Reads a provider account's channels. A server that only looks like one still gets to send its plain list. */
    private suspend fun channels(x: Xtream, to: File) = withContext(Dispatchers.IO) {
        suspend fun <T> get(url: String, use: (java.io.Reader) -> T): T {
            val call = net().client.newBuilder().cache(null).readTimeout(60, TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).build()); val stop = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try { return call.execute().use { r -> if (r.code == 401 || r.code == 403) throw IOException("The user name or password is wrong."); if (!r.isSuccessful) throw IOException("The server answered ${r.code}"); use(r.body.charStream()) } } finally { stop?.dispose() }
        }
        val a = try { x.account(get(x.api()) { r -> val b = CharArray(200_000); var n = 0; while (n < b.size) { val k = r.read(b, n, b.size - n); if (k < 0) break; n += k }; String(b, 0, n) }) } catch (e: java.net.UnknownHostException) { throw IOException("There's no server at that address.") } catch (e: IOException) { if (e.message.orEmpty().startsWith("The server answered")) null else throw e }
        if (a == null) try { fetch(x.list, to); return@withContext } catch (e: IOException) { throw IOException("That server doesn't offer channels this way. Check its address.") }
        val names = runCatching { get(x.api("get_live_categories")) { it.readText() } }.getOrElse { if (it is CancellationException) throw it; "[]" }
        to.bufferedWriter().use { w -> get(x.api("get_live_streams")) { r -> try { x.write(names.reader(), r, a, w) } catch (e: IllegalStateException) { throw IOException("The server sent something that isn't a channel list.") } } }
    }

    /** Adds a list from an address, or from a file's text when there's no address. */
    suspend fun add(name: String, url: String, text: ByteArray? = null): ChannelList {
        val u = url.trim().let { if (it.isEmpty() || it.startsWith("http", true)) it else "http://$it" }
        val old = lists.firstOrNull { it.url.isNotEmpty() && it.url == u }; val id = old?.id ?: System.currentTimeMillis().toString(36)
        val tmp = File(dir, "$id.new")
        try {
            if (text != null) withContext(Dispatchers.IO) { tmp.writeBytes(text) } else { if (u.toHttp() == null) throw IOException("That isn't a web address."); val account = Xtream.of(u); if (account == null) fetch(u, tmp) else channels(account, tmp) }
            val p = withContext(Dispatchers.IO) { tmp.useLines { M3u.read(id, it) } }
            if (p.stations.isEmpty()) throw IOException("There are no channels in that list.")
            withContext(Dispatchers.IO) { val f = File(dir, "$id.m3u"); f.delete(); tmp.renameTo(f) }
            return withContext(Dispatchers.Main) {
                val l = ChannelList(id, name.trim().ifEmpty { old?.name ?: u.toHttp()?.host?.removePrefix("www.") ?: "My channels" }, u, System.currentTimeMillis(), p.stations.size, p.days)
                val i = lists.indexOfFirst { it.id == id }; if (i < 0) lists += l else lists[i] = l
                read[id] = p; val fresh = p.guides.filter { it !in guides }; save()
                if (fresh.isNotEmpty() || guideAt == 0L || guides.isNotEmpty() && l.days > (old?.days ?: 0)) { guides += fresh; save(); scope.launch { refreshGuide() } }
                l
            }
        } finally { tmp.delete() }
    }
    private fun String.toHttp() = runCatching { java.net.URI(this) }.getOrNull()?.takeIf { it.host != null }
    fun rename(l: ChannelList, name: String) { val i = lists.indexOfFirst { it.id == l.id }; if (i >= 0 && name.isNotBlank()) { lists[i] = l.copy(name = name.trim()); save() } }
    fun remove(l: ChannelList) { lists.removeAll { it.id == l.id }; read.remove(l.id); textOf(l).delete(); save() }
    suspend fun addGuide(url: String) { val u = url.trim(); if (u.toHttp() == null) throw IOException("That isn't a web address."); if (u !in guides) guides += u; save(); refreshGuide() }
    fun removeGuide(u: String) { guides.remove(u); save(); scope.launch { refreshGuide() } }

    /** Fetches lists and the guide again when they're about a day old. */
    fun freshen() = scope.launch {
        val old = System.currentTimeMillis() - 20 * 3600_000L
        for (l in lists.filter { it.url.isNotEmpty() && it.at < old }) runCatching { add(l.name, l.url) }.onFailure { if (it is CancellationException) throw it; Log.add("Live TV", "${l.name}: ${it.message}") }
        if (guides.isNotEmpty() && guideAt < System.currentTimeMillis() - 12 * 3600_000L) refreshGuide()
    }

    /** How many days back anything can be watched. The guide goes back no further than a week. */
    val back get() = (lists.maxOfOrNull { it.days } ?: 0).coerceAtMost(7)

    /** Called when there's a new guide. */
    var onGuide: () -> Unit = {}
    suspend fun refreshGuide() = gate.withLock {
        val clock = System.currentTimeMillis(); val from = clock - maxOf(2 * 3600_000L, back * 24 * 3600_000L); val to = clock + 48 * 3600_000L; val all = guides.toList(); status = "Reading the guide"
        val bad = mutableListOf<String>()
        val n = runCatching { withContext(Dispatchers.IO) { runInterruptible { guide.fill(all.isEmpty()) { ch, pr ->
            for (u in all) try {
                net().client.newBuilder().cache(null).readTimeout(60, TimeUnit.SECONDS).build().newCall(Request.Builder().url(u).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("The server answered ${r.code}"); Xmltv.read(r.body.byteStream(), from, to, ch, pr)
                }
            } catch (e: Exception) { bad += e.message ?: "It couldn't be read"; Log.add("Guide", "${runCatching { java.net.URI(u).host }.getOrNull()}: ${e.message}") }
        } } } }.onFailure { if (it is CancellationException) { status = ""; throw it }; Log.add("Guide", "${it.message}") }.getOrDefault(0)
        if (n > 0 || all.isEmpty()) { guideAt = if (all.isEmpty()) 0 else System.currentTimeMillis(); edition++; save(); onGuide() }
        status = when { bad.isNotEmpty() -> "The guide didn't load. ${bad.first()}"; n == 0 && all.isNotEmpty() -> "The guide has nothing for today."; else -> "" }
    }

    suspend fun programmes(t: Title, from: Long, to: Long): List<Programme> = if (guideAt == 0L) emptyList() else guide.programmes(if (t.id.startsWith("m3u:")) station(t.id)?.guide.orEmpty() else t.id.substringAfterLast(':'), t.name, from, to)
    suspend fun now(t: Title): Programme? = System.currentTimeMillis().let { n -> programmes(t, n, n + 1).firstOrNull() }

    /** Everything needed to play a channel, or null when nothing offers it. */
    /** Whether the list a channel came from is still here. */
    fun still(t: Title) = !t.id.startsWith("m3u:") || lists.any { it.id == t.id.split(':').getOrNull(1) }

    suspend fun request(t: Title, settings: Settings): PlayRequest? {
        val s = if (t.id.startsWith("m3u:")) station(t.id)?.let { x -> listOf(Source(lists.first { l -> l.id == t.id.split(':')[1] }.name, x.title.name, x.title.name, x.url, "", -1, emptyList(), x.headers, emptyList(), "", "", 0, 0, -1, emptyList(), 0)) }.orEmpty()
        else { val got = mutableListOf<Source>(); addons.sources(t.type, t.id, settings.int(P.addonTimeout), t.id) { _, l -> got += l }; got.filter { it.external.isEmpty() }.sortedWith(compareByDescending<Source> { it.quality }.thenBy { it.order }).distinctBy { it.key } }
        return s.firstOrNull()?.let { PlayRequest(t, null, t.id, it, null, s.drop(1)) }
    }

    /** The earliest moment a channel can be watched from, or nothing when it only plays what's on now. */
    suspend fun since(t: Title): Long? = if (t.id.startsWith("m3u:")) station(t.id)?.past?.let { System.currentTimeMillis() - it.days * 24 * 3600_000L } else null
    /** A programme that has already been on, or that started a while ago. It plays like a film. */
    suspend fun past(t: Title, p: Programme): PlayRequest? {
        val x = station(t.id) ?: return null; val how = x.past ?: return null; val from = lists.firstOrNull { it.id == t.id.split(':')[1] }?.name.orEmpty()
        val s = Catchup.urls(x.url, how, p.start, p.stop, System.currentTimeMillis()).map { u -> Source(from, x.title.name, x.title.name, u, "", -1, emptyList(), x.headers, emptyList(), "", "", 0, 0, -1, emptyList(), 0) }
        val title = Title("past", "${t.id}@${p.start}", "${ChannelName.tidy(t.name)}: ${p.name}", t.poster, about = p.about)
        return s.firstOrNull()?.let { PlayRequest(title, null, title.id, it, null, s.drop(1), 0) }
    }

    /** For a backup. A list that was sent as a file has no address to get it from again, so its text goes along. */
    fun backup(): JSONObject = export().also { o -> o.optJSONArray("lists").objects().forEach { l ->
        if (l.str("url").isEmpty()) runCatching { val b = java.io.ByteArrayOutputStream(); java.util.zip.GZIPOutputStream(b).use { z -> File(dir, "${l.str("id")}.m3u").inputStream().use { it.copyTo(z) } }; if (b.size() < 2_000_000) l.put("text", android.util.Base64.encodeToString(b.toByteArray(), android.util.Base64.NO_WRAP)) }
    } }
    /** Adds what a backup has to what's here. Says which list each of its lists has become, since favourites name them. */
    suspend fun restore(o: JSONObject): Map<String, String> {
        val now = HashMap<String, String>()
        for (l in o.optJSONArray("lists").objects()) {
            val id = l.str("id").takeIf { it.matches(Regex("[a-z0-9]{1,16}")) } ?: continue; val url = l.str("url"); val text = l.str("text")
            val had = lists.firstOrNull { if (url.isEmpty()) it.id == id else it.url == url }
            if (had != null) { now[id] = had.id; continue }
            val mine = if (lists.any { it.id == id }) id + "r" else id
            if (url.isEmpty()) { if (text.isEmpty() || runCatching { withContext(Dispatchers.IO) { GZIPInputStream(android.util.Base64.decode(text, android.util.Base64.DEFAULT).inputStream()).use { z -> File(dir, "$mine.m3u").outputStream().use { z.copyTo(it) } } } }.isFailure) continue }
            now[id] = mine; lists += ChannelList(mine, l.str("name"), url, if (url.isEmpty()) System.currentTimeMillis() else 0, l.optInt("count"), l.optInt("days"))
        }
        guides += o.optJSONArray("guides").strings().filter { it.startsWith("http") && it !in guides }; save()
        // Lists and guides are read again from where they came from, now or whenever there's a connection.
        scope.launch { for (l in lists.filter { it.at == 0L }) runCatching { add(l.name, l.url) }.onFailure { if (it is CancellationException) throw it; Log.add("Live TV", "${l.name}: ${it.message}") }; if (guides.isNotEmpty()) refreshGuide() }
        return now
    }

    /** Channels in every list whose name contains the words. */
    suspend fun search(q: String): List<Title> { val fits = Hints.having(q); return lists.toList().flatMap { l -> playlist(l).stations }.filter { fits(it.title.name) }.map { it.title }.distinctBy { ChannelName.key(it.name) }.take(40) }

    companion object {
        private fun titles(s: Settings, k: String) = runCatching { JSONArray(s.raw(k) ?: "[]").objects().map { Title.of(it) } }.getOrDefault(emptyList())
        private fun put(s: Settings, k: String, l: List<Title>) = s.put(k, JSONArray(l.map { it.json() }).toString())
        fun favourites(s: Settings) = titles(s, "live.fav")
        fun setFavourite(s: Settings, t: Title, on: Boolean) = put(s, "live.fav", favourites(s).filter { it.key != t.key } + if (on) listOf(t) else emptyList())
        /** Joins a backup's channels to those here, under the names its lists have on this TV. */
        fun join(s: Settings, k: String, text: String, ids: Map<String, String>) = put(s, k, (titles(s, k) + runCatching { JSONArray(text).objects().map { Title.of(it) } }.getOrDefault(emptyList()).map { t -> val p = t.id.split(':', limit = 3); if (p.size == 3 && p[0] == "m3u") t.copy(id = "m3u:${ids[p[1]] ?: p[1]}:${p[2]}") else t }).distinctBy { it.key })
        fun recent(s: Settings) = titles(s, "live.recent")
        fun watched(s: Settings, t: Title) = put(s, "live.recent", (listOf(t) + recent(s).filter { it.key != t.key }).take(20))
    }
}

/** Chooses what goes behind a channel's logo, so white logos don't vanish on white or black ones on black. */
object Plate {
    const val LIGHT = 0xFFE9E7E2.toInt()
    private fun lum(c: Int): Double { fun f(v: Int) = (v / 255.0).let { if (it <= .03928) it / 12.92 else Math.pow((it + .055) / 1.055, 2.4) }
        return .2126 * f(c shr 16 and 255) + .7152 * f(c shr 8 and 255) + .0722 * f(c and 255) }
    private fun faint(a: Double, b: Double) = (maxOf(a, b) + .05) / (minOf(a, b) + .05) < 1.7
    /** `px` is the picture as rows of colours. Null keeps the app's own colour. */
    fun behind(px: IntArray, w: Int, h: Int, usual: Int): Int? {
        if (w < 2 || h < 2) return null
        val step = maxOf(1, minOf(w, h) / 48); val solid = ArrayList<Int>(); var all = 0
        for (y in 0 until h step step) for (x in 0 until w step step) { all++; val c = px[y * w + x]; if ((c ushr 24) > 128) solid += c }
        if (solid.isEmpty()) return null
        if (solid.size < all * .96) {
            val dark = lum(usual); val light = lum(LIGHT); val l = solid.map(::lum)
            return if (l.count { faint(it, dark) } > l.count { faint(it, light) } + l.size * .05) LIGHT else null
        }
        // A filled picture: carry its own edge colour outwards when it has one.
        val edge = (0 until w step step).flatMap { listOf(px[it], px[(h - 1) * w + it]) } + (0 until h step step).flatMap { listOf(px[it * w], px[it * w + w - 1]) }
        fun mean(s: Int) = edge.sumOf { it shr s and 255 } / edge.size
        val r = mean(16); val g = mean(8); val b = mean(0)
        val near = edge.count { kotlin.math.abs((it shr 16 and 255) - r) + kotlin.math.abs((it shr 8 and 255) - g) + kotlin.math.abs((it and 255) - b) < 60 }
        return if (near > edge.size * .85) (0xFF shl 24) or (r shl 16) or (g shl 8) or b else null
    }
}
